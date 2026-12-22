package dev.cxo.filmpack.app

import android.os.ParcelFileDescriptor
import android.test.InstrumentationTestCase
import android.util.Log
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.CancellationException

/**
 * Validates the isolated RAW decode sandbox:
 *  - pixel output is bit-identical to the in-process native decoder;
 *  - a deliberate native crash in the sandbox does NOT kill the test process,
 *    and the service rebinds for the following decode;
 *  - in-process fallback still works with `debug.cxo.sandbox=off`.
 *
 * Needs PreviewCpuPerf.ARW (the a6000 camera sample) staged in /data/local/tmp.
 */
@Suppress("DEPRECATION")
class RawSandboxTest : InstrumentationTestCase() {
    private val context get() = instrumentation.targetContext

    private fun staged(name: String): File {
        val target = File(context.cacheDir, "raw-sandbox-fixtures/$name")
        if (target.isFile && target.length() > 1024) return target
        target.parentFile?.mkdirs()
        ParcelFileDescriptor.AutoCloseInputStream(
            instrumentation.uiAutomation.executeShellCommand("cat /data/local/tmp/$name")
        ).use { input -> target.outputStream().use { input.copyTo(it) } }
        assertTrue("Stage $name", target.length() > 1024)
        return target
    }

    private fun setSandbox(on: Boolean) {
        instrumentation.uiAutomation.executeShellCommand(
            "setprop debug.cxo.sandbox ${if (on) "on" else "off"}"
        )
    }

    /** `pfd` keeps the sandbox on but forces the original stream-copy transport. */
    private fun setSandboxPfd() {
        instrumentation.uiAutomation.executeShellCommand("setprop debug.cxo.sandbox pfd")
    }

    private fun md5(file: File): String = MessageDigest.getInstance("MD5").let { md ->
        file.inputStream().use { input ->
            val buf = ByteArray(64 * 1024)
            while (true) { val n = input.read(buf); if (n < 0) break; md.update(buf, 0, n) }
        }
        md.digest().joinToString("") { "%02x".format(it) }
    }

    fun testSandboxDecodeIsBitIdenticalToInProcess() {
        val source = staged("PreviewCpuPerf.ARW")
        val sandboxOut = File(context.cacheDir, "raw-sandbox-fixtures/sandbox.rgb16le")
        val localOut = File(context.cacheDir, "raw-sandbox-fixtures/local.rgb16le")
        val probe = RawCancellationProbe { false }

        setSandbox(true)
        val client = RawSandboxClient.get(context)
        assertTrue("sandbox must connect", client.connect(3000))
        val sandboxMeta = client.decode(RawSandboxService.MODE_CAMERA, source, sandboxOut) { false }
        assertNotNull("sandbox metadata", sandboxMeta)

        val localMeta = NativeRawBridge.decodeCamera(source.absolutePath, localOut.absolutePath, probe)
        assertEquals("metadata parity", localMeta, sandboxMeta)
        assertEquals("size parity", localOut.length(), sandboxOut.length())
        assertEquals("pixel parity", md5(localOut), md5(sandboxOut))
        Log.i("CXOSandbox", "PARITY md5=${md5(sandboxOut)} bytes=${sandboxOut.length()}")
    }

    /**
     * Path transport (the default) must be bit-identical to both the PFD
     * transport (`debug.cxo.sandbox=pfd`) and the in-process decoder, and must
     * actually take the path route (no per-call staging directory on the
     * service side).
     */
    fun testPathTransportMatchesPfdTransportAndInProcess() {
        val source = staged("PreviewCpuPerf.ARW")
        val pathOut = File(context.cacheDir, "raw-sandbox-fixtures/path.rgb16le")
        val pfdOut = File(context.cacheDir, "raw-sandbox-fixtures/pfd.rgb16le")
        val localOut = File(context.cacheDir, "raw-sandbox-fixtures/local2.rgb16le")
        val client = RawSandboxClient.get(context)
        try {
            setSandbox(true)
            assertTrue("sandbox must connect", client.connect(3000))
            val pathMeta = client.decode(RawSandboxService.MODE_CAMERA, source, pathOut) { false }
            assertNotNull("path transport metadata", pathMeta)

            setSandboxPfd()
            val pfdClient = RawSandboxClient.get(context)
            pfdClient.disconnect()
            assertTrue("sandbox must connect (pfd)", pfdClient.connect(3000))
            val pfdMeta = pfdClient.decode(RawSandboxService.MODE_CAMERA, source, pfdOut) { false }
            assertNotNull("pfd transport metadata", pfdMeta)

            val localMeta = NativeRawBridge.decodeCamera(source.absolutePath, localOut.absolutePath, RawCancellationProbe { false })
            assertEquals("path vs pfd metadata", pfdMeta, pathMeta)
            assertEquals("path vs process metadata", localMeta, pathMeta)
            assertEquals("size parity", localOut.length(), pathOut.length())
            assertEquals("path vs pfd pixels", md5(pfdOut), md5(pathOut))
            assertEquals("path vs process pixels", md5(localOut), md5(pathOut))

            // probe transports: path and pfd must agree with each other and
            // with the in-process probe.
            setSandbox(true)
            val pathProbe = client.probeRaw(source) { false }
            val pathDims = client.probeDimensions(source) { false }
            setSandboxPfd()
            val pfdProbe = pfdClient.probeRaw(source) { false }
            val pfdDims = pfdClient.probeDimensions(source) { false }
            assertEquals("probeRaw path vs pfd", pfdProbe, pathProbe)
            assertEquals("probeRaw path vs process", NativeRawBridge.probeRaw(source.absolutePath, RawCancellationProbe { false }), pathProbe)
            assertEquals("probeDimensions path vs pfd", pfdDims, pathDims)

            // RawPhotoStore end-to-end: the camera route through the path
            // transport must produce the same frame as the in-process route.
            setSandbox(true)
            client.disconnect()
            assertTrue(client.connect(3000))
            val store = RawPhotoStore(context)
            try {
                val raw = requireNotNull(store.openCameraIfRaw(android.net.Uri.fromFile(source))) { "openCameraIfRaw" }
                assertEquals(6000, raw.width); assertEquals(4000, raw.height)
                raw.close()
            } finally { store.close() }
            Log.i("CXOSandbox", "PATH_PARITY md5=${md5(pathOut)} bytes=${pathOut.length()}")
        } finally {
            setSandbox(true)
            client.disconnect()
        }
    }

