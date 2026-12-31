// Qualcomm AI Runtime (QNN) HTP inference bridge for DRUNet 512x512 tiles.
// Reached only from dev.cxo.filmpack.app.QnnBridge on arm64-v8a devices with a
// matching pre-compiled context binary (SM8750 / Hexagon V79). Every failure
// returns a non-zero code and DenoiseEngine falls back to ncnn Vulkan or ORT.
#include <jni.h>
#include <android/log.h>
#include <android/dlext.h>

#include <QnnCommon.h>
#include <QnnError.h>
#include <QnnInterface.h>
#include <QnnLog.h>
#include <QnnTypes.h>
#include <System/QnnSystemContext.h>
#include <System/QnnSystemInterface.h>

#include <cstdarg>
#include <cstdint>
#include <cstdlib>
#include <cstring>
#include <dlfcn.h>
#include <link.h>
#include <fcntl.h>
#include <mutex>
#include <string>
#include <sys/mman.h>
#include <sys/stat.h>
#include <unistd.h>
#include <vector>

#define LOG_TAG "CXOQNN"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

namespace {

constexpr uint32_t kTileSize = 512;

typedef Qnn_ErrorHandle_t (*GetProvidersFn)(const QnnInterface_t***, uint32_t*);
typedef Qnn_ErrorHandle_t (*GetSystemProvidersFn)(const QnnSystemInterface_t***, uint32_t*);

struct RuntimeState {
    std::mutex mutex;
    bool ready = false;
    uint32_t load_attempts = 0;
    std::string lib_dir;
    void* htp_lib = nullptr;
    void* system_lib = nullptr;
    const QnnInterface_t* itf = nullptr;
    const QnnSystemInterface_t* sys_itf = nullptr;
};

RuntimeState g_rt;

// Resolves exported C symbols directly from an already-mapped ELF image found
// via dl_iterate_phdr. Needed because libdl_android.so lives in the `system`
// linker namespace and cannot be dlopen()'d from an app classloader namespace,
// even though ART maps it into every app process.
void* resolve_symbol_in_phdr(const dl_phdr_info* info, const char* symbol) {
    if (info == nullptr || info->dlpi_phnum == 0) return nullptr;
    const uintptr_t base = info->dlpi_addr;
    const ElfW(Dyn)* dyn = nullptr;
    uintptr_t min_load = UINTPTR_MAX, max_load = 0;
    for (size_t i = 0; i < info->dlpi_phnum; ++i) {
        const auto& p = info->dlpi_phdr[i];
        if (p.p_type == PT_DYNAMIC) dyn = reinterpret_cast<const ElfW(Dyn)*>(base + p.p_vaddr);
        if (p.p_type == PT_LOAD) {
            if (p.p_vaddr < min_load) min_load = p.p_vaddr;
            if (p.p_vaddr + p.p_memsz > max_load) max_load = p.p_vaddr + p.p_memsz;
        }
    }
    if (dyn == nullptr || min_load >= max_load) return nullptr;
    auto ptr_of = [&](ElfW(Addr) v) -> uintptr_t {
        // Runtime DT entries may be already relocated or still relative.
        return (v >= min_load && v < max_load) ? (base + v) : static_cast<uintptr_t>(v);
    };
    const ElfW(Sym)* symtab = nullptr;
    const char* strtab = nullptr;
    size_t strsz = 0;
    const uint32_t* gnu_hash = nullptr;
    for (const ElfW(Dyn)* d = dyn; d->d_tag != DT_NULL; ++d) {
        switch (d->d_tag) {
            case DT_SYMTAB: symtab = reinterpret_cast<const ElfW(Sym)*>(ptr_of(d->d_un.d_ptr)); break;
            case DT_STRTAB: strtab = reinterpret_cast<const char*>(ptr_of(d->d_un.d_ptr)); break;
            case DT_STRSZ: strsz = static_cast<size_t>(d->d_un.d_val); break;
            case DT_GNU_HASH: gnu_hash = reinterpret_cast<const uint32_t*>(ptr_of(d->d_un.d_ptr)); break;
            default: break;
        }
    }
    if (symtab == nullptr || strtab == nullptr || strsz == 0 || gnu_hash == nullptr) return nullptr;

    const uint32_t nbuckets = gnu_hash[0];
    const uint32_t symoffset = gnu_hash[1];
    const uint32_t bloom_size = gnu_hash[2];
    const uint32_t* buckets = reinterpret_cast<const uint32_t*>(
        gnu_hash + 4 + static_cast<size_t>(bloom_size) * 2);
    const uint32_t* chain = buckets + nbuckets;
    uint32_t max_sym = symoffset;
    for (uint32_t b = 0; b < nbuckets; ++b) {
        uint32_t idx = buckets[b];
        if (idx < symoffset) continue;
        uint32_t steps = 0;
        while (steps++ < 65536u) {
            const uint32_t hv = chain[idx - symoffset];
            if (idx > max_sym) max_sym = idx;
            if (hv & 1u) break;
            ++idx;
            if (idx - symoffset > 131072u) break;
        }
    }

    for (uint32_t i = 0; i <= max_sym; ++i) {
        const uint32_t name_off = symtab[i].st_name;
        if (name_off == 0 || name_off >= strsz) continue;
        const char* name = strtab + name_off;
        if (strcmp(name, symbol) == 0 && symtab[i].st_shndx != SHN_UNDEF) {
            return reinterpret_cast<void*>(base + symtab[i].st_value);
        }
    }
    return nullptr;
}

struct SymbolSearchCtx {
    const char* lib_suffix;
    const char* symbol;
    void* result = nullptr;
};

bool ends_with_str(const char* s, const char* suffix) {
    if (s == nullptr || suffix == nullptr) return false;
    const size_t ls = strlen(s), lf = strlen(suffix);
    return ls >= lf && strcmp(s + ls - lf, suffix) == 0;
}

int phdr_symbol_cb(struct dl_phdr_info* info, size_t, void* data) {
    auto* ctx = static_cast<SymbolSearchCtx*>(data);
    if (ctx->result != nullptr) return 1;
    if (ends_with_str(info->dlpi_name, ctx->lib_suffix)) {
        ctx->result = resolve_symbol_in_phdr(info, ctx->symbol);
        if (ctx->result != nullptr) return 1;
    }
    return 0;
}

void* find_mapped_lib_symbol(const char* lib_suffix, const char* symbol) {
    SymbolSearchCtx ctx{lib_suffix, symbol, nullptr};
    dl_iterate_phdr(phdr_symbol_cb, &ctx);
    if (ctx.result == nullptr) {
        // Fallback to default namespace dlsym (covers libs already in clns-*).
        ctx.result = dlsym(RTLD_DEFAULT, symbol);
    }
    return ctx.result;
}

void qnn_log_callback(const char* fmt, QnnLog_Level_t level, uint64_t, va_list args) {
    if (fmt == nullptr || level > QNN_LOG_LEVEL_WARN) return;
    const int prio = (level == QNN_LOG_LEVEL_ERROR) ? ANDROID_LOG_ERROR : ANDROID_LOG_WARN;
    __android_log_vprint(prio, LOG_TAG, fmt, args);
}

struct SessionHandle {
    Qnn_BackendHandle_t backend = nullptr;
    Qnn_DeviceHandle_t device = nullptr;
    Qnn_ContextHandle_t context = nullptr;
    Qnn_GraphHandle_t graph = nullptr;
    Qnn_LogHandle_t logger = nullptr;
    uint32_t input_rank = 0;
    uint32_t input_dims[4] = {1, 4, kTileSize, kTileSize};
    uint64_t input_size_bytes = 0;
    uint32_t output_rank = 0;
    uint32_t output_dims[4] = {1, 3, kTileSize, kTileSize};
    uint64_t output_size_bytes = 0;
    Qnn_Tensor_t input_tensor = QNN_TENSOR_INIT;
    Qnn_Tensor_t output_tensor = QNN_TENSOR_INIT;
    std::string input_name;
    std::string output_name;
    std::mutex exec_mutex;
    bool closed = false;  // guarded by exec_mutex; set before freeing QNN handles in nativeClose
    uint32_t refs = 1;  // guarded by g_handle_mutex; 1 = owner (nativeClose)
};

// Guards the live-session registry so close() cannot free a handle while a
// concurrent run() is holding/executing it, and double close is a no-op.
std::mutex g_handle_mutex;
std::vector<SessionHandle*> g_handles;

SessionHandle* acquire_session(jlong handle) {
    if (handle == 0L) return nullptr;
    std::lock_guard<std::mutex> lock(g_handle_mutex);
    for (SessionHandle* s : g_handles) {
        if (reinterpret_cast<jlong>(s) == handle) {
            ++s->refs;
            return s;
        }
    }
    return nullptr;
}

void release_session(SessionHandle* s) {
    if (s == nullptr) return;
    bool destroy = false;
    {
        std::lock_guard<std::mutex> lock(g_handle_mutex);
        if (--s->refs == 0) destroy = true;
    }
    if (destroy) delete s;
}

class SessionRef {
public:
    explicit SessionRef(jlong handle) : s_(acquire_session(handle)) {}
    ~SessionRef() { release_session(s_); }
    SessionHandle* get() const { return s_; }
    SessionRef(const SessionRef&) = delete;
    SessionRef& operator=(const SessionRef&) = delete;

private:
    SessionHandle* s_;
};

void release_session_handles(SessionHandle* s) {
    if (s == nullptr) return;
    if (g_rt.itf != nullptr) {
        const auto& itf = g_rt.itf->QNN_INTERFACE_VER_NAME;
        if (s->context != nullptr && itf.contextFree != nullptr) {
            itf.contextFree(s->context, nullptr);
            s->context = nullptr;
        }
        if (s->device != nullptr && itf.deviceFree != nullptr) {
            itf.deviceFree(s->device);
            s->device = nullptr;
        }
        if (s->backend != nullptr && itf.backendFree != nullptr) {
            itf.backendFree(s->backend);
            s->backend = nullptr;
        }
        if (s->logger != nullptr && itf.logFree != nullptr) {
            itf.logFree(s->logger);
            s->logger = nullptr;
        }
    }
}

void free_session(SessionHandle* s) {
    if (s == nullptr) return;
    release_session_handles(s);
    delete s;
}

void extract_graph_tensors(const QnnSystemContext_BinaryInfo_t* info,
                           const char*& graph_name, uint32_t& num_graphs,
                           const Qnn_Tensor_t*& inputs, uint32_t& num_inputs,
                           const Qnn_Tensor_t*& outputs, uint32_t& num_outputs) {
    graph_name = nullptr;
    num_graphs = 0;
    inputs = nullptr;
    num_inputs = 0;
    outputs = nullptr;
    num_outputs = 0;
    if (info == nullptr) return;
    const QnnSystemContext_GraphInfo_t* g = nullptr;
    switch (info->version) {
        case QNN_SYSTEM_CONTEXT_BINARY_INFO_VERSION_1:
            num_graphs = info->contextBinaryInfoV1.numGraphs;
            g = info->contextBinaryInfoV1.graphs;
            break;
        case QNN_SYSTEM_CONTEXT_BINARY_INFO_VERSION_2:
            num_graphs = info->contextBinaryInfoV2.numGraphs;
            g = info->contextBinaryInfoV2.graphs;
            break;
        case QNN_SYSTEM_CONTEXT_BINARY_INFO_VERSION_3:
            num_graphs = info->contextBinaryInfoV3.numGraphs;
            g = info->contextBinaryInfoV3.graphs;
            break;
        default:
            return;
    }
    if (num_graphs == 0 || g == nullptr) {
        num_graphs = 0;
        return;
    }
    switch (g[0].version) {
        case QNN_SYSTEM_CONTEXT_GRAPH_INFO_VERSION_1:
            graph_name = g[0].graphInfoV1.graphName;
            num_inputs = g[0].graphInfoV1.numGraphInputs;
            inputs = g[0].graphInfoV1.graphInputs;
            num_outputs = g[0].graphInfoV1.numGraphOutputs;
            outputs = g[0].graphInfoV1.graphOutputs;
            break;
        case QNN_SYSTEM_CONTEXT_GRAPH_INFO_VERSION_2:
            graph_name = g[0].graphInfoV2.graphName;
            num_inputs = g[0].graphInfoV2.numGraphInputs;
            inputs = g[0].graphInfoV2.graphInputs;
            num_outputs = g[0].graphInfoV2.numGraphOutputs;
            outputs = g[0].graphInfoV2.graphOutputs;
            break;
        case QNN_SYSTEM_CONTEXT_GRAPH_INFO_VERSION_3:
            graph_name = g[0].graphInfoV3.graphName;
            num_inputs = g[0].graphInfoV3.numGraphInputs;
            inputs = g[0].graphInfoV3.graphInputs;
            num_outputs = g[0].graphInfoV3.numGraphOutputs;
            outputs = g[0].graphInfoV3.graphOutputs;
            break;
        default:
            num_graphs = 0;
            break;
    }
}

// Normalizes a tensor from system-context info (which may be V1 or V2) into V1.
bool tensor_info_fields(const Qnn_Tensor_t& t,
                        const char*& name, uint32_t& rank, uint32_t* dims,
                        uint32_t& data_type) {
    if (t.version == QNN_TENSOR_VERSION_2) {
        name = t.v2.name;
        rank = t.v2.rank;
        data_type = static_cast<uint32_t>(t.v2.dataType);
        if (rank > 4 || (rank > 0 && t.v2.dimensions == nullptr)) return false;
        for (uint32_t i = 0; i < rank; ++i) dims[i] = t.v2.dimensions[i];
        return true;
    }
    name = t.v1.name;
    rank = t.v1.rank;
    data_type = static_cast<uint32_t>(t.v1.dataType);
    if (rank > 4 || (rank > 0 && t.v1.dimensions == nullptr)) return false;
    for (uint32_t i = 0; i < rank; ++i) dims[i] = t.v1.dimensions[i];
    return true;
}

} // namespace

