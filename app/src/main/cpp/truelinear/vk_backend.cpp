// SPDX-License-Identifier: MIT
#include "vk_backend.hpp"
#include "pipeline.hpp"
#include "vk_min.h"
#include "vk_shaders_spv.hpp"
#include <algorithm>
#include <cmath>
#include <cstring>
#include <dlfcn.h>
#include <mutex>
#include <vector>

namespace tl {
namespace {

constexpr int kMaxTileW = 576;
constexpr int kMaxTileH = 320;

struct VkApi {
    void* lib = nullptr;
    PFN_vkGetInstanceProcAddr vkGetInstanceProcAddr = nullptr;
    PFN_vkGetDeviceProcAddr vkGetDeviceProcAddr = nullptr;
    PFN_vkEnumerateInstanceExtensionProperties vkEnumerateInstanceExtensionProperties = nullptr;
    PFN_vkCreateInstance vkCreateInstance = nullptr;
    PFN_vkDestroyInstance vkDestroyInstance = nullptr;
    PFN_vkEnumeratePhysicalDevices vkEnumeratePhysicalDevices = nullptr;
    PFN_vkGetPhysicalDeviceProperties vkGetPhysicalDeviceProperties = nullptr;
    PFN_vkGetPhysicalDeviceQueueFamilyProperties vkGetPhysicalDeviceQueueFamilyProperties = nullptr;
    PFN_vkGetPhysicalDeviceMemoryProperties vkGetPhysicalDeviceMemoryProperties = nullptr;
    PFN_vkCreateDevice vkCreateDevice = nullptr;
    PFN_vkDestroyDevice vkDestroyDevice = nullptr;
    PFN_vkGetDeviceQueue vkGetDeviceQueue = nullptr;

    PFN_vkCreateBuffer vkCreateBuffer = nullptr;
    PFN_vkDestroyBuffer vkDestroyBuffer = nullptr;
    PFN_vkGetBufferMemoryRequirements vkGetBufferMemoryRequirements = nullptr;
    PFN_vkAllocateMemory vkAllocateMemory = nullptr;
    PFN_vkFreeMemory vkFreeMemory = nullptr;
    PFN_vkBindBufferMemory vkBindBufferMemory = nullptr;
    PFN_vkMapMemory vkMapMemory = nullptr;
    PFN_vkUnmapMemory vkUnmapMemory = nullptr;
    PFN_vkCreateShaderModule vkCreateShaderModule = nullptr;
    PFN_vkDestroyShaderModule vkDestroyShaderModule = nullptr;
    PFN_vkCreateDescriptorSetLayout vkCreateDescriptorSetLayout = nullptr;
    PFN_vkDestroyDescriptorSetLayout vkDestroyDescriptorSetLayout = nullptr;
    PFN_vkCreatePipelineLayout vkCreatePipelineLayout = nullptr;
    PFN_vkDestroyPipelineLayout vkDestroyPipelineLayout = nullptr;
    PFN_vkCreateComputePipelines vkCreateComputePipelines = nullptr;
    PFN_vkDestroyPipeline vkDestroyPipeline = nullptr;
    PFN_vkCreateDescriptorPool vkCreateDescriptorPool = nullptr;
    PFN_vkDestroyDescriptorPool vkDestroyDescriptorPool = nullptr;
    PFN_vkAllocateDescriptorSets vkAllocateDescriptorSets = nullptr;
    PFN_vkUpdateDescriptorSets vkUpdateDescriptorSets = nullptr;
    PFN_vkCreateCommandPool vkCreateCommandPool = nullptr;
    PFN_vkDestroyCommandPool vkDestroyCommandPool = nullptr;
    PFN_vkAllocateCommandBuffers vkAllocateCommandBuffers = nullptr;
    PFN_vkResetCommandBuffer vkResetCommandBuffer = nullptr;
    PFN_vkBeginCommandBuffer vkBeginCommandBuffer = nullptr;
    PFN_vkEndCommandBuffer vkEndCommandBuffer = nullptr;
    PFN_vkCmdBindPipeline vkCmdBindPipeline = nullptr;
    PFN_vkCmdBindDescriptorSets vkCmdBindDescriptorSets = nullptr;
    PFN_vkCmdPushConstants vkCmdPushConstants = nullptr;
    PFN_vkCmdDispatch vkCmdDispatch = nullptr;
    PFN_vkCmdPipelineBarrier vkCmdPipelineBarrier = nullptr;
    PFN_vkQueueSubmit vkQueueSubmit = nullptr;
    PFN_vkCreateFence vkCreateFence = nullptr;
    PFN_vkDestroyFence vkDestroyFence = nullptr;
    PFN_vkWaitForFences vkWaitForFences = nullptr;
    PFN_vkResetFences vkResetFences = nullptr;
};

struct Kernel {
    VkDescriptorSetLayout dsl = VK_NULL_HANDLE;
    VkPipelineLayout layout = VK_NULL_HANDLE;
    VkPipeline pipeline = VK_NULL_HANDLE;
};

struct SharedVkDevice {
    VkApi api;
    VkInstance instance = VK_NULL_HANDLE;
    VkPhysicalDevice phys = VK_NULL_HANDLE;
    VkDevice device = VK_NULL_HANDLE;
    VkQueue queue = VK_NULL_HANDLE;
    uint32_t queueFamily = 0;
    VkPhysicalDeviceMemoryProperties memProps{};
    std::string deviceName;
    bool ready = false;
    std::string initError;

    Kernel kSeed, kDiffuse, kReduceHalo, kScatter, kReconstruct, kFinish;
    std::mutex submitLock;

    template<typename T>
    bool loadGlobal(T& fn, const char* name) {
        fn = reinterpret_cast<T>(api.vkGetInstanceProcAddr(nullptr, name));
        return fn != nullptr;
    }
    template<typename T>
    bool loadInst(T& fn, const char* name) {
        fn = reinterpret_cast<T>(api.vkGetInstanceProcAddr(instance, name));
        return fn != nullptr;
    }
    template<typename T>
    bool loadDev(T& fn, const char* name) {
        fn = reinterpret_cast<T>(api.vkGetDeviceProcAddr(device, name));
        return fn != nullptr;
    }

