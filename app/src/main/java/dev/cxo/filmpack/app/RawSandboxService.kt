package dev.cxo.filmpack.app

import android.app.Service
import android.content.Intent
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.util.Log
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.util.concurrent.CancellationException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * RAW decoding in a separate process (:rawsandbox). A native crash inside
 * LibRaw / FlashRaw / the DNG SDK kills only this process; the main application
 * survives, rebinds, and retries.
 *
 * The sandbox runs under the same UID (a private process, not isolatedProcess)
 * because the path-based LibRaw / FlashRaw / DNG SDK decoders must open real
 * files: an isolatedProcess has no storage access and cannot reopen a
 * binder-duplicated fd via /proc/self/fd/N (SELinux denies it). Each call
 * stages the input PFD into this process's cache, runs the unchanged native
 * decoder on real paths, then streams the RGB16 result back into the output
 * PFD. No native code is modified for transport.
 *
 * All decoder fallback decisions (including the b-multipass-raw admission
 * gate) happen inside this process, exactly as in-process. AIDL cannot carry
 * Throwable identity, so outcomes are folded into [RawSandboxResult.status]
 * and the main process rebuilds IOException / CancellationException.
 */
internal class RawSandboxService : Service() {
    private val cancellations = ConcurrentHashMap<Int, AtomicBoolean>()
    private val stagingRoot by lazy { File(cacheDir, "raw-sandbox").apply { mkdirs() } }

    private val binder = object : IRawSandbox.Stub() {
        override fun decode(mode: Int, input: ParcelFileDescriptor, output: ParcelFileDescriptor,
                            token: Int): RawSandboxResult {
            val flag = cancellations.getOrPut(token) { AtomicBoolean(false) }
            val work = File(stagingRoot, token.toString()).apply { mkdirs() }
            val source = File(work, "source.raw")
            val decoded = File(work, "out.rgb16le")
            try {
                val probe = RawCancellationProbe { flag.get() }
                streamIn(input, source, probe)
                val metadata = when (mode) {
                    MODE_SRGB -> NativeRawBridge.decode(source.absolutePath, decoded.absolutePath, probe)
                    MODE_CAMERA -> NativeRawBridge.decodeCamera(source.absolutePath, decoded.absolutePath, probe)
                    MODE_APPLE_PRORAW -> NativeRawBridge.decodeAppleProRaw(source.absolutePath, decoded.absolutePath, probe)
                        ?: return RawSandboxResult(RawSandboxResult.STATUS_NOT_RAW)
                    MODE_INDIGO -> NativeRawBridge.decodeIndigoDng(source.absolutePath, decoded.absolutePath, probe)
                        ?: return RawSandboxResult(RawSandboxResult.STATUS_NOT_RAW)
                    else -> throw IllegalArgumentException("Unknown RAW sandbox decode mode=$mode")
                }
                if (probe.isCancelled()) throw CancellationException("RAW 沙箱解码已取消")
                streamOut(decoded, output, probe)
                return RawSandboxResult(RawSandboxResult.STATUS_OK, metadata)
            } catch (cancelled: CancellationException) {
                return RawSandboxResult(RawSandboxResult.STATUS_CANCELLED)
            } catch (error: Throwable) {
                Log.w("CXOSandbox", "decode mode=$mode failed: ${error.message}")
                return RawSandboxResult(RawSandboxResult.STATUS_ERROR, "${error.javaClass.simpleName}: ${error.message}")
            } finally {
                cancellations.remove(token)
                work.deleteRecursively()
            }
        }

        override fun probeRaw(input: ParcelFileDescriptor, token: Int): RawSandboxResult = withSource(input, token) { src, probe ->
            RawSandboxResult(RawSandboxResult.STATUS_OK, NativeRawBridge.probeRaw(src.absolutePath, probe).toString())
        }

        override fun probeDimensions(input: ParcelFileDescriptor, token: Int): RawSandboxResult = withSource(input, token) { src, probe ->
            RawSandboxResult(RawSandboxResult.STATUS_OK, NativeRawBridge.probeRawDimensions(src.absolutePath, probe).toString())
        }

        override fun decodeEmbeddedJpeg(input: ParcelFileDescriptor, token: Int): RawSandboxResult = withSource(input, token) { src, probe ->
            RawSandboxResult(RawSandboxResult.STATUS_OK, jpeg = NativeRawBridge.decodeEmbeddedJpeg(src.absolutePath, probe))
        }

        override fun cancel(token: Int) {
            // A watcher may signal before decode() registers the token (fast
            // decodes / pre-cancelled calls). Remember it so registration
            // reuses an already-set flag instead of losing the cancellation.
            cancellations.computeIfAbsent(token) { AtomicBoolean(false) }.set(true)
        }

        override fun crashForTest() {
            NativeRawBridge.nativeCrashForTest()
        }
    }

    /** Stage input into a per-call private file, run [block], clean up. */
    private inline fun withSource(input: ParcelFileDescriptor, token: Int,
                                  block: (File, RawCancellationProbe) -> RawSandboxResult): RawSandboxResult {
        val flag = cancellations.getOrPut(token) { AtomicBoolean(false) }
        val work = File(stagingRoot, "p$token").apply { mkdirs() }
        val source = File(work, "source.raw")
        return try {
            val probe = RawCancellationProbe { flag.get() }
            streamIn(input, source, probe)
            block(source, probe)
        } catch (cancelled: CancellationException) {
            RawSandboxResult(RawSandboxResult.STATUS_CANCELLED)
        } catch (error: Throwable) {
            Log.w("CXOSandbox", "probe failed: ${error.message}")
            RawSandboxResult(RawSandboxResult.STATUS_ERROR, error.message)
        } finally {
            cancellations.remove(token)
            work.deleteRecursively()
        }
    }

    /** Copy a binder PFD into a private real path the path-based native can open. */
    private fun streamIn(pfd: ParcelFileDescriptor, dest: File, probe: RawCancellationProbe) {
        ParcelFileDescriptor.AutoCloseInputStream(pfd).use { input ->
            FileOutputStream(dest).use { out ->
                val buffer = ByteArray(256 * 1024)
                while (true) {
                    probe.check()
                    val n = input.read(buffer)
                    if (n < 0) break
                    out.write(buffer, 0, n)
                }
            }
        }
    }

    /** Copy the decoded RGB16 file back into the caller's output PFD. Construct
     * FileOutputStream from the raw fd so closing the stream does not close the
     * ParcelFileDescriptor the main process still owns. */
    private fun streamOut(src: File, pfd: ParcelFileDescriptor, probe: RawCancellationProbe) {
        FileInputStream(src).use { input ->
            FileOutputStream(pfd.fileDescriptor).use { out ->
                val buffer = ByteArray(256 * 1024)
                while (true) {
                    probe.check()
                    val n = input.read(buffer)
                    if (n < 0) break
                    out.write(buffer, 0, n)
                }
                out.flush()
            }
        }
    }

    private fun RawCancellationProbe.check() {
        if (isCancelled()) throw CancellationException("RAW 沙箱流式传输已取消")
    }

    override fun onBind(intent: Intent): IBinder = binder

    companion object {
        const val MODE_SRGB = 0
        const val MODE_CAMERA = 1
        const val MODE_APPLE_PRORAW = 2
        const val MODE_INDIGO = 3
    }
}
