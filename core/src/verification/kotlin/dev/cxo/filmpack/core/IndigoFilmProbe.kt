package dev.cxo.filmpack.core

import java.io.File
import java.io.FileInputStream

/**
 * Offline probe for the Indigo -> film-chain overexposure report.
 * Feeds the verify tool's raw linear q15 dump (P6 16-bit BE interleaved,
 * prophoto_linear_q15 domain, the exact bridge cache format) through the same
 * stages prepareDngRows applies for film != null:
 *
 *   adjustment(identity) -> RawSensorToWorking(sensorToWorking(), exposureEv, 0)
 *                        -> bake.renderer(colorStage=null).renderQ15(intensity)
 *                        -> (dngCamera.filmTone omitted in this probe)
 *                        -> FixedWideGamutToSrgb (output CMM)
 *
 * and scans the sensor-stage exposureEv to see which bake level the film
 * chain actually expects. Reference is the strength-0 tail (originalExtraMatrix
 * + RawOriginalTone, camera tone omitted) that the user confirmed correct.
 */
fun main(args: Array<String>) {
    val ppmPath = args[0]
    val localData = File(args[1])
    val temperature = args[2].toFloat()
    val filmId = args.getOrElse(3) { "ColorModeArgentiqueKodakPortra400" }
    val outDir = File(args.getOrElse(4) { "." }).apply { mkdirs() }
    val decimate = args.getOrElse(5) { "4" }.toInt()

    // --- load PPM, decimated -------------------------------------------------
    FileInputStream(ppmPath).use { ins ->
        val tokens = ArrayList<String>(4)
        val token = StringBuilder()
        while (tokens.size < 4) {
            val b = ins.read()
            require(b >= 0) { "unexpected EOF in ppm header" }
            val c = b.toChar()
            when {
                c == '#' -> while (b != '\n'.code && ins.read() >= 0) { /* skip comment */ }
                c == ' ' || c == '\n' || c == '\r' || c == '\t' -> {
                    if (token.isNotEmpty()) { tokens.add(token.toString()); token.clear() }
                }
                else -> token.append(c)
            }
        }
        require(tokens[0] == "P6") { "not a P6 ppm" }
        require(tokens[3] == "32767") { "expected maxval 32767: $tokens" }
        val width = tokens[1].toInt(); val height = tokens[2].toInt()
        val decW = width / decimate; val decH = height / decimate
        val sample = ShortArray(decW * decH * 3)
        val rowBytes = ByteArray(width * 6)
        var at = 0
        for (y in 0 until height) {
            ins.readFullyBytes(rowBytes)
            if (y % decimate != 0) continue
            var sx = 0
            var dx = 0
            while (sx < width) {
                val base = sx * 6
                for (c in 0..2) {
                    sample[at + dx * 3 + c] = (((rowBytes[base + c * 2].toInt() and 0xFF) shl 8) or
                        (rowBytes[base + c * 2 + 1].toInt() and 0xFF)).toShort()
                }
                sx += decimate; dx++
            }
            at += decW * 3
        }
        println("sample ${decW}x${decH} from ${width}x${height} (decimate=$decimate)")
        printStats("input q15", sample)

        // --- provider / bake -------------------------------------------------
        val provider = listOf("raw-negative-providers", "raw-static-providers", "raw-special-providers")
            .firstNotNullOfOrNull { dir ->
                val f = File(localData, "$dir/catalog.cxornp")
                if (f.exists()) RawNegativeProviderCatalog.read(f.inputStream()).film(filmId) else null
            } ?: error("film $filmId not found in any provider catalog")
        println("provider found: curves=${provider.curveNames} requiresColorStage=${provider.requiresAdditionalColorStage} " +
            "runtimeBw=${provider.runtimeBw} renderingEv=${provider.parameters(temperature, 0f).renderingEv}")

        fun readCurve(name: String): FloatArray =
            RawNegativeProviderCatalog.readQ15Curve(File(localData, "raw-films/curves/$name").inputStream())

        val extraMatrix = DngRenderingProfile.filmExtraMatrix()
        val bake = provider.bake(temperature, 0f, extraMatrix, ::readCurve)
        val renderer = bake.renderer(null)

        // Desktop-side fingerprint of the bake, comparable with the device
        // IndigoBakeHashTest (same algorithm, same spot indices).
        run {
            var hash = 1469598103934665603L
            var minV = Float.POSITIVE_INFINITY
            var maxV = Float.NEGATIVE_INFINITY
            for (v in bake.repairedGrid) {
                hash = (hash xor java.lang.Float.floatToIntBits(v).toLong()) * 1099511628211L
                if (v < minV) minV = v
                if (v > maxV) maxV = v
            }
            val spots = StringBuilder()
            val last = 17 * 91 * 12 * 3
            for (i in intArrayOf(0, 3, 9000 * 3, 9100 * 3 + 1, last - 2)) {
                spots.append(" g$i=").append(bake.repairedGrid[i])
            }
            println("BAKE_FILM id=$filmId gridHash=${hash.toString(16)} gridMin=$minV gridMax=$maxV " +
                "postMid=${java.lang.Float.floatToIntBits(bake.forwardCurves[0][16384]).toLong().toString(16)} " +
                "postMidF=${bake.forwardCurves[0][16384]} renderingEv=${bake.parameters.renderingEv}")
            println("BAKE_SPOTS$spots")
            val ramp = ShortArray(129 * 3) { i -> ((i / 3) / 128f * 32767f).toInt().toShort() }
            val sensor = RawSensorToWorking(DngRenderingProfile.sensorToWorking(), 0f, 0f)
            val out = ShortArray(ramp.size)
            sensor.renderQ15(ramp, out)
            var sensorHash = 1469598103934665603L
            for (v in out) sensorHash = (sensorHash xor v.toLong()) * 1099511628211L
            println("SENSOR_HASH=${sensorHash.toString(16)} at48=${out[48 * 3]} at96=${out[96 * 3]} at112=${out[112 * 3]}")
            val dump = File(outDir, "grid-jvm.f32")
            java.io.DataOutputStream(dump.outputStream().buffered()).use { o ->
                for (v in bake.repairedGrid) o.writeFloat(v)
                for (v in bake.forwardCurves[0]) o.writeFloat(v)
            }
            println("GRID_DUMP=${dump.absolutePath}")
            // Same 3-row render the device test performs, for bit-level diff.
            if (sample.size >= decW * 3 * 3) {
                val head = sample.copyOfRange(0, decW * 3 * 3)
                val s2 = RawSensorToWorking(DngRenderingProfile.sensorToWorking(), 0f, 0f)
                s2.renderQ15(head, head)
                val fo = ShortArray(head.size)
                renderer.renderQ15(head, fo, 100)
                java.io.DataOutputStream(File(outDir, "rows-jvm.bin").outputStream().buffered()).use { o ->
                    for (v in fo) o.writeShort(v.toInt() and 0xFFFF)
                }
                println("ROWS_JVM pixels=${head.size / 3}")
            }
        }

        val cmm = FixedWideGamutToSrgb.read(File(localData, "output-cmm/widegamut-to-srgb.lcmsbin").readBytes())

        // --- reference: strength-0 tail (known correct), camera tone omitted --
        val extra0 = DngRenderingProfile.originalExtraMatrix()
        val refA = sample.copyOf()
        for (i in refA.indices step 3) {
            val r = refA[i].toFloat(); val g = refA[i + 1].toFloat(); val b = refA[i + 2].toFloat()
            for (c in 0..2) {
                val v = (r * extra0[c * 3] + 0f) + g * extra0[c * 3 + 1] + b * extra0[c * 3 + 2]
                refA[i + c] = Math.rint(v.coerceIn(0f, 32767f).toDouble()).toInt().toShort()
            }
        }
        val refOut = ShortArray(refA.size)
        RawOriginalTone.renderQ15(refA, refOut)
        printStats("strength0 tail q15 (minus camera tone)", refOut)
        writeSrgbPpm(File(outDir, "probe-strength0.ppm"), refOut, decW, decH, cmm)

        // --- variants over sensor-stage exposureEv ---------------------------
        // evs=-2.5245 = dngBaselineExposure(-1.96) - ProRAW reference(+0.5645):
        // the proposed prepareDngRows fix. evs=0 is the current device behavior.
        // Optional 7th arg overrides the scan list ("0;-0.7;-2.5").
        val evs = args.getOrElse(6) { "" }.takeIf { it.isNotBlank() }
            ?.split(';')?.map { it.toFloat() }
            ?: listOf(-0.4f, -0.7f, -1.0f, -1.5f, -2.0f, -2.5245f)
        val working = ShortArray(sample.size)
        val filmOut = ShortArray(sample.size)
        for (ev in evs) {
            val sensor = RawSensorToWorking(DngRenderingProfile.sensorToWorking(), ev, 0f)
            sensor.renderQ15(sample, working)
            printStats("sensor(evs=$ev)", working)
            renderer.renderQ15(working, filmOut, 100)
            printStats("filmOut(evs=$ev)", filmOut)
            // First-row slice, same scope as the device FILM_FRAME first-call log.
            if (filmOut.size >= decW * 3 * 3) {
                val head = filmOut.copyOfRange(0, decW * 3 * 3)
                printStats("filmOut(evs=$ev) FIRST3ROWS", head)
            }
            writeSrgbPpm(File(outDir, "probe-film-" + ev.toString().replace('.', '_').replace('-', 'm') + ".ppm"),
                filmOut, decW, decH, cmm)
        }

        // --- transfer curve: linear ramp through sensor + renderer -----------
        println()
        println("ramp: linear input -> sensor -> renderer (gray, intensity=100)")
        val rampIn = ShortArray(129 * 3)
        for (i in 0 until 129) {
            val v = (i / 128f * 32767f).toInt().toShort()
            rampIn[i * 3] = v; rampIn[i * 3 + 1] = v; rampIn[i * 3 + 2] = v
        }
        for (ev in evs) {
            val sensor = RawSensorToWorking(DngRenderingProfile.sensorToWorking(), ev, 0f)
            val afterSensor = rampIn.copyOf()
            sensor.renderQ15(afterSensor, afterSensor)
            val afterFilm = afterSensor.copyOf()
            renderer.renderQ15(afterFilm, afterFilm, 100)
            val marks = intArrayOf(8, 24, 48, 80, 112)
            for (m in marks) {
                val x = m / 128f
                println("  evs=%6.2f in=%5.3f sensor=%6.3f film=%6.3f".format(ev, x,
                    afterSensor[m * 3] / 32767f, afterFilm[m * 3] / 32767f))
            }
            println("  ---")
        }
    }
}