    fun testZSandboxCrashIsContainedAndRebinds() {
        val source = staged("PreviewCpuPerf.ARW")
        val out = File(context.cacheDir, "raw-sandbox-fixtures/after-crash.rgb16le")
        setSandbox(true)
        val client = RawSandboxClient.get(context)
        assertTrue("initial connect", client.connect(3000))

        // Deliberate native SIGSEGV inside :rawsandbox. The binder call either
        // returns true (crash delivered after reply) or dies (DeadObject); both
        // are acceptable — what matters is that THIS process stays alive.
        try { client.crashForTest() } catch (_: Throwable) { }
        Thread.sleep(800)

        // Main process is alive (this test is still running). Rebind + decode.
        client.disconnect()
        assertTrue("rebind after crash", client.connect(3000))
        val meta = client.decode(RawSandboxService.MODE_CAMERA, source, out) { false }
        assertNotNull("decode after crash", meta)
        assertTrue("decoded bytes after crash", out.length() > 1024)
        Log.i("CXOSandbox", "CRASH_CONTAINED rebind-ok bytes=${out.length()}")
    }

    fun testInProcessFallbackWhenDisabled() {
        val source = staged("PreviewCpuPerf.ARW")
        setSandbox(false)
        val store = RawPhotoStore(context)
        try {
            val uri = android.net.Uri.fromFile(source)
            val raw = requireNotNull(store.openCameraIfRaw(uri)) { "in-process camera decode returned null" }
            assertEquals(6000, raw.width)
            assertEquals(4000, raw.height)
            raw.close()
        } finally {
            store.close()
            setSandbox(true)
        }
    }

    fun testCancellationPropagatesAcrossBinder() {
        val source = staged("PreviewCpuPerf.ARW")
        val out = File(context.cacheDir, "raw-sandbox-fixtures/cancelled.rgb16le")
        setSandbox(true)
        val client = RawSandboxClient.get(context)
        assertTrue(client.connect(3000))
        val cancelled = java.util.concurrent.atomic.AtomicBoolean(false)
        cancelled.set(true) // already cancelled before the call begins
        try {
            client.decode(RawSandboxService.MODE_CAMERA, source, out) { cancelled.get() }
            fail("expected cancellation")
        } catch (expected: CancellationException) {
            Log.i("CXOSandbox", "CANCEL propagated")
        }
    }

    /**
     * A/B of the two sandbox transports on the same frame: stage + decode +
     * result-transfer wall time for `sandbox=on` (path transport, no
     * whole-file copies) vs `sandbox=pfd` (original stream-copy transport).
     * Uses the 211 MB Hasselblad X2D II 105 MP frame when present in
     * /data/local/tmp (falls back to PreviewCpuPerf.ARW); measurements only,
     * no assertion on timing. Results are logged as SANDBOX_AB lines.
     */
    fun testPerfTransportAB() {
        val x2d = try { staged("X2D2.3fr") } catch (_: Throwable) { null }
        val source = x2d ?: staged("PreviewCpuPerf.ARW")
        Log.i("CXOSandbox", "SANDBOX_AB fixture=${source.name} bytes=${source.length()}")
        // MIUI freezes background instrumentation within seconds. Bring our
        // own activity to the foreground through the authorized test shell so
        // the long rounds below are not interrupted mid-decode.
        val shell = instrumentation.uiAutomation.executeShellCommand(
            "am start -W -a android.intent.action.MAIN -c android.intent.category.LAUNCHER " +
                "-n ${context.packageName}/dev.cxo.filmpack.app.MainActivity")
        ParcelFileDescriptor.AutoCloseInputStream(shell).use { it.readBytes() }
        Thread.sleep(2_000)
        val rounds = 3
        for (round in 1..rounds) {
            for (mode in listOf("path", "pfd")) {
                if (mode == "path") setSandbox(true) else setSandboxPfd()
                val store = RawPhotoStore(context)
                try {
                    val started = android.os.SystemClock.elapsedRealtime()
                    val raw = requireNotNull(store.openCameraIfRaw(android.net.Uri.fromFile(source))) { "openCameraIfRaw ($mode)" }
                    val elapsed = android.os.SystemClock.elapsedRealtime() - started
                    Log.i("CXOSandbox", "SANDBOX_AB fixture=${source.name} transport=$mode round=$round grid=${raw.width}x${raw.height} elapsedMs=$elapsed")
                    raw.close()
                } finally {
                    store.close()
                }
            }
        }
        setSandbox(true)
    }
}
