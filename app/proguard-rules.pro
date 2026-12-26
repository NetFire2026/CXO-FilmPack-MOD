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
