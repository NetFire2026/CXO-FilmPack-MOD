package dev.cxo.filmpack.app

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import android.util.Log
import dev.cxo.filmpack.app.post.PostEditingSettings
import java.lang.ref.WeakReference
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** One export unit, scheduled and executed without keeping a reference to the Activity. */
internal abstract class ExportJob {
    internal val id: String = UUID.randomUUID().toString()
    internal val cancelled = AtomicBoolean(false)
    /** Set when the UI hands the running job to the background. The service
     * lowers its worker priority so foreground preview/editing stays responsive. */
    internal val background = AtomicBoolean(false)
    internal var progressDetail: String? = null
    internal var progressStats: String? = null
    /** Source currently being exported, used by the UI to show its thumbnail. */
    @Volatile internal var currentThumbUri: android.net.Uri? = null
    /** Number of photographs this job represents, for the aggregated notification. */
    internal open val itemCount: Int = 1

    abstract val title: String
    abstract fun execute(
        ctx: Context,
        engine: PhotoProcessor,
        grainStore: GrainPackStore,
        grainIdentifiers: List<String>,
        notify: (percent: Int, detail: String?) -> Unit,
    ): ExportJobOutcome

    internal fun cancel() {
        cancelled.set(true)
        onCancel()
    }

    internal open fun onCancel() {}

    protected fun isCancelled(): Boolean = cancelled.get()
}

internal class SingleExportJob(
    private val sourceUri: android.net.Uri,
    private val destinationUri: android.net.Uri,
    private val film: FilmChoice,
    private val intensity: Int,
    private val grain: GrainSettings,
    private val post: PostEditingSettings,
    private val export: ExportSettings,
) : ExportJob() {
    override val title: String get() = "正在导出照片"

    override fun execute(
        ctx: Context,
        engine: PhotoProcessor,
        grainStore: GrainPackStore,
        grainIdentifiers: List<String>,
        notify: (percent: Int, detail: String?) -> Unit,
    ): ExportJobOutcome {
        engine.beginImport()
        currentThumbUri = sourceUri
        val layer = prepareGrain(engine, grainStore, grain, grainIdentifiers, sourceUri)
        return try {
            val result = engine.export(
                sourceUri,
                film,
                destinationUri,
                { value ->
                    val percent = value.coerceIn(0, 100)
                    val stage = when {
                        percent < 5 -> "正在读取原片"
                        percent < 94 -> "AI 降噪与效果处理"
                        else -> "正在写入照片"
                    }
                    notify(percent, "$stage $percent%")
                },
                { isCancelled() },
                intensity = intensity,
                grain = layer,
                post = post,
                settings = export,
            )
            ExportJobOutcome.Single(result)
        } catch (error: java.util.concurrent.CancellationException) {
            deleteRefusedDestination(engine)
            ExportJobOutcome.Cancelled
        } catch (error: Throwable) {
            deleteRefusedDestination(engine)
            ExportJobOutcome.SingleFailure(error.message?.takeIf { it.isNotBlank() } ?: "导出失败", error)
        }
    }

    private fun deleteRefusedDestination(engine: PhotoProcessor) {
        if (destinationUri == sourceUri || engine.overwritesSource(sourceUri, destinationUri)) return
        engine.deleteOutput(destinationUri)
    }

    private fun prepareGrain(
        engine: PhotoProcessor,
        grainStore: GrainPackStore,
        settings: GrainSettings,
        identifiers: List<String>,
        uri: android.net.Uri,
    ): PhotoGrainLayer? {
        if (!settings.enabled) return null
        val identifier = settings.resolve(film, identifiers)
        val geometry = engine.grainGeometry(uri, cancelled = { isCancelled() })
        val request = if (geometry != null) {
            engine.grainRequest(geometry, film, identifier, settings.format, settings.manualSize,
                settings.intensity, settings.seed, fullResolution = true)
        } else {
            val preview = engine.decodeGrainPreview(uri, cancelled = { isCancelled() })
            try {
                engine.grainRequest(preview, film, identifier, settings.format, settings.manualSize,
                    settings.intensity, settings.seed, fullResolution = true)
            } finally {
                preview.bitmap.recycle()
            }
        }
        return grainStore.prepare(request)
    }
}

