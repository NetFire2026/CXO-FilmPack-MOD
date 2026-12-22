package dev.cxo.filmpack.app

import android.net.Uri
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.test.InstrumentationTestCase
import java.io.File
import java.security.MessageDigest

/** P10-3 / A-1: the Indigo RGB16 cache is now produced by a parallel row
 *  writer (chunked cxo_parallel::forRows, single ordered fwrite) and the
 *  ProRAW cache by the arm64 NEON row kernel. `debug.cxo.prorawwrite=0`
 *  restores the original serial per-row loops on both routes, so the same
 *  file can be decoded both ways and the full-frame SHA-256 compared
 *  byte-for-byte. Fixture: /data/local/tmp/indigo.dng (Indigo advanced-config
 *  linear DNG; the device copy decodes to a 4032x3024 Stage3 frame). */
@Suppress("DEPRECATION")
class IndigoWriteParityTest : InstrumentationTestCase() {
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
        assertTrue("Stage actual fixture $name in /data/local/tmp", file.length() > 1_000_000)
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
                              val totalMs: Double, val writeMs: Double)

    private fun decode(uri: Uri): Decode {
        RawPhotoStore(context).use { store ->
            requireNotNull(store.openAppleProRaw(uri)) { "fixture did not open as a profiled DNG" }.use { raw ->
                assertEquals("prophoto_linear_q15", raw.colorDomain)
                val row = ShortArray(raw.width * 3)
                val digest = MessageDigest.getInstance("SHA-256")
                for (y in 0 until raw.height) {
                    raw.readRows(y, 1, row)
                    sha256(digest, row, row.size)
                }
                val hash = digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
                return Decode(raw.width, raw.height, hash,
                    raw.metadata.optDouble("perfTotalMs", -1.0),
                    raw.metadata.optDouble("perfWriteMs", -1.0))
            }
        }
    }

    fun testIndigoParallelWriteMatchesSerialCache() {
        val name = (instrumentation as android.test.InstrumentationTestRunner)
            .arguments?.getString("indigoFixture") ?: "indigo.dng"
        val uri = Uri.fromFile(fixture(name))
        try {
            shell("setprop debug.cxo.prorawwrite 0")
            val serial = try { decode(uri) } finally { shell("setprop debug.cxo.prorawwrite ''") }
            val parallel = decode(uri)
            assertEquals("serial and parallel Indigo caches must be byte-identical",
                serial.sha256, parallel.sha256)
            assertEquals(serial.width, parallel.width)
            assertEquals(serial.height, parallel.height)
            instrumentation.sendStatus(2, Bundle().apply {
                putString("indigoWriteParity",
                    "$name ${parallel.width}x${parallel.height} sha=${parallel.sha256.take(16)} " +
                        "serialTotalMs=${"%.0f".format(serial.totalMs)} " +
                        "parallelTotalMs=${"%.0f".format(parallel.totalMs)} " +
                        "serialWriteMs=${"%.0f".format(serial.writeMs)} " +
                        "parallelWriteMs=${"%.0f".format(parallel.writeMs)}")
            })
        } finally {
            shell("setprop debug.cxo.prorawwrite ''")
        }
    }
}
