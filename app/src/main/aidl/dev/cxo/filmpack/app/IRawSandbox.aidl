package dev.cxo.filmpack.app;

import dev.cxo.filmpack.app.RawSandboxResult;

/**
 * RAW decoding sandbox that lives in an isolatedProcess (`:rawsandbox`).
 *
 * The isolated process has a distinct UID: it cannot reopen paths under the
 * main application's cache directory, so both the staged source and the RGB16
 * destination travel as ParcelFileDescriptors and are copied through the
 * service's own private cache. The native decoders keep their path-based JNI
 * contract unchanged.
 *
 * AIDL cannot carry arbitrary Throwable identity across the binder boundary,
 * so every call returns a RawSandboxResult whose `status` the main process
 * maps back to CancellationException / AdmissionRejected / IOException.
 */
interface IRawSandbox {
    /** mode: 0 = sRGB, 1 = camera-linear, 2 = Apple ProRAW, 3 = Indigo DNG. */
    RawSandboxResult decode(int mode, in ParcelFileDescriptor input,
        in ParcelFileDescriptor output, int token);

    /** Metadata-only RAW probe; result.metadata holds "1"/"0". */
    RawSandboxResult probeRaw(in ParcelFileDescriptor input, int token);

    /** Metadata-only pixel count; result.metadata holds the decimal count. */
    RawSandboxResult probeDimensions(in ParcelFileDescriptor input, int token);

    /** Largest embedded JPEG; result.jpeg holds the [flip][jpeg] payload. */
    RawSandboxResult decodeEmbeddedJpeg(in ParcelFileDescriptor input, int token);

    /** Asynchronous cancellation: flips the flag the native probe reads. */
    oneway void cancel(int token);

    /** Test-only: force a native crash inside the sandbox process. */
    void crashForTest();
}