    int findMemoryType(uint32_t typeBits, VkFlags preferred, VkFlags required) const {
        for (uint32_t i = 0; i < memProps.memoryTypeCount; ++i) {
            if ((typeBits & (1u << i)) &&
                (memProps.memoryTypes[i].propertyFlags & (preferred | required)) == (preferred | required)) {
                return int(i);
            }
        }
        for (uint32_t i = 0; i < memProps.memoryTypeCount; ++i) {
            if ((typeBits & (1u << i)) &&
                (memProps.memoryTypes[i].propertyFlags & required) == required) {
                return int(i);
            }
        }
        return -1;
    }

    bool buildKernel(Kernel& out, const uint32_t* code, size_t codeBytes,
                     uint32_t numBindings, uint32_t pushBytes) {
        VkShaderModuleCreateInfo smci{};
        smci.sType = VK_STRUCTURE_TYPE_SHADER_MODULE_CREATE_INFO;
        smci.codeSize = codeBytes;
        smci.pCode = code;
        VkShaderModule mod = VK_NULL_HANDLE;
        if (api.vkCreateShaderModule(device, &smci, nullptr, &mod) != VK_SUCCESS) return false;

        std::vector<VkDescriptorSetLayoutBinding> bindings(numBindings);
        for (uint32_t i = 0; i < numBindings; ++i) {
            bindings[i] = {};
            bindings[i].binding = i;
            bindings[i].descriptorType = VK_DESCRIPTOR_TYPE_STORAGE_BUFFER;
            bindings[i].descriptorCount = 1;
            bindings[i].stageFlags = VK_SHADER_STAGE_COMPUTE_BIT;
        }
        VkDescriptorSetLayoutCreateInfo dslci{};
        dslci.sType = VK_STRUCTURE_TYPE_DESCRIPTOR_SET_LAYOUT_CREATE_INFO;
        dslci.bindingCount = numBindings;
        dslci.pBindings = bindings.data();
        if (api.vkCreateDescriptorSetLayout(device, &dslci, nullptr, &out.dsl) != VK_SUCCESS) {
            api.vkDestroyShaderModule(device, mod, nullptr);
            return false;
        }

        VkPushConstantRange pcr{};
        pcr.stageFlags = VK_SHADER_STAGE_COMPUTE_BIT;
        pcr.offset = 0;
        pcr.size = pushBytes;
        VkPipelineLayoutCreateInfo plci{};
        plci.sType = VK_STRUCTURE_TYPE_PIPELINE_LAYOUT_CREATE_INFO;
        plci.setLayoutCount = 1;
        plci.pSetLayouts = &out.dsl;
        plci.pushConstantRangeCount = pushBytes ? 1u : 0u;
        plci.pPushConstantRanges = pushBytes ? &pcr : nullptr;
        if (api.vkCreatePipelineLayout(device, &plci, nullptr, &out.layout) != VK_SUCCESS) {
            api.vkDestroyShaderModule(device, mod, nullptr);
            return false;
        }

        VkComputePipelineCreateInfo cpci{};
        cpci.sType = VK_STRUCTURE_TYPE_COMPUTE_PIPELINE_CREATE_INFO;
        cpci.stage.sType = VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO;
        cpci.stage.stage = VK_SHADER_STAGE_COMPUTE_BIT;
        cpci.stage.module = mod;
        cpci.stage.pName = "main";
        cpci.layout = out.layout;
        VkResult r = api.vkCreateComputePipelines(device, VK_NULL_HANDLE, 1, &cpci, nullptr, &out.pipeline);
        api.vkDestroyShaderModule(device, mod, nullptr);
        return r == VK_SUCCESS;
    }

