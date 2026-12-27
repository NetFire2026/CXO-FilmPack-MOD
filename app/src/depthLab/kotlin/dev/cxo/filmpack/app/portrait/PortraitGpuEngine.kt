package dev.cxo.filmpack.app.portrait

import android.content.Context
import android.graphics.Bitmap
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.opengl.GLES31 as GL
import dev.cxo.filmpack.app.DiagnosticCodes
import dev.cxo.filmpack.app.DiagnosticSeverity
import dev.cxo.filmpack.app.ExperimentalDiagnostic
import dev.cxo.filmpack.app.ExperimentalDiagnosticItem
import dev.cxo.filmpack.app.ExperimentalLinearFrame
import dev.cxo.filmpack.app.PerspectiveConfig
import dev.cxo.filmpack.app.PortraitConfig
import dev.cxo.filmpack.app.PortraitMasks
import dev.cxo.filmpack.app.PortraitSmoothMode
import dev.cxo.filmpack.app.StageResult
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CancellationException
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Full 5-shader GLES 3.1 Compute PortraitRetouch Engine with:
 * - `PortraitAnalyzer` (`PortraitGeometryKey` caching + AOSP / Depth fallbacks)
 * - 512px RGBA8 mask rasterization (`maskA`/`maskB`/`maskC`)
 * - Pre-Pass-1 `skin_retouch_512.onnx` residual (`!interactive && acne > 0.001f`)
 * - Tiled GLES 3.1 compute execution (`1024 -> 512 -> 256` OOM step-down, R3 diagnostics)
 * - Safe CPU fallback + `GPU_COMPUTE_FAILED` if EGL/GLES fails
 */
internal object PortraitGpuEngine {
    private const val STAGE = "portrait"
    private val TILE_STEPS = intArrayOf(1024, 512, 256)

    data class ExecutionOptions(
        val initialTileHeight: Int = 1024,
        val forceGpuFailure: Boolean = false,
        val simulateOomOnceAtTileHeight: Int? = null,
        val skinRetouchOverride: ((FloatArray, Int) -> FloatArray?)? = null,
    )

