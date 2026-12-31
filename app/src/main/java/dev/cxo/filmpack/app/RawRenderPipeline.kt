package dev.cxo.filmpack.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Matrix
import android.os.SystemClock
import android.util.Log
import dev.cxo.filmpack.core.PostProcessSettings
import dev.cxo.filmpack.core.PostProcessTransform
import dev.cxo.filmpack.core.FixedWideGamutToSrgb
import dev.cxo.filmpack.core.RawCameraNormalization
import dev.cxo.filmpack.core.RawColorIntentEstimator
import dev.cxo.filmpack.core.RawOriginalTone
import dev.cxo.filmpack.core.RawNegativeProviderCatalog
import dev.cxo.filmpack.core.RawRgbContext
import dev.cxo.filmpack.core.RawRgbGridBaker
import dev.cxo.filmpack.core.RawRgbFilmRenderer
import dev.cxo.filmpack.core.RawHsvFilmRenderer
import dev.cxo.filmpack.core.RawScaleFilterStage
import dev.cxo.filmpack.core.RawSensorToWorking
import java.util.LinkedHashMap
import java.util.concurrent.Callable
import java.util.concurrent.CancellationException
import java.util.concurrent.ExecutionException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/** Camera-linear RAW path with independent source-camera calibration and
 * provider parameters constructed at the actual white-balance temperature.
 */
