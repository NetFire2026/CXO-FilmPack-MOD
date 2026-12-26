<div align="center">

# CXO FilmPack

### 从 RAW 开始，把照片留在胶片里。

Android 胶片照片编辑器 · RAW 显影 · 颗粒 · 后处理

[![Release](https://img.shields.io/github/v/release/NetFire2026/CXO-FilmPack-MOD?color=b89965&label=版本)](https://github.com/NetFire2026/CXO-FilmPack-MOD/releases/latest)
![Android](https://img.shields.io/badge/Android-8.0%2B-729678)
![Kotlin](https://img.shields.io/badge/Kotlin-NDK-967db4)
[![License](https://img.shields.io/badge/许可-禁止商用-a57762)](LICENSE)

**[下载 MOD 1.2.3](https://github.com/NetFire2026/CXO-FilmPack-MOD/releases/latest)** · [English](README.en.md) · [更新记录](https://github.com/NetFire2026/CXO-FilmPack-MOD/releases) · [反馈问题](https://github.com/NetFire2026/CXO-FilmPack-MOD/issues)

在 Android 上给照片加入胶片色彩与颗粒。从相机 RAW 开始显影，也可以直接编辑 JPEG、PNG 和 HEIC。照片在设备上处理，无需上传。

</div>

## 可以做什么

- **图库与批量**：从相册或文件选择多张照片，每张独立保存设置；复制、粘贴或同步配方，按各图设置批量导出。
- **胶片色彩**：153 项胶片与风格，支持搜索、收藏、横向切换和 0–200 强度调整；0 为无胶片效果，独立调整与颗粒仍然保留。
- **RAW 显影**：保留相机线性数据，结合机身标定、白平衡、色彩矩阵与 RAW 胶片曲线处理。
- **Apple ProRAW**：使用 DNG 内嵌 profile，进入独立的线性显影路径，再接 RAW 胶片核心。
- **颗粒与调色**：99 种内置颗粒；曝光、白平衡、色彩与曲线在胶片之前处理，边缘效果留在输出末端。后处理面板按光效、颜色、曲线和边缘分组。
- **预览与比较**：调整时快速预览，松手后生成精确终帧；按住比较原图、捏合缩放、双击复位，未缩放时左右滑动切图，可显示预览直方图。
- **保存**：JPEG（质量 1–100）或无压缩 RGB8 TIFF，可保留原尺寸或缩小输出；Android 10+ 可直接保存到系统相册，也可选择文件目录。

# **CXO FilmPack MOD 基于 CXO Film Pack 修改内容**
CXO Film Pack：https://github.com/Macchen666816/CXO-FilmPack

## 一、核心性能：从"单线程慢慢算"到"多核并行 + 全链下沉 C++/NEON"

| 环节 | 原版的方式 | MOD 的改进 | 实测提升 |
|---|---|---|---|
| RAW 解码 | LibRaw 单线程解码 | 引入 FlashRaw（Rust 解码器）+ 多核调度 | 冷解码 1185→817ms（**1.45–1.91×**），横滑下一张 **1.51×** |
| 批量导出 | 仅用 4 个核，逐行串行计算 | 8 核 + 细粒度分片（快核多领任务，消除长尾） | 批量 15 张 RAW 120.9s→51.8s（**2.33×**）；ProRAW 单张 4.7s→2.6s（**1.78×**） |
| 胶片色彩内核 | Kotlin 纯软件逐像素计算 | 下沉 C++ + NEON 向量化（4 像素一批） | 内核 **4.48×**，端到端 -27.7% |
| JPEG 导出源解码 | 每条带从头熵解码（48MP 大图约等于重复解码 12 次 ≈ 4s） | 单遍流式解码（vendored libjpeg-turbo） | readMs **8–13×**，大图导出省 4–5s |
| 缩放重采样 | Kotlin 逐像素 + 每像素 64 位除法 | C++/NEON 位精确移植 | **5.4–7.1×** |
| 预览渲染 | 串行单线程 | 并行分块（独立句柄、逐位一致 parity 验证） | 预览帧 236→93ms（**2.5–2.9×**） |
| 1:1 细节放大 | 无真正的 1:1 | 新增瓦片渲染 `DetailTile` + 并行化 | 视口内平移 0ms，瓦片 **~3×** |
| JPEG 编码 | 读完才编码（串行） | 生产者-消费者流水线（push 双线程） | 满载时完全隐藏编码耗时 |
| TIFF/IO | 1.2 万次小写 | 256KB 缓冲顺序写 | 显著降低 IO 占比 |

## 二、图库体验：瀑布流布局 + 三层缓存 + 秒开

**瀑布流（流式）布局**：图库磁贴按照片原始宽高比显示、高度错落（类 Google Photos），与方格模式可切换。原版图库仅为等比方格，RAW 竖图/横图混排时视觉割裂。

**三层缓存体系**（原版只有一层易失效的内存位图缓存）：

| 层级 | 内容 | 效果 |
|---|---|---|
| L1 内存 | 图库缩略图 64MB LRU 位图缓存 + RAW 预览 1280 网格缓存 | 场景采样 253ms→**17ms**；滑动不重算 |
| L2 磁盘缩略图 | 360px 缩略图文件缓存（带失效自愈与孤儿清理） | 二次启动命中 **34–36ms** |
| L3 磁盘预览 | `previewCache`：1280 栅格 RGB16 以 JPEG-95 落盘，键为内容身份（uri+size+mtime），安装版本变更自动整体失效 | 缓存写入 380→**17ms**、占用约 1/5；**重复打开同一张 1.19s→0s**，A→B→A 切回同样 0s |

配套改进：
- **RAW 内嵌 JPEG 秒开占位**：首次打开 RAW（缓存未命中）先用机身内嵌 JPEG（长边 1600px）约 0.1–0.3s 上屏并显示「正在解码 RAW…」，完整解码后自动替换；
- **批量导入黑块修复**：第三方文件管理器导入时缩略图优先走内嵌 JPEG（0.4–5s/张 → 瞬时），不再串行全解码；
- 图库缩略图从不请求、横屏瀑布流空白、旧配方回滚等一批布局层 bug 修复。

## 三、格式支持：MOD 几乎全吃

- 任意厂商 **DNG** 通用兜底（Google/Pixel 等原本直接打不开）；
- **Project Indigo DNG** 完整渲染（RGBTables、语义蒙版、tone curve 对齐官方 DNG SDK 1.7.1）；
- **JPEG XL ProRAW**（vendor libjxl 0.11.2，DNG SDK 链路打通）；
- **单色 DNG**（徕卡 Q3 43 等 colors==1，60MP 黑白真实 RAW）；
- **GPR**（GoPro，经 FlashRaw 解码）；
- **64MP 解禁**（索尼 A7R IV/V），LibRaw 内存上限 768→2048MB，>50MP 解码前自动内存瘦身；
- 有损 DNG 三种形态全打通（含 HueSat/Look）；
- **两档 RAW 回退**：解码器搞不定的 RAW 依次降级为 sRGB 桥真实像素 / 内嵌 JPEG，保证"能导入就能套胶片"，不再直接报错。

## 四、画质与正确性修复

- 12bit 数据装 16bit 容器导致 DNG **整体偏暗 16 倍**的修复；
- Indigo 胶片**过曝**修复（sensor 阶段锚定 -0.7EV，两族文件实测收敛）；
- DNG 亮度对齐原生 ARW/NEF（Lightroom 参照标定，MAD 0.048）；
- EXIF 方向 **8 方向镜像**逐像素验算修复；透明像素改**线性光域**混色；缩放改线性光均值；JPEG 导出**补写 ICC**（APP2）；
- DNG tone curve 高光 overrange 对齐 DNG SDK（不再无条件钳掉 >1 高光）。

## 五、稳定性与安全

- **解码进程隔离沙箱**：RAW 解码挪入独立 `:rawsandbox` 进程（同 UID 私有进程，非 `isolatedProcess`；内嵌 JPEG 提取同样经沙箱——路径传输，不二次拷贝源文件，沙箱不可用时回退主进程；JPEG 源解码仍在主进程），native 崩溃（SIGSEGV）不再杀主应用，自动重绑重试（真机 4/4：崩溃存活、输出 MD5 与进程内一致、取消经 binder 传播）；
- ProRAW 拒绝路径二次释放崩溃、缩略图黑屏、R8 混淆致 JNI 回调失效等十余个崩溃点修复；
- 隐私：diag.log **URI/GPS 脱敏**，Release 默认不落盘；GPS 日志改 present/absent；
- FlashRaw 预编译库**源码化**（可审计，59 项符号基线校验）；stable 开启 R8 minify+shrink（330→308MB）；CI + libFuzzer harness（色彩内核/重采样/胶片内核/JPEG 源）。

![MOD](assets/MOD.webp)

## 安装

在 [Releases](https://github.com/NetFire2026/CXO-FilmPack-MOD/releases/latest) 下载最新 MOD 版 APK（`CXO-FilmPack-MOD-1.2.3-*.apk`），允许安装来自该来源的应用后打开。MOD 包名为 `dev.cxo.filmpack.mod`，可与官方版（`dev.cxo.filmpack.app`）并存安装；从旧 MOD 版覆盖升级保留应用数据。

APK 已内置颗粒资源，日常使用无需另装资源包。图库记录原图位置和编辑配方，原文件需保留在授权位置；它不会复制或备份原图。

建议在内存和存储空间充足时处理高像素 RAW。首次解码通常比后续切换胶片耗时，底部会显示处理进度、耗时和错误信息。

## 格式与兼容性

| 输入                                                      | 支持情况                                                                                                                          |
| --------------------------------------------------------- | --------------------------------------------------------------------------------------------------------------------------------- |
| JPEG / PNG                                                | 直接进入照片编辑流程                                                                                                              |
| 相机 RAW                                                  | 需要 LibRaw 支持该文件模式，并具有对应机身和胶片适配规则。**无对应机身规则则依次降级为 sRGB 桥真实像素 / 内嵌 JPEG 进入滤镜管线** |
| **各类DNG** (包括 Google DNG / Apple ProRAW / Indigo 等） | 三通道 Linear DNG（含 JPEG XL 压缩，libjxl 0.11.2 解码）；有损 DNG 支持 HueSat/Look 表                                            |
| HEIC                                                      | Android 9.0 及以上尝试系统解码，内部转换为 8 位 sRGB JPEG 后处理                                                                  |

正式 APK 是四 ABI 通用包，实际包含 `arm64-v8a`、`armeabi-v7a`、`x86` 和 `x86_64`，Android 会按设备自动选择对应 ABI。导出为 SDR sRGB；TIFF 为 8 位 RGB，不提供 16 位或 HDR 输出。153 项胶片与风格中有 7 项实验模型。


## 构建与项目结构

项目使用 Kotlin、Android NDK 和 CMake。推荐使用 Android Studio 自带 JBR，SDK / NDK 版本以 Gradle 配置为准。

首次构建前，从 Release 下载 `native-grain8-v1.cxograinpack`，放到项目根目录的 `releases/` 下。该资源包不存入 Git。

RAW 回退解码器另需 `app/src/main/cpp/vendor/flashraw/<abi>/libraw.a`，`arm64-v8a`、`armeabi-v7a`、`x86`、`x86_64` 各一份：由 [flashraw](https://github.com/ybouane/flashraw) 的 `flashraw-libraw-compat` crate 按 Android 目标交叉编译得到的静态库，与 `vendor/flashraw/include` 里的头文件出自同一份源码。四个文件共约 0.5 GB，同样不存入 Git；缺少时 CMake 在配置阶段就会报错。

```sh
# 日常开发，无需正式签名密钥
./gradlew :app:assembleDebug

# 核心验证
./gradlew :core:check

# 正式版：先配置自己的签名
./gradlew :app:assembleStable
```

| 目录 | 内容 |
| --- | --- |
| `app` | 编辑界面、导入与保存、RAW / HEIC 桥接及原生代码 |
| `core` | 胶片、RAW、颗粒、色彩管理与后处理算法 |
| `android-adapter` | Android 图像与平台接口 |
| `glass-catalog` | 玻璃界面组件 |
| `docs` | 技术记录与演示图片 |

正式版输出位于 `app/build/outputs/apk/stable/app-stable.apk`。签名配置见 [发布说明](release/README.md)；密钥与密码不随仓库提供。`stable` 是唯一正式发布线，`preview` / `publicBeta` 已归档。

部分数值验证依赖开发机上的原版对照证据，克隆仓库后执行完整 `:core:check` 需要对应研究数据；应用构建不要求运行这些验证。

## 协议与致谢

本项目原创代码和材料采用[非商业使用协议](LICENSE)，**禁止未经授权的商业使用**。这是源码可查看的非商业许可，不属于 OSI 开放源代码许可。第三方依赖和资源仍遵循各自协议，详见 [THIRD_PARTY_NOTICES](THIRD_PARTY_NOTICES)。

CXO FilmPack 是基于 DxO FilmPack 8 逆向研究的独立 Android 项目，与 DxO 无隶属关系。胶片名称、商标和第三方资源归各自权利人所有。

使用了 LibRaw、Adobe DNG SDK、libjpeg-turbo、Little CMS 及 Backdrop 等项目。This software is based in part on the work of the Independent JPEG Group.