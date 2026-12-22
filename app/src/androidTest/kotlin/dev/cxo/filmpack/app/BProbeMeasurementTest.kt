package dev.cxo.filmpack.app

import android.net.Uri
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.test.InstrumentationTestCase
import dev.cxo.filmpack.app.post.PostEditingSettings
import dev.cxo.filmpack.core.PostProcessSettings
import java.io.File

/**
 * Temporary B-tier measurement probe (P18 decode stage split, P12 post share).
 * Opt-in through -e probeFixtures a,b,c; every number is reported through the
 * existing CXOPerf logcat lines plus a concise cxoProbe status line.
 */
@Suppress("DEPRECATION")
class BProbeMeasurementTest : InstrumentationTestCase() {
    private fun stage(context: android.content.Context, name: String): File {
        val source = File(context.cacheDir, "probe-$name")
        if (!source.isFile || source.length() == 0L) {
            ParcelFileDescriptor.AutoCloseInputStream(instrumentation.uiAutomation.executeShellCommand(
                "cat /data/local/tmp/$name")).use { input -> source.outputStream().use { input.copyTo(it) } }
        }
        return source
    }

    private fun status(message: String) {
        instrumentation.sendStatus(2, Bundle().apply { putString("cxoProbe", message) })
    }

    fun testDecodeAndPostStageProbe() {
        val args = (instrumentation as android.test.InstrumentationTestRunner).arguments
        val names = args.getString("probeFixtures")?.split(',')?.filter { it.isNotBlank() } ?: return
        val postRequested = args.getString("probePost") == "1"
        val context = instrumentation.targetContext
        val film = PhotoProcessor(context).use { it.films.first { choice -> choice.token == "KodakPortra400" } }
        val post = PostEditingSettings(
            PostProcessSettings(exposureEv = .4f, temperature = 15, contrast = 25))
        for (name in names) {
            require(name.matches(Regex("[A-Za-z0-9._-]+")))
            val source = stage(context, name)
            val uri = Uri.fromFile(source)
            RawPhotoStore(context).use { store ->
                val started = SystemClock.elapsedRealtime()
                try {
                    store.openIfRaw(uri)?.use { photo ->
                        status("srgb $name ${photo.width}x${photo.height} model=${photo.model} " +
                            "ms=${SystemClock.elapsedRealtime() - started}")
                    } ?: status("srgb $name declined")
                } catch (failure: Throwable) {
                    status("srgb $name failed ${failure.javaClass.simpleName}: ${failure.message}")
                }
            }
            RawPhotoStore(context).use { store ->
                val started = SystemClock.elapsedRealtime()
                try {
                    store.openCameraIfRaw(uri)?.use { photo ->
                        status("camera $name ${photo.width}x${photo.height} model=${photo.model} " +
                            "ms=${SystemClock.elapsedRealtime() - started}")
                    } ?: status("camera $name declined")
                } catch (failure: Throwable) {
                    status("camera $name failed ${failure.javaClass.simpleName}: ${failure.message}")
                }
            }
            if (!postRequested) continue
            // Preview with non-identity development: RAW_PREVIEW logs prepMs
            // (applyScaledLinearRgb16ToQ15 share), RAW-camera export logs
            // postScaledMs/postRgbMs/postLinearMs per route.
            val output = File(context.cacheDir, "probe-export.jpg")
            try {
                PhotoProcessor(context).use { processor ->
                    val placeholder = android.graphics.Bitmap.createBitmap(160, 100,
                        android.graphics.Bitmap.Config.ARGB_8888)
                    try {
                        runCatching {
                            val edited = processor.render(placeholder, film, {}, { false },
                                rawUri = uri, post = post)
                            edited.recycle()
                        }.onFailure { status("preview $name failed ${it.message}") }
                    } finally { placeholder.recycle() }
                    val started = SystemClock.elapsedRealtime()
                    try {
                        val result = processor.export(uri, film, Uri.fromFile(output), {}, { false }, post = post)
                        status("export $name ${result.width}x${result.height} ms=${result.elapsedMillis}")
                    } catch (failure: Throwable) {
                        status("export $name failed ${failure.javaClass.simpleName}: ${failure.message}")
                    } finally {
                        output.delete()
                    }
                    status("exportDone $name totalMs=${SystemClock.elapsedRealtime() - started}")
                }
            } finally { output.delete() }
        }
    }
}
