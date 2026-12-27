package dev.cxo.filmpack.app

import android.app.Notification
import android.app.NotificationManager
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import dev.cxo.filmpack.app.post.PostEditingSettings
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/** Device-level contract for the Activity-independent export service. */
@Suppress("DEPRECATION")
class ForegroundExportTest : ForegroundEditorTest() {
    private val context get() = instrumentation.targetContext
    private val touched = mutableListOf<File>()

    override fun setUp() {
        super.setUp()
        val grant = "pm grant ${context.packageName} android.permission.POST_NOTIFICATIONS"
        ParcelFileDescriptor.AutoCloseInputStream(
            instrumentation.uiAutomation.executeShellCommand(grant)
        ).use { it.readBytes() }
        assertTrue(
            "Test setup must enable the foreground export path",
            ForegroundExportManager.canUseForeground(context),
        )
    }

    override fun tearDown() {
        try {
            touched.forEach { it.deleteRecursively() }
            touched.clear()
        } finally {
            super.tearDown()
        }
    }

    private fun sourceImage(width: Int = 2400, height: Int = 1800): File {
        val file = File(context.cacheDir, "foreground-export-source-${System.nanoTime()}.jpg")
        touched += file
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        try {
            bitmap.eraseColor(Color.rgb(96, 132, 164))
            file.outputStream().use { out ->
                check(bitmap.compress(Bitmap.CompressFormat.JPEG, 92, out))
            }
        } finally {
            bitmap.recycle()
        }
        return file
    }

    private fun selectedFilm(): FilmChoice {
        val probe = PhotoProcessor(context)
        return try {
            probe.films.firstOrNull { it.token.contains("Portra", ignoreCase = true) }
                ?: probe.films.first()
        } finally {
            probe.close()
        }
    }

    private fun field(a: MainActivity, name: String): Any? =
        MainActivity::class.java.getDeclaredField(name).let {
            it.isAccessible = true; it.get(a)
        }

    private fun find(view: View, tag: String): View? {
        if (view.tag == tag) return view
        if (view is ViewGroup) for (i in 0 until view.childCount) {
            find(view.getChildAt(i), tag)?.let { return it }
        }
        return null
    }

    private fun waitFor(label: String, condition: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + 120_000
        while (SystemClock.elapsedRealtime() < deadline) {
            instrumentation.waitForIdleSync()
            var ready = false
            instrumentation.runOnMainSync { ready = condition() }
            if (ready) return
            SystemClock.sleep(50)
        }
        fail("Timeout: $label")
    }

    private fun awaitNotification(): Notification {
        val nm = context.getSystemService(NotificationManager::class.java)
        val deadline = SystemClock.elapsedRealtime() + 30_000
        while (SystemClock.elapsedRealtime() < deadline) {
            val notification = nm.activeNotifications
                .firstOrNull { it.notification.actions?.any { action -> action.title?.toString() == "取消" } == true }
                ?.notification
            if (notification != null) {
                assertTrue(notification.actions?.any { it.title?.toString() == "取消" } == true)
                return notification
            }
            SystemClock.sleep(20)
        }
        fail("Foreground export notification was not shown")
        error("unreachable")
    }

    private fun awaitNotificationText(fragment: String): Notification {
        val nm = context.getSystemService(NotificationManager::class.java)
        val deadline = SystemClock.elapsedRealtime() + 30_000
        while (SystemClock.elapsedRealtime() < deadline) {
            val notification = nm.activeNotifications
                .firstOrNull {
                    val text = it.notification.extras.getCharSequence(Notification.EXTRA_TEXT)?.toString().orEmpty()
                    text.contains(fragment)
                }
                ?.notification
            if (notification != null) return notification
            SystemClock.sleep(20)
        }
        fail("Notification did not contain: $fragment")
        error("unreachable")
    }