internal class RawRenderPipeline(context: Context, private val accelerator: PreviewDevelopment? = null) {
    private val context = context.applicationContext
    /** Test/A-B override for preview rows: 0 auto, 1 sequential, >1 fixed workers. */
    internal var previewWorkerOverride: Int = 0
    /** Test/A-B override for detail-tile rows; same contract as the preview one. */
    internal var detailWorkerOverride: Int = 0
    private val cameraProfiles = RawCameraProfiles(this.context)
    private val runtimeBakes = object : LinkedHashMap<String, RawNegativeProviderCatalog.Bake>(4, .75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, RawNegativeProviderCatalog.Bake>?): Boolean = size > 3
    }
    private val rgbContexts = object : LinkedHashMap<String, RawRgbContext>(3, .75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, RawRgbContext>?): Boolean = size > 2
    }
    // A renderer owns a copy of its 65³ grid. Keep it across row batches rather
    // than rebuilding/copying several megabytes for every export chunk.
    private val rgbRenderers = object : LinkedHashMap<String, RawRgbFilmRenderer>(3, .75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, RawRgbFilmRenderer>?): Boolean = size > 2
    }
    // P11: a Bake.renderer() rebuilds a RawHsvFilmRenderer that copies the 65^3
    // grid plus post curves and repacks/validates the native table snapshot.
    // Zoom tiles and repeated previews of the same film/stage used to pay that
    // on every call. Keyed by bake key plus the stage inputs; the renderer is
    // immutable and shared across row workers like rgbRenderers above.
    private val dngRenderers = object : LinkedHashMap<String, RawHsvFilmRenderer>(4, .75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, RawHsvFilmRenderer>?): Boolean = size > 3
    }
    private val negativeProviders by lazy {
        context.assets.open("raw-negative-providers/catalog.cxornp").use(RawNegativeProviderCatalog::read)
    }
    private val fixedProviders by lazy {
        context.assets.open("raw-static-providers/catalog.cxornp").use(RawNegativeProviderCatalog::read)
    }
    private val specialProviders by lazy {
        context.assets.open("raw-special-providers/catalog.cxornp").use(RawNegativeProviderCatalog::read)
    }
    private val cameraBwProviders by lazy { RawCameraBwCatalog(context) }
    // Statistics belong to the decoded photo and development, not the WB/grid
    // cache. Interactive and precise samples/intents occupy different domains;
    // final preview/export always resolve the original full-source mean.
    //
    // One slot was not enough once two sources coexist: a grain-free preview
    // samples the 1280 grid while a grained one and every 1:1 detail tile sample
    // the full frame, and film thumbnails always sample the grid. Alternating
    // between them used to discard a valid 400 ms sample on every pass, so the
    // state is now kept per source and development, two at a time.
    private data class IntentState(
        var sample: RawColorIntentEstimator.SampledImage? = null,
        var rendering: Float? = null,
        val scenes: HashMap<String, Float> = HashMap(),
    )
    private val intents = object : LinkedHashMap<String, IntentState>(4, .75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, IntentState>?): Boolean =
            size > 2
    }
    private var dngSampleId: String? = null
    private var dngSample: RawColorIntentEstimator.SampledImage? = null
    private var interactiveSourceId: String? = null
    private var interactiveSource: RawInteractiveSceneSample? = null
    private val outputCmm by lazy {
        FixedWideGamutToSrgb.read(context.assets.open("films/output-cmm/widegamut-to-srgb.lcmsbin").use { it.readBytes() })
    }

    // Worker-owned. Sample the unchanged sensor grid once, before development.
    // 640² RGB16 costs at most 2.35 MiB. Never use this grid for export or lens rows.
    private class PreviewGrid(val id: String, val width: Int, val height: Int, val data: ShortArray)
    private var previewGrid: PreviewGrid? = null

    internal class PreviewRows(private val data: ShortArray, private val width: Int, val developed: Boolean) {
        operator fun invoke(y: Int, dst: ShortArray) {
            val offset = y * width * 3
            data.copyInto(dst, 0, offset, offset + width * 3)
        }
    }

    internal fun interactiveRows(raw: RawCameraLinear16Photo, width: Int, height: Int,
                                 cancelled: () -> Boolean, settings: PostProcessSettings): PreviewRows? {
        if (max(width, height) > 640) return null
        val grid = previewGrid?.takeIf { it.id == raw.decodeId && it.width == width && it.height == height }
            ?: run {
                val data = ShortArray(width * height * 3)
                val offsets = IntArray(width) { (it.toLong() * raw.width / width).toInt() * 3 }
                val row = ShortArray(raw.width * 3)
                for (y in 0 until height) {
                    checkCancelled(cancelled)
                    raw.readRows((y.toLong() * raw.height / height).toInt(), 1, row)
                    var to = y * width * 3
                    for (from in offsets) {
                        data[to++] = row[from]
                        data[to++] = row[from + 1]
                        data[to++] = row[from + 2]
                    }
                }
                PreviewGrid(raw.decodeId, width, height, data).also { previewGrid = it }
            }
        val scale = RawCameraNormalization.scale(raw.maximumAfterProcess, raw.rawBps) * raw.cameraLinearScale
        val adjusted = accelerator?.develop(grid.data, settings, scale, cancelled)
        return PreviewRows(adjusted ?: grid.data, width, adjusted != null)
    }

    fun supports(source: RawCameraLinear16Photo, film: FilmChoice?): Boolean {
        val camera = cameraProfiles.forModel(source.model, source.make) ?: return false
        return film == null || providerFor(film) != null || cameraBwProviders.supports(camera.id, film.id)
    }

    fun requireSupported(source: RawCameraLinear16Photo, film: FilmChoice?) {
        if (cameraProfiles.forModel(source.model, source.make) == null) {
            throw java.io.IOException("暂不支持这台相机的 RAW：${source.make} ${source.model}（缺少机身标定）")
        }
        if (film != null && !supports(source, film)) {
            throw java.io.IOException("该相机暂不支持「${film.name}」的 RAW 效果，请更换胶片")
        }
    }

    private fun providerFor(film: FilmChoice): RawNegativeProviderCatalog.Film? =
        negativeProviders.film(film.id) ?: fixedProviders.film(film.id) ?: specialProviders.film(film.id)

    /** Linear DNG enters after AdobeColorPart1, with its own source-space
     * matrices. It shares the recovered RAW film providers, never the RGB entry. */
    @Synchronized
    fun prepareDngRows(source: RawSrgb16Photo, film: FilmChoice?, intensity: Int,
                       sensorMatrix: FloatArray, extraMatrix: FloatArray,
                       original: (ShortArray, ShortArray) -> Unit,
                       cancelled: () -> Boolean,
                       development: PostProcessSettings = PostProcessSettings(),
                       interactive: Boolean = false): (ShortArray, FloatArray, Int, Int) -> Unit {
        // Product endpoint: zero removes the entire film route, including its
        // sensor/highlight policy and runtime BW. Recovered core semantics stay intact.
        if (intensity == 0 && film != null) return prepareDngRows(source, null, 100,
            sensorMatrix, extraMatrix, original, cancelled, development, interactive)
        require(source.colorDomain == "prophoto_linear_q15")
        require(intensity in 0..200)
        checkCancelled(cancelled)
        val prepareStarted = SystemClock.elapsedRealtime()
        val adjustment = PostProcessTransform.cached(development)
        val provider = film?.let { providerFor(it)
            ?: throw java.io.IOException("该胶片尚未支持 ProRAW：${it.name}") }
        val temperature = source.metadata.getDouble("dngTemperature").toFloat()
        val key = "DNG:${film?.id}@${temperature.toRawBits()}:${extraMatrix.contentHashCode()}"
        val rgb = if (film != null && film.id in RGB_IDS) {
            synchronized(this) { rgbContexts.getOrPut(key) {
                requireNotNull(provider).rgbContext(temperature, 0f, extraMatrix, ::readCurve)
            } }.let { rgbRendererFor(key to it) }
        } else null
        val bake = if (provider != null && rgb == null) synchronized(this) {
            runtimeBakes.getOrPut(key) { provider.bake(temperature, 0f, extraMatrix, ::readCurve) }
        } else null
        val runtimeBw = provider?.runtimeBw ?: false
        val needsColor = provider?.requiresAdditionalColorStage == true && intensity > 0
        val intents = if (film != null && (!runtimeBw || needsColor)) {
            val decodeId = source.metadata.getString("decodeId")
            val id = "$decodeId:$interactive:$development"
            if (dngSampleId != id) { dngSampleId = id; dngSample = null }
            val sample = dngSample ?: run {
                val sampleStarted = SystemClock.elapsedRealtime()
                val sampled = if (interactive) interactiveSourceFor(decodeId, source.width, source.height,
                    { y, row -> source.readRows(y, 1, row) }, cancelled).develop({ input, output ->
                    input.copyInto(output)
                    adjustment.applyLinearQ15InPlace(output)
                }, cancelled) else {
                    // Scene intent tolerates a strided mean (see the estimator's
                    // rowStride doc); the per-row disk read + transform on a
                    // full-resolution source dominates the sample cost.
                    val stride = min(4, max(1, source.height / 1600))
                    NativeScene.sample(source.width, source.height, adjustment, null, stride,
                        source::duplicateForStatistics, cancelled)
                        ?: RawColorIntentEstimator.meanDownsampleQ15(source.width, source.height,
                            { y, target ->
                                source.readRows(y, 1, target)
                                adjustment.applyLinearQ15InPlace(target)
                            }, cancelled, stride)
                }
                sampled.also {
                    dngSample = it
                    Log.i("CXOPerf", "RAW_SCENE_SAMPLE domain=ProRAW interactive=$interactive source=${source.width}x${source.height} elapsedMs=${SystemClock.elapsedRealtime() - sampleStarted}")
                }
            }
            // A DNG is decoded into the fixed ProRAW working space and its
            // exposure is whatever ACR baked into the file; the estimator sees
            // the same bare -.84 both routes use, and with the native-matched
            // tail below the scene statistics agree with the native RAW. An
            // earlier attempt added `camera.exposureBiasEv - dngBaselineExposure`
            // here and to the Original route; it was reverted once the real
            // cause of the visible gap turned out to be the flat EIR tone tail,
            // not missing exposure. debug.cxo.dngexposure stays as a diagnostic
            // override.
            val sceneExposureEv = DebugFlags.text("debug.cxo.dngexposure")?.toFloatOrNull()
                ?: -.84f
            RawColorIntentEstimator.estimateIntentsSampledQ15(sample.pixels, sensorMatrix, sceneExposureEv,
                if (needsColor) provider.scaleFilterMatrix(intensity) else null,
                estimateRenderingIntent = !runtimeBw, isCancelled = cancelled)
        } else null
        // Computational LinearRaw DNGs (Apple ProRAW / Pixel Indigo) arrive with
        // a bright display-ish baked rendering: scene midtone sits near 0.30 in
        // decode q15 (Indigo floor scan p50=0.30, ProRAW wall scene p50=0.52),
        // while the film curves expect the native camera decode domain. The
        // film sensor stage therefore needs a fixed negative EV. BaselineExposure
        // cannot supply it: the bridge already folds 2^be into the decode and
        // the two families need opposite signs (ProRAW be=+0.5645 vs Indigo
        // be=-1.96). Offline scans (IndigoFilmProbe over the bridge decode of
        // both files) anchor the correction at -0.7 EV: Indigo film output
        // display mean 0.68 / zero clip (strength0 reference 0.80, current
        // ev=0 clips 10.6% -> the reported overexposure), ProRAW wall keeps
        // its texture instead of flat-clipping (ev=0 clips 68.7%). strength0
        // keeps ev=0: RawOriginalTone is domain-tolerant and user-confirmed.
        val sensorEv = DebugFlags.text("debug.cxo.dngsensorev")?.toFloatOrNull() ?: -0.7f
        val sensor = if (film != null) RawSensorToWorking(sensorMatrix, sensorEv,
            if (!runtimeBw) intents?.rendering?.let(RawColorIntentEstimator::throughNativePercent) ?: 0f else 0f) else null
        val sensorPass = sensor?.let { SensorPass(it) }
        // Diagnostic for the Indigo film overexposure report: dump the exact
        // prepare-time numbers so the offline JVM probe can be compared 1:1.
        if (film != null && provider != null && bake != null) {
            val decodeId = source.metadata.getString("decodeId")
            val sb = StringBuilder("FILM_PREPARE film=${film.id} temp=$temperature")
            val sample = dngSample
            if (sample != null) {
                val pixels = sample.pixels
                var sum = 0.0; var count = 0
                val hist = IntArray(33)
                for (v in pixels) {
                    val code = v.toInt() and 0xffff
                    sum += code; count++
                    hist[min(32, code * 33 / 32768)]++
                }
                var acc = 0; var p50 = -1; var p99 = -1
                for (b in 0..32) {
                    acc += hist[b]
                    if (p50 < 0 && acc >= count / 2) p50 = b
                    if (p99 < 0 && acc >= count * 99 / 100) p99 = b
                }
                sb.append(" decodeId=$decodeId size=${source.width}x${source.height} domain=${source.colorDomain}")
                sb.append(" inMean=%.4f inP50=%.3f inP99=%.3f".format(
                    sum / count / 32767.0, (p50 + .5f) / 33f, (p99 + .5f) / 33f))
            }
            sb.append(" renderingEv=${bake.parameters.renderingEv} percent=${intents?.rendering ?: "null"}")
            sb.append(" intensity=$intensity bw=$runtimeBw colorStage=$needsColor")
            Log.i("CXOPerf", sb.toString())
        }
        val stage = if (needsColor) provider!!.colorStage(
            RawColorIntentEstimator.throughNativePercent(requireNotNull(intents?.scalesAndFilter)), intensity) else null
        val renderer = bake?.let { prepared ->
            dngRendererFor("$key:$intensity:${stage?.let(::stageKey) ?: "none"}", prepared, stage)
        }
        Log.i("CXOPerf", "RAW_PREPARE domain=ProRAW interactive=$interactive film=${film?.token ?: "Original"} elapsedMs=${SystemClock.elapsedRealtime() - prepareStarted}")
        // The native tail ends with RawOriginalTone (the 11x/(1+10x) lifted
        // curve with sorted mid interpolation) plus a per-camera luminance
        // stage. The fixed EIR renderer outputs a pow(1/2.2) gamma encoding
        // instead, so a DNG histogram is visibly flatter than the native RAW
        // of the same shot. Mirror the native tail: proPhotoToWorking matrix,
        // the very same RawOriginalTone, then the camera tone stage. Set
        // debug.cxo.dngtone=0 to keep the legacy EIR look.
        val dngCamera = cameraProfiles.forModel(source.metadata.optString("model"),
            source.metadata.optString("make"))
        val dngTone = DebugFlags.flag("debug.cxo.dngtone", true)
        val originalGain = if (sensor == null) {
            // No gain compensation by default: the DNG's exposure is whatever
            // ACR baked into the file, and once the tail matches the native
            // route (same RawOriginalTone) the histograms agree without it.
            // The earlier "DNG renders dark" reading was the flat EIR tail,
            // not missing exposure. debug.cxo.dngoriginalgain stays as a
            // diagnostic override.
            DebugFlags.text("debug.cxo.dngoriginalgain")?.toFloatOrNull() ?: 1f
        } else 1f
        val scratch = ThreadLocal<Array<ShortArray>>()
        val filmStatsLogged = java.util.concurrent.atomic.AtomicBoolean(false)
        return { input, output, _, _ ->
            checkCancelled(cancelled)
            val buffers = scratch.get()?.takeIf { it[0].size == input.size }
                ?: arrayOf(ShortArray(input.size), ShortArray(input.size)).also(scratch::set)
            input.copyInto(buffers[0])
            val postStart = System.nanoTime()
            adjustment.applyLinearQ15InPlace(buffers[0])
            PostProcessProbe.linearQ15.add(System.nanoTime() - postStart)
            if (originalGain != 1f) {
                for (i in buffers[0].indices) {
                    val lifted = (buffers[0][i].toInt() and 0xffff) * originalGain
                    buffers[0][i] = lifted.toInt().coerceIn(0, 32767).toShort()
                }
            }
            if (sensor == null) {
                if (dngTone) {
                    // Native-matched tail: same space conversion and the same
                    // RawOriginalTone the native route runs, so histograms agree.
                    val extra = dev.cxo.filmpack.core.DngRenderingProfile.originalExtraMatrix()
                    for (i in buffers[0].indices step 3) {
                        val r = buffers[0][i].toFloat()
                        val g = buffers[0][i + 1].toFloat()
                        val b = buffers[0][i + 2].toFloat()
                        for (c in 0..2) {
                            val v = (r * extra[c * 3] + 0f) + g * extra[c * 3 + 1] + b * extra[c * 3 + 2]
                            buffers[0][i + c] = Math.rint(v.coerceIn(0f, 32767f).toDouble()).toInt().toShort()
                        }
                    }
                    RawOriginalTone.renderQ15(buffers[0], buffers[1])
                    dngCamera?.originalTone?.applyQ15(buffers[1])
                } else {
                    original(buffers[0], buffers[1])
                }
            } else {
                val stageStats = if (film != null && !filmStatsLogged.get()) q15Stats(buffers[0]) else null
                requireNotNull(sensorPass).render(buffers[0], buffers[0])
                val sensorStats = if (stageStats != null) q15Stats(buffers[0]) else null
                if (rgb != null) rgb.renderQ15(buffers[0], buffers[1], intensity)
                else requireNotNull(renderer).renderQ15(buffers[0], buffers[1], intensity)
                if (dngTone) dngCamera?.filmTone?.applyQ15(buffers[1])
                if (stageStats != null) {
                    Log.i("CXOPerf", "FILM_STAGES film=${film?.id} preSensor=$stageStats postSensor=$sensorStats")
                }
            }
            if (film != null && filmStatsLogged.compareAndSet(false, true)) {
                val out = q15Stats(buffers[1])
                Log.i("CXOPerf", "FILM_FRAME film=${film.id} $out rows=${input.size / 3}")
            }
            for (i in output.indices) output[i] = Q15_TO_FLOAT[buffers[1][i].toInt().coerceIn(0, 32767)]
            checkCancelled(cancelled)
        }
    }

    /** [statistics] mirrors [renderWindow]: when the caller has the decimated
     * preview grid, the scene sample comes from it instead of the full frame —
     * a grained preview still renders the full decode (the grain phase needs
     * native pixels) but need not re-derive its statistics from 8842 rows when
     * the same 1280-row sample already serves every other render of this photo. */
    fun renderPreview(source: RawCameraLinear16Photo, film: FilmChoice?, maxEdge: Int,
                      maxPixels: Long, cancelled: () -> Boolean, intensity: Int = 100,
                      targetDisplaySize: Pair<Int, Int>? = null,
                      development: PostProcessSettings = PostProcessSettings(),
                      interactive: Boolean = false,
                      statistics: RawCameraLinear16Photo? = null,
                      beforeOutputCmm: ((FloatArray, Int, Int) -> Unit)? = null): Bitmap {
        require(intensity in 0..200) { "强度必须在 0 到 200 之间" }
        require(supports(source, if (intensity == 0) null else film)) { "当前 RAW 机身或胶片尚未进入受控核心路径" }
        val scale = minOf(1.0, maxEdge.toDouble() / max(source.width, source.height),
            sqrt(maxPixels.toDouble() / (source.width.toLong() * source.height)))
        val target = targetDisplaySize?.let { (width, height) ->
            require(width > 0 && height > 0 && max(width, height) <= maxEdge && width.toLong() * height <= maxPixels)
            if (source.orientation >= 5) height to width else width to height
        }
        val outWidth = target?.first ?: max(1, (source.width * scale).toInt())
        val outHeight = target?.second ?: max(1, (source.height * scale).toInt())
        require(outWidth <= source.width && outHeight <= source.height)
        checkCancelled(cancelled)
        val prepareStarted = SystemClock.elapsedRealtime()
        val transform = transform(source, film, intensity, cancelled, development, interactive, statistics)
        val frameStarted = SystemClock.elapsedRealtime()
        val bitmap = Bitmap.createBitmap(outWidth, outHeight, Bitmap.Config.ARGB_8888)
        val sourceRow = ShortArray(source.width * 3)
        val sampled = ShortArray(outWidth * 3)
        val normalized = ShortArray(sampled.size)
        val working = ShortArray(sampled.size)
        val encoded = ShortArray(sampled.size)
        val cmm = FloatArray(sampled.size)
        val sourceOffsets = IntArray(outWidth) { dx ->
            (dx.toLong() * source.width / outWidth).toInt().coerceIn(0, source.width - 1) * 3
        }
        val stageBase = RawStageProbe.snapshot()
        val workers = previewWorkerCount(outHeight)
        val packNative = NativeArgbPacker.supported
        // Bands of up to 32 rows: the output CMM (and its fused ARGB pack) runs
        // once per band instead of once per row, and setPixels writes a whole
        // band at a time. 65536 pixels bounds one band's float buffer to 768 KB.
        val bandRows = minOf(32, maxOf(1, 65536 / outWidth))
        var readNanos = 0L; var selectNanos = 0L; var transformNanos = 0L
        var convertNanos = 0L; var grainCmmNanos = 0L; var argbNanos = 0L; var setPixelsNanos = 0L
        try {
            if (workers <= 1) {
                val band = FloatArray(outWidth * bandRows * 3)
                val bandPixels = IntArray(outWidth * bandRows)
                var top = 0
                while (top < outHeight) {
                    val rows = minOf(bandRows, outHeight - top)
                    for (dy in top until top + rows) {
                        checkCancelled(cancelled)
                        var tick = System.nanoTime()
                        val sourceY = (dy.toLong() * source.height / outHeight).toInt().coerceIn(0, source.height - 1)
                        source.readRows(sourceY, 1, sourceRow)
                        readNanos += System.nanoTime() - tick
                        // The RAW colour chain is pointwise. Select the same nearest
                        // samples before rendering instead of computing discarded columns.
                        // Scene statistics still use their independent full-source sampler.
                        tick = System.nanoTime()
                        for (dx in 0 until outWidth) {
                            val from = sourceOffsets[dx]
                            val to = dx * 3
                            sampled[to] = sourceRow[from]
                            sampled[to + 1] = sourceRow[from + 1]
                            sampled[to + 2] = sourceRow[from + 2]
                        }
                        selectNanos += System.nanoTime() - tick
                        tick = System.nanoTime()
                        transform(sampled, normalized, working, encoded)
                        transformNanos += System.nanoTime() - tick
                        tick = System.nanoTime()
                        for (i in encoded.indices) cmm[i] = encoded[i].toInt() / 32767f
                        convertNanos += System.nanoTime() - tick
                        tick = System.nanoTime()
                        beforeOutputCmm?.invoke(cmm, outWidth, dy)
                        cmm.copyInto(band, (dy - top) * outWidth * 3)
                        grainCmmNanos += System.nanoTime() - tick
                    }
                    var tick = System.nanoTime()
                    val pixels = outWidth * rows
                    if (!outputCmm.renderArgb(band, bandPixels, pixels)) {
                        outputCmm.render(band, band)
                        if (packNative) NativeArgbPacker.quantize(band, bandPixels, pixels)
                        else for (i in 0 until pixels) {
                            val o = i * 3
                            bandPixels[i] = Color.rgb(q8(band[o]), q8(band[o + 1]), q8(band[o + 2]))
                        }
                    }
                    argbNanos += System.nanoTime() - tick
                    tick = System.nanoTime()
                    bitmap.setPixels(bandPixels, 0, outWidth, 0, top, outWidth, rows)
                    setPixelsNanos += System.nanoTime() - tick
                    top += rows
                }
            } else {
                checkCancelled(cancelled)
                val allArgb = IntArray(outWidth * outHeight)
                val chunkStats = runPreviewChunks(outHeight, workers, cancelled) { start, end, local, stopped ->
                    // RawCameraLinear16Photo owns one RandomAccessFile and
                    // decode buffer, so each worker opens its own read
                    // handle on the same immutable cache file.
                    RawCameraLinear16Photo.open(source.cacheFile, source.metadata).use { reader ->
                        val rowSource = ShortArray(source.width * 3)
                        val rowSampled = ShortArray(outWidth * 3)
                        val rowNormalized = ShortArray(rowSampled.size)
                        val rowWorking = ShortArray(rowSampled.size)
                        val rowEncoded = ShortArray(rowSampled.size)
                        val rowCmm = FloatArray(rowSampled.size)
                        val band = FloatArray(outWidth * bandRows * 3)
                        val bandPixels = IntArray(outWidth * bandRows)
                        var top = start
                        while (top < end) {
                            val rows = minOf(bandRows, end - top)
                            for (dy in top until top + rows) {
                                if (stopped()) throw CancellationException("RAW 操作已取消")
                                checkCancelled(cancelled)
                                var tick = System.nanoTime()
                                val sourceY = (dy.toLong() * source.height / outHeight).toInt()
                                    .coerceIn(0, source.height - 1)
                                reader.readRows(sourceY, 1, rowSource)
                                local[0] += System.nanoTime() - tick
                                tick = System.nanoTime()
                                for (dx in 0 until outWidth) {
                                    val from = sourceOffsets[dx]
                                    val to = dx * 3
                                    rowSampled[to] = rowSource[from]
                                    rowSampled[to + 1] = rowSource[from + 1]
                                    rowSampled[to + 2] = rowSource[from + 2]
                                }
                                local[1] += System.nanoTime() - tick
                                tick = System.nanoTime()
                                transform(rowSampled, rowNormalized, rowWorking, rowEncoded)
                                local[2] += System.nanoTime() - tick
                                tick = System.nanoTime()
                                for (i in rowEncoded.indices) rowCmm[i] = rowEncoded[i].toInt() / 32767f
                                local[3] += System.nanoTime() - tick
                                tick = System.nanoTime()
                                beforeOutputCmm?.invoke(rowCmm, outWidth, dy)
                                rowCmm.copyInto(band, (dy - top) * outWidth * 3)
                                local[4] += System.nanoTime() - tick
                            }
                            val packStart = System.nanoTime()
                            val pixels = outWidth * rows
                            if (!outputCmm.renderArgb(band, bandPixels, pixels)) {
                                outputCmm.render(band, band)
                                if (packNative) NativeArgbPacker.quantize(band, bandPixels, pixels)
                                else for (i in 0 until pixels) {
                                    val o = i * 3
                                    bandPixels[i] = Color.rgb(q8(band[o]), q8(band[o + 1]), q8(band[o + 2]))
                                }
                            }
                            bandPixels.copyInto(allArgb, top * outWidth, 0, pixels)
                            local[5] += System.nanoTime() - packStart
                            top += rows
                        }
                    }
                }
                for (chunk in 0 until chunkStats.size) {
                    readNanos += chunkStats[chunk][0]
                    selectNanos += chunkStats[chunk][1]
                    transformNanos += chunkStats[chunk][2]
                    convertNanos += chunkStats[chunk][3]
                    grainCmmNanos += chunkStats[chunk][4]
                    argbNanos += chunkStats[chunk][5]
                }
                val pixelsTick = System.nanoTime()
                bitmap.setPixels(allArgb, 0, outWidth, 0, 0, outWidth, outHeight)
                setPixelsNanos = System.nanoTime() - pixelsTick
            }
            val result = applyOrientation(bitmap, source.orientation)
            val frameMs = SystemClock.elapsedRealtime() - frameStarted
            val stage = RawStageProbe.snapshot()
            Log.i("CXOPerf", "RAW_PREVIEW domain=camera interactive=$interactive film=${film?.token ?: "Original"} " +
                "output=${result.width}x${result.height} rows=$outHeight workers=$workers prepareMs=${frameStarted - prepareStarted} frameMs=$frameMs " +
                "readMs=${readNanos / 1_000_000} selectMs=${selectNanos / 1_000_000} " +
                "transformMs=${transformNanos / 1_000_000} prepMs=${(stage[0] - stageBase[0]) / 1_000_000} " +
                "sensorMs=${(stage[1] - stageBase[1]) / 1_000_000} renderMs=${(stage[2] - stageBase[2]) / 1_000_000} " +
                "toneMs=${(stage[3] - stageBase[3]) / 1_000_000} " +
                "convertMs=${convertNanos / 1_000_000} " +
                "grainCmmMs=${grainCmmNanos / 1_000_000} cmmArgbMs=${argbNanos / 1_000_000} " +
                "setPixelsMs=${setPixelsNanos / 1_000_000}")
            return result
        } catch (failure: Throwable) {
            bitmap.recycle(); throw failure
        }
    }

    /** Parallel preview rows: every output row depends only on its own source
     * row and the immutable transform, so splitting rows keeps pixels exact.
     * `debug.cxo.preview=single|off` (or an explicit test override) restores
     * the serial reference for A/B without a rebuild. */
    private fun previewWorkerCount(rows: Int): Int {
        val override = previewWorkerOverride
        val requested = if (override > 0) override else
            CxoThreads.parseSelector(DebugFlags.text("debug.cxo.preview"))
        // Measured on the 1280x853 preview: four workers match eight
        // (130-133 ms vs 129-137 ms); extra workers only add memory.
        // CxoThreads owns that cap and the process-wide `debug.cxo.threads`.
        val max = if (requested > 0) requested else CxoThreads.renderDefault()
        return minOf(CxoThreads.clamp(max), rows)
    }

    /** Split [rowCount] rows into at most `workers * 2` chunks on the shared
     * preview pool. Each chunk writes six counters into its row of the result:
     * read, select, transform, convert, grain/cmm, argb. A chunk sees the same
     * cancellation check as the serial loop and reports its first failure
     * unchanged (same exception identity). Caller callbacks may run on several
     * threads at once and must be thread-safe. */
    private fun runPreviewChunks(rowCount: Int, workers: Int, cancelled: () -> Boolean,
                                 chunk: (start: Int, end: Int, local: LongArray, stopped: () -> Boolean) -> Unit): Array<LongArray> {
        val chunkCount = minOf(rowCount, workers * 2)
        val chunkStats = Array(chunkCount) { LongArray(6) }
        val failure = AtomicReference<Throwable?>(null)
        val jobs = (0 until chunkCount).map { index ->
            val start = rowCount * index / chunkCount
            val end = rowCount * (index + 1) / chunkCount
            Callable {
                // A pool thread may still carry an interrupt from a
                // cancelled earlier render; only this task's own
                // cancellation flag is relevant now.
                Thread.interrupted()
                chunk(start, end, chunkStats[index]) { failure.get() != null }
            }
        }
        val futures = jobs.map { previewPool.submit(it) }
        var firstFailure: Throwable? = null
        try {
            for (future in futures) {
                try {
                    future.get()
                } catch (taskFailure: ExecutionException) {
                    val cause = taskFailure.cause ?: taskFailure
                    failure.compareAndSet(null, cause)
                    if (firstFailure == null) firstFailure = cause
                }
            }
        } catch (interrupted: InterruptedException) {
            futures.forEach { it.cancel(true) }
            for (future in futures) { try { future.get() } catch (_: Throwable) { } }
            Thread.currentThread().interrupt()
            throw CancellationException("RAW 操作已取消")
        }
        if (firstFailure != null) {
            for (future in futures) { if (!future.isDone) future.cancel(true) }
            for (future in futures) { try { future.get() } catch (_: Throwable) { } }
            throw firstFailure!!
        }
        return chunkStats
    }

    /** Detail-tile rows: same A/B knob as the preview, `debug.cxo.detail=single`
     * restoring the exact serial reference. Four workers is the measured cap
     * on the test device; extra workers only add cache handles and buffers. */
    internal fun detailWorkerCount(rows: Int): Int {
        val override = detailWorkerOverride
        val requested = if (override > 0) override else
            CxoThreads.parseSelector(DebugFlags.text("debug.cxo.detail"))
        val max = if (requested > 0) requested else CxoThreads.renderDefault()
        return minOf(CxoThreads.clamp(max), rows)
    }

    /** Two chunks per worker keep the tail rows balanced; callers must open one
     * RAW handle per chunk (readRows owns a file cursor and is not reentrant). */
    internal fun detailChunkCount(rowCount: Int, workers: Int): Int =
        minOf(rowCount, maxOf(1, workers) * 2)

    /** Row-chunk scheduler for a detail tile. Runs on the same daemon pool as
     * the preview; each chunk gets its index (so the caller can pick a private
     * RAW handle and private buffers) and a `stopped` probe carrying the first
     * worker failure. Failure identity and cancellation semantics mirror
     * [runPreviewChunks] exactly. */
    internal fun runDetailChunks(rowCount: Int, workers: Int, cancelled: () -> Boolean,
                                 chunk: (index: Int, start: Int, end: Int, stopped: () -> Boolean) -> Unit) {
        val chunkCount = detailChunkCount(rowCount, workers)
        val failure = AtomicReference<Throwable?>(null)
        val jobs = (0 until chunkCount).map { index ->
            val start = rowCount * index / chunkCount
            val end = rowCount * (index + 1) / chunkCount
            Callable {
                // A pool thread may still carry an interrupt from a cancelled
                // earlier render; only this call's own flag is relevant now.
                Thread.interrupted()
                chunk(index, start, end) { failure.get() != null }
            }
        }
        val futures = jobs.map { previewPool.submit(it) }
        var firstFailure: Throwable? = null
        try {
            for (future in futures) {
                try {
                    future.get()
                } catch (taskFailure: ExecutionException) {
                    val cause = taskFailure.cause ?: taskFailure
                    failure.compareAndSet(null, cause)
                    if (firstFailure == null) firstFailure = cause
                }
            }
        } catch (interrupted: InterruptedException) {
            futures.forEach { it.cancel(true) }
            for (future in futures) { try { future.get() } catch (_: Throwable) { } }
            Thread.currentThread().interrupt()
            throw CancellationException("RAW 操作已取消")
        }
        if (firstFailure != null) {
            for (future in futures) { if (!future.isDone) future.cancel(true) }
            for (future in futures) { try { future.get() } catch (_: Throwable) { } }
            throw firstFailure!!
        }
    }

    internal fun applyOrientation(source: Bitmap, orientation: Int): Bitmap {
        if (orientation == 1) return source
        val matrix = Matrix()
        when (orientation) {
            2 -> matrix.setScale(-1f, 1f)
            3 -> matrix.setRotate(180f)
            4 -> matrix.setScale(1f, -1f)
            5 -> { matrix.setRotate(90f); matrix.postScale(-1f, 1f) }
            6 -> matrix.setRotate(90f)
            7 -> { matrix.setRotate(-90f); matrix.postScale(-1f, 1f) }
            8 -> matrix.setRotate(-90f)
            else -> return source
        }
        val result = Bitmap.createBitmap(source, 0, 0, source.width, source.height, matrix, false)
        if (result !== source) source.recycle()
        return result
    }

    /**
     * One arbitrary sensor window through the very same colour chain as
     * [renderPreview], so a zoomed tile is not a second implementation that can
     * drift from the preview.
     *
     * [columns] and [rows] are absolute sensor coordinates: the caller owns the
     * sampling law, which lets a decimated tile take its own nearest sample per
     * pixel instead of computing columns it will throw away. Passing [statistics]
     * makes the scene sample come from the decimated preview grid — the exact
     * sample the preview already used — so crossing the detail threshold cannot
     * shift exposure or colour; a full-resolution sample would.
     *
     * [grainRow] receives a row of
     * `span * 3` working-profile floats laid out at true sensor offsets, with
     * gaps filled by 0.5. Grain is a pointwise function of the pixel's own
     * global coordinate, so the gaps are harmless filler while the tile's own
     * samples receive exactly their native phase — which is what keeps grain
     * from being magnified along with the photograph.
     */
    fun renderWindow(source: RawCameraLinear16Photo, statistics: RawCameraLinear16Photo?,
                     film: FilmChoice?, intensity: Int,
                     development: PostProcessSettings = PostProcessSettings(),
                     interactive: Boolean = false,
                     columns: IntArray, rows: IntArray,
                     cancelled: () -> Boolean,
                     grainRow: ((FloatArray, Int, Int, Int) -> Unit)? = null): Bitmap {
        require(intensity in 0..200) { "强度必须在 0 到 200 之间" }
        require(columns.isNotEmpty() && rows.isNotEmpty()) { "细节窗口为空" }
        require(supports(source, if (intensity == 0) null else film)) { "当前 RAW 机身或胶片尚未进入受控核心路径" }
        checkCancelled(cancelled)
        val prepareStarted = SystemClock.elapsedRealtime()
        val transform = transform(source, film, intensity, cancelled, development, interactive, statistics)
        val frameStarted = SystemClock.elapsedRealtime()
        val width = columns.size
        val height = rows.size
        val leftmost = columns.min()
        val span = columns.max() - leftmost + 1
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val stageBase = RawStageProbe.snapshot()
        val workers = previewWorkerCount(height)
        var readNanos = 0L; var selectNanos = 0L; var transformNanos = 0L
        var convertNanos = 0L; var grainCmmNanos = 0L; var argbNanos = 0L; var setPixelsNanos = 0L
        try {
            if (workers <= 1) {
                val sensorRow = ShortArray(span * 3)
                val offsets = IntArray(width) { (columns[it] - leftmost) * 3 }
                val sampled = ShortArray(width * 3)
                val normalized = ShortArray(width * 3)
                val working = ShortArray(width * 3)
                val encoded = ShortArray(width * 3)
                val compact = FloatArray(width * 3)
                val spanRow = grainRow?.let { FloatArray(span * 3) }
                val cmm = FloatArray(width * 3)
                val argb = IntArray(width)
                for (dy in 0 until height) {
                    checkCancelled(cancelled)
                    var tick = System.nanoTime()
                    source.readRowWindow(rows[dy], leftmost, span, sensorRow)
                    readNanos += System.nanoTime() - tick
                    tick = System.nanoTime()
                    for (dx in 0 until width) {
                        val from = offsets[dx]
                        val to = dx * 3
                        sampled[to] = sensorRow[from]
                        sampled[to + 1] = sensorRow[from + 1]
                        sampled[to + 2] = sensorRow[from + 2]
                    }
                    selectNanos += System.nanoTime() - tick
                    tick = System.nanoTime()
                    transform(sampled, normalized, working, encoded)
                    transformNanos += System.nanoTime() - tick
                    tick = System.nanoTime()
                    for (i in encoded.indices) compact[i] = encoded[i].toInt() / 32767f
                    convertNanos += System.nanoTime() - tick
                    tick = System.nanoTime()
                    val row = if (spanRow != null) {
                        java.util.Arrays.fill(spanRow, 0.5f)
                        for (dx in 0 until width) {
                            val to = offsets[dx]
                            spanRow[to] = compact[dx * 3]
                            spanRow[to + 1] = compact[dx * 3 + 1]
                            spanRow[to + 2] = compact[dx * 3 + 2]
                        }
                        requireNotNull(grainRow)(spanRow, leftmost, span, rows[dy])
                        for (dx in 0 until width) {
                            val from = offsets[dx]
                            cmm[dx * 3] = spanRow[from]
                            cmm[dx * 3 + 1] = spanRow[from + 1]
                            cmm[dx * 3 + 2] = spanRow[from + 2]
                        }
                        cmm
                    } else compact
                    grainCmmNanos += System.nanoTime() - tick
                    tick = System.nanoTime()
                    outputCmm.render(row, row)
                    for (dx in 0 until width) {
                        val i = dx * 3
                        argb[dx] = Color.rgb(q8(row[i]), q8(row[i + 1]), q8(row[i + 2]))
                    }
                    argbNanos += System.nanoTime() - tick
                    tick = System.nanoTime()
                    bitmap.setPixels(argb, 0, width, 0, dy, width, 1)
                    setPixelsNanos += System.nanoTime() - tick
                }
            } else {
                checkCancelled(cancelled)
                val allArgb = IntArray(width * height)
                val offsets = IntArray(width) { (columns[it] - leftmost) * 3 }
                val chunkStats = runPreviewChunks(height, workers, cancelled) { start, end, local, stopped ->
                    RawCameraLinear16Photo.open(source.cacheFile, source.metadata).use { reader ->
                        val rowSensor = ShortArray(span * 3)
                        val rowSampled = ShortArray(width * 3)
                        val rowNormalized = ShortArray(width * 3)
                        val rowWorking = ShortArray(width * 3)
                        val rowEncoded = ShortArray(width * 3)
                        val rowCompact = FloatArray(width * 3)
                        val rowSpan = grainRow?.let { FloatArray(span * 3) }
                        val rowCmm = FloatArray(width * 3)
                        for (dy in start until end) {
                            if (stopped()) throw CancellationException("RAW 操作已取消")
                            checkCancelled(cancelled)
                            var tick = System.nanoTime()
                            reader.readRowWindow(rows[dy], leftmost, span, rowSensor)
                            local[0] += System.nanoTime() - tick
                            tick = System.nanoTime()
                            for (dx in 0 until width) {
                                val from = offsets[dx]
                                val to = dx * 3
                                rowSampled[to] = rowSensor[from]
                                rowSampled[to + 1] = rowSensor[from + 1]
                                rowSampled[to + 2] = rowSensor[from + 2]
                            }
                            local[1] += System.nanoTime() - tick
                            tick = System.nanoTime()
                            transform(rowSampled, rowNormalized, rowWorking, rowEncoded)
                            local[2] += System.nanoTime() - tick
                            tick = System.nanoTime()
                            for (i in rowEncoded.indices) rowCompact[i] = rowEncoded[i].toInt() / 32767f
                            local[3] += System.nanoTime() - tick
                            tick = System.nanoTime()
                            val row = if (rowSpan != null) {
                                java.util.Arrays.fill(rowSpan, 0.5f)
                                for (dx in 0 until width) {
                                    val to = offsets[dx]
                                    rowSpan[to] = rowCompact[dx * 3]
                                    rowSpan[to + 1] = rowCompact[dx * 3 + 1]
                                    rowSpan[to + 2] = rowCompact[dx * 3 + 2]
                                }
                                requireNotNull(grainRow)(rowSpan, leftmost, span, rows[dy])
                                for (dx in 0 until width) {
                                    val from = offsets[dx]
                                    rowCmm[dx * 3] = rowSpan[from]
                                    rowCmm[dx * 3 + 1] = rowSpan[from + 1]
                                    rowCmm[dx * 3 + 2] = rowSpan[from + 2]
                                }
                                rowCmm
                            } else rowCompact
                            local[4] += System.nanoTime() - tick
                            tick = System.nanoTime()
                            outputCmm.render(row, row)
                            val outBase = dy * width
                            for (dx in 0 until width) {
                                val i = dx * 3
                                allArgb[outBase + dx] = Color.rgb(q8(row[i]), q8(row[i + 1]), q8(row[i + 2]))
                            }
                            local[5] += System.nanoTime() - tick
                        }
                    }
                }
                for (chunk in 0 until chunkStats.size) {
                    readNanos += chunkStats[chunk][0]
                    selectNanos += chunkStats[chunk][1]
                    transformNanos += chunkStats[chunk][2]
                    convertNanos += chunkStats[chunk][3]
                    grainCmmNanos += chunkStats[chunk][4]
                    argbNanos += chunkStats[chunk][5]
                }
                val pixelsTick = System.nanoTime()
                bitmap.setPixels(allArgb, 0, width, 0, 0, width, height)
                setPixelsNanos = System.nanoTime() - pixelsTick
            }
            val frameMs = SystemClock.elapsedRealtime() - frameStarted
            val stage = RawStageProbe.snapshot()
            Log.i("CXOPerf", "RAW_WINDOW film=${film?.token ?: "Original"} " +
                "grid=${width}x$height sensor=${span}x$height statistics=${statistics != null} workers=$workers " +
                "prepareMs=${frameStarted - prepareStarted} frameMs=$frameMs " +
                "readMs=${readNanos / 1_000_000} selectMs=${selectNanos / 1_000_000} " +
                "transformMs=${transformNanos / 1_000_000} prepMs=${(stage[0] - stageBase[0]) / 1_000_000} " +
                "sensorMs=${(stage[1] - stageBase[1]) / 1_000_000} renderMs=${(stage[2] - stageBase[2]) / 1_000_000} " +
                "toneMs=${(stage[3] - stageBase[3]) / 1_000_000} " +
                "convertMs=${convertNanos / 1_000_000} " +
                "grainCmmMs=${grainCmmNanos / 1_000_000} cmmArgbMs=${argbNanos / 1_000_000} " +
                "setPixelsMs=${setPixelsNanos / 1_000_000}")
            return bitmap
        } catch (failure: Throwable) {
            bitmap.recycle(); throw failure
        }
    }

    fun renderRows(source: RawCameraLinear16Photo, film: FilmChoice?, input: ShortArray,
                   normalized: ShortArray, working: ShortArray, encoded: ShortArray,
                   intensity: Int = 100, development: PostProcessSettings = PostProcessSettings(), cancelled: () -> Boolean) {
        prepareRows(source, film, intensity, development, cancelled)(input, normalized, working, encoded)
    }

    /** Prepare once per export, then reuse immutable parameters across its row batches.
     * Scene intent is resolved on the owner thread before the returned plan is used. */
    fun prepareRows(source: RawCameraLinear16Photo, film: FilmChoice?, intensity: Int = 100,
                    development: PostProcessSettings = PostProcessSettings(), cancelled: () -> Boolean): (ShortArray, ShortArray, ShortArray, ShortArray) -> Unit =
        prepareRows(source, film, intensity, development, cancelled, interactive = false)

    internal fun prepareRows(source: RawCameraLinear16Photo, film: FilmChoice?, intensity: Int,
                             development: PostProcessSettings, cancelled: () -> Boolean,
                             interactive: Boolean, developed: Boolean = false): (ShortArray, ShortArray, ShortArray, ShortArray) -> Unit {
        require(intensity in 0..200) { "强度必须在 0 到 200 之间" }
        require(supports(source, if (intensity == 0) null else film)) { "当前 RAW 机身或胶片尚未进入受控核心路径" }
        checkCancelled(cancelled)
        val apply = transform(source, film, intensity, cancelled, development, interactive, developed = developed)
        return { input, normalized, working, encoded ->
            checkCancelled(cancelled)
            apply(input, normalized, working, encoded)
            checkCancelled(cancelled)
        }
    }

    /** Precise previews use the 1280 detail grid's nearest-neighbour statistics,
     * while export averages a strided sample of the full image: close in value,
     * but not numerically identical. Interactive callers explicitly opt into a
     * separate approximate sample; no captured photo constants. */
    @Synchronized
    internal fun colorIntent(source: RawCameraLinear16Photo, film: FilmChoice, intensity: Int = 100, development: PostProcessSettings = PostProcessSettings(), interactive: Boolean = false, cancelled: () -> Boolean): Float {
        checkCancelled(cancelled)
        val camera = requireNotNull(cameraProfiles.forModel(source.model, source.make))
        val provider = requireNotNull(providerFor(film))
        require(intensity in 0..200)
        if (!provider.requiresAdditionalColorStage || intensity == 0) return 0f
        // The estimate below uses scaleFilterMatrix(intensity) with the real
        // strength, so the cache key must too; truncating the key at 100 made
        // the result order-dependent (200 then 100 != 100 alone).
        val key = "${film.id}:$intensity"
        val state = stateFor(source, development, interactive)
        state.scenes[key]?.let { return it }
        val sampled = sampleFor(source, cancelled, development, interactive)
        val temperature = camera.whiteBalance.estimate(source.camMul).temperatureKelvin
        val intents = RawColorIntentEstimator.estimateIntentsSampledQ15(
            sampled.pixels, camera.fidelity.sensorToWorking(temperature), camera.exposureBiasEv - .84f,
            provider.scaleFilterMatrix(intensity), estimateRenderingIntent = state.rendering == null,
            isCancelled = cancelled,
        )
        intents.rendering?.let { state.rendering = RawColorIntentEstimator.throughNativePercent(it) }
        return RawColorIntentEstimator.throughNativePercent(requireNotNull(intents.scalesAndFilter))
            .also { state.scenes[key] = it }
    }

    /** Scene statistic before the rendering consumer's BW/Original gate. */
    @Synchronized
    internal fun renderingIntent(source: RawCameraLinear16Photo, development: PostProcessSettings = PostProcessSettings(), interactive: Boolean = false, cancelled: () -> Boolean): Float {
        checkCancelled(cancelled)
        val state = stateFor(source, development, interactive)
        state.rendering?.let { return it }
        val camera = requireNotNull(cameraProfiles.forModel(source.model, source.make))
        val temperature = camera.whiteBalance.estimate(source.camMul).temperatureKelvin
        val intents = RawColorIntentEstimator.estimateIntentsSampledQ15(
            sampleFor(source, cancelled, development, interactive).pixels, camera.fidelity.sensorToWorking(temperature),
            camera.exposureBiasEv - .84f, isCancelled = cancelled,
        )
        return RawColorIntentEstimator.throughNativePercent(requireNotNull(intents.rendering))
            .also { state.rendering = it }
    }

    /** Source-and-development bucket; every consumer below shares its sample. */
    private fun stateFor(source: RawCameraLinear16Photo, development: PostProcessSettings, interactive: Boolean): IntentState =
        intents.getOrPut("${source.decodeId}:$interactive:$development") { IntentState() }

    @Synchronized
    private fun sampleFor(source: RawCameraLinear16Photo, cancelled: () -> Boolean, development: PostProcessSettings, interactive: Boolean): RawColorIntentEstimator.SampledImage {
        checkCancelled(cancelled)
        val state = stateFor(source, development, interactive)
        return state.sample ?: run {
            val sampleStarted = SystemClock.elapsedRealtime()
            val rawRow = ShortArray(source.width * 3)
            val adjustment = PostProcessTransform.cached(development)
            val scale = RawCameraNormalization.scale(source.maximumAfterProcess, source.rawBps) * source.cameraLinearScale
            val sampled = if (interactive) interactiveSourceFor(source.decodeId, source.width, source.height,
                { y, row -> source.readRows(y, 1, row) }, cancelled).develop({ input, output ->
                adjustment.applyScaledLinearRgb16ToQ15(input, output, scale)
            }, cancelled) else {
                // Strided mean for full-resolution sources (see the estimator's
                // rowStride doc); small preview grids keep stride 1.
                val stride = min(4, max(1, source.height / 1600))
                NativeScene.sample(source.width, source.height, adjustment, scale, stride,
                    source::duplicateForStatistics, cancelled)
                    ?: RawColorIntentEstimator.meanDownsampleQ15(source.width, source.height, { y, normalized ->
                        source.readRows(y, 1, rawRow)
                        adjustment.applyScaledLinearRgb16ToQ15(rawRow, normalized, scale)
                    }, cancelled, stride)
            }
            sampled.also {
                state.sample = it
                Log.i("CXOPerf", "RAW_SCENE_SAMPLE domain=camera interactive=$interactive source=${source.width}x${source.height} elapsedMs=${SystemClock.elapsedRealtime() - sampleStarted}")
            }
        }
    }

    @Synchronized
    private fun interactiveSourceFor(decodeId: String, width: Int, height: Int,
                                     readRow: (Int, ShortArray) -> Unit,
                                     cancelled: () -> Boolean): RawInteractiveSceneSample {
        checkCancelled(cancelled)
        if (interactiveSourceId == decodeId) return requireNotNull(interactiveSource)
        val sampled = RawInteractiveSceneSample.capture(width, height, readRow, cancelled)
        interactiveSourceId = decodeId
        interactiveSource = sampled
        return sampled
    }

    private fun transform(source: RawCameraLinear16Photo, film: FilmChoice?, intensity: Int, cancelled: () -> Boolean, development: PostProcessSettings, interactive: Boolean = false, statistics: RawCameraLinear16Photo? = null, developed: Boolean = false): (ShortArray, ShortArray, ShortArray, ShortArray) -> Unit {
        if (intensity == 0 && film != null) return transform(source, null, 100, cancelled, development, interactive, statistics, developed)
        // Scene statistics come from the grid the preview sampled, when the
        // caller has one: a detail tile rendered from the full decode must not
        // re-derive exposure/colour from a different population.
        val stats = statistics ?: source
        val camera = requireNotNull(cameraProfiles.forModel(source.model, source.make))
        val temperature = camera.whiteBalance.estimate(source.camMul).temperatureKelvin
        val adjustment = PostProcessTransform.cached(development)
        val matrix = camera.fidelity.sensorToWorking(temperature)
        val rgbContext = film?.takeIf { it.id in RGB_IDS }?.let { rgbContextFor(camera, temperature, it) }
        val bake = film?.takeIf { rgbContext == null }?.let { bakeFor(camera, temperature, it) }
        val runtimeBw = rgbContext?.second?.runtimeBw ?: bake?.runtimeBw ?: false
        val sensor = RawSensorToWorking(
            matrix,
            exposureEv = camera.exposureBiasEv,
            // Original does not consume rendering intent; BW disables it at
            // the rendering consumer even when the estimator has a result.
            highlightControl = if (film != null && !runtimeBw) renderingIntent(stats, development, interactive, cancelled) else 0f,
        )
        val sensorPass = SensorPass(sensor)
        val rgbRenderer = rgbContext?.let { rgbRendererFor(it) }
        val renderer = bake?.let { prepared ->
            val selected = requireNotNull(film)
            val stage = providerFor(selected)?.let { provider ->
                if (provider.requiresAdditionalColorStage && intensity > 0) provider.colorStage(colorIntent(stats, selected, intensity, development, interactive, cancelled), intensity) else null
            }
            dngRendererFor("${camera.id}:${selected.id}@${temperature.toRawBits()}:${camera.exposureBiasEv.toRawBits()}:$intensity:" +
                (stage?.let(::stageKey) ?: "none"), prepared, stage)
        }
        return { input, normalized, working, encoded ->
            var tick = System.nanoTime()
            if (developed) input.copyInto(normalized) else adjustment.applyScaledLinearRgb16ToQ15(input, normalized,
                RawCameraNormalization.scale(source.maximumAfterProcess, source.rawBps) * source.cameraLinearScale)
            RawStageProbe.prepare.add(System.nanoTime() - tick)
            tick = System.nanoTime()
            sensorPass.render(normalized, working)
            RawStageProbe.sensor.add(System.nanoTime() - tick)
            tick = System.nanoTime()
            when {
                rgbRenderer != null -> {
                    rgbRenderer.renderQ15(working, encoded, intensity)
                }
                renderer != null -> {
                    renderer.renderQ15(working, encoded, intensity)
                }
                else -> {
                    RawOriginalTone.renderQ15(working, encoded)
                }
            }
            RawStageProbe.render.add(System.nanoTime() - tick)
            tick = System.nanoTime()
            when {
                rgbRenderer != null -> camera.filmTone.applyQ15(encoded)
                renderer != null -> camera.filmTone.applyQ15(encoded)
                else -> camera.originalTone.applyQ15(encoded)
            }
            for (i in encoded.indices) encoded[i] = encoded[i].coerceAtLeast(0).coerceAtMost(32767)
            RawStageProbe.tone.add(System.nanoTime() - tick)
        }
    }

    private fun q8(value: Float): Int =
        if (value.isNaN()) 0 else (value.coerceIn(0f, 1f) * 255f + .5f).toInt()

    private fun checkCancelled(cancelled: () -> Boolean) {
        if (cancelled() || Thread.currentThread().isInterrupted) throw CancellationException("RAW 操作已取消")
    }

    @Synchronized
    private fun bakeFor(camera: RawCameraProfiles.Camera, temperature: Float, film: FilmChoice): RawNegativeProviderCatalog.Bake {
        val key = "${camera.id}:${film.id}@${temperature.toRawBits()}:${camera.exposureBiasEv.toRawBits()}"
        runtimeBakes[key]?.let { return it }
        val extra = camera.fidelity.engineExtraMatrix()
        val bake = if (cameraBwProviders.supports(film.id)) {
            cameraBwProviders.bake(camera.id, temperature, camera.exposureBiasEv, extra, film.id)
        } else {
            requireNotNull(providerFor(film)).bake(temperature, camera.exposureBiasEv, extra, ::readCurve)
        }
        return bake.also { runtimeBakes[key] = it }
    }

    private fun readCurve(name: String): FloatArray =
        context.assets.open("raw-films/curves/$name").use(RawNegativeProviderCatalog::readQ15Curve)

    @Synchronized
    private fun rgbContextFor(camera: RawCameraProfiles.Camera, temperature: Float, film: FilmChoice): Pair<String, RawRgbContext> {
        val key = "${camera.id}:${film.id}@rgb:${temperature.toRawBits()}:${camera.exposureBiasEv.toRawBits()}"
        val parameters = rgbContexts.getOrPut(key) {
            requireNotNull(providerFor(film)).rgbContext(temperature, camera.exposureBiasEv,
                camera.fidelity.engineExtraMatrix(), ::readCurve)
        }
        return key to parameters
    }

    @Synchronized
    private fun rgbRendererFor(asset: Pair<String, RawRgbContext>): RawRgbFilmRenderer =
        rgbRenderers.getOrPut(asset.first) {
            RawRgbFilmRenderer(RawRgbGridBaker.bake(asset.second.bakeParameters()), asset.second.runtimeBw)
        }

    /** P11: immutable renderer snapshot per bake + optional scale/filter stage. */
    private fun stageKey(stage: RawScaleFilterStage): String = stage.cacheKey

    @Synchronized
    private fun dngRendererFor(key: String, bake: RawNegativeProviderCatalog.Bake,
                               stage: RawScaleFilterStage?): RawHsvFilmRenderer =
        dngRenderers.getOrPut(key) { bake.renderer(stage) }

    companion object {
        /** Shared daemon pool for preview rows; export keeps its own workers.
         * Four threads saturate the preview kernel on the test device. The
         * pool is sized once per process; `debug.cxo.threads` is therefore
         * read at first use (same contract as the per-path knobs). */
        private val previewPool: ExecutorService by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
            val max = CxoThreads.renderDefault()
            Executors.newFixedThreadPool(max) { task ->
                Thread(task, "cxo-preview").apply { isDaemon = true }
            }
        }

        private val RGB_IDS = setOf(
            "ColorModeArgentiqueKodakEIR", "ColorModeArgentiqueKodakHIE", "ColorModeCineTealAndPink",
        )

        /** Coarse q15 distribution: mean, p25, p50, p99, fraction at/above 32000. */
        private fun q15Stats(data: ShortArray): String {
            var sum = 0.0
            var clipped = 0
            val hist = IntArray(33)
            for (v in data) {
                val code = v.toInt() and 0xffff
                sum += code
                if (code >= 32000) clipped++
                hist[min(32, code * 33 / 32768)]++
            }
            var acc = 0
            var p25 = -1
            var p50 = -1
            var p99 = -1
            for (b in 0..32) {
                acc += hist[b]
                if (p25 < 0 && acc >= data.size / 4) p25 = b
                if (p50 < 0 && acc >= data.size / 2) p50 = b
                if (p99 < 0 && acc >= data.size * 99 / 100) p99 = b
            }
            return "mean=%.4f p25=%.3f p50=%.3f p99=%.3f clip=%.4f".format(
                sum / data.size / 32767.0, (p25 + .5f) / 33f, (p50 + .5f) / 33f,
                (p99 + .5f) / 33f, clipped.toDouble() / data.size)
        }
    }
}