internal class BatchExportJob(
    private val items: List<BatchPhotoItem>,
    private val destination: BatchPhotoDestination,
    internal val label: String,
) : ExportJob() {
    override val title: String get() = label
    override val itemCount: Int get() = items.size

    override fun execute(
        ctx: Context,
        engine: PhotoProcessor,
        grainStore: GrainPackStore,
        grainIdentifiers: List<String>,
        notify: (percent: Int, detail: String?) -> Unit,
    ): ExportJobOutcome {
        val result = BatchPhotoExporter(ctx, engine, grainStore, grainIdentifiers)
            .runItems(items, destination, { state ->
                currentThumbUri = state.uri
                progressStats = "已保存 ${state.succeeded} · 失败 ${state.failed} · " +
                    String.format(java.util.Locale.ROOT, "%.1f", state.elapsedMillis / 1000.0) + " 秒"
                notify(
                    state.percent,
                    "${state.index}/${state.total} · ${state.name} · ${state.itemPercent}%"
                )
            }, { isCancelled() })
        progressDetail = "${result.succeeded} 张已保存 · ${result.failures.size} 张失败"
        progressStats = "已保存 ${result.succeeded} · 失败 ${result.failures.size} · 用时 " +
            String.format(java.util.Locale.ROOT, "%.1f", result.elapsedMillis / 1000.0) + " 秒"
        return ExportJobOutcome.Batch(result)
    }

    override fun onCancel() {
        progressDetail = "正在取消批量处理…已保存的照片会保留。"
    }
}

internal sealed interface ExportJobOutcome {
    data class Single(val result: ExportResult) : ExportJobOutcome
    data class Batch(val result: BatchPhotoResult) : ExportJobOutcome
    data object Cancelled : ExportJobOutcome
    data class SingleFailure(val message: String, val cause: Throwable? = null) : ExportJobOutcome
    data class BatchFailure(val message: String, val cause: Throwable? = null) : ExportJobOutcome

    val notificationText: String
        get() = when (this) {
            is Single -> "已保存 ${result.width} × ${result.height}"
            is Batch -> "已保存 ${result.succeeded} 张 · 失败 ${result.failures.size}"
            Cancelled -> "导出已取消"
            is SingleFailure -> message ?: "导出失败"
            is BatchFailure -> message ?: "批量导出失败"
        }
}

internal interface ExportJobListener {
    fun onJobProgress(jobId: String, percent: Int, detail: String?)
    fun onJobFinished(jobId: String, outcome: ExportJobOutcome)
}

/** Process-local queue: the service owns the engine, while the Activity only owns its listener. */
internal object ForegroundExportManager {
    internal const val ACTION_ENQUEUE = "dev.cxo.filmpack.app.action.EXPORT_ENQUEUE"
    internal const val ACTION_CANCEL = "dev.cxo.filmpack.app.action.EXPORT_CANCEL"
    internal const val EXTRA_JOB_ID = "cxo.export.job_id"

    private val queue = LinkedBlockingQueue<ExportJob>()
    private val jobs = ConcurrentHashMap<String, ExportJob>()
    private val listeners = ConcurrentHashMap<String, WeakReference<ExportJobListener>>()
    private val handler = Handler(Looper.getMainLooper())
    private val activeJobId = AtomicReference<String?>(null)
    private val foregroundDemand = AtomicBoolean(false)
    internal var service: ForegroundExportService? = null
        private set

    /** Android 13+ blocks starting a notification-owning service without this grant. */
    fun canUseForeground(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return true
        return context.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED
    }

    fun attach(service: ForegroundExportService) {
        this.service = service
    }

    fun detach(service: ForegroundExportService) {
        if (this.service === service) this.service = null
    }

    @Synchronized
    fun submit(context: Context, job: ExportJob, listener: ExportJobListener?): String? {
        if (!queue.offer(job)) return null
        jobs[job.id] = job
        listeners[job.id] = WeakReference(listener ?: object : ExportJobListener {
            override fun onJobProgress(jobId: String, percent: Int, detail: String?) = Unit
            override fun onJobFinished(jobId: String, outcome: ExportJobOutcome) = Unit
        })
        if (!startServiceSafely(context, job.id)) {
            queue.remove(job)
            jobs.remove(job.id)
            listeners.remove(job.id)
            return null
        }
        service?.refreshNotification()
        return job.id
    }

    internal fun startServiceSafely(context: Context, jobId: String): Boolean {
        if (jobId.isEmpty()) return false
        return try {
            val intent = Intent(context, ForegroundExportService::class.java).apply {
                action = ACTION_ENQUEUE
                putExtra(EXTRA_JOB_ID, jobId)
            }
            context.startForegroundService(intent)
            true
        } catch (_: SecurityException) {
            false
        } catch (_: IllegalStateException) {
            false
        }
    }

    @Synchronized
    fun cancel(jobId: String?) {
        if (jobId == null || jobId.isBlank()) return
        jobs[jobId]?.cancel()
        service?.updateNotification(jobId, null, percent = 0)
    }

