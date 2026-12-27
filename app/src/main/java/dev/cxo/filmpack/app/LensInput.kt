package dev.cxo.filmpack.app

import android.net.Uri
import dev.cxo.filmpack.app.post.PostEditingSettings
import java.util.concurrent.Executor

/** Immutable editor snapshot. Access the processor and grain store only on its owner. */
internal class LensInput(
    val worker: Executor, val engine: PhotoProcessor, val uri: Uri, val film: FilmChoice,
    val strength: Int, val post: PostEditingSettings, val grain: () -> PhotoGrainLayer?
)

data class LensRecipe(
    val profile: String,
    val aperture: Float,
    val x: Float,
    val y: Float,
    val enabled: Boolean = true,
    val dofWidth: Float = 0.14f,
    val catEye: Float? = null,
    val swirl: Float? = null,
    val highlightBoost: Float? = null,
    val chromatic: Float? = null,
) {
    init {
        require(aperture in .95f..8f && x in 0f..1f && y in 0f..1f)
    }

    val isActive: Boolean
        get() = enabled && aperture < 7.99f

    fun clamped(): LensRecipe = copy(
        aperture = if (aperture.isFinite()) aperture.coerceIn(0.95f, 8.0f) else 1.4f,
        x = if (x.isFinite()) x.coerceIn(0f, 1f) else 0.5f,
        y = if (y.isFinite()) y.coerceIn(0f, 1f) else 0.5f,
        dofWidth = if (dofWidth.isFinite()) dofWidth.coerceIn(0.02f, 0.45f) else 0.14f,
        catEye = catEye?.takeIf { it.isFinite() }?.coerceIn(0f, 1f),
        swirl = swirl?.takeIf { it.isFinite() }?.coerceIn(0f, 1f),
        highlightBoost = highlightBoost?.takeIf { it.isFinite() }?.coerceIn(0f, 1f),
        chromatic = chromatic?.takeIf { it.isFinite() }?.coerceIn(0f, 1f),
    )
}

internal interface LensRows : AutoCloseable {
    fun read(top: Int, count: Int, dst: ShortArray)
}

internal interface LensBridge {
    fun preview(context: android.content.Context, source: android.graphics.Bitmap, input: LensInput,
                setting: LensRecipe, cancelled: () -> Boolean): android.graphics.Bitmap
    fun preview(context: android.content.Context, source: android.graphics.Bitmap, input: LensInput,
                setting: LensRecipe, quick: Boolean, skipGrain: Boolean, cancelled: () -> Boolean): android.graphics.Bitmap =
        preview(context, source, input, setting, cancelled)
    fun rows(context: android.content.Context, bitmap: android.graphics.Bitmap, setting: LensRecipe,
             w: Int, h: Int, exif: Int, rgb: Boolean, read: (Int,Int,ShortArray)->Unit,
             cancelled: () -> Boolean, sourceUri: android.net.Uri? = null): LensRows
}