    fun testSubmittingWhileBackgroundRunningAutoQueuesAndShowsQueue() {
        val a = activity
        val root = a.window.decorView
        waitFor("initialize") { find(root, "choose_film")?.isEnabled == true }
        val firstSource = sourceImage(4000, 3000)
        val firstOutput = File(context.cacheDir, "foreground-auto-queue-1.jpg").also { touched += it }
        firstOutput.delete()
        val firstLatch = CountDownLatch(1)
        val firstOutcome = AtomicReference<ExportJobOutcome>()
        val firstId = ForegroundExportManager.submit(context, SingleExportJob(
            sourceUri = Uri.fromFile(firstSource),
            destinationUri = Uri.fromFile(firstOutput),
            film = selectedFilm(),
            intensity = 100,
            grain = GrainSettings(),
            post = PostEditingSettings(),
            export = ExportSettings(format = ExportFormat.JPEG, jpegQuality = 90, maxLongEdge = 4000),
        ), object : ExportJobListener {
            override fun onJobProgress(jobId: String, percent: Int, detail: String?) = Unit
            override fun onJobFinished(jobId: String, result: ExportJobOutcome) {
                firstOutcome.set(result); firstLatch.countDown()
            }
        })
        assertNotNull(firstId)
        val firstJobId = requireNotNull(firstId)
        awaitNotification()
        ForegroundExportManager.setForegroundDemand(true)
        ForegroundExportManager.moveToBackground(firstJobId)

        val secondSource = sourceImage(1200, 900)
        val secondOutput = File(context.cacheDir, "foreground-auto-queue-2.jpg").also { touched += it }
        secondOutput.delete()
        instrumentation.runOnMainSync { a.loadPhoto(Uri.fromFile(secondSource)) }
        waitFor("second preview ready") { find(root, "export_photo")?.isEnabled == true }
        val film = field(a, "selectedFilm") as FilmChoice
        instrumentation.runOnMainSync {
            val export = MainActivity::class.java.declaredMethods.single { it.name == "exportPhoto" }
            export.isAccessible = true
            export.invoke(a, Uri.fromFile(secondOutput), film, 100, GrainSettings(), null)
        }
        waitFor("second export auto-backgrounded") {
            field(a, "exporting") == false &&
                ((field(a, "backgroundExportJobs") as? Set<*>)?.size == 1)
        }
        awaitNotificationText("另有 1 个任务排队")
        assertTrue("First export did not finish", firstLatch.await(180, TimeUnit.SECONDS))
        assertTrue(firstOutcome.get() is ExportJobOutcome.Single)
        waitFor("second output") { secondOutput.isFile && secondOutput.length() > 0 }
        waitFor("background state cleared") {
            (field(a, "backgroundExportJobs") as? Set<*>)?.isEmpty() == true
        }
        assertTrue(firstOutput.isFile && firstOutput.length() > 0)
    }

    fun testBackgroundExportButtonUnlocksEditorAndContinues() {
        val a = activity
        val root = a.window.decorView
        waitFor("initialize") { find(root, "choose_film")?.isEnabled == true }
        val source = sourceImage()
        val output = File(context.cacheDir, "foreground-background-button.jpg").also { touched += it }
        output.delete()
        instrumentation.runOnMainSync { a.loadPhoto(Uri.fromFile(source)) }
        waitFor("preview ready") { find(root, "export_photo")?.isEnabled == true }
        val film = field(a, "selectedFilm") as FilmChoice
        instrumentation.runOnMainSync {
            val export = MainActivity::class.java.declaredMethods.single { it.name == "exportPhoto" }
            export.isAccessible = true
            export.invoke(a, Uri.fromFile(output), film, 100, GrainSettings(), null)
        }
        awaitNotification()
        waitFor("background export button") { find(root, "background_export")?.isShown == true }
        instrumentation.runOnMainSync { find(root, "background_export")!!.performClick() }
        waitFor("editor unlocked") {
            field(a, "exporting") == false && find(root, "export_photo")?.isEnabled == true
        }
        waitFor("background export output") { output.isFile && output.length() > 0 }
        waitFor("background export state cleared") {
            @Suppress("UNCHECKED_CAST")
            (field(a, "backgroundExportJobs") as Set<String>).isEmpty()
        }
    }

