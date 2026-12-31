#include <jni.h>
// Keep the APK installable on other ABIs. Their product path deliberately uses
// the Kotlin reference; no stub encode/render function can be selected.
extern "C" JNIEXPORT jboolean JNICALL
Java_dev_cxo_filmpack_app_NativeEntryBridge_isAArch64(JNIEnv*, jobject) { return JNI_FALSE; }
extern "C" JNIEXPORT jboolean JNICALL
Java_dev_cxo_filmpack_app_NativeJpegBridge_isAArch64(JNIEnv*, jobject) { return JNI_FALSE; }
extern "C" JNIEXPORT jboolean JNICALL
Java_dev_cxo_filmpack_app_NativeRgbFilmBridge_isAArch64(JNIEnv*, jobject) { return JNI_FALSE; }
extern "C" JNIEXPORT jboolean JNICALL
Java_dev_cxo_filmpack_app_NativeRgbFilmBridge_validate(JNIEnv*, jobject, jobject, jint) { return JNI_FALSE; }
extern "C" JNIEXPORT jboolean JNICALL
Java_dev_cxo_filmpack_app_NativeArgbPacker_isAArch64(JNIEnv*, jobject) { return JNI_FALSE; }
extern "C" JNIEXPORT jboolean JNICALL
Java_dev_cxo_filmpack_core_RawHsvFilmBridge_isAArch64(JNIEnv*, jobject) { return JNI_FALSE; }
extern "C" JNIEXPORT jboolean JNICALL
Java_dev_cxo_filmpack_core_RawHsvFilmBridge_validate(JNIEnv*, jobject, jobject, jboolean) { return JNI_FALSE; }
extern "C" JNIEXPORT void JNICALL
Java_dev_cxo_filmpack_core_RawHsvFilmBridge_render(
    JNIEnv*, jobject, jobject, jshortArray, jshortArray, jint, jboolean, jboolean) { }
extern "C" JNIEXPORT jboolean JNICALL
Java_dev_cxo_filmpack_core_RawRgbFilmBridge_isAArch64(JNIEnv*, jobject) { return JNI_FALSE; }
extern "C" JNIEXPORT void JNICALL
Java_dev_cxo_filmpack_core_RawRgbFilmBridge_render(
    JNIEnv*, jobject, jobject, jshortArray, jshortArray, jint, jboolean) { }
extern "C" JNIEXPORT jboolean JNICALL
Java_dev_cxo_filmpack_core_NativeGrain8Bridge_isAArch64(JNIEnv*, jobject) { return JNI_FALSE; }
extern "C" JNIEXPORT void JNICALL
Java_dev_cxo_filmpack_core_NativeGrain8Bridge_renderQ15(
    JNIEnv*, jobject, jobject, jshortArray, jshortArray, jint, jint, jint, jint) { }
extern "C" JNIEXPORT void JNICALL
Java_dev_cxo_filmpack_core_NativeGrain8Bridge_renderNormalized(
    JNIEnv*, jobject, jobject, jfloatArray, jfloatArray, jint, jint, jint, jint) { }
extern "C" JNIEXPORT void JNICALL
Java_dev_cxo_filmpack_core_NativeGrain8Bridge_renderSourceLayoutQ15(
    JNIEnv*, jobject, jobject, jshortArray, jshortArray, jint, jint, jint, jint, jint, jint, jint) { }
extern "C" JNIEXPORT void JNICALL
Java_dev_cxo_filmpack_core_NativeGrain8Bridge_renderSourceLayoutNormalized(
    JNIEnv*, jobject, jobject, jfloatArray, jfloatArray, jint, jint, jint, jint, jint, jint, jint) { }
extern "C" JNIEXPORT jboolean JNICALL
Java_dev_cxo_filmpack_core_NativeOutputCmmBridge_isAArch64(JNIEnv*, jobject) { return JNI_FALSE; }
extern "C" JNIEXPORT void JNICALL
Java_dev_cxo_filmpack_core_NativeOutputCmmBridge_render(
    JNIEnv*, jobject, jobject, jfloatArray, jfloatArray, jint) { }
