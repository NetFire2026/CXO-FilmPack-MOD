package dev.cxo.filmpack.app

import android.test.InstrumentationTestCase
import android.util.Log
import dev.cxo.filmpack.core.FixedSrgbEntryLut
import dev.cxo.filmpack.core.FixedSrgbEntryLutIO
import kotlin.random.Random

/** Device throughput for the two small native kernels touched in batch 1:
 *  the 65^3 entry sampler (cxo_entry) and the float->ARGB packer (cxo_pack). */
@Suppress("DEPRECATION")
class NativeEntryPackPerfTest : InstrumentationTestCase() {
    fun testEntryAndPackThroughputAB() {
        assertTrue("native entry kernel must load on ARM64", NativeEntryTransform.isSupported)
        assertTrue("native pack kernel must load on ARM64", NativeArgbPacker.supported)
        val context = instrumentation.targetContext
        val entry = context.assets.open("films/srgb-entry-pix65.cxoentry")
            .buffered().use(FixedSrgbEntryLutIO::read)
        val nativeEntry = requireNotNull(NativeEntryTransform.create(entry.copyGrid()))

        val random = Random(20261217)
        // Entry: 512-wide rows, 256 rows, repeated 4x -> 0.524 MP per timed block.
        val width = 512
        val pixels = width * 256
        val repeats = 4
        val source = ShortArray(pixels * 3) { random.nextInt(65536).toShort() }
        val entryNative = FloatArray(source.size)
        val entryKotlin = FloatArray(source.size)
        entry.renderRgb16ExactSampling0(source, entryKotlin, width)
        nativeEntry.render(source, entryNative, width)
        for (i in entryKotlin.indices) {
            assertEquals("entry bit $i", entryKotlin[i].toRawBits(), entryNative[i].toRawBits())
        }
        fun timed(block: () -> Unit): Long {
            val start = System.nanoTime()
            repeat(repeats) { block() }
            return System.nanoTime() - start
        }
        val entryNative1 = timed { nativeEntry.render(source, entryNative, width) }
        val entryKotlin1 = timed { entry.renderRgb16ExactSampling0(source, entryKotlin, width) }
        val entryNative2 = timed { nativeEntry.render(source, entryNative, width) }
        val entryKotlin2 = timed { entry.renderRgb16ExactSampling0(source, entryKotlin, width) }
        val entryMp = repeats * pixels / 1_000_000.0
        Log.i("CXOPerf", "entryPerf pixels=$pixels repeats=$repeats megapixels=$entryMp " +
            "nativeMs1=${entryNative1 / 1_000_000} kotlinMs1=${entryKotlin1 / 1_000_000} " +
            "nativeMs2=${entryNative2 / 1_000_000} kotlinMs2=${entryKotlin2 / 1_000_000} " +
            "nativeMsPerMP=${entryNative2 / 1_000_000.0 / entryMp} kotlinMsPerMP=${entryKotlin2 / 1_000_000.0 / entryMp} " +
            "speedup=${entryKotlin2.toDouble() / entryNative2}")

        // Pack: 1024x256 pixels repeated 4x -> 1.048 MP per timed block.
        val packPixels = 1024 * 256
        val floatSource = FloatArray(packPixels * 3) { random.nextFloat() * 1.2f - 0.1f }
        val packedNative = IntArray(packPixels)
        val packedKotlin = IntArray(packPixels)
        NativeArgbPacker.quantize(floatSource, packedNative, packPixels)
        packReference(floatSource, packedKotlin, packPixels)
        for (i in packedKotlin.indices) {
            assertEquals("pack pixel $i", packedKotlin[i], packedNative[i])
        }
        val packRepeat = 4
        val packNative1 = timedRepeat(packRepeat) { NativeArgbPacker.quantize(floatSource, packedNative, packPixels) }
        val packKotlin1 = timedRepeat(packRepeat) { packReference(floatSource, packedKotlin, packPixels) }
        val packNative2 = timedRepeat(packRepeat) { NativeArgbPacker.quantize(floatSource, packedNative, packPixels) }
        val packKotlin2 = timedRepeat(packRepeat) { packReference(floatSource, packedKotlin, packPixels) }
        val packMp = packRepeat * packPixels / 1_000_000.0
        Log.i("CXOPerf", "packPerf pixels=$packPixels repeats=$packRepeat megapixels=$packMp " +
            "nativeMs1=${packNative1 / 1_000_000} kotlinMs1=${packKotlin1 / 1_000_000} " +
            "nativeMs2=${packNative2 / 1_000_000} kotlinMs2=${packKotlin2 / 1_000_000} " +
            "nativeMsPerMP=${packNative2 / 1_000_000.0 / packMp} kotlinMsPerMP=${packKotlin2 / 1_000_000.0 / packMp} " +
            "speedup=${packKotlin2.toDouble() / packNative2}")
    }

    private fun timedRepeat(repeats: Int, block: () -> Unit): Long {
        val start = System.nanoTime()
        repeat(repeats) { block() }
        return System.nanoTime() - start
    }

    private fun packReference(source: FloatArray, destination: IntArray, pixels: Int) {
        for (i in 0 until pixels) {
            val o = i * 3
            var r = source[o]; var g = source[o + 1]; var b = source[o + 2]
            if (!(r > 0f)) r = 0f else if (r > 1f) r = 1f
            if (!(g > 0f)) g = 0f else if (g > 1f) g = 1f
            if (!(b > 0f)) b = 0f else if (b > 1f) b = 1f
            val ri = ((r * 255f) + 0.5f).toInt().coerceIn(0, 255)
            val gi = ((g * 255f) + 0.5f).toInt().coerceIn(0, 255)
            val bi = ((b * 255f) + 0.5f).toInt().coerceIn(0, 255)
            destination[i] = (0xFF shl 24) or (ri shl 16) or (gi shl 8) or bi
        }
    }
}