    SharedVkDevice() {
#if defined(__APPLE__)
        const char* candidates[] = {
            "/opt/homebrew/opt/vulkan-loader/lib/libvulkan.1.dylib",
            "libvulkan.1.dylib",
            "/opt/homebrew/opt/molten-vk/lib/libMoltenVK.dylib",
            "libMoltenVK.dylib",
        };
#else
        const char* candidates[] = {"libvulkan.so", "libvulkan.so.1"};
#endif
        for (const char* path : candidates) {
            api.lib = dlopen(path, RTLD_NOW | RTLD_LOCAL);
            if (api.lib) break;
        }
        if (!api.lib) { initError = "Vulkan loader unavailable"; return; }
        api.vkGetInstanceProcAddr = reinterpret_cast<PFN_vkGetInstanceProcAddr>(
            dlsym(api.lib, "vkGetInstanceProcAddr"));
        if (!api.vkGetInstanceProcAddr) { initError = "vkGetInstanceProcAddr missing"; return; }

        if (!loadGlobal(api.vkCreateInstance, "vkCreateInstance") ||
            !loadGlobal(api.vkEnumerateInstanceExtensionProperties, "vkEnumerateInstanceExtensionProperties")) {
            initError = "Global Vulkan entry points missing";
            return;
        }

        bool hasPortability = false;
        uint32_t extCount = 0;
        if (api.vkEnumerateInstanceExtensionProperties(nullptr, &extCount, nullptr) == VK_SUCCESS && extCount > 0) {
            std::vector<VkExtensionProperties> exts(extCount);
            if (api.vkEnumerateInstanceExtensionProperties(nullptr, &extCount, exts.data()) == VK_SUCCESS) {
                for (const auto& e : exts) {
                    if (std::strcmp(e.extensionName, "VK_KHR_portability_enumeration") == 0) {
                        hasPortability = true;
                        break;
                    }
                }
            }
        }

        VkApplicationInfo appInfo{};
        appInfo.sType = VK_STRUCTURE_TYPE_APPLICATION_INFO;
        appInfo.pApplicationName = "TrueLinearDNG";
        appInfo.applicationVersion = 1;
        appInfo.pEngineName = "TrueLinearDNG";
        appInfo.engineVersion = 1;
        appInfo.apiVersion = VK_API_VERSION_1_1;

        const char* portabilityExt = "VK_KHR_portability_enumeration";
        VkInstanceCreateInfo ici{};
        ici.sType = VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO;
        ici.pApplicationInfo = &appInfo;
        if (hasPortability) {
            ici.flags = VK_INSTANCE_CREATE_ENUMERATE_PORTABILITY_BIT_KHR;
            ici.enabledExtensionCount = 1;
            ici.ppEnabledExtensionNames = &portabilityExt;
        }
        if (api.vkCreateInstance(&ici, nullptr, &instance) != VK_SUCCESS) {
            initError = "vkCreateInstance failed";
            return;
        }

        if (!loadInst(api.vkDestroyInstance, "vkDestroyInstance") ||
            !loadInst(api.vkEnumeratePhysicalDevices, "vkEnumeratePhysicalDevices") ||
            !loadInst(api.vkGetPhysicalDeviceProperties, "vkGetPhysicalDeviceProperties") ||
            !loadInst(api.vkGetPhysicalDeviceQueueFamilyProperties, "vkGetPhysicalDeviceQueueFamilyProperties") ||
            !loadInst(api.vkGetPhysicalDeviceMemoryProperties, "vkGetPhysicalDeviceMemoryProperties") ||
            !loadInst(api.vkCreateDevice, "vkCreateDevice") ||
            !loadInst(api.vkGetDeviceProcAddr, "vkGetDeviceProcAddr")) {
            initError = "Instance Vulkan entry points missing";
            return;
        }

        uint32_t devCount = 0;
        if (api.vkEnumeratePhysicalDevices(instance, &devCount, nullptr) != VK_SUCCESS || devCount == 0) {
            initError = "No Vulkan physical devices";
            return;
        }
        std::vector<VkPhysicalDevice> devs(devCount);
        api.vkEnumeratePhysicalDevices(instance, &devCount, devs.data());

        int bestScore = -1;
        for (VkPhysicalDevice pd : devs) {
            VkPhysicalDeviceProperties props{};
            api.vkGetPhysicalDeviceProperties(pd, &props);
            if (props.apiVersion < VK_API_VERSION_1_1) continue;
            uint32_t qCount = 0;
            api.vkGetPhysicalDeviceQueueFamilyProperties(pd, &qCount, nullptr);
            std::vector<VkQueueFamilyProperties> qProps(qCount);
            api.vkGetPhysicalDeviceQueueFamilyProperties(pd, &qCount, qProps.data());
            int qIdx = -1;
            for (uint32_t i = 0; i < qCount; ++i) {
                if (qProps[i].queueCount > 0 && (qProps[i].queueFlags & VK_QUEUE_COMPUTE_BIT)) {
                    qIdx = int(i);
                    break;
                }
            }
            if (qIdx < 0) continue;
            int score = 10;
            if (props.deviceType == VK_PHYSICAL_DEVICE_TYPE_DISCRETE_GPU) score = 30;
            else if (props.deviceType == VK_PHYSICAL_DEVICE_TYPE_INTEGRATED_GPU) score = 20;
            else if (props.deviceType == VK_PHYSICAL_DEVICE_TYPE_CPU) score = 1;
            if (score > bestScore) {
                bestScore = score;
                phys = pd;
                queueFamily = uint32_t(qIdx);
                deviceName = props.deviceName;
            }
        }
        if (!phys) { initError = "No Vulkan 1.1+ compute GPU found"; return; }
        api.vkGetPhysicalDeviceMemoryProperties(phys, &memProps);

        float prio = 1.0f;
        VkDeviceQueueCreateInfo qci{};
        qci.sType = VK_STRUCTURE_TYPE_DEVICE_QUEUE_CREATE_INFO;
        qci.queueFamilyIndex = queueFamily;
        qci.queueCount = 1;
        qci.pQueuePriorities = &prio;

        VkDeviceCreateInfo dci{};
        dci.sType = VK_STRUCTURE_TYPE_DEVICE_CREATE_INFO;
        dci.queueCreateInfoCount = 1;
        dci.pQueueCreateInfos = &qci;
        if (api.vkCreateDevice(phys, &dci, nullptr, &device) != VK_SUCCESS) {
            initError = "vkCreateDevice failed";
            return;
        }

        bool ok =
            loadDev(api.vkDestroyDevice, "vkDestroyDevice") &&
            loadDev(api.vkGetDeviceQueue, "vkGetDeviceQueue") &&
            loadDev(api.vkCreateBuffer, "vkCreateBuffer") &&
            loadDev(api.vkDestroyBuffer, "vkDestroyBuffer") &&
            loadDev(api.vkGetBufferMemoryRequirements, "vkGetBufferMemoryRequirements") &&
            loadDev(api.vkAllocateMemory, "vkAllocateMemory") &&
            loadDev(api.vkFreeMemory, "vkFreeMemory") &&
            loadDev(api.vkBindBufferMemory, "vkBindBufferMemory") &&
            loadDev(api.vkMapMemory, "vkMapMemory") &&
            loadDev(api.vkUnmapMemory, "vkUnmapMemory") &&
            loadDev(api.vkCreateShaderModule, "vkCreateShaderModule") &&
            loadDev(api.vkDestroyShaderModule, "vkDestroyShaderModule") &&
            loadDev(api.vkCreateDescriptorSetLayout, "vkCreateDescriptorSetLayout") &&
            loadDev(api.vkDestroyDescriptorSetLayout, "vkDestroyDescriptorSetLayout") &&
            loadDev(api.vkCreatePipelineLayout, "vkCreatePipelineLayout") &&
            loadDev(api.vkDestroyPipelineLayout, "vkDestroyPipelineLayout") &&
            loadDev(api.vkCreateComputePipelines, "vkCreateComputePipelines") &&
            loadDev(api.vkDestroyPipeline, "vkDestroyPipeline") &&
            loadDev(api.vkCreateDescriptorPool, "vkCreateDescriptorPool") &&
            loadDev(api.vkDestroyDescriptorPool, "vkDestroyDescriptorPool") &&
            loadDev(api.vkAllocateDescriptorSets, "vkAllocateDescriptorSets") &&
            loadDev(api.vkUpdateDescriptorSets, "vkUpdateDescriptorSets") &&
            loadDev(api.vkCreateCommandPool, "vkCreateCommandPool") &&
            loadDev(api.vkDestroyCommandPool, "vkDestroyCommandPool") &&
            loadDev(api.vkAllocateCommandBuffers, "vkAllocateCommandBuffers") &&
            loadDev(api.vkResetCommandBuffer, "vkResetCommandBuffer") &&
            loadDev(api.vkBeginCommandBuffer, "vkBeginCommandBuffer") &&
            loadDev(api.vkEndCommandBuffer, "vkEndCommandBuffer") &&
            loadDev(api.vkCmdBindPipeline, "vkCmdBindPipeline") &&
            loadDev(api.vkCmdBindDescriptorSets, "vkCmdBindDescriptorSets") &&
            loadDev(api.vkCmdPushConstants, "vkCmdPushConstants") &&
            loadDev(api.vkCmdDispatch, "vkCmdDispatch") &&
            loadDev(api.vkCmdPipelineBarrier, "vkCmdPipelineBarrier") &&
            loadDev(api.vkQueueSubmit, "vkQueueSubmit") &&
            loadDev(api.vkCreateFence, "vkCreateFence") &&
            loadDev(api.vkDestroyFence, "vkDestroyFence") &&
            loadDev(api.vkWaitForFences, "vkWaitForFences") &&
            loadDev(api.vkResetFences, "vkResetFences");
        if (!ok) { initError = "Device Vulkan entry points missing"; return; }

        api.vkGetDeviceQueue(device, queueFamily, 0, &queue);

        if (!buildKernel(kSeed, vk_spv::k_optics_seed, vk_spv::k_optics_seed_bytes, 3, 24) ||
            !buildKernel(kDiffuse, vk_spv::k_optics_diffuse, vk_spv::k_optics_diffuse_bytes, 2, 16) ||
            !buildKernel(kReduceHalo, vk_spv::k_optics_reduce_halo, vk_spv::k_optics_reduce_halo_bytes, 2, 16) ||
            !buildKernel(kScatter, vk_spv::k_optics_scatter, vk_spv::k_optics_scatter_bytes, 2, 52) ||
            !buildKernel(kReconstruct, vk_spv::k_reconstruct, vk_spv::k_reconstruct_bytes, 4, 44) ||
            !buildKernel(kFinish, vk_spv::k_tile_finish, vk_spv::k_tile_finish_bytes, 6, 92)) {
            initError = "Failed to build Vulkan compute pipelines";
            return;
        }
        ready = true;
    }
};

SharedVkDevice& sharedDevice() {
    static SharedVkDevice instance;
    return instance;
}

struct VkBuf {
    const SharedVkDevice* dev = nullptr;
    VkBuffer buf = VK_NULL_HANDLE;
    VkDeviceMemory mem = VK_NULL_HANDLE;
    VkDeviceSize size = 0;
    void* mapped = nullptr;

