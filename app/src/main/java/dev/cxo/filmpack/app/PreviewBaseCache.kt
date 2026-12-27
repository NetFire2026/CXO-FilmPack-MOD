package dev.cxo.filmpack.app

import android.graphics.Bitmap
import dev.cxo.filmpack.core.PostProcessSettings
import java.lang.ref.WeakReference
import java.util.LinkedHashMap
import java.util.concurrent.CancellationException
import kotlin.math.roundToInt

/** Worker-owned developed film/grain output, before output decorations. Never lend its buffers
 * to views or the destructive post renderer.
 *
 * The key includes the photo's content identity plus the development settings,
 * so walking the gallery A→B→A no longer pays for A twice. A few recent bases
 * are retained instead of only the newest: at 1280 px one base is ~4.4 MB, and
 * a three-deep history is what turns a gallery round trip into a memcpy. Small
 * interactive frames are kept separately and more shallowly — they are derived,
 * and regenerating one from a retained full base costs a single downscale. */
internal class PreviewBaseCache(private val interactiveEdge: Int = 640,
                                private val fullSlots: Int = 3,
                                private val smallSlots: Int = 2) : java.io.Closeable {
    /** Canonical cache key covering all stages up to Stage 7 (Grain runs after Stage 5 Portrait). */
    data class PreviewKey(
        val image: Int,
        val film: String,
        val intensity: Int,
        val grain: GrainSettings,
        val development: PostProcessSettings,
        val lens: LensRecipe?,
        val denoise: DenoiseConfig = DenoiseConfig(),
        val perspective: PerspectiveConfig = PerspectiveConfig(),
        val portrait: PortraitConfig = PortraitConfig(),
        val indigoColorMode: IndigoColorMode = IndigoColorMode.LINEAR,
    )
    private val full = recent(fullSlots)
    private val small = recent(smallSlots)

    // The unedited input stays constant across slider values. Keep one reduced
    // copy only during a gesture; renderBase must treat its input as read-only.
    private var inputOwner: WeakReference<Bitmap>? = null
    private var inputGeneration = 0
    private var reducedInput: Bitmap? = null

    private fun releaseInput() {
        reducedInput?.recycle()
        reducedInput = null
        inputOwner = null
    }

    private fun interactiveInput(source: Bitmap): Bitmap {
        val generation = source.generationId
        if (inputOwner?.get() === source && inputGeneration == generation) {
            reducedInput?.let { return it }
        }
        releaseInput()
        return shrink(source).also {
            inputOwner = WeakReference(source)
            inputGeneration = generation
            reducedInput = it
        }
    }

    private fun recent(slots: Int) = object : LinkedHashMap<Any, Bitmap>(4, .75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Any, Bitmap>?): Boolean {
            if (size <= slots) return false
            eldest?.value?.recycle()
            return true
        }
    }

    fun frame(key: Any, source: Bitmap, interactive: Boolean, preserveInputGrid: Boolean = false,
              cancelled: () -> Boolean, renderBase: (Bitmap) -> Bitmap,
              edit: (Bitmap) -> Bitmap): Bitmap {
        fun check() { if (cancelled()) throw CancellationException() }
        check()
        if (!interactive || preserveInputGrid) releaseInput()
        val base = if (!interactive) {
            full[key] ?: run {
                val next = renderBase(source)
                try { check() } catch (failure: Throwable) { next.recycle(); throw failure }
                full[key] = next
                // A new full base invalidates only the small frame built from the
                // same key; other keys keep theirs.
                small.remove(key)?.recycle()
                next
            }
        } else {
            small[key] ?: run {
                val complete = full[key]
                // Any caller that can shrink its input can also render the small
                // frame directly: grain layers are prepared for that target grid
                // by the caller (renderBase receives the shrunken bitmap).
                val next = if (complete != null) shrink(complete) else if (preserveInputGrid) {
                    // Grain has an explicit native coordinate grid. Rendering a
                    // freely resized source would change its size/orientation.
                    val rendered = renderBase(source)
                    try { shrink(rendered) } finally { rendered.recycle() }
                } else {
                    renderBase(interactiveInput(source))
                }
                try { check() } catch (failure: Throwable) { next.recycle(); throw failure }
                small[key] = next
                next
            }
        }
        check()
        val owned = requireNotNull(base.copy(Bitmap.Config.ARGB_8888, true))
        // edit takes ownership (and recycles on cancellation/failure).
        return edit(owned)
    }

    private fun shrink(source: Bitmap): Bitmap {
        val ratio = minOf(1f, interactiveEdge.toFloat() / maxOf(source.width, source.height))
        val width = maxOf(1, (source.width * ratio).roundToInt())
        val height = maxOf(1, (source.height * ratio).roundToInt())
        return if (width == source.width && height == source.height)
            requireNotNull(source.copy(Bitmap.Config.ARGB_8888, false))
        else Bitmap.createScaledBitmap(source, width, height, true).apply { density = source.density }
    }

    override fun close() {
        releaseInput()
        full.values.forEach { it.recycle() }
        small.values.forEach { it.recycle() }
        full.clear(); small.clear()
    }
}