    fun testQueuedExportsRunSeriallyInSubmissionOrder() {
        val source1 = sourceImage(1600, 1200)
        val source2 = sourceImage(1200, 900)
        val output1 = File(context.cacheDir, "foreground-queue-1.jpg").also { touched += it }
        val output2 = File(context.cacheDir, "foreground-queue-2.jpg").also { touched += it }
        output1.delete(); output2.delete()
        val film = selectedFilm()
        val events = java.util.Collections.synchronizedList(mutableListOf<String>())
        val first = CountDownLatch(1)
        val second = CountDownLatch(1)
        val firstOutcome = AtomicReference<ExportJobOutcome>()
        val secondOutcome = AtomicReference<ExportJobOutcome>()
        fun job(source: File, output: File, name: String, latch: CountDownLatch, slot: AtomicReference<ExportJobOutcome>) =
            SingleExportJob(
                sourceUri = Uri.fromFile(source),
                destinationUri = Uri.fromFile(output),
                film = film,
                intensity = 100,
                grain = GrainSettings(),
                post = PostEditingSettings(),
                export = ExportSettings(format = ExportFormat.JPEG, jpegQuality = 88, maxLongEdge = 1600),
            ).also { job ->
                val id = ForegroundExportManager.submit(context, job, object : ExportJobListener {
                    override fun onJobProgress(jobId: String, percent: Int, detail: String?) {
                        if (percent == 0) events += "start-$name"
                    }
                    override fun onJobFinished(jobId: String, result: ExportJobOutcome) {
                        events += "finish-$name"
                        slot.set(result)
                        latch.countDown()
                    }
                })
                assertNotNull(id)
            }
        job(source1, output1, "1", first, firstOutcome)
        awaitNotification()
        ForegroundExportManager.activeJobId()?.let { ForegroundExportManager.moveToBackground(it) }
        job(source2, output2, "2", second, secondOutcome)
        assertTrue("First export did not finish", first.await(120, TimeUnit.SECONDS))
        assertTrue("Second export did not finish", second.await(120, TimeUnit.SECONDS))
        assertTrue(firstOutcome.get() is ExportJobOutcome.Single)
        assertTrue(secondOutcome.get() is ExportJobOutcome.Single)
        assertTrue(output1.isFile && output1.length() > 0)
        assertTrue(output2.isFile && output2.length() > 0)
        val snapshot = events.toList()
        val finish1 = snapshot.indexOf("finish-1")
        val start2 = snapshot.indexOf("start-2")
        assertTrue("Second job started before first finished: $snapshot", finish1 >= 0 && start2 > finish1)
    }

    fun testForegroundExportContinuesAfterActivityFinishes() {
        val source = sourceImage()
        val output = File(context.cacheDir, "foreground-export-after-finish.jpg").also { touched += it }
        output.delete()
        val latch = CountDownLatch(1)
        val outcome = AtomicReference<ExportJobOutcome>()
        val job = SingleExportJob(
            sourceUri = Uri.fromFile(source),
            destinationUri = Uri.fromFile(output),
            film = selectedFilm(),
            intensity = 100,
            grain = GrainSettings(),
            post = PostEditingSettings(),
            export = ExportSettings(format = ExportFormat.JPEG, jpegQuality = 90, maxLongEdge = 2400),
        )
        val jobId = ForegroundExportManager.submit(context, job, object : ExportJobListener {
            override fun onJobProgress(jobId: String, percent: Int, detail: String?) = Unit
            override fun onJobFinished(jobId: String, result: ExportJobOutcome) {
                outcome.set(result)
                latch.countDown()
            }
        })
        assertNotNull("Foreground export service did not accept the job", jobId)
        val notification = awaitNotification()
        assertEquals(100, notification.extras.getInt(Notification.EXTRA_PROGRESS_MAX, -1))
        val a = activity
        instrumentation.runOnMainSync { a.finish() }
        assertTrue("Export did not finish after Activity exit", latch.await(180, TimeUnit.SECONDS))
        val result = outcome.get()
        assertTrue("Expected single export outcome, got $result", result is ExportJobOutcome.Single)
        assertTrue("Output missing after Activity exit: $output", output.isFile && output.length() > 0)
    }

