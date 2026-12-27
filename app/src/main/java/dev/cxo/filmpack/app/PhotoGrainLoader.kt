package dev.cxo.filmpack.app

import dev.cxo.filmpack.core.NativeGrain8Catalog
import dev.cxo.filmpack.core.NativeGrain8ColorLut
import dev.cxo.filmpack.core.NativeGrain8Geometry
import dev.cxo.filmpack.core.NativeGrain8Patch
import dev.cxo.filmpack.core.NativeGrain8Prepare
import dev.cxo.filmpack.core.NativeGrain8Resources
import dev.cxo.filmpack.core.NativeGrain8Orientation

/** Explicit source and native invocation-level request. Flags describe the rendering/toning context,
 * not merely the selected grain identifier. The caller owns a stable uint32 seed. */
data class PhotoGrainRequest(
    val sourceWidth: Int,
    val sourceHeight: Int,
    val sourceExifOrientation: Int,
    val grainIdentifier: String,
    val format: NativeGrain8Geometry.Format,
    val manualSize: Float,
    val intensity: Int,
    val seed: Long,
    val color: Boolean,
    val neutralizeRedBlue: Boolean,
    val invocationScale: Int = 0,
)

/** Load one original packed RGB8 source on demand and retain one prepared patch.
 * Call from a worker thread. This does not select film aliases/context flags,
 * install a resource pack or adapt arbitrary resized previews. GrainPackStore
 * owns installation (including the bundled asset); this class only owns the
 * decoded resource view and its bounded caches. Returned layers
 * use display coordinates at the requested level0..2; source hashes are checked by
 * the catalog. Source dimensions always refer to the original, never the preview. */