extern "C" JNIEXPORT jboolean JNICALL
Java_dev_cxo_filmpack_app_QnnBridge_nativeAvailable(JNIEnv*, jclass) {
    return JNI_TRUE;
}

extern "C" JNIEXPORT jint JNICALL
Java_dev_cxo_filmpack_app_QnnBridge_nativeLoadRuntime(
    JNIEnv* env, jclass, jstring lib_dir_path, jint htp_arch) {
    if (lib_dir_path == nullptr) return -1;
    if (htp_arch != 73 && htp_arch != 75 && htp_arch != 79 && htp_arch != 81) return -12;
    const char* raw_dir = env->GetStringUTFChars(lib_dir_path, nullptr);
    if (raw_dir == nullptr) return -1;
    std::string lib_dir(raw_dir);
    env->ReleaseStringUTFChars(lib_dir_path, raw_dir);

    std::lock_guard<std::mutex> lock(g_rt.mutex);
    if (g_rt.ready) return 0;
    // A transient failure (wrong lib_dir, missing skel, etc.) must not latch
    // QNN off for the lifetime of the process; every attempt cleans up its own
    // dlopen handles so a later retry can succeed.
    const uint32_t attempt = ++g_rt.load_attempts;

    // FastRPC resolves the DSP-side skel from ADSP_LIBRARY_PATH. Point it to
    // our bundled skel directory only: pre-existing colon-separated paths are
    // treated as a single directory prefix by apps_std_imp on this device, and
    // letting cdsprpcd pick a stale system skel causes ELF segment mismatches.
    setenv("ADSP_LIBRARY_PATH", lib_dir.c_str(), 1);

    // libQnnHtpV79Stub.so depends on vendor libs (libcdsprpc.so, libhidlbase.so,
    // vendor.qti.hardware.dsp-V1-ndk.so, ...). On this device ART's classloader
    // namespace (clns-*) has no link to ART's vendor-clns namespace, so create a
    // dedicated isolated linker namespace that searches /vendor/lib64 itself and
    // links to the system default namespace for NDK/bionic shared libraries.
    typedef android_namespace_t* (*CreateNsFn)(const char*, const char*, const char*,
                                               uint64_t, const char*, android_namespace_t*);
    typedef bool (*LinkNsFn)(const android_namespace_t*, const android_namespace_t*, const char*);
    typedef android_namespace_t* (*GetExportedNsFn)(const char*);

    auto create_ns = reinterpret_cast<CreateNsFn>(
        find_mapped_lib_symbol("libdl_android.so", "android_create_namespace"));
    auto link_ns = reinterpret_cast<LinkNsFn>(
        find_mapped_lib_symbol("libdl_android.so", "android_link_namespaces"));
    auto get_exported_ns = reinterpret_cast<GetExportedNsFn>(
        find_mapped_lib_symbol("libdl_android.so", "android_get_exported_namespace"));
    LOGI("QNN namespace API ptrs create=%p link=%p get=%p",
         reinterpret_cast<void*>(create_ns), reinterpret_cast<void*>(link_ns),
         reinterpret_cast<void*>(get_exported_ns));
    android_namespace_t* qnn_ns = nullptr;
    android_namespace_t* default_ns = get_exported_ns != nullptr
        ? get_exported_ns("default") : nullptr;

    const std::string search_paths =
        lib_dir + ":/vendor/lib64:/odm/lib64:/system/lib64";
    const std::string permitted_paths =
        lib_dir + ":/vendor/lib64:/odm/lib64:/system/lib64:/system_ext/lib64:/data";

    if (create_ns != nullptr && link_ns != nullptr) {
        const std::string ns_name = "qnn_htp_ns_" + std::to_string(attempt);
        qnn_ns = create_ns(ns_name.c_str(), nullptr, search_paths.c_str(), 1u,
                           permitted_paths.c_str(), default_ns);
        if (qnn_ns != nullptr) {
            bool linked = link_ns(qnn_ns, default_ns,
                "libc.so:libm.so:libdl.so:liblog.so:libc++.so:libstdc++.so:libz.so"
                ":libdl_android.so:libvndksupport.so:libnativebridge.so");
            LOGI("QNN namespace created default_ns=%p qnn_ns=%p linked=%d",
                 static_cast<void*>(default_ns), static_cast<void*>(qnn_ns), linked ? 1 : 0);
        } else {
            LOGW("QNN namespace create failed, falling back to dlopen namespace");
        }
    }

    auto load_in_ns = [&](const std::string& path) -> void* {
        dlerror();
        void* h = nullptr;
        if (qnn_ns != nullptr) {
            android_dlextinfo info {};
            info.flags = ANDROID_DLEXT_USE_NAMESPACE;
            info.library_namespace = qnn_ns;
            h = android_dlopen_ext(path.c_str(), RTLD_NOW | RTLD_GLOBAL, &info);
        } else {
            h = dlopen(path.c_str(), RTLD_NOW | RTLD_GLOBAL);
        }
        if (h == nullptr) {
            const char* err = dlerror();
            LOGE("nativeLoadRuntime: load %s failed: %s", path.c_str(), err != nullptr ? err : "?");
        }
        return h;
    };

    // Preload libcdsprpc.so inside the QNN namespace so its transitive vendor
    // dependencies (libhidlbase, vendor.qti.hardware.dsp-V1-ndk, ...) resolve
    // locally and the stub's DT_NEEDED matches it by soname.
    void* cdsprpc_handle = load_in_ns("/vendor/lib64/libcdsprpc.so");
    if (cdsprpc_handle == nullptr) {
        LOGW("nativeLoadRuntime: preload libcdsprpc.so failed; stub load may retry");
    }

    // Unload everything opened by this attempt on any failure so retries start clean.
    struct LoadGuard {
        void* stub = nullptr;
        void* sys = nullptr;
        void* htp = nullptr;
        bool committed = false;
        ~LoadGuard() {
            if (committed) return;
            if (htp != nullptr) dlclose(htp);
            if (sys != nullptr) dlclose(sys);
            if (stub != nullptr) dlclose(stub);
        }
    } guard;

    const std::string stub_name =
        "libQnnHtpV" + std::to_string(static_cast<int>(htp_arch)) + "Stub.so";
    const std::string stub_path = lib_dir + "/" + stub_name;
    void* stub_handle = guard.stub = load_in_ns(stub_path);
    if (stub_handle == nullptr) return -3;
    const std::string sys_path = lib_dir + "/libQnnSystem.so";
    void* sys_handle = guard.sys = load_in_ns(sys_path);
    if (sys_handle == nullptr) return -4;
    const std::string htp_path = lib_dir + "/libQnnHtp.so";
    void* htp_handle = guard.htp = load_in_ns(htp_path);
    if (htp_handle == nullptr) return -5;

    auto get_itf = reinterpret_cast<GetProvidersFn>(dlsym(htp_handle, "QnnInterface_getProviders"));
    auto get_sys_itf = reinterpret_cast<GetSystemProvidersFn>(
        dlsym(sys_handle, "QnnSystemInterface_getProviders"));
    if (get_itf == nullptr || get_sys_itf == nullptr) {
        LOGE("nativeLoadRuntime: missing getProviders symbols");
        return -6;
    }

    const QnnInterface_t** itf_list = nullptr;
    uint32_t num_itf = 0;
    if (get_itf(&itf_list, &num_itf) != QNN_SUCCESS || itf_list == nullptr || num_itf == 0) {
        LOGE("nativeLoadRuntime: QnnInterface_getProviders failed");
        return -7;
    }
    const QnnInterface_t* chosen = nullptr;
    for (uint32_t i = 0; i < num_itf; ++i) {
        const QnnInterface_t* candidate = itf_list[i];
        if (candidate != nullptr &&
            candidate->QNN_INTERFACE_VER_NAME.backendCreate != nullptr &&
            candidate->QNN_INTERFACE_VER_NAME.contextCreateFromBinary != nullptr &&
            candidate->QNN_INTERFACE_VER_NAME.graphExecute != nullptr) {
            chosen = candidate;
            break;
        }
    }
    if (chosen == nullptr) {
        LOGE("nativeLoadRuntime: no usable QnnInterface provider among %u", num_itf);
        return -8;
    }

    const QnnSystemInterface_t** sys_list = nullptr;
    uint32_t num_sys = 0;
    if (get_sys_itf(&sys_list, &num_sys) != QNN_SUCCESS || sys_list == nullptr || num_sys == 0) {
        LOGE("nativeLoadRuntime: QnnSystemInterface_getProviders failed");
        return -9;
    }
    const QnnSystemInterface_t* chosen_sys = nullptr;
    for (uint32_t i = 0; i < num_sys; ++i) {
        const QnnSystemInterface_t* candidate = sys_list[i];
        if (candidate != nullptr &&
            candidate->QNN_SYSTEM_INTERFACE_VER_NAME.systemContextCreate != nullptr &&
            candidate->QNN_SYSTEM_INTERFACE_VER_NAME.systemContextGetBinaryInfo != nullptr) {
            chosen_sys = candidate;
            break;
        }
    }
    if (chosen_sys == nullptr) {
        LOGE("nativeLoadRuntime: no usable QnnSystemInterface provider");
        return -10;
    }

    guard.committed = true;
    g_rt.lib_dir = lib_dir;
    g_rt.htp_lib = htp_handle;
    g_rt.system_lib = sys_handle;
    g_rt.itf = chosen;
    g_rt.sys_itf = chosen_sys;
    g_rt.ready = true;
    LOGI("QNN runtime loaded from %s (core api %u.%u, sys api %u.%u)",
         lib_dir.c_str(),
         chosen->apiVersion.coreApiVersion.major, chosen->apiVersion.coreApiVersion.minor,
         chosen_sys->systemApiVersion.major, chosen_sys->systemApiVersion.minor);
    return 0;
}

