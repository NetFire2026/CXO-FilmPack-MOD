package dev.cxo.filmpack.app

import android.app.ActivityManager
import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.test.InstrumentationTestCase
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.util.ArrayList
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * The embedded-JPEG extraction runs in the RAW sandbox over the path transport.
 *  - sandbox (path and PFD transports) and in-process build the same thumbnail;
 *  - the store uses the sandbox when it can and the in-process decoder when it
 *    cannot (`debug.cxo.sandboxEmbedded=off`);
 *  - a sandbox crash on this route costs a rebind, not the app (debug builds);
 *  - an A/B of what the detour costs (measurements only, EMBEDDED_AB lines):
 *    the bare extraction, the library thumbnail built from it, an extraction
 *    issued while full decodes are running in the sandbox, and a cold start.
 *
 * Everything goes through RawPhotoStore and PhotoProcessor, the way the product
 * does. Fixtures are read from /data/local/tmp; a missing one is skipped.
 *
 * The class also runs against the minified `perf` build type
 * (`-PcxoTestBuildType=perf`). That test APK carries no Kotlin stdlib of its
 * own and may only call what the shrunk app still contains — no merged
 * Companion objects, no Kotlin Pair accessors — so it keeps to java.util
 * collections, explicit copy loops and the kept RawPhotoStore API.
 */
@Suppress("DEPRECATION")
class EmbeddedJpegSandboxTest : InstrumentationTestCase() {
    private val context: Context get() = instrumentation.targetContext

    /** A thumbnail that either decoded or threw. */
    private class Outcome(val bitmap: Bitmap?, val failure: Throwable?)

    /** A store-level extraction and the route it took. */
    private class Pull(val route: String?, val failure: Throwable?)