    internal fun isGles31ComputeAvailable(): Boolean {
        var display = EGL14.EGL_NO_DISPLAY
        var context = EGL14.EGL_NO_CONTEXT
        var surface = EGL14.EGL_NO_SURFACE
        return try {
            display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
            if (display == EGL14.EGL_NO_DISPLAY || !EGL14.eglInitialize(display, null, 0, null, 0)) return false
            val choices = arrayOfNulls<EGLConfig>(1)
            val count = IntArray(1)
            if (!EGL14.eglChooseConfig(
                    display,
                    intArrayOf(
                        EGL14.EGL_RENDERABLE_TYPE, 0x40,
                        EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT,
                        EGL14.EGL_RED_SIZE, 8,
                        EGL14.EGL_GREEN_SIZE, 8,
                        EGL14.EGL_BLUE_SIZE, 8,
                        EGL14.EGL_NONE,
                    ),
                    0, choices, 0, 1, count, 0,
                ) || count[0] <= 0
            ) return false
            context = EGL14.eglCreateContext(
                display, choices[0], EGL14.EGL_NO_CONTEXT,
                intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE), 0,
            )
            if (context == EGL14.EGL_NO_CONTEXT) return false
            surface = EGL14.eglCreatePbufferSurface(
                display, choices[0],
                intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE), 0,
            )
            if (surface == EGL14.EGL_NO_SURFACE) return false
            val oldDisplay = EGL14.eglGetCurrentDisplay()
            val oldContext = EGL14.eglGetCurrentContext()
            val oldRead = EGL14.eglGetCurrentSurface(EGL14.EGL_READ)
            val oldDraw = EGL14.eglGetCurrentSurface(EGL14.EGL_DRAW)
            if (!EGL14.eglMakeCurrent(display, surface, surface, context)) return false
            try {
                val major = IntArray(1)
                val minor = IntArray(1)
                GL.glGetIntegerv(GL.GL_MAJOR_VERSION, major, 0)
                GL.glGetIntegerv(GL.GL_MINOR_VERSION, minor, 0)
                major[0] > 3 || (major[0] == 3 && minor[0] >= 1)
            } finally {
                if (oldDisplay != EGL14.EGL_NO_DISPLAY) {
                    EGL14.eglMakeCurrent(oldDisplay, oldDraw, oldRead, oldContext)
                } else {
                    EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
                }
            }
        } catch (_: Throwable) {
            false
        } finally {
            if (context != EGL14.EGL_NO_CONTEXT) runCatching { EGL14.eglDestroyContext(display, context) }
            if (surface != EGL14.EGL_NO_SURFACE) runCatching { EGL14.eglDestroySurface(display, surface) }
            if (display != EGL14.EGL_NO_DISPLAY) runCatching { EGL14.eglTerminate(display) }
        }
    }

    fun processBitmap(
        context: Context,
        bitmap: Bitmap,
        config: PortraitConfig,
        perspective: PerspectiveConfig = PerspectiveConfig(),
        interactive: Boolean = false,
        cacheTag: Any? = null,
        hooks: PortraitDetectionHooks = DefaultPortraitDetectionHooks,
        options: ExecutionOptions = ExecutionOptions(),
        cancelled: () -> Boolean = { false },
    ): StageResult<Bitmap> {
        if (!config.isActive) return StageResult(bitmap)
        checkCancelled(cancelled)

        val geometryKey = config.geometryKey(bitmap.width, bitmap.height, perspective)
        val analysisRes = PortraitAnalyzer.analyze(
            context = context,
            bitmap = bitmap,
            config = config,
            geometryKey = geometryKey,
            interactive = interactive,
            cacheTag = cacheTag,
            hooks = hooks,
            includeBody = config.hasBodyWork,
            cancelled = cancelled,
        )
        val diagnostics = analysisRes.diagnostics.toMutableList()
        val analysis = analysisRes.value

        val hasFaces = analysis.faces.isNotEmpty()
        val hasBodies = analysis.bodies.isNotEmpty()
        val hasManualSpots = config.blemishSpots.any { it.isFinite }
        if (!hasFaces && !(hasBodies && config.hasBodyWork) && !hasManualSpots && !(config.headShrink > 0 && hasFaces)) {
            return StageResult(bitmap, diagnostics)
        }

        val inputFrame = bitmapToLinearFrame(bitmap, context.cacheDir)
        var workingFrame: ExperimentalLinearFrame = inputFrame
        try {
            val frameRes = processFrameWithAnalysis(
                context = context,
                frame = inputFrame,
                config = config,
                analysis = analysis,
                interactive = interactive,
                options = options,
                cancelled = cancelled,
            )
            diagnostics += frameRes.diagnostics
            workingFrame = frameRes.value
            if (workingFrame === inputFrame && frameRes.diagnostics.any {
                    it.code == DiagnosticCodes.STAGE_OOM_ABORTED
                }
            ) {
                return StageResult(bitmap, diagnostics)
            }
            val outBitmap = linearFrameToBitmap(workingFrame)
            return StageResult(outBitmap, diagnostics)
        } finally {
            if (workingFrame !== inputFrame) {
                runCatching { workingFrame.close() }
            }
            runCatching { inputFrame.close() }
        }
    }

    fun processFrame(
        context: Context,
        frame: ExperimentalLinearFrame,
        config: PortraitConfig,
        perspective: PerspectiveConfig = PerspectiveConfig(),
        interactive: Boolean = false,
        cacheTag: Any? = null,
        hooks: PortraitDetectionHooks = DefaultPortraitDetectionHooks,
        options: ExecutionOptions = ExecutionOptions(),
        cancelled: () -> Boolean = { false },
    ): StageResult<ExperimentalLinearFrame> {
        if (!config.isActive) return StageResult(frame)
        checkCancelled(cancelled)

        val geometryKey = config.geometryKey(frame.width, frame.height, perspective)
        val analysisRes = PortraitAnalyzer.analyze(
            context = context,
            frame = frame,
            config = config,
            geometryKey = geometryKey,
            interactive = interactive,
            cacheTag = cacheTag,
            hooks = hooks,
            includeBody = config.hasBodyWork,
            cancelled = cancelled,
        )
        val diagnostics = analysisRes.diagnostics.toMutableList()
        val frameRes = processFrameWithAnalysis(
            context = context,
            frame = frame,
            config = config,
            analysis = analysisRes.value,
            interactive = interactive,
            options = options,
            cancelled = cancelled,
        )
        diagnostics += frameRes.diagnostics
        return StageResult(frameRes.value, diagnostics)
    }

    internal fun processFrameWithAnalysis(
        context: Context,
        frame: ExperimentalLinearFrame,
        config: PortraitConfig,
        analysis: PortraitFaceAnalysis,
        interactive: Boolean = false,
        options: ExecutionOptions = ExecutionOptions(),
        cancelled: () -> Boolean = { false },
    ): StageResult<ExperimentalLinearFrame> {
        val hasFaces = analysis.faces.isNotEmpty()
        val hasBodies = analysis.bodies.isNotEmpty()
        val hasManualSpots = config.blemishSpots.any { it.isFinite }
        val hasHeadShrinkOnFace = hasFaces && config.headShrink > 0
        if (!config.isActive || (!hasFaces && !(hasBodies && config.hasBodyWork) && !hasManualSpots && !hasHeadShrinkOnFace)) {
            return StageResult(frame)
        }

        val diagnostics = mutableListOf<ExperimentalDiagnosticItem>()
        checkCancelled(cancelled)

        // Prepare control arrays for Pass 1, Pass 3, Pass 4
        val blemishSpots = PortraitWarpSolver.buildBlemishSpots(config, frame.width, frame.height)
        val faceWarps = if (hasFaces) {
            PortraitWarpSolver.buildFaceWarpPoints(analysis.faces, config, frame.width, frame.height)
        } else {
            emptyList()
        }
        val bodyBones = PortraitWarpSolver.buildBodyBones(
            bodies = analysis.bodies,
            faces = analysis.faces,
            config = config,
            width = frame.width,
            height = frame.height,
        )
        val legBands = if (hasBodies) {
            PortraitWarpSolver.buildLegBands(analysis.bodies, config)
        } else {
            emptyList()
        }

        val useBlemishPass = (hasFaces && (
            config.acneF > 0.001f || config.frecklesF > 0.001f ||
                config.deShineF > 0.001f || config.wrinklesF > 0.001f
            )) || blemishSpots.isNotEmpty()

        val useSkinPass = hasFaces && (
            config.smoothF > 0.001f || kotlin.math.abs(config.skinToneF) > 0.001f ||
                config.skinEvenF > 0.001f || config.skinRosyF > 0.001f ||
                config.darkCirclesF > 0.001f || config.smileLinesF > 0.001f ||
                config.eyeBrightenF > 0.001f || config.teethWhitenF > 0.001f ||
                config.lipTintF > 0.001f
            )

        val useFaceWarp = faceWarps.isNotEmpty()
        val useBodyWarp = bodyBones.isNotEmpty() || legBands.isNotEmpty()

        if (!useBlemishPass && !useSkinPass && !useFaceWarp && !useBodyWarp) {
            return StageResult(frame)
        }

        // Build 512px RGBA8 masks
        val (mw, mh) = PortraitMasks.maskSize(frame.width, frame.height, maxEdge = 512)
        val masks = PortraitMaskBuilder.buildMasks(analysis, mw, mh)

        checkCancelled(cancelled)
        val avgFaceWidth = if (hasFaces) {
            analysis.faces.map { it.bounds.width }.average().toFloat()
        } else {
            0.18f
        }
        val facePx = max(32.0f, avgFaceWidth * frame.width.toFloat())
        val filterRadiusPx = min(32.0f, max(2.5f, facePx * 0.030f))
        val refSkinChroma = if (hasFaces && config.skinEvenF > 0.001f) {
            PortraitMaskBuilder.sampleReferenceCheekSkin(frame, analysis.faces)
        } else {
            RefSkinChroma.INVALID
        }

        // 3. Pre-Pass-1 skin_retouch_512.onnx residual (when !interactive && acne > 0.001f)
        var working = frame
        var ownsWorking = false
        if (hasFaces && !interactive && config.acneF > 0.001f) {
            val skinRes = SkinRetouchOrt.applyResidual(
                context = context,
                frame = working,
                faces = analysis.faces,
                masks = masks,
                acneStrength = config.acneF,
                interactive = interactive,
                cancelled = cancelled,
                inferenceOverride = options.skinRetouchOverride,
            )
            diagnostics += skinRes.diagnostics
            if (skinRes.value !== working) {
                working = skinRes.value
                ownsWorking = true
            }
        }

        // 4. Execute GLES 3.1 compute passes with OOM tile step-down (1024 -> 512 -> 256) & CPU fallback
        return try {
            if (options.forceGpuFailure) {
                error("Simulated GLES 3.1 compute failure")
            }
            val gpuOut = runGlesPipeline(
                cacheDir = context.cacheDir,
                input = working,
                masks = masks,
                config = config,
                filterRadiusPx = filterRadiusPx,
                facePx = facePx,
                refSkinChroma = refSkinChroma,
                blemishSpots = blemishSpots,
                faceWarps = faceWarps,
                bodyBones = bodyBones,
                legBands = legBands,
                useBlemishPass = useBlemishPass,
                useSkinPass = useSkinPass,
                useFaceWarp = useFaceWarp,
                useBodyWarp = useBodyWarp,
                options = options,
                diagnostics = diagnostics,
                cancelled = cancelled,
            )
            if (ownsWorking && gpuOut !== working) {
                runCatching { working.close() }
            }
            StageResult(gpuOut, diagnostics)
        } catch (oom: OutOfMemoryError) {
            if (ownsWorking && working !== frame) runCatching { working.close() }
            diagnostics += ExperimentalDiagnostic.emit(
                ExperimentalDiagnosticItem(
                    code = DiagnosticCodes.STAGE_OOM_ABORTED,
                    stage = STAGE,
                    severity = DiagnosticSeverity.ERROR,
                    userMessage = "人像精修内存不足，已安全保留原图",
                    detail = ExperimentalDiagnostic.describeError(oom),
                ),
                cause = oom,
            )
            StageResult(frame, diagnostics)
        } catch (t: Throwable) {
            if (ExperimentalDiagnostic.isCancellation(t)) {
                if (ownsWorking) working.close()
                throw t
            }
            diagnostics += ExperimentalDiagnostic.emit(
                ExperimentalDiagnosticItem(
                    code = DiagnosticCodes.GPU_COMPUTE_FAILED,
                    stage = STAGE,
                    severity = DiagnosticSeverity.ERROR,
                    userMessage = "GPU 着色器阶段 (portrait) 失败，已安全回退 CPU 路径",
                    detail = ExperimentalDiagnostic.describeError(t),
                ),
                cause = t,
            )
            try {
                val cpuOut = runTiledWithOomStepDown(
                    cacheDir = context.cacheDir,
                    width = working.width,
                    height = working.height,
                    options = options,
                    diagnostics = diagnostics,
                    cancelled = cancelled,
                ) { tileHeight, dst ->
                    runCpuFallbackTiled(
                        input = working,
                        dst = dst,
                        tileHeight = tileHeight,
                        masks = masks,
                        config = config,
                        filterRadiusPx = filterRadiusPx,
                        refSkinChroma = refSkinChroma,
                        blemishSpots = blemishSpots,
                        faceWarps = faceWarps,
                        bodyBones = bodyBones,
                        legBands = legBands,
                        useBlemishPass = useBlemishPass,
                        useSkinPass = useSkinPass,
                        useFaceWarp = useFaceWarp,
                        useBodyWarp = useBodyWarp,
                        cancelled = cancelled,
                    )
                }
                if (ownsWorking && cpuOut !== working) runCatching { working.close() }
                StageResult(cpuOut, diagnostics)
            } catch (oom: OutOfMemoryError) {
                if (ownsWorking && working !== frame) runCatching { working.close() }
                diagnostics += ExperimentalDiagnostic.emit(
                    ExperimentalDiagnosticItem(
                        code = DiagnosticCodes.STAGE_OOM_ABORTED,
                        stage = STAGE,
                        severity = DiagnosticSeverity.ERROR,
                        userMessage = "人像精修内存不足，已安全保留原图",
                        detail = ExperimentalDiagnostic.describeError(oom),
                    ),
                    cause = oom,
                )
                StageResult(frame, diagnostics)
            } catch (cpuErr: Throwable) {
                if (ownsWorking) working.close()
                ExperimentalDiagnostic.rethrowIfCancellation(cpuErr)
                StageResult(frame, diagnostics)
            }
        }
    }

    // ========================================================================
    // Tiled GLES 3.1 Compute Execution (1024 -> 512 -> 256 OOM step-down)
    // ========================================================================

    private fun runGlesPipeline(
        cacheDir: File?,
        input: ExperimentalLinearFrame,
        masks: PackedPortraitMasks,
        config: PortraitConfig,
        filterRadiusPx: Float,
        facePx: Float,
        refSkinChroma: RefSkinChroma,
        blemishSpots: List<BlemishSpotGpu>,
        faceWarps: List<WarpPointGpu>,
        bodyBones: List<BodyBoneGpu>,
        legBands: List<LegBandGpu>,
        useBlemishPass: Boolean,
        useSkinPass: Boolean,
        useFaceWarp: Boolean,
        useBodyWarp: Boolean,
        options: ExecutionOptions,
        diagnostics: MutableList<ExperimentalDiagnosticItem>,
        cancelled: () -> Boolean,
    ): ExperimentalLinearFrame {
        GlesPortraitContext().use { gl ->
            gl.initAndUploadMasks(
                masks, blemishSpots, faceWarps, bodyBones, legBands,
                useBlemishPass, useSkinPass, useFaceWarp, useBodyWarp,
            )

            var working = input
            var ownsWorking = false

            try {
                val hasStage123 = useBlemishPass || useSkinPass || useFaceWarp
                if (hasStage123) {
                    val pad = ceil(filterRadiusPx * 2.1f).toInt() +
                        if (useFaceWarp) ceil(facePx * 0.06f).toInt() + 8 else 6

                    val dst123 = runTiledWithOomStepDown(
                        cacheDir = cacheDir,
                        width = working.width,
                        height = working.height,
                        options = options,
                        diagnostics = diagnostics,
                        cancelled = cancelled,
                    ) { tileHeight, dst ->
                        runStage123Tiled(
                            gl = gl,
                            src = working,
                            dst = dst,
                            tileH = tileHeight,
                            pad = pad,
                            config = config,
                            filterRadiusPx = filterRadiusPx,
                            refSkinChroma = refSkinChroma,
                            blemishSpotCount = blemishSpots.size,
                            faceWarpCount = faceWarps.size,
                            useBlemishPass = useBlemishPass,
                            useSkinPass = useSkinPass,
                            useFaceWarp = useFaceWarp,
                            cancelled = cancelled,
                        )
                    }
                    if (ownsWorking && working !== input) runCatching { working.close() }
                    working = dst123
                    ownsWorking = true
                }

                if (useBodyWarp) {
                    val vPad = max(48, ceil(working.height * if (legBands.isEmpty()) 0.05f else 0.12f).toInt())
                    val dst4 = runTiledWithOomStepDown(
                        cacheDir = cacheDir,
                        width = working.width,
                        height = working.height,
                        options = options,
                        diagnostics = diagnostics,
                        cancelled = cancelled,
                    ) { tileHeight, dst ->
                        runStage4Tiled(
                            gl = gl,
                            src = working,
                            dst = dst,
                            tileH = tileHeight,
                            vPad = vPad,
                            bodyBoneCount = bodyBones.size,
                            legBandCount = legBands.size,
                            cancelled = cancelled,
                        )
                    }
                    if (ownsWorking && working !== input) runCatching { working.close() }
                    working = dst4
                    ownsWorking = true
                }

                return working
            } catch (error: Throwable) {
                if (ownsWorking) working.close()
                throw error
            }
        }
    }

    private fun runTiledWithOomStepDown(
        cacheDir: File?,
        width: Int,
        height: Int,
        options: ExecutionOptions,
        diagnostics: MutableList<ExperimentalDiagnosticItem>,
        cancelled: () -> Boolean,
        block: (tileHeight: Int, dst: ExperimentalLinearFrame) -> Unit,
    ): ExperimentalLinearFrame {
        val candidates = TILE_STEPS.filter { it <= max(256, options.initialTileHeight) }.ifEmpty { listOf(256) }
        var simulatedAlreadyTriggered = false

        for (idx in candidates.indices) {
            checkCancelled(cancelled)
            val tileH = min(height, candidates[idx])
            val dst = ExperimentalLinearFrame(width, height, channels = 3, cacheDir = cacheDir)
            try {
                if (!simulatedAlreadyTriggered && options.simulateOomOnceAtTileHeight == candidates[idx]) {
                    simulatedAlreadyTriggered = true
                    throw OutOfMemoryError("Simulated tile OOM at tileHeight=${candidates[idx]}")
                }
                block(tileH, dst)
                if (idx > 0) {
                    diagnostics += ExperimentalDiagnostic.emit(
                        ExperimentalDiagnosticItem(
                            code = DiagnosticCodes.STAGE_OOM_RECOVERED,
                            stage = STAGE,
                            severity = DiagnosticSeverity.WARNING,
                            userMessage = "GPU 显存紧张，人像分块已自动降级至 ${tileH}px 并完成渲染",
                            detail = "tileH=$tileH",
                        )
                    )
                }
                return dst
            } catch (oom: OutOfMemoryError) {
                runCatching { dst.close() }
                if (idx == candidates.lastIndex) {
                    throw oom
                }
            } catch (t: Throwable) {
                runCatching { dst.close() }
                throw t
            }
        }
        throw OutOfMemoryError("Exhausted all tile step-down sizes")
    }

    private fun runStage123Tiled(
        gl: GlesPortraitContext,
        src: ExperimentalLinearFrame,
        dst: ExperimentalLinearFrame,
        tileH: Int,
        pad: Int,
        config: PortraitConfig,
        filterRadiusPx: Float,
        refSkinChroma: RefSkinChroma,
        blemishSpotCount: Int,
        faceWarpCount: Int,
        useBlemishPass: Boolean,
        useSkinPass: Boolean,
        useFaceWarp: Boolean,
        cancelled: () -> Boolean,
    ) {
        val w = src.width
        val h = src.height
        val maxSrcH = min(h, tileH + pad * 2)
        val uploadBuf = ByteBuffer.allocateDirect(w * maxSrcH * 16).order(ByteOrder.nativeOrder())
        val rowScratch = FloatArray(w * src.channels)
        val outRow = FloatArray(w * 3)

        var tileTop = 0
        while (tileTop < h) {
            checkCancelled(cancelled)
            val curH = min(tileH, h - tileTop)
            val srcTop = max(0, tileTop - pad)
            val srcBot = min(h, tileTop + curH + pad)
            val srcH = srcBot - srcTop

            fillUploadBuffer(src, srcTop, srcH, rowScratch, uploadBuf, cancelled)

            gl.current {
                val srcTex = gl.createRgba16fTexture(w, srcH, uploadBuf)
                val tempTextures = ArrayList<Int>(4)
                try {
                    var currentTex = srcTex

                    // Pass 1: cxoPortraitBlemish
                    if (useBlemishPass) {
                        val bTex = gl.createRgba16fStorageTexture(w, srcH)
                        tempTextures += bTex
                        gl.dispatchBlemish(
                            srcTex = currentTex,
                            dstTex = bTex,
                            tileWidth = w,
                            fullWidth = w,
                            fullHeight = h,
                            srcTop = srcTop,
                            srcHeight = srcH,
                            blemishSpotCount = blemishSpotCount,
                            config = config,
                            filterRadiusPx = filterRadiusPx,
                        )
                        currentTex = bTex
                    }

                    // Pass 2 + Pass 3
                    var readbackTex = currentTex
                    var readbackH = srcH
                    var readbackYOffset = tileTop - srcTop

                    if (useSkinPass && useFaceWarp) {
                        val skinTex = gl.createRgba16fStorageTexture(w, srcH)
                        tempTextures += skinTex
                        gl.dispatchRetouch(
                            srcTex = currentTex,
                            dstTex = skinTex,
                            tileWidth = w,
                            tileHeight = srcH,
                            fullWidth = w,
                            fullHeight = h,
                            tileTop = srcTop,
                            srcTop = srcTop,
                            srcHeight = srcH,
                            config = config,
                            filterRadiusPx = filterRadiusPx,
                            refSkinChroma = refSkinChroma,
                        )

                        val wTex = gl.createRgba16fStorageTexture(w, srcH)
                        tempTextures += wTex
                        gl.dispatchFaceWarp(
                            srcTex = skinTex,
                            dstTex = wTex,
                            tileWidth = w,
                            fullWidth = w,
                            fullHeight = h,
                            srcTop = srcTop,
                            srcHeight = srcH,
                            faceWarpCount = faceWarpCount,
                        )
                        readbackTex = wTex
                        readbackH = curH
                        readbackYOffset = tileTop - srcTop
                    } else if (useSkinPass) {
                        val dstTex = gl.createRgba16fStorageTexture(w, curH)
                        tempTextures += dstTex
                        gl.dispatchRetouch(
                            srcTex = currentTex,
                            dstTex = dstTex,
                            tileWidth = w,
                            tileHeight = curH,
                            fullWidth = w,
                            fullHeight = h,
                            tileTop = tileTop,
                            srcTop = srcTop,
                            srcHeight = srcH,
                            config = config,
                            filterRadiusPx = filterRadiusPx,
                            refSkinChroma = refSkinChroma,
                        )
                        readbackTex = dstTex
                        readbackH = curH
                        readbackYOffset = 0
                    } else if (useFaceWarp) {
                        val wTex = gl.createRgba16fStorageTexture(w, srcH)
                        tempTextures += wTex
                        gl.dispatchFaceWarp(
                            srcTex = currentTex,
                            dstTex = wTex,
                            tileWidth = w,
                            fullWidth = w,
                            fullHeight = h,
                            srcTop = srcTop,
                            srcHeight = srcH,
                            faceWarpCount = faceWarpCount,
                        )
                        readbackTex = wTex
                        readbackH = curH
                        readbackYOffset = tileTop - srcTop
                    } else {
                        readbackH = curH
                        readbackYOffset = tileTop - srcTop
                    }

                    gl.readbackTile(
                        srcTex = readbackTex,
                        tileWidth = w,
                        curH = readbackH,
                        yOffset = readbackYOffset,
                        tileTop = tileTop,
                        dst = dst,
                        outRow = outRow,
                        cancelled = cancelled,
                    )
                } finally {
                    gl.deleteTexture(srcTex)
                    for (t in tempTextures) gl.deleteTexture(t)
                }
            }

            tileTop += tileH
        }
    }

    private fun runStage4Tiled(
        gl: GlesPortraitContext,
        src: ExperimentalLinearFrame,
        dst: ExperimentalLinearFrame,
        tileH: Int,
        vPad: Int,
        bodyBoneCount: Int,
        legBandCount: Int,
        cancelled: () -> Boolean,
    ) {
        val w = src.width
        val h = src.height
        val maxSrcH = min(h, tileH + vPad * 2)
        val uploadBuf = ByteBuffer.allocateDirect(w * maxSrcH * 16).order(ByteOrder.nativeOrder())
        val rowScratch = FloatArray(w * src.channels)
        val outRow = FloatArray(w * 3)

        var tileTop = 0
        while (tileTop < h) {
            checkCancelled(cancelled)
            val curH = min(tileH, h - tileTop)
            val srcTop = max(0, tileTop - vPad)
            val srcBot = min(h, tileTop + curH + vPad)
            val srcH = srcBot - srcTop

            fillUploadBuffer(src, srcTop, srcH, rowScratch, uploadBuf, cancelled)

            gl.current {
                val srcTex = gl.createRgba16fTexture(w, srcH, uploadBuf)
                val bgTex = gl.createRgba16fStorageTexture(w, srcH)
                val dstTex = gl.createRgba16fStorageTexture(w, curH)
                try {
                    gl.dispatchBgExtrapolate(
                        srcTex = srcTex,
                        bgTex = bgTex,
                        tileWidth = w,
                        fullWidth = w,
                        fullHeight = h,
                        srcTop = srcTop,
                        srcHeight = srcH,
                    )
                    gl.dispatchBodyWarp(
                        srcTex = srcTex,
                        bgTex = bgTex,
                        dstTex = dstTex,
                        tileWidth = w,
                        tileHeight = curH,
                        fullWidth = w,
                        fullHeight = h,
                        tileTop = tileTop,
                        srcTop = srcTop,
                        srcHeight = srcH,
                        bodyBoneCount = bodyBoneCount,
                        legBandCount = legBandCount,
                    )
                    gl.readbackTile(
                        srcTex = dstTex,
                        tileWidth = w,
                        curH = curH,
                        yOffset = 0,
                        tileTop = tileTop,
                        dst = dst,
                        outRow = outRow,
                        cancelled = cancelled,
                    )
                } finally {
                    gl.deleteTexture(srcTex)
                    gl.deleteTexture(bgTex)
                    gl.deleteTexture(dstTex)
                }
            }

            tileTop += tileH
        }
    }

    private fun fillUploadBuffer(
        src: ExperimentalLinearFrame,
        srcTop: Int,
        srcH: Int,
        rowScratch: FloatArray,
        uploadBuf: ByteBuffer,
        cancelled: () -> Boolean,
    ) {
        val w = src.width
        val ch = src.channels
        uploadBuf.clear()
        val fb = uploadBuf.asFloatBuffer()
        val rgba = FloatArray(w * 4)
        for (y in 0 until srcH) {
            checkCancelled(cancelled)
            src.readRow(srcTop + y, rowScratch)
            for (x in 0 until w) {
                val o = x * ch
                val i = x * 4
                rgba[i] = rowScratch[o]
                rgba[i + 1] = if (ch > 1) rowScratch[o + 1] else rowScratch[o]
                rgba[i + 2] = if (ch > 2) rowScratch[o + 2] else rowScratch[o]
                rgba[i + 3] = 1.0f
            }
            fb.put(rgba)
        }
        uploadBuf.position(0)
        uploadBuf.limit(w * srcH * 16)
    }

    // ========================================================================
    // EGL + GLES 3.1 Compute Context
    // ========================================================================

    private class GlesPortraitContext : AutoCloseable {
        private var display: EGLDisplay = EGL14.EGL_NO_DISPLAY
        private var context: EGLContext = EGL14.EGL_NO_CONTEXT
        private var surface: EGLSurface = EGL14.EGL_NO_SURFACE
        private var closed = false

        private var blemishProg = 0
        private var retouchProg = 0
        private var faceWarpProg = 0
        private var bgExtrapProg = 0
        private var bodyWarpProg = 0
        private var readbackProg = 0

        private var maskATex = 0
        private var maskBTex = 0
        private var maskCTex = 0

        private var spotSsbo = 0
        private var warpSsbo = 0
        private var boneSsbo = 0
        private var legSsbo = 0
        private var readbackSsbo = 0
        private var readbackCapacityBytes = 0

        fun initAndUploadMasks(
            masks: PackedPortraitMasks,
            spots: List<BlemishSpotGpu>,
            warps: List<WarpPointGpu>,
            bones: List<BodyBoneGpu>,
            legBands: List<LegBandGpu>,
            useBlemishPass: Boolean,
            useSkinPass: Boolean,
            useFaceWarp: Boolean,
            useBodyWarp: Boolean,
        ) {
            display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
            check(display != EGL14.EGL_NO_DISPLAY && EGL14.eglInitialize(display, null, 0, null, 0)) {
                "EGL initialize failed"
            }
            val choices = arrayOfNulls<EGLConfig>(1)
            val count = IntArray(1)
            check(
                EGL14.eglChooseConfig(
                    display,
                    intArrayOf(
                        EGL14.EGL_RENDERABLE_TYPE, 0x40,
                        EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT,
                        EGL14.EGL_RED_SIZE, 8,
                        EGL14.EGL_GREEN_SIZE, 8,
                        EGL14.EGL_BLUE_SIZE, 8,
                        EGL14.EGL_NONE,
                    ),
                    0, choices, 0, 1, count, 0,
                ) && count[0] > 0
            ) { "No GLES3 EGLConfig available" }

            context = EGL14.eglCreateContext(
                display,
                choices[0],
                EGL14.EGL_NO_CONTEXT,
                intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE),
                0,
            )
            check(context != EGL14.EGL_NO_CONTEXT) { "No GLES3 EGLContext available" }
            surface = EGL14.eglCreatePbufferSurface(
                display,
                choices[0],
                intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE),
                0,
            )
            check(surface != EGL14.EGL_NO_SURFACE) { "No EGL pbuffer surface available" }

            current {
                val major = IntArray(1)
                val minor = IntArray(1)
                GL.glGetIntegerv(GL.GL_MAJOR_VERSION, major, 0)
                GL.glGetIntegerv(GL.GL_MINOR_VERSION, minor, 0)
                check(major[0] > 3 || (major[0] == 3 && minor[0] >= 1)) {
                    "OpenGL ES 3.1 required, got ${major[0]}.${minor[0]}"
                }

                if (useBlemishPass) {
                    blemishProg = compileComputeProgram("cxoPortraitBlemish", PortraitShaders.CXO_PORTRAIT_BLEMISH_SHADER)
                    spotSsbo = createSsbo(packSpots(spots))
                }
                if (useSkinPass) {
                    retouchProg = compileComputeProgram("cxoPortraitRetouch", PortraitShaders.CXO_PORTRAIT_RETOUCH_SHADER)
                }
                if (useFaceWarp) {
                    faceWarpProg = compileComputeProgram("cxoPortraitFaceWarp", PortraitShaders.CXO_PORTRAIT_FACE_WARP_SHADER)
                    warpSsbo = createSsbo(packWarps(warps))
                }
                if (useBodyWarp) {
                    bgExtrapProg = compileComputeProgram("cxoPortraitBgExtrapolate", PortraitShaders.CXO_PORTRAIT_BG_EXTRAPOLATE_SHADER)
                    bodyWarpProg = compileComputeProgram("cxoPortraitBodyWarp", PortraitShaders.CXO_PORTRAIT_BODY_WARP_SHADER)
                    boneSsbo = createSsbo(packBones(bones))
                    legSsbo = createSsbo(packLegBands(legBands))
                }
                readbackProg = compileComputeProgram("cxoPortraitReadback", PortraitShaders.CXO_PORTRAIT_READBACK_SHADER)

                if (useBlemishPass || useSkinPass) maskATex = uploadRgba8Mask(masks.width, masks.height, masks.maskA)
                if (useSkinPass || useFaceWarp) maskBTex = uploadRgba8Mask(masks.width, masks.height, masks.maskB)
                if (useBlemishPass || useBodyWarp) maskCTex = uploadRgba8Mask(masks.width, masks.height, masks.maskC)
                readbackSsbo = genBuffer()
                checkGl("init")
            }
        }

        fun createRgba16fTexture(width: Int, height: Int, data: ByteBuffer): Int {
            val tex = genLinearTexture()
            GL.glTexStorage2D(GL.GL_TEXTURE_2D, 1, GL.GL_RGBA16F, width, height)
            checkGl("glTexStorage2D src")
            GL.glPixelStorei(GL.GL_UNPACK_ALIGNMENT, 4)
            GL.glTexSubImage2D(GL.GL_TEXTURE_2D, 0, 0, 0, width, height, GL.GL_RGBA, GL.GL_FLOAT, data)
            checkGl("glTexSubImage2D src")
            return tex
        }

        fun createRgba16fStorageTexture(width: Int, height: Int): Int {
            val tex = genLinearTexture()
            GL.glTexStorage2D(GL.GL_TEXTURE_2D, 1, GL.GL_RGBA16F, width, height)
            checkGl("glTexStorage2D dst")
            return tex
        }

        fun deleteTexture(tex: Int) {
            if (tex != 0) GL.glDeleteTextures(1, intArrayOf(tex), 0)
        }

        fun dispatchBlemish(
            srcTex: Int,
            dstTex: Int,
            tileWidth: Int,
            fullWidth: Int,
            fullHeight: Int,
            srcTop: Int,
            srcHeight: Int,
            blemishSpotCount: Int,
            config: PortraitConfig,
            filterRadiusPx: Float,
        ) {
            GL.glUseProgram(blemishProg)
            bindSampler(blemishProg, "srcTex", 0, srcTex)
            bindSampler(blemishProg, "maskATex", 1, maskATex)
            bindSampler(blemishProg, "maskCTex", 2, maskCTex)
            GL.glBindImageTexture(0, dstTex, 0, false, 0, GL.GL_WRITE_ONLY, GL.GL_RGBA16F)
            GL.glBindBufferBase(GL.GL_SHADER_STORAGE_BUFFER, 1, spotSsbo)

            GL.glUniform1i(GL.glGetUniformLocation(blemishProg, "uTileWidth"), tileWidth)
            GL.glUniform1i(GL.glGetUniformLocation(blemishProg, "uFullWidth"), fullWidth)
            GL.glUniform1i(GL.glGetUniformLocation(blemishProg, "uFullHeight"), fullHeight)
            GL.glUniform1i(GL.glGetUniformLocation(blemishProg, "uSrcTop"), srcTop)
            GL.glUniform1i(GL.glGetUniformLocation(blemishProg, "uSrcHeight"), srcHeight)
            GL.glUniform1i(GL.glGetUniformLocation(blemishProg, "uBlemishSpotCount"), blemishSpotCount)
            GL.glUniform1f(GL.glGetUniformLocation(blemishProg, "uAcne"), config.acneF)
            GL.glUniform1f(GL.glGetUniformLocation(blemishProg, "uFreckles"), config.frecklesF)
            GL.glUniform1f(GL.glGetUniformLocation(blemishProg, "uDeShine"), config.deShineF)
            GL.glUniform1f(GL.glGetUniformLocation(blemishProg, "uWrinkles"), config.wrinklesF)
            GL.glUniform1f(GL.glGetUniformLocation(blemishProg, "uFilterRadiusPx"), filterRadiusPx)

            GL.glDispatchCompute((tileWidth + 7) / 8, (srcHeight + 7) / 8, 1)
            GL.glMemoryBarrier(GL.GL_SHADER_IMAGE_ACCESS_BARRIER_BIT or GL.GL_TEXTURE_FETCH_BARRIER_BIT)
            checkGl("dispatchBlemish")
        }

        fun dispatchRetouch(
            srcTex: Int,
            dstTex: Int,
            tileWidth: Int,
            tileHeight: Int,
            fullWidth: Int,
            fullHeight: Int,
            tileTop: Int,
            srcTop: Int,
            srcHeight: Int,
            config: PortraitConfig,
            filterRadiusPx: Float,
            refSkinChroma: RefSkinChroma,
        ) {
            GL.glUseProgram(retouchProg)
            bindSampler(retouchProg, "srcTex", 0, srcTex)
            bindSampler(retouchProg, "maskATex", 1, maskATex)
            bindSampler(retouchProg, "maskBTex", 2, maskBTex)
            GL.glBindImageTexture(0, dstTex, 0, false, 0, GL.GL_WRITE_ONLY, GL.GL_RGBA16F)

            GL.glUniform1i(GL.glGetUniformLocation(retouchProg, "uTileWidth"), tileWidth)
            GL.glUniform1i(GL.glGetUniformLocation(retouchProg, "uTileHeight"), tileHeight)
            GL.glUniform1i(GL.glGetUniformLocation(retouchProg, "uFullWidth"), fullWidth)
            GL.glUniform1i(GL.glGetUniformLocation(retouchProg, "uFullHeight"), fullHeight)
            GL.glUniform1i(GL.glGetUniformLocation(retouchProg, "uTileTop"), tileTop)
            GL.glUniform1i(GL.glGetUniformLocation(retouchProg, "uSrcTop"), srcTop)
            GL.glUniform1i(GL.glGetUniformLocation(retouchProg, "uSrcHeight"), srcHeight)
            GL.glUniform1i(
                GL.glGetUniformLocation(retouchProg, "uSmoothMode"),
                if (config.smoothMode == PortraitSmoothMode.NEUTRAL_GRAY) 0 else 1,
            )
            GL.glUniform1f(GL.glGetUniformLocation(retouchProg, "uSmooth"), config.smoothF)
            GL.glUniform1f(GL.glGetUniformLocation(retouchProg, "uTexture"), config.textureF)
            GL.glUniform1f(GL.glGetUniformLocation(retouchProg, "uSkinTone"), config.skinToneF)
            GL.glUniform1f(GL.glGetUniformLocation(retouchProg, "uSkinEven"), config.skinEvenF)
            GL.glUniform1f(GL.glGetUniformLocation(retouchProg, "uSkinRosy"), config.skinRosyF)
            GL.glUniform1f(GL.glGetUniformLocation(retouchProg, "uDarkCircles"), config.darkCirclesF)
            GL.glUniform1f(GL.glGetUniformLocation(retouchProg, "uSmileLines"), config.smileLinesF)
            GL.glUniform1f(GL.glGetUniformLocation(retouchProg, "uEyeBrighten"), config.eyeBrightenF)
            GL.glUniform1f(GL.glGetUniformLocation(retouchProg, "uTeethWhiten"), config.teethWhitenF)
            GL.glUniform1f(GL.glGetUniformLocation(retouchProg, "uLipTint"), config.lipTintF)
            GL.glUniform1f(GL.glGetUniformLocation(retouchProg, "uFilterRadiusPx"), filterRadiusPx)
            GL.glUniform1f(GL.glGetUniformLocation(retouchProg, "uSigmaColor"), 0.13f)
            GL.glUniform4f(
                GL.glGetUniformLocation(retouchProg, "uRefSkinChroma"),
                refSkinChroma.r,
                refSkinChroma.g,
                refSkinChroma.b,
                refSkinChroma.valid,
            )

            GL.glDispatchCompute((tileWidth + 7) / 8, (tileHeight + 7) / 8, 1)
            GL.glMemoryBarrier(GL.GL_SHADER_IMAGE_ACCESS_BARRIER_BIT or GL.GL_TEXTURE_FETCH_BARRIER_BIT)
            checkGl("dispatchRetouch")
        }

        fun dispatchFaceWarp(
            srcTex: Int,
            dstTex: Int,
            tileWidth: Int,
            fullWidth: Int,
            fullHeight: Int,
            srcTop: Int,
            srcHeight: Int,
            faceWarpCount: Int,
        ) {
            GL.glUseProgram(faceWarpProg)
            bindSampler(faceWarpProg, "srcTex", 0, srcTex)
            bindSampler(faceWarpProg, "maskBTex", 1, maskBTex)
            GL.glBindImageTexture(0, dstTex, 0, false, 0, GL.GL_WRITE_ONLY, GL.GL_RGBA16F)
            GL.glBindBufferBase(GL.GL_SHADER_STORAGE_BUFFER, 1, warpSsbo)

            GL.glUniform1i(GL.glGetUniformLocation(faceWarpProg, "uTileWidth"), tileWidth)
            GL.glUniform1i(GL.glGetUniformLocation(faceWarpProg, "uFullWidth"), fullWidth)
            GL.glUniform1i(GL.glGetUniformLocation(faceWarpProg, "uFullHeight"), fullHeight)
            GL.glUniform1i(GL.glGetUniformLocation(faceWarpProg, "uSrcTop"), srcTop)
            GL.glUniform1i(GL.glGetUniformLocation(faceWarpProg, "uSrcHeight"), srcHeight)
            GL.glUniform1i(GL.glGetUniformLocation(faceWarpProg, "uFaceWarpCount"), faceWarpCount)

            GL.glDispatchCompute((tileWidth + 7) / 8, (srcHeight + 7) / 8, 1)
            GL.glMemoryBarrier(GL.GL_SHADER_IMAGE_ACCESS_BARRIER_BIT or GL.GL_TEXTURE_FETCH_BARRIER_BIT)
            checkGl("dispatchFaceWarp")
        }

        fun dispatchBgExtrapolate(
            srcTex: Int,
            bgTex: Int,
            tileWidth: Int,
            fullWidth: Int,
            fullHeight: Int,
            srcTop: Int,
            srcHeight: Int,
        ) {
            GL.glUseProgram(bgExtrapProg)
            bindSampler(bgExtrapProg, "srcTex", 0, srcTex)
            bindSampler(bgExtrapProg, "maskCTex", 1, maskCTex)
            GL.glBindImageTexture(0, bgTex, 0, false, 0, GL.GL_WRITE_ONLY, GL.GL_RGBA16F)

            GL.glUniform1i(GL.glGetUniformLocation(bgExtrapProg, "uTileWidth"), tileWidth)
            GL.glUniform1i(GL.glGetUniformLocation(bgExtrapProg, "uFullWidth"), fullWidth)
            GL.glUniform1i(GL.glGetUniformLocation(bgExtrapProg, "uFullHeight"), fullHeight)
            GL.glUniform1i(GL.glGetUniformLocation(bgExtrapProg, "uSrcTop"), srcTop)
            GL.glUniform1i(GL.glGetUniformLocation(bgExtrapProg, "uSrcHeight"), srcHeight)

            GL.glDispatchCompute((tileWidth + 7) / 8, (srcHeight + 7) / 8, 1)
            GL.glMemoryBarrier(GL.GL_SHADER_IMAGE_ACCESS_BARRIER_BIT or GL.GL_TEXTURE_FETCH_BARRIER_BIT)
            checkGl("dispatchBgExtrapolate")
        }

        fun dispatchBodyWarp(
            srcTex: Int,
            bgTex: Int,
            dstTex: Int,
            tileWidth: Int,
            tileHeight: Int,
            fullWidth: Int,
            fullHeight: Int,
            tileTop: Int,
            srcTop: Int,
            srcHeight: Int,
            bodyBoneCount: Int,
            legBandCount: Int,
        ) {
            GL.glUseProgram(bodyWarpProg)
            bindSampler(bodyWarpProg, "srcTex", 0, srcTex)
            bindSampler(bodyWarpProg, "bgTex", 1, bgTex)
            bindSampler(bodyWarpProg, "maskCTex", 2, maskCTex)
            GL.glBindImageTexture(0, dstTex, 0, false, 0, GL.GL_WRITE_ONLY, GL.GL_RGBA16F)
            GL.glBindBufferBase(GL.GL_SHADER_STORAGE_BUFFER, 1, boneSsbo)
            GL.glBindBufferBase(GL.GL_SHADER_STORAGE_BUFFER, 2, legSsbo)

            GL.glUniform1i(GL.glGetUniformLocation(bodyWarpProg, "uTileWidth"), tileWidth)
            GL.glUniform1i(GL.glGetUniformLocation(bodyWarpProg, "uTileHeight"), tileHeight)
            GL.glUniform1i(GL.glGetUniformLocation(bodyWarpProg, "uFullWidth"), fullWidth)
            GL.glUniform1i(GL.glGetUniformLocation(bodyWarpProg, "uFullHeight"), fullHeight)
            GL.glUniform1i(GL.glGetUniformLocation(bodyWarpProg, "uTileTop"), tileTop)
            GL.glUniform1i(GL.glGetUniformLocation(bodyWarpProg, "uSrcTop"), srcTop)
            GL.glUniform1i(GL.glGetUniformLocation(bodyWarpProg, "uSrcHeight"), srcHeight)
            GL.glUniform1i(GL.glGetUniformLocation(bodyWarpProg, "uBodyBoneCount"), bodyBoneCount)
            GL.glUniform1i(GL.glGetUniformLocation(bodyWarpProg, "uLegBandCount"), legBandCount)

            GL.glDispatchCompute((tileWidth + 7) / 8, (tileHeight + 7) / 8, 1)
            GL.glMemoryBarrier(GL.GL_SHADER_IMAGE_ACCESS_BARRIER_BIT or GL.GL_TEXTURE_FETCH_BARRIER_BIT)
            checkGl("dispatchBodyWarp")
        }

        fun readbackTile(
            srcTex: Int,
            tileWidth: Int,
            curH: Int,
            yOffset: Int,
            tileTop: Int,
            dst: ExperimentalLinearFrame,
            outRow: FloatArray,
            cancelled: () -> Boolean,
        ) {
            val neededBytes = tileWidth * curH * 16
            GL.glBindBuffer(GL.GL_SHADER_STORAGE_BUFFER, readbackSsbo)
            if (neededBytes > readbackCapacityBytes) {
                GL.glBufferData(GL.GL_SHADER_STORAGE_BUFFER, neededBytes, null, GL.GL_STREAM_READ)
                checkGl("readbackSsbo alloc")
                readbackCapacityBytes = neededBytes
            }

            GL.glUseProgram(readbackProg)
            bindSampler(readbackProg, "srcTex", 0, srcTex)
            GL.glBindBufferBase(GL.GL_SHADER_STORAGE_BUFFER, 0, readbackSsbo)
            GL.glUniform1i(GL.glGetUniformLocation(readbackProg, "uTileWidth"), tileWidth)
            GL.glUniform1i(GL.glGetUniformLocation(readbackProg, "uTileHeight"), curH)
            GL.glUniform1i(GL.glGetUniformLocation(readbackProg, "uYOffset"), yOffset)

            GL.glDispatchCompute((tileWidth + 7) / 8, (curH + 7) / 8, 1)
            GL.glMemoryBarrier(GL.GL_BUFFER_UPDATE_BARRIER_BIT or GL.GL_SHADER_STORAGE_BARRIER_BIT)

            val fence = GL.glFenceSync(GL.GL_SYNC_GPU_COMMANDS_COMPLETE, 0)
            check(fence != 0L) { "GPU fence creation failed" }
            try {
                val deadline = System.nanoTime() + 10_000_000_000L
                while (true) {
                    checkCancelled(cancelled)
                    val status = GL.glClientWaitSync(fence, GL.GL_SYNC_FLUSH_COMMANDS_BIT, 1_000_000L)
                    if (status == GL.GL_ALREADY_SIGNALED || status == GL.GL_CONDITION_SATISFIED) break
                    check(status != GL.GL_WAIT_FAILED && System.nanoTime() < deadline) {
                        "GPU sync wait failed or timed out"
                    }
                }
            } finally {
                GL.glDeleteSync(fence)
            }
            checkGl("readbackSync")

            GL.glBindBuffer(GL.GL_SHADER_STORAGE_BUFFER, readbackSsbo)
            val mapped = GL.glMapBufferRange(GL.GL_SHADER_STORAGE_BUFFER, 0, neededBytes, GL.GL_MAP_READ_BIT)
                as? ByteBuffer ?: error("Portrait GPU readback mapping unavailable")
            try {
                val fb = mapped.order(ByteOrder.nativeOrder()).asFloatBuffer()
                val rgba = FloatArray(tileWidth * 4)
                for (y in 0 until curH) {
                    checkCancelled(cancelled)
                    fb.get(rgba)
                    for (x in 0 until tileWidth) {
                        val base = x * 4
                        val d = x * 3
                        outRow[d] = rgba[base]
                        outRow[d + 1] = rgba[base + 1]
                        outRow[d + 2] = rgba[base + 2]
                    }
                    dst.writeRow(tileTop + y, outRow)
                }
            } finally {
                check(GL.glUnmapBuffer(GL.GL_SHADER_STORAGE_BUFFER)) { "glUnmapBuffer failed" }
            }
            checkGl("readbackUnmap")
        }

        inline fun <T> current(block: () -> T): T {
            val oldDisplay = EGL14.eglGetCurrentDisplay()
            val oldContext = EGL14.eglGetCurrentContext()
            val oldRead = EGL14.eglGetCurrentSurface(EGL14.EGL_READ)
            val oldDraw = EGL14.eglGetCurrentSurface(EGL14.EGL_DRAW)
            check(EGL14.eglMakeCurrent(display, surface, surface, context)) { "EGL makeCurrent failed" }
            try {
                return block()
            } finally {
                val restored = if (oldDisplay != EGL14.EGL_NO_DISPLAY) {
                    EGL14.eglMakeCurrent(oldDisplay, oldDraw, oldRead, oldContext)
                } else {
                    EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
                }
                check(restored) { "EGL restore failed" }
            }
        }

        override fun close() {
            if (closed) return
            closed = true
            try {
                if (context != EGL14.EGL_NO_CONTEXT && surface != EGL14.EGL_NO_SURFACE) {
                    runCatching {
                        current {
                            val texs = intArrayOf(maskATex, maskBTex, maskCTex).filter { it != 0 }.toIntArray()
                            if (texs.isNotEmpty()) GL.glDeleteTextures(texs.size, texs, 0)
                            val bufs = intArrayOf(spotSsbo, warpSsbo, boneSsbo, legSsbo, readbackSsbo)
                                .filter { it != 0 }.toIntArray()
                            if (bufs.isNotEmpty()) GL.glDeleteBuffers(bufs.size, bufs, 0)
                            for (p in intArrayOf(blemishProg, retouchProg, faceWarpProg, bgExtrapProg, bodyWarpProg, readbackProg)) {
                                if (p != 0) GL.glDeleteProgram(p)
                            }
                        }
                    }
                }
            } finally {
                if (context != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(display, context)
                if (surface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, surface)
                if (display != EGL14.EGL_NO_DISPLAY) EGL14.eglTerminate(display)
            }
        }

        private fun compileComputeProgram(name: String, source: String): Int {
            val shader = GL.glCreateShader(GL.GL_COMPUTE_SHADER)
            check(shader != 0) { "glCreateShader($name) returned 0" }
            try {
                GL.glShaderSource(shader, source)
                GL.glCompileShader(shader)
                val status = IntArray(1)
                GL.glGetShaderiv(shader, GL.GL_COMPILE_STATUS, status, 0)
                check(status[0] != 0) { "Shader $name compile error: ${GL.glGetShaderInfoLog(shader)}" }
                val prog = GL.glCreateProgram()
                check(prog != 0) { "glCreateProgram($name) returned 0" }
                GL.glAttachShader(prog, shader)
                GL.glLinkProgram(prog)
                GL.glGetProgramiv(prog, GL.GL_LINK_STATUS, status, 0)
                if (status[0] == 0) {
                    val log = GL.glGetProgramInfoLog(prog)
                    GL.glDeleteProgram(prog)
                    error("Program $name link error: $log")
                }
                return prog
            } finally {
                GL.glDeleteShader(shader)
            }
        }

        private fun genLinearTexture(): Int {
            val ids = IntArray(1)
            GL.glGenTextures(1, ids, 0)
            val tex = ids[0]
            GL.glBindTexture(GL.GL_TEXTURE_2D, tex)
            GL.glTexParameteri(GL.GL_TEXTURE_2D, GL.GL_TEXTURE_MIN_FILTER, GL.GL_LINEAR)
            GL.glTexParameteri(GL.GL_TEXTURE_2D, GL.GL_TEXTURE_MAG_FILTER, GL.GL_LINEAR)
            GL.glTexParameteri(GL.GL_TEXTURE_2D, GL.GL_TEXTURE_WRAP_S, GL.GL_CLAMP_TO_EDGE)
            GL.glTexParameteri(GL.GL_TEXTURE_2D, GL.GL_TEXTURE_WRAP_T, GL.GL_CLAMP_TO_EDGE)
            return tex
        }

        private fun uploadRgba8Mask(w: Int, h: Int, bytes: ByteArray): Int {
            val tex = genLinearTexture()
            GL.glTexStorage2D(GL.GL_TEXTURE_2D, 1, GL.GL_RGBA8, w, h)
            val buf = ByteBuffer.allocateDirect(bytes.size).apply {
                put(bytes)
                flip()
            }
            GL.glPixelStorei(GL.GL_UNPACK_ALIGNMENT, 1)
            GL.glTexSubImage2D(GL.GL_TEXTURE_2D, 0, 0, 0, w, h, GL.GL_RGBA, GL.GL_UNSIGNED_BYTE, buf)
            checkGl("uploadRgba8Mask")
            return tex
        }

        private fun bindSampler(program: Int, name: String, unit: Int, tex: Int) {
            GL.glActiveTexture(GL.GL_TEXTURE0 + unit)
            GL.glBindTexture(GL.GL_TEXTURE_2D, tex)
            GL.glUniform1i(GL.glGetUniformLocation(program, name), unit)
        }

        private fun genBuffer(): Int {
            val ids = IntArray(1)
            GL.glGenBuffers(1, ids, 0)
            return ids[0]
        }

        private fun createSsbo(data: ByteBuffer): Int {
            val id = genBuffer()
            GL.glBindBuffer(GL.GL_SHADER_STORAGE_BUFFER, id)
            GL.glBufferData(GL.GL_SHADER_STORAGE_BUFFER, data.remaining(), data, GL.GL_STATIC_DRAW)
            checkGl("createSsbo")
            return id
        }

        private fun checkGl(op: String) {
            val err = GL.glGetError()
            if (err == GL.GL_OUT_OF_MEMORY) {
                throw OutOfMemoryError("GL_OUT_OF_MEMORY at $op")
            }
            check(err == GL.GL_NO_ERROR) { "OpenGL error 0x${err.toString(16)} at $op" }
        }

        private fun packSpots(spots: List<BlemishSpotGpu>): ByteBuffer {
            val count = max(1, spots.size)
            val buf = ByteBuffer.allocateDirect(count * 16).order(ByteOrder.nativeOrder())
            if (spots.isEmpty()) {
                buf.putFloat(0f).putFloat(0f).putFloat(0f).putFloat(1f)
            } else {
                for (sp in spots) {
                    buf.putFloat(sp.centerX).putFloat(sp.centerY).putFloat(sp.radius).putFloat(sp.aspect)
                }
            }
            buf.flip()
            return buf
        }

        private fun packWarps(warps: List<WarpPointGpu>): ByteBuffer {
            val count = max(1, warps.size)
            val buf = ByteBuffer.allocateDirect(count * 32).order(ByteOrder.nativeOrder())
            if (warps.isEmpty()) {
                repeat(8) { buf.putFloat(0f) }
            } else {
                for (pt in warps) {
                    buf.putFloat(pt.anchorX).putFloat(pt.anchorY)
                        .putFloat(pt.deltaX).putFloat(pt.deltaY)
                        .putFloat(pt.radius).putFloat(pt.aspect)
                        .putInt(pt.kind).putFloat(pt.pad)
                }
            }
            buf.flip()
            return buf
        }

        private fun packBones(bones: List<BodyBoneGpu>): ByteBuffer {
            val count = max(1, bones.size)
            val buf = ByteBuffer.allocateDirect(count * 32).order(ByteOrder.nativeOrder())
            if (bones.isEmpty()) {
                repeat(8) { buf.putFloat(0f) }
            } else {
                for (b in bones) {
                    buf.putFloat(b.p0X).putFloat(b.p0Y)
                        .putFloat(b.p1X).putFloat(b.p1Y)
                        .putFloat(b.radius).putFloat(b.strength)
                        .putFloat(b.aspect).putInt(b.kind)
                }
            }
            buf.flip()
            return buf
        }

        private fun packLegBands(legBands: List<LegBandGpu>): ByteBuffer {
            val count = max(1, legBands.size)
            val buf = ByteBuffer.allocateDirect(count * 16).order(ByteOrder.nativeOrder())
            if (legBands.isEmpty()) {
                repeat(4) { buf.putFloat(0f) }
            } else {
                for (lb in legBands) {
                    buf.putFloat(lb.hipY).putFloat(lb.ankleY).putFloat(lb.strength).putFloat(lb.pad)
                }
            }
            buf.flip()
            return buf
        }
    }

    // ========================================================================
    // Safe CPU Fallback (when EGL / GLES 3.1 Compute unavailable)
    // ========================================================================

    private fun runCpuFallbackTiled(
        input: ExperimentalLinearFrame,
        dst: ExperimentalLinearFrame,
        tileHeight: Int,
        masks: PackedPortraitMasks,
        config: PortraitConfig,
        filterRadiusPx: Float,
        refSkinChroma: RefSkinChroma,
        blemishSpots: List<BlemishSpotGpu>,
        faceWarps: List<WarpPointGpu>,
        bodyBones: List<BodyBoneGpu>,
        legBands: List<LegBandGpu>,
        useBlemishPass: Boolean,
        useSkinPass: Boolean,
        useFaceWarp: Boolean,
        useBodyWarp: Boolean,
        cancelled: () -> Boolean,
    ) {
        val w = input.width
        val h = input.height
        val tmp = FloatArray(3)
        val row = FloatArray(w * 3)
        val mw = masks.width
        val mh = masks.height
        val p00 = FloatArray(input.channels)
        val p10 = FloatArray(input.channels)
        val p01 = FloatArray(input.channels)
        val p11 = FloatArray(input.channels)

        fun luma709(r: Float, g: Float, b: Float): Float = 0.2126f * r + 0.7152f * g + 0.0722f * b

        fun skinChromaWeight(r: Float, g: Float, b: Float): Float {
            val cr = r.coerceIn(0f, 1f)
            val cg = g.coerceIn(0f, 1f)
            val cb0 = b.coerceIn(0f, 1f)
            val y = 0.2990f * cr + 0.5870f * cg + 0.1140f * cb0
            val cb = -0.1687f * cr - 0.3313f * cg + 0.5000f * cb0 + 0.5f
            val crr = 0.5000f * cr - 0.4187f * cg - 0.0813f * cb0 + 0.5f
            val wY = smoothstep(0.025f, 0.11f, y) * (1f - smoothstep(0.99f, 1.08f, y))
            val wCb = smoothstep(0.30f, 0.37f, cb) * (1f - smoothstep(0.52f, 0.58f, cb))
            val wCr = smoothstep(0.49f, 0.535f, crr) * (1f - smoothstep(0.73f, 0.80f, crr))
            val specRelax = smoothstep(0.72f, 0.92f, y)
            val warmBias = smoothstep(-0.05f, 0.025f, cr - cb0) * (1f - specRelax) + specRelax
            return (wY * wCb * wCr * warmBias).coerceIn(0f, 1f)
        }

        fun sampleMaskChannel(rgba: ByteArray, ch: Int, nx: Float, ny: Float): Float {
            val x = (nx * mw - 0.5f).coerceIn(0f, (mw - 1).toFloat())
            val y = (ny * mh - 0.5f).coerceIn(0f, (mh - 1).toFloat())
            val x0 = floor(x).toInt()
            val y0 = floor(y).toInt()
            val x1 = min(mw - 1, x0 + 1)
            val y1 = min(mh - 1, y0 + 1)
            val fx = x - x0
            val fy = y - y0
            val c00 = (rgba[(y0 * mw + x0) * 4 + ch].toInt() and 0xFF) / 255f
            val c10 = (rgba[(y0 * mw + x1) * 4 + ch].toInt() and 0xFF) / 255f
            val c01 = (rgba[(y1 * mw + x0) * 4 + ch].toInt() and 0xFF) / 255f
            val c11 = (rgba[(y1 * mw + x1) * 4 + ch].toInt() and 0xFF) / 255f
            return (c00 + (c10 - c00) * fx) * (1f - fy) + (c01 + (c11 - c01) * fx) * fy
        }

        fun sampleSrcBilinear(nx: Float, ny: Float, out: FloatArray) {
            val sx = (nx * w - 0.5f).coerceIn(0f, (w - 1).toFloat())
            val sy = (ny * h - 0.5f).coerceIn(0f, (h - 1).toFloat())
            val x0 = floor(sx).toInt()
            val y0 = floor(sy).toInt()
            val x1 = min(w - 1, x0 + 1)
            val y1 = min(h - 1, y0 + 1)
            val fx = sx - x0
            val fy = sy - y0
            input.getPixel(x0, y0, p00)
            input.getPixel(x1, y0, p10)
            input.getPixel(x0, y1, p01)
            input.getPixel(x1, y1, p11)
            for (c in 0..2) {
                val ci = min(c, input.channels - 1)
                val t = p00[ci] + (p10[ci] - p00[ci]) * fx
                val b = p01[ci] + (p11[ci] - p01[ci]) * fx
                out[c] = (t + (b - t) * fy).coerceIn(0f, 1f)
            }
        }

        val ringPt = FloatArray(3)
        val texelX = 1f / w.toFloat()
        val texelY = 1f / h.toFloat()
        val rad = max(1.5f, filterRadiusPx)

        var tileTop = 0
        while (tileTop < h) {
            val tileEnd = min(h, tileTop + tileHeight)
            for (y in tileTop until tileEnd) {
                checkCancelled(cancelled)
                val ny = (y + 0.5f) / h.toFloat()
                for (x in 0 until w) {
                    val nx = (x + 0.5f) / w.toFloat()

                    // Inverse body + face warp coordinates (Pass 4 then Pass 3)
                    var u = nx
                    var v = ny
                    if (useBodyWarp) {
                        if (legBands.isNotEmpty()) {
                            val band = legBands[0]
                            val span = band.ankleY - band.hipY
                            if (band.strength > 0.001f && span > 0.05f && v > band.hipY && v < band.ankleY) {
                                val t = (v - band.hipY) / span
                                val bell = sin(t * Math.PI.toFloat())
                                v = (v - span * 0.14f * band.strength * bell * bell * (1f - 0.35f * t)).coerceIn(0f, 1f)
                            }
                        }
                        val pMask = sampleMaskChannel(masks.maskC, 1, u, v)
                        if (pMask > 0.02f && bodyBones.isNotEmpty()) {
                            val maskGate = smoothstep(0.02f, 0.28f, pMask)
                            var offX = 0f
                            var offY = 0f
                            for (b in bodyBones) {
                                if (b.kind == 0) {
                                    val abX = b.p1X - b.p0X
                                    val abY = b.p1Y - b.p0Y
                                    val len2 = abX * b.aspect * abX * b.aspect + abY * abY
                                    if (len2 < 1e-6f || b.radius <= 1e-5f) continue
                                    val apX = u - b.p0X
                                    val apY = v - b.p0Y
                                    val proj = (apX * b.aspect * abX * b.aspect + apY * abY) / len2
                                    if (proj < -0.15f || proj > 1.15f) continue
                                    val cp = proj.coerceIn(0f, 1f)
                                    val perpX = u - (b.p0X + abX * cp)
                                    val perpY = v - (b.p0Y + abY * cp)
                                    val dist = sqrt(perpX * b.aspect * perpX * b.aspect + perpY * perpY)
                                    if (dist < b.radius && dist > 1e-5f) {
                                        val endFade = smoothstep(-0.15f, 0.18f, proj) * (1f - smoothstep(0.82f, 1.15f, proj))
                                        val radial = sin((dist / b.radius) * Math.PI.toFloat())
                                        val push = b.strength * radial * radial * endFade * maskGate
                                        offX += perpX * push
                                        offY += perpY * push
                                    }
                                } else {
                                    val dx = u - b.p0X
                                    val dy = v - b.p0Y
                                    val dist = sqrt(dx * b.aspect * dx * b.aspect + dy * dy)
                                    if (dist < b.radius && b.radius > 1e-5f) {
                                        val c = cos((dist / b.radius) * 1.5707963f)
                                        val wt = c * c * maskGate
                                        val ancX = b.p0X + (b.p1X - b.p0X) * 0.25f
                                        val ancY = b.p0Y + (b.p1Y - b.p0Y) * 0.25f
                                        offX += (u - ancX) * (b.strength * wt)
                                        offY += (v - ancY) * (b.strength * wt)
                                    }
                                }
                            }
                            u = (u + offX).coerceIn(0f, 1f)
                            v = (v + offY).coerceIn(0f, 1f)
                        }
                    }

                    if (useFaceWarp) {
                        val guard = sampleMaskChannel(masks.maskB, 2, u, v)
                        var offX = 0f
                        var offY = 0f
                        for (pt in faceWarps) {
                            val dx = u - pt.anchorX
                            val dy = v - pt.anchorY
                            val dist = sqrt(dx * pt.aspect * dx * pt.aspect + dy * dy)
                            if (dist < pt.radius && pt.radius > 1e-5f) {
                                val c = cos((dist / pt.radius) * 1.5707963f)
                                val wt = c * c
                                if (pt.kind == 0) {
                                    if (guard > 0.001f) {
                                        offX -= pt.deltaX * wt * guard
                                        offY -= pt.deltaY * wt * guard
                                    }
                                } else {
                                    offX -= dx * (pt.deltaX * wt)
                                    offY -= dy * (pt.deltaX * wt)
                                }
                            }
                        }
                        u = (u + offX).coerceIn(0f, 1f)
                        v = (v + offY).coerceIn(0f, 1f)
                    }

                    sampleSrcBilinear(u, v, tmp)
                    val origR = tmp[0]
                    val origG = tmp[1]
                    val origB = tmp[2]
                    var r = origR
                    var g = origG
                    var b = origB

                    // Pass 1: Auto Blemish + Manual Spots
                    if (useBlemishPass) {
                        val skinMask = sampleMaskChannel(masks.maskA, 0, u, v)
                        val wrinkleMask = sampleMaskChannel(masks.maskC, 0, u, v)
                        val doAuto = skinMask > 0.002f && (config.acneF > 0.001f || config.frecklesF > 0.001f || config.deShineF > 0.001f)
                        val doWrinkle = wrinkleMask > 0.002f && config.wrinklesF > 0.001f
                        if (doAuto || doWrinkle) {
                            val skinW = skinChromaWeight(origR, origG, origB)
                            val effSkin = skinMask * (0.25f + 0.75f * skinW)
                            val bRad = max(2.2f, rad * 1.45f)
                            var bgR = 0f
                            var bgG = 0f
                            var bgB = 0f
                            var bgW = 0f
                            for (k in 0 until 8) {
                                val ang = k * (6.2831853f / 8f) + 0.25f
                                val su = (u + cos(ang) * bRad * texelX).coerceIn(0f, 1f)
                                val sv = (v + sin(ang) * bRad * texelY).coerceIn(0f, 1f)
                                sampleSrcBilinear(su, sv, ringPt)
                                val sw = 0.15f + 0.85f * skinChromaWeight(ringPt[0], ringPt[1], ringPt[2])
                                bgR += ringPt[0] * sw
                                bgG += ringPt[1] * sw
                                bgB += ringPt[2] * sw
                                bgW += sw
                            }
                            if (bgW > 1e-4f) {
                                bgR /= bgW; bgG /= bgW; bgB /= bgW
                            } else {
                                bgR = origR; bgG = origG; bgB = origB
                            }
                            val bgY = luma709(bgR, bgG, bgB)
                            val origY = luma709(origR, origG, origB)
                            if (config.acneF > 0.001f && effSkin > 0.002f) {
                                val redExcess = max(0f, (origR - origG) - (bgR - bgG))
                                val darkDef = max(0f, bgY - origY)
                                val acneScore = smoothstep(0.012f, 0.075f, redExcess + darkDef * 0.55f) *
                                    smoothstep(0.006f, 0.032f, redExcess)
                                val amt = (acneScore * config.acneF * effSkin).coerceIn(0f, 0.96f)
                                if (amt > 0.001f) {
                                    r += (bgR - r) * amt
                                    g += (bgG - g) * amt
                                    b += (bgB - b) * amt
                                }
                            }
                            if (doWrinkle) {
                                val groove = max(0f, bgY - luma709(r, g, b))
                                val amt = (smoothstep(0.008f, 0.065f, groove) * config.wrinklesF * wrinkleMask).coerceIn(0f, 0.88f) * 0.78f
                                if (amt > 0.001f) {
                                    r += (bgR - r) * amt
                                    g += (bgG - g) * amt
                                    b += (bgB - b) * amt
                                }
                            }
                        }

                        for (sp in blemishSpots) {
                            val dx = u - sp.centerX
                            val dy = (v - sp.centerY) / max(0.25f, sp.aspect)
                            val dist = sqrt(dx * dx + dy * dy)
                            if (dist < sp.radius && sp.radius > 1e-4f) {
                                val feather = 1f - smoothstep(0.35f, 1f, dist / sp.radius)
                                var accR = 0f
                                var accG = 0f
                                var accB = 0f
                                for (k in 0 until 8) {
                                    val a = k * (6.2831853f / 8f)
                                    val sx = (sp.centerX + cos(a) * sp.radius * 1.55f).coerceIn(0f, 1f)
                                    val sy = (sp.centerY + sin(a) * sp.radius * 1.55f * sp.aspect).coerceIn(0f, 1f)
                                    sampleSrcBilinear(sx, sy, ringPt)
                                    accR += ringPt[0]
                                    accG += ringPt[1]
                                    accB += ringPt[2]
                                }
                                r += (accR / 8f - r) * feather
                                g += (accG / 8f - g) * feather
                                b += (accB / 8f - b) * feather
                            }
                        }
                    }

                    // Pass 2: Smooth + Skin Tone / Even / Rosy + Eye / Teeth / Lip
                    if (useSkinPass) {
                        val skinMask = sampleMaskChannel(masks.maskA, 0, u, v)
                        val darkMask = sampleMaskChannel(masks.maskA, 1, u, v)
                        val smileMask = sampleMaskChannel(masks.maskA, 2, u, v)
                        val irisMask = sampleMaskChannel(masks.maskA, 3, u, v)
                        val teethMask = sampleMaskChannel(masks.maskB, 0, u, v)
                        val scleraMask = sampleMaskChannel(masks.maskB, 1, u, v)
                        val lipMask = sampleMaskChannel(masks.maskB, 3, u, v)
                        val anyMask = max(max(skinMask, max(darkMask, smileMask)), max(max(irisMask, lipMask), max(teethMask, scleraMask)))

                        if (anyMask > 0.001f) {
                            val skinW = skinChromaWeight(r, g, b)
                            val effSkin = skinMask * skinW
                            if (effSkin * config.smoothF > 0.001f || effSkin * config.skinEvenF > 0.001f ||
                                darkMask * config.darkCirclesF > 0.001f || smileMask * config.smileLinesF > 0.001f
                            ) {
                                val invSpace = 1f / (2f * rad * rad * 0.32f)
                                val invColor = 1f / (2f * 0.13f * 0.13f)
                                var accR = r
                                var accG = g
                                var accB = b
                                var wSum = 1f
                                for (i in 1..8) {
                                    val rNorm = sqrt(i / 8f)
                                    val ang = i * 2.39996323f
                                    val dxPx = cos(ang) * rNorm * rad
                                    val dyPx = sin(ang) * rNorm * rad
                                    sampleSrcBilinear((u + dxPx * texelX).coerceIn(0f, 1f), (v + dyPx * texelY).coerceIn(0f, 1f), ringPt)
                                    val dr = ringPt[0] - r
                                    val dg = ringPt[1] - g
                                    val db = ringPt[2] - b
                                    val wt = exp(-(dxPx * dxPx + dyPx * dyPx) * invSpace - (dr * dr + dg * dg + db * db) * invColor)
                                    accR += ringPt[0] * wt
                                    accG += ringPt[1] * wt
                                    accB += ringPt[2] * wt
                                    wSum += wt
                                }
                                val lowR = accR / wSum
                                val lowG = accG / wSum
                                val lowB = accB / wSum
                                if (effSkin * config.smoothF > 0.001f) {
                                    val amt = (effSkin * config.smoothF).coerceIn(0f, 1f)
                                    val texKeep = if (config.smoothMode == PortraitSmoothMode.NEUTRAL_GRAY) {
                                        0.62f + 0.38f * config.textureF
                                    } else {
                                        config.textureF
                                    }
                                    val recR = (lowR + (r - lowR) * texKeep).coerceIn(0f, 1f)
                                    val recG = (lowG + (g - lowG) * texKeep).coerceIn(0f, 1f)
                                    val recB = (lowB + (b - lowB) * texKeep).coerceIn(0f, 1f)
                                    r += (recR - r) * amt
                                    g += (recG - g) * amt
                                    b += (recB - b) * amt
                                }
                            }

                            val luma = luma709(r, g, b)
                            if (effSkin > 0.001f && kotlin.math.abs(config.skinToneF) > 0.001f) {
                                val amt = effSkin * config.skinToneF
                                val curve = luma * (1f - luma) * 4f
                                val delta = amt * 0.16f * (0.35f + 0.65f * curve)
                                r = (r + delta * if (amt > 0f) 1.03f else 0.98f).coerceIn(0f, 1f)
                                g = (g + delta * if (amt > 0f) 1.00f else 0.99f).coerceIn(0f, 1f)
                                b = (b + delta * if (amt > 0f) 0.97f else 1.01f).coerceIn(0f, 1f)
                            }
                            if (effSkin > 0.001f && config.skinRosyF > 0.001f) {
                                val amt = effSkin * config.skinRosyF
                                r = (r + 0.058f * amt).coerceIn(0f, 1f)
                                g = (g - 0.012f * amt).coerceIn(0f, 1f)
                                b = (b + 0.008f * amt).coerceIn(0f, 1f)
                            }
                            if (effSkin > 0.001f && config.skinEvenF > 0.001f && refSkinChroma.valid > 0.5f) {
                                val amt = effSkin * config.skinEvenF * 0.58f
                                val refY = max(0.05f, luma709(refSkinChroma.r, refSkinChroma.g, refSkinChroma.b))
                                val curY = max(0.05f, luma709(r, g, b))
                                r += ((refSkinChroma.r / refY * curY).coerceIn(0f, 1f) - r) * amt
                                g += ((refSkinChroma.g / refY * curY).coerceIn(0f, 1f) - g) * amt
                                b += ((refSkinChroma.b / refY * curY).coerceIn(0f, 1f) - b) * amt
                            }
                            if (teethMask > 0.001f && config.teethWhitenF > 0.001f) {
                                val yT = luma709(r, g, b)
                                val toothW = smoothstep(0.22f, 0.48f, yT)
                                val notRedLip = 1f - smoothstep(0.14f, 0.32f, r - g)
                                val yellowCast = ((r + g) * 0.5f - b).coerceIn(0f, 0.5f)
                                val amt = teethMask * toothW * notRedLip * config.teethWhitenF
                                if (amt > 0.001f) {
                                    val newB = min(1f, b + yellowCast * 0.72f * amt)
                                    val yNew = luma709(r, g, newB)
                                    val lift = 0.085f * amt * (1f - yNew)
                                    r += ((r + lift).coerceIn(0f, 1f) - r) * amt
                                    g += ((g + lift).coerceIn(0f, 1f) - g) * amt
                                    b += ((newB + lift).coerceIn(0f, 1f) - b) * amt
                                }
                            }
                            if (lipMask > 0.001f && config.lipTintF > 0.001f) {
                                val yL = luma709(r, g, b)
                                val eff = lipMask * config.lipTintF * (1f - smoothstep(0.72f, 0.94f, yL)) * smoothstep(0.06f, 0.22f, yL)
                                if (eff > 0.001f) {
                                    r = (r + (min(1f, r * 1.12f + 0.055f) - r) * eff * 0.62f).coerceIn(0f, 1f)
                                    g = (g + (g * 0.91f - g) * eff * 0.62f).coerceIn(0f, 1f)
                                    b = (b + (b * 0.93f + 0.012f - b) * eff * 0.62f).coerceIn(0f, 1f)
                                }
                            }
                            if ((irisMask > 0.001f || scleraMask > 0.001f) && config.eyeBrightenF > 0.001f) {
                                val amt = max(irisMask, scleraMask * 0.55f) * config.eyeBrightenF
                                val lift = 0.08f * amt * (1f - luma709(r, g, b))
                                r = (r + lift).coerceIn(0f, 1f)
                                g = (g + lift).coerceIn(0f, 1f)
                                b = (b + lift).coerceIn(0f, 1f)
                            }
                        }
                    }

                    val o = x * 3
                    row[o] = r.coerceIn(0f, 1f)
                    row[o + 1] = g.coerceIn(0f, 1f)
                    row[o + 2] = b.coerceIn(0f, 1f)
                }
                dst.writeRow(y, row)
            }
            tileTop += tileHeight
        }
    }

    private fun smoothstep(edge0: Float, edge1: Float, x: Float): Float {
        val t = ((x - edge0) / (edge1 - edge0)).coerceIn(0f, 1f)
        return t * t * (3f - 2f * t)
    }

    // ========================================================================
    // Bitmap <-> ExperimentalLinearFrame Off-Heap Conversion
    // ========================================================================

    internal fun bitmapToLinearFrame(bitmap: Bitmap, cacheDir: File? = null): ExperimentalLinearFrame {
        val w = bitmap.width
        val h = bitmap.height
        val frame = ExperimentalLinearFrame(w, h, channels = 3, cacheDir = cacheDir)
        val argbRow = IntArray(w)
        val floatRow = FloatArray(w * 3)
        val inv255 = 1.0f / 255.0f
        for (y in 0 until h) {
            bitmap.getPixels(argbRow, 0, w, 0, y, w, 1)
            for (x in 0 until w) {
                val px = argbRow[x]
                val o = x * 3
                floatRow[o] = ((px ushr 16) and 0xFF) * inv255
                floatRow[o + 1] = ((px ushr 8) and 0xFF) * inv255
                floatRow[o + 2] = (px and 0xFF) * inv255
            }
            frame.writeRow(y, floatRow)
        }
        return frame
    }

    internal fun linearFrameToBitmap(frame: ExperimentalLinearFrame): Bitmap {
        val w = frame.width
        val h = frame.height
        val ch = frame.channels
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val argbRow = IntArray(w)
        val floatRow = FloatArray(w * ch)
        for (y in 0 until h) {
            frame.readRow(y, floatRow)
            for (x in 0 until w) {
                val o = x * ch
                val r = (floatRow[o].coerceIn(0f, 1f) * 255f).roundToInt()
                val g = (if (ch > 1) floatRow[o + 1] else floatRow[o]).coerceIn(0f, 1f).let { (it * 255f).roundToInt() }
                val b = (if (ch > 2) floatRow[o + 2] else floatRow[o]).coerceIn(0f, 1f).let { (it * 255f).roundToInt() }
                argbRow[x] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
            }
            out.setPixels(argbRow, 0, w, 0, y, w, 1)
        }
        return out
    }

    private fun checkCancelled(cancelled: () -> Boolean) {
        if (Thread.currentThread().isInterrupted || cancelled()) {
            throw CancellationException("已取消人像渲染")
        }
    }
}
