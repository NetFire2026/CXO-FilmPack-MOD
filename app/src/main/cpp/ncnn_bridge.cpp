// Vulkan/GPU inference bridge for ncnn models (PurePhoto-SPAN 4x super-res,
// DRUNet / NAFNet denoise). Reached only from dev.cxo.filmpack.app.NcnnBridge;
// the Kotlin engines keep ONNX Runtime CPU as the fallback path, so any
// failure here returns a non-zero code and never crashes the export.
#include <jni.h>
#include <android/log.h>
#include <ncnn/gpu.h>
#include <ncnn/net.h>

#include <cstdint>
#include <cstring>
#include <string>

#define LOG_TAG "CXONCNN"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, LOG_TAG, __VA_ARGS__)

namespace {

struct ModelHandle {
    ncnn::Net net;
    std::string in_name;
    std::string out_name;
    int in_ch = 0;
    int out_ch = 0;
    bool vulkan = false;
    ncnn::Option opt;
};

} // namespace

extern "C" JNIEXPORT jboolean JNICALL
Java_dev_cxo_filmpack_app_NcnnBridge_nativeAvailable(JNIEnv*, jclass) {
    return ncnn::get_gpu_count() > 0 ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT jlong JNICALL
Java_dev_cxo_filmpack_app_NcnnBridge_nativeCreate(
    JNIEnv* env, jclass, jstring param_path, jstring bin_path,
    jint threads, jboolean use_vulkan, jboolean use_fp16) {
    if (param_path == nullptr || bin_path == nullptr) return 0;
    const char* p = env->GetStringUTFChars(param_path, nullptr);
    const char* b = env->GetStringUTFChars(bin_path, nullptr);
    if (p == nullptr || b == nullptr) {
        if (p) env->ReleaseStringUTFChars(param_path, p);
        if (b) env->ReleaseStringUTFChars(bin_path, b);
        return 0;
    }
    std::string param(p);
    std::string bin(b);
    env->ReleaseStringUTFChars(param_path, p);
    env->ReleaseStringUTFChars(bin_path, b);

    auto* h = new ModelHandle();
    h->vulkan = use_vulkan != JNI_FALSE;
    h->opt.num_threads = threads > 0 ? threads : 4;
    h->opt.use_vulkan_compute = h->vulkan;
    if (h->vulkan) {
        if (ncnn::get_gpu_count() <= 0) {
            LOGW("create: no Vulkan GPU available");
            delete h;
            return 0;
        }
        const bool fp16 = use_fp16 != JNI_FALSE;
        h->opt.use_fp16_packed = fp16;
        h->opt.use_fp16_storage = fp16;
        h->opt.use_fp16_arithmetic = fp16;
        h->opt.use_fp16_uniform = fp16;
        h->opt.use_int8_inference = false;
    } else {
        h->opt.use_fp16_packed = false;
        h->opt.use_fp16_storage = false;
        h->opt.use_fp16_arithmetic = false;
    }
    h->net.opt = h->opt;
    if (h->vulkan) h->net.set_vulkan_device(0);

    int ret = h->net.load_param(param.c_str());
    if (ret != 0) {
        LOGW("create: load_param failed ret=%d path=%s", ret, param.c_str());
        delete h;
        return 0;
    }
    ret = h->net.load_model(bin.c_str());
    if (ret != 0) {
        LOGW("create: load_model failed ret=%d path=%s", ret, bin.c_str());
        delete h;
        return 0;
    }
    const auto& ins = h->net.input_names();
    const auto& outs = h->net.output_names();
    if (ins.empty() || outs.empty()) {
        LOGW("create: model has no input/output names");
        delete h;
        return 0;
    }
    h->in_name = ins[0];
    h->out_name = outs[0];
    LOGI("nativeCreate vulkan=%d fp16=%d threads=%d gpu_count=%d in=%s out=%s",
         (int)h->vulkan, (int)(use_fp16 != JNI_FALSE), h->opt.num_threads,
         ncnn::get_gpu_count(), h->in_name.c_str(), h->out_name.c_str());
    return reinterpret_cast<jlong>(h);
}

extern "C" JNIEXPORT jint JNICALL
Java_dev_cxo_filmpack_app_NcnnBridge_nativeRun(
    JNIEnv* env, jclass, jlong handle, jobject in_buf, jobject out_buf,
    jint in_w, jint in_h, jint in_ch, jint out_w, jint out_h, jint out_ch) {
    auto* h = reinterpret_cast<ModelHandle*>(handle);
    if (h == nullptr) return -1;
    if (in_buf == nullptr || out_buf == nullptr) return -2;
    void* in_ptr = env->GetDirectBufferAddress(in_buf);
    void* out_ptr = env->GetDirectBufferAddress(out_buf);
    if (in_ptr == nullptr || out_ptr == nullptr) return -3;
    if (in_w <= 0 || in_h <= 0 || in_ch <= 0 || out_w <= 0 || out_h <= 0 || out_ch <= 0) return -4;
    const jlong in_elems = static_cast<jlong>(in_w) * in_h * in_ch;
    const jlong out_elems = static_cast<jlong>(out_w) * out_h * out_ch;
    const jlong in_bytes = in_elems * 4;
    const jlong out_bytes = out_elems * 4;
    // GetDirectBufferCapacity reports elements for typed buffers (FloatBuffer here).
    if (env->GetDirectBufferCapacity(in_buf) < in_elems) return -5;
    if (env->GetDirectBufferCapacity(out_buf) < out_elems) return -6;

    ncnn::Mat in(in_w, in_h, in_ch);
    if (in.empty()) return -7;
    std::memcpy(in.data, in_ptr, static_cast<size_t>(in_bytes));

    ncnn::Extractor ex = h->net.create_extractor();
    ex.set_light_mode(true);
    int ret = ex.input(h->in_name.c_str(), in);
    if (ret != 0) {
        LOGW("run: input failed ret=%d", ret);
        return -10;
    }
    ncnn::Mat out;
    ret = ex.extract(h->out_name.c_str(), out);
    if (ret != 0) {
        LOGW("run: extract failed ret=%d", ret);
        return -11;
    }
    ncnn::Mat unpacked;
    if (out.elempack != 1) {
        ncnn::convert_packing(out, unpacked, 1, h->opt);
        out = unpacked;
    }
    if (out.dims != 3 || out.w != out_w || out.h != out_h || out.c != out_ch) {
        LOGW("run: output mismatch dims=%d w=%d h=%d c=%d expected %dx%dx3/%d",
             out.dims, out.w, out.h, out.c, out_w, out_h, out_ch);
        return -12;
    }
    std::memcpy(out_ptr, out.data, static_cast<size_t>(out_bytes));
    return 0;
}

extern "C" JNIEXPORT void JNICALL
Java_dev_cxo_filmpack_app_NcnnBridge_nativeClose(JNIEnv*, jclass, jlong handle) {
    auto* h = reinterpret_cast<ModelHandle*>(handle);
    if (h == nullptr) return;
    delete h;
}
