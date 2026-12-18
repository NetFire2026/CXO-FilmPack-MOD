# CXO FilmPack MOD 1.2.1 · DNG 全形态支持 + 解码/预览提速 + Indigo 修复

基于 Macchen666816/CXO-FilmPack v1.1.0 的 MOD 版，含 v1.2.0 全部改动。

## 新增

**DNG 全形态支持**

单色（Monochrome）DNG 支持
- 支持 Leica Q3 43M 等 `colors == 1`、无 CFA 的单色 DNG：通过通用 sRGB 桥按真实 RAW 像素解出完整 60.5MP 黑白画面，不再退到 1.7MP 内嵌 JPEG 缩略图；单色帧强制中性白平衡并展开为 R=G=B，方向、灰阶正常，可走胶片/颗粒/导出全流程
- 不进入相机标定管线；状态徽章显示「黑白 DNG · 无相机标定」
- 例：Q3 43M-1.DNG 实测导入缩略图 187ms，打开预览 0.6s

有损 DNG 全形态支持
- A 类（Compression=34892 有损 JPEG、8bit LinearRaw）：DNG SDK 路线补 `qDNGUseLibJPEG` + 链接 libjpeg-turbo（四个 ABI），LibRaw 打开失败不再阻断 SDK 路线，改为 TIFF magic 预检 + `IsValidDNG()`
- B 类（52546 JPEG XL）：准入新增 `undecodableLinear` 形态，不再退到内嵌缩略图
- 实现 `HueSatMap` / `LookTable`，渲染顺序按 `dng_render.cpp`：矩阵 → HueSatMap → PGTM → 曝光 → LookTable → ToneCurve → RGBTables
- 来源徽章按实际文件的位深/编码显示（如「有损压缩 8 位图片 · 高光恢复受限」）

## 改进

**RAW 打开「秒上屏」**
- 首次打开 RAW（预览缓存未命中）时，策略调整为先用机身内嵌 JPEG（长边上限 1600px）做占位图，约 0.1–0.3s 上屏，状态栏显示「正在解码 RAW…」，完整解码完成后自动替换为精细预览
- 内嵌 JPEG 不可用时则采用 360px 快速占位；再没有则黑底等待
- 源文件暂存缓冲 64KB→512KB、去掉临时副本的 `fsync`，降低首次打开等待
- 设计：占位图不再优先采用 360px，360px 仍仅用于图库缩略图/胶片条

**图库导入与缩略图修复**
- RAW 缩略图优先解码内嵌 JPEG（带 LibRaw 翻转方向修正）并缩放到 360px，失败才回退完整管线；解决第三方文件管理器（SAF）不支持 provider 缩略图时，批量导入后一行行慢速串行全解码的问题（此前 0.4–5s/张）
- 注：已落盘的旧缩略图不会重算；新导入的照片网格缩略图色调来自机身内嵌 JPEG，点开后的精细预览仍走管线渲染

**内存与高像素**
- LibRaw `max_raw_memory_mb` 在 64 位（LP64）设备上由 768MB 调整为 2048MB（32 位保持 768MB）与 200MP 准入匹配，避免高像素 DNG 触发 LibRaw 内存上限报错

**解码性能**
- DNG SDK 改用多线程宿主 `CxoThreadedHost`（最多 8 线程）：libjxl runner 与 Stage2/3 的 area task 按 tile 对齐分区并行；60MP 16bit JXL DNG 解码由 ~5.5s → ~2.2s
- 开启颗粒时的大图预览，场景统计改为读取 1280px 预览网格（此前被 grain 分支挡住走全分辨率采样）~394–736ms → ~25ms
- 修复「开启颗粒后，后处理滑块拖动时未按设计需求 640px 先显示」：交互帧的颗粒层按缩小后的 640px 网格准备（patch 尺度同步缩放），并允许带颗粒交互帧复用 decimated 预览网格；拖动曝光/对比等滑块时先出 640px 实时预览（实测 66ms），松手后自动换精细视图（实测 0.4s）。
- 场景采样支持行步长下采样（每 N 行读一行），camera/ProRAW 两域共用
- 预览磁盘缓存编码由 PNG-100 改为 JPEG-95：写入 ~380ms → ~17–29ms，占用约为原来 1/5
- 图库 360px 缩略图冷构建改由预览网格服务（服务范围放宽至 ≤1280 全覆盖），冷解码后无条件落地 1280 网格为编辑器预热；网格构建中会等待至多 400ms 再回退（不再竞态回退全分辨率采样）
- 冷启动直接进编辑器/外部打开时，占位图补上磁盘缩略图/Provider 缩略图兜底，不再黑屏等待

**Project Indigo / DNG 1.7 修复**
- 准入收紧：CFA Bayer DNG 若 LibRaw 打不开，回退通用/FlashRaw 路线（不再被误劫持进 Indigo 渲染）；线性 DNG 保留 `undecodableLinear` 支持；Indigo 判定兼容大小写及 Software 标签（读取时机修正到 DNG SDK 接管 EXIF 之前）
- 修复 Indigo 走胶片时画面过曝/发白：胶片分支 sensor 阶段曝光固定补偿 −0.7EV（以真实 ProRAW 与 Indigo 样本共同锚定）；强度 0 / Original 路线不变

