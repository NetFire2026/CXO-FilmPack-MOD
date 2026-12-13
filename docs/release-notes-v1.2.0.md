# CXO FilmPack MOD 1.2.0 · GPS/EXIF 回写 + Indigo 支持

基于 Macchen666816/CXO-FilmPack v1.1.0 的 MOD 版，含上一版（1.1.0-mod-jxl）全部改动。

## 新增

**EXIF / GPS 完整回写**
- 完整回写源文件元数据：GPS 信息、机型、拍摄时间、曝光参数、镜头信息按白名单写回导出文件
- 修复地理信息丢失的系统级根因（MediaProvider 对无 ACCESS_MEDIA_LOCATION 的应用透明脱敏）：补运行时权限 + 导入改用 SAF 直读原始字节，导出完成后主动触发媒体扫描

**Project Indigo / DNG 1.7 计算 RAW 支持（CPU 渲染）**
- 解析 Adobe Project Indigo 写入的 DNG 1.7 高级标签：MaskedRGBTables(52543)、ProfileGainTableMap2(52544)、SemanticMask(52526/52527)，经 Adobe DNG SDK 完整重放计算摄影指令（相机线性 RGB → gain map → tone curve → RGBTables 三分支），输出线性 ProPhoto 交给下游胶片管线
- 全自动路由：仅当 profile 带 RGBTables 或 Bonsai 标识时命中，任何解析异常静默回退常规解码，对非 Indigo 文件零影响

## 改进

**RAW 解码缓存分带写盘**
- RGB16 缓存由整图 mmap 写入改为流式写盘，峰值脏页降至 1MiB
- 峰值内存降低，因此对 LP64 上放行 200MP 中画幅

**代码质量**
- 上一版代码审核提出的 2 P1 + 8 P2 + 29 P3 修复全部落地（宽幅 RAW 导出越界、图库配方回滚、OOM 兜底、FlashRaw 回退内存、授权回收等），本版已复核确认
- 附 QA 排障手册与 v1.2.0 测试要点（docs/），13 个 debug 开关支持运行时 A/B，无需重打包

## 性能（相对官方 1.1.0，同设备同图库）

| 指标               | 官方   | MOD             |
| ------------------ | ------ | --------------- |
| RAW 冷解码         | 1397ms | 732ms（1.91×）  |
| ProRAW 导出        | 4716ms | 2644ms（1.78×） |
| 批量导出 15 张 RAW | 128.7s | 61.8s（2.08×）  |

## 注意

- 本 APK 包名为 `dev.cxo.filmpack.mod`，与官方版 `dev.cxo.filmpack.app` 不同，可并存安装；签名不同（本版 CN=NetFire），不能覆盖安装同一个包
- GPS 保留依赖 SAF 导入（App 内「从文件导入」）；从系统照片选择器导入时，Android/HyperOS 会对未授权应用脱敏 GPS，属系统行为
- Apple ProRAW 解码路径无改动

SHA-256: 5824dce5edff613193a2feaede8100948dce1decf2968a2ad6cccbcc132b6c26

本项目采用非商业使用许可，详见仓库 LICENSE。