    VkBuf() = default;
    VkBuf(const VkBuf&) = delete;
    VkBuf& operator=(const VkBuf&) = delete;
    VkBuf(VkBuf&& o) noexcept
        : dev(o.dev), buf(o.buf), mem(o.mem), size(o.size), mapped(o.mapped) {
        o.buf = VK_NULL_HANDLE; o.mem = VK_NULL_HANDLE; o.mapped = nullptr; o.size = 0;
    }
    VkBuf& operator=(VkBuf&& o) noexcept {
        if (this != &o) {
            reset();
            dev = o.dev; buf = o.buf; mem = o.mem; size = o.size; mapped = o.mapped;
            o.buf = VK_NULL_HANDLE; o.mem = VK_NULL_HANDLE; o.mapped = nullptr; o.size = 0;
        }
        return *this;
    }
    ~VkBuf() { reset(); }

    void reset() {
        if (!dev) return;
        if (mapped) { dev->api.vkUnmapMemory(dev->device, mem); mapped = nullptr; }
        if (buf) { dev->api.vkDestroyBuffer(dev->device, buf, nullptr); buf = VK_NULL_HANDLE; }
        if (mem) { dev->api.vkFreeMemory(dev->device, mem, nullptr); mem = VK_NULL_HANDLE; }
        size = 0;
    }

    bool allocate(const SharedVkDevice& d, size_t bytes, bool hostVisible, bool cached = false) {
        reset();
        dev = &d;
        size = std::max<VkDeviceSize>(16, bytes);
        VkBufferCreateInfo bci{};
        bci.sType = VK_STRUCTURE_TYPE_BUFFER_CREATE_INFO;
        bci.size = size;
        bci.usage = VK_BUFFER_USAGE_STORAGE_BUFFER_BIT;
        bci.sharingMode = VK_SHARING_MODE_EXCLUSIVE;
        if (d.api.vkCreateBuffer(d.device, &bci, nullptr, &buf) != VK_SUCCESS) return false;

        VkMemoryRequirements req{};
        d.api.vkGetBufferMemoryRequirements(d.device, buf, &req);
        VkFlags reqFlags = hostVisible
            ? (VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK_MEMORY_PROPERTY_HOST_COHERENT_BIT)
            : VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT;
        VkFlags prefFlags = hostVisible
            ? (cached ? VK_MEMORY_PROPERTY_HOST_CACHED_BIT : 0)
            : VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT;
        int mt = d.findMemoryType(req.memoryTypeBits, prefFlags, reqFlags);
        if (mt < 0 && !hostVisible) {
            mt = d.findMemoryType(req.memoryTypeBits, 0, VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK_MEMORY_PROPERTY_HOST_COHERENT_BIT);
        }
        if (mt < 0) { reset(); return false; }

        VkMemoryAllocateInfo mai{};
        mai.sType = VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO;
        mai.allocationSize = req.size;
        mai.memoryTypeIndex = uint32_t(mt);
        if (d.api.vkAllocateMemory(d.device, &mai, nullptr, &mem) != VK_SUCCESS) { reset(); return false; }
        if (d.api.vkBindBufferMemory(d.device, buf, mem, 0) != VK_SUCCESS) { reset(); return false; }
        if (hostVisible) {
            if (d.api.vkMapMemory(d.device, mem, 0, size, 0, &mapped) != VK_SUCCESS) { reset(); return false; }
        }
        return true;
    }

