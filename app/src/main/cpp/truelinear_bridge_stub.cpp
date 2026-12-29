// SPDX-License-Identifier: MIT
// Non-arm64 builds: the TrueLinear core is only compiled for arm64-v8a.
#include <jni.h>

extern "C" JNIEXPORT jboolean JNICALL
Java_dev_cxo_filmpack_app_NativeRawBridge_trueLinearVulkanAvailable(JNIEnv *, jobject) {
    return JNI_FALSE;
}

extern "C" JNIEXPORT jstring JNICALL
Java_dev_cxo_filmpack_app_NativeRawBridge_trueLinearVulkanDevice(JNIEnv *env, jobject) {
    return env->NewStringUTF("");
}

extern "C" JNIEXPORT jstring JNICALL
Java_dev_cxo_filmpack_app_NativeRawBridge_trueLinearRender(
        JNIEnv *, jobject, jstring, jint, jint, jstring, jstring, jint, jint,
        jfloat, jfloat, jfloat, jboolean, jstring, jboolean, jint, jobject) {
    return nullptr;
}