private fun FileInputStream.readFullyBytes(buf: ByteArray) {
    var off = 0
    while (off < buf.size) {
        val n = read(buf, off, buf.size - off)
        require(n > 0) { "unexpected EOF" }
        off += n
    }
}

private fun histogramStats(data: ShortArray): DoubleArray {
    val hist = IntArray(32768)
    var clipped = 0
    for (v in data) {
        hist[v.toInt() and 0xFFFF]++
        if ((v.toInt() and 0xFFFF) >= 32000) clipped++
    }
    val total = data.size.toDouble()
    val percentiles = doubleArrayOf(0.01, 0.25, 0.5, 0.75, 0.99)
    val out = DoubleArray(percentiles.size + 3)
    var acc = 0L
    var sum = 0.0
    var pi = 0
    var i = 0
    while (i < hist.size) {
        if (hist[i] > 0) sum += i.toDouble() * hist[i]
        acc += hist[i]
        while (pi < percentiles.size && acc >= percentiles[pi] * total) {
            out[pi] = i / 32767.0
            pi++
        }
        i++
    }
    out[percentiles.size] = sum / total
    out[percentiles.size + 1] = clipped / total
    out[percentiles.size + 2] = hist[32767].toDouble() / total
    return out
}

private fun printStats(label: String, data: ShortArray) {
    val s = histogramStats(data)
    println("%-40s p01=%.3f p25=%.3f p50=%.3f p75=%.3f p99=%.3f mean=%.3f clip>32000=%.4f atMax=%.4f".format(
        label, s[0], s[1], s[2], s[3], s[4], s[5], s[6], s[7]))
}

/** Working q15 -> output CMM (widegamut->sRGB) -> 8-bit PPM. */
private fun writeSrgbPpm(file: File, data: ShortArray, width: Int, height: Int, cmm: FixedWideGamutToSrgb) {
    val floats = FloatArray(data.size) { i -> (data[i].toInt() and 0xFFFF) / 32767f }
    val srgb = FloatArray(data.size)
    cmm.render(floats, srgb)
    java.io.DataOutputStream(file.outputStream().buffered()).use { out ->
        out.writeBytes("P6\n$width $height\n255\n")
        val row = ByteArray(width * 3)
        for (y in 0 until height) {
            val base = y * width * 3
            for (x in 0 until width) for (c in 0..2) {
                row[x * 3 + c] = (srgb[base + x * 3 + c] * 255f + 0.5f).toInt().coerceIn(0, 255).toByte()
            }
            out.write(row)
        }
    }
    println("wrote ${file.name}")
}
