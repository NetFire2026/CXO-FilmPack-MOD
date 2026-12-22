package dev.cxo.filmpack.app

import android.net.Uri
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.test.InstrumentationTestCase
import dev.cxo.filmpack.core.PostProcessSettings
import dev.cxo.filmpack.core.PostProcessTransform
import dev.cxo.filmpack.core.RawCameraNormalization
import org.json.JSONObject
import java.io.File
import kotlin.math.abs

/** Actual-file checks of the decoder carrier and edit-before-clip boundary.
 * This measures available WB-adjusted decoder samples, not full sensor recovery. */
@Suppress("DEPRECATION")
class RawHighlightHeadroomTest : InstrumentationTestCase() {
    private val context get()=instrumentation.targetContext
    private fun fixture(name:String):File=File(context.cacheDir,"raw-fixtures/$name").also {file ->
        if(!file.isFile || file.length()<=1_000_000L) {
            file.parentFile!!.mkdirs()
            ParcelFileDescriptor.AutoCloseInputStream(instrumentation.uiAutomation.executeShellCommand(
                "cat /data/local/tmp/$name")).use {input ->file.outputStream().use {input.copyTo(it)}}
        }
        assertTrue("Stage actual fixture $name via ADB",file.length()>1_000_000)
    }

    fun testS9DecodedHighlightHeadroom()=verify("P1035087.RW2","DC-S9",12)
    fun testS1RiiDecodedHighlightHeadroom()=verify("P1040758.RW2","DC-S1RM2",14)
    fun testNikonNefDecodedHighlightHeadroom()=verify("DSC_3271.NEF","Z5_2",14)

    private fun verify(name:String,model:String?,bits:Int) {
        val input=fixture(name)
        val carrier=File(context.cacheDir,"headroom-$name.rgb16le")
        val decoder=PostProcessTransform(PostProcessSettings(exposureEv=-2f))
        try {
            val metadata=JSONObject(NativeRawBridge.decodeCamera(input.path,carrier.path,RawCancellationProbe {false}))
            assertEquals("wb_max_v2",metadata.getString("cameraLinearEncoding"))
            assertTrue(metadata.getDouble("cameraLinearScale")>1.0)
            for (invalid in listOf(
                JSONObject(metadata.toString()).put("cameraLinearEncoding", "unknown"),
                JSONObject(metadata.toString()).apply { remove("cameraLinearScale") },
                JSONObject(metadata.toString()).put("cameraLinearScale", 0.5),
            )) {
                assertTrue("Reject inconsistent camera carrier units", runCatching {
                    RawCameraLinear16Photo.open(carrier, invalid).use { }
                }.isFailure)
            }
            RawCameraLinear16Photo.open(carrier,metadata).use {photo ->
                if(model!=null)assertEquals(model,photo.model)
                assertEquals(bits,photo.rawBps)
                assertEquals(metadata.getDouble("cameraLinearScale"),photo.cameraLinearScale,0.0)
                assertEquals(1.0/minOf(1.0,photo.preMul.min().toDouble()),photo.cameraLinearScale,1e-5)
                val scale=RawCameraNormalization.scale(photo.maximumAfterProcess,photo.rawBps)*photo.cameraLinearScale
                val source=ShortArray(photo.width*3);val developed=ShortArray(source.size)
                val before=ShortArray(source.size)
                val headroomCodes=HashSet<Int>();val developedCodes=HashSet<Short>()
                var overWhite=0L;var checked=0L
                // Every source row is sampled; sparse columns bound assertion cost.
                for(y in 0 until photo.height) {
                    photo.readRows(y,1,source)
                    source.copyInto(before)
                    decoder.applyScaledLinearRgb16ToQ15(source,developed,scale)
                    assertTrue("Development must not modify the immutable decoded source",source.contentEquals(before))
                    for(i in source.indices step 13) {
                        val code=source[i].toInt() and 65535
                        val linear=code*scale
                        val expected=Math.rint((linear*.25).coerceIn(0.0,1.0)*32767.0).toInt()
                        assertTrue("Negative EV must execute before Q15 clipping",abs(expected-developed[i].toInt())<=1)
                        checked++
                        if(linear>1.0 && linear<3.9) {
                            overWhite++;headroomCodes+=code;developedCodes+=developed[i]
                            assertTrue("Recovered decoder headroom should stay brighter than pre-clipped -2EV white",developed[i].toInt()>8191)
                        }
                    }
                }
                assertTrue("$name must retain image values above reference white",overWhite>10)
                assertTrue("Available highlight detail must survive negative EV",headroomCodes.size>8 && developedCodes.size>8)
                // Store/cache reader must propagate the same units used by the
                // direct native metadata path, including cache reopen.
                RawPhotoStore(context).use {store ->
                    repeat(2) {
                        requireNotNull(store.openCameraIfRaw(Uri.fromFile(input))).use {cached ->
                            assertEquals(photo.cameraLinearScale,cached.cameraLinearScale,0.0)
                        }
                    }
                }
                instrumentation.sendStatus(2,Bundle().apply {
                    putString("rawHeadroom","$name model=${photo.model} scale=${photo.cameraLinearScale} checked=$checked overWhite=$overWhite sourceLevels=${headroomCodes.size} developedLevels=${developedCodes.size}")
                })
            }
        } finally {carrier.delete()}
    }
}