extern "C" JNIEXPORT void JNICALL
Java_dev_cxo_filmpack_app_NativeArgbPacker_quantizeF32ToArgb(
    JNIEnv*, jobject, jfloatArray, jintArray, jint) { }
extern "C" JNIEXPORT jboolean JNICALL
Java_dev_cxo_filmpack_app_NativeAreaResamplerBridge_isAArch64(JNIEnv*, jobject) { return JNI_FALSE; }
extern "C" JNIEXPORT jlong JNICALL
Java_dev_cxo_filmpack_app_NativeAreaResamplerBridge_create(
    JNIEnv*, jobject, jint, jint, jint, jint, jobject, jint, jintArray, jintArray) { return 0; }
extern "C" JNIEXPORT void JNICALL
Java_dev_cxo_filmpack_app_NativeAreaResamplerBridge_read(
    JNIEnv*, jobject, jlong, jint, jint, jintArray) { }
extern "C" JNIEXPORT void JNICALL
Java_dev_cxo_filmpack_app_NativeAreaResamplerBridge_free(
    JNIEnv*, jobject, jlong) { }
extern "C" JNIEXPORT jboolean JNICALL
Java_dev_cxo_filmpack_app_NativeJpegSourceBridge_isAArch64(JNIEnv*, jobject) { return JNI_FALSE; }
extern "C" JNIEXPORT jlong JNICALL
Java_dev_cxo_filmpack_app_NativeJpegSourceBridge_open(
    JNIEnv*, jobject, jint, jintArray) { return 0; }
extern "C" JNIEXPORT void JNICALL
Java_dev_cxo_filmpack_app_NativeJpegSourceBridge_read(
    JNIEnv*, jobject, jlong, jint, jint, jintArray) { }
extern "C" JNIEXPORT void JNICALL
Java_dev_cxo_filmpack_app_NativeJpegSourceBridge_free(
    JNIEnv*, jobject, jlong) { }
extern "C" JNIEXPORT jlong JNICALL
Java_dev_cxo_filmpack_app_NativeJpegBridge_open(
    JNIEnv*, jobject, jobject, jint, jint, jint, jint, jbyteArray) { return 0; }
extern "C" JNIEXPORT void JNICALL
Java_dev_cxo_filmpack_app_NativeJpegBridge_writeRows(
    JNIEnv*, jobject, jlong, jintArray, jint) { }
extern "C" JNIEXPORT void JNICALL
Java_dev_cxo_filmpack_app_NativeJpegBridge_finish(
    JNIEnv*, jobject, jlong) { }
extern "C" JNIEXPORT void JNICALL
Java_dev_cxo_filmpack_app_NativeJpegBridge_free(
    JNIEnv*, jobject, jlong) { }
extern "C" JNIEXPORT jboolean JNICALL
Java_dev_cxo_filmpack_core_NativePostBridge_isAArch64(JNIEnv*, jobject) { return JNI_FALSE; }
extern "C" JNIEXPORT void JNICALL
Java_dev_cxo_filmpack_core_NativePostBridge_applyRgb16(
    JNIEnv*, jobject, jshortArray, jfloatArray) { }
extern "C" JNIEXPORT void JNICALL
Java_dev_cxo_filmpack_core_NativePostBridge_applyLinearQ15(
    JNIEnv*, jobject, jshortArray, jfloatArray, jfloatArray) { }
extern "C" JNIEXPORT void JNICALL
Java_dev_cxo_filmpack_core_NativePostBridge_applyGains(
    JNIEnv*, jobject, jshortArray, jshortArray, jshortArray, jshortArray, jshortArray) { }

// ncnn Vulkan bridge is arm64-v8a only; other ABIs stay on ONNX Runtime CPU.
extern "C" JNIEXPORT jboolean JNICALL
Java_dev_cxo_filmpack_app_NcnnBridge_nativeAvailable(JNIEnv*, jclass) { return JNI_FALSE; }
extern "C" JNIEXPORT jlong JNICALL
Java_dev_cxo_filmpack_app_NcnnBridge_nativeCreate(
    JNIEnv*, jclass, jstring, jstring, jint, jboolean, jboolean) { return 0; }
