package dev.cxo.filmpack.app;

import dev.cxo.filmpack.app.RawSandboxResult;

/**
 * RAW decoding sandbox that lives in a separate process (`:rawsandbox`, same
 * UID as the main process, see RawSandboxService).
 *
 * Two transports exist for the same decoder calls:
 *
 *  - The PFD variants (`decode`, `probeRaw`, ...) stream the staged source and
 *    the RGB16 destination through ParcelFileDescriptors and copy them via
 *    the service's private cache. This is the original transport and stays as
 *    the fallback whenever the shared cache path is not usable.
 *  - The `*Path` variants pass absolute paths under the shared application
 *    cache directory directly. Both processes share UID and package data
 *    directory, so the decoders open the real files in place and the decoded
 *    RGB16 lands directly in the main process's cache: the whole-file source
 *    copy and the whole-file result copy of the PFD transport are skipped.
 *    Paths are validated to stay inside the service's own cache directory.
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

    /** Largest embedded JPEG, written to [outputPath] inside the shared cache
     *  directory (L16: a multi-MB JPEG cannot ride the Binder transaction). */
    RawSandboxResult decodeEmbeddedJpegToFile(in ParcelFileDescriptor input, String outputPath, int token);

    /** Path transport of {@link #decode}: both paths must be absolute and lie
     *  inside the shared cache directory; no file content is copied. */
    RawSandboxResult decodePath(int mode, String inputPath, String outputPath, int token);

    /** Path transport of {@link #probeRaw}. */
    RawSandboxResult probeRawPath(String inputPath, int token);

    /** Path transport of {@link #probeDimensions}. */
    RawSandboxResult probeDimensionsPath(String inputPath, int token);

    /** Path transport of {@link #decodeEmbeddedJpegToFile}. */
    RawSandboxResult decodeEmbeddedJpegPathToFile(String inputPath, String outputPath, int token);

    /** Asynchronous cancellation: flips the flag the native probe reads. */
    oneway void cancel(int token);

    /** Test-only: force a native crash inside the sandbox process. */
    void crashForTest();
}
