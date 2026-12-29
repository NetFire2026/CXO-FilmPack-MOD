// SPDX-License-Identifier: MIT
#pragma once
#include "look.hpp"
#include <memory>
#include <string>

namespace tl {
struct Settings;
enum class Stage;

/// Returns true if a Vulkan 1.1+ compute-capable GPU is available at runtime
/// (loaded dynamically via dlopen("libvulkan.so") on Android or MoltenVK on macOS).
bool vulkanAvailable();

/// Returns the detected Vulkan physical device name, or empty string if unavailable.
std::string vulkanDeviceName();

/// Tile-streaming Vulkan 1.1 compute session owned by one `tl::Pipeline` instance.
/// Never allocates a full-frame 24MP or 48MP GPU buffer; reuses bounded tile scratch buffers.
class VulkanSession {
public:
    ~VulkanSession();
    static std::unique_ptr<VulkanSession> tryCreate(
        const Source& source,
        const Look& look,
        const Plan& plan,
        const Settings& settings,
        const Progress& progress,
        std::string* errorOut = nullptr
    );

    /// Renders one sensor-order tile (max 576x320 per dispatch chunk) into `dst`.
    void renderTile(Box sensorArea, Half4* dst, int stride, Stage stage) const;

private:
    struct Impl;
    std::unique_ptr<Impl> impl;
    explicit VulkanSession(std::unique_ptr<Impl> p);
};

} // namespace tl