class PhotoGrainLoader(
    private val catalog: NativeGrain8Catalog,
    private val colorLut: NativeGrain8ColorLut,
    private val loadSource: (NativeGrain8Catalog.Definition) -> ByteArray,
) {
    private data class Key(val identifier: String, val scaleBits: Int, val seed: Long, val orientation: Int)
    /** A built kernel is immutable: the patch depends only on the preparation
     *  key and the amplitude table on the definition. A cache hit reuses the
     *  last kernel built for that preparation when intensity and flags match,
     *  so the patch and amplitude table are not copied again per call. One
     *  slot keeps the retained patch copies bounded while a slider moves. */
    private class Cached(val result: NativeGrain8Prepare.Result) {
        var variant: Int = -1
        var kernel: NativeGrain8Patch? = null
    }
    private var reduced: PhotoGrainLayer? = null

    @Synchronized
    fun interactive(request: PhotoGrainRequest, width: Int, height: Int): PhotoGrainLayer {
        val full = prepare(request)
        if (width == full.width && height == full.height) return full
        reduced?.takeIf { it.width == width && it.height == height }?.let { return it }
        val transpose = full.sourceExifOrientation >= 5
        return PhotoGrainLayer(width, height,
            full.kernel.reducedPreview(width, height, full.width, full.height),
            if (transpose) height else width, if (transpose) width else height,
            full.sourceExifOrientation, full.invocationScale).also { reduced = it }
    }

    private var sourceIdentifier: String? = null
    private var sourceRgb: ByteArray? = null
    /** Two slots, not one: a zoomed 1:1 tile needs the *native* preparation
     * (invocationScale 0) while the preview keeps its level-grid one. A single
     * slot would re-synthesise a multi-megapixel patch every time the viewport
     * crossed the detail threshold, in both directions. */
    private val preparations = object : java.util.LinkedHashMap<Key, Cached>(4, .75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Key, Cached>?): Boolean =
            size > 2
    }

    /** Prepare the layer for the photo's native level grid, or for a smaller
     * display grid when [targetDisplayWidth]/[targetDisplayHeight] are given.
     * Interactive previews render a decimated source so the film pass is cheap;
     * the kernel therefore has to be rescaled to that grid as well (the patch
     * scale is grain pixels per image pixel, so shrinking the grid by r scales
     * it by r). Passing the native dimensions is identical to the 1-argument
     * form. */
    @Synchronized
    fun prepare(request: PhotoGrainRequest, targetDisplayWidth: Int = 0,
                targetDisplayHeight: Int = 0): PhotoGrainLayer {
        require(request.sourceWidth > 0 && request.sourceHeight > 0) { "无法读取原照片尺寸" }
        val orientation = NativeGrain8Orientation.fromExifDisplayTransform(request.sourceExifOrientation)
        require(request.invocationScale in 0..2) { "颗粒预览暂只支持0到2级" }
        val width = request.sourceWidth shr request.invocationScale
        val height = request.sourceHeight shr request.invocationScale
        require(width > 0 && height > 0) { "照片尺寸不足以生成该级预览" }
        require(request.intensity in 0..200) { "颗粒强度必须在 0 到 200 之间" }
        require(request.seed in 0..0xFFFFFFFFL) { "颗粒种子必须为无符号32位整数" }
        val nativeDisplayWidth = if (orientation >= 4) height else width
        val nativeDisplayHeight = if (orientation >= 4) width else height
        val scaled = targetDisplayWidth > 0 && targetDisplayHeight > 0 &&
            (targetDisplayWidth != nativeDisplayWidth || targetDisplayHeight != nativeDisplayHeight)
        if (scaled) {
            require(targetDisplayWidth in 1..nativeDisplayWidth && targetDisplayHeight in 1..nativeDisplayHeight) {
                "颗粒预览尺寸超出当前级网格"
            }
        }
        val definition = requireNotNull(catalog[request.grainIdentifier]) { "缺少已验证的颗粒资源映射" }
        val geometry = NativeGrain8Geometry.resolve(definition.grainEnum,request.format,
            request.sourceWidth,request.sourceHeight,request.manualSize,request.invocationScale)
        val ratio = if (scaled) {
            maxOf(targetDisplayWidth, targetDisplayHeight).toFloat() /
                maxOf(nativeDisplayWidth, nativeDisplayHeight).toFloat()
        } else 1f
        val patchScale = geometry.scale * ratio
        require(patchScale.isFinite() && patchScale > 0f) { "颗粒预览缩放比例无效" }
        val key = Key(definition.identifier,patchScale.toRawBits(),request.seed,orientation)
        val source = if (sourceIdentifier == definition.identifier) requireNotNull(sourceRgb)
            else loadSource(definition).copyOf()
        // Commit only a successfully hash-checked preparation. A failed resource
        // read/validation leaves the last valid cache usable.
        val cached = preparations.getOrPut(key) {
            Cached(definition.prepare(source,patchScale,colorLut,request.seed,orientation))
        }
        sourceIdentifier = definition.identifier; sourceRgb = source
        val prepared = cached.result
        // The variant covers everything besides the prepared patch that changes
        // the kernel: intensity (amplitude table), color and neutralize flags.
        val variant = request.intensity shl 2 or (if (request.color) 2 else 0) or
            (if (request.neutralizeRedBlue) 1 else 0)
        val kernel = if (cached.variant == variant) requireNotNull(cached.kernel)
            else NativeGrain8Patch(prepared.bytes,prepared.size,prepared.size,prepared.period,
                definition.amplitude(request.intensity),request.color,request.neutralizeRedBlue)
                .also { cached.variant = variant; cached.kernel = it }
        val rawWidth = if (scaled) (if (orientation >= 4) targetDisplayHeight else targetDisplayWidth) else width
        val rawHeight = if (scaled) (if (orientation >= 4) targetDisplayWidth else targetDisplayHeight) else height
        val displayWidth = if (scaled) targetDisplayWidth else nativeDisplayWidth
        val displayHeight = if (scaled) targetDisplayHeight else nativeDisplayHeight
        return PhotoGrainLayer(displayWidth,displayHeight,kernel,rawWidth,rawHeight,
            request.sourceExifOrientation,request.invocationScale)
    }

    @Synchronized
    fun clear() {
        reduced = null
        sourceIdentifier = null; sourceRgb = null; preparations.clear()
    }

    companion object {
        /** Keep resources open for the lifetime of this loader. The caller
         * supplies/owns its external pack; no resource file is bundled in the APK. */
        fun fromResources(resources: NativeGrain8Resources) = PhotoGrainLoader(resources.catalog,resources.colorLut()) {
            definition -> resources.readSource(definition.grainEnum)
        }
    }
}