extern "C" JNIEXPORT jint JNICALL
Java_dev_cxo_filmpack_app_NcnnBridge_nativeRun(
    JNIEnv*, jclass, jlong, jobject, jobject, jint, jint, jint, jint, jint, jint) { return -100; }
extern "C" JNIEXPORT void JNICALL
Java_dev_cxo_filmpack_app_NcnnBridge_nativeClose(JNIEnv*, jclass, jlong) { }

// QNN HTP bridge is arm64-v8a only.
extern "C" JNIEXPORT jboolean JNICALL
Java_dev_cxo_filmpack_app_QnnBridge_nativeAvailable(JNIEnv*, jclass) { return JNI_FALSE; }
extern "C" JNIEXPORT jint JNICALL
Java_dev_cxo_filmpack_app_QnnBridge_nativeLoadRuntime(JNIEnv*, jclass, jstring, jint) { return -100; }
extern "C" JNIEXPORT jlong JNICALL
Java_dev_cxo_filmpack_app_QnnBridge_nativeCreate(JNIEnv*, jclass, jstring, jint) { return 0L; }
extern "C" JNIEXPORT jint JNICALL
Java_dev_cxo_filmpack_app_QnnBridge_nativeRun(JNIEnv*, jclass, jlong, jfloatArray, jfloatArray) { return -100; }
extern "C" JNIEXPORT jint JNICALL
Java_dev_cxo_filmpack_app_QnnBridge_nativeRunBuffer(JNIEnv*, jclass, jlong, jobject, jobject) { return -100; }
extern "C" JNIEXPORT void JNICALL
Java_dev_cxo_filmpack_app_QnnBridge_nativeClose(JNIEnv*, jclass, jlong) { }

// depthLab pixel kernels (FastKernels) are arm64-v8a only; other ABIs keep the
// Kotlin reference loops.
extern "C" JNIEXPORT jboolean JNICALL
Java_dev_cxo_filmpack_app_FastKernels_nativeAvailable(JNIEnv*, jobject) { return JNI_FALSE; }
extern "C" JNIEXPORT jboolean JNICALL
Java_dev_cxo_filmpack_app_FastKernels_nativeEncodeTile(
    JNIEnv*, jobject, jfloatArray, jfloatArray, jfloatArray, jfloat, jdouble, jfloat, jint, jint,
    jfloat) { return JNI_FALSE; }
extern "C" JNIEXPORT jint JNICALL
Java_dev_cxo_filmpack_app_FastKernels_nativeAccumulateBand(
    JNIEnv*, jobject, jfloatArray, jint, jfloatArray, jfloatArray, jfloatArray, jfloatArray,
    jfloatArray, jfloatArray, jfloatArray, jfloatArray, jint, jint, jint, jint, jint, jint, jint,
    jint) { return -2; }
extern "C" JNIEXPORT jboolean JNICALL
Java_dev_cxo_filmpack_app_FastKernels_nativeSpanPrep(
    JNIEnv*, jobject, jfloatArray, jobject, jfloatArray, jint) { return JNI_FALSE; }
extern "C" JNIEXPORT jboolean JNICALL
Java_dev_cxo_filmpack_app_FastKernels_nativeSpanLumaTile(
    JNIEnv*, jobject, jobject, jshortArray, jint, jint, jint, jint, jint, jint, jint, jfloatArray,
    jfloatArray) { return JNI_FALSE; }
extern "C" JNIEXPORT jboolean JNICALL
Java_dev_cxo_filmpack_app_FastKernels_nativeSpanLumaBlit(
    JNIEnv*, jobject, jshortArray, jint, jobject, jint, jint, jint, jint, jint, jdouble, jdouble,
    jint, jint, jint, jint, jboolean) { return JNI_FALSE; }
