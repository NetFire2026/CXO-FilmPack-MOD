package dev.cxo.filmpack.app

import android.net.Uri
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.test.InstrumentationTestCase
import java.io.File
import java.security.MessageDigest

/** M13: Apple ProRAW is the one route still using the multi-threaded
 *  [CxoThreadedHost] (Indigo/lossy-JPEG CFA were moved back to the plain
 *  single-thread host after that host corrupted them). This test decodes the
 *  same 60 MP class fixture twice — production threaded host vs the
 *  `debug.cxo.prorawthreads=0` single-thread bypass — and requires the RGB16
 *  cache to be byte-identical. No production code changes: the switch only
 *  selects a plain `dng_host` for the differential run.
 *
 *  Fixture: `/data/local/tmp/IMG_1800.DNG` (8064×6048 ProRAW) by default;
 *  override with `-e prorawJxlFixture IMG_4594.DNG` for the JXL payload. */
@Suppress("DEPRECATION")
class ProRawThreadedHostParityTest : InstrumentationTestCase() {
    private val context get() = instrumentation.targetContext

    private fun shell(command: String) {
        ParcelFileDescriptor.AutoCloseInputStream(
            instrumentation.uiAutomation.executeShellCommand(command)
        ).use { it.readBytes() }
    }

    private fun fixture(name: String): File {
        val file = File(context.cacheDir, "raw-fixtures/$name")
        if (!file.isFile || file.length() < 1_000_000) {
            file.parentFile!!.mkdirs()
            ParcelFileDescriptor.AutoCloseInputStream(
                instrumentation.uiAutomation.executeShellCommand("cat /data/local/tmp/$name")
            ).use { input -> file.outputStream().use { input.copyTo(it) } }
        }
        assertTrue("Stage actual ProRAW fixture $name in /data/local/tmp", file.length() > 1_000_000)
        return file
    }

    private fun sha256(digest: MessageDigest, data: ShortArray, length: Int) {
        val bytes = ByteArray(length * 2)
        for (i in 0 until length) {
            val v = data[i].toInt()
            bytes[i * 2] = (v and 0xFF).toByte()
            bytes[i * 2 + 1] = ((v ushr 8) and 0xFF).toByte()
        }
        digest.update(bytes, 0, bytes.size)
    }

    private data class Decode(val width: Int, val height: Int, val sha256: String,
                              val hostThreads: Int, val stageMs: Double, val totalMs: Double)

    private fun decode(uri: Uri): Decode {
        RawPhotoStore(context).use { store ->
            requireNotNull(store.openAppleProRaw(uri)).use { raw ->
                assertEquals("prophoto_linear_q15", raw.colorDomain)
                val row = ShortArray(raw.width * 3)
                val digest = MessageDigest.getInstance("SHA-256")
                for (y in 0 until raw.height) {
                    raw.readRows(y, 1, row)
                    sha256(digest, row, row.size)
                }
                val hash = digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
                return Decode(raw.width, raw.height, hash,
                    raw.metadata.optInt("perfHostThreads", -1),
                    raw.metadata.optDouble("perfStageMs", -1.0),
                    raw.metadata.optDouble("perfTotalMs", -1.0))
            }
        }
    }

    fun testProRawThreadedHostMatchesSingleThreadReference() {
        val name = (instrumentation as android.test.InstrumentationTestRunner)
            .arguments?.getString("prorawJxlFixture") ?: "IMG_1800.DNG"
        val uri = Uri.fromFile(fixture(name))
        // Warm the file into the page cache once so the two runs differ only in
        // the host, then clear cache slots between runs via fresh stores.
        try {
            shell("setprop debug.cxo.prorawthreads 0")
            val single = try { decode(uri) } finally { shell("setprop debug.cxo.prorawthreads ''") }
            val threaded = decode(uri)
            assertEquals("threaded and single-thread ProRAW cache must be byte-identical",
                single.sha256, threaded.sha256)
            assertEquals(single.width, threaded.width)
            assertEquals(single.height, threaded.height)
            assertEquals("single-thread bypass must run the plain host", 1, single.hostThreads)
            assertTrue("production host must report >1 thread on a multi-core device",
                threaded.hostThreads > 1)
            instrumentation.sendStatus(2, Bundle().apply {
                putString("prorawHostParity",
                    "$name ${threaded.width}x${threaded.height} sha=${threaded.sha256.take(16)} " +
                        "threads=${threaded.hostThreads} singleMs=${"%.0f".format(single.totalMs)} " +
                        "threadedMs=${"%.0f".format(threaded.totalMs)}")
            })
        } finally {
            shell("setprop debug.cxo.prorawthreads ''")
        }
    }
}