    bool upload(const SharedVkDevice& d, const void* src, size_t bytes) {
        if (!allocate(d, bytes, true, false)) return false;
        if (src && bytes) std::memcpy(mapped, src, bytes);
        return true;
    }
};

std::vector<uint32_t> packAxisWords(const Axis& axis) {
    std::vector<uint32_t> words(axis.cells.size() * 15, 0);
    auto f2u = [](float v) {
        uint32_t u = 0;
        std::memcpy(&u, &v, 4);
        return u;
    };
    for (size_t i = 0; i < axis.cells.size(); ++i) {
        const Span& s = axis.cells[i];
        size_t b = i * 15;
        words[b + 0] = uint32_t(s.first);
        words[b + 1] = uint32_t(s.n);
        words[b + 2] = f2u(s.f[0]);
        words[b + 3] = f2u(s.f[1]);
        words[b + 4] = f2u(s.mixed);
        for (int j = 0; j < 2; ++j) {
            size_t k = b + 5 + size_t(j) * 5;
            words[k + 0] = f2u(s.basis[j].left);
            words[k + 1] = f2u(s.basis[j].right);
            words[k + 2] = f2u(s.basis[j].start);
            words[k + 3] = f2u(s.basis[j].end);
            words[k + 4] = f2u(s.basis[j].area);
        }
    }
    return words;
}

void updateDescriptors(const SharedVkDevice& d, VkDescriptorSet set,
                       const std::vector<VkBuf*>& bufs) {
    std::vector<VkDescriptorBufferInfo> infos(bufs.size());
    std::vector<VkWriteDescriptorSet> writes(bufs.size());
    for (size_t i = 0; i < bufs.size(); ++i) {
        infos[i] = {bufs[i]->buf, 0, VK_WHOLE_SIZE};
        writes[i] = {};
        writes[i].sType = VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET;
        writes[i].dstSet = set;
        writes[i].dstBinding = uint32_t(i);
        writes[i].descriptorCount = 1;
        writes[i].descriptorType = VK_DESCRIPTOR_TYPE_STORAGE_BUFFER;
        writes[i].pBufferInfo = &infos[i];
    }
    d.api.vkUpdateDescriptorSets(d.device, uint32_t(writes.size()), writes.data(), 0, nullptr);
}

void cmdBarrier(const SharedVkDevice& d, VkCommandBuffer cmd) {
    VkMemoryBarrier mb{};
    mb.sType = VK_STRUCTURE_TYPE_MEMORY_BARRIER;
    mb.srcAccessMask = VK_ACCESS_SHADER_WRITE_BIT;
    mb.dstAccessMask = VK_ACCESS_SHADER_READ_BIT;
    d.api.vkCmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                               VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                               0, 1, &mb, 0, nullptr, 0, nullptr);
}

struct FinishPC {
    int32_t tileX0, tileY0, tileW, tileH;
    int32_t softW, softH, haloW, haloH;
    float scaleX, scaleY;
    float diffusion, glow, halation;
    int32_t enableOptics;
    int32_t applyGrade;
    int32_t lutEdge;
    int32_t lutEncoded;
    float origR, origG, origB;
    float extR, extG, extB;
};
static_assert(sizeof(FinishPC) == 92);

struct ReconstructPC {
    int32_t srcW, srcH;
    int32_t cellX0, cellY0;
    int32_t cellCountX, cellCountY;
    int32_t tileX0, tileY0;
    int32_t tileW, tileH;
    int32_t mild;
};
static_assert(sizeof(ReconstructPC) == 44);

} // namespace

bool vulkanAvailable() { return sharedDevice().ready; }
std::string vulkanDeviceName() { return sharedDevice().deviceName; }

struct VulkanSession::Impl {
    SharedVkDevice& dev;
    const Plan& plan;
    Settings settings;
    int lutEdge = 0;
    bool lutEncoded = false;
    std::array<float, 3> lutOrigin{0, 0, 0}, lutExtent{1, 1, 1};
    Size softSize{1, 1}, haloSize{1, 1};

    VkBuf srcBuf, xsBuf, ysBuf, lutBuf;
    VkBuf softBuf, glowBuf, haloBuf;
    VkBuf tileLinearBuf, tileOutBuf;

    VkDescriptorPool descPool = VK_NULL_HANDLE;
    VkDescriptorSet dsReconstruct = VK_NULL_HANDLE;
    VkDescriptorSet dsFinish = VK_NULL_HANDLE;
    VkCommandPool cmdPool = VK_NULL_HANDLE;
    VkCommandBuffer cmdBuf = VK_NULL_HANDLE;
    VkFence fence = VK_NULL_HANDLE;
    mutable std::mutex tileLock;

    Impl(SharedVkDevice& d, const Plan& p, const Settings& s)
        : dev(d), plan(p), settings(s) {}

    ~Impl() {
        if (fence) dev.api.vkDestroyFence(dev.device, fence, nullptr);
        if (cmdPool) dev.api.vkDestroyCommandPool(dev.device, cmdPool, nullptr);
        if (descPool) dev.api.vkDestroyDescriptorPool(dev.device, descPool, nullptr);
    }

    bool submitAndWait() const {
        VkSubmitInfo si{};
        si.sType = VK_STRUCTURE_TYPE_SUBMIT_INFO;
        si.commandBufferCount = 1;
        si.pCommandBuffers = &cmdBuf;
        std::lock_guard<std::mutex> guard(dev.submitLock);
        if (dev.api.vkResetFences(dev.device, 1, &fence) != VK_SUCCESS) return false;
        if (dev.api.vkQueueSubmit(dev.queue, 1, &si, fence) != VK_SUCCESS) return false;
        return dev.api.vkWaitForFences(dev.device, 1, &fence, VK_TRUE, ~0ULL) == VK_SUCCESS;
    }