    @Synchronized
    fun cancelActiveOrNext() {
        val target = activeJobId.get() ?: queue.peek()?.id ?: return
        jobs[target]?.cancel()
        service?.updateNotification(target, null, percent = 0)
    }

    @Synchronized
    fun moveToBackground(jobId: String) {
        val job = jobs[jobId] ?: return
        job.background.set(true)
        service?.applyDemandPriority()
        service?.refreshNotification()
    }

    /** True while the foreground editor is interacting/rendering. When it goes
     * idle this flips false and a background export automatically speeds up. */
    fun setForegroundDemand(demand: Boolean) {
        if (foregroundDemand.getAndSet(demand) == demand) return
        service?.applyDemandPriority()
    }

    internal fun hasForegroundDemand(): Boolean = foregroundDemand.get()

    internal fun activeJobEntry(): ExportJob? = activeJobId.get()?.let { jobs[it] }

    internal fun job(jobId: String): ExportJob? = jobs[jobId]

    @Synchronized
    internal fun take(): ExportJob? = queue.poll().also { taken ->
        if (taken != null) activeJobId.set(taken.id) else activeJobId.set(null)
    }

    @Synchronized
    internal fun isQueueEmpty(): Boolean = queue.isEmpty()

    internal fun publishProgress(jobId: String, percent: Int, detail: String?) {
        val job = jobs[jobId]
        if (detail != null) job?.progressDetail = detail
        val listener = listeners[jobId]?.get() ?: return
        handler.post { listener.onJobProgress(jobId, percent.coerceIn(0, 100), detail) }
    }

    internal fun publishFinished(jobId: String, outcome: ExportJobOutcome) {
        val listener = listeners.remove(jobId)?.get()
        jobs.remove(jobId)
        activeJobId.compareAndSet(jobId, null)
        listener?.let { handler.post { it.onJobFinished(jobId, outcome) } }
    }

    internal fun activeJobId(): String? = this.activeJobId.get()

    internal fun hasUnfinishedJobs(): Boolean = jobs.isNotEmpty() || !queue.isEmpty()

    internal fun queuedCount(): Int = queue.size

    /** Total photographs still to process (running + queued jobs). */
    internal fun pendingItems(): Int = jobs.values.sumOf { it.itemCount }

    internal fun queuedItems(): Int = queue.sumOf { it.itemCount }

    internal fun nextQueuedJob(): ExportJob? = queue.peek()
}

internal class ForegroundExportService : Service() {
    companion object {
        private const val CHANNEL_ID = "cxo_export"
        private const val NOTIFICATION_ID = 101_700
        private const val TAG = "CXOExport"
        private const val IDLE_BEFORE_STOP_MS = 1_000L
        /** Android sheds notification updates above ~5/s; tile-level progress
         * can fire far more often than that, so cap routine refreshes. */
        private const val NOTIFICATION_THROTTLE_MS = 250L
    }

