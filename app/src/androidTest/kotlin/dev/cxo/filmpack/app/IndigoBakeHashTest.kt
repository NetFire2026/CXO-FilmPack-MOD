package dev.cxo.filmpack.app

import android.test.InstrumentationTestCase
import android.util.Log
import dev.cxo.filmpack.core.DngRenderingProfile
import dev.cxo.filmpack.core.RawHsvGridBaker
import dev.cxo.filmpack.core.RawNegativeProviderCatalog
import dev.cxo.filmpack.core.RawSensorToWorking
import java.io.File

/**
 * ART-vs-JVM bake determinism probe for the Indigo film overexposure report.
 * Bakes the exact Portra 400 provider the offline JVM probe uses and logs the
 * grid fingerprint plus spot values, so the desktop JVM probe output can be
 * compared bit-for-bit against ART on the device.
 */
@Suppress("DEPRECATION")
class IndigoBakeHashTest : InstrumentationTestCase() {

    fun testBakeFingerprintMatchesDesktopProbe() {
        val context = instrumentation.targetContext
        val filmId = "ColorModeArgentiqueKodakPortra400"
        val temperature = 4590.1055f
        val provider = listOf("raw-negative-providers", "raw-static-providers", "raw-special-providers")
            .firstNotNullOfOrNull { dir ->
                context.assets.open("$dir/catalog.cxornp").use {
                    RawNegativeProviderCatalog.read(it).film(filmId)
                }
            } ?: throw AssertionError("provider missing")
        fun readCurve(name: String): FloatArray =
            context.assets.open("raw-films/curves/$name").use(RawNegativeProviderCatalog::readQ15Curve)

        val extra = DngRenderingProfile.filmExtraMatrix()
        val bake = provider.bake(temperature, 0f, extra, ::readCurve)
        val grid = bake.repairedGrid
        val post = bake.forwardCurves[0]

        var hash = 1469598103934665603L
        var minV = Float.POSITIVE_INFINITY
        var maxV = Float.NEGATIVE_INFINITY
        for (v in grid) {
            hash = (hash xor java.lang.Float.floatToIntBits(v).toLong()) * 1099511628211L
            if (v < minV) minV = v
            if (v > maxV) maxV = v
        }
        val postHash = java.lang.Float.floatToIntBits(post[16384]).toLong()
        val spot = StringBuilder()
        for (i in intArrayOf(0, 3, 9000 * 3, 9100 * 3 + 1, GRID_LAST - 2)) {
            spot.append(" g$i=").append(grid[i])
        }
        Log.i(TAG, "BAKE_FILM id=$filmId gridHash=${hash.toString(16)} gridMin=$minV gridMax=$maxV " +
            "postMid=$postHash postMidF=${post[16384]} renderingEv=${bake.parameters.renderingEv}")
        Log.i(TAG, "BAKE_SPOTS$spot")

        // Full grid dump for element-wise diff against the desktop JVM probe.
        val dir = File(context.getExternalFilesDir(null), "bake-probe").apply { mkdirs() }
        java.io.DataOutputStream(File(dir, "grid-art.f32").outputStream().buffered()).use { out ->
            for (v in grid) out.writeFloat(v)
            for (v in post) out.writeFloat(v)
        }
        Log.i(TAG, "GRID_DUMP=${File(dir, "grid-art.f32").absolutePath}")

        // Render the exact same 3 input rows the JVM probe renders, using the
        // Kotlin reference (abMode forced via adb setprop), and dump the output
        // for bit-level comparison against the desktop probe.
        val kotlinRenderer = dev.cxo.filmpack.core.RawHsvFilmRenderer(
            grid, post, allowNegativeMultipliers = true, channelPostCurves = null,
            runtimeBw = false, colorStage = null,
        )
        val inBytes = File(dir, "rows-in.bin")
        if (inBytes.isFile) {
            val bytes = inBytes.readBytes()
            val pixels = ShortArray(bytes.size / 2) { i ->
                ((bytes[i * 2].toInt() and 0xFF) or ((bytes[i * 2 + 1].toInt() and 0xFF) shl 8)).toShort()
            }
            val sensor = dev.cxo.filmpack.core.RawSensorToWorking(
                DngRenderingProfile.sensorToWorking(), 0f, 0f)
            val working = pixels.copyOf()
            sensor.renderQ15(working, working)
            val filmOut = ShortArray(pixels.size)
            kotlinRenderer.renderQ15(working, filmOut, 100)
            java.io.DataOutputStream(File(dir, "rows-out.bin").outputStream().buffered()).use { out ->
                for (v in filmOut) out.writeShort(v.toInt() and 0xFFFF)
            }
            Log.i(TAG, "ROWS_OUT pixels=${pixels.size / 3}")
        }

        // Also fingerprint the sensor stage on a fixed ramp: catches ART-vs-JVM
        // differences inside RawSensorToWorking itself.
        val ramp = ShortArray(129 * 3) { i -> ((i / 3) / 128f * 32767f).toInt().toShort() }
        val sensor = RawSensorToWorking(DngRenderingProfile.sensorToWorking(), 0f, 0f)
        val out = ShortArray(ramp.size)
        sensor.renderQ15(ramp, out)
        var sensorHash = 1469598103934665603L
        for (v in out) {
            sensorHash = (sensorHash xor v.toLong()) * 1099511628211L
        }
        Log.i(TAG, "SENSOR_HASH=${sensorHash.toString(16)} at48=${out[48 * 3]} at96=${out[96 * 3]} at112=${out[112 * 3]}")
    }

    companion object {
        private const val TAG = "CXOBakeProbe"
        private const val GRID_LAST = 17 * 91 * 12 * 3
    }
}