    bool runOptics(Size srcSize, const Progress& progress) {
        auto reduce = [](Size n, int f) { return Size{(n.w + f - 1) / f, (n.h + f - 1) / f}; };
        Size fineSize = reduce(srcSize, 2);
        softSize = reduce(srcSize, 4);
        haloSize = reduce(srcSize, 8);

        VkBuf fineBuf, tmpBuf;
        if (!fineBuf.allocate(dev, fineSize.n() * 8, false) ||
            !softBuf.allocate(dev, softSize.n() * 8, false) ||
            !glowBuf.allocate(dev, softSize.n() * 8, false) ||
            !haloBuf.allocate(dev, haloSize.n() * 8, false) ||
            !tmpBuf.allocate(dev, softSize.n() * 8, false)) {
            return false;
        }

        VkDescriptorPoolSize dps{VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, 20};
        VkDescriptorPoolCreateInfo dpci{};
        dpci.sType = VK_STRUCTURE_TYPE_DESCRIPTOR_POOL_CREATE_INFO;
        dpci.maxSets = 8;
        dpci.poolSizeCount = 1;
        dpci.pPoolSizes = &dps;
        VkDescriptorPool optPool = VK_NULL_HANDLE;
        if (dev.api.vkCreateDescriptorPool(dev.device, &dpci, nullptr, &optPool) != VK_SUCCESS) return false;
        struct PoolGuard {
            const SharedVkDevice& d; VkDescriptorPool p;
            ~PoolGuard() { d.api.vkDestroyDescriptorPool(d.device, p, nullptr); }
        } poolGuard{dev, optPool};

        auto allocSet = [&](VkDescriptorSetLayout dsl) -> VkDescriptorSet {
            VkDescriptorSetAllocateInfo ai{};
            ai.sType = VK_STRUCTURE_TYPE_DESCRIPTOR_SET_ALLOCATE_INFO;
            ai.descriptorPool = optPool;
            ai.descriptorSetCount = 1;
            ai.pSetLayouts = &dsl;
            VkDescriptorSet set = VK_NULL_HANDLE;
            if (dev.api.vkAllocateDescriptorSets(dev.device, &ai, &set) != VK_SUCCESS) return VK_NULL_HANDLE;
            return set;
        };

        VkDescriptorSet dsSeed = allocSet(dev.kSeed.dsl);
        VkDescriptorSet dsDiff = allocSet(dev.kDiffuse.dsl);
        VkDescriptorSet dsHalo = allocSet(dev.kReduceHalo.dsl);
        VkDescriptorSet dsGlowH = allocSet(dev.kScatter.dsl);
        VkDescriptorSet dsGlowV = allocSet(dev.kScatter.dsl);
        VkDescriptorSet dsHaloH = allocSet(dev.kScatter.dsl);
        VkDescriptorSet dsHaloV = allocSet(dev.kScatter.dsl);
        if (!dsSeed || !dsDiff || !dsHalo || !dsGlowH || !dsGlowV || !dsHaloH || !dsHaloV) return false;

        updateDescriptors(dev, dsSeed, {&srcBuf, &fineBuf, &glowBuf});
        updateDescriptors(dev, dsDiff, {&fineBuf, &softBuf});
        updateDescriptors(dev, dsHalo, {&glowBuf, &haloBuf});
        updateDescriptors(dev, dsGlowH, {&glowBuf, &tmpBuf});
        updateDescriptors(dev, dsGlowV, {&tmpBuf, &glowBuf});
        updateDescriptors(dev, dsHaloH, {&haloBuf, &tmpBuf});
        updateDescriptors(dev, dsHaloV, {&tmpBuf, &haloBuf});

        report(progress, 2);
        dev.api.vkResetCommandBuffer(cmdBuf, 0);
        VkCommandBufferBeginInfo bi{};
        bi.sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO;
        bi.flags = VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT;
        if (dev.api.vkBeginCommandBuffer(cmdBuf, &bi) != VK_SUCCESS) return false;

        // 1. Seed fine (1/2) & glow (1/4)
        int32_t pcSeed[6] = {srcSize.w, srcSize.h, fineSize.w, fineSize.h, softSize.w, softSize.h};
        dev.api.vkCmdBindPipeline(cmdBuf, VK_PIPELINE_BIND_POINT_COMPUTE, dev.kSeed.pipeline);
        dev.api.vkCmdBindDescriptorSets(cmdBuf, VK_PIPELINE_BIND_POINT_COMPUTE, dev.kSeed.layout, 0, 1, &dsSeed, 0, nullptr);
        dev.api.vkCmdPushConstants(cmdBuf, dev.kSeed.layout, VK_SHADER_STAGE_COMPUTE_BIT, 0, sizeof(pcSeed), pcSeed);
        dev.api.vkCmdDispatch(cmdBuf, uint32_t((softSize.w + 7) / 8), uint32_t((softSize.h + 7) / 8), 1);
        cmdBarrier(dev, cmdBuf);

        // 2. Diffuse fine -> soft
        int32_t pcDiff[4] = {fineSize.w, fineSize.h, softSize.w, softSize.h};
        dev.api.vkCmdBindPipeline(cmdBuf, VK_PIPELINE_BIND_POINT_COMPUTE, dev.kDiffuse.pipeline);
        dev.api.vkCmdBindDescriptorSets(cmdBuf, VK_PIPELINE_BIND_POINT_COMPUTE, dev.kDiffuse.layout, 0, 1, &dsDiff, 0, nullptr);
        dev.api.vkCmdPushConstants(cmdBuf, dev.kDiffuse.layout, VK_SHADER_STAGE_COMPUTE_BIT, 0, sizeof(pcDiff), pcDiff);
        dev.api.vkCmdDispatch(cmdBuf, uint32_t((softSize.w + 7) / 8), uint32_t((softSize.h + 7) / 8), 1);

        // 3. Reduce glow.a -> halo (1/8)
        int32_t pcHalo[4] = {softSize.w, softSize.h, haloSize.w, haloSize.h};
        dev.api.vkCmdBindPipeline(cmdBuf, VK_PIPELINE_BIND_POINT_COMPUTE, dev.kReduceHalo.pipeline);
        dev.api.vkCmdBindDescriptorSets(cmdBuf, VK_PIPELINE_BIND_POINT_COMPUTE, dev.kReduceHalo.layout, 0, 1, &dsHalo, 0, nullptr);
        dev.api.vkCmdPushConstants(cmdBuf, dev.kReduceHalo.layout, VK_SHADER_STAGE_COMPUTE_BIT, 0, sizeof(pcHalo), pcHalo);
        dev.api.vkCmdDispatch(cmdBuf, uint32_t((haloSize.w + 7) / 8), uint32_t((haloSize.h + 7) / 8), 1);
        cmdBarrier(dev, cmdBuf);

        // 4. Separable Gaussian scatter (sigma = 3, radius = 8)
        struct ScatterPC { int32_t w, h, dx, dy; float weights[9]; } spc{};
        float mass = 0.f;
        for (int i = 0; i <= 8; ++i) {
            spc.weights[i] = std::exp(-float(i * i) / 18.f);
            mass += spc.weights[i];
        }
        mass = 2.f * mass - spc.weights[0];
        for (float& w : spc.weights) w /= mass;

        auto dispatchScatter = [&](Size sz, VkDescriptorSet dsH, VkDescriptorSet dsV) {
            dev.api.vkCmdBindPipeline(cmdBuf, VK_PIPELINE_BIND_POINT_COMPUTE, dev.kScatter.pipeline);
            spc.w = sz.w; spc.h = sz.h; spc.dx = 1; spc.dy = 0;
            dev.api.vkCmdBindDescriptorSets(cmdBuf, VK_PIPELINE_BIND_POINT_COMPUTE, dev.kScatter.layout, 0, 1, &dsH, 0, nullptr);
            dev.api.vkCmdPushConstants(cmdBuf, dev.kScatter.layout, VK_SHADER_STAGE_COMPUTE_BIT, 0, sizeof(spc), &spc);
            dev.api.vkCmdDispatch(cmdBuf, uint32_t((sz.w + 7) / 8), uint32_t((sz.h + 7) / 8), 1);
            cmdBarrier(dev, cmdBuf);

            spc.dx = 0; spc.dy = 1;
            dev.api.vkCmdBindDescriptorSets(cmdBuf, VK_PIPELINE_BIND_POINT_COMPUTE, dev.kScatter.layout, 0, 1, &dsV, 0, nullptr);
            dev.api.vkCmdPushConstants(cmdBuf, dev.kScatter.layout, VK_SHADER_STAGE_COMPUTE_BIT, 0, sizeof(spc), &spc);
            dev.api.vkCmdDispatch(cmdBuf, uint32_t((sz.w + 7) / 8), uint32_t((sz.h + 7) / 8), 1);
            cmdBarrier(dev, cmdBuf);
        };

        if (settings.glow > 0.f) dispatchScatter(softSize, dsGlowH, dsGlowV);
        if (settings.halation > 0.f) dispatchScatter(haloSize, dsHaloH, dsHaloV);

        if (dev.api.vkEndCommandBuffer(cmdBuf) != VK_SUCCESS) return false;
        if (!submitAndWait()) return false;
        report(progress, 12);
        return true;
    }

