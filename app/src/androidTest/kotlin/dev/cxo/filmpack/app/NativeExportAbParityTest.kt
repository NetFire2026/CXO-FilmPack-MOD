package dev.cxo.filmpack.app

import android.net.Uri
import android.os.ParcelFileDescriptor
import android.test.InstrumentationTestCase
import android.util.Log
import dev.cxo.filmpack.core.NativeGrain8Geometry
import dev.cxo.filmpack.core.NativeGrainNativeStatus
import dev.cxo.filmpack.core.RawRgbFilmStatus
import java.io.File
import java.security.MessageDigest

/** End-to-end export A/B for MP5 (RawRgbFilmRenderer native) and MP6 (grain
 *  kernel native): the same real RAW photo is exported twice with the Kotlin
 *  reference (debug.cxo.rgbfilm=kotlin / debug.cxo.grain=kotlin) and with the
 *  native kernels, and the produced files must be byte-identical. */
@Suppress("DEPRECATION")
class NativeExportAbParityTest : InstrumentationTestCase() {

    private fun shell(command: String) {
        ParcelFileDescriptor.AutoCloseInputStream(
            instrumentation.uiAutomation.executeShellCommand(command)
        ).use { it.readBytes() }
    }

    private fun withModes(rgbFilm: String, grain: String, block: () -> Unit) {
        shell("setprop debug.cxo.rgbfilm $rgbFilm")
        shell("setprop debug.cxo.grain $grain")
        try { block() } finally {
            shell("setprop debug.cxo.rgbfilm ''")
            shell("setprop debug.cxo.grain ''")
        }
    }

    private fun fixture(name: String): File {
        val context = instrumentation.targetContext
        val file = File(context.cacheDir, "raw-fixtures/$name")
        if (!file.isFile || file.length() < 1_000_000) {
            file.parentFile!!.mkdirs()
            ParcelFileDescriptor.AutoCloseInputStream(
                instrumentation.uiAutomation.executeShellCommand("cat /data/local/tmp/$name")
            ).use { input -> file.outputStream().use { input.copyTo(it) } }
        }
        assertTrue("Stage actual RAW fixture $name in /data/local/tmp", file.length() > 1_000_000)
        return file
    }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(65536)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
    }

    private fun exportOnce(uri: Uri, token: String, grainToken: String?, withGrain: Boolean,
                           output: File): Triple<String, Long, String> {
        val context = instrumentation.targetContext
        PhotoProcessor(context).use { engine ->
            val film = engine.films.single { it.token == token }
            GrainPackStore(context).use { store ->
                val layer = if (withGrain) {
                    val preview = engine.decodeGrainPreview(uri)
                    try {
                        val request = engine.grainRequest(preview, film, grainToken ?: token,
                            NativeGrain8Geometry.Format.SMALL, 1f, 100, 17, fullResolution = true)
                        store.prepare(request)
                    } finally { preview.bitmap.recycle() }
                } else null
                val result = engine.export(uri, film, Uri.fromFile(output), {}, { false },
                    100, layer, settings = ExportSettings(ExportFormat.JPEG))
                assertFalse("export must not resize", result.resized)
                val path = "rawRgb=${RawRgbFilmStatus.reason} grainPath=${NativeGrainNativeStatus.reason}"
                return Triple(sha256(output), output.length(), path)
            }
        }
    }

    fun testRealRawExportMatchesBetweenKotlinAndNative() {
        // Foreground activity with keep-screen-on: MIUI freezes a background
        // instrumentation process mid-run.
        val context = instrumentation.targetContext
        val activity = instrumentation.startActivitySync(
            android.content.Intent(context, MainActivity::class.java)
                .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
        instrumentation.runOnMainSync {
            activity.window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
        try {
            runExportAb()
        } finally {
            instrumentation.runOnMainSync { activity.finish() }
        }
    }

    private fun runExportAb() {
        val context = instrumentation.targetContext
        val source = fixture("P1035087.RW2")
        val uri = Uri.fromFile(source)
        // KodakEIR is one of the RGB0 films (MP5 native kernel) and the export
        // also applies grain (MP6 native kernel), so one export covers both.
        val cases = listOf(
            Triple("KodakEIR", "KodakPortra400", true),
            Triple("KodakPortra400", "KodakPortra400", true),
        )
        for ((token, grainToken, withGrain) in cases) {
            val reference = File(context.cacheDir, "ab-parity-kotlin-$token.jpg")
            val native = File(context.cacheDir, "ab-parity-native-$token.jpg")
            try {
                var kotlinHash = ""; var kotlinBytes = 0L; var kotlinPath = ""
                var nativeHash = ""; var nativeBytes = 0L; var nativePath = ""
                var kotlinMs = 0L; var nativeMs = 0L
                withModes("kotlin", "kotlin") {
                    val started = System.nanoTime()
                    val result = exportOnce(uri, token, grainToken, withGrain, reference)
                    kotlinMs = (System.nanoTime() - started) / 1_000_000
                    kotlinHash = result.first; kotlinBytes = result.second; kotlinPath = result.third
                }
                withModes("", "") {
                    val started = System.nanoTime()
                    val result = exportOnce(uri, token, grainToken, withGrain, native)
                    nativeMs = (System.nanoTime() - started) / 1_000_000
                    nativeHash = result.first; nativeBytes = result.second; nativePath = result.third
                }
                Log.i("CXOPerf", "exportParity token=$token grain=$withGrain kotlinHash=$kotlinHash nativeHash=$nativeHash " +
                    "kotlinBytes=$kotlinBytes nativeBytes=$nativeBytes kotlinMs=$kotlinMs nativeMs=$nativeMs " +
                    "kotlinPath=[$kotlinPath] nativePath=[$nativePath]")
                assertTrue("Kotlin reference must be used: $kotlinPath", kotlinPath.contains("kotlin-ab"))
                assertTrue("Native kernels must be ready: $nativePath", nativePath.contains("rawRgb=ready") || nativePath.contains("rawRgb=unused"))
                assertTrue("Native grain must be ready: $nativePath", nativePath.contains("grainPath=ready"))
                assertEquals("$token export size", kotlinBytes, nativeBytes)
                assertEquals("$token export bytes must match bit for bit", kotlinHash, nativeHash)
            } finally { reference.delete(); native.delete() }
        }
    }
}
