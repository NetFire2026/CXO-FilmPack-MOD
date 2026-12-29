# JNI entry points: keep the names of native methods and their declaring classes,
# including descriptor classes used in JNI signatures.
-keepclasseswithmembernames,includedescriptorclasses class * {
    native <methods>;
}

# Native decode entry points call isCancelled() reflectively on the probe passed
# as an argument (raw_bridge.cpp / apple_proraw_bridge.cpp). R8 would otherwise
# rename it and every RAW import fails with NoSuchMethodError.
-keep class dev.cxo.filmpack.app.RawCancellationProbe {
    public boolean isCancelled();
}

# AIDL sandbox: the isolated :rawsandbox process and the main process must keep
# the binder stub, the Parcelable creator and its constructor, otherwise R8
# breaks marshalling (DeadObjectException on every RAW decode).
-keep class dev.cxo.filmpack.app.IRawSandbox$Stub { *; }
-keep class dev.cxo.filmpack.app.IRawSandbox$Stub$Proxy { *; }
-keep class dev.cxo.filmpack.app.RawSandboxResult {
    public static final android.os.Parcelable$Creator *;
    public <init>(...);
}
-keep class dev.cxo.filmpack.app.RawSandboxService { *; }

# Instrumentation reads which way the embedded-JPEG extraction ran
# (RawPhotoStore.lastEmbeddedRoute). The getter has one production reader, the
# RAW-embedded log line, and would otherwise be inlined into it and dropped,
# leaving a minified build's tests with a NoSuchMethodError.
-keep class dev.cxo.filmpack.app.RawPhotoStore {
    public java.lang.String getLastEmbeddedRoute();
}

# Keep diagnostic stack traces readable without exposing app internals.
-keepattributes SourceFile,LineNumberTable

# ONNX Runtime (depthLab AI): its JNI looks up ai.onnxruntime classes and
# methods by name (GetMethodID on OnnxTensor / OnnxSequence / ...). Without
# keeping them, R8 renames the classes and the first inference aborts with
# "JNI DETECTED ERROR IN APPLICATION: java_class == null".
-keep class ai.onnxruntime.** { *; }
-dontwarn ai.onnxruntime.**


# ncnn Vulkan bridge (depthLab AI GPU path): JNI entry points are bound by name.
-keep class dev.cxo.filmpack.app.NcnnBridge { *; }
# QNN HTP bridge (SM8750 NPU path): JNI entry points are bound by name.
-keep class dev.cxo.filmpack.app.QnnBridge { *; }
# TrueLinearDNG engine wrapper: not yet referenced by UI code, only by
# instrumentation and the NativeRawBridge JNI surface.
-keep class dev.cxo.filmpack.app.TrueLinearEngine { *; }
-keep class dev.cxo.filmpack.app.TrueLinearEngine$* { *; }
# Instrumentation opens the profiled-DNG RGB16 cache through the companion and
# reads its rows directly; R8 otherwise inlines open() into production callers
# and drops the Companion field in the minified build.
-keep class dev.cxo.filmpack.app.RawSrgb16Photo { *; }
-keep class dev.cxo.filmpack.app.RawSrgb16Photo$Companion { *; }
# Kotlin stdlib helpers the instrumentation APK resolves by original name.
# R8 inlines/removes them in the minified app, and the test APK (minified in
# a separate invocation) keeps the calls; without these it dies with
# NoClassDefFoundError: kotlin/io/CloseableKt, kotlin/TuplesKt, ...
-keep class kotlin.io.CloseableKt { *; }
-keep class kotlin.io.ByteStreamsKt { *; }
-keep class kotlin.TuplesKt { *; }
-keep class kotlin.ranges.RangesKt { *; }
-keep class kotlin.Pair { *; }
-keep class kotlin.jvm.internal.Intrinsics { *; }

# The foreground export queue is started from the Manifest and MainActivity and is
# driven through internal callbacks; shrinking any of these breaks notification
# cancellation and result delivery while keeping an Activity-independent render.
-keep class dev.cxo.filmpack.app.ForegroundExportService { *; }
-keep class dev.cxo.filmpack.app.ForegroundExportManager { *; }
-keep class dev.cxo.filmpack.app.ExportJob { *; }
-keep class dev.cxo.filmpack.app.SingleExportJob { *; }
-keep class dev.cxo.filmpack.app.BatchExportJob { *; }
-keep class dev.cxo.filmpack.app.ExportJobOutcome { *; }
-keep class dev.cxo.filmpack.app.ExportJobListener { *; }
