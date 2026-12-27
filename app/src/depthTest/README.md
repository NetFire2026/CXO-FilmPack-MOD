# Android 深度虚化实验

### 编辑器实验版

在工程外的目录放置下方两个文件，分别命名为 `ort.aar` 和 `proxy.onnx`。仅 performance 可开启此入口，沿用独立 rawbench 包，应用名为 CXO 深度实验。不要将测试文件放进 Git。

```sh
./gradlew -PcxoDepthLab=/absolute/path/to/lab -PcxoTestBuildType=performance -Pandroid.injected.build.abi=arm64-v8a :app:assemblePerformance :app:assemblePerformanceAndroidTest
```

安装方式同下。编辑照片时点击右上角「虚化」，点选焦点，横滑切换六套镜头并调节 ƒ/0.95 至 ƒ/8 光圈，按住对比查看未虚化的胶片效果。点击应用写入当前照片配方，返回放弃本次修改，关闭虚化或应用 ƒ/8 清除。复制设置时随调色和边框同步。模型内置，正常使用无须 adb 推送。额外测试类为 FocusFitTest、LensKernelTest 和 DepthEditorTest，最后一项读取下方两张 RAW。

### 渲染顺序

参考 [iOS 451bdcc](https://github.com/alfred8huang/CXO-FilmPack-IOS/tree/451bdcc78e2295d6c07fe204ce6caec771e2e20c/iOS/CXOFilmPack) 的 Look.swift、LensBokeh.swift 与 LensBokeh.metal。Optics 保存镜头参数和焦点采样逻辑，LensShader 将弥散圆、光瞳和分层遮挡计算移植到 GLES 3.1。模型仅生成深度平面。LensScene 按编辑器预览尺寸上传线性颜色与深度，GPU 完成虚化后再交回原有显影、胶片、颗粒、边缘流程。拖动阶段保留同尺寸颜色纹理，仅降低采样数。ƒ/8 直接返回现有编辑结果。

### 配方与导出验证

LensExportTest 使用隔离图库、两张 RAW 和由 RW2 导出的 JPEG，检查配方回读、选择性复制、原尺寸 JPEG 输出和条带边界。全尺寸导出只缩小模型输入，GPU 以 56 点采样处理原始网格，条带之间保留旋焦所需的邻域。PortraitMasksTest 覆盖 iOS PortraitRetouch.swift 中 resamplePlane 与 boxBlur 的 Kotlin 移植，人像界面尚未接入。

### 仅运行推理探针

准备 [ONNX Runtime Android 1.22.0](https://repo.maven.apache.org/maven2/com/microsoft/onnxruntime/onnxruntime-android/1.22.0/onnxruntime-android-1.22.0.aar) 和 [Depth Anything V2 Small 量化权重](https://huggingface.co/onnx-community/depth-anything-v2-small/blob/4472b7362082ad9968fee890ca0f1e5aca36b93d/onnx/model_quantized.onnx)，分别保存到工作树外。测试在创建会话前校验模型 SHA-256。以下命令假定当前目录为工程根目录，已设置 ANDROID_SERIAL、ORT_AAR、DEPTH_MODEL，并已将 P1035087.RW2 与 IMG_3046.DNG 放到设备 /data/local/tmp/。

```sh
./gradlew -PcxoTestBuildType=performance -PcxoDepthTestAar="$ORT_AAR" -Pandroid.injected.build.abi=arm64-v8a :app:assemblePerformance :app:assemblePerformanceAndroidTest
adb install -r -t app/build/intermediates/apk/performance/app-performance.apk
adb install -r -t app/build/intermediates/apk/androidTest/performance/app-performance-androidTest.apk
adb push "$DEPTH_MODEL" /data/local/tmp/cxo-small.onnx
adb shell am instrument -w -r -e class dev.cxo.filmpack.app.DepthProbeTest dev.cxo.filmpack.app.rawbench.test/android.test.InstrumentationTestRunner
adb shell rm /data/local/tmp/cxo-small.onnx
```

以下探针单独保留早期 CPU 参考，与当前 GPU 窗口分开。推理输入是原片显影后的 640 长边预览，缩放到 14 的倍数。每档独立推理一次，以相对逆深度的 2% 和 98% 分位归一化。先对最近点对焦，再复用同一张图对最远点重复计算五次。计时不含 RAW 显影或屏幕呈现。不同场景中需要模糊的像素比例不同。五项合成测试覆盖横纵选焦、跨边界串色、零半径输出独立性、窄图边界、平坦焦面、线性高光和非法参数。高光测试用超过 1 的合成浮点值，不涉及系统 HDR 显示。此处用预览反解的线性 RGB 验证算法，尚未接入全精度显影或导出。