**DNG 亮度与直方图**
- DNG 的 Original 路径收尾对齐原生 RAW 的 `RawOriginalTone` 曲线（不再用固定的 EIR gamma），直方图与对比度观感与同场景 ARW/NEF 一致；同时提供相机 `originalTone` / `filmTone` 数据；可用 `debug.cxo.dngtone=0` 回退旧渲染

**相机标定匹配**
- 哈苏：剥离 LibRaw 拼在型号尾部的传感器后缀（如 `X2D II 100C-100c`）
- OM System OM-5 Mark II：标定目录新增去空格折叠索引，匹配 `OM-5 Mark II`
- Sigma FP2：重定向到同平台 `sigma fp` 标定（DxO 无 fp2 模块）
- 小米/谷歌相机 DNG：统一归入 `google-generic` 回退（不新增独立标定）
- 有损 DNG 的型号带厂商前缀（如 `Sony ILCE-7RM5`）时剥离前缀重试匹配

**1:1 放大与浏览体验**
- 修复 1:1 放大细节错位/重影：重写 `ZoomablePreviewImageView.onDraw` 的矩阵拼接顺序（此前 imageMatrix 被 `postConcat` 应用两次、padding 落在最内层）
- 细节 tile 自带帧宽高/缩放校验，帧切换丢弃过期 tile；平移余量 12%→28%，去抖 140→90ms；完全覆盖可见区且缩放未变时直接复用 tile，不再重复整块渲染
- 无法读取的照片不再卡住手势：修复失败后横滑失效（sourceUri 置空、drawable 为空提前返回、占位层拦截触摸），提示改为「无法读取照片：… / 左右滑动可切换上一张 / 下一张」
- 全屏浏览状态记忆：放大（滤镜抽屉收起）状态下大幅横扫（≥屏宽 33% 且横向占优）可直接切换上一张/下一张，切图后保持抽屉收起并恢复全图

**状态徽章**
- JPG/普通图片导入与打开不再显示「按 JPG 处理 · 非 RAW 输入」提示，徽章直接隐藏
- 新增「黑白 DNG · 无相机标定」徽章；ProRAW 保持无徽章

**其他**
- 版本号 1.2.1（versionCode 37）

## 注意

- 本 APK 包名为 `dev.cxo.filmpack.mod`，与官方版 `dev.cxo.filmpack.app` 不同，可并存安装；签名不同（本版 CN=NetFire），不能覆盖安装同一个包
- GPS 保留依赖 SAF 导入（App 内「从文件导入」）；从系统照片选择器导入时，Android/HyperOS 会对未授权应用脱敏 GPS，属系统行为
- 单色 DNG 走通用 sRGB 桥，无相机标定/曝光校准；黑白机身的曝光与对比观感以通用开发 + 胶片管线为准
- 已有磁盘缩略图/预览缓存不会自动重算；如需看到新缩略图策略效果，请重新导入对应照片或清除应用缓存

## 安装与资源包说明

- **真机安装**：下载本 Release 附件中的 `CXO-FilmPack-MOD-1.2.1-dng.apk`（298.9 MiB，SHA-256: `6f3b385fc93bc8a371bff168fb9ed7e0f6b77c753c453f7fb654f0ff5f81c0cd`），直接安装到 Android 8.0+ 设备即可使用；颗粒包已内置，普通用户无需额外下载。包名为 `dev.cxo.filmpack.mod`，签名 CN=NetFire，可与官方版并存安装。
- **源码构建大体积资源包**：`native-grain8-v1.cxograinpack`（129,743,465 字节，SHA-256 `4772ae8a5ba44192595b8f9b87c5fc8e7ad949cb14882046517cff0d0d14e21e`）与 FlashRaw 各 ABI 的 `libraw.a` 超过 GitHub 单文件 100 MB 限制，未存入 Git，统一托管在固定的 [prebuilt-libraw Release](https://github.com/NetFire2026/CXO-FilmPack-MOD/releases/tag/prebuilt-libraw)。该资源包长期不变、后续版本复用同一地址，无需重复上传。源码编译前从该 Release 下载颗粒包放入项目根目录 `releases/`，并按 ABI 将 `flashraw-libraw-<abi>.zip` 解压出的 `libraw.a` 放到 `app/src/main/cpp/vendor/flashraw/<abi>/libraw.a`。

## 真机验收记录（2026-12-15，小米 miro / Android）

- **单色 DNG**：Q3 43M-2.DNG（60.5MP，colors==1）导入后徽章「黑白 DNG · 无相机标定」，预览约 0.6s，灰阶/方向正常。
- **秒上屏**：RAW 首次打开内嵌 JPEG 占位图 48–250ms（a6000 24MP 实测 51ms），完整预览随后替换。
- **grain640（本次修复）**：a6000-1.ARW（24MP Bayer）+ 颗粒 100 开启，后处理「光效」拖动曝光度滑块 +2.23EV 时底部提示「实时预览 · 66 毫秒」（640px 交互帧），松手后提示「预览已就绪 · 0.4 秒」并换成精细视图；全程 diag.log 无 `RAW_RENDER_FALLBACK` / `RAW_GRAIN_FALLBACK`，颗粒层在 decimated 网格上正常工作，无降级。
- **图库缩略图**：56 张缩略图全部正常显示，批量导入黑块问题未复现。

SHA-256: 6f3b385fc93bc8a371bff168fb9ed7e0f6b77c753c453f7fb654f0ff5f81c0cd

本项目采用非商业使用许可，详见仓库 LICENSE。