extern "C" JNIEXPORT jlong JNICALL
Java_dev_cxo_filmpack_app_QnnBridge_nativeCreate(
    JNIEnv* env, jclass, jstring context_path, jint expected_channels) {
    if (!g_rt.ready || context_path == nullptr) return 0L;
    const char* raw_path = env->GetStringUTFChars(context_path, nullptr);
    if (raw_path == nullptr) return 0L;
    std::string path(raw_path);
    env->ReleaseStringUTFChars(context_path, raw_path);

    const auto& itf = g_rt.itf->QNN_INTERFACE_VER_NAME;
    const auto& sys_itf = g_rt.sys_itf->QNN_SYSTEM_INTERFACE_VER_NAME;

    // Read the context binary through mmap to avoid a 69 MB heap allocation.
    int fd = open(path.c_str(), O_RDONLY | O_CLOEXEC);
    if (fd < 0) {
        LOGW("nativeCreate: open failed path=%s", path.c_str());
        return 0L;
    }
    struct stat st {};
    if (fstat(fd, &st) != 0 || st.st_size <= 0) {
        close(fd);
        return 0L;
    }
    const size_t file_size = static_cast<size_t>(st.st_size);
    void* mapped = mmap(nullptr, file_size, PROT_READ, MAP_PRIVATE, fd, 0);
    close(fd);
    if (mapped == MAP_FAILED) {
        LOGW("nativeCreate: mmap failed size=%zu", file_size);
        return 0L;
    }

    // Inspect binary metadata for exact graph name, tensor ids and dimensions.
    QnnSystemContext_Handle_t sys_ctx = nullptr;
    const QnnSystemContext_BinaryInfo_t* info = nullptr;
    Qnn_ContextBinarySize_t info_size = 0;
    Qnn_ErrorHandle_t err = sys_itf.systemContextCreate(&sys_ctx);
    if (err == QNN_SUCCESS) {
        err = sys_itf.systemContextGetBinaryInfo(sys_ctx, mapped, file_size, &info, &info_size);
    }
    if (err != QNN_SUCCESS || info == nullptr) {
        LOGW("nativeCreate: systemContextGetBinaryInfo failed err=0x%llx",
             static_cast<unsigned long long>(err));
        if (sys_ctx != nullptr) sys_itf.systemContextFree(sys_ctx);
        munmap(mapped, file_size);
        return 0L;
    }

    const char* graph_name_c = nullptr;
    uint32_t num_graphs = 0;
    const Qnn_Tensor_t* in_tensors = nullptr;
    uint32_t num_inputs = 0;
    const Qnn_Tensor_t* out_tensors = nullptr;
    uint32_t num_outputs = 0;
    extract_graph_tensors(info, graph_name_c, num_graphs, in_tensors, num_inputs, out_tensors, num_outputs);

    std::string graph_name = graph_name_c != nullptr ? graph_name_c : "";
    std::string in_name;
    std::string out_name;
    uint32_t in_rank = 0, out_rank = 0;
    uint32_t in_dims[4] = {1, 4, kTileSize, kTileSize};
    uint32_t out_dims[4] = {1, 3, kTileSize, kTileSize};
    uint32_t in_type = 0, out_type = 0;
    uint32_t in_id = 0, out_id = 1;
    const char* tmp_name = nullptr;
    bool meta_ok = (num_inputs >= 1 && num_outputs >= 1);
    if (meta_ok) {
        meta_ok = tensor_info_fields(in_tensors[0], tmp_name, in_rank, in_dims, in_type);
        if (tmp_name != nullptr) in_name = tmp_name;
        in_id = (in_tensors[0].version == QNN_TENSOR_VERSION_2) ? in_tensors[0].v2.id : in_tensors[0].v1.id;
    }
    if (meta_ok) {
        meta_ok = tensor_info_fields(out_tensors[0], tmp_name, out_rank, out_dims, out_type);
        if (tmp_name != nullptr) out_name = tmp_name;
        out_id = (out_tensors[0].version == QNN_TENSOR_VERSION_2) ? out_tensors[0].v2.id : out_tensors[0].v1.id;
    }
    if (sys_ctx != nullptr) sys_itf.systemContextFree(sys_ctx);

    // Denoise contexts are 512x512 -> 512x512; SPAN super-res contexts are
    // 512x512 -> 2048x2048. Rejecting any other shape here makes the caller
    // fall back to ncnn/ORT instead of silently skipping denoise tiles.
    const uint32_t expected_out_side = (expected_channels == 4) ? kTileSize : kTileSize * 4;
    if (!meta_ok || in_rank != 4 || out_rank != 4 ||
        in_dims[0] != 1 || out_dims[0] != 1 ||
        in_dims[1] != static_cast<uint32_t>(expected_channels) ||
        in_dims[2] != kTileSize || in_dims[3] != kTileSize ||
        out_dims[1] != 3 ||
        out_dims[2] != expected_out_side || out_dims[3] != expected_out_side ||
        in_type != QNN_DATATYPE_FLOAT_32 || out_type != QNN_DATATYPE_FLOAT_32 ||
        graph_name.empty()) {
        LOGW("nativeCreate: unexpected graph tensors meta_ok=%d in=[%u,%u,%u,%u] type=%u out=[%u,%u,%u,%u] type=%u graph=%s",
             meta_ok ? 1 : 0, in_dims[0], in_dims[1], in_dims[2], in_dims[3], in_type,
             out_dims[0], out_dims[1], out_dims[2], out_dims[3], out_type, graph_name.c_str());
        munmap(mapped, file_size);
        return 0L;
    }

    auto* s = new SessionHandle();
    s->input_name = in_name;
    s->output_name = out_name;
    s->input_rank = in_rank;
    s->output_rank = out_rank;
    for (int i = 0; i < 4; ++i) {
        s->input_dims[i] = in_dims[i];
        s->output_dims[i] = out_dims[i];
    }
    auto tensor_bytes = [](const uint32_t* dims) -> uint64_t {
        uint64_t elems = dims[0];
        for (int i = 1; i < 4; ++i) {
            if (dims[i] != 0 && elems > UINT64_MAX / dims[i]) return 0;
            elems *= dims[i];
        }
        if (elems > UINT64_MAX / 4ULL) return 0;
        return elems * 4ULL;
    };
    s->input_size_bytes = tensor_bytes(s->input_dims);
    s->output_size_bytes = tensor_bytes(s->output_dims);
    if (s->input_size_bytes == 0 || s->output_size_bytes == 0) {
        LOGW("nativeCreate: tensor byte size overflow");
        munmap(mapped, file_size);
        free_session(s);
        return 0L;
    }

    err = itf.logCreate(qnn_log_callback, QNN_LOG_LEVEL_WARN, &s->logger);
    if (err != QNN_SUCCESS) s->logger = nullptr;

    err = itf.backendCreate(s->logger, nullptr, &s->backend);
    if (err != QNN_SUCCESS) {
        LOGW("nativeCreate: backendCreate failed err=0x%llx", static_cast<unsigned long long>(err));
        munmap(mapped, file_size);
        free_session(s);
        return 0L;
    }
    if (itf.deviceCreate != nullptr) {
        err = itf.deviceCreate(s->logger, nullptr, &s->device);
        if (err != QNN_SUCCESS) {
            LOGW("nativeCreate: deviceCreate failed err=0x%llx", static_cast<unsigned long long>(err));
            s->device = nullptr;
        }
    }
    err = itf.contextCreateFromBinary(s->backend, s->device, nullptr, mapped, file_size, &s->context, nullptr);
    munmap(mapped, file_size);
    if (err != QNN_SUCCESS || s->context == nullptr) {
        LOGW("nativeCreate: contextCreateFromBinary failed err=0x%llx", static_cast<unsigned long long>(err));
        free_session(s);
        return 0L;
    }
    err = itf.graphRetrieve(s->context, graph_name.c_str(), &s->graph);
    if (err != QNN_SUCCESS || s->graph == nullptr) {
        LOGW("nativeCreate: graphRetrieve(%s) failed err=0x%llx",
             graph_name.c_str(), static_cast<unsigned long long>(err));
        free_session(s);
        return 0L;
    }

    s->input_tensor.version = QNN_TENSOR_VERSION_1;
    s->input_tensor.v1.id = in_id;
    s->input_tensor.v1.name = const_cast<char*>(s->input_name.c_str());
    s->input_tensor.v1.type = QNN_TENSOR_TYPE_APP_READ;
    s->input_tensor.v1.dataFormat = QNN_TENSOR_DATA_FORMAT_FLAT_BUFFER;
    s->input_tensor.v1.dataType = QNN_DATATYPE_FLOAT_32;
    s->input_tensor.v1.rank = s->input_rank;
    s->input_tensor.v1.dimensions = s->input_dims;
    s->input_tensor.v1.memType = QNN_TENSORMEMTYPE_RAW;

    s->output_tensor.version = QNN_TENSOR_VERSION_1;
    s->output_tensor.v1.id = out_id;
    s->output_tensor.v1.name = const_cast<char*>(s->output_name.c_str());
    s->output_tensor.v1.type = QNN_TENSOR_TYPE_APP_WRITE;
    s->output_tensor.v1.dataFormat = QNN_TENSOR_DATA_FORMAT_FLAT_BUFFER;
    s->output_tensor.v1.dataType = QNN_DATATYPE_FLOAT_32;
    s->output_tensor.v1.rank = s->output_rank;
    s->output_tensor.v1.dimensions = s->output_dims;
    s->output_tensor.v1.memType = QNN_TENSORMEMTYPE_RAW;

    LOGI("QNN context ready graph=%s in=%s(id=%u) dims=[%u,%u,%u,%u] out=%s(id=%u) dims=[%u,%u,%u,%u]",
         graph_name.c_str(), s->input_name.c_str(), in_id,
         s->input_dims[0], s->input_dims[1], s->input_dims[2], s->input_dims[3],
         s->output_name.c_str(), out_id,
         s->output_dims[0], s->output_dims[1], s->output_dims[2], s->output_dims[3]);
    {
        std::lock_guard<std::mutex> lock(g_handle_mutex);
        g_handles.push_back(s);
    }
    return reinterpret_cast<jlong>(s);
}

extern "C" JNIEXPORT jint JNICALL
Java_dev_cxo_filmpack_app_QnnBridge_nativeRun(
    JNIEnv* env, jclass, jlong handle, jfloatArray input, jfloatArray output) {
    SessionRef ref(handle);
    auto* s = ref.get();
    if (!g_rt.ready || s == nullptr || input == nullptr || output == nullptr) return -1;
    std::lock_guard<std::mutex> lock(s->exec_mutex);
    if (s->closed) return -1;  // nativeClose already released the QNN handles

    const jsize in_len = env->GetArrayLength(input);
    const jsize out_len = env->GetArrayLength(output);
    const uint64_t expected_in = s->input_size_bytes / 4u;
    const uint64_t expected_out = s->output_size_bytes / 4u;
    if (static_cast<uint64_t>(in_len) != expected_in ||
        static_cast<uint64_t>(out_len) != expected_out) {
        LOGE("nativeRun: array size mismatch in=%d (exp %llu) out=%d (exp %llu)",
             in_len, static_cast<unsigned long long>(expected_in),
             out_len, static_cast<unsigned long long>(expected_out));
        return -2;
    }

    jfloat* in_ptr = env->GetFloatArrayElements(input, nullptr);
    if (in_ptr == nullptr) return -3;
    jfloat* out_ptr = env->GetFloatArrayElements(output, nullptr);
    if (out_ptr == nullptr) {
        env->ReleaseFloatArrayElements(input, in_ptr, JNI_ABORT);
        return -4;
    }

    s->input_tensor.v1.clientBuf.data = in_ptr;
    s->input_tensor.v1.clientBuf.dataSize = s->input_size_bytes;
    s->output_tensor.v1.clientBuf.data = out_ptr;
    s->output_tensor.v1.clientBuf.dataSize = s->output_size_bytes;

    const Qnn_ErrorHandle_t err = g_rt.itf->QNN_INTERFACE_VER_NAME.graphExecute(
        s->graph, &s->input_tensor, 1u, &s->output_tensor, 1u, nullptr, nullptr);

    env->ReleaseFloatArrayElements(input, in_ptr, JNI_ABORT);
    env->ReleaseFloatArrayElements(output, out_ptr, err == QNN_SUCCESS ? 0 : JNI_ABORT);

    if (err != QNN_SUCCESS) {
        LOGW("graphExecute failed err=0x%llx", static_cast<unsigned long long>(err));
        return -10;
    }
    return 0;
}