    void renderSubTile(Box sub, Half4* dst, int stride, Stage stage) const {
        const int cellX0 = plan.xs.cellFor[sub.x0];
        const int cellX1 = plan.xs.cellFor[sub.x1 - 1];
        const int cellY0 = plan.ys.cellFor[sub.y0];
        const int cellY1 = plan.ys.cellFor[sub.y1 - 1];
        const int cellCountX = cellX1 - cellX0 + 1;
        const int cellCountY = cellY1 - cellY0 + 1;

        ReconstructPC rpc{
            plan.src.w, plan.src.h,
            cellX0, cellY0, cellCountX, cellCountY,
            sub.x0, sub.y0, sub.w(), sub.h(),
            settings.mild ? 1 : 0
        };
        FinishPC fpc{
            sub.x0, sub.y0, sub.w(), sub.h(),
            softSize.w, softSize.h, haloSize.w, haloSize.h,
            float(plan.src.w) / float(plan.dst.w),
            float(plan.src.h) / float(plan.dst.h),
            settings.diffusion, settings.glow, settings.halation,
            settings.optical() ? 1 : 0,
            stage == Stage::Graded ? 1 : 0,
            lutEdge,
            lutEncoded ? 1 : 0,
            lutOrigin[0], lutOrigin[1], lutOrigin[2],
            lutExtent[0], lutExtent[1], lutExtent[2]
        };

        dev.api.vkResetCommandBuffer(cmdBuf, 0);
        VkCommandBufferBeginInfo bi{};
        bi.sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO;
        bi.flags = VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT;
        require(dev.api.vkBeginCommandBuffer(cmdBuf, &bi) == VK_SUCCESS, "Vulkan begin command buffer failed");

        dev.api.vkCmdBindPipeline(cmdBuf, VK_PIPELINE_BIND_POINT_COMPUTE, dev.kReconstruct.pipeline);
        dev.api.vkCmdBindDescriptorSets(cmdBuf, VK_PIPELINE_BIND_POINT_COMPUTE, dev.kReconstruct.layout, 0, 1, &dsReconstruct, 0, nullptr);
        dev.api.vkCmdPushConstants(cmdBuf, dev.kReconstruct.layout, VK_SHADER_STAGE_COMPUTE_BIT, 0, sizeof(rpc), &rpc);
        dev.api.vkCmdDispatch(cmdBuf, uint32_t((cellCountX + 7) / 8), uint32_t((cellCountY + 7) / 8), 1);

        const bool needFinish = settings.optical() || stage == Stage::Graded;
        if (needFinish) {
            cmdBarrier(dev, cmdBuf);
            dev.api.vkCmdBindPipeline(cmdBuf, VK_PIPELINE_BIND_POINT_COMPUTE, dev.kFinish.pipeline);
            dev.api.vkCmdBindDescriptorSets(cmdBuf, VK_PIPELINE_BIND_POINT_COMPUTE, dev.kFinish.layout, 0, 1, &dsFinish, 0, nullptr);
            dev.api.vkCmdPushConstants(cmdBuf, dev.kFinish.layout, VK_SHADER_STAGE_COMPUTE_BIT, 0, sizeof(fpc), &fpc);
            dev.api.vkCmdDispatch(cmdBuf, uint32_t((sub.w() + 7) / 8), uint32_t((sub.h() + 7) / 8), 1);
        }

        require(dev.api.vkEndCommandBuffer(cmdBuf) == VK_SUCCESS, "Vulkan end command buffer failed");
        require(submitAndWait(), "Vulkan tile submission failed");

        const auto* src = static_cast<const Half4*>(needFinish ? tileOutBuf.mapped : tileLinearBuf.mapped);
        for (int y = 0; y < sub.h(); ++y) {
            std::memcpy(dst + size_t(y) * stride, src + size_t(y) * sub.w(), size_t(sub.w()) * sizeof(Half4));
        }
    }
};

VulkanSession::VulkanSession(std::unique_ptr<Impl> p) : impl(std::move(p)) {}
VulkanSession::~VulkanSession() = default;