    private fun drain(input: InputStream, out: OutputStream?) {
        val buffer = ByteArray(256 * 1024)
        while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            out?.write(buffer, 0, count)
        }
    }

    private fun shell(command: String) {
        // try/finally rather than use {}: Closeable.closeFinally is not part of
        // the shrunk app (see the class comment).
        val stream = ParcelFileDescriptor.AutoCloseInputStream(
            instrumentation.uiAutomation.executeShellCommand(command))
        try { drain(stream, null) } finally { stream.close() }
    }

    /** `debug.cxo.sandboxEmbedded=off` keeps the extraction in-process. */
    private fun setEmbeddedRouting(on: Boolean) =
        shell("setprop debug.cxo.sandboxEmbedded ${if (on) "on" else "off"}")

    /** `debug.cxo.sandbox=pfd` selects the stream-copy transport, for A/B only. */
    private fun setTransport(pfd: Boolean) = shell("setprop debug.cxo.sandbox ${if (pfd) "pfd" else "on"}")

    private fun restoreRouting() { setTransport(false); setEmbeddedRouting(true) }

    private fun stage(name: String): File? {
        val target = File(context.cacheDir, "embedded-sandbox-fixtures/$name")
        if (target.isFile && target.length() > 1024) return target
        target.parentFile?.mkdirs()
        val part = File(target.parentFile, "$name.part")
        val input = ParcelFileDescriptor.AutoCloseInputStream(instrumentation.uiAutomation.executeShellCommand(
            "cat /data/local/tmp/$name"))
        try {
            val output = FileOutputStream(part)
            try { drain(input, output) } finally { output.close() }
        } finally { input.close() }
        if (part.length() <= 1024) { part.delete(); return null }
        assertTrue("rename $name", part.renameTo(target))
        return target
    }

    /** An NEF followed by zero padding to 211 MB. LibRaw locates the thumbnail
     * by its own offsets, so the padding changes the file size and nothing else;
     * it stands in for the medium-format frame that made the grid crawl. */
    private fun padded(): File? {
        val target = File(context.cacheDir, "embedded-sandbox-fixtures/padded-211mb.NEF")
        if (target.isFile && target.length() == PADDED_BYTES) return target
        val nef = stage("DSC_3271.NEF") ?: return null
        val part = File(target.parentFile, "padded-211mb.part")
        val output = FileOutputStream(part)
        try {
            val input = FileInputStream(nef)
            try { drain(input, output) } finally { input.close() }
            val zero = ByteArray(1024 * 1024)
            var remaining = PADDED_BYTES - nef.length()
            while (remaining > 0) {
                val count = Math.min(remaining, zero.size.toLong()).toInt()
                output.write(zero, 0, count)
                remaining -= count
            }
        } finally { output.close() }
        assertTrue("rename padded", part.renameTo(target))
        return target
    }

    private fun ms(nanos: Long): Double = Math.round(nanos / 10_000.0) / 100.0

    private fun stats(samples: ArrayList<Long>): JSONObject {
        val sorted = ArrayList<Long>(samples)
        Collections.sort(sorted)
        var total = 0L
        for (sample in sorted) total += sample
        return JSONObject().put("n", sorted.size).put("minMs", ms(sorted[0]))
            .put("medianMs", ms(sorted[sorted.size / 2])).put("meanMs", ms(total / sorted.size))
            .put("maxMs", ms(sorted[sorted.size - 1]))
    }

    private fun mark(tag: String, row: JSONObject) {
        instrumentation.sendStatus(2, Bundle().apply { putString(tag, row.toString()) })
        Log.i("CXOSandbox", "$tag $row")
    }

    /** Store-level extraction; only the fact that it produced a preview matters.
     * The cancellation lambda is always passed explicitly: R8 inlines the
     * `$default` helpers, so the minified build has only the full signature. */
    private fun pull(store: RawPhotoStore, uri: Uri) {
        assertNotNull("no embedded JPEG", store.openEmbeddedJpeg(uri) { false })
    }

    private fun pullVia(uri: Uri): Pull {
        val store = RawPhotoStore(context)
        return try {
            pull(store, uri)
            Pull(store.lastEmbeddedRoute, null)
        } catch (failure: Throwable) {
            Pull(null, failure)
        } finally {
            store.close()
        }
    }

    /** `PhotoProcessor(context)`. The minified build specializes the constructor
     * to `<init>(Context)` and drops the default-argument synthetic the Kotlin
     * call targets, so fall back to the real one reflectively there. */
    private fun processor(): PhotoProcessor = try {
        PhotoProcessor(context)
    } catch (missing: NoSuchMethodError) {
        PhotoProcessor::class.java.getConstructor(Context::class.java).newInstance(context) as PhotoProcessor
    }

    /** The library grid thumbnail as the grid builds it: a processor per photo. */
    private fun thumbnail(uri: Uri): Bitmap {
        val engine = processor()
        return try {
            engine.decodeRawEmbeddedPreview(uri, maxEdge = 360) { false }
        } finally { engine.close() }
    }

    private fun thumbnailOutcome(uri: Uri): Outcome = try {
        Outcome(thumbnail(uri), null)
    } catch (failure: Throwable) { Outcome(null, failure) }

    private fun samePixels(a: Bitmap, b: Bitmap): Boolean {
        try { return a.sameAs(b) } finally { a.recycle(); b.recycle() }
    }

    private val fixturesWithoutPadded = arrayOf("DSC_3271.NEF", "DSC01452.ARW", "P1035087.RW2", "IMG_1800.DNG")

    /** Path transport, PFD transport and the in-process decoder agree on the
     * thumbnail, and each request lands on the route that was asked for. */
    fun testRoutesBuildTheSameThumbnail() {
        try {
            for (name in fixturesWithoutPadded) {
                val file = stage(name) ?: continue
                val uri = Uri.fromFile(file)
                setEmbeddedRouting(false)
                assertEquals("off route", "in-process", pullVia(uri).route)
                val reference = thumbnailOutcome(uri)
                setEmbeddedRouting(true)
                assertEquals("path route", "path", pullVia(uri).route)
                val path = thumbnailOutcome(uri)
                setTransport(true)
                assertEquals("pfd route", "pfd", pullVia(uri).route)
                val pfd = thumbnailOutcome(uri)
                setTransport(false)
                setEmbeddedRouting(false)
                val referenceAgain = thumbnailOutcome(uri)
                assertNull("in-process thumbnail failed: ${reference.failure}", reference.failure)
                assertNull("sandbox route failed with ${path.failure}", path.failure)
                assertNull("pfd route failed with ${pfd.failure}", pfd.failure)
                // Read before samePixels recycles the bitmaps.
                val size = "${reference.bitmap!!.width}x${reference.bitmap!!.height}"
                assertTrue("path differs from in-process", samePixels(reference.bitmap!!, path.bitmap!!))
                assertTrue("pfd differs from in-process", samePixels(referenceAgain.bitmap!!, pfd.bitmap!!))
                mark("PARITY", JSONObject().put("fixture", name).put("fileBytes", file.length())
                    .put("thumb", size).put("path", true).put("pfd", true))
            }
        } finally {
            restoreRouting()
        }
    }

    fun testStoreRoutesThroughSandboxAndHonoursKillSwitch() {
        val file = stage("DSC_3271.NEF") ?: throw IllegalStateException("Stage DSC_3271.NEF in /data/local/tmp")
        val uri = Uri.fromFile(file)
        try {
            val viaSandbox = thumbnail(uri)
            assertEquals("route", "path", pullVia(uri).route)
            setEmbeddedRouting(false)
            val inProcess = thumbnail(uri)
            assertEquals("kill switch must keep the extraction in-process", "in-process", pullVia(uri).route)
            assertTrue("both routes must build the same thumbnail", viaSandbox.sameAs(inProcess))
            viaSandbox.recycle(); inProcess.recycle()
        } finally {
            restoreRouting()
        }
    }

    /** Debug builds only: the release native library has no crashForTest. */
    fun testCrashOnRouteIsContainedAndRebinds() {
        val file = stage("DSC_3271.NEF") ?: throw IllegalStateException("Stage DSC_3271.NEF in /data/local/tmp")
        val uri = Uri.fromFile(file)
        val client = try {
            RawSandboxClient.get(context)
        } catch (unreachable: Throwable) {
            mark("CRASH", JSONObject().put("skipped", "RawSandboxClient is not reachable on this build"))
            return
        }
        assertTrue("initial connect", client.connect(3000))
        try { client.crashForTest() } catch (_: Throwable) { }
        // This process is alive. The next extraction either sees the dead stub
        // and rebinds itself or finds no binder and stays in-process; either way
        // the thumbnail is still the expected one.
        val afterCrash = thumbnail(uri)
        val plain = thumbnail(uri)
        assertTrue("thumbnail after crash", afterCrash.sameAs(plain))
        afterCrash.recycle(); plain.recycle()
        // The service is back: a clean rebind and the sandbox route works again.
        SystemClock.sleep(1500)
        client.disconnect()
        assertTrue("rebind after crash", client.connect(3000))
        assertEquals("route after rebind", "path", pullVia(uri).route)
    }

    /** Bare extraction on a store that already holds the staged source: the
     * detour's own cost, alternating routes so drift cancels, then the PFD
     * stream-copy transport for reference, then a fresh store per call (what
     * the library path pays: staging copy plus extraction). */
    fun testExtractLatencyAb() {
        val fixtures = ArrayList<File>()
        for (name in fixturesWithoutPadded) stage(name)?.let { fixtures.add(it) }
        padded()?.let { fixtures.add(it) }
        try {
            for (file in fixtures) {
                val uri = Uri.fromFile(file)
                val row = JSONObject().put("fixture", file.name).put("fileBytes", file.length())
                val store = RawPhotoStore(context)
                try {
                    if (store.openEmbeddedJpeg(uri) { false } == null) {
                        row.put("skipped", "no embedded JPEG"); mark("EXTRACT", row); return
                    }
                    val inProcess = ArrayList<Long>(); val sandbox = ArrayList<Long>(); val pfd = ArrayList<Long>()
                    for (round in 0 until 10) {
                        // Route order alternates between rounds.
                        val order = if (round % 2 == 0) booleanArrayOf(false, true) else booleanArrayOf(true, false)
                        for (useSandbox in order) {
                            setEmbeddedRouting(useSandbox)
                            val started = System.nanoTime()
                            pull(store, uri)
                            val nanos = System.nanoTime() - started
                            assertEquals("route", if (useSandbox) "path" else "in-process", store.lastEmbeddedRoute)
                            (if (useSandbox) sandbox else inProcess).add(nanos)
                        }
                    }
                    // The stream-copy transport this route deliberately does not use.
                    setTransport(true)
                    setEmbeddedRouting(true)
                    for (round in 0 until 3) {
                        val started = System.nanoTime()
                        pull(store, uri)
                        assertEquals("route", "pfd", store.lastEmbeddedRoute)
                        pfd.add(System.nanoTime() - started)
                    }
                    setTransport(false)
                    // Fresh store per call: the staged copy the library path pays.
                    val freshInProcess = ArrayList<Long>(); val freshSandbox = ArrayList<Long>()
                    for (round in 0 until 4) {
                        val order = if (round % 2 == 0) booleanArrayOf(false, true) else booleanArrayOf(true, false)
                        for (useSandbox in order) {
                            setEmbeddedRouting(useSandbox)
                            val started = System.nanoTime()
                            val fresh = RawPhotoStore(context)
                            try { pull(fresh, uri) } finally { fresh.close() }
                            val nanos = System.nanoTime() - started
                            (if (useSandbox) freshSandbox else freshInProcess).add(nanos)
                        }
                    }
                    row.put("inProcess", stats(inProcess)).put("sandbox", stats(sandbox))
                        .put("sandboxPfd", stats(pfd)).put("freshInProcess", stats(freshInProcess))
                        .put("freshSandbox", stats(freshSandbox))
                    mark("EXTRACT", row)
                } finally {
                    store.close()
                }
            }
        } finally {
            restoreRouting()
        }
    }

    /** The library grid thumbnail end to end: a processor per photo, staging
     * copy, extraction and the bounded JPEG decode. */
    fun testLibraryThumbnailAb() {
        val fixtures = ArrayList<File>()
        for (name in arrayOf("DSC_3271.NEF", "P1035087.RW2")) stage(name)?.let { fixtures.add(it) }
        padded()?.let { fixtures.add(it) }
        try {
            for (file in fixtures) {
                val uri = Uri.fromFile(file)
                val inProcess = ArrayList<Long>(); val sandbox = ArrayList<Long>()
                var size = ""
                for (round in 0 until 6) {
                    val order = if (round % 2 == 0) booleanArrayOf(false, true) else booleanArrayOf(true, false)
                    for (useSandbox in order) {
                        setEmbeddedRouting(useSandbox)
                        val started = System.nanoTime()
                        val bitmap = thumbnail(uri)
                        val nanos = System.nanoTime() - started
                        size = "${bitmap.width}x${bitmap.height}"
                        bitmap.recycle()
                        (if (useSandbox) sandbox else inProcess).add(nanos)
                    }
                }
                mark("LIBRARY", JSONObject().put("fixture", file.name).put("fileBytes", file.length())
                    .put("thumb", size).put("inProcess", stats(inProcess)).put("sandbox", stats(sandbox)))
            }
        } finally {
            restoreRouting()
        }
    }

    /** An extraction issued while full decodes hold the sandbox busy: the
     * editor placeholder on a cold open. Three decodes saturate the largest
     * decode permit pool, so a route that queues behind them shows it here.
     * Reports how many decodes were running when the call began and ended. */
    fun testExtractUnderDecodeLoad() {
        val load = ArrayList<File>()
        for (name in arrayOf("PreviewCpuPerf.ARW", "P1035087.RW2", "DSC01452.ARW")) stage(name)?.let { load.add(it) }
        val file = stage("DSC_3271.NEF")
        if (load.size < 2 || file == null) {
            mark("LOAD", JSONObject().put("skipped", "fixtures missing: load=${load.size} file=${file != null}"))
            return
        }
        val manager = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        try {
            val store = RawPhotoStore(context)
            try {
                val uri = Uri.fromFile(file)
                pull(store, uri)
                for (useSandbox in booleanArrayOf(false, true)) {
                    for (round in 0 until 3) {
                        val starts = LongArray(load.size); val ends = LongArray(load.size)
                        val done = CountDownLatch(load.size)
                        for (index in load.indices) {
                            val source = Uri.fromFile(load[index])
                            Thread(Runnable {
                                starts[index] = System.nanoTime()
                                try {
                                    val decoding = RawPhotoStore(context)
                                    try { decoding.openCameraIfRaw(source) { false }?.close() } finally { decoding.close() }
                                } catch (failure: Throwable) {
                                    Log.w("CXOSandbox", "load decode failed: $failure")
                                } finally {
                                    ends[index] = System.nanoTime()
                                    done.countDown()
                                }
                            }, "cxo-ab-decode-$index").start()
                        }
                        SystemClock.sleep(500)
                        setEmbeddedRouting(useSandbox)
                        val started = System.nanoTime()
                        pull(store, uri)
                        val ended = System.nanoTime()
                        assertTrue("decodes still running at the end", done.await(120, TimeUnit.SECONDS))
                        var atStart = 0; var atEnd = 0
                        val decodeMs = JSONArray()
                        for (index in load.indices) {
                            if (starts[index] < started && started < ends[index]) atStart++
                            if (starts[index] < ended && ended < ends[index]) atEnd++
                            decodeMs.put(ms(ends[index] - starts[index]))
                        }
                        mark("LOAD", JSONObject().put("route", if (useSandbox) "sandbox" else "in-process")
                            .put("round", round).put("decodes", load.size).put("extractMs", ms(ended - started))
                            .put("decodesRunningAtStart", atStart).put("decodesRunningAtEnd", atEnd)
                            .put("decodeMs", decodeMs).put("largeMemoryClassMb", manager.largeMemoryClass))
                    }
                }
            } finally {
                store.close()
            }
        } finally {
            restoreRouting()
        }
    }

    /** Run alone (class#method) in the fresh process: the first sandbox call
     * pays the process start and the decoder load. Each call is a fresh store,
     * so staging is part of both numbers and cancels in the difference. */
    fun testColdSandboxStart() {
        val file = stage("DSC_3271.NEF") ?: throw IllegalStateException("Stage DSC_3271.NEF in /data/local/tmp")
        val uri = Uri.fromFile(file)
        restoreRouting()
        val firstStarted = System.nanoTime()
        val first = pullVia(uri)
        val firstMs = ms(System.nanoTime() - firstStarted)
        val nextStarted = System.nanoTime()
        val next = pullVia(uri)
        assertNull("extraction failed: ${next.failure}", next.failure)
        assertEquals("route", "path", next.route)
        mark("COLD", JSONObject().put("route", "sandbox").put("firstMs", firstMs)
            .put("firstRoute", first.route ?: (first.failure?.message ?: "none"))
            .put("nextMs", ms(System.nanoTime() - nextStarted)))
    }

    /** Run alone (class#method) in the fresh process, before anything else in
     * this process has touched the decoder library. */
    fun testColdInProcessStart() {
        val file = stage("DSC_3271.NEF") ?: throw IllegalStateException("Stage DSC_3271.NEF in /data/local/tmp")
        val uri = Uri.fromFile(file)
        setEmbeddedRouting(false)
        try {
            val firstStarted = System.nanoTime()
            val first = pullVia(uri)
            val firstMs = ms(System.nanoTime() - firstStarted)
            val nextStarted = System.nanoTime()
            val next = pullVia(uri)
            assertNull("extraction failed: ${next.failure}", next.failure)
            assertEquals("route", "in-process", next.route)
            mark("COLD", JSONObject().put("route", "in-process").put("firstMs", firstMs)
                .put("firstFailed", first.failure?.message ?: "")
                .put("nextMs", ms(System.nanoTime() - nextStarted)))
        } finally {
            restoreRouting()
        }
    }

    companion object {
        private const val PADDED_BYTES = 211L * 1024 * 1024
    }
}