extern "C" JNIEXPORT jint JNICALL
Java_dev_cxo_filmpack_app_QnnBridge_nativeRunBuffer(
    JNIEnv* env, jclass, jlong handle, jobject input, jobject output) {
    SessionRef ref(handle);
    auto* s = ref.get();
    if (!g_rt.ready || s == nullptr || input == nullptr || output == nullptr) return -1;
    std::lock_guard<std::mutex> lock(s->exec_mutex);
    if (s->closed) return -1;  // nativeClose already released the QNN handles

    const jlong in_cap = env->GetDirectBufferCapacity(input);
    const jlong out_cap = env->GetDirectBufferCapacity(output);
    void* in_ptr = env->GetDirectBufferAddress(input);
    void* out_ptr = env->GetDirectBufferAddress(output);
    const uint64_t expected_in = s->input_size_bytes / 4u;
    const uint64_t expected_out = s->output_size_bytes / 4u;
    if (in_ptr == nullptr || out_ptr == nullptr || in_cap < 0 || out_cap < 0 ||
        static_cast<uint64_t>(in_cap) < expected_in ||
        static_cast<uint64_t>(out_cap) < expected_out) {
        LOGE("nativeRunBuffer: bad buffer in=%p(cap=%lld, exp=%llu) out=%p(cap=%lld, exp=%llu)",
             in_ptr, static_cast<long long>(in_cap), static_cast<unsigned long long>(expected_in),
             out_ptr, static_cast<long long>(out_cap), static_cast<unsigned long long>(expected_out));
        return -2;
    }

    s->input_tensor.v1.clientBuf.data = in_ptr;
    s->input_tensor.v1.clientBuf.dataSize = s->input_size_bytes;
    s->output_tensor.v1.clientBuf.data = out_ptr;
    s->output_tensor.v1.clientBuf.dataSize = s->output_size_bytes;

    const Qnn_ErrorHandle_t err = g_rt.itf->QNN_INTERFACE_VER_NAME.graphExecute(
        s->graph, &s->input_tensor, 1u, &s->output_tensor, 1u, nullptr, nullptr);
    if (err != QNN_SUCCESS) {
        LOGW("graphExecute(buffer) failed err=0x%llx", static_cast<unsigned long long>(err));
        return -10;
    }
    return 0;
}

extern "C" JNIEXPORT void JNICALL
Java_dev_cxo_filmpack_app_QnnBridge_nativeClose(JNIEnv*, jclass, jlong handle) {
    if (handle == 0L) return;
    SessionHandle* s = nullptr;
    {
        std::lock_guard<std::mutex> lock(g_handle_mutex);
        for (auto it = g_handles.begin(); it != g_handles.end(); ++it) {
            if (reinterpret_cast<jlong>(*it) == handle) {
                s = *it;
                // Unregister first: no new run() can acquire this handle.
                g_handles.erase(it);
                break;
            }
        }
    }
    if (s == nullptr) return;  // already closed or invalid handle
    {
        std::lock_guard<std::mutex> lock(s->exec_mutex);
        s->closed = true;
        release_session_handles(s);
    }
    // Any in-flight run() still owns a reference; the last releaser frees s.
    release_session(s);
}
