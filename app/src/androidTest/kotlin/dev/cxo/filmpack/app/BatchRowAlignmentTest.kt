package dev.cxo.filmpack.app

import android.test.InstrumentationTestCase

/** Export writers request source rows in eight-row strips, so the row-pipeline
 *  batch length must be a whole number of strips. The pixel ceiling used to
 *  break that for wide frames: 55 rows for 9504 px made the request for rows
 *  48..55 read past the packed pixels, failing full-size exports from such a
 *  sensor. Today an unrounded length would cost the overlap rendered twice. */
@Suppress("DEPRECATION")
class BatchRowAlignmentTest : InstrumentationTestCase() {
    fun testBatchRowsAreWholeEightRowStripsForEveryWidthAndWorkerCount() {
        val widths = (1..4096 step 7)+(4097..20000 step 13)+
            listOf(6000,8192,8256,8368,8640,9504,10400,11648,12000,32768,65535)
        for (width in widths) for (workers in 1..8) {
            val rows = batchRowsFor(width,workers)
            assertTrue("width=$width workers=$workers rows=$rows",rows >= 8 && rows%8 == 0)
            // Only the eight-row minimum may exceed the batch pixel budget.
            assertTrue("width=$width workers=$workers rows=$rows exceeds the batch pixel budget",
                rows == 8 || rows.toLong()*width <= 512L*1024)
        }
    }
}