    private val executor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "cxo-foreground-export").apply { isDaemon = true }
    }
    private var engine: PhotoProcessor? = null
    private var grainStore: GrainPackStore? = null
    private var grainIdentifiers: List<String> = emptyList()
    private val wakeLock = AtomicReference<PowerManager.WakeLock?>(null)
    private var foregroundStarted = false
    private var destroyed = false
    private val workerActive = AtomicBoolean(false)
    @Volatile private var workerThread: Thread? = null
    @Volatile private var currentPercent = 0
    @Volatile private var lastNotificationMs = 0L
    private val mainHandler = Handler(Looper.getMainLooper())
    private val stopRunnable = Runnable {
        if (destroyed) return@Runnable
        if (workerActive.get()) return@Runnable
        if (!ForegroundExportManager.isQueueEmpty()) {
            startWorker()
            return@Runnable
        }
        closeEngine()
        stopForeground(true)
        foregroundStarted = false
        stopSelf()
    }

    override fun onCreate() {
        super.onCreate()
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(NotificationChannel(CHANNEL_ID, "CXO 导出", NotificationManager.IMPORTANCE_LOW))
        ForegroundExportManager.attach(this)
        startForeground(NOTIFICATION_ID, buildInitialNotification())
        foregroundStarted = true
        startWorker()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        mainHandler.removeCallbacks(stopRunnable)
        // A second queued job must not replace the running job's progress
        // notification with the initial "准备导出…" text.
        if (!foregroundStarted) {
            startForeground(NOTIFICATION_ID, buildInitialNotification())
            foregroundStarted = true
        }
        val action = intent?.action
        if (action == ForegroundExportManager.ACTION_CANCEL) {
            val jobId = intent.getStringExtra(ForegroundExportManager.EXTRA_JOB_ID)
            if (jobId.isNullOrBlank()) ForegroundExportManager.cancelActiveOrNext()
            else ForegroundExportManager.cancel(jobId)
            if (!workerActive.get()) {
                if (!ForegroundExportManager.isQueueEmpty()) startWorker()
                else mainHandler.postDelayed(stopRunnable, IDLE_BEFORE_STOP_MS)
            }
        } else {
            startWorker()
        }
        return START_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        // The task swiping away must not cancel a foreground export; only the
        // notification action or an explicit UI cancel owns cancellation.
        super.onTaskRemoved(rootIntent)
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        destroyed = true
        mainHandler.removeCallbacks(stopRunnable)
        ForegroundExportManager.cancel(ForegroundExportManager.activeJobId())
        executor.shutdownNow()
        val terminated = runCatching { executor.awaitTermination(2L, TimeUnit.SECONDS) }.getOrDefault(false)
        // A job still unwinding owns its engine. It will close it from runJobs
        // once cancelled; racing a native close here can crash the export.
        if (terminated) closeEngine()
        ForegroundExportManager.detach(this)
        runCatching {
            (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager)
                .cancel(NOTIFICATION_ID)
        }
        stopForeground(true)
        foregroundStarted = false
        super.onDestroy()
    }

    private fun startWorker() {
        if (destroyed || !workerActive.compareAndSet(false, true)) return
        try {
            executor.execute {
                workerThread = Thread.currentThread()
                try {
                    runJobs()
                } finally {
                    if (workerThread === Thread.currentThread()) workerThread = null
                    workerActive.set(false)
                    if (destroyed) {
                        closeEngine()
                    } else {
                        mainHandler.post {
                            if (destroyed) return@post
                            if (!ForegroundExportManager.isQueueEmpty()) startWorker()
                            else mainHandler.postDelayed(stopRunnable, IDLE_BEFORE_STOP_MS)
                        }
                    }
                }
            }
        } catch (error: Throwable) {
            workerActive.set(false)
            Log.w(TAG, "export worker could not start", error)
        }
    }

    private fun runJobs() {
        if (engine == null || grainStore == null) {
            try {
                engine = PhotoProcessor(applicationContext)
                grainStore = GrainPackStore(applicationContext)
                grainIdentifiers = runCatching { grainStore?.openInstalled() ?: emptyList() }
                    .getOrDefault(emptyList())
            } catch (error: Throwable) {
                Log.w(TAG, "export engine initialization failed", error)
                closeEngine()
            }
        }
        while (true) {
            val job = ForegroundExportManager.take() ?: break
            runJob(job)
        }
    }

    internal fun applyDemandPriority() {
        val job = ForegroundExportManager.activeJobEntry() ?: return
        if (!job.background.get()) return
        val thread = workerThread ?: return
        setThreadPriority(thread, ForegroundExportManager.hasForegroundDemand())
    }

    private fun setWorkerPriority(lowPriority: Boolean) {
        setThreadPriority(Thread.currentThread(), lowPriority)
    }

    private fun setThreadPriority(thread: Thread, lowPriority: Boolean) {
        val priority = if (lowPriority) Process.THREAD_PRIORITY_BACKGROUND else Process.THREAD_PRIORITY_DEFAULT
        runCatching { Process.setThreadPriority(thread.id.toInt(), priority) }
            .onFailure {
                runCatching {
                    thread.priority = if (lowPriority) Thread.MIN_PRIORITY else Thread.NORM_PRIORITY
                }
            }
    }

    @SuppressLint("Wakelock")
    private fun runJob(job: ExportJob) {
        setWorkerPriority(job.background.get() && ForegroundExportManager.hasForegroundDemand())
        val lock = (getSystemService(Context.POWER_SERVICE) as PowerManager)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "cxo:foreground-export")
        var currentDetail = job.progressDetail ?: job.title
        currentPercent = 0
        try {
            lock.acquire()
            ForegroundExportManager.publishProgress(job.id, 0, currentDetail)
            updateNotification(job.id, currentDetail, 0)
            val outcome = try {
                val localEngine = engine
                val store = grainStore
                if (localEngine == null || store == null) {
                    ExportJobOutcome.SingleFailure("导出引擎尚未初始化")
                } else {
                    job.execute(
                        this,
                        localEngine,
                        store,
                        grainIdentifiers,
                        { percent, detail ->
                            if (detail != null) currentDetail = detail
                            currentPercent = percent
                            ForegroundExportManager.publishProgress(job.id, percent, currentDetail)
                            val now = SystemClock.elapsedRealtime()
                            if (percent >= 100 || now - lastNotificationMs >= NOTIFICATION_THROTTLE_MS) {
                                updateNotification(job.id, currentDetail, percent)
                            }
                        }
                    )
                }
            } catch (error: Throwable) {
                Log.w(TAG, "export job ${job.id} failed", error)
                if (error is java.util.concurrent.CancellationException) ExportJobOutcome.Cancelled
                else ExportJobOutcome.SingleFailure(error.message ?: "导出失败", error)
            }
            currentPercent = 100
            ForegroundExportManager.publishFinished(job.id, outcome)
            // Keep the foreground notification briefly after the last job; the
            // service stops only after an idle grace period so a quick follow-up
            // job cannot be stranded behind a stopping worker. The same notification
            // is reused for the next queued job.
            updateNotification(job, outcome.notificationText, 100, ongoing = true)
        } catch (error: Throwable) {
            Log.w(TAG, "export worker failed", error)
            currentPercent = 0
            ForegroundExportManager.publishFinished(job.id, ExportJobOutcome.SingleFailure(error.message ?: "导出失败", error))
            updateNotification(job, error.message ?: "导出失败", 0, ongoing = true)
        } finally {
            job.progressDetail = null
            job.progressStats = null
            runCatching { if (lock.isHeld) lock.release() }
            wakeLock.set(null)
        }
    }

    private fun closeEngine() {
        runCatching { grainStore?.close() }
        grainStore = null
        runCatching { engine?.close() }
        engine = null
    }

    private fun buildInitialNotification(): Notification {
        val cancel = cancelIntent()
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_cxo_export)
            .setContentTitle("CXO FilmPack 导出")
            .setContentText("准备导出…")
            .setContentIntent(contentIntent())
            .setWhen(System.currentTimeMillis())
            .setShowWhen(false)
            .setOngoing(true)
            .setAutoCancel(false)
            .setProgress(100, 0, false)
            .addAction(Notification.Action.Builder(
                R.drawable.ic_cxo_export, "取消", cancel
            ).build())
            .setDeleteIntent(cancel)
            .build()
    }

    internal fun updateNotification(jobId: String?, detail: String?, percent: Int, ongoing: Boolean = true) {
        if (jobId == null) return
        val job = ForegroundExportManager.job(jobId) ?: return
        updateNotification(job, detail ?: job.progressDetail ?: job.title, percent, ongoing)
    }

    internal fun refreshNotification() {
        val job = ForegroundExportManager.activeJobEntry() ?: ForegroundExportManager.nextQueuedJob() ?: return
        updateNotification(job, job.progressDetail ?: job.title, currentPercent, ongoing = true)
    }

    private fun updateNotification(job: ExportJob, detail: String, percent: Int, ongoing: Boolean = true) {
        lastNotificationMs = SystemClock.elapsedRealtime()
        val pendingItems = ForegroundExportManager.pendingItems()
        val queuedItems = ForegroundExportManager.queuedItems()
        val title = if (pendingItems > 1) "正在导出 $pendingItems 张" else job.title
        val queueSuffix = if (queuedItems > 0) " · 另有 $queuedItems 张排队" else ""
        val text = detail.ifBlank { job.title } + queueSuffix
        runCatching {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (ongoing) {
                nm.notify(
                    NOTIFICATION_ID,
                    Notification.Builder(this, CHANNEL_ID)
                        .setSmallIcon(R.drawable.ic_cxo_export)
                        .setContentTitle(title)
                        .setContentText(text)
                        .setStyle(Notification.BigTextStyle().bigText(text))
                        .setContentIntent(contentIntent())
                        .setWhen(System.currentTimeMillis())
                        .setShowWhen(false)
                        .setOngoing(true)
                        .setProgress(100, percent.coerceIn(0, 100), false)
                        .addAction(cancelAction())
                        .setDeleteIntent(cancelIntent())
                        .build()
                )
            } else {
                nm.cancel(NOTIFICATION_ID)
            }
        }
    }

    private fun contentIntent(): PendingIntent {
        val intent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        return PendingIntent.getActivity(
            this, 101_702, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun cancelAction(): Notification.Action {
        return Notification.Action.Builder(
            R.drawable.ic_cxo_export, "取消", cancelIntent()
        ).build()
    }

    private fun cancelIntent(): PendingIntent {
        val intent = Intent(this, ForegroundExportService::class.java).apply {
            action = ForegroundExportManager.ACTION_CANCEL
            putExtra(ForegroundExportManager.EXTRA_JOB_ID, ForegroundExportManager.activeJobId())
        }
        return PendingIntent.getService(
            this, 101_701, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }
}
