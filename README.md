<div align="center">

# CXO FilmPack MOD

### 从 RAW 开始，把照片留在胶片里。

Android 胶片照片编辑器 · RAW 显影 · 颗粒 · 后处理

[![Release](https://img.shields.io/github/v/release/NetFire2026/CXO-FilmPack-MOD?color=b89965&label=MOD版本)](https://github.com/NetFire2026/CXO-FilmPack-MOD/releases/latest)
![Android](https://img.shields.io/badge/Android-8.0%2B-729678)
![Kotlin](https://img.shields.io/badge/Kotlin-NDK-967db4)
[![License](https://img.shields.io/badge/许可-禁止商用-a57762)](LICENSE)

**[下载 MOD 1.1.0](https://github.com/NetFire2026/CXO-FilmPack-MOD/releases/tag/v1.1.0-mod-jxl)** · [English](README.en.md) · [更新记录](docs/releases/1.1.0.md) · [反馈问题](https://github.com/NetFire2026/CXO-FilmPack-MOD/issues)

</div>

在 Android 上给照片加入胶片色彩与颗粒。从相机 RAW 开始显影，也可以直接编辑 JPEG、PNG 和 HEIC。照片在设备上处理，无需上传。

**1.1.0 · 图库与批量工作流**：导入多张照片，每张保留自己的设置；选中照片后复制配方、批量保存。曝光与色彩调整在胶片之前生效，RAW 调整保留可用高光余量。

[版本更新](docs/releases/1.1.0.md) · [K40 真机验收](docs/1.1.0-k40-validation.md) · [个人网站](https://chenji.art/works/cxo-filmpack)

## RAW 效果展示

以下保留 **1.0.1** 的实际 RAW 渲染示例，展示同一张 RAW 的 **Original、Kodak Portra 400、Kodak Elite Color 400**；胶片强度为 100，未额外添加颗粒或后处理。1.1.0 的工作台截图见下方，使用 ARM64 模拟器打开实际 S9 RAW。

### Panasonic RAW · P1176257.RW2

![RAW 风光：Original、Portra 400、Elite Color 400](docs/images/raw-landscape.jpg)

### Nikon RAW · DSC_3271.NEF

![Nikon RAW：Original、Portra 400、Elite Color 400](docs/images/raw-city.jpg)

### Sony RAW · DSC07319.ARW

![Sony RAW：Original、Portra 400、Elite Color 400](docs/images/raw-sony.jpg)

### 编辑界面

<p align="center">
  <img src="docs/images/workbench-1.1.0.jpg" width="360" alt="CXO FilmPack 1.1.0：实际 RAW 照片、分组调整与预览直方图">
</p>

## 可以做什么

- **图库与批量**：从相册或文件选择多张照片，每张独立保存设置；复制、粘贴或同步配方，按各图设置批量导出。
- **胶片色彩**：153 项胶片与风格，支持搜索、收藏、横向切换和 0–200 强度调整；0 为无胶片效果，独立调整与颗粒仍然保留。
- **RAW 显影**：保留相机线性数据，结合机身标定、白平衡、色彩矩阵与 RAW 胶片曲线处理。
- **Apple ProRAW**：使用 DNG 内嵌 profile，进入独立的线性显影路径，再接 RAW 胶片核心。
- **颗粒与调色**：99 种内置颗粒；曝光、白平衡、色彩与曲线在胶片之前处理，边缘效果留在输出末端。后处理面板按光效、颜色、曲线和边缘分组。
- **预览与比较**：调整时快速预览，松手后生成精确终帧；按住比较原图、捏合缩放、双击复位，未缩放时左右滑动切图，可显示预览直方图。
- **保存**：JPEG（质量 1–100）或无压缩 RGB8 TIFF，可保留原尺寸或缩小输出；Android 10+ 可直接保存到系统相册，也可选择文件目录。

照片在设备上处理，不需要上传到服务器。



## 安装

在 [MOD Releases](https://github.com/NetFire2026/CXO-FilmPack-MOD/releases/tag/v1.1.0-mod-jxl) 下载 **CXO-FilmPack-MOD-1.1.0-jxl-fallback.apk**，允许安装来自该来源的应用后打开。MOD 版签名与官方版不同，无法直接覆盖安装官方版，可与官方版本共存。

APK 已内置颗粒资源，日常使用无需另装资源包。图库记录原图位置和编辑配方，原文件需保留在授权位置；它不会复制或备份原图。

建议在内存和存储空间充足时处理高像素 RAW。首次解码通常比后续切换胶片耗时，底部会显示处理进度、耗时和错误信息。



## MOD 版本格式与兼容性

| 输入         | 支持情况                                                     |
| ------------ | ------------------------------------------------------------ |
| JPEG / PNG   | 直接进入照片编辑流程                                         |
| 相机 RAW     | FlashRAW / LibRaw 双解码，需支持该文件模式，并具有对应机身和胶片适配规则 |
| Apple ProRAW | 三通道 Linear DNG（含 JPEG XL 压缩，libjxl 0.11.2 解码）；HueSat/Look 表及三光源 profile 仍不支持 |
| Google RAW   | Google Bayer DNG 解码                                        |
| HEIC         | Android 9.0 及以上尝试系统解码，内部转换为 8 位 sRGB JPEG 后处理 |

已进行实拍导入与导出验证的相机包括 Panasonic S1RII / S9、Sony A7 IV 和 Nikon Z6 II。标定目录可查询 584 个机身 profile，具体文件仍受压缩模式、位深和适配规则限制。缺少适配时会提示暂不支持。

正式 APK 是四 ABI 通用包，实际包含 `arm64-v8a`、`armeabi-v7a`、`x86` 和 `x86_64`，Android 会按设备自动选择对应 ABI。K40 使用 `arm64-v8a`；1.1.0 在 K40 和 ARM64 API 33 模拟器完成回归，其他 ABI 完成构建与打包验证，尚未完成同等设备运行验收。

导出为 SDR sRGB；TIFF 为 8 位 RGB，不提供 16 位或 HDR 输出。153 项胶片与风格中有 7 项实验模型。



## MOD 版本修改总结

**图库体验**

- 新增流式布局切换按钮。RAW 缩略图方向修复。
- 图库首页两段式缩略图：先出 360px 快速版、精确版后台替换。

**渲染与交互**

- 预览磁盘缓存：三层缓存机制。同一张照片二次打开直接命中缓存上屏，无需解码。
- 拖滑块调整时用 640px 小图实时渲染，停止后自动用 1280px 精确版替换，实时预览更流畅。
- RAW 16 级网格缓存（rawPreview16）：后续同照片的胶片预览颗粒导出采样直接复用。
- 当用户主动放大或者双击时进入 1:1 细节渲染，视口内平移零等待，越界重取约 500 ms。

**RAW 支持扩展**

- 双解码器架构，64MP 上限放宽。
- 机身目录补齐，Google Bayer DNG、JPEG XL 支持。
- RAW 无法解出分两档回退到 JPG 并进入滤镜管线处理。
- 导出管线优化：并行调度，RAW HSV 内核 native 化。

**性能实测对比**

- 打开照片·冷解码（24MP Sony ARW 级）：1397 ms → 732 ms（1.91×）
- 滑动下一张·冷解码（24MP Sony ARW 级）：1292 ms → 799 ms（1.62×）
- 导出 IMG_1800.DNG（Apple ProRAW 48M）：4716 ms → 2644 ms（1.78×）
- 批量导出 15 张混合机型 RAW：128.7 s → 61.8 s（2.08×，平均 8.58 s → 4.12 s/张）

## 1.1.0 更新

- 新增持久图库、每图配方、照片多选与批量导出；支持复制、粘贴和同步编辑设置。
- 曝光、色彩和曲线调整移到胶片之前；修复相机 RAW 白平衡放大时过早截平高光的问题。
- 修复胶片强度 0 仍残留效果；普通图片、相机 RAW 和 Apple ProRAW 均使用各自无胶片底图。
- 优化 RAW 调整预览，松手后的精确终帧与导出仍走完整计算。
- 重构分组后处理面板，新增直方图与滑动切图；修复错误和耗时隐藏、颗粒配方粘贴、图库恢复和相册失败清理等问题。

**验收**：前一阶段在 K40 完成 77 项完整回归、ARM64 模拟器 61 项及小屏手势 14 项补充检查。导出弹窗修复后的最终发布包通过 K40 **17 项专项**和小屏模拟器 **4 项**，lint 0 错误、56 警告；核心检查沿用前阶段结果。详见[更新说明](docs/releases/1.1.0.md)与[导出弹窗修复](docs/1.1.0-export-sheet-fix.md)。

1.0.1 的 Apple ProRAW 与 DxO 色彩对照保留在 [历史技术记录](docs/1.0.1-Apple-ProRAW.md)，不作为 1.1.0 全部设置与照片的色彩一致性结论。

## 构建与项目结构

项目使用 Kotlin、Android NDK 和 CMake。推荐使用 Android Studio 自带 JBR，SDK / NDK 版本以 Gradle 配置为准。

首次构建前，从 Release 下载 `native-grain8-v1.cxograinpack`，放到项目根目录的 `releases/` 下。该资源包不存入 Git。

```sh
# 日常开发，无需正式签名密钥
./gradlew :app:assembleDebug

# 核心验证
./gradlew :core:check

# 正式版：先配置自己的签名
./gradlew :app:assembleStable
```

| 目录              | 内容                                            |
| ----------------- | ----------------------------------------------- |
| `app`             | 编辑界面、导入与保存、RAW / HEIC 桥接及原生代码 |
| `core`            | 胶片、RAW、颗粒、色彩管理与后处理算法           |
| `android-adapter` | Android 图像与平台接口                          |
| `glass-catalog`   | 玻璃界面组件                                    |
| `docs`            | 技术记录与演示图片                              |

正式版输出位于 `app/build/outputs/apk/stable/app-stable.apk`。签名配置见 [发布说明](release/README.md)；密钥与密码不随仓库提供。`stable` 是唯一正式发布线，`preview` / `publicBeta` 已归档。

部分数值验证依赖开发机上的原版对照证据，克隆仓库后执行完整 `:core:check` 需要对应研究数据；应用构建不要求运行这些验证。

## 协议与致谢

本项目原创代码和材料采用[非商业使用协议](LICENSE)，**禁止未经授权的商业使用**。这是源码可查看的非商业许可，不属于 OSI 开放源代码许可。第三方依赖和资源仍遵循各自协议，详见 [THIRD_PARTY_NOTICES](THIRD_PARTY_NOTICES)。

CXO FilmPack 是基于 DxO FilmPack 8 逆向研究的独立 Android 项目，与 DxO 无隶属关系。胶片名称、商标和第三方资源归各自权利人所有。

使用了 LibRaw、Adobe DNG SDK、libjpeg-turbo、Little CMS 及 Backdrop 等项目。This software is based in part on the work of the Independent JPEG Group.