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
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * RAW decoding in a separate process (:rawsandbox). A native crash inside
 * LibRaw / FlashRaw / the DNG SDK kills only this process; the main application
 * survives, rebinds, and retries.
 *
 * The sandbox runs under the same UID (a private process, not isolatedProcess)
 * because the path-based LibRaw / FlashRaw / DNG SDK decoders must open real
 * files: an isolatedProcess has no storage access and cannot reopen a
 * binder-duplicated fd via /proc/self/fd/N (SELinux denies it). The PFD
 * transports stage the input into this process's cache and stream the RGB16
 * result back; the path transports, the default, open the main process's
 * staged files in place. No native code is modified for transport.
 *
 * All decoder fallback decisions (including the b-multipass-raw admission
 * gate) happen inside this process, exactly as in-process. AIDL cannot carry
 * Throwable identity, so outcomes are folded into [RawSandboxResult.status]
 * and the main process rebuilds IOException / CancellationException.
 */
internal class RawSandboxService : Service() {
    private val cancellations = ConcurrentHashMap<Int, AtomicBoolean>()
    private val cancelTimestamps = ConcurrentHashMap<Int, Long>()
    private val activeTokens = ConcurrentHashMap.newKeySet<Int>()
    /** Each native decode can hold a multi-hundred-MB workspace; the Binder
     * thread pool would otherwise run one per incoming call and exhaust the
     * sandbox process. C-6: the permit count follows the device's memory class
     * instead of a fixed 2 (one on low-RAM devices, three on devices with a
     * large heap). Lightweight metadata probes stay ungated. */
    private val decodePermits by lazy {
        // Lazy so ActivityManager is resolved after attachBaseContext, not while
        // the Service constructor runs (where getSystemService returns null and
        // every device would be capped at 2 permits).
        val activityManager = getSystemService(ACTIVITY_SERVICE) as? android.app.ActivityManager
        val permits = when {
            activityManager?.isLowRamDevice == true -> 1
            (activityManager?.largeMemoryClass ?: 256) >= 512 -> 3
            else -> 2
        }
        Semaphore(permits)
    }
    /** The embedded-JPEG extraction is a metadata open plus one bounded read:
     * a few milliseconds and a small LibRaw instance, but its callers sit on
     * the screen's critical path (grid first paint, the editor placeholder).
     * It takes this single permit of its own instead of a decode permit, so a
     * thumbnail never queues behind whole-frame decodes — on a 2-permit device
     * two open decodes would otherwise hold it for their full second. One at a
     * time still bounds the thumbnail instances live in this process. */
    private val embeddedPermit = Semaphore(1)
    private val cancelJanitor = Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable, "cxo-sandbox-cancel-janitor").apply { isDaemon = true }
    }
    private val stagingRoot by lazy { File(cacheDir, "raw-sandbox").apply { mkdirs() } }

    override fun onCreate() {
        super.onCreate()
        // M5: a crashed decode never reaches its finally block, leaving the
        // PFD copies (source.raw up to 256 MB + out.rgb16le up to 1.2 GB) in
        // raw-sandbox/. Nothing can be in flight before the first client call
        // to a fresh process, so the whole directory is stale here.
        runCatching {
            stagingRoot.listFiles()?.forEach { it.deleteRecursively() }
        }.onFailure { Log.w("CXOSandbox", "staging cleanup failed: ${it.message}") }
        cancelJanitor.scheduleWithFixedDelay({
            try {
                val cutoff = System.currentTimeMillis() - CANCEL_TTL_MS
                cancellations.keys.forEach { token ->
                // Scan cancellations rather than only explicit cancel()
                // calls: a call rejected before it reaches its finally block
                // (a path outside the cache) registers a flag but never
                // clears it. An in-flight call is protected by activeTokens
                // and must keep its flag.
                    val touched = cancelTimestamps[token] ?: 0L
                    if (touched < cutoff && !activeTokens.contains(token)) {
                        cancellations.remove(token)
                        cancelTimestamps.remove(token)
                    }
                }
            } catch (error: Throwable) {
                Log.w("CXOSandbox", "cancel janitor failed: ${error.message}")
            }
        }, 60, 60, TimeUnit.SECONDS)
    }

    override fun onDestroy() {
        cancelJanitor.shutdownNow()
        activeTokens.clear()
        cancellations.clear()
        cancelTimestamps.clear()
        super.onDestroy()
    }

    private val binder = object : IRawSandbox.Stub() {
        override fun decode(mode: Int, input: ParcelFileDescriptor, output: ParcelFileDescriptor,
                            token: Int): RawSandboxResult {
            val flag = cancellations.getOrPut(token) { AtomicBoolean(false) }
            val work = File(stagingRoot, token.toString()).apply { mkdirs() }
            val source = File(work, "source.raw")
            val decoded = File(work, "out.rgb16le")
            activeTokens.add(token)
            var acquired = false
            try {
                // L17: acquire inside try so an InterruptedException (binder
                // thread interrupt) is returned as a normal result instead of
                // escaping the stub and killing the sandbox process.
                decodePermits.acquire()
                acquired = true
                val probe = RawCancellationProbe { flag.get() }
                streamIn(input, source, probe)
                val metadata = runDecode(mode, source, decoded, probe)
                if (probe.isCancelled()) throw CancellationException("RAW 沙箱解码已取消")
                if (metadata != null) streamOut(decoded, output, probe)
                return if (metadata == null) RawSandboxResult(RawSandboxResult.STATUS_NOT_RAW)
                       else RawSandboxResult(RawSandboxResult.STATUS_OK, metadata)
            } catch (cancelled: CancellationException) {
                return RawSandboxResult(RawSandboxResult.STATUS_CANCELLED)
            } catch (interrupted: InterruptedException) {
                Thread.currentThread().interrupt()
                return RawSandboxResult(RawSandboxResult.STATUS_CANCELLED)
            } catch (error: Throwable) {
                Log.w("CXOSandbox", "decode mode=$mode failed: ${error.message}")
                return RawSandboxResult(RawSandboxResult.STATUS_ERROR, "${error.javaClass.simpleName}: ${error.message}")
            } finally {
                if (acquired) decodePermits.release()
                activeTokens.remove(token)
                cancellations.remove(token)
                cancelTimestamps.remove(token)
                work.deleteRecursively()
            }
        }

        override fun decodePath(mode: Int, inputPath: String, outputPath: String, token: Int): RawSandboxResult {
            val flag = cancellations.getOrPut(token) { AtomicBoolean(false) }
            val source = sharedPath(inputPath) ?: return RawSandboxResult(RawSandboxResult.STATUS_REJECTED, "Path outside sandbox cache: $inputPath")
            val decoded = sharedPath(outputPath) ?: return RawSandboxResult(RawSandboxResult.STATUS_REJECTED, "Path outside sandbox cache: $outputPath")
            activeTokens.add(token)
            var acquired = false
            return try {
                // L17: acquire inside try so an InterruptedException is a
                // normal STATUS_CANCELLED result, not an escaping stub throw.
                decodePermits.acquire()
                acquired = true
                val probe = RawCancellationProbe { flag.get() }
                val metadata = runDecode(mode, source, decoded, probe)
                if (probe.isCancelled()) throw CancellationException("RAW 沙箱解码已取消")
                if (metadata == null) RawSandboxResult(RawSandboxResult.STATUS_NOT_RAW)
                else RawSandboxResult(RawSandboxResult.STATUS_OK, metadata)
            } catch (cancelled: CancellationException) {
                RawSandboxResult(RawSandboxResult.STATUS_CANCELLED)
            } catch (interrupted: InterruptedException) {
                Thread.currentThread().interrupt()
                RawSandboxResult(RawSandboxResult.STATUS_CANCELLED)
            } catch (error: Throwable) {
                Log.w("CXOSandbox", "decodePath mode=$mode failed: ${error.message}")
                RawSandboxResult(RawSandboxResult.STATUS_ERROR, "${error.javaClass.simpleName}: ${error.message}")
            } finally {
                if (acquired) decodePermits.release()
                activeTokens.remove(token)
                cancellations.remove(token)
                cancelTimestamps.remove(token)
            }
        }

        override fun probeRaw(input: ParcelFileDescriptor, token: Int): RawSandboxResult = withSource(input, token) { src, probe ->
            RawSandboxResult(RawSandboxResult.STATUS_OK, NativeRawBridge.probeRaw(src.absolutePath, probe).toString())
        }

        override fun probeRawPath(inputPath: String, token: Int): RawSandboxResult {
            val flag = cancellations.getOrPut(token) { AtomicBoolean(false) }
            val src = sharedPath(inputPath) ?: return RawSandboxResult(RawSandboxResult.STATUS_REJECTED, "Path outside sandbox cache: $inputPath")
            activeTokens.add(token)
            return try {
                val probe = RawCancellationProbe { flag.get() }
                if (probe.isCancelled()) return RawSandboxResult(RawSandboxResult.STATUS_CANCELLED)
                RawSandboxResult(RawSandboxResult.STATUS_OK, NativeRawBridge.probeRaw(src.absolutePath, probe).toString())
            } catch (cancelled: CancellationException) {
                RawSandboxResult(RawSandboxResult.STATUS_CANCELLED)
            } catch (error: Throwable) {
                Log.w("CXOSandbox", "probeRawPath failed: ${error.message}")
                RawSandboxResult(RawSandboxResult.STATUS_ERROR, error.message)
            } finally {
                activeTokens.remove(token)
                cancellations.remove(token)
                cancelTimestamps.remove(token)
            }
        }

        override fun probeDimensions(input: ParcelFileDescriptor, token: Int): RawSandboxResult = withSource(input, token) { src, probe ->
            RawSandboxResult(RawSandboxResult.STATUS_OK, NativeRawBridge.probeRawDimensions(src.absolutePath, probe).toString())
        }

        override fun probeDimensionsPath(inputPath: String, token: Int): RawSandboxResult {
            val flag = cancellations.getOrPut(token) { AtomicBoolean(false) }
            val src = sharedPath(inputPath) ?: return RawSandboxResult(RawSandboxResult.STATUS_REJECTED, "Path outside sandbox cache: $inputPath")
            activeTokens.add(token)
            return try {
                val probe = RawCancellationProbe { flag.get() }
                if (probe.isCancelled()) return RawSandboxResult(RawSandboxResult.STATUS_CANCELLED)
                RawSandboxResult(RawSandboxResult.STATUS_OK, NativeRawBridge.probeRawDimensions(src.absolutePath, probe).toString())
            } catch (cancelled: CancellationException) {
                RawSandboxResult(RawSandboxResult.STATUS_CANCELLED)
            } catch (error: Throwable) {
                Log.w("CXOSandbox", "probeDimensionsPath failed: ${error.message}")
                RawSandboxResult(RawSandboxResult.STATUS_ERROR, error.message)
            } finally {
                activeTokens.remove(token)
                cancellations.remove(token)
                cancelTimestamps.remove(token)
            }
        }

        override fun decodeEmbeddedJpegToFile(input: ParcelFileDescriptor, outputPath: String, token: Int): RawSandboxResult {
            val out = sharedPath(outputPath)
                ?: return RawSandboxResult(RawSandboxResult.STATUS_REJECTED, "Path outside sandbox cache: $outputPath")
            return withEmbeddedGate {
                withSource(input, token) { src, probe ->
                    writeEmbeddedJpeg(src, out, probe)
                }
            }
        }

        override fun decodeEmbeddedJpegPathToFile(inputPath: String, outputPath: String, token: Int): RawSandboxResult {
            val flag = cancellations.getOrPut(token) { AtomicBoolean(false) }
            val src = sharedPath(inputPath) ?: return RawSandboxResult(RawSandboxResult.STATUS_REJECTED, "Path outside sandbox cache: $inputPath")
            val out = sharedPath(outputPath)
                ?: return RawSandboxResult(RawSandboxResult.STATUS_REJECTED, "Path outside sandbox cache: $outputPath")
            activeTokens.add(token)
            return withEmbeddedGate {
                try {
                    val probe = RawCancellationProbe { flag.get() }
                    if (probe.isCancelled()) RawSandboxResult(RawSandboxResult.STATUS_CANCELLED)
                    else writeEmbeddedJpeg(src, out, probe)
                } catch (cancelled: CancellationException) {
                    RawSandboxResult(RawSandboxResult.STATUS_CANCELLED)
                } catch (error: Throwable) {
                    Log.w("CXOSandbox", "decodeEmbeddedJpegPathToFile failed: ${error.message}")
                    RawSandboxResult(RawSandboxResult.STATUS_ERROR, error.message)
                } finally {
                    activeTokens.remove(token)
                    cancellations.remove(token)
                    cancelTimestamps.remove(token)
                }
            }
        }

        /** L16: the embedded JPEG goes to a shared cache file instead of a
         * Binder ByteArray. The size is reported in metadata so the caller can
         * verify the whole payload landed. */
        private fun writeEmbeddedJpeg(src: File, out: File, probe: RawCancellationProbe): RawSandboxResult {
            val bytes = NativeRawBridge.decodeEmbeddedJpeg(src.absolutePath, probe)
            probe.check()
            FileOutputStream(out).use { stream -> stream.write(bytes) }
            return RawSandboxResult(RawSandboxResult.STATUS_OK, metadata = bytes.size.toString())
        }

        override fun cancel(token: Int) {
            // A watcher may signal before decode() registers the token (fast
            // decodes / pre-cancelled calls). Remember it so registration
            // reuses an already-set flag instead of losing the cancellation.
            // The janitor bounds how long an unused token survives.
            cancellations.computeIfAbsent(token) { AtomicBoolean(false) }.set(true)
            cancelTimestamps[token] = System.currentTimeMillis()
        }

        override fun crashForTest() {
            NativeRawBridge.nativeCrashForTest()
        }
    }

    /** Run one decode mode through the unchanged native JNI. Returns null when
     * the profiled-DNG decoders declined the file (NOT_RAW). */
    private fun runDecode(mode: Int, source: File, decoded: File, probe: RawCancellationProbe): String? = when (mode) {
        MODE_SRGB -> NativeRawBridge.decode(source.absolutePath, decoded.absolutePath, probe)
        MODE_CAMERA -> NativeRawBridge.decodeCamera(source.absolutePath, decoded.absolutePath, probe)
        MODE_APPLE_PRORAW -> NativeRawBridge.decodeAppleProRaw(source.absolutePath, decoded.absolutePath, probe)
        MODE_INDIGO -> NativeRawBridge.decodeIndigoDng(source.absolutePath, decoded.absolutePath, probe)
        MODE_INDIGO_LINEAR -> NativeRawBridge.decodeIndigoLinearDng(source.absolutePath, decoded.absolutePath, probe)
        else -> throw IllegalArgumentException("Unknown RAW sandbox decode mode=$mode")
    }

    /** The path transport only accepts files inside this process's own cache
     * directory. Both processes share the same UID and data directory, so a
     * path handed over by the main process is normally under that tree; any
     * other path is refused instead of letting the sandbox read or write
     * arbitrary locations. */
    private fun sharedPath(path: String): File? {
        val file = try { File(path).canonicalFile } catch (_: Throwable) { return null }
        val root = try { cacheDir.canonicalFile } catch (_: Throwable) { return null }
        val rootPath = root.path + File.separator
        return if (file.path.startsWith(rootPath)) file else null
    }

    /** Stage input into a per-call private file, run [block], clean up. */
    private inline fun withSource(input: ParcelFileDescriptor, token: Int,
                                  block: (File, RawCancellationProbe) -> RawSandboxResult): RawSandboxResult {
        val flag = cancellations.getOrPut(token) { AtomicBoolean(false) }
        val work = File(stagingRoot, "p$token").apply { mkdirs() }
        val source = File(work, "source.raw")
        activeTokens.add(token)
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
            activeTokens.remove(token)
            cancellations.remove(token)
            cancelTimestamps.remove(token)
            work.deleteRecursively()
        }
    }

    /** C-6: embedded-preview extraction runs a native LibRaw pass too, so it is
     * bounded — by [embeddedPermit], not by the decode pool (see there). An
     * interrupt while waiting is returned as a normal cancelled result, like
     * the decode paths (L17). */
    private fun withEmbeddedGate(block: () -> RawSandboxResult): RawSandboxResult {
        try {
            embeddedPermit.acquire()
        } catch (interrupted: InterruptedException) {
            Thread.currentThread().interrupt()
            return RawSandboxResult(RawSandboxResult.STATUS_CANCELLED)
        }
        try {
            return block()
        } finally {
            embeddedPermit.release()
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
        require(src.length() <= MAX_RGB16_BYTES) {
            "RAW sandbox output exceeds size limit: ${src.length()} bytes"
        }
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
        const val MODE_INDIGO_LINEAR = 4
        /** Cancel flags for tokens that never reach a decode are stale after
         * this long; kept bounded by the janitor. */
        private const val CANCEL_TTL_MS = 120_000L
        /** Same ceiling as RawSrgb16Photo.MAX_RGB_BYTES (200MP * 6 bytes). */
        private const val MAX_RGB16_BYTES = 200_000_000L * 6L
    }
}
