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
}