std::unique_ptr<VulkanSession> VulkanSession::tryCreate(
    const Source& source,
    const Look& look,
    const Plan& plan,
    const Settings& settings,
    const Progress& progress,
    std::string* errorOut
) {
    auto& dev = sharedDevice();
    if (!dev.ready) {
        if (errorOut) *errorOut = dev.initError;
        return nullptr;
    }

    auto impl = std::make_unique<Impl>(dev, plan, settings);
    impl->lutEdge = look.dimension();
    impl->lutEncoded = look.isEncoded();
    impl->lutOrigin = look.lutOrigin();
    impl->lutExtent = look.lutExtent();

    VkCommandPoolCreateInfo cpci{};
    cpci.sType = VK_STRUCTURE_TYPE_COMMAND_POOL_CREATE_INFO;
    cpci.flags = VK_COMMAND_POOL_CREATE_RESET_COMMAND_BUFFER_BIT;
    cpci.queueFamilyIndex = dev.queueFamily;
    if (dev.api.vkCreateCommandPool(dev.device, &cpci, nullptr, &impl->cmdPool) != VK_SUCCESS) {
        if (errorOut) *errorOut = "vkCreateCommandPool failed";
        return nullptr;
    }

    VkCommandBufferAllocateInfo cbai{};
    cbai.sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO;
    cbai.commandPool = impl->cmdPool;
    cbai.level = VK_COMMAND_BUFFER_LEVEL_PRIMARY;
    cbai.commandBufferCount = 1;
    if (dev.api.vkAllocateCommandBuffers(dev.device, &cbai, &impl->cmdBuf) != VK_SUCCESS) {
        if (errorOut) *errorOut = "vkAllocateCommandBuffers failed";
        return nullptr;
    }

    VkFenceCreateInfo fci{};
    fci.sType = VK_STRUCTURE_TYPE_FENCE_CREATE_INFO;
    if (dev.api.vkCreateFence(dev.device, &fci, nullptr, &impl->fence) != VK_SUCCESS) {
        if (errorOut) *errorOut = "vkCreateFence failed";
        return nullptr;
    }

    const auto xsWords = packAxisWords(plan.xs);
    const auto ysWords = packAxisWords(plan.ys);
    const size_t maxTileBytes = size_t(kMaxTileW) * size_t(kMaxTileH) * sizeof(Half4);
    const float dummyLut[4] = {0, 0, 0, 0};
    const void* lutPtr = look.entries().empty() ? static_cast<const void*>(dummyLut) : static_cast<const void*>(look.entries().data());
    const size_t lutBytes = look.entries().empty() ? sizeof(dummyLut) : look.entries().size() * sizeof(RGB);

    if (!impl->srcBuf.upload(dev, source.image.pixels.data(), source.image.pixels.size() * sizeof(Half4)) ||
        !impl->xsBuf.upload(dev, xsWords.data(), xsWords.size() * sizeof(uint32_t)) ||
        !impl->ysBuf.upload(dev, ysWords.data(), ysWords.size() * sizeof(uint32_t)) ||
        !impl->lutBuf.upload(dev, lutPtr, lutBytes) ||
        !impl->tileLinearBuf.allocate(dev, maxTileBytes, true, true) ||
        !impl->tileOutBuf.allocate(dev, maxTileBytes, true, true)) {
        if (errorOut) *errorOut = "Vulkan buffer allocation failed";
        return nullptr;
    }

    if (settings.optical()) {
        if (!impl->runOptics(source.image.size, progress)) {
            if (errorOut) *errorOut = "Vulkan optical stage failed";
            return nullptr;
        }
    } else {
        if (!impl->softBuf.allocate(dev, 16, false) ||
            !impl->glowBuf.allocate(dev, 16, false) ||
            !impl->haloBuf.allocate(dev, 16, false)) {
            if (errorOut) *errorOut = "Vulkan dummy optics buffer allocation failed";
            return nullptr;
        }
        report(progress, 12);
    }

    VkDescriptorPoolSize dps{VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, 12};
    VkDescriptorPoolCreateInfo dpci{};
    dpci.sType = VK_STRUCTURE_TYPE_DESCRIPTOR_POOL_CREATE_INFO;
    dpci.maxSets = 2;
    dpci.poolSizeCount = 1;
    dpci.pPoolSizes = &dps;
    if (dev.api.vkCreateDescriptorPool(dev.device, &dpci, nullptr, &impl->descPool) != VK_SUCCESS) {
        if (errorOut) *errorOut = "vkCreateDescriptorPool failed";
        return nullptr;
    }

    VkDescriptorSetLayout layouts[2] = {dev.kReconstruct.dsl, dev.kFinish.dsl};
    VkDescriptorSet sets[2] = {VK_NULL_HANDLE, VK_NULL_HANDLE};
    VkDescriptorSetAllocateInfo dsai{};
    dsai.sType = VK_STRUCTURE_TYPE_DESCRIPTOR_SET_ALLOCATE_INFO;
    dsai.descriptorPool = impl->descPool;
    dsai.descriptorSetCount = 2;
    dsai.pSetLayouts = layouts;
    if (dev.api.vkAllocateDescriptorSets(dev.device, &dsai, sets) != VK_SUCCESS) {
        if (errorOut) *errorOut = "vkAllocateDescriptorSets failed";
        return nullptr;
    }
    impl->dsReconstruct = sets[0];
    impl->dsFinish = sets[1];

    updateDescriptors(dev, impl->dsReconstruct, {&impl->srcBuf, &impl->tileLinearBuf, &impl->xsBuf, &impl->ysBuf});
    updateDescriptors(dev, impl->dsFinish, {&impl->tileLinearBuf, &impl->tileOutBuf, &impl->softBuf, &impl->glowBuf, &impl->haloBuf, &impl->lutBuf});

    return std::unique_ptr<VulkanSession>(new VulkanSession(std::move(impl)));
}

void VulkanSession::renderTile(Box sensorArea, Half4* dst, int stride, Stage stage) const {
    std::lock_guard<std::mutex> guard(impl->tileLock);
    for (int y = sensorArea.y0; y < sensorArea.y1; y += kMaxTileH) {
        const int y1 = std::min(y + kMaxTileH, sensorArea.y1);
        for (int x = sensorArea.x0; x < sensorArea.x1; x += kMaxTileW) {
            const int x1 = std::min(x + kMaxTileW, sensorArea.x1);
            Box sub{x, y, x1, y1};
            Half4* outPtr = dst + size_t(y - sensorArea.y0) * stride + (x - sensorArea.x0);
            impl->renderSubTile(sub, outPtr, stride, stage);
        }
    }
}

} // namespace tl
