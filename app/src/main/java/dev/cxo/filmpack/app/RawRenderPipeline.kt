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
import dev.cxo.filmpack.core.RawSensorToWorking
import java.util.LinkedHashMap
import java.util.concurrent.CancellationException
import kotlin.math.max
import kotlin.math.sqrt

/** Camera-linear RAW path with independent source-camera calibration and
 * provider parameters constructed at the actual white-balance temperature.
 */
internal class RawRenderPipeline(context: Context) {
    private val context = context.applicationContext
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
                }, cancelled) else RawColorIntentEstimator.meanDownsampleQ15(source.width, source.height,
                    { y, target ->
                        source.readRows(y, 1, target)
                        adjustment.applyLinearQ15InPlace(target)
                    }, cancelled)
                sampled.also {
                    dngSample = it
                    Log.i("CXOPerf", "RAW_SCENE_SAMPLE domain=ProRAW interactive=$interactive source=${source.width}x${source.height} elapsedMs=${SystemClock.elapsedRealtime() - sampleStarted}")
                }
            }
            RawColorIntentEstimator.estimateIntentsSampledQ15(sample.pixels, sensorMatrix, -.84f,
                if (needsColor) provider.scaleFilterMatrix(intensity) else null,
                estimateRenderingIntent = !runtimeBw, isCancelled = cancelled)
        } else null
        val sensor = if (film != null) RawSensorToWorking(sensorMatrix, 0f,
            if (!runtimeBw) intents?.rendering?.let(RawColorIntentEstimator::throughNativePercent) ?: 0f else 0f) else null
        val renderer = bake?.renderer(if (needsColor) provider.colorStage(
            RawColorIntentEstimator.throughNativePercent(requireNotNull(intents?.scalesAndFilter)), intensity) else null)
        Log.i("CXOPerf", "RAW_PREPARE domain=ProRAW interactive=$interactive film=${film?.token ?: "Original"} elapsedMs=${SystemClock.elapsedRealtime() - prepareStarted}")
        val scratch = ThreadLocal<Array<ShortArray>>()
        return { input, output, _, _ ->
            checkCancelled(cancelled)
            val buffers = scratch.get()?.takeIf { it[0].size == input.size }
                ?: arrayOf(ShortArray(input.size), ShortArray(input.size)).also(scratch::set)
            input.copyInto(buffers[0])
            adjustment.applyLinearQ15InPlace(buffers[0])
            if (sensor == null) original(buffers[0], buffers[1]) else {
                sensor.renderQ15(buffers[0], buffers[0])
                if (rgb != null) rgb.renderQ15(buffers[0], buffers[1], intensity)
                else requireNotNull(renderer).renderQ15(buffers[0], buffers[1], intensity)
            }
            for (i in output.indices) output[i] = Q15_TO_FLOAT[buffers[1][i].toInt().coerceIn(0, 32767)]
            checkCancelled(cancelled)
        }
    }

    fun renderPreview(source: RawCameraLinear16Photo, film: FilmChoice?, maxEdge: Int,
                      maxPixels: Long, cancelled: () -> Boolean, intensity: Int = 100,
                      targetDisplaySize: Pair<Int, Int>? = null,
                      development: PostProcessSettings = PostProcessSettings(),
                      interactive: Boolean = false,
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
        val transform = transform(source, film, intensity, cancelled, development, interactive)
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
        val argb = IntArray(outWidth)
        try {
            for (dy in 0 until outHeight) {
                checkCancelled(cancelled)
                val sourceY = (dy.toLong() * source.height / outHeight).toInt().coerceIn(0, source.height - 1)
                source.readRows(sourceY, 1, sourceRow)
                // The RAW colour chain is pointwise. Select the same nearest
                // samples before rendering instead of computing discarded columns.
                // Scene statistics still use their independent full-source sampler.
                for (dx in 0 until outWidth) {
                    val from = sourceOffsets[dx]
                    val to = dx * 3
                    sampled[to] = sourceRow[from]
                    sampled[to + 1] = sourceRow[from + 1]
                    sampled[to + 2] = sourceRow[from + 2]
                }
                transform(sampled, normalized, working, encoded)
                for (i in encoded.indices) cmm[i] = encoded[i].toInt() / 32767f
                beforeOutputCmm?.invoke(cmm, outWidth, dy)
                outputCmm.render(cmm, cmm)
                for (dx in 0 until outWidth) {
                    val i = dx * 3
                    argb[dx] = Color.rgb(q8(cmm[i]), q8(cmm[i + 1]), q8(cmm[i + 2]))
                }
                bitmap.setPixels(argb, 0, outWidth, 0, dy, outWidth, 1)
            }
            val result = applyOrientation(bitmap, source.orientation)
            Log.i("CXOPerf", "RAW_PREVIEW domain=camera interactive=$interactive film=${film?.token ?: "Original"} output=${result.width}x${result.height} prepareMs=${frameStarted - prepareStarted} frameMs=${SystemClock.elapsedRealtime() - frameStarted}")
            return result
        } catch (failure: Throwable) {
            bitmap.recycle(); throw failure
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
        try {
            for (dy in 0 until height) {
                checkCancelled(cancelled)
                source.readRowWindow(rows[dy], leftmost, span, sensorRow)
                for (dx in 0 until width) {
                    val from = offsets[dx]
                    val to = dx * 3
                    sampled[to] = sensorRow[from]
                    sampled[to + 1] = sensorRow[from + 1]
                    sampled[to + 2] = sensorRow[from + 2]
                }
                transform(sampled, normalized, working, encoded)
                for (i in encoded.indices) compact[i] = encoded[i].toInt() / 32767f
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
                outputCmm.render(row, row)
                for (dx in 0 until width) {
                    val i = dx * 3
                    argb[dx] = Color.rgb(q8(row[i]), q8(row[i + 1]), q8(row[i + 2]))
                }
                bitmap.setPixels(argb, 0, width, 0, dy, width, 1)
            }
            Log.i("CXOPerf", "RAW_WINDOW film=${film?.token ?: "Original"} " +
                "grid=${width}x$height sensor=${span}x$height statistics=${statistics != null} " +
                "prepareMs=${frameStarted - prepareStarted} frameMs=${SystemClock.elapsedRealtime() - frameStarted}")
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
                    development: PostProcessSettings = PostProcessSettings(), cancelled: () -> Boolean): (ShortArray, ShortArray, ShortArray, ShortArray) -> Unit {
        require(intensity in 0..200) { "强度必须在 0 到 200 之间" }
        require(supports(source, if (intensity == 0) null else film)) { "当前 RAW 机身或胶片尚未进入受控核心路径" }
        checkCancelled(cancelled)
        val apply = transform(source, film, intensity, cancelled, development)
        return { input, normalized, working, encoded ->
            checkCancelled(cancelled)
            apply(input, normalized, working, encoded)
            checkCancelled(cancelled)
        }
    }

    /** Precise previews share export statistics. Interactive callers explicitly
     * opt into a separate approximate sample; no captured photo constants. */
    @Synchronized
    internal fun colorIntent(source: RawCameraLinear16Photo, film: FilmChoice, intensity: Int = 100, development: PostProcessSettings = PostProcessSettings(), interactive: Boolean = false, cancelled: () -> Boolean): Float {
        checkCancelled(cancelled)
        val camera = requireNotNull(cameraProfiles.forModel(source.model, source.make))
        val provider = requireNotNull(providerFor(film))
        require(intensity in 0..200)
        if (!provider.requiresAdditionalColorStage || intensity == 0) return 0f
        val key = "${film.id}:${minOf(intensity, 100)}"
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
            }, cancelled) else RawColorIntentEstimator.meanDownsampleQ15(source.width, source.height, { y, normalized ->
                source.readRows(y, 1, rawRow)
                adjustment.applyScaledLinearRgb16ToQ15(rawRow, normalized, scale)
            }, cancelled)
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

    private fun transform(source: RawCameraLinear16Photo, film: FilmChoice?, intensity: Int, cancelled: () -> Boolean, development: PostProcessSettings, interactive: Boolean = false, statistics: RawCameraLinear16Photo? = null): (ShortArray, ShortArray, ShortArray, ShortArray) -> Unit {
        if (intensity == 0 && film != null) return transform(source, null, 100, cancelled, development, interactive, statistics)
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
        val rgbRenderer = rgbContext?.let { rgbRendererFor(it) }
        val renderer = bake?.let { prepared ->
            val selected = requireNotNull(film)
            val stage = providerFor(selected)?.let { provider ->
                if (provider.requiresAdditionalColorStage && intensity > 0) provider.colorStage(colorIntent(stats, selected, intensity, development, interactive, cancelled), intensity) else null
            }
            prepared.renderer(stage)
        }
        return { input, normalized, working, encoded ->
            var tick = System.nanoTime()
            adjustment.applyScaledLinearRgb16ToQ15(input, normalized,
                RawCameraNormalization.scale(source.maximumAfterProcess, source.rawBps) * source.cameraLinearScale)
            RawStageProbe.prepare.add(System.nanoTime() - tick)
            tick = System.nanoTime()
            sensor.renderQ15(normalized, working)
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

    private fun q8(value: Float): Int = (value.coerceIn(0f, 1f) * 255f + .5f).toInt()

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

    companion object {
        private val RGB_IDS = setOf(
            "ColorModeArgentiqueKodakEIR", "ColorModeArgentiqueKodakHIE", "ColorModeCineTealAndPink",
        )
    }
}