    fun testNotificationCancelStopsRunningExport() {
        val source = sourceImage()
        val output = File(context.cacheDir, "foreground-export-cancelled.jpg").also { touched += it }
        output.delete()
        val latch = CountDownLatch(1)
        val outcome = AtomicReference<ExportJobOutcome>()
        val job = SingleExportJob(
            sourceUri = Uri.fromFile(source),
            destinationUri = Uri.fromFile(output),
            film = selectedFilm(),
            intensity = 100,
            grain = GrainSettings(),
            post = PostEditingSettings(),
            export = ExportSettings(format = ExportFormat.JPEG, jpegQuality = 90, maxLongEdge = 2400),
        )
        val jobId = ForegroundExportManager.submit(context, job, object : ExportJobListener {
            override fun onJobProgress(jobId: String, percent: Int, detail: String?) = Unit
            override fun onJobFinished(jobId: String, result: ExportJobOutcome) {
                outcome.set(result)
                latch.countDown()
            }
        })
        assertNotNull(jobId)
        awaitNotification()
        context.startService(android.content.Intent(context, ForegroundExportService::class.java).apply {
            action = ForegroundExportManager.ACTION_CANCEL
            putExtra(ForegroundExportManager.EXTRA_JOB_ID, jobId)
        })
        assertTrue("Cancelled export did not finish", latch.await(120, TimeUnit.SECONDS))
        assertTrue("Expected cancellation, got ${outcome.get()}", outcome.get() is ExportJobOutcome.Cancelled)
        assertFalse("Cancelled export left a destination file", output.exists())
    }

    fun testBatchExportRunsAsForegroundJob() {
        val source = sourceImage(1200, 800)
        val source2 = sourceImage(1000, 800)
        val directory = File(context.cacheDir, "foreground-batch-${System.nanoTime()}").also {
            touched += it
            check(it.mkdirs())
        }
        val destination = BatchPhotoDestination { name, _ ->
            val file = File(directory, name)
            if (!file.exists()) check(file.createNewFile())
            Uri.fromFile(file)
        }
        val film = selectedFilm()
        val settings = BatchPhotoSettings(
            film = film,
            intensity = 100,
            grain = GrainSettings(),
            post = PostEditingSettings(),
            export = ExportSettings(format = ExportFormat.JPEG, jpegQuality = 88, maxLongEdge = 1200),
        )
        val items = listOf(
            BatchPhotoItem(Uri.fromFile(source), settings, "batch-a.jpg"),
            BatchPhotoItem(Uri.fromFile(source2), settings, "batch-b.jpg"),
        )
        val latch = CountDownLatch(1)
        val outcome = AtomicReference<ExportJobOutcome>()
        val jobId = ForegroundExportManager.submit(context, BatchExportJob(items, destination, "测试批量导出"), object : ExportJobListener {
            override fun onJobProgress(jobId: String, percent: Int, detail: String?) = Unit
            override fun onJobFinished(jobId: String, result: ExportJobOutcome) {
                outcome.set(result)
                latch.countDown()
            }
        })
        assertNotNull(jobId)
        awaitNotification()
        assertTrue("Batch export did not finish", latch.await(180, TimeUnit.SECONDS))
        val result = outcome.get()
        assertTrue("Expected batch outcome, got $result", result is ExportJobOutcome.Batch)
        val batch = (result as ExportJobOutcome.Batch).result
        assertEquals(2, batch.succeeded)
        assertTrue("Batch failed: ${batch.failures}", batch.failures.isEmpty())
        val files = directory.listFiles().orEmpty().filter { it.isFile }
        assertEquals(2, files.size)
    }
}
