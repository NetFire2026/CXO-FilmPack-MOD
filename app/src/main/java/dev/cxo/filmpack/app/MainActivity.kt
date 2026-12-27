package dev.cxo.filmpack.app

import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Typeface
import android.content.res.Configuration
import android.os.Build
import android.os.Process
import android.provider.DocumentsContract
import android.view.MotionEvent
import android.view.ViewGroup
import android.view.WindowInsets
import dev.cxo.filmpack.app.ui.EditorPalette
import dev.cxo.filmpack.app.ui.CatalogGlassButton
import dev.cxo.filmpack.app.ui.CatalogGlassSlider
import dev.cxo.filmpack.app.ui.CatalogGlassToggle
import dev.cxo.filmpack.app.ui.SliderAxisScrollView
import dev.cxo.filmpack.app.ui.CatalogGlassEnvironment
import dev.cxo.filmpack.app.ui.ZoomablePreviewImageView
import dev.cxo.filmpack.app.ui.ZoomState
import dev.cxo.filmpack.app.ui.catalogWindow
import dev.cxo.filmpack.app.ui.catalogSheet
import dev.cxo.filmpack.app.ui.EditorIcon
import dev.cxo.filmpack.app.ui.FilmCard
import dev.cxo.filmpack.app.ui.LibraryGridAdapter
import dev.cxo.filmpack.app.ui.LibraryFlowLayout
import dev.cxo.filmpack.app.ui.LibraryPhotoTile
import dev.cxo.filmpack.app.ui.EditorFilmstripTile
import dev.cxo.filmpack.app.ui.HistogramOverlayView
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.animation.ValueAnimator
import android.view.animation.DecelerateInterpolator
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.*
import dev.cxo.filmpack.core.NativeGrain8Geometry
import dev.cxo.filmpack.app.post.*
import dev.cxo.filmpack.core.PostProcessSettings
import dev.cxo.filmpack.core.ToneCurvePreset
import java.util.concurrent.CancellationException
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/** Dark photo workbench; all photo processing stays on its existing serial worker. */
class MainActivity : ComponentActivity() {
    private val worker = Executors.newSingleThreadExecutor()
    /** Detail tiles have their own queue: a zoom must never wait behind a
     * preview render, and a preview must never wait behind a 1:1 tile. */
    private val detailWorker = Executors.newSingleThreadExecutor { task -> Thread(task, "cxo-detail") }
    private val detailGeneration = AtomicInteger()
    private val detailCache = DetailTileCache()
    private var detailStatusText: String? = null
    private val imageGeneration = AtomicInteger()
    private val previewGeneration = AtomicInteger()
    private val previewBarrier = AtomicInteger()
    private val previewBaseCache = PreviewBaseCache() // worker-owned
    private val previewDiskCacheDelegate = lazy { PreviewDiskCache(applicationContext) }
    private val previewDiskCache by previewDiskCacheDelegate
    /** Content identity of the photo currently open. Stable across reopens of
     * the same untouched file, which is what lets the developed base — and not
     * just its decoded input — survive a trip through the gallery. */
    private val photoToken = java.util.concurrent.atomic.AtomicReference("")
    private data class PreviewKey(val photo: String, val film: String, val intensity: Int, val grain: GrainSettings, val development: PostProcessSettings)
    private data class PreviewRequest(val generation: Int, val barrier: Int, val key: PreviewKey,
        val source: Bitmap, val film: FilmChoice, val uri: Uri?, val metadata: PhotoGrainPreview?,
        val post: PostEditingSettings, val interactive: Boolean, val preciseAfter: Boolean = false)
    private var pendingPreview: PreviewRequest? = null
    private var previewTaskRunning = false
    private var previewInteraction = false
    private var precisePreviewReady = false
    private val exportCancelled = AtomicBoolean()
    @Volatile private var destroyed = false
    private var processor: PhotoProcessor? = null
    private var films: List<FilmChoice> = emptyList()
    private var selectedFilm: FilmChoice? = null
    private var sourceUri: Uri? = null
    /** Why the last load produced no pixels, or null. The editor stays on this
     * photo instead of dropping back to an empty canvas: a format the decoder
     * cannot read is a property of one photo, not a reason to lose the
     * filmstrip. Swiping to a neighbour has to keep working from here. */
    private var photoLoadFailure: String? = null
    private val PLACEHOLDER_IDLE = "◎\n\n每一张照片，都有胶片的可能\n\n轻点导入照片\nRAW · JPEG · PNG\nHEIC 视系统支持"
    private var original: Bitmap? = null
    private var rendered: Bitmap? = null
    private var loading = false
    private var rendering = false
    private var exporting = false
    private var choosingDestination = false
    private var showOriginal = false
    private var pendingExportFilm: FilmChoice? = null
    private var exportSettingsDialog: AlertDialog? = null
    private var pendingExportSettings = ExportSettings()
    private var intensity = 100
    private var pendingExportIntensity = 100
    private var applyingIntensity = false
    private var restoredFilmToken: String? = null
    private var restoredIntensity = 100
    private var filmDialog: AlertDialog? = null
    private var filmInfoDialog: AlertDialog? = null
    private val filmDescriptions by lazy {
        org.json.JSONObject(assets.open("film-descriptions-zh.json").bufferedReader().use { it.readText() })
    }
    private var grainDialog: AlertDialog? = null
    private var grainStore: GrainPackStore? = null // Used only on the single worker.
    private var grainIdentifiers: List<String> = emptyList()
    private var grainSettings = GrainSettings()
    private var postSettings = PostEditingSettings()
    private var pendingExportPost = PostEditingSettings()
    private var postDialog: AlertDialog? = null
    private var editorModule = 0
    private var postModuleView: View? = null
    private var postPanel: PostSettingsPanel? = null
    private var filmModuleView: View? = null
    private var grainModuleView: View? = null
    private var grainSummaryLabel: TextView? = null
    private lateinit var filmModuleButton: CatalogGlassButton
    private lateinit var grainModuleButton: CatalogGlassButton
    private lateinit var postModuleButton: CatalogGlassButton
    private var editorStatusOverlay: LinearLayout? = null
    /** Persistent "where did these pixels come from" badge. Unlike the status
     * line it is never overwritten by transient text, and unlike the old notice
     * it survives a cache hit because it is re-read from the base sidecar. */
    private var sourceBadge: TextView? = null
    private var pixelSource: PixelSource? = null
    private var startupFailure: String? = null
    private var filmstripVisible = false
    private var histogramUserEnabled = false
    private var histogramView: HistogramOverlayView? = null
    private val histogramGeneration = AtomicInteger()
    private var grainPreview: PhotoGrainPreview? = null
    // Set when the last load ran with grain enabled but produced no grain
    // geometry (an unusable-RAW fallback): renderPreview must not reload again
    // in a loop, and renders without a grain layer as before.
    private var grainUnavailable = false
    private var pendingExportGrain = GrainSettings()
    private var pendingExportPreview: PhotoGrainPreview? = null
    private var pendingBatchItems = emptyList<BatchPhotoItem>()
    private var pendingExportTargetPhotos = emptyList<LibraryPhoto>()
    private var batchExporting = false
    private var lastBatchPercent = 0
    private var batchResultDialog: AlertDialog? = null
    private var importSourceDialog: AlertDialog? = null
    private var recipeMenuDialog: AlertDialog? = null
    private var copyMaskDialog: AlertDialog? = null
    private var batchProgressDialog: AlertDialog? = null
    private var batchProgressThumb: ImageView? = null
    private var batchProgressTitle: TextView? = null
    private var batchProgressDetail: TextView? = null
    private var batchProgressBar: ProgressBar? = null
    private var batchProgressStats: TextView? = null
    private var batchProgressCancel: CatalogGlassButton? = null
    private var batchProgressFailureScroll: ScrollView? = null
    private var batchProgressFailureText: TextView? = null
    private var batchCancelArmed = false
    private var importingPack = false
    private val packCancelled = AtomicBoolean()
    private val preferences by lazy { getSharedPreferences("photo-settings",MODE_PRIVATE) }

    // Lightroom-style persistent photo library state
    private lateinit var libraryStore: PhotoLibraryStore
    private val libraryPhotos = mutableListOf<LibraryPhoto>()
    // Thumbnails in order of last use. Past the byte budget the least recently
    // shown ones are dropped, not recycled: a tile may still be drawing one,
    // and binding that tile again reloads it from the disk cache.
    private val libraryThumbs = object : LinkedHashMap<String, Bitmap>(16, 0.75f, true) {
        private var bytes = 0
        override fun put(key: String, value: Bitmap): Bitmap? {
            val previous = super.put(key, value)
            bytes += value.allocationByteCount - (previous?.allocationByteCount ?: 0)
            val eldest = entries.iterator()
            while (bytes > LIBRARY_THUMB_BYTES && eldest.hasNext()) {
                val entry = eldest.next()
                bytes -= entry.value.allocationByteCount
                eldest.remove()
            }
            return previous
        }
        override fun remove(key: String): Bitmap? = super.remove(key)?.also { bytes -= it.allocationByteCount }
        override fun clear() { super.clear(); bytes = 0 }
    }
    private val libraryThumbLoading = mutableSetOf<String>()
    private val thumbExecutor = Executors.newSingleThreadExecutor()
    // First-paint thumbnails are cheap provider reads, so two of them can run
    // alongside the serial precise queue without competing for decoder memory.
    private val quickThumbExecutor = Executors.newFixedThreadPool(2)
    private val histogramExecutor = Executors.newSingleThreadExecutor()
    /** Catalog writes stay off the UI thread: a single writer thread drains only
     *  the latest snapshot, so a slider release or film-card tap never waits on
     *  fsync. Lifecycle hooks and one-shot actions flush synchronously. */
    private val librarySaveExecutor = Executors.newSingleThreadExecutor { task ->
        Thread(task, "cxo-library-save").apply { isDaemon = true }
    }
    /** Guards the queued snapshot state only; never held across disk I/O. */
    private val librarySaveLock = Any()
    private var pendingLibrarySnapshot: List<LibraryPhoto>? = null
    private var librarySaveRunning = false
    private var librarySaveGeneration = 0L
    /** Serializes the actual store writes: the writer thread and a synchronous
     *  flush can race, and an older snapshot must never land after a newer one. */
    private val libraryWriteLock = Any()
    private var libraryCommittedGeneration = 0L
    /** Generation of the newest snapshot a synchronous flush has already attempted.
     *  Any older queued snapshot is superseded and must not be written afterwards. */
    private var libraryFlushedGeneration = 0L
    /** Main-thread high-water mark so a stale writer callback cannot undo a newer outcome. */
    private var librarySaveUiGeneration = 0L
    private var libraryLoadFailure: String? = null
    private var librarySaveFailure: String? = null
    private var libraryRecoveryDialog: AlertDialog? = null
    private var inEditor = false
    private var activePhotoId: String? = null
    private var multiSelectMode = false
    private val selectedPhotoIds = linkedSetOf<String>()
    private var copiedRecipe: PhotoRecipe? = null
    private var copiedMask = CopySettingsMask()
    /** The sync-all sheet's ticks are kept apart from the copy sheet's: one is
     *  written into every photo, the other is pasted onto a selection. */
    private var syncMask = CopySettingsMask()
    private var safTreeUri: Uri? = null
    private var safTreeLabel: String = ""
    /** A folder chosen in this session whose grant could not be persisted. It
     *  stays the batch destination until the process goes away with the grant. */
    private var sessionSafTree: Uri? = null
    private var sessionSafTreeLabel: String = ""
    private var safPickerForSettingsOnly = false
    /** The open grain sheet's starting value, and what it last published live.
     *  A configuration change rebuilds the sheet from them; any other dismissal
     *  rolls the live value back to the base. */
    private var grainSheetBase: GrainSettings? = null
    private var grainSheetLive: GrainSettings? = null
    private var safPickerLabelView: TextView? = null
    private var libraryAdapter: LibraryGridAdapter? = null
    /** Flow (waterfall) mode shows each frame whole; the square grid stays available. */
    private var libraryFlowMode = false
    private val libraryFlowTiles = HashMap<String, LibraryPhotoTile>()
    private var libraryFlowIds: List<String> = emptyList()

    private lateinit var libraryContainer: LinearLayout
    private lateinit var editorContainer: LinearLayout
    private lateinit var librarySubtitle: TextView
    private lateinit var librarySelectButton: CatalogGlassButton
    private lateinit var libraryImportButton: CatalogGlassButton
    private lateinit var librarySelectDoneButton: CatalogGlassButton
    private lateinit var librarySelectAllButton: CatalogGlassButton
    private lateinit var libraryHeaderNormal: LinearLayout
    private lateinit var libraryHeaderSelect: LinearLayout
    private lateinit var librarySelectTitle: TextView
    private lateinit var libraryClipboardBar: LinearLayout
    private lateinit var libraryClipboardLabel: TextView
    private lateinit var libraryGrid: GridView
    private lateinit var libraryFlowScroll: ScrollView
    private lateinit var libraryFlowLayout: LibraryFlowLayout
    private lateinit var libraryLayoutButton: CatalogGlassButton
    private lateinit var libraryEmptyState: LinearLayout
    private lateinit var libraryMultiActionBar: LinearLayout
    private lateinit var libraryPasteButton: CatalogGlassButton
    private lateinit var libraryBatchExportButton: CatalogGlassButton
    private lateinit var libraryRemoveButton: CatalogGlassButton

    private lateinit var editorHeaderTitle: TextView
    private lateinit var editorHeaderSubtitle: TextView
    private lateinit var editorBackButton: CatalogGlassButton
    private lateinit var editorRecipeButton: CatalogGlassButton
    private lateinit var editorFilmstripScroll: HorizontalScrollView
    private lateinit var editorFilmstripRow: LinearLayout

    private lateinit var photo: ZoomablePreviewImageView
    private lateinit var placeholder: TextView
    private lateinit var importButton: CatalogGlassButton
    private lateinit var exportButton: CatalogGlassButton
    private lateinit var filmButton: CatalogGlassButton
    private lateinit var cancelButton: CatalogGlassButton
    private lateinit var progress: ProgressBar
    private lateinit var status: TextView
    private lateinit var photoInfo: TextView
    private lateinit var intensitySlider: CatalogGlassSlider
    private lateinit var intensityValue: TextView
    private lateinit var resetIntensityButton: CatalogGlassButton
    private lateinit var grainButton: CatalogGlassButton

    private var glassEnvironment = CatalogGlassEnvironment()
    private val filmCards = linkedMapOf<String, FilmCard>()
    private val thumbnailCache = linkedMapOf<String, Bitmap>()
    private lateinit var filmStrip: LinearLayout
    private lateinit var filmScroll: HorizontalScrollView
    private var stripSelectionToken: String? = null
    private var thumbnailTaskRunning = false
    private val thumbnailViewport = AtomicInteger()
    private var thumbnailWantedTokens = emptyList<String>()
    private val thumbnailUnavailable = mutableSetOf<String>()
    private val thumbnailRefresh = Runnable { requestFilmThumbnails() }
    private lateinit var favoriteButton: CatalogGlassButton
    private var stripTokens = emptyList<String>()
    private var editorDrawer: FrameLayout? = null
    private var editorDrawerTitle: TextView? = null
    private var editorDrawerExpanded = false
    private var drawerAnimator: ValueAnimator? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        DiagTrace.attach(applicationContext)
        libraryStore = PhotoLibraryStore(applicationContext)
        libraryPhotos.clear()
        try {
            libraryPhotos.addAll(libraryStore.load())
        } catch (failure: Exception) {
            libraryLoadFailure = failure.message ?: "无法读取图库"
        }
        safTreeUri = preferences.getString("export.safTreeUri", null)?.let(Uri::parse)
        safTreeLabel = preferences.getString("export.safTreeLabel", "") ?: ""
        histogramUserEnabled = preferences.getBoolean("editor.histogramEnabled", false)
        // Square grid is the factory default; the waterfall is an explicit
        // opt-in that must not be inherited from a previous install's
        // remembered choice (the legacy "library.flowLayout" key stays behind
        // so every build starts on the grid again).
        libraryFlowMode = preferences.getBoolean("library.layoutFlow", false)
        restoredFilmToken = savedInstanceState?.getString("film")
        restoredIntensity = savedInstanceState?.getInt("intensity", 100)?.coerceIn(0, 200) ?: 100
        intensity = restoredIntensity
        grainSettings = GrainSettings.read(preferences)
        postSettings = PostEditingSettings.read(preferences)
        val restoredUri = savedInstanceState?.getString("uri")?.let(Uri::parse)
        inEditor = savedInstanceState?.getBoolean("inEditor", restoredUri != null) ?: (restoredUri != null)
        activePhotoId = savedInstanceState?.getString("activePhotoId")
        // onPause and onSaveInstanceState persist first, so the entry holds the
        // editor state the process died with. The preference values above are
        // the last ones edited on any photo: left in place, the next onPause
        // writes them into this photo whenever nothing reopens it (a cancelled
        // or failed load), or before the startup task has finished.
        if (activePhotoId != null) {
            libraryPhotos.firstOrNull { it.id == activePhotoId }?.let {
                grainSettings = it.recipe.grain
                postSettings = it.recipe.post
            }
        }
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                when {
                    exporting -> return
                    inEditor -> showLibrary()
                    multiSelectMode -> exitMultiSelect()
                    else -> {
                        isEnabled = false
                        onBackPressedDispatcher.onBackPressed()
                        isEnabled = true
                    }
                }
            }
        })
        buildUi()
        // Pre-decode thumbnail trimming was removed: clearing libraryThumbs while
        // the grid's tile request is still in flight left those cells blank until
        // the serial pipeline reached them, and tiles already hold the same
        // bitmap so the map clear freed almost nothing.
        val restoredLibraryWarning = libraryStore.takeLoadWarning()
        window.decorView.post {
            if (!destroyed) {
                if (libraryLoadFailure != null) showLibraryRecovery()
                else restoredLibraryWarning?.let {
                    AlertDialog.Builder(this).setTitle("图库已恢复").setMessage(it)
                        .setPositiveButton("知道了", null).show()
                }
            }
        }
        status.text = "正在准备胶片与内置颗粒…"
        updateControls()
        worker.execute {
            try {
                val engine = PhotoProcessor(applicationContext)
                val available = engine.films
                val store = GrainPackStore(applicationContext)
                grainStore = store
                val grainResult = runCatching { store.openInstalled() }
                val installedGrains = grainResult.getOrDefault(emptyList())
                runOnUiThread {
                    if (!destroyed) {
                        processor = engine
                        films = available
                        grainIdentifiers = installedGrains
                        selectedFilm = films.firstOrNull { it.token == restoredFilmToken }
                            ?: defaultFilm()
                        status.text = if (films.isEmpty()) "没有可用的胶片效果。"
                            else if (grainResult.isFailure) "内置颗粒准备失败：${grainResult.exceptionOrNull()?.message}"
                            else ""
                        startupFailure = status.text.toString().takeIf { it.isNotBlank() }
                        updateControls()
                        refreshLibraryUi()
                        // The editor keeps its photo while the library is showing,
                        // so the URI alone does not mean the editor was on screen.
                        if (inEditor && restoredUri != null && selectedFilm != null && libraryLoadFailure == null) {
                            val existing = libraryPhotos.firstOrNull { it.id == activePhotoId }
                                ?: libraryPhotos.firstOrNull { it.uriString == restoredUri.toString() }
                            if (existing != null) openLibraryPhoto(existing) else loadPhoto(restoredUri)
                        }
                        // Debug builds only: open an arbitrary path without dragging
                        // it through SAF, so a JPEG/PNG can be exercised from adb.
                        // loadPhoto() adds a catalog entry; a path the sandbox
                        // cannot read (no storage permission) is pruned from the
                        // catalog at the next load, so the tile never sticks.
                        if (applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0) {
                            DebugFlags.text("debug.cxo.open")?.trim()?.takeIf { it.startsWith("/") }?.let { path ->
                                val uri = Uri.fromFile(java.io.File(path))
                                val existing = libraryPhotos.firstOrNull { it.uriString == uri.toString() }
                                if (existing != null) openLibraryPhoto(existing) else loadPhoto(uri)
                            }
                        }
                    }
                }
            } catch (failure: Throwable) {
                runOnUiThread { if (!destroyed) {
                    startupFailure = "胶片加载失败：${failureText(failure, "请检查可用存储空间")}"
                    status.text = startupFailure
                    updateControls()
                } }
            }
        }
    }

    private fun defaultFilm(): FilmChoice? =
        films.firstOrNull { it.name.contains("Portra", true) && it.name.contains("400") } ?: films.firstOrNull()

    private fun filmForToken(token: String?): FilmChoice? =
        token?.takeIf { it.isNotBlank() }?.let { t -> films.firstOrNull { it.token == t } } ?: defaultFilm()

    private fun filmShortName(token: String?): String? =
        token?.takeIf { it.isNotBlank() }?.let { t ->
            films.firstOrNull { it.token == t }?.name?.replace("Fujifilm ", "")?.replace("Kodak ", "")
        }

    private fun buildUi() {
        window.statusBarColor = EditorPalette.background
        window.navigationBarColor = EditorPalette.background
        window.decorView.systemUiVisibility = 0
        if (Build.VERSION.SDK_INT >= 30) window.setDecorFitsSystemWindows(false)
        glassEnvironment = CatalogGlassEnvironment(); filmCards.clear(); stripTokens = emptyList(); stripSelectionToken = null
        val landscape = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        val container = FrameLayout(this).apply {
            clipChildren = false; clipToPadding = false
            setBackgroundColor(EditorPalette.background)
            setOnApplyWindowInsetsListener { view, insets ->
                if (Build.VERSION.SDK_INT >= 30) {
                    val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                    view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
                } else {
                    view.setPadding(insets.systemWindowInsetLeft, insets.systemWindowInsetTop,
                        insets.systemWindowInsetRight, insets.systemWindowInsetBottom)
                }
                insets
            }
        }

        // ==================== 1. LIBRARY GRID SCREEN (Lightroom Library) ====================
        libraryContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            tag = "library_screen"
            clipChildren = false; clipToPadding = false
            background = EditorPalette.agedSurface()
        }
        val libraryHeader = FrameLayout(this).apply {
            tag = "library_header"; clipChildren = false; clipToPadding = false
        }
        libraryHeaderNormal = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL; clipChildren = false; clipToPadding = false
            setPadding(dp(14), 0, dp(14), 0)
            val titleCol = LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_VERTICAL
                addView(label("CXO FilmPack", 19f, EditorPalette.text).apply {
                    typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL); letterSpacing = .025f
                })
                librarySubtitle = label("THE FILM WORKROOM", 9f, EditorPalette.muted).apply {
                    tag = "library_subtitle"; letterSpacing = .14f; setPadding(0, dp(2), 0, 0)
                }
                addView(librarySubtitle)
            }
            addView(titleCol, LinearLayout.LayoutParams(0, -2, 1f))
            libraryLayoutButton = button(if (libraryFlowMode) "流式" else "方图", "library_layout") {
                setLibraryFlowMode(!libraryFlowMode)
            }.apply {
                contentDescription = if (libraryFlowMode) "切换为方形网格" else "切换为流式全图"
            }
            addView(libraryLayoutButton, LinearLayout.LayoutParams(dp(58), dp(58)).apply { marginEnd = dp(4) })
            librarySelectButton = button("选择", "library_select") { enterMultiSelect(null) }.apply {
                contentDescription = "多选图库照片"
            }
            addView(librarySelectButton, LinearLayout.LayoutParams(dp(84), dp(58)).apply { marginEnd = dp(4) })
            libraryImportButton = CatalogGlassButton(this@MainActivity, glassEnvironment, true).apply {
                text = "导入"; tag = "library_import"; contentDescription = "导入照片到图库"
                icon(this, "plus", EditorPalette.background)
                setOnClickListener { showImportSourceSheet() }
            }
            addView(libraryImportButton, LinearLayout.LayoutParams(dp(118), dp(58)))
        }
        libraryHeaderSelect = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL; clipChildren = false; clipToPadding = false
            setPadding(dp(14), 0, dp(14), 0)
            visibility = View.GONE
            librarySelectDoneButton = button("完成", "library_select_done") { exitMultiSelect() }
            addView(librarySelectDoneButton, LinearLayout.LayoutParams(dp(84), dp(58)))
            librarySelectTitle = label("已选 0 张", 16f, EditorPalette.text).apply {
                tag = "library_select_title"; gravity = Gravity.CENTER
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            }
            addView(librarySelectTitle, LinearLayout.LayoutParams(0, -2, 1f))
            librarySelectAllButton = button("全选", "library_select_all") { toggleSelectAll() }
            addView(librarySelectAllButton, LinearLayout.LayoutParams(dp(96), dp(58)))
        }
        libraryHeader.addView(libraryHeaderNormal, FrameLayout.LayoutParams(-1, -1))
        libraryHeader.addView(libraryHeaderSelect, FrameLayout.LayoutParams(-1, -1))
        libraryContainer.addView(libraryHeader, LinearLayout.LayoutParams(-1, dp(64)))

        libraryClipboardBar = LinearLayout(this).apply {
            tag = "library_clipboard_bar"
            gravity = Gravity.CENTER_VERTICAL
            background = EditorPalette.rounded(0x38352820, dp(12).toFloat(), 0x44D9B780)
            setPadding(dp(12), dp(6), dp(8), dp(6))
            visibility = View.GONE
            libraryClipboardLabel = label("", 11f, EditorPalette.accent).apply {
                maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END
            }
            addView(libraryClipboardLabel, LinearLayout.LayoutParams(0, -2, 1f))
            addView(TextView(this@MainActivity).apply {
                text = "清除"; textSize = 11f; setTextColor(EditorPalette.muted)
                setPadding(dp(10), dp(4), dp(10), dp(4))
                setOnClickListener { copiedRecipe = null; refreshLibraryUi() }
            })
        }
        libraryContainer.addView(libraryClipboardBar, LinearLayout.LayoutParams(-1, -2).apply {
            setMargins(dp(14), dp(2), dp(14), dp(6))
        })

        val libraryContent = FrameLayout(this).apply {
            // clipChildren stays at its default (true): with clipping off, the
            // GridView's scrolled content painted above its own top edge and
            // covered the library header (title/buttons) as soon as the grid
            // scrolled. Tickles always live inside this pane anyway.
            clipToPadding = false
            clipChildren = true
        }
        libraryGrid = GridView(this).apply {
            tag = "library_grid"
            numColumns = if (landscape) 4 else 3
            horizontalSpacing = dp(6)
            verticalSpacing = dp(6)
            stretchMode = GridView.STRETCH_COLUMN_WIDTH
            clipToPadding = false
            setPadding(dp(12), dp(6), dp(12), dp(100))
            isVerticalScrollBarEnabled = false
            setOnItemClickListener { _, _, position, _ ->
                libraryPhotos.getOrNull(position)?.let(::onLibraryTileClick)
            }
            setOnItemLongClickListener { _, _, position, _ ->
                libraryPhotos.getOrNull(position)?.let(::onLibraryTileLongClick) ?: false
            }
        }
        libraryAdapter = LibraryGridAdapter(
            context = this,
            photosProvider = { libraryPhotos },
            thumbProvider = { photo -> requestLibraryThumbnail(photo) },
            filmNameProvider = { token -> filmShortName(token) },
            multiSelectProvider = { multiSelectMode },
            selectedIdsProvider = { selectedPhotoIds },
        )
        libraryGrid.adapter = libraryAdapter
        libraryContent.addView(libraryGrid, FrameLayout.LayoutParams(-1, -1))

        // Whole-frame waterfall: same column count as the grid, but each cell is
        // as tall as its own photo so nothing is cropped to a square.
        libraryFlowLayout = LibraryFlowLayout(this).apply {
            tag = "library_flow"
            columns = if (landscape) 4 else 3
            horizontalGap = dp(6)
            verticalGap = dp(6)
            setPadding(dp(12), dp(6), dp(12), dp(100))
        }
        // A fresh layout instance has no children, and syncLibraryFlow would
        // skip the rebuild because the photo ids did not change (rotation via
        // configChanges rebuilds the UI without touching the library data).
        // Forcing the rebuild marker here is what makes the rotated-in
        // waterfall show its thumbnails again.
        libraryFlowTiles.clear()
        libraryFlowIds = emptyList()
        libraryFlowScroll = ScrollView(this).apply {
            tag = "library_flow_scroll"
            isFillViewport = true
            isVerticalScrollBarEnabled = false
            visibility = View.GONE
            addView(libraryFlowLayout, FrameLayout.LayoutParams(-1, -2))
        }
        libraryContent.addView(libraryFlowScroll, FrameLayout.LayoutParams(-1, -1))

        libraryEmptyState = LinearLayout(this).apply {
            tag = "library_empty"
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(28), dp(24), dp(28), dp(40))
            addView(label("◎", 34f, EditorPalette.accent).apply { gravity = Gravity.CENTER })
            addView(label("胶片暗房工作台", 20f, EditorPalette.text).apply {
                gravity = Gravity.CENTER; typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                setPadding(0, dp(12), 0, dp(6))
            })
            addView(label("导入单张或多张照片，独立调色、复制/粘贴设置\n支持 RAW · ProRAW · JPEG · PNG · HEIC", 13f, EditorPalette.muted).apply {
                gravity = Gravity.CENTER; setLineSpacing(dp(5).toFloat(), 1f)
                setPadding(0, 0, 0, dp(24))
            })
            addView(CatalogGlassButton(this@MainActivity, glassEnvironment, true).apply {
                text = "从相册导入照片"; tag = "empty_import_album"
                setOnClickListener { launchImportPhotos(fromFiles = false) }
            }, LinearLayout.LayoutParams(dp(240), dp(64)).apply { bottomMargin = dp(8) })
            addView(button("从文件导入（RAW 等）", "empty_import_files") {
                launchImportPhotos(fromFiles = true)
            }, LinearLayout.LayoutParams(dp(240), dp(60)))
        }
        libraryContent.addView(libraryEmptyState, FrameLayout.LayoutParams(-1, -1))

        libraryMultiActionBar = LinearLayout(this).apply {
            tag = "library_multi_bar"
            gravity = Gravity.CENTER_VERTICAL
            background = EditorPalette.agedSurface()
            elevation = dp(12).toFloat()
            clipChildren = false; clipToPadding = false
            setPadding(dp(12), dp(8), dp(12), dp(10))
            visibility = View.GONE
            libraryPasteButton = button("粘贴设置", "library_paste") { pasteSettingsToSelected() }.apply {
                icon(this, "paste"); maxLines = 1
            }
            addView(libraryPasteButton, LinearLayout.LayoutParams(0, dp(60), 1f).apply { marginEnd = dp(6) })
            libraryBatchExportButton = CatalogGlassButton(this@MainActivity, glassEnvironment, true).apply {
                text = "导出"; tag = "library_export"
                icon(this, "export", EditorPalette.background)
                setOnClickListener { startBatchExportForSelected() }
            }
            addView(libraryBatchExportButton, LinearLayout.LayoutParams(0, dp(60), 1.15f).apply { marginEnd = dp(6) })
            libraryRemoveButton = button("移除", "library_remove") { removeSelectedFromLibrary() }.apply {
                icon(this, "trash"); maxLines = 1
            }
            addView(libraryRemoveButton, LinearLayout.LayoutParams(dp(96), dp(60)))
        }
        libraryContent.addView(libraryMultiActionBar, FrameLayout.LayoutParams(-1, dp(78), Gravity.BOTTOM))
        libraryContainer.addView(libraryContent, LinearLayout.LayoutParams(-1, 0, 1f))

        // ==================== 2. EDITOR SCREEN (Lightroom Loupe View) ====================
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            tag = "editor_screen"
            clipChildren=false;clipToPadding=false
        }
        editorContainer = root
        val header = FrameLayout(this).apply { tag="editor_header";clipChildren=false;clipToPadding=false }
        val headerRow = LinearLayout(this).apply { gravity=Gravity.CENTER_VERTICAL;clipChildren=false;clipToPadding=false;setPadding(dp(8),0,dp(8),0) }
        editorBackButton = button("", "editor_back_library") { showLibrary() }.apply {
            contentDescription = "返回图库"; icon(this, "back")
        }
        importButton = editorBackButton
        headerRow.addView(editorBackButton, LinearLayout.LayoutParams(dp(70), dp(54)))
        val headerTitleBox = LinearLayout(this).apply {
            orientation=LinearLayout.VERTICAL;gravity=Gravity.CENTER
            isClickable=true; isFocusable=true
            setOnClickListener {
                if (libraryPhotos.size > 1) {
                    filmstripVisible = !filmstripVisible
                    refreshEditorHeaderAndFilmstrip()
                }
            }
            editorHeaderTitle = label("CXO FilmPack",14f,EditorPalette.text).apply {
                typeface=Typeface.create("sans-serif-medium",Typeface.NORMAL);letterSpacing=.015f
                maxLines=1; ellipsize=android.text.TextUtils.TruncateAt.MIDDLE
            }
            addView(editorHeaderTitle)
            editorHeaderSubtitle = label("THE FILM WORKROOM",10f,EditorPalette.muted).apply {
                letterSpacing=.08f; setPadding(0,dp(1),0,0); maxLines=1
            }
            addView(editorHeaderSubtitle)
        }
        headerRow.addView(headerTitleBox,LinearLayout.LayoutParams(0,-2,1f).apply {marginStart=dp(2); marginEnd=dp(2)})
        editorRecipeButton = button("", "editor_recipe_menu") { showRecipeMenuSheet() }.apply {
            contentDescription = "复制、粘贴或同步设置"; icon(this, "more")
        }
        headerRow.addView(editorRecipeButton, LinearLayout.LayoutParams(dp(70), dp(54)))
        exportButton = CatalogGlassButton(this,glassEnvironment,true).apply {
            text="导出";tag="export_photo";contentDescription="保存原尺寸照片"
            setOnClickListener { chooseExportDestination() };icon(this,"export",EditorPalette.background)
        }
        headerRow.addView(exportButton,LinearLayout.LayoutParams(dp(118),dp(54)))
        header.addView(headerRow,FrameLayout.LayoutParams(-1,-1))
        root.addView(header,LinearLayout.LayoutParams(-1,dp(56)))

        val body: ViewGroup=if(landscape) LinearLayout(this).apply {orientation=LinearLayout.HORIZONTAL;clipChildren=false;clipToPadding=false}
            else FrameLayout(this).apply {clipChildren=false;clipToPadding=false}
        root.addView(body,LinearLayout.LayoutParams(-1,0,1f))
        val preview=FrameLayout(this).apply {minimumHeight=dp(120);setBackgroundColor(EditorPalette.photoBackground);tag="photo_canvas"}
        photo=ZoomablePreviewImageView(this).apply {
            contentDescription="照片预览";tag="photo_preview"
            onCompareChanged = { before ->
                if (showOriginal != before) { showOriginal=before;updatePhoto();updateControls() }
                if (before) photo.clearDetail() else photo.refreshDetail()
            }
            var previousZoom=1f
            onTransformChanged = {
                val changed=kotlin.math.abs(zoomScale-previousZoom)>.001f
                previousZoom=zoomScale
                if(changed && zoomScale>1.01f)setEditorDrawerExpanded(false)
            }
            onSwipePhoto = { delta -> switchAdjacentPhoto(delta) }
            onDetailRequest = { window -> requestDetail(window) }
        }
        preview.addView(photo,FrameLayout.LayoutParams(-1,-1))
        val hist = HistogramOverlayView(this).apply {
            tag = "editor_histogram"
            visibility = View.GONE
        }
        histogramView = hist
        preview.addView(hist, FrameLayout.LayoutParams(dp(168), dp(58), Gravity.TOP or Gravity.START).apply {
            setMargins(dp(12), dp(8), 0, 0)
        })
        placeholder=label(PLACEHOLDER_IDLE,15f,EditorPalette.muted).apply {
            gravity=Gravity.CENTER;setLineSpacing(dp(5).toFloat(),1f)
            setOnClickListener { if(editorBackButton.isEnabled) showImportSourceSheet() }
            // The placeholder sits above the preview, so while it explains a
            // photo that failed to decode it would otherwise swallow the swipe
            // that moves to the next one. Forward the gesture instead.
            setOnTouchListener { _, event ->
                if (photoLoadFailure != null) photo.dispatchTouchEvent(event) else false
            }
        }
        preview.addView(placeholder,FrameLayout.LayoutParams(-1,-1))

        // Floating filmstrip overlay at bottom of canvas (toggled via header "1 / N ▾")
        editorFilmstripRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(8), dp(4), dp(8), dp(4))
        }
        editorFilmstripScroll = HorizontalScrollView(this).apply {
            tag = "editor_filmstrip"
            isHorizontalScrollBarEnabled = false
            background = EditorPalette.rounded(0xCC1B1410.toInt(), dp(12).toFloat(), 0x33D9B780)
            visibility = View.GONE
            addView(editorFilmstripRow, FrameLayout.LayoutParams(-2, -1))
        }
        preview.addView(editorFilmstripScroll, FrameLayout.LayoutParams(-2, dp(50), Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply {
            setMargins(dp(12), dp(8), dp(12), dp(10))
        })

        // Keep completion/error feedback visible, below the image and histogram.
        photoInfo = label("", 10f, EditorPalette.muted).apply { maxLines = 1; visibility = View.GONE }
        status = label("", 10f, EditorPalette.text).apply {
            maxLines = 4; accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        cancelButton = button("取消", "cancel_processing") { cancelWork() }.apply { textSize = 10f; background = null }
        // Amber, above the transient status: the source of the pixels is a
        // property of this photo, not of the last action, so it must not be
        // pushed out by "实时预览 · N 毫秒".
        sourceBadge = label("", 10f, 0xFFD9B780.toInt()).apply {
            maxLines = 2
            visibility = View.GONE
            tag = "editor_source_badge"
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        progress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100; progressTintList = android.content.res.ColorStateList.valueOf(EditorPalette.accent)
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        val statusPill = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            tag = "editor_panel_status"
            background = EditorPalette.rounded(0xCC1B1410.toInt(), dp(12).toFloat(), 0x33D9B780)
            setPadding(dp(12), dp(6), dp(8), dp(6))
            visibility = View.GONE
            val row = LinearLayout(this@MainActivity).apply {
                gravity = Gravity.CENTER_VERTICAL
                addView(status, LinearLayout.LayoutParams(0, -2, 1f))
                addView(cancelButton, LinearLayout.LayoutParams(dp(64), dp(34)))
            }
            addView(row, LinearLayout.LayoutParams(-1, -2))
            addView(sourceBadge, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(2) })
            addView(progress, LinearLayout.LayoutParams(-1, dp(3)).apply { topMargin = dp(4) })
        }
        editorStatusOverlay = statusPill
        preview.addView(statusPill, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM).apply {
            setMargins(dp(12), dp(8), dp(12), dp(8))
        })
        statusPill.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            val params = editorFilmstripScroll.layoutParams as FrameLayout.LayoutParams
            val margin = if (statusPill.visibility == View.VISIBLE) statusPill.height + dp(16) else dp(10)
            if (params.bottomMargin != margin) {
                params.bottomMargin = margin
                editorFilmstripScroll.layoutParams = params
            }
        }

        if(landscape) body.addView(preview,LinearLayout.LayoutParams(0,-1,1f).apply {marginEnd=dp(12)})
        else body.addView(preview,FrameLayout.LayoutParams(-1,-1))

        // ---- Module 0: Film (compact ~200dp total, aligned to 16dp visual grid) ----
        val filmControls=LinearLayout(this).apply {
            orientation=LinearLayout.VERTICAL;clipChildren=false;clipToPadding=false
            setPadding(dp(8),dp(2),dp(8),dp(2));tag="editor_tools"
        }
        val filmHeading=LinearLayout(this).apply {gravity=Gravity.CENTER_VERTICAL;clipChildren=false;clipToPadding=false}
        filmButton=button("选择胶片", "choose_film") {showFilmPicker()}.apply {
            textSize=12.5f;maxLines=1;contentDescription="选择胶片，打开搜索列表"
        }
        favoriteButton=button("☆", "favorite_film") {toggleFavorite()}.apply {textSize=18f;contentDescription="收藏当前胶片"}
        filmHeading.addView(filmButton,LinearLayout.LayoutParams(0,dp(54),1f))
        filmHeading.addView(favoriteButton,LinearLayout.LayoutParams(dp(74),dp(54)))
        filmControls.addView(filmHeading)
        filmStrip=LinearLayout(this).apply {
            orientation=LinearLayout.HORIZONTAL;setPadding(dp(8),dp(2),dp(8),dp(2));tag="film_strip_items"
            addOnLayoutChangeListener { _,left,top,right,bottom,oldLeft,oldTop,oldRight,oldBottom ->
                if(right-left!=oldRight-oldLeft || bottom-top!=oldBottom-oldTop) {
                    centerSelectedFilm();requestFilmThumbnails()
                }
            }
        }
        filmScroll=HorizontalScrollView(this).apply {
            tag="film_strip";contentDescription="全部胶片缩略图";isHorizontalScrollBarEnabled=false
            clipToPadding=false
            addView(filmStrip,FrameLayout.LayoutParams(-2,-1))
            setOnScrollChangeListener { _,_,_,_,_ ->
                removeCallbacks(thumbnailRefresh);postDelayed(thumbnailRefresh,90)
            }
        }
        filmControls.addView(filmScroll,LinearLayout.LayoutParams(-1,dp(94)).apply {topMargin=dp(2);bottomMargin=dp(2)})
        val intensityRow=LinearLayout(this).apply {
            gravity=Gravity.CENTER_VERTICAL;clipChildren=false;clipToPadding=false
            setPadding(dp(8),0,0,0)
        }
        intensityValue=label("强度 100",11.5f,EditorPalette.muted).apply {
            tag="intensity_value";minWidth=dp(58);gravity=Gravity.CENTER_VERTICAL
        }
        intensitySlider=CatalogGlassSlider(this,glassEnvironment).apply {
            tag="intensity_slider";max=200;keyProgressIncrement=1;progress=intensity
            contentDescription="胶片强度，0 到 200"
            var tracking=false
            setOnSeekBarChangeListener(object:CatalogGlassSlider.OnSeekBarChangeListener {
                override fun onStartTrackingTouch(bar:CatalogGlassSlider?){tracking=true}
                override fun onProgressChanged(bar:CatalogGlassSlider?,value:Int,fromUser:Boolean){
                    intensity=value.coerceIn(0,200);updateIntensityLabel()
                    if(!applyingIntensity && original!=null && !exporting && !choosingDestination)renderPreview(tracking)
                }
                override fun onStopTrackingTouch(bar:CatalogGlassSlider?){
                    tracking=false
                    if(!applyingIntensity) persistActiveRecipe(true)
                    if(original!=null && !exporting && !choosingDestination)renderPreview()
                }
            })
        }
        resetIntensityButton=button("", "reset_intensity") {setIntensity(100,true)}.apply {
            icon(this,"reset");contentDescription="恢复胶片强度100";background=null
        }
        intensityRow.addView(intensityValue,LinearLayout.LayoutParams(dp(58),dp(54)))
        intensityRow.addView(intensitySlider,LinearLayout.LayoutParams(0,dp(54),1f))
        intensityRow.addView(resetIntensityButton,LinearLayout.LayoutParams(dp(74),dp(54)))
        filmControls.addView(intensityRow)
        filmModuleView=filmControls

        // ---- Module 1: Grain (dedicated top-level tool tab) ----
        val grainControls = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; clipChildren = false; clipToPadding = false
            setPadding(dp(12), dp(6), dp(12), dp(6)); tag = "grain_tools"
            val summary = label("颗粒 · 关闭", 12f, EditorPalette.muted).apply {
                setPadding(dp(6), dp(2), dp(6), dp(8))
            }
            grainSummaryLabel = summary
            addView(summary)
            grainButton = button("颗粒 · 关闭", "grain_settings") { showGrainSettings() }.apply {
                icon(this, "grain"); maxLines = 1
            }
            addView(grainButton, LinearLayout.LayoutParams(-1, dp(54)))
        }
        grainModuleView = grainControls

        // ---- Module 2: Post-processing (Lightroom two-tier horizontal sub-tabs) ----
        val postControls=LinearLayout(this).apply {
            orientation=LinearLayout.VERTICAL;setPadding(dp(6),dp(2),dp(6),dp(2))
            tag="post_tools";clipChildren=false;clipToPadding=false
            postPanel=createPostSettingsPanel(
                activity = this@MainActivity,
                current = { postSettings },
                environment = glassEnvironment,
                onSectionChanged = {
                    editorDrawer?.post { if (editorDrawerExpanded) setEditorDrawerExpanded(true) }
                },
                onResetAll = {
                    if(!exporting && !choosingDestination && !importingPack) {
                        postSettings=PostEditingSettings();postSettings.save(preferences)
                        persistActiveRecipe(true);postPanel?.refresh();updateControls()
                        if(original!=null)renderPreview()
                    }
                },
            ) { next, tracking ->
                if(!exporting && !choosingDestination && !importingPack) {
                    postSettings=next
                    if(!tracking) {
                        next.save(preferences)
                        persistActiveRecipe(true)
                    }
                    if(original!=null)renderPreview(tracking)
                }
            }
            addView(postPanel)
        }
        postModuleView=postControls

        val controls=LinearLayout(this).apply {
            orientation=LinearLayout.VERTICAL;tag="editor_tools";clipChildren=false;clipToPadding=false
            addView(filmControls);addView(grainControls);addView(postControls)
        }
        val moduleTabBar = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(8), dp(2), dp(8), dp(4))
            clipChildren = false; clipToPadding = false
            filmModuleButton = button("胶片", "module_film") { onEditorTabClicked(0) }.apply { textSize = 12.5f }
            grainModuleButton = button("颗粒", "module_grain") { onEditorTabClicked(1) }.apply { textSize = 12.5f }
            postModuleButton = button("后处理", "module_post") { onEditorTabClicked(2) }.apply { textSize = 12.5f }
            addView(filmModuleButton, LinearLayout.LayoutParams(0, dp(50), 1f).apply { marginEnd = dp(4) })
            addView(grainModuleButton, LinearLayout.LayoutParams(0, dp(50), 1f).apply { marginEnd = dp(4) })
            addView(postModuleButton, LinearLayout.LayoutParams(0, dp(50), 1f))
        }
        switchEditorModule(editorModule)
        val dockScroll=SliderAxisScrollView(this).apply {
            isFillViewport=false;isVerticalScrollBarEnabled=false;tag="editor_drawer_scroll"
            addOnLayoutChangeListener { view,_,_,_,_,_,_,_,_ ->
                view.clipBounds=android.graphics.Rect(0,0,view.width,view.height)
            }
            addView(controls,FrameLayout.LayoutParams(-1,-2))
        }
        if(landscape) {
            val sideDock = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL; clipChildren = false; clipToPadding = false
                background = EditorPalette.agedSurface()
                addView(dockScroll, LinearLayout.LayoutParams(-1, 0, 1f))
                addView(moduleTabBar, LinearLayout.LayoutParams(-1, dp(56)))
            }
            body.addView(sideDock,LinearLayout.LayoutParams(dp(340),-1))
        } else {
            val drawer=FrameLayout(this).apply {
                tag="editor_drawer";clipChildren=false;clipToPadding=false
                background=EditorPalette.agedSurface()
                addOnLayoutChangeListener { view,_,_,_,_,_,_,_,_ ->
                    view.clipBounds=android.graphics.Rect(0,0,view.width,view.height)
                }
                elevation=dp(12).toFloat()
            }
            val drawerContent=LinearLayout(this).apply {orientation=LinearLayout.VERTICAL;clipChildren=false;clipToPadding=false}
            val drawerHandle=LinearLayout(this).apply {
                orientation=LinearLayout.VERTICAL;gravity=Gravity.CENTER;tag="editor_drawer_handle"
                setPadding(dp(16),dp(8),dp(16),dp(6));isClickable=true;isFocusable=true
            }
            drawerHandle.addView(View(this).apply {setBackground(EditorPalette.rounded(EditorPalette.muted,dp(2).toFloat()))},LinearLayout.LayoutParams(dp(34),dp(4)))
            editorDrawerTitle = null
            drawerContent.addView(drawerHandle,LinearLayout.LayoutParams(-1,dp(20)))
            dockScroll.visibility=View.GONE
            drawerContent.addView(dockScroll,LinearLayout.LayoutParams(-1,0,1f))
            drawerContent.addView(moduleTabBar, LinearLayout.LayoutParams(-1, dp(56)))
            drawer.addView(drawerContent,FrameLayout.LayoutParams(-1,-1))
            val minHeight=dp(76)
            var dragStartY=0f;var dragStartHeight=minHeight;var dragged=false
            fun maxDrawerHeight()=expandedDrawerHeight(drawer)
            fun resize(height:Int) {
                val clamped=height.coerceIn(minHeight,maxDrawerHeight())
                drawer.layoutParams=drawer.layoutParams.apply {this.height=clamped}
                dockScroll.visibility=if(clamped>minHeight+dp(12))View.VISIBLE else View.GONE
                editorDrawerExpanded=clamped>minHeight+dp(12)
            }
            fun settle(expanded:Boolean,animate:Boolean=true) {
                drawerAnimator?.cancel()
                val from=drawer.height.coerceAtLeast(minHeight)
                val target=if(expanded)maxDrawerHeight() else minHeight
                editorDrawerExpanded=expanded
                if(!expanded) dockScroll.visibility=View.GONE else dockScroll.visibility=View.VISIBLE
                if(!animate || from==target) {resize(target);return}
                drawerAnimator=ValueAnimator.ofInt(from,target).apply {
                    duration=220;interpolator=DecelerateInterpolator()
                    addUpdateListener { resize(it.animatedValue as Int) }
                    start()
                }
            }
            fun handleTouch(view:View,event:android.view.MotionEvent):Boolean {
                when(event.actionMasked) {
                    android.view.MotionEvent.ACTION_DOWN -> {
                        drawerAnimator?.cancel();dragStartY=event.rawY;dragStartHeight=drawer.height.coerceAtLeast(minHeight);dragged=false;return true
                    }
                    android.view.MotionEvent.ACTION_MOVE -> {
                        val dy=event.rawY-dragStartY
                        if(kotlin.math.abs(dy)>dp(6))dragged=true
                        if(dragged)resize((dragStartHeight-dy).toInt())
                        return true
                    }
                    android.view.MotionEvent.ACTION_UP -> {
                        if(dragged) settle(drawer.height>minHeight+(maxDrawerHeight()-minHeight)/2)
                        else view.performClick()
                        return true
                    }
                    android.view.MotionEvent.ACTION_CANCEL -> {settle(editorDrawerExpanded);return true}
                }
                return true
            }
            drawerHandle.setOnTouchListener(::handleTouch)
            drawerHandle.setOnClickListener { settle(!editorDrawerExpanded) }
            body.addView(drawer,FrameLayout.LayoutParams(-1,minHeight,Gravity.BOTTOM))
            editorDrawer=drawer
            fun syncPreviewViewport() {
                val params=preview.layoutParams as FrameLayout.LayoutParams
                val bottom=drawer.height.coerceAtLeast(minHeight)
                if(params.bottomMargin!=bottom) {
                    params.bottomMargin=bottom
                    preview.layoutParams=params
                }
            }
            drawer.addOnLayoutChangeListener { _,_,_,_,_,_,_,_,_ -> syncPreviewViewport() }
            preview.post { syncPreviewViewport() }
        }

        container.addView(libraryContainer, FrameLayout.LayoutParams(-1, -1))
        container.addView(editorContainer, FrameLayout.LayoutParams(-1, -1))
        setContentView(catalogWindow(this, glassEnvironment, container))
        container.requestApplyInsets()
        updateScreenVisibility()
        updateIntensityLabel()
        refreshLibraryUi()
    }

    private fun onEditorTabClicked(module: Int) {
        if (editorModule == module && editorDrawer != null) {
            setEditorDrawerExpanded(!editorDrawerExpanded)
        } else {
            switchEditorModule(module)
            setEditorDrawerExpanded(true)
        }
    }

    private fun switchEditorModule(module:Int) {
        editorModule=module
        filmModuleView?.visibility=if(module==0)View.VISIBLE else View.GONE
        grainModuleView?.visibility=if(module==1)View.VISIBLE else View.GONE
        postModuleView?.visibility=if(module==2)View.VISIBLE else View.GONE
        filmModuleButton.text=if(module==0)"● 胶片" else "胶片"
        grainModuleButton.text=if(module==1)"● 颗粒" else "颗粒"
        postModuleButton.text=if(module==2)"● 后处理" else "后处理"
        updateHistogramVisibility()
        editorDrawer?.post {if(editorDrawerExpanded)setEditorDrawerExpanded(true)}
    }

    /** True while the user is browsing with the filter drawer collapsed (pinched
     * in to see the photograph). Opening a neighbour from that state must stay in
     * the same browsing mode instead of popping the filter drawer back open. */
    private var browsingDrawerCollapsed = false

    private fun switchAdjacentPhoto(delta: Int) {
        if (libraryPhotos.size <= 1 || destroyed || exporting || choosingDestination || importingPack || processor == null) return
        val currentIdx = libraryPhotos.indexOfFirst { it.id == activePhotoId }
        if (currentIdx < 0) return
        val targetIdx = currentIdx + delta
        if (targetIdx !in libraryPhotos.indices) {
            Toast.makeText(this, if (delta < 0) "已是第一张照片" else "已是最后一张照片", Toast.LENGTH_SHORT).show()
            return
        }
        persistActiveRecipe(markEdited = false)
        // Remember how the user was looking at this photo. Pinching in collapses
        // the drawer via onTransformChanged; that browsing mode has to survive a
        // swipe to the next photo, otherwise every swipe dumps the user back into
        // the filter panel.
        browsingDrawerCollapsed = !editorDrawerExpanded
        openLibraryPhoto(libraryPhotos[targetIdx])
    }

    private fun updateHistogramVisibility() {
        val view = histogramView ?: return
        val activeBitmap = if (showOriginal || rendered == null) original else rendered
        val shouldShow = (histogramUserEnabled || editorModule == 2) && activeBitmap != null
        view.visibility = if (shouldShow) View.VISIBLE else View.GONE
        if (shouldShow && activeBitmap != null) {
            val gen = histogramGeneration.incrementAndGet()
            histogramExecutor.execute {
                if (destroyed || gen != histogramGeneration.get()) return@execute
                val computed = runCatching { HistogramOverlayView.compute(activeBitmap) }.getOrNull()
                runOnUiThread {
                    if (!destroyed && gen == histogramGeneration.get()) {
                        histogramView?.setData(computed)
                    }
                }
            }
        }
    }

    private fun showPostSettings(section:String) {
        if(exporting || choosingDestination || importingPack)return
        exportSettingsDialog?.dismiss()
        postDialog?.dismiss()
        val environment=CatalogGlassEnvironment().apply {bitmap=glassEnvironment.bitmap}
        val dialog=createPostSettingsDialog(this,postSettings,section,environment) { next ->
            postSettings=next;next.save(preferences);persistActiveRecipe(true);updateControls()
            if(original!=null)renderPreview()
        }
        postDialog=dialog
        dialog.setOnDismissListener {postDialog=null}
        attachDialogOwners(dialog);dialog.show();styleSheet(dialog)
    }

    private fun icon(button:CatalogGlassButton,kind:String,color:Int=EditorPalette.text) {
        button.iconKind=kind;button.setTextColor(color)
    }
    private fun label(text:String,size:Float,color:Int)=TextView(this).apply {this.text=text;textSize=size;setTextColor(color)}

    /** Renders [pixelSource] into the persistent badge.
     *
     * Called after every load — cache hit included — because the source is a
     * property of the photo, not of the decode that happened to run this time.
     * An unknown source (an entry written before provenance existed) shows
     * nothing rather than guessing "calibrated". */
    private fun refreshSourceBadge() {
        val badge = sourceBadge ?: return
        val text = pixelSource?.notice()
        badge.text = text.orEmpty()
        badge.visibility = if (text.isNullOrEmpty()) View.GONE else View.VISIBLE
        if (text != null) {
            DiagTrace.log("CXOPerf", "PIXEL_SOURCE ${pixelSource?.kind?.id} bits=${pixelSource?.bits} codec=${pixelSource?.codec}")
        }
    }
    private fun button(text:String,identifier:String,environment:CatalogGlassEnvironment=glassEnvironment,action:()->Unit)=CatalogGlassButton(this,environment).apply {
        this.text=text;tag=identifier;setOnClickListener {action()}
    }
    private fun dp(value:Int)=(value*resources.displayMetrics.density+.5f).toInt()

    /** Fit tools without a weighted empty region; scroll on short screens. */
    private fun expandedDrawerHeight(drawer: FrameLayout): Int {
        val body=drawer.parent as? View ?: return dp(76)
        val inner=drawer.getChildAt(0) as ViewGroup
        val scroll=inner.getChildAt(1) as ViewGroup
        val tools=scroll.getChildAt(0)
        val width=drawer.width.takeIf { it>0 } ?: body.width
        tools.measure(View.MeasureSpec.makeMeasureSpec(width,View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(0,View.MeasureSpec.UNSPECIFIED))
        val contentHeight=dp(76)+tools.measuredHeight
        return minOf(contentHeight,(body.height*.58f).toInt()).coerceAtLeast(dp(76))
    }

    private fun setEditorDrawerExpanded(expanded:Boolean) {
        val drawer=editorDrawer ?: return
        val inner=drawer.getChildAt(0) as? ViewGroup ?: return
        val scroll=inner.getChildAt(1) ?: return
        val minimum=dp(76)
        val maximum=expandedDrawerHeight(drawer)
        val target=if(expanded)maximum else minimum
        if(editorDrawerExpanded==expanded && (drawer.height==target || drawerAnimator?.isRunning==true))return
        drawerAnimator?.cancel()
        editorDrawerExpanded=expanded
        scroll.visibility=if(expanded)View.VISIBLE else View.GONE
        val start=drawer.height.coerceAtLeast(minimum)
        if(start==target) {
            drawer.layoutParams=drawer.layoutParams.apply {height=target}
            return
        }
        drawerAnimator=ValueAnimator.ofInt(start,target).apply {
            duration=220;interpolator=DecelerateInterpolator()
            addUpdateListener { value ->
                drawer.layoutParams=drawer.layoutParams.apply {height=value.animatedValue as Int}
            }
            start()
        }
    }

    private fun toggleFavorite() {
        val token=selectedFilm?.token ?: return
        val favorites=preferences.getStringSet("film.favorites",emptySet()).orEmpty().toMutableSet()
        if(!favorites.add(token))favorites.remove(token)
        preferences.edit().putStringSet("film.favorites",favorites).apply()
        updateControls()
        requestFilmThumbnails()
    }

    private fun updateFilmStrip() {
        if(!::filmStrip.isInitialized)return
        val favorites=preferences.getStringSet("film.favorites",emptySet()).orEmpty()
        val tokens=films.map {it.token}
        if(tokens!=stripTokens) {
            stripTokens=tokens;filmStrip.removeAllViews();filmCards.clear()
            for((index,film) in films.withIndex()) {
                val token=film.token
                val card=FilmCard(this,token,film.name,listOf(EditorPalette.accent,0xFFB7B08A.toInt(),0xFFC69D85.toInt())[index%3])
                card.tag="film_card_$token"
                card.thumbnail.setImageBitmap(thumbnailCache[token]);card.setOnClickListener {
                    if(!filmButton.isEnabled)return@setOnClickListener
                    if(selectedFilm?.token==token) {
                        // A cancelled render leaves the picture on the previous
                        // film while the recipe already names this one. Tapping
                        // the card again runs the render that was cancelled.
                        if(original!=null && !loading && !rendering && pendingPreview==null && !precisePreviewReady)renderPreview()
                    } else {
                        selectedFilm=film
                        persistActiveRecipe(true)
                        if(original!=null)renderPreview() else updateControls()
                    }
                }
                filmCards[token]=card
                filmStrip.addView(card,LinearLayout.LayoutParams(dp(100),-1).apply {marginEnd=dp(8)})
            }
        }
        filmCards.forEach {(token,card)->card.markSelected(token==selectedFilm?.token);card.isEnabled=filmButton.isEnabled;card.alpha=if(filmButton.isEnabled)1f else .4f}
        favoriteButton.text=if(selectedFilm?.token in favorites)"★" else "☆"
        favoriteButton.setTextColor(if(selectedFilm?.token in favorites)EditorPalette.accent else EditorPalette.muted)
        favoriteButton.isEnabled=filmButton.isEnabled
        val selection=selectedFilm?.token
        if(stripSelectionToken!=selection) {
            stripSelectionToken=selection
            filmScroll.post {
                if(!destroyed && stripSelectionToken==selection) {
                    centerSelectedFilm();requestFilmThumbnails()
                }
            }
        }
    }

    private fun centerSelectedFilm() {
        filmCards[selectedFilm?.token]?.let { card ->
            if(card.width>0 && filmScroll.width>0) {
                val target=(card.left-(filmScroll.width-card.width)/2).coerceAtLeast(0)
                filmScroll.smoothScrollTo(target,0)
            }
        }
    }

    /** All films are browsable, but numerical thumbnails are rendered only near the viewport.
     * One batch on the existing serial worker; newer edits/exports preempt it. No grain. */
    private fun requestFilmThumbnails() {
        if(destroyed || !::filmScroll.isInitialized)return
        val left=filmScroll.scrollX-dp(108)
        val right=filmScroll.scrollX+filmScroll.width+dp(108)
        val wanted=filmCards.filterValues {it.right>left && it.left<right}.keys.toList()
        if(wanted!=thumbnailWantedTokens) {
            thumbnailWantedTokens=wanted;thumbnailViewport.incrementAndGet()
        }
        if(thumbnailTaskRunning || loading || rendering || exporting || choosingDestination || importingPack)return
        val source=original ?: return;val engine=processor ?: return;val uri=sourceUri
        val generation=imageGeneration.get();val preview=previewGeneration.get();val viewport=thumbnailViewport.get()
        val needed=wanted.filter {it !in thumbnailCache && it !in thumbnailUnavailable}.mapNotNull {t->films.firstOrNull {it.token==t}}
        if(needed.isEmpty())return
        thumbnailTaskRunning=true
        worker.execute {
            val cancelled={destroyed || generation!=imageGeneration.get() || preview!=previewGeneration.get() || viewport!=thumbnailViewport.get()}
            var small:Bitmap?=null
            try {
                if(!cancelled()) {
                    val scale=144f/maxOf(source.width,source.height)
                    val input=Bitmap.createScaledBitmap(source,maxOf(1,(source.width*scale).toInt()),maxOf(1,(source.height*scale).toInt()),true)
                    small=input
                    for(film in needed) {
                        if(cancelled())break
                        val result=runCatching {engine.render(input,film,{},cancelled,intensity=100,rawUri=uri)}
                        val bitmap=result.getOrNull()
                        if(bitmap!=null)runOnUiThread {
                            if(!destroyed && generation==imageGeneration.get()) {
                                thumbnailCache[film.token]=bitmap;filmCards[film.token]?.thumbnail?.setImageBitmap(bitmap)
                            } else bitmap.recycle()
                        } else if(!cancelled())runOnUiThread {
                            if(generation==imageGeneration.get())thumbnailUnavailable.add(film.token)
                        }
                    }
                }
            } finally {
                small?.let {if(it!==source)it.recycle()}
                runOnUiThread {
                    thumbnailTaskRunning=false
                    if(!destroyed)requestFilmThumbnails()
                }
            }
        }
    }

    override fun onConfigurationChanged(newConfig:Configuration) {
        super.onConfigurationChanged(newConfig)
        val message=status.text
        // The grain sheet keeps the adjustments it only previewed live: the new
        // layout gets a sheet built around them, and the old one must not roll
        // them back on its way out.
        val grainSheetOpen=grainDialog!=null && grainSheetBase!=null
        if(grainSheetOpen)grainDialog?.setOnDismissListener(null)
        val zoom=photo.zoomState()
        postDialog?.dismiss();filmInfoDialog?.dismiss();filmDialog?.dismiss();grainDialog?.dismiss()
        if(grainSheetOpen)grainDialog=null
        batchResultDialog?.dismiss();importSourceDialog?.dismiss();recipeMenuDialog?.dismiss();copyMaskDialog?.dismiss()
        if (!batchExporting) batchProgressDialog?.dismiss()
        buildUi();status.text=message
        // buildUi() replaced the preview view; hand the magnified viewport on.
        photo.restoreZoom(zoom)
        updatePhoto();updateControls();refreshEditorHeaderAndFilmstrip()
        if(grainSheetOpen)showGrainSettings()
    }

    private fun choosePhoto() {
        try {
            startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                // Several document providers label RW2 as application/octet-stream.
                // Decode validates the actual header; do not hide RAW behind image/*.
                type = "*/*"
                addCategory(Intent.CATEGORY_OPENABLE)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
            }, REQUEST_PHOTO)
        } catch (_: Exception) {
            status.text = "无法打开照片选择器，请稍后重试。"
        }
    }

    /** Also accepts an app-owned fixture URI for instrumentation without driving a system picker. */
    fun loadPhoto(uri: Uri) {
        if (libraryLoadFailure != null) { showLibraryRecovery(); return }
        if (destroyed || exporting || choosingDestination || importingPack || processor == null) return
        val existing = libraryPhotos.firstOrNull { it.uriString == uri.toString() }
        val entry = if (existing != null) {
            existing
        } else {
            val created = libraryStore.createEntry(uri, currentRecipe())
            libraryPhotos.add(0, created)
            saveLibrary(flush = true)
            refreshLibraryUi()
            created
        }
        activePhotoId = entry.id
        inEditor = true
        updateScreenVisibility()
        refreshEditorHeaderAndFilmstrip()
        loadPhotoInternal(uri)
    }

    private fun openLibraryPhoto(item: LibraryPhoto) {
        if (destroyed || exporting || choosingDestination || importingPack || processor == null) return
        activePhotoId = item.id
        applyRecipeToEditorState(item.recipe)
        inEditor = true
        updateScreenVisibility()
        refreshEditorHeaderAndFilmstrip()
        val keepCollapsed = browsingDrawerCollapsed
        browsingDrawerCollapsed = false
        editorDrawer?.post { if (!destroyed) setEditorDrawerExpanded(!keepCollapsed) }
        loadPhotoInternal(item.uri)
    }

    private fun applyRecipeToEditorState(recipe: PhotoRecipe) {
        selectedFilm = filmForToken(recipe.filmToken)
        applyingIntensity = true
        intensity = recipe.intensity.coerceIn(0, 200)
        updateIntensityLabel()
        applyingIntensity = false
        grainSettings = recipe.grain
        postSettings = recipe.post
        postPanel?.refresh()
        updateControls()
    }

    private fun currentRecipe(): PhotoRecipe = PhotoRecipe(
        filmToken = selectedFilm?.token ?: defaultFilm()?.token ?: "",
        intensity = intensity,
        grain = grainSettings,
        post = postSettings,
    )

    private fun persistActiveRecipe(markEdited: Boolean = true): Boolean =
        persistActiveRecipeInternal(markEdited, flush = false)

    /** Same state update as [persistActiveRecipe], but waits for the write: used by
     *  one-shot actions whose Toast/result depends on the save having landed. */
    private fun persistActiveRecipeNow(markEdited: Boolean = true): Boolean =
        persistActiveRecipeInternal(markEdited, flush = true)

    private fun persistActiveRecipeInternal(markEdited: Boolean, flush: Boolean): Boolean {
        val id = activePhotoId ?: return true
        val index = libraryPhotos.indexOfFirst { it.id == id }
        if (index < 0) return true
        val existing = libraryPhotos[index]
        libraryPhotos[index] = existing.copy(
            recipe = currentRecipe(),
            edited = existing.edited || markEdited,
        )
        val saved = if (flush) flushLibrarySave() else saveLibrary()
        libraryAdapter?.notifyDataSetChanged()
        if (libraryFlowMode) syncLibraryFlow()
        refreshEditorFilmstrip()
        return saved
    }

    /** Preserve edits in memory if storage fails and expose a retry from the library header.
     *  With [flush] false the latest snapshot is queued for the writer thread and true only
     *  means accepted; real failures surface from the writer callback. With [flush] true the
     *  write happens now and the result is final. */
    private fun saveLibrary(flush: Boolean = false): Boolean {
        if (destroyed) return false
        if (flush) return flushLibrarySave()
        val snapshot = libraryPhotos.toList()
        synchronized(librarySaveLock) {
            pendingLibrarySnapshot = snapshot
            librarySaveGeneration++
            if (!librarySaveRunning) {
                librarySaveRunning = true
                librarySaveExecutor.execute(::drainLibrarySaves)
            }
        }
        return true
    }

    /** Writer-thread loop: coalesces rapid edits into the newest snapshot, then reports
     *  one outcome per committed state instead of one per slider tick. */
    private fun drainLibrarySaves() {
        while (true) {
            val generation: Long
            val snapshot: List<LibraryPhoto>
            synchronized(librarySaveLock) {
                val next = pendingLibrarySnapshot
                if (next == null) {
                    librarySaveRunning = false
                    return
                }
                pendingLibrarySnapshot = null
                snapshot = next
                generation = librarySaveGeneration
            }
            var failure: Exception? = null
            var skipped = false
            synchronized(libraryWriteLock) {
                if (generation < libraryCommittedGeneration || generation <= libraryFlushedGeneration) {
                    // A synchronous flush already committed (or attempted) this state or a newer one.
                    skipped = true
                } else {
                    try {
                        libraryStore.save(snapshot)
                        libraryCommittedGeneration = generation
                    } catch (error: Exception) {
                        failure = error
                    }
                }
            }
            if (skipped) continue
            val outcome = failure
            runOnUiThread { if (!destroyed) applyLibrarySaveOutcome(generation, outcome) }
        }
    }

    /** Synchronously writes the newest snapshot (lifecycle pause/save/destroy, or a
     *  one-shot action that must know the result before acting). Returns true when
     *  the index on disk now matches memory. Safe to call from the main thread only. */
    private fun flushLibrarySave(): Boolean {
        val snapshot = libraryPhotos.toList()
        val generation: Long
        synchronized(librarySaveLock) {
            pendingLibrarySnapshot = null
            librarySaveGeneration++
            generation = librarySaveGeneration
        }
        var failure: Exception? = null
        synchronized(libraryWriteLock) {
            libraryFlushedGeneration = generation
            try {
                libraryStore.save(snapshot)
                libraryCommittedGeneration = generation
            } catch (error: Exception) {
                failure = error
            }
        }
        val outcome = failure
        if (outcome == null) {
            // A queued writer may still be mid-write with an older snapshot. If it fails
            // after this synchronous commit succeeded, its callback must not mark the
            // library unsaved again.
            if (generation > librarySaveUiGeneration) librarySaveUiGeneration = generation
            if (!destroyed) applyLibrarySaveOutcome(generation, null)
        } else if (!destroyed) {
            applyLibrarySaveOutcome(generation, outcome)
        }
        return outcome == null
    }

    /** Applies a save result on the main thread. A stale writer callback never undoes
     *  a newer outcome (a synchronous flush may have already reported the same state). */
    private fun applyLibrarySaveOutcome(generation: Long, failure: Exception?) {
        if (generation < librarySaveUiGeneration) return
        librarySaveUiGeneration = generation
        if (failure == null) {
            val hadFailure = librarySaveFailure != null
            librarySaveFailure = null
            if (hadFailure) {
                if (::status.isInitialized && status.text.startsWith("图库保存失败：")) status.text = "设置已保存"
                if (::librarySubtitle.isInitialized) refreshLibraryUi()
            }
            return
        }
        val reason = failure.message ?: "请检查可用存储空间"
        val firstFailure = librarySaveFailure != reason
        librarySaveFailure = reason
        if (::status.isInitialized) status.text = "图库保存失败：$reason。当前设置仍在内存中，请重试。"
        if (::librarySubtitle.isInitialized) refreshLibraryUi()
        if (firstFailure && !destroyed) Toast.makeText(this, "图库保存失败，设置尚未保存", Toast.LENGTH_LONG).show()
    }

    private fun showLibraryRecovery() {
        if (destroyed || libraryRecoveryDialog?.isShowing == true) return
        val reason = libraryLoadFailure ?: return
        val builder = AlertDialog.Builder(this).setTitle("无法读取图库")
            .setMessage("$reason\n\n原始照片不受影响。可重试读取；恢复前不会覆盖现有图库。")
            .setPositiveButton("重试读取") { _, _ ->
                libraryRecoveryDialog = null
                try {
                    val restored = libraryStore.load()
                    libraryPhotos.clear(); libraryPhotos.addAll(restored)
                    libraryLoadFailure = null; librarySaveFailure = null
                    refreshLibraryUi()
                    libraryStore.takeLoadWarning()?.let {
                        Toast.makeText(this, it, Toast.LENGTH_LONG).show()
                    }
                } catch (failure: Exception) {
                    libraryLoadFailure = failure.message ?: "无法读取图库"
                    showLibraryRecovery()
                }
            }.setNegativeButton("稍后处理", null)
        if (libraryStore.canResetAfterLoadFailure()) {
            builder.setNeutralButton("新建图库") { _, _ ->
                libraryRecoveryDialog = null
                libraryRecoveryDialog = AlertDialog.Builder(this).setTitle("保留备份并新建图库？")
                    .setMessage("损坏索引已独立保留。新图库需要重新导入照片，旧配方暂时无法恢复；原图和已导出照片保留。")
                    .setPositiveButton("新建图库") { _, _ ->
                        try {
                            libraryStore.resetAfterLoadFailure()
                            libraryPhotos.clear(); libraryLoadFailure = null; librarySaveFailure = null
                            releaseUnreferencedGrants()
                            refreshLibraryUi()
                        } catch (failure: Exception) {
                            libraryLoadFailure = failure.message ?: "无法新建图库"
                            Toast.makeText(this, libraryLoadFailure, Toast.LENGTH_LONG).show()
                        }
                    }.setNegativeButton("取消", null).create().also { it.show() }
            }
        }
        libraryRecoveryDialog = builder.create().also { it.show() }
    }

    private fun showLibrary() {
        if (exporting) return
        persistActiveRecipe(markEdited = false)
        inEditor = false
        updateScreenVisibility()
        refreshLibraryUi()
    }

    private fun updateScreenVisibility() {
        if (!::libraryContainer.isInitialized || !::editorContainer.isInitialized) return
        libraryContainer.visibility = if (inEditor) View.GONE else View.VISIBLE
        editorContainer.visibility = if (inEditor) View.VISIBLE else View.GONE
    }

    private fun refreshLibraryUi() {
        if (!::libraryContainer.isInitialized || !::libraryFlowScroll.isInitialized) return
        val count = libraryPhotos.size
        librarySubtitle.text = libraryLoadFailure?.let { "图库读取失败 · 点此重试" }
            ?: librarySaveFailure?.let { "设置尚未保存 · 点此重试" }
            ?: startupFailure?.let { "资源准备失败 · 点此查看与重试" }
            ?: if (count == 0) "THE FILM WORKROOM" else "图库 · $count 张照片"
        librarySubtitle.setOnClickListener {
            if (libraryLoadFailure != null) showLibraryRecovery() else if (librarySaveFailure != null) saveLibrary(flush = true)
            else startupFailure?.let { reason ->
                AlertDialog.Builder(this).setTitle("资源准备失败").setMessage(reason)
                    .setPositiveButton("重新加载") { _, _ -> recreate() }
                    .setNegativeButton("取消", null).show()
            }
        }
        libraryEmptyState.visibility = if (count == 0) View.VISIBLE else View.GONE
        libraryGrid.visibility = if (count == 0 || libraryFlowMode) View.GONE else View.VISIBLE
        libraryFlowScroll.visibility = if (count == 0 || !libraryFlowMode) View.GONE else View.VISIBLE
        librarySelectButton.isEnabled = count > 0 && !exporting && !choosingDestination && !importingPack
        libraryImportButton.isEnabled = processor != null && !exporting && !choosingDestination && !importingPack

        if (multiSelectMode && count == 0) {
            multiSelectMode = false
            selectedPhotoIds.clear()
        }
        libraryHeaderNormal.visibility = if (multiSelectMode) View.GONE else View.VISIBLE
        libraryHeaderSelect.visibility = if (multiSelectMode) View.VISIBLE else View.GONE
        libraryMultiActionBar.visibility = if (multiSelectMode) View.VISIBLE else View.GONE

        if (multiSelectMode) {
            val selectedCount = selectedPhotoIds.size
            librarySelectTitle.text = "已选 $selectedCount / $count 张"
            librarySelectAllButton.text = if (selectedCount == count && count > 0) "取消全选" else "全选"
            val locked = exporting || choosingDestination || importingPack
            libraryPasteButton.isEnabled = !locked && selectedCount > 0 && copiedRecipe != null
            libraryBatchExportButton.isEnabled = !locked && selectedCount > 0 && processor != null
            libraryBatchExportButton.text = if (selectedCount > 0) "导出 ($selectedCount)" else "导出"
            libraryRemoveButton.isEnabled = !locked && selectedCount > 0
        }

        val clip = copiedRecipe
        if (clip != null) {
            val name = filmShortName(clip.filmToken) ?: "胶片"
            libraryClipboardLabel.text = "已复制设置 · ${clip.summary(name)}"
            libraryClipboardBar.visibility = View.VISIBLE
        } else {
            libraryClipboardBar.visibility = View.GONE
        }
        // P13: while editing, the library is hidden behind the editor. A blind
        // notifyDataSetChanged() here ran on every updateControls() (every
        // slider release and drag frame), rebinding every grid cell nobody can
        // see. showLibrary() calls refreshLibraryUi() again when it becomes
        // visible, and the flow layout is cheap to sync lazily there.
        if (inEditor) return
        if (libraryFlowMode) syncLibraryFlow() else libraryAdapter?.notifyDataSetChanged()
    }

    private fun refreshEditorHeaderAndFilmstrip() {
        if (!::editorHeaderTitle.isInitialized) return
        val idx = libraryPhotos.indexOfFirst { it.id == activePhotoId }
        val active = libraryPhotos.getOrNull(idx)
        editorHeaderTitle.text = active?.displayName ?: "CXO FilmPack"
        editorHeaderSubtitle.text = if (active != null && libraryPhotos.size > 1) {
            val arrow = if (filmstripVisible) "▴" else "▾"
            "${idx + 1} / ${libraryPhotos.size}${if (active.isRaw) " · RAW" else ""}  $arrow"
        } else if (active != null && active.isRaw) {
            "RAW · THE FILM WORKROOM"
        } else {
            "THE FILM WORKROOM"
        }
        refreshEditorFilmstrip()
    }

    /** P13: tiles are reused across rebinds unless the photo list itself
     * changed. Every persistActiveRecipe()/thumbnail arrival used to
     * removeAllViews() and recreate a tile per photo — each new tile also asks
     * requestLibraryThumbnail again. Only the bind (bitmap, edited dot,
     * active ring) repeats now. */
    private var filmstripTileIds: List<String> = emptyList()
    private var filmstripActiveId: String? = null
    private val filmstripTiles = HashMap<String, EditorFilmstripTile>()

    private fun refreshEditorFilmstrip() {
        if (!::editorFilmstripScroll.isInitialized) return
        if (libraryPhotos.size <= 1 || !filmstripVisible) {
            editorFilmstripScroll.visibility = View.GONE
            return
        }
        editorFilmstripScroll.visibility = View.VISIBLE
        val ids = libraryPhotos.map { it.id }
        if (ids != filmstripTileIds) {
            filmstripTileIds = ids
            filmstripTiles.clear()
            editorFilmstripRow.removeAllViews()
            for (item in libraryPhotos) {
                val tile = EditorFilmstripTile(this)
                tile.setOnClickListener { view ->
                    val id = (view.tag as? String)?.removePrefix("filmstrip_tile_") ?: return@setOnClickListener
                    val current = libraryPhotos.firstOrNull { it.id == id } ?: return@setOnClickListener
                    if (current.id != activePhotoId && !exporting && !choosingDestination && !importingPack) {
                        openLibraryPhoto(current)
                    }
                }
                filmstripTiles[item.id] = tile
                editorFilmstripRow.addView(tile, LinearLayout.LayoutParams(dp(42), dp(42)).apply { marginEnd = dp(6) })
            }
        }
        var activeView: View? = null
        for (item in libraryPhotos) {
            val tile = filmstripTiles[item.id] ?: continue
            val isActive = item.id == activePhotoId
            tile.bind(item, requestLibraryThumbnail(item), isActive)
            if (isActive) activeView = tile
        }
        // Only recentre when the active photo changed; a settings/thumbnail
        // rebind must not yank the strip back while the user scrolled it.
        if (activeView != null && filmstripActiveId != activePhotoId) {
            filmstripActiveId = activePhotoId
            val target = activeView
            editorFilmstripScroll.post {
                val x = (target.left - (editorFilmstripScroll.width - target.width) / 2).coerceAtLeast(0)
                editorFilmstripScroll.smoothScrollTo(x, 0)
            }
        }
    }

    /** Square grid and flow share the same tap semantics. */
    private fun onLibraryTileClick(item: LibraryPhoto) {
        if (multiSelectMode) togglePhotoSelection(item.id) else openLibraryPhoto(item)
    }

    private fun onLibraryTileLongClick(item: LibraryPhoto): Boolean {
        if (!multiSelectMode) enterMultiSelect(item.id) else togglePhotoSelection(item.id)
        return true
    }

    private fun setLibraryFlowMode(mode: Boolean) {
        if (libraryFlowMode == mode) return
        libraryFlowMode = mode
        preferences.edit().putBoolean("library.layoutFlow", mode).apply()
        if (::libraryLayoutButton.isInitialized) {
            libraryLayoutButton.text = if (mode) "流式" else "方图"
            libraryLayoutButton.contentDescription = if (mode) "切换为方形网格" else "切换为流式全图"
        }
        refreshLibraryUi()
    }

    /** Rebuild only when the photo list changes; selection changes just rebind. */
    private fun syncLibraryFlow() {
        if (!::libraryFlowLayout.isInitialized) return
        val ids = libraryPhotos.map { it.id }
        if (ids != libraryFlowIds) {
            rebuildLibraryFlow(ids)
            return
        }
        for (photo in libraryPhotos) libraryFlowTiles[photo.id]?.let { bindLibraryTile(it, photo) }
    }

    private fun rebuildLibraryFlow(ids: List<String>) {
        val flow = libraryFlowLayout
        flow.columns = if (resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE) 4 else 3
        flow.removeAllViews()
        libraryFlowTiles.clear()
        for (photo in libraryPhotos) {
            val id = photo.id
            val tile = LibraryPhotoTile(this).apply { preserveAspect = true }
            bindLibraryTile(tile, photo)
            // The tile outlives this entry: an edit replaces the list element and
            // a later refresh only rebinds, so resolve the entry at click time.
            tile.setOnClickListener { libraryPhotos.firstOrNull { it.id == id }?.let(::onLibraryTileClick) }
            tile.setOnLongClickListener { libraryPhotos.firstOrNull { it.id == id }?.let(::onLibraryTileLongClick) ?: false }
            libraryFlowTiles[id] = tile
            flow.addView(tile)
        }
        libraryFlowIds = ids
    }

    private fun bindLibraryTile(tile: LibraryPhotoTile, photo: LibraryPhoto) {
        // The flow layout binds straight from the in-memory map, so it must request a
        // missing thumbnail itself: otherwise a cold start in flow mode paints every
        // cell with a null bitmap and nothing ever asks the decoder for one.
        tile.bind(
            photo = photo,
            thumb = libraryThumbs[photo.id] ?: requestLibraryThumbnail(photo),
            filmShortName = filmShortName(photo.recipe.filmToken),
            multiSelect = multiSelectMode,
            selected = photo.id in selectedPhotoIds,
        )
    }

    private fun requestLibraryThumbnail(photo: LibraryPhoto): Bitmap? {
        libraryThumbs[photo.id]?.let { return it }
        if (libraryThumbLoading.add(photo.id)) {
            DiagTrace.log("CXOPerf", "LIB_REQ id=${photo.id} raw=${photo.isRaw}")
            // Two-stage: the provider thumbnail lands in milliseconds so the grid
            // is never blank, then the project pipeline replaces it cell by cell.
            quickThumbExecutor.execute {
                val quick = runCatching { libraryStore.loadQuickThumbnail(photo) { destroyed } }.getOrNull()
                if (quick != null) {
                    runOnUiThread {
                        if (destroyed || !libraryPhotos.any { it.id == photo.id }) {
                            quick.recycle()
                        } else if (libraryThumbs[photo.id] == null) {
                            showLibraryThumbnail(photo, quick)
                        } else {
                            // The precise build already won the race.
                            quick.recycle()
                        }
                    }
                }
            }
            thumbExecutor.execute {
                val bmp = runCatching {
                    libraryStore.loadOrBuildThumbnail(photo) { destroyed || Thread.currentThread().isInterrupted }
                }.onFailure { DiagTrace.log("CXOPerf", "LIB_REQ_THREW id=${photo.id}", it) }.getOrNull()
                runOnUiThread {
                    libraryThumbLoading.remove(photo.id)
                    if (!destroyed && bmp != null && libraryPhotos.any { it.id == photo.id }) {
                        DiagTrace.log("CXOPerf", "LIB_REQ_PRECISE id=${photo.id}")
                        showLibraryThumbnail(photo, bmp)
                    } else {
                        DiagTrace.log("CXOPerf", "LIB_REQ_DROP id=${photo.id} bmp=${bmp != null} destroyed=$destroyed")
                        bmp?.recycle()
                    }
                }
            }
        }
        return null
    }

    /** Publish a thumbnail to every view that can show it. The previous bitmap is
     * dropped without recycling: a tile may still be drawing it, and the grid is
     * small enough that letting the collector reclaim it is the safe trade. */
    private fun showLibraryThumbnail(photo: LibraryPhoto, bitmap: Bitmap) {
        libraryThumbs[photo.id] = bitmap
        // P13: one thumbnail arriving used to rebind the entire grid. When the
        // library is visible, refresh only that cell; when it is hidden behind
        // the editor, showLibrary() will rebind everything on the way back.
        if (!inEditor) {
            val index = libraryPhotos.indexOfFirst { it.id == photo.id }
            if (index >= 0 && !libraryFlowMode) {
                // BaseAdapter has no per-item notify: rebind the one visible
                // child in place, falling back to a full refresh if the cell
                // is off screen (then it is bound from the map when shown).
                val child = libraryGrid.getChildAt(index - libraryGrid.firstVisiblePosition)
                if (child is LibraryPhotoTile) bindLibraryTile(child, photo)
            } else {
                libraryAdapter?.notifyDataSetChanged()
            }
            libraryFlowTiles[photo.id]?.let { tile ->
                libraryPhotos.firstOrNull { it.id == photo.id }?.let { bindLibraryTile(tile, it) }
            }
        }
        if (inEditor && libraryPhotos.size > 1) refreshEditorFilmstrip()
    }

    private fun enterMultiSelect(initialId: String?) {
        if (libraryPhotos.isEmpty() || exporting || choosingDestination) return
        multiSelectMode = true
        selectedPhotoIds.clear()
        if (initialId != null) selectedPhotoIds.add(initialId)
        refreshLibraryUi()
    }

    private fun exitMultiSelect() {
        multiSelectMode = false
        selectedPhotoIds.clear()
        refreshLibraryUi()
    }

    private fun togglePhotoSelection(id: String) {
        if (!selectedPhotoIds.add(id)) selectedPhotoIds.remove(id)
        refreshLibraryUi()
    }

    private fun toggleSelectAll() {
        if (selectedPhotoIds.size == libraryPhotos.size) {
            selectedPhotoIds.clear()
        } else {
            selectedPhotoIds.clear()
            libraryPhotos.forEach { selectedPhotoIds.add(it.id) }
        }
        refreshLibraryUi()
    }

    private fun pasteSettingsToSelected() {
        val clip = copiedRecipe ?: return
        if (selectedPhotoIds.isEmpty()) return
        var applied = 0
        for (i in libraryPhotos.indices) {
            val item = libraryPhotos[i]
            if (item.id in selectedPhotoIds) {
                libraryPhotos[i] = item.copy(
                    recipe = copiedMask.apply(clip, item.recipe),
                    edited = true,
                )
                applied++
            }
        }
        // The retained editor also saves onPause. Keep it in step with a
        // library paste so it cannot overwrite the newly committed recipe.
        if (activePhotoId in selectedPhotoIds) {
            libraryPhotos.firstOrNull { it.id == activePhotoId }?.let { applyRecipeToEditorState(it.recipe) }
        }
        val saved = saveLibrary(flush = true)
        exitMultiSelect()
        if (saved) Toast.makeText(this, "已将设置粘贴到 $applied 张照片", Toast.LENGTH_SHORT).show()
    }

    /** Persisted read grants live exactly as long as a library entry references
     * them. The system caps their number per app, and a `take` past the cap
     * fails into the "no lasting access" notice, so a grant nothing references
     * is given back: a removed photo, or one left behind by earlier versions
     * that never released. The export folder is not referenced by an entry and
     * is kept. Never while the catalog itself failed to load: the in-memory list
     * is empty then, and this would hand back the whole library's access. */
    private fun releaseUnreferencedGrants() {
        if (libraryLoadFailure != null) return
        val referenced = libraryPhotos.map { it.uriString }.toSet()
        val exportTree = safTreeUri?.toString()
        runCatching {
            for (grant in contentResolver.persistedUriPermissions) {
                val held = grant.uri.toString()
                if (!grant.isReadPermission || held in referenced || held == exportTree) continue
                runCatching { contentResolver.releasePersistableUriPermission(grant.uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
            }
        }
    }

    /** The album picker only lends access for as long as the task lives, so a
     * catalog entry can outlive its grant. Consulted only after a load has
     * actually failed: this answer alone must never keep a photo from opening. */
    private fun accessLostMessage(uri: Uri): String? {
        if (uri.scheme != "content") return null
        val granted = checkUriPermission(uri, Process.myPid(), Process.myUid(), Intent.FLAG_GRANT_READ_URI_PERMISSION)
        return if (granted == PackageManager.PERMISSION_GRANTED) null
        else "读取授权已失效。照片选择器只授予临时访问；请重新导入这张照片，或用「从文件」导入以获得长期访问。"
    }

    private fun removeSelectedFromLibrary() {
        if (selectedPhotoIds.isEmpty()) return
        val toRemove = selectedPhotoIds.toSet()
        libraryPhotos.removeAll { it.id in toRemove }
        releaseUnreferencedGrants()
        for (id in toRemove) {
            // Drop without recycling: a tile or the filmstrip may still be
            // drawing this bitmap on the next frame (same convention as the
            // LRU eviction above and showLibraryThumbnail).
            libraryThumbs.remove(id)
            libraryStore.deleteThumbnail(id)
            if (activePhotoId == id) {
                activePhotoId = null
                sourceUri = null
                original = null
                rendered = null
                invalidateEditorWork()
            }
        }
        val saved = saveLibrary(flush = true)
        exitMultiSelect()
        if (saved) Toast.makeText(this, "已从工作台移除 ${toRemove.size} 张照片（原图保留）", Toast.LENGTH_SHORT).show()
    }

    /** Let a load, render or detail tile that was started for the photo leaving
     *  the editor finish as a no-op instead of landing on the next one. */
    private fun invalidateEditorWork() {
        imageGeneration.incrementAndGet()
        previewGeneration.incrementAndGet()
        previewBarrier.incrementAndGet();pendingPreview=null;previewInteraction=false
        detailGeneration.incrementAndGet();photo.setDetail(null)
        loading=false
        rendering=false
        showOriginal=false
        grainPreview=null
    }

    private fun startBatchExportForSelected() {
        val targets = libraryPhotos.filter { it.id in selectedPhotoIds }
        if (targets.isEmpty() || processor == null || exporting || choosingDestination || importingPack) return
        pendingExportTargetPhotos = targets
        val sampleFilm = filmForToken(targets.first().recipe.filmToken) ?: defaultFilm() ?: return
        choosingDestination = true
        updateControls()
        showExportOptions(sampleFilm, batch = true)
    }

    /** Decode the RAW's embedded JPEG on the current worker and post it to the
     * canvas as a placeholder while the full decode runs. Skips when the source
     * carries no usable JPEG preview; the caller keeps whatever placeholder is
     * already showing. Runs before the heavy decode so the staged source copy
     * and LibRaw's open_file()/unpack_thumb() are reused by the decode after it
     * (RawPhotoStore keeps one staged source for both). */
    private fun publishRawEmbeddedPlaceholder(uri: Uri, generation: Int, cancelled: () -> Boolean) {
        val engine = processor ?: return
        val started = SystemClock.elapsedRealtime()
        val bitmap = try {
            engine.decodeRawEmbeddedPreview(uri, EMBEDDED_PLACEHOLDER_MAX_EDGE, cancelled)
        } catch (failure: Throwable) {
            if (!cancelled() && failure !is CancellationException) {
                DiagTrace.log("CXOPerf", "RAW-placeholder-miss uri=$uri ${failure.message}")
            }
            return
        }
        val longest = maxOf(bitmap.width, bitmap.height)
        val shown = if (longest > EMBEDDED_PLACEHOLDER_MAX_EDGE) {
            val scale = EMBEDDED_PLACEHOLDER_MAX_EDGE.toFloat() / longest
            val resized = Bitmap.createScaledBitmap(
                bitmap,
                maxOf(1, (bitmap.width * scale).toInt()),
                maxOf(1, (bitmap.height * scale).toInt()),
                true
            )
            if (resized !== bitmap) bitmap.recycle()
            resized
        } else bitmap
        val elapsed = SystemClock.elapsedRealtime() - started
        runOnUiThread {
            if (!destroyed && generation == imageGeneration.get() && loading) {
                original = shown
                updatePhoto()
                status.text = "正在解码 RAW…"
                DiagTrace.log("CXOPerf", "RAW-placeholder ${shown.width}x${shown.height} ms=$elapsed")
            } else {
                shown.recycle()
                DiagTrace.log("CXOPerf", "RAW-placeholder-dropped ms=$elapsed")
            }
        }
    }

    private fun loadPhotoInternal(uri: Uri) {
        val engine = processor ?: return
        // H1: a token describes the source that is actually on screen. The
        // previous photo's token must stop matching the moment a new load
        // starts, otherwise a render of the new placeholder during the decode
        // window (2–5 s for RAW) is cached under the old photo's key and is
        // served again when the user returns to that photo.
        photoToken.set("")
        val generation = imageGeneration.incrementAndGet()
        previewGeneration.incrementAndGet()
        previewBarrier.incrementAndGet();pendingPreview=null;previewInteraction=false
        thumbnailCache.clear();thumbnailUnavailable.clear();thumbnailViewport.incrementAndGet();filmCards.values.forEach {it.thumbnail.setImageDrawable(null)}
        detailGeneration.incrementAndGet();photo.setDetail(null)
        photo.resetZoom()
        sourceUri = uri
        photoLoadFailure = null
        original = null
        rendered = null
        grainPreview = null
        val useGrain = grainSettings.enabled
        showOriginal = false
        loading = true
        rendering = false
        // Show the library's cached thumbnail immediately while the full decode
        // runs (2-5 s for RAW). Without this the canvas sits on the placeholder
        // for the whole decode even though the pixels are already on disk. It is
        // only a placeholder: the decoded frame replaces it below, and it is
        // never recycled here because the ImageView keeps a reference.
        // libraryThumbs only holds the grid cells that were actually displayed;
        // opening a photo straight from a cold start (deep link, restore) may
        // miss it. P16: the fallback used to call loadQuickThumbnail()
        // synchronously on the main thread (a MediaStore thumbnail IPC for RAW
        // or an ImageDecoder decode for a PNG, up to ~100 ms). It now runs on
        // the worker and is published as a placeholder if the decode has not
        // finished first; until then the canvas keeps the black placeholder.
        val libraryItem = libraryPhotos.firstOrNull { it.uri == uri }
        val quick = libraryItem?.let { item -> libraryThumbs[item.id] }
        original = quick
        updatePhoto()
        status.text = "正在读取照片…"
        // A new photo has not been classified yet; keeping the previous badge
        // would attribute this photo's pixels to the last one.
        pixelSource = null
        refreshSourceBadge()
        updateControls()
        worker.execute {
            try {
                val cancelled = { destroyed || generation != imageGeneration.get() }
                // P16: the library's quick thumbnail (cache file, MediaStore
                // thumbnail or decoder) is a placeholder only; fetch it off the
                // main thread while the full decode runs. If it lands before
                // the real pixels, publish it; a decode that finishes first
                // wins and the placeholder is recycled.
                if (quick == null && libraryItem != null) {
                    val fallback = runCatching { libraryStore.loadQuickThumbnail(libraryItem) }.getOrNull()
                    if (fallback != null) {
                        runOnUiThread {
                            if (!destroyed && generation == imageGeneration.get() && loading && original == null) {
                                original = fallback
                                updatePhoto()
                            } else {
                                fallback.recycle()
                            }
                        }
                    }
                }
                val token = PhotoIdentity.token(contentResolver, uri)
                engine.beginImport()
                val base = previewDiskCache.load(uri, useGrain) {
                    // First open of a RAW (preview cache miss): the 360 px quick
                    // thumb is already on screen; upgrade it to the file's own
                    // embedded JPEG before LibRaw's unpack/demosaic starts.
                    // Any failure leaves the quick thumb in place.
                    if (libraryItem?.isRaw == true) {
                        publishRawEmbeddedPlaceholder(uri, generation, cancelled)
                    }
                    // Grain metadata now follows the fallback itself: a RAW the
                    // calibrated pipeline cannot serve builds its grain preview
                    // from the generic sRGB bridge or the embedded JPEG, so the
                    // film grain applies on every photo. metadata stays null
                    // only when even the fallback has no usable pixels.
                    val grainBase = if (useGrain) runCatching { engine.decodeGrainPreview(uri, cancelled = cancelled) }
                        .getOrElse { failure ->
                            if (engine.isUnusableRaw(failure)) {
                                DiagTrace.log("CXOPerf", "RAW_GRAIN_FALLBACK ${failure.message}")
                                null
                            } else throw failure
                        } else null
                    // Provenance travels with the base into the cache sidecar, so
                    // a later hit can still explain itself. It is read from the
                    // engine because the decide happens inside the decode, not
                    // here.
                    DecodedBase(
                        grainBase?.bitmap ?: engine.decodePreview(uri, cancelled = cancelled),
                        grainBase,
                        engine.lastPixelSource
                    )
                }
                val decoded = base.bitmap
                val metadata = base.grain
                runOnUiThread {
                    if (!destroyed && generation == imageGeneration.get()) {
                        photoToken.set(token)
                        original = decoded
                        grainPreview = metadata
                        grainUnavailable = useGrain && metadata == null
                        pixelSource = base.source
                        loading = false
                        updatePhoto()
                        refreshSourceBadge()
                        updateControls()
                        renderPreview()
                        // The pixel-source badge is refreshed above; it stays
                        // visible for as long as this photo is open, including
                        // when the base came from cache.
                    } else decoded.recycle()
                }
            } catch (failure: Throwable) {
                runOnUiThread {
                    if (!destroyed && generation == imageGeneration.get()) {
                        loading = false
                        // Deliberately keep sourceUri: nulling it detached the
                        // photo from the editor, so the canvas fell back to the
                        // empty state and the swipe gesture had no drawable to
                        // track. The failure is now a message on this photo.
                        photoLoadFailure = accessLostMessage(uri)?.let { "无法读取照片：$it" }
                            ?: (if (useGrain) "无法生成颗粒预览：${failureText(failure, "请重试")}。可关闭颗粒后重试。"
                            else "无法读取照片：${failureText(failure, "请检查访问权限或照片格式")}")
                        status.text = photoLoadFailure
                        updatePhoto()
                        updateControls()
                    }
                }
            }
        }
    }

    private fun renderPreview(interactive: Boolean = false) {
        val source = original ?: return
        val film = selectedFilm ?: return
        // H1: while a photo is still being decoded `original` is only the
        // quick placeholder. Rendering it would put a blurred stand-in into
        // the cache under a key that later reads as the real photo.
        if(processor==null || destroyed || loading || exporting || choosingDestination || importingPack)return
        // A grain toggle or Apply can arrive before the grain geometry for the
        // current source is ready. Never enqueue a frame without it: reload
        // the photo with grain first instead of rendering a grain-free base.
        // A load that already ran with grain and found none (fallback RAW)
        // must not reload again.
        if (grainSettings.enabled && grainPreview == null && !grainUnavailable) {
            sourceUri?.let(::loadPhotoInternal)
            return
        }
        val generation=previewGeneration.incrementAndGet()
        // A quick tap/release should still show the latest small frame before
        // full-source statistics finish. Export remains locked until the exact follow-up.
        val preciseAfter = !interactive && previewInteraction
        if(!interactive || !previewInteraction)previewBarrier.incrementAndGet()
        previewInteraction=interactive
        pendingPreview=PreviewRequest(generation,previewBarrier.get(),
            PreviewKey(photoToken.get(),film.id,intensity,grainSettings,postSettings.development),source,film,sourceUri,grainPreview,postSettings,interactive || preciseAfter,preciseAfter)
        val wasRendering=rendering
        rendering=true;showOriginal=false;precisePreviewReady=false
        detailGeneration.incrementAndGet();photo.setDetail(null)
        photo.cancelComparison();photo.comparisonEnabled=false
        status.text=if(interactive) "实时预览 · 调整中…" else "正在生成精细预览…"
        if(!wasRendering)updateControls()
        startPreviewTask()
    }

    private fun startPreviewTask() {
        if(previewTaskRunning || destroyed)return
        val request=pendingPreview ?: return
        val engine=processor ?: return
        pendingPreview=null;previewTaskRunning=true
        worker.execute {
            val started=SystemClock.elapsedRealtime()
            val cancelled={destroyed || request.barrier!=previewBarrier.get() || request.key.photo!=photoToken.get()}
            var result:Bitmap?=null
            var failure:Throwable?=null
            try {
                val settings=request.key.grain
                result=previewBaseCache.frame(request.key,request.source,request.interactive,cancelled,
                    renderBase={ input ->
                        // A RAW fallback preview carries no grain metadata: the
                        // grain grid is baked from the calibrated RAW only.
                        // Rendering the film without grain beats failing the
                        // whole preview; the status line explains it.
                        val layer=if(settings.enabled && request.metadata!=null) {
                            val identifier=settings.resolve(request.film,grainIdentifiers)
                            val grainRequest=engine.grainRequest(request.metadata!!,
                                request.film,identifier,settings.format,settings.manualSize,settings.intensity,settings.seed)
                            // Interactive frames render a smaller input bitmap, so
                            // the grain layer is prepared for that same grid rather
                            // than the full preview size. If a scaled preparation is
                            // refused, a grain-free fast frame still beats blocking.
                            if (request.interactive) runCatching {
                                requireNotNull(grainStore).prepare(grainRequest, input.width, input.height)
                            }.getOrNull() else {
                                requireNotNull(grainStore).prepare(grainRequest, input.width, input.height)
                            }
                        } else null
                        engine.render(input,request.film,{},cancelled,intensity=request.key.intensity,grain=layer,rawUri=request.uri,
                            post=PostEditingSettings(development=request.key.development), interactive=request.interactive)
                    },edit={ owned -> applyPostEditing(applicationContext,owned,request.post,cancelled) })
            } catch(error:Throwable) {failure=error}
            val completed=result;val error=failure
            runOnUiThread {
                previewTaskRunning=false
                if(!cancelled()) {
                    if(completed!=null) {
                        if (request.preciseAfter && pendingPreview == null && request.generation == previewGeneration.get()) {
                            pendingPreview = request.copy(interactive = false, preciseAfter = false)
                        }
                        rendered=completed
                        precisePreviewReady=!request.interactive && pendingPreview==null
                        rendering=request.interactive || pendingPreview!=null
                        // The pixel source is shown by the persistent badge
                        // (refreshSourceBadge), not by this line: the status text
                        // is overwritten by every interactive render, which is
                        // exactly why the old notice disappeared after a cache hit.
                        status.text=if(request.interactive) "实时预览 · ${SystemClock.elapsedRealtime()-started} 毫秒"
                            else "预览已就绪 · ${formatSeconds(SystemClock.elapsedRealtime()-started)} 秒" +
                                (if (request.key.grain.enabled && request.metadata==null) " · 颗粒需已标定 RAW" else "")
                        updatePhoto()
                        // The pixels behind the zoom just changed; the tile
                        // that was refining them no longer describes them. The
                        // check is debounced, so it re-evaluates once the
                        // render chain has actually settled.
                        photo.refreshDetail()
                        DebugFlags.text("debug.cxo.zoom")?.toFloatOrNull()?.let { ratio ->
                            photo.postDelayed({ photo.applyDebugZoom(ratio) }, 250)
                        }
                    } else {
                        rendering=pendingPreview!=null
                        status.text=if(error is CancellationException) "已取消" else "预览生成失败：${error?.let { failureText(it,"请重试") } ?: "请重试"}"
                    }
                    if(!request.interactive || error!=null)updateControls()
                    if(!rendering)requestFilmThumbnails()
                } else completed?.recycle()
                startPreviewTask()
            }
        }
    }

    /**
     * 1:1 sensor detail for a magnified viewport.
     *
     * Cancellation is generation-based: pinching again while a tile renders
     * discards the first result instead of queueing it behind the second. The
     * tile is built from the full resolution decode, so the very first zoom on a
     * photo that arrived through the 1280 grid pays that decode once; afterwards
     * the frame stays in the store and tiles are 150–300 ms.
     */
    private fun requestDetail(window: DetailWindow) {
        val engine = processor ?: return
        val uri = sourceUri ?: return
        val film = selectedFilm ?: return
        if (destroyed || loading || rendering || exporting || choosingDestination || showOriginal ||
            rendered == null || !DebugFlags.flag("debug.cxo.detail", true)) {
            photo.clearDetail(); return
        }
        val postNow = postSettings
        val grainNow = grainSettings
        val intensityNow = intensity
        val key = "detail|${photoToken.get()}|${film.id}|$intensityNow|$grainNow|$postNow|" +
            "${kotlin.math.floor(window.left.toDouble()).toInt()}," +
            "${kotlin.math.floor(window.top.toDouble()).toInt()}," +
            "${kotlin.math.ceil(window.right.toDouble()).toInt()}," +
            "${kotlin.math.ceil(window.bottom.toDouble()).toInt()},${window.scale}"
        detailCache.get(key)?.let { photo.setDetail(it); return }
        val generation = detailGeneration.incrementAndGet()
        val metadata = grainPreview
        val store = grainStore
        val identifiers = grainIdentifiers
        val hint = Runnable {
            if (generation == detailGeneration.get() && !destroyed && status.text != DETAIL_STATUS) {
                detailStatusText = status.text.toString()
                status.text = DETAIL_STATUS
                editorStatusOverlay?.visibility = View.VISIBLE
            }
        }
        photo.postDelayed(hint, 420)
        detailWorker.execute {
            val cancelled = { destroyed || generation != detailGeneration.get() }
            var tile: DetailTile? = null
            try {
                val grain = if (grainNow.enabled && metadata != null && store != null) {
                    val identifier = grainNow.resolve(film, identifiers)
                    store.prepare(engine.grainRequest(metadata, film, identifier, grainNow.format,
                        grainNow.manualSize, grainNow.intensity, grainNow.seed, fullResolution = true))
                } else null
                tile = engine.renderDetail(uri, film, intensityNow, grain, postNow, window, cancelled)
            } catch (failure: Throwable) {
                if (failure !is CancellationException) android.util.Log.w("CXOPerf", "DETAIL failed ${failure.message}")
            }
            val completed = tile
            runOnUiThread {
                photo.removeCallbacks(hint)
                // L12: only the request that currently owns the status may restore it.
                // A superseded request finishing late must not overwrite the newer
                // request's pending (or already restored) status text.
                if (generation == detailGeneration.get() && detailStatusText != null && status.text == DETAIL_STATUS) {
                    status.text = detailStatusText; detailStatusText = null
                }
                if (!destroyed && generation == detailGeneration.get() && completed != null) {
                    detailCache.put(key, completed)
                    photo.setDetail(completed)
                }
            }
        }
    }

    private fun showFilmPicker(onlyFavorites:Boolean=false) {
        if (exporting || choosingDestination || importingPack || films.isEmpty()) return
        val dialogEnvironment=CatalogGlassEnvironment().apply {bitmap=glassEnvironment.bitmap}
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            clipChildren=false;clipToPadding=false
            setPadding(dp(16), dp(4), dp(16), 0)
            background=EditorPalette.rounded(EditorPalette.surface,dp(28).toFloat())
        }
        panel.addView(label("胶片与风格 · ${films.size} 项",20f,EditorPalette.text).apply {
            tag="film_picker_title";setPadding(dp(8),dp(8),dp(8),dp(12))
        },LinearLayout.LayoutParams(-1,dp(54)))
        val search = EditText(this).apply {
            hint = "搜索胶片名称"
            isSingleLine = true
            inputType = android.text.InputType.TYPE_CLASS_TEXT
            contentDescription = "搜索胶片";tag="film_search"
            isFocusableInTouchMode=true
        }
        panel.addView(search,LinearLayout.LayoutParams(-1,dp(52)))
        search.setTextColor(EditorPalette.text)
        search.setHintTextColor(EditorPalette.muted)
        search.setPadding(dp(14),dp(12),dp(14),dp(12))
        search.background=EditorPalette.rounded(EditorPalette.surface,dp(16).toFloat())
        val categories = listOf("全部类别", "★ 收藏") + films.map { it.category }.distinct().sorted()
        val category = Spinner(this).apply {
            adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item, categories)
            contentDescription = "胶片类别";tag="film_category"
        }
        panel.addView(category,LinearLayout.LayoutParams(-1,dp(48)))
        if(onlyFavorites)category.setSelection(1)
        val results = ListView(this).apply {
            contentDescription = "胶片列表";tag="film_results"
            // Glass interop allows overflow globally. A scrolling list must keep
            // its own hard viewport so rows cannot paint over search/category.
            addOnLayoutChangeListener { view,_,_,_,_,_,_,_,_ ->
                view.clipBounds=android.graphics.Rect(0,0,view.width,view.height)
            }
        }
        panel.addView(results, LinearLayout.LayoutParams(-1,0,1f))
        var shown = films
        fun filter() {
            val query = search.text.toString().trim()
            val selectedCategory = categories[category.selectedItemPosition.coerceAtLeast(0)]
            shown = films.filter {
                (selectedCategory == "全部类别" || it.category == selectedCategory ||
                    (selectedCategory == "★ 收藏" && it.token in preferences.getStringSet("film.favorites",emptySet()).orEmpty())) &&
                    (query.isBlank() || it.name.contains(query, true) || it.category.contains(query, true))
            }
            results.adapter = object:ArrayAdapter<FilmChoice>(this,android.R.layout.simple_list_item_1,shown) {
                override fun getView(position:Int,convertView:View?,parent:ViewGroup):View {
                    val film=getItem(position)!!
                    val chosen=film.token==selectedFilm?.token
                    return LinearLayout(this@MainActivity).apply {
                        orientation=LinearLayout.HORIZONTAL;gravity=Gravity.CENTER_VERTICAL
                        descendantFocusability=ViewGroup.FOCUS_BLOCK_DESCENDANTS
                        setPadding(dp(4),dp(4),dp(4),dp(4))
                        background=EditorPalette.rounded(if(chosen)0x18E2C695 else Color.TRANSPARENT,dp(12).toFloat())
                        addView(label("${if(chosen) "●  " else ""}${film.name}\n${film.category}${if(film.experimental) " · 实验效果" else ""}",14f,
                            if(chosen)EditorPalette.accent else EditorPalette.text).apply {
                            tag="film_row_label";setPadding(dp(10),dp(10),dp(8),dp(10));setLineSpacing(dp(6).toFloat(),1f)
                        },LinearLayout.LayoutParams(0,-2,1f))
                        addView(TextView(this@MainActivity).apply {
                            text="ⓘ";textSize=24f;gravity=Gravity.CENTER
                            setTextColor(EditorPalette.accent)
                            tag="film_info_${film.token}";contentDescription="${film.name}的胶片介绍"
                            isFocusable=false;isClickable=true
                            val state=android.util.TypedValue()
                            theme.resolveAttribute(android.R.attr.selectableItemBackgroundBorderless,state,true)
                            setBackgroundResource(state.resourceId)
                            setOnClickListener { showFilmInfo(film) }
                        },LinearLayout.LayoutParams(dp(48),dp(48)))
                    }
                }
            }
        }
        search.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = filter()
            override fun afterTextChanged(s: Editable?) = Unit
        })
        category.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) = filter()
            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
        }
        panel.addView(button("关闭", "film_close",dialogEnvironment) {filmDialog?.dismiss()},LinearLayout.LayoutParams(-1,dp(64)))
        val dialog = AlertDialog.Builder(this).setView(catalogSheet(this,dialogEnvironment,panel)).create()
        results.setOnItemClickListener { _, _, position, _ ->
            val choice = shown.getOrNull(position) ?: return@setOnItemClickListener
            if (choice.token != selectedFilm?.token || (original != null && rendered == null && !rendering)) {
                selectedFilm = choice
                persistActiveRecipe(true)
                if (original != null) renderPreview() else updateControls()
            }
            dialog.dismiss()
        }
        filmDialog = dialog
        dialog.setOnDismissListener { filmDialog = null }
        filter()
        // Opening the list should not summon the IME until the search is tapped.
        panel.isFocusableInTouchMode=true
        panel.requestFocus()
        attachDialogOwners(dialog)
        dialog.show()
        styleSheet(dialog)
        dialog.window?.apply {
            // AlertDialog cannot discover an EditText hosted in AndroidView at
            // creation time and otherwise puts this window above the keyboard.
            clearFlags(WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE)
            setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE or WindowManager.LayoutParams.SOFT_INPUT_STATE_HIDDEN)
        }
        fun showSearchKeyboard() {
            search.requestFocus()
            search.post {
                if(dialog.isShowing) {
                    val ime=getSystemService(INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager
                    ime.showSoftInput(search,android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT)
                }
            }
        }
        search.setOnClickListener { showSearchKeyboard() }
        search.setOnFocusChangeListener { _,focused -> if(focused) showSearchKeyboard() }
    }

    /** Read-only details preserve the underlying picker and selection. */
    private fun showFilmInfo(film:FilmChoice) {
        filmInfoDialog?.dismiss()
        val ime=getSystemService(INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager
        filmDialog?.window?.decorView?.let { ime.hideSoftInputFromWindow(it.windowToken,0) }
        val detail=filmDescriptions.optJSONObject(film.token)
        val environment=CatalogGlassEnvironment().apply {bitmap=glassEnvironment.bitmap}
        val panel=LinearLayout(this).apply {
            orientation=LinearLayout.VERTICAL;setPadding(dp(20),dp(12),dp(20),0)
            setBackgroundColor(EditorPalette.surface)
        }
        panel.addView(label(film.name,22f,EditorPalette.text).apply {
            tag="film_info_title";setPadding(dp(4),dp(4),dp(4),dp(12))
        },LinearLayout.LayoutParams(-1,-2))
        val scroll=ScrollView(this).apply {
            isFillViewport=false;clipChildren=true;clipToPadding=true
            defaultFocusHighlightEnabled=false
            addOnLayoutChangeListener { v,_,_,_,_,_,_,_,_ -> v.clipBounds=android.graphics.Rect(0,0,v.width,v.height) }
        }
        val body=LinearLayout(this).apply {orientation=LinearLayout.VERTICAL;setPadding(dp(4),0,dp(4),dp(16))}
        val metadata=listOf("manufacturer" to "创建者","type" to "类型","introduced" to "首次投产年份","discontinued" to "停产年份")
            .mapNotNull { (key,title) -> detail?.optString(key)?.takeIf {it.isNotBlank()}?.let {"$title：$it"} }
            .joinToString("\n")
        body.addView(label(metadata.ifBlank {"类型：${film.category}"},14f,EditorPalette.muted).apply {
            tag="film_info_metadata";setLineSpacing(dp(5).toFloat(),1f);setPadding(0,0,0,dp(18))
        })
        body.addView(label(detail?.optString("description")?.takeIf {it.isNotBlank()} ?: "此效果暂无可用的原版中文介绍。",16f,EditorPalette.text).apply {
            tag="film_info_description";setLineSpacing(dp(7).toFloat(),1f);setTextIsSelectable(true)
        })
        scroll.addView(body,FrameLayout.LayoutParams(-1,-2))
        panel.addView(scroll,LinearLayout.LayoutParams(-1,0,1f))
        panel.addView(button("返回胶片列表","film_info_close",environment) {filmInfoDialog?.dismiss()},LinearLayout.LayoutParams(-1,dp(64)))
        val dialog=AlertDialog.Builder(this).setView(catalogSheet(this,environment,panel)).create()
        filmInfoDialog=dialog
        dialog.setOnDismissListener {filmInfoDialog=null}
        attachDialogOwners(dialog);dialog.show();styleSheet(dialog)
    }

    private fun attachDialogOwners(dialog:AlertDialog) {
        dialog.window?.decorView?.apply {
            setViewTreeLifecycleOwner(this@MainActivity)
            setViewTreeSavedStateRegistryOwner(this@MainActivity)
        }
    }

    private fun systemNavigationBottomInset(): Int {
        val rootInsets = window.decorView.rootWindowInsets ?: return 0
        return if (Build.VERSION.SDK_INT >= 30) {
            rootInsets.getInsets(WindowInsets.Type.navigationBars() or WindowInsets.Type.displayCutout()).bottom
        } else {
            @Suppress("DEPRECATION")
            rootInsets.systemWindowInsetBottom
        }
    }

    private fun styleSheet(dialog:AlertDialog) {
        val navBottom = systemNavigationBottomInset()
        val extraBottom = if (navBottom > 0) navBottom + dp(8) else dp(16)
        dialog.window?.apply {
            setBackgroundDrawable(android.graphics.drawable.GradientDrawable().apply {
                setColor(EditorPalette.surface)
                val r = dp(24).toFloat()
                cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f)
            })
            setGravity(Gravity.BOTTOM)
            setLayout(-1,-2)
            statusBarColor=Color.TRANSPARENT
            navigationBarColor=EditorPalette.surface
            decorView.systemUiVisibility=0
            addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            attributes=attributes.apply {dimAmount=.55f}
            val content = findViewById<View>(android.R.id.content)
            content?.setPadding(content.paddingLeft, content.paddingTop, content.paddingRight, extraBottom)
            decorView.setOnApplyWindowInsetsListener { v, insets ->
                val bottom = if (Build.VERSION.SDK_INT >= 30) {
                    val bars = insets.getInsets(WindowInsets.Type.navigationBars() or WindowInsets.Type.displayCutout())
                    val ime = insets.getInsets(WindowInsets.Type.ime())
                    maxOf(bars.bottom, ime.bottom)
                } else {
                    @Suppress("DEPRECATION")
                    insets.systemWindowInsetBottom
                }
                val pad = if (bottom > 0) bottom + dp(8) else extraBottom
                content?.setPadding(content.paddingLeft, content.paddingTop, content.paddingRight, pad)
                v.onApplyWindowInsets(insets)
            }
            decorView.requestApplyInsets()
        }
        dialog.getButton(AlertDialog.BUTTON_NEGATIVE)?.setTextColor(EditorPalette.muted)
        dialog.getButton(AlertDialog.BUTTON_POSITIVE)?.setTextColor(EditorPalette.accent)
    }

    private fun chooseExportDestination() {
        val film = selectedFilm ?: return
        if (!precisePreviewReady || sourceUri == null || original == null || rendered == null ||
            exporting || choosingDestination || loading || rendering || importingPack) return
        // Freeze the editing state for both the settings sheet and document picker.
        pendingExportPost = postSettings
        pendingExportFilm = film
        pendingExportIntensity = intensity
        pendingExportGrain = grainSettings
        pendingExportPreview = grainPreview
        choosingDestination = true
        updateControls()
        showExportOptions(film)
    }

    private fun showImportSourceSheet() {
        if (libraryLoadFailure != null) { showLibraryRecovery(); return }
        if (processor == null || destroyed || exporting || choosingDestination || importingPack) return
        importSourceDialog?.dismiss()
        val env = CatalogGlassEnvironment().apply { bitmap = glassEnvironment.bitmap }
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(EditorPalette.surface)
            setPadding(dp(18), dp(14), dp(18), dp(10))
            clipChildren = false; clipToPadding = false
        }
        panel.addView(label("导入照片到图库", 20f, EditorPalette.text).apply {
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setPadding(dp(4), 0, dp(4), dp(4))
        })
        panel.addView(label("支持一次勾选多张，原图不会被修改。", 12f, EditorPalette.muted).apply {
            setPadding(dp(4), 0, dp(4), dp(14))
        })
        val albumBtn = CatalogGlassButton(this, env, true).apply {
            text = "从相册导入照片"; tag = "import_from_album"
            setOnClickListener { importSourceDialog?.dismiss(); launchImportPhotos(fromFiles = false) }
        }
        val filesBtn = button("从文件导入（RAW / ProRAW 等）", "import_from_files", env) {
            importSourceDialog?.dismiss(); launchImportPhotos(fromFiles = true)
        }
        val cancelBtn = button("取消", "import_cancel", env) { importSourceDialog?.dismiss() }
        panel.addView(albumBtn, LinearLayout.LayoutParams(-1, dp(64)).apply { bottomMargin = dp(6) })
        panel.addView(filesBtn, LinearLayout.LayoutParams(-1, dp(62)).apply { bottomMargin = dp(6) })
        panel.addView(cancelBtn, LinearLayout.LayoutParams(-1, dp(56)))
        val dialog = AlertDialog.Builder(this).setView(catalogSheet(this, env, panel)).create()
        importSourceDialog = dialog
        dialog.setOnDismissListener { importSourceDialog = null }
        attachDialogOwners(dialog); dialog.show(); styleSheet(dialog)
    }

    private var pendingImportFromFiles: Boolean? = null

    private fun launchImportPhotos(fromFiles: Boolean) {
        if (processor == null || destroyed || exporting || choosingDestination || importingPack) return
        choosingDestination = true
        updateControls()
        // Android redacts location EXIF from other apps' media unless this
        // runtime permission is granted; ask before the first pick so the
        // exported photos keep their geotags. The pick proceeds either way.
        if (Build.VERSION.SDK_INT >= 29 && pendingImportFromFiles == null &&
            checkSelfPermission(android.Manifest.permission.ACCESS_MEDIA_LOCATION) !=
            android.content.pm.PackageManager.PERMISSION_GRANTED) {
            pendingImportFromFiles = fromFiles
            requestPermissions(arrayOf(android.Manifest.permission.ACCESS_MEDIA_LOCATION),
                REQUEST_MEDIA_LOCATION)
            return
        }
        startImportIntent(fromFiles)
    }

    private fun startImportIntent(fromFiles: Boolean) {
        // SAF instead of the system photo picker, deliberately. The picker
        // (HyperOS PickerFileProvider) serves redacted cache copies with the
        // GPS EXIF stripped, so geotag carry-over would be impossible no
        // matter which permissions we hold. DocumentsProvider serves the
        // original bytes untouched, which is what EXIF preservation needs.
        try {
            val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                type = if (fromFiles) "*/*" else "image/*"
                addCategory(Intent.CATEGORY_OPENABLE)
                putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
            }
            startActivityForResult(intent, REQUEST_IMPORT_PHOTOS)
        } catch (_: Exception) {
            choosingDestination = false
            updateControls()
            Toast.makeText(this, "无法打开照片选择器，请稍后重试。", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != REQUEST_MEDIA_LOCATION) return
        val fromFiles = pendingImportFromFiles
        pendingImportFromFiles = null
        if (fromFiles == null) return
        val granted = grantResults.isNotEmpty() &&
            grantResults[0] == android.content.pm.PackageManager.PERMISSION_GRANTED
        Toast.makeText(this, if (granted) "已允许读取照片位置信息，导出将保留地理标签。"
        else "未允许位置信息，导出的照片将不带地理标签。", Toast.LENGTH_LONG).show()
        startImportIntent(fromFiles)
    }

    private fun showRecipeMenuSheet() {
        if (destroyed || exporting || choosingDestination || importingPack) return
        recipeMenuDialog?.dismiss()
        val env = CatalogGlassEnvironment().apply { bitmap = glassEnvironment.bitmap }
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(EditorPalette.surface)
            setPadding(dp(18), dp(14), dp(18), dp(10))
            clipChildren = false; clipToPadding = false
        }
        val recipe = currentRecipe()
        panel.addView(label("编辑设置与同步", 20f, EditorPalette.text).apply {
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setPadding(dp(4), 0, dp(4), dp(4))
        })
        panel.addView(label(recipe.summary(selectedFilm?.name), 12f, EditorPalette.muted).apply {
            setPadding(dp(4), 0, dp(4), dp(12))
        })
        val copyBtn = CatalogGlassButton(this, env, true).apply {
            text = "复制设置"; tag = "recipe_copy"; icon(this, "copy", EditorPalette.background)
            setOnClickListener { recipeMenuDialog?.dismiss(); showCopyOrSyncMaskSheet(syncAll = false) }
        }
        val pasteBtn = button(
            if (copiedRecipe != null) "粘贴设置" else "粘贴设置（剪贴板为空）",
            "recipe_paste", env
        ) {
            val clip = copiedRecipe ?: return@button
            recipeMenuDialog?.dismiss()
            val merged = copiedMask.apply(clip, currentRecipe())
            applyRecipeToEditorState(merged)
            val saved = persistActiveRecipeNow(true)
            if (grainSettings.enabled && grainPreview == null) sourceUri?.let(::loadPhotoInternal)
            else if (original != null) renderPreview()
            if (saved) Toast.makeText(this, "已粘贴设置", Toast.LENGTH_SHORT).show()
        }.apply {
            icon(this, "paste"); isEnabled = copiedRecipe != null
        }
        val syncAllBtn = button("同步设置到全部照片 (${libraryPhotos.size} 张)", "recipe_sync_all", env) {
            recipeMenuDialog?.dismiss(); showCopyOrSyncMaskSheet(syncAll = true)
        }.apply { isEnabled = libraryPhotos.size > 1 }
        val resetBtn = button("重置当前照片设置", "recipe_reset_current", env) {
            recipeMenuDialog?.dismiss()
            val fresh = PhotoRecipe(filmToken = defaultFilm()?.token ?: "", intensity = 100)
            applyRecipeToEditorState(fresh)
            var saved = true
            activePhotoId?.let { id ->
                val i = libraryPhotos.indexOfFirst { it.id == id }
                if (i >= 0) {
                    libraryPhotos[i] = libraryPhotos[i].copy(edited = false, recipe = fresh)
                    saved = saveLibrary(flush = true)
                    refreshLibraryUi()
                }
            }
            if (original != null) renderPreview()
            if (saved) Toast.makeText(this, "已重置当前照片设置", Toast.LENGTH_SHORT).show()
        }
        val importMoreBtn = button("导入更多照片到图库", "recipe_import_more", env) {
            recipeMenuDialog?.dismiss(); showImportSourceSheet()
        }
        val histToggle = CatalogGlassToggle(this, env).apply {
            text = "显示直方图"
            tag = "recipe_histogram_toggle"
            isChecked = histogramUserEnabled
            onCheckedChange = { checked ->
                histogramUserEnabled = checked
                preferences.edit().putBoolean("editor.histogramEnabled", checked).apply()
                updateHistogramVisibility()
            }
        }
        val diagToggle = CatalogGlassToggle(this, env).apply {
            text = "诊断日志落盘（用户主动开启时）"
            tag = "recipe_diag_toggle"
            isChecked = DiagTrace.fileLoggingEnabled()
            onCheckedChange = { checked ->
                preferences.edit().putBoolean("diagnostics.fileEnabled", checked).apply()
                DiagTrace.setFileLoggingEnabled(checked)
            }
        }
        val closeBtn = button("取消", "recipe_close", env) { recipeMenuDialog?.dismiss() }

        val listBody = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            clipChildren = false; clipToPadding = false
        }
        listBody.addView(copyBtn, LinearLayout.LayoutParams(-1, dp(54)).apply { bottomMargin = dp(4) })
        listBody.addView(pasteBtn, LinearLayout.LayoutParams(-1, dp(52)).apply { bottomMargin = dp(4) })
        listBody.addView(syncAllBtn, LinearLayout.LayoutParams(-1, dp(52)).apply { bottomMargin = dp(4) })
        listBody.addView(histToggle, LinearLayout.LayoutParams(-1, dp(58)).apply { bottomMargin = dp(4) })
        listBody.addView(diagToggle, LinearLayout.LayoutParams(-1, dp(58)).apply { bottomMargin = dp(4) })
        listBody.addView(resetBtn, LinearLayout.LayoutParams(-1, dp(52)).apply { bottomMargin = dp(4) })
        listBody.addView(importMoreBtn, LinearLayout.LayoutParams(-1, dp(52)).apply { bottomMargin = dp(4) })
        listBody.addView(closeBtn, LinearLayout.LayoutParams(-1, dp(50)))
        val menuScroll = ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            defaultFocusHighlightEnabled = false
            isFocusable = false
            overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
            clipChildren = false; clipToPadding = false
            addView(listBody, FrameLayout.LayoutParams(-1, -2))
        }
        panel.addView(menuScroll, LinearLayout.LayoutParams(-1, -2))

        val dialog = AlertDialog.Builder(this).setView(catalogSheet(this, env, panel)).create()
        recipeMenuDialog = dialog
        dialog.setOnDismissListener { recipeMenuDialog = null }
        attachDialogOwners(dialog); dialog.show(); styleSheet(dialog)
    }

    private fun showCopyOrSyncMaskSheet(syncAll: Boolean) {
        copyMaskDialog?.dismiss()
        val source = currentRecipe()
        val env = CatalogGlassEnvironment().apply { bitmap = glassEnvironment.bitmap }
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(EditorPalette.surface)
            setPadding(dp(18), dp(14), dp(18), dp(10))
            clipChildren = false; clipToPadding = false
        }
        panel.addView(label(if (syncAll) "同步设置到全部照片" else "选择要复制的设置", 20f, EditorPalette.text).apply {
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setPadding(dp(4), 0, dp(4), dp(4))
        })
        panel.addView(label(
            if (syncAll) "将把勾选的参数应用到图库中全部 ${libraryPhotos.size} 张照片。"
            else "勾选的参数可在图库多选或单图精修时一键粘贴。",
            12f, EditorPalette.muted
        ).apply { setPadding(dp(4), 0, dp(4), dp(10)) })

        val initial = if (syncAll) syncMask else copiedMask
        val filmToggle = CatalogGlassToggle(this, env).apply {
            text = "胶片与强度（${selectedFilm?.name ?: "默认"} · ${source.intensity}%）"
            isChecked = initial.includeFilm; tag = "mask_film"
        }
        val grainToggle = CatalogGlassToggle(this, env).apply {
            text = if (source.grain.enabled) "颗粒设置（强度 ${source.grain.intensity}）" else "颗粒设置（关闭）"
            isChecked = initial.includeGrain; tag = "mask_grain"
        }
        val postToggle = CatalogGlassToggle(this, env).apply {
            text = if (source.post.isIdentity) "调色与边框（默认）" else "调色与边框（已调整）"
            isChecked = initial.includePost; tag = "mask_post"
        }
        panel.addView(filmToggle, LinearLayout.LayoutParams(-1, dp(68)))
        panel.addView(grainToggle, LinearLayout.LayoutParams(-1, dp(68)))
        panel.addView(postToggle, LinearLayout.LayoutParams(-1, dp(68)).apply { bottomMargin = dp(8) })

        val confirmBtn = CatalogGlassButton(this, env, true).apply {
            text = if (syncAll) "同步到全部 ${libraryPhotos.size} 张照片" else "复制设置"
            tag = if (syncAll) "confirm_sync_all" else "confirm_copy_settings"
            setOnClickListener {
                val mask = CopySettingsMask(filmToggle.isChecked, grainToggle.isChecked, postToggle.isChecked)
                if (!mask.anySelected) {
                    Toast.makeText(this@MainActivity, "请至少勾选一项设置", Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                if (syncAll) {
                    syncMask = mask
                    persistActiveRecipe(true)
                    for (i in libraryPhotos.indices) {
                        val item = libraryPhotos[i]
                        libraryPhotos[i] = item.copy(
                            recipe = mask.apply(source, item.recipe),
                            edited = true,
                        )
                    }
                    val saved = saveLibrary(flush = true)
                    refreshLibraryUi()
                    refreshEditorFilmstrip()
                    if (saved) Toast.makeText(this@MainActivity, "已同步设置到全部 ${libraryPhotos.size} 张照片", Toast.LENGTH_SHORT).show()
                } else {
                    copiedMask = mask
                    copiedRecipe = source
                    refreshLibraryUi()
                    Toast.makeText(this@MainActivity, "已复制设置，可在图库多选后粘贴", Toast.LENGTH_SHORT).show()
                }
                copyMaskDialog?.dismiss()
            }
        }
        val cancelBtn = button("取消", "mask_cancel", env) { copyMaskDialog?.dismiss() }
        panel.addView(confirmBtn, LinearLayout.LayoutParams(-1, dp(64)).apply { bottomMargin = dp(6) })
        panel.addView(cancelBtn, LinearLayout.LayoutParams(-1, dp(54)))

        val dialog = AlertDialog.Builder(this).setView(catalogSheet(this, env, panel)).create()
        copyMaskDialog = dialog
        dialog.setOnDismissListener { copyMaskDialog = null }
        attachDialogOwners(dialog); dialog.show(); styleSheet(dialog)
    }

    private fun finishBatchSelection(message: String) {
        pendingBatchItems = emptyList()
        pendingExportTargetPhotos = emptyList()
        pendingExportFilm = null
        choosingDestination = false
        status.text = message
        updateControls()
    }

    private fun hasValidPersistedSafTree(uri: Uri?): Boolean {
        if (uri == null) return false
        return contentResolver.persistedUriPermissions.any { it.uri == uri && it.isWritePermission }
    }

    private fun hasWriteAccess(uri: Uri): Boolean =
        checkUriPermission(uri, Process.myPid(), Process.myUid(), Intent.FLAG_GRANT_WRITE_URI_PERMISSION) ==
            PackageManager.PERMISSION_GRANTED

    private fun formatSafTreeLabel(uri: Uri): String {
        val docId = runCatching { DocumentsContract.getTreeDocumentId(uri) }.getOrNull() ?: return "已选择文件夹"
        val clean = docId.substringAfter(':', docId).ifBlank { docId }
        return clean.substringAfterLast('/').ifBlank { clean }
    }

    private fun showExportOptions(film: FilmChoice, batch: Boolean = false) {
        val environment = CatalogGlassEnvironment().apply { bitmap = glassEnvironment.bitmap }
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(EditorPalette.surface)
            setPadding(dp(16),dp(12),dp(16),dp(8))
            clipChildren = false; clipToPadding = false
        }
        val batchCount = pendingExportTargetPhotos.size
        panel.addView(label(if (batch) "批量导出 · $batchCount 张" else "导出照片",21f,EditorPalette.text).apply {
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        })
        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; clipChildren = false; clipToPadding = false
        }
        val scroll = SliderAxisScrollView(this).apply {
            // The buttons stay outside this viewport. Clip overflowing settings
            // here so text cannot show through their translucent glass surfaces.
            isFillViewport = false; clipChildren = true; clipToPadding = true
            setPadding(0, 0, 0, dp(8))
            addView(body,ViewGroup.LayoutParams(-1,-2))
        }
        panel.addView(scroll,LinearLayout.LayoutParams(-1,0,1f))
        if (batch) {
            val editedCount = pendingExportTargetPhotos.count { it.edited }
            body.addView(label(
                "每张照片将按各自已保存的胶片、颗粒与调色参数独立渲染（已单独调色 $editedCount / $batchCount 张）。",
                12f, EditorPalette.muted
            ).apply { setPadding(0, dp(4), 0, dp(12)) })
        } else {
            body.addView(label(currentRecipe().summary(film.name), 12f, EditorPalette.muted).apply {
                setPadding(0, dp(4), 0, dp(10))
            })
        }

        // Batch destination selector: MediaStore Gallery (default on API 29+) vs remembered SAF folder
        var destSpinner: Spinner? = null
        var safFolderRow: LinearLayout? = null
        if (batch) {
            body.addView(label("保存位置", 13f, EditorPalette.muted))
            val supportsGallery = Build.VERSION.SDK_INT >= 29
            val destOptions = if (supportsGallery) listOf("保存到系统相册（Pictures/CXO FilmPack）", "保存到自定义文件夹（SAF）")
            else listOf("保存到自定义文件夹（SAF）")
            val storedMode = preferences.getInt("export.batchDestMode", 0).coerceIn(0, destOptions.lastIndex)
            val spinner = Spinner(this).apply {
                tag = "export_destination"
                adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item, destOptions)
                setSelection(storedMode)
            }
            destSpinner = spinner
            body.addView(spinner, LinearLayout.LayoutParams(-1, dp(52)))

            val folderLabel = label("", 12f, EditorPalette.accent).apply {
                maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.MIDDLE
            }
            safPickerLabelView = folderLabel
            fun refreshSafLabel() {
                folderLabel.text = when {
                    hasValidPersistedSafTree(safTreeUri) ->
                        "已记住文件夹：${safTreeLabel.ifBlank { "已授权目录" }}"
                    sessionSafTree?.let(::hasWriteAccess) == true ->
                        "本次文件夹：${sessionSafTreeLabel.ifBlank { "已授权目录" }}（重启应用后需重新选择）"
                    else -> "尚未选择文件夹，点击开始后将弹出选择"
                }
            }
            refreshSafLabel()
            val row = LinearLayout(this).apply {
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(4), dp(2), dp(4), dp(8))
                addView(folderLabel, LinearLayout.LayoutParams(0, -2, 1f))
                addView(button("更改", "export_change_folder", environment) {
                    safPickerForSettingsOnly = true
                    launchBatchDestination()
                }, LinearLayout.LayoutParams(dp(84), dp(46)))
            }
            safFolderRow = row
            body.addView(row)
            fun updateDestVisibility() {
                val isSaf = !supportsGallery || spinner.selectedItemPosition == 1
                row.visibility = if (isSaf) View.VISIBLE else View.GONE
                refreshSafLabel()
            }
            updateDestVisibility()
            spinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) = updateDestVisibility()
                override fun onNothingSelected(parent: AdapterView<*>?) = Unit
            }
        }

        body.addView(label("保存格式",13f,EditorPalette.muted))
        val format = Spinner(this).apply {
            tag = "export_format"
            adapter = ArrayAdapter(this@MainActivity,android.R.layout.simple_spinner_dropdown_item,
                listOf("JPEG · 体积更小","TIFF · 8位 RGB，无损"))
            setSelection(if(preferences.getString("export.format","JPEG")=="TIFF") 1 else 0)
        }
        body.addView(format,LinearLayout.LayoutParams(-1,dp(52)))
        val qualityLabel = label("JPEG 质量",14f,EditorPalette.text)
        body.addView(qualityLabel)
        val quality = CatalogGlassSlider(this,environment).apply {
            tag = "export_quality"; max = 99
            progress = preferences.getInt("export.quality",98).coerceIn(1,100)-1
            contentDescription = "JPEG保存质量，1到100"
        }
        fun updateQuality() {
            val jpeg = format.selectedItemPosition==0
            quality.isEnabled = jpeg
            qualityLabel.text = if(jpeg) "JPEG 质量 ${quality.progress+1}" else "TIFF 无损保存 · 无需设置质量"
            qualityLabel.alpha = if(jpeg) 1f else .6f
        }
        quality.setOnSeekBarChangeListener(object:CatalogGlassSlider.OnSeekBarChangeListener {
            override fun onProgressChanged(bar:CatalogGlassSlider?,value:Int,fromUser:Boolean) {updateQuality()}
            override fun onStartTrackingTouch(bar:CatalogGlassSlider?) = Unit
            override fun onStopTrackingTouch(bar:CatalogGlassSlider?) = Unit
        })
        body.addView(quality,LinearLayout.LayoutParams(-1,dp(64)))
        body.addView(label("输出分辨率 · 保持比例，只缩小",14f,EditorPalette.text))
        val edges = listOf(0,6000,4000,3000,2000,1600,1080,-1)
        val storedEdge = preferences.getInt("export.longEdge",0).coerceIn(0,65500)
        val resolution = Spinner(this).apply {
            tag = "export_resolution"
            adapter = ArrayAdapter(this@MainActivity,android.R.layout.simple_spinner_dropdown_item,
                listOf("原始尺寸","最长边 6000 像素","最长边 4000 像素","最长边 3000 像素",
                    "最长边 2000 像素","最长边 1600 像素","最长边 1080 像素","自定义最长边…"))
            setSelection(edges.indexOf(storedEdge).takeIf {it>=0} ?: edges.lastIndex)
        }
        body.addView(resolution,LinearLayout.LayoutParams(-1,dp(52)))
        val customEdge = EditText(this).apply {
            tag = "export_custom_edge"; hint = "最长边像素，1–65500"
            inputType = android.text.InputType.TYPE_CLASS_NUMBER
            setSingleLine(true); setTextColor(EditorPalette.text); setHintTextColor(EditorPalette.muted)
            if(storedEdge>0) setText(storedEdge.toString())
            visibility = if(resolution.selectedItemPosition==edges.lastIndex) View.VISIBLE else View.GONE
        }
        body.addView(customEdge,LinearLayout.LayoutParams(-1,dp(56)))
        body.addView(label("先完成调色、胶片、颗粒与边框，再缩小整张照片。低像素输出会让细颗粒自然融合；想保留明显颗粒，可提高颗粒尺寸后再导出。\n\nTIFF 当前为 8 位 RGB，无损但文件较大；不增加原图的色彩位深。",12f,EditorPalette.muted).apply {
            setPadding(0,dp(8),0,dp(12))
        })
        format.onItemSelectedListener = object:AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent:AdapterView<*>?,view:View?,position:Int,id:Long) {updateQuality()}
            override fun onNothingSelected(parent:AdapterView<*>?) = Unit
        }
        resolution.onItemSelectedListener = object:AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent:AdapterView<*>?,view:View?,position:Int,id:Long) {
                customEdge.visibility = if(position==edges.lastIndex) View.VISIBLE else View.GONE
            }
            override fun onNothingSelected(parent:AdapterView<*>?) = Unit
        }
        fun captureExportSettings(): ExportSettings? {
            val edge = if(resolution.selectedItemPosition==edges.lastIndex) {
                val value = customEdge.text.toString().toIntOrNull()
                if(value==null || value !in 1..65500) {
                    customEdge.error = "请输入1到65500之间的像素数"
                    return null
                }
                value
            } else edges[resolution.selectedItemPosition]
            val captured = ExportSettings(
                format=if(format.selectedItemPosition==0) ExportFormat.JPEG else ExportFormat.TIFF,
                jpegQuality=quality.progress+1,maxLongEdge=edge)
            pendingExportSettings = captured
            preferences.edit().putString("export.format",captured.format.name)
                .putInt("export.quality",captured.jpegQuality)
                .putInt("export.longEdge",edge).apply()
            return captured
        }

        var launched = false
        val dialog = AlertDialog.Builder(this)
            .setView(catalogSheet(this, environment, panel, fillAvailableHeight = true)).create()
        exportSettingsDialog = dialog

        if (!batch && Build.VERSION.SDK_INT >= 29) {
            panel.addView(CatalogGlassButton(this, environment, true).apply {
                text = "直接保存到相册"; tag = "export_to_gallery"
                setOnClickListener {
                    val captured = captureExportSettings() ?: return@setOnClickListener
                    val uri = sourceUri ?: return@setOnClickListener
                    val name = libraryPhotos.firstOrNull { it.id == activePhotoId }?.displayName
                    val item = BatchPhotoItem(
                        uri = uri,
                        settings = BatchPhotoSettings(film, pendingExportIntensity, pendingExportGrain, pendingExportPost, captured),
                        displayName = name,
                    )
                    launched = true
                    choosingDestination = false
                    pendingExportFilm = null
                    dialog.dismiss()
                    exportBatchItems(listOf(item), MediaStoreBatchPhotoDestination(applicationContext), "系统相册 (Pictures/CXO FilmPack)")
                }
            }, LinearLayout.LayoutParams(-1, dp(64)).apply { bottomMargin = dp(4) })
        }

        panel.addView(CatalogGlassButton(this, environment, batch || Build.VERSION.SDK_INT < 29).apply {
            text = if (batch) "开始批量导出 · $batchCount 张" else "另存为文件…"
            tag = "export_confirm"
            setOnClickListener {
                val captured = captureExportSettings() ?: return@setOnClickListener
                if (batch) {
                    val supportsGallery = Build.VERSION.SDK_INT >= 29
                    val mode = destSpinner?.selectedItemPosition ?: 0
                    preferences.edit().putInt("export.batchDestMode", mode).apply()
                    val useGallery = supportsGallery && mode == 0
                    val items = pendingExportTargetPhotos.mapNotNull { photo ->
                        val resolvedFilm = filmForToken(photo.recipe.filmToken) ?: film
                        BatchPhotoItem(
                            uri = photo.uri,
                            settings = BatchPhotoSettings(
                                film = resolvedFilm,
                                intensity = photo.recipe.intensity,
                                grain = photo.recipe.grain,
                                post = photo.recipe.post,
                                export = captured,
                            ),
                            displayName = photo.displayName,
                        )
                    }
                    if (items.isEmpty()) return@setOnClickListener
                    launched = true
                    dialog.dismiss()
                    if (useGallery) {
                        choosingDestination = false
                        pendingExportTargetPhotos = emptyList()
                        exitMultiSelect()
                        exportBatchItems(items, MediaStoreBatchPhotoDestination(applicationContext), "系统相册 (Pictures/CXO FilmPack)")
                    } else {
                        // A folder picked this session is used for the rest of it,
                        // even when its grant could not be persisted.
                        val existingTree = safTreeUri
                        val sessionTree = sessionSafTree?.takeIf(::hasWriteAccess)
                        val (tree, treeLabel) = when {
                            hasValidPersistedSafTree(existingTree) && existingTree != null ->
                                existingTree to safTreeLabel.ifBlank { "自定义目录" }
                            sessionTree != null -> sessionTree to sessionSafTreeLabel.ifBlank { "自定义目录" }
                            else -> null to ""
                        }
                        if (tree != null) {
                            choosingDestination = false
                            pendingExportTargetPhotos = emptyList()
                            exitMultiSelect()
                            exportBatchItems(items, DocumentBatchPhotoDestination(applicationContext, tree), "文件夹 · $treeLabel")
                        } else {
                            pendingBatchItems = items
                            safPickerForSettingsOnly = false
                            launchBatchDestination()
                        }
                    }
                } else {
                    launched = true
                    dialog.dismiss()
                    launchExportDestination(film)
                }
            }
        }, LinearLayout.LayoutParams(-1, dp(62)))
        panel.addView(button("取消","export_cancel",environment) {dialog.dismiss()},LinearLayout.LayoutParams(-1,dp(54)))
        dialog.setOnDismissListener {
            exportSettingsDialog = null
            safPickerLabelView = null
            if(!launched) {
                choosingDestination = false; pendingExportFilm = null
                if(batch) pendingExportTargetPhotos = emptyList()
                if(!destroyed) updateControls()
            }
        }
        updateQuality()
        attachDialogOwners(dialog); dialog.show(); styleSheet(dialog)
        dialog.window?.apply {
            setLayout(-1,(resources.displayMetrics.heightPixels*.82f).toInt())
            clearFlags(WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM)
            setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        }
    }

    private fun launchExportDestination(film:FilmChoice) {
        val safeName = film.name.replace(Regex("""[^\p{L}\p{N}._-]+"""), "-").trim('-').take(60)
        val tiff = pendingExportSettings.format==ExportFormat.TIFF
        try {
            startActivityForResult(Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                type = if(tiff) "image/tiff" else "image/jpeg"
                addCategory(Intent.CATEGORY_OPENABLE)
                putExtra(Intent.EXTRA_TITLE, "cxo-$safeName.${if(tiff) "tif" else "jpg"}")
            }, REQUEST_EXPORT)
        } catch (_: Exception) {
            choosingDestination = false; pendingExportFilm = null
            status.text = "无法打开保存位置，请稍后重试。"
            updateControls()
        }
    }

    private fun launchBatchDestination() {
        try {
            startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).apply {
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
                    Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION or Intent.FLAG_GRANT_PREFIX_URI_PERMISSION)
            }, REQUEST_BATCH_DESTINATION)
        } catch (_: Exception) {
            finishBatchSelection("无法打开保存文件夹，请稍后重试。")
        }
    }

    private fun grainDisplayName(identifier: String): String = films.firstOrNull { it.token == identifier }?.name ?: identifier

    private fun chooseGrainPack() {
        if (exporting || importingPack || choosingDestination) return
        choosingDestination=true; updateControls()
        try {
            startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                type="*/*"; addCategory(Intent.CATEGORY_OPENABLE)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                putExtra(Intent.EXTRA_TITLE,"选择 native-grain8-v1.cxograinpack")
            },REQUEST_GRAIN_PACK)
        } catch (_: Exception) {
            choosingDestination=false;status.text="无法打开资源包选择器";updateControls()
        }
    }

    /** Same bounded content-URI import used by the system picker. */
    fun importGrainPack(uri: Uri) {
        if (destroyed || importingPack || exporting || choosingDestination || processor == null) return
        imageGeneration.incrementAndGet(); loading=false
        previewGeneration.incrementAndGet(); rendering=false
        importingPack=true; packCancelled.set(false)
        progress.progress=0;status.text="正在导入颗粒资源包…";updateControls()
        worker.execute {
            try {
                val identifiers=requireNotNull(grainStore).importPack(uri,{ percent -> runOnUiThread {
                    if (!destroyed && importingPack) progress.progress=percent
                } },{ destroyed || packCancelled.get() })
                runOnUiThread {
                    if (!destroyed) {
                        grainIdentifiers=identifiers;importingPack=false
                        status.text="已安装 ${identifiers.size}种颗粒 · 点击颗粒设置开启"
                        updateControls()
                        if (grainSettings.enabled || rendered == null) sourceUri?.let(::loadPhoto)
                    }
                }
            } catch (failure: Throwable) {
                runOnUiThread {
                    if (!destroyed) {
                        importingPack=false
                        status.text=if (failure is CancellationException) "已取消资源包导入，原资源包保留"
                            else "导入失败，原资源包保留：${failureText(failure,"请重试")}"
                        updateControls()
                    }
                }
            }
        }
    }

    private fun showGrainSettings() {
        if (exporting || importingPack || choosingDestination) return
        if (grainIdentifiers.isEmpty()) {
            AlertDialog.Builder(this).setTitle("内置颗粒尚未就绪")
                .setMessage("请重新打开应用重试，并检查可用存储空间。若仍失败，可重新安装完整安装包。")
                .setPositiveButton("知道了",null)
                .setNeutralButton("关闭颗粒") { _,_ ->
                    grainSettings=grainSettings.copy(enabled=false);grainSettings.save(preferences)
                    updateControls();sourceUri?.let(::loadPhoto)
                }
                .setNegativeButton("取消",null).show()
            return
        }
        grainDialog?.dismiss()
        // Rebuilt after a configuration change, the sheet starts from the base
        // it opened with and the value it was previewing; otherwise both are
        // the active settings.
        val current=grainSheetBase ?: grainSettings
        val initial=grainSheetLive ?: current
        var committed=false
        var ready=false
        var publishing=false
        var publish:(Boolean)->Boolean={false}
        val dialogEnvironment=CatalogGlassEnvironment().apply {bitmap=glassEnvironment.bitmap}
        val panel=LinearLayout(this).apply {
            orientation=LinearLayout.VERTICAL;clipChildren=false;clipToPadding=false
            isFocusable=true;isFocusableInTouchMode=true;defaultFocusHighlightEnabled=false
            setPadding(dp(16),dp(8),dp(16),dp(8))
        }
        val enabled=CatalogGlassToggle(this,dialogEnvironment).apply { text="启用颗粒";isChecked=initial.enabled;tag="grain_enabled" }
        panel.addView(enabled,LinearLayout.LayoutParams(-1,dp(76)))
        panel.addView(label("颗粒类型",13f,EditorPalette.muted))
        val identifiers=listOf("")+grainIdentifiers.sortedBy { grainDisplayName(it) }
        val source=Spinner(this).apply {
            tag="grain_source"
            adapter=ArrayAdapter(this@MainActivity,android.R.layout.simple_spinner_dropdown_item,
                identifiers.map { if (it.isEmpty()) "跟随当前胶片" else grainDisplayName(it) })
            setSelection(identifiers.indexOf(initial.identifier).coerceAtLeast(0))
        }
        panel.addView(source)
        panel.addView(label("没有跟随映射的风格，请明确选择一种颗粒。",12f,EditorPalette.muted))
        val value=label("颗粒强度 ${initial.intensity}",13f,EditorPalette.muted)
        panel.addView(value)
        val strength=CatalogGlassSlider(this,dialogEnvironment).apply {
            tag="grain_intensity";max=200;progress=initial.intensity;contentDescription="颗粒强度，0到200"
            var tracking=false
            setOnSeekBarChangeListener(object: CatalogGlassSlider.OnSeekBarChangeListener {
                override fun onProgressChanged(bar: CatalogGlassSlider?,p: Int,user: Boolean) { value.text="颗粒强度 $p";publish(tracking) }
                override fun onStartTrackingTouch(bar: CatalogGlassSlider?) {tracking=true}
                override fun onStopTrackingTouch(bar: CatalogGlassSlider?) {tracking=false;publish(false)}
            })
        }
        panel.addView(strength,LinearLayout.LayoutParams(-1,dp(64)))
        panel.addView(label("颗粒尺寸",13f,EditorPalette.muted))
        val formats=NativeGrain8Geometry.Format.entries
        val format=Spinner(this).apply {
            tag="grain_format"
            adapter=ArrayAdapter(this@MainActivity,android.R.layout.simple_spinner_dropdown_item,
                listOf("自动 · 24×36","自动 · 中画幅","自动 · 大画幅","手动"))
            setSelection(formats.indexOf(initial.format))
        }
        panel.addView(format)
        val manualValue=label("手动尺寸 ${initial.manualSize}",13f,EditorPalette.muted)
        panel.addView(manualValue)
        val manual=CatalogGlassSlider(this,dialogEnvironment).apply {
            tag="grain_manual_size";max=9;progress=(initial.manualSize*2).toInt()-1
            contentDescription="手动颗粒尺寸，0.5到5"
            var tracking=false
            setOnSeekBarChangeListener(object: CatalogGlassSlider.OnSeekBarChangeListener {
                override fun onProgressChanged(bar: CatalogGlassSlider?,p: Int,user: Boolean) { manualValue.text="手动尺寸 ${(p+1)/2f}";publish(tracking) }
                override fun onStartTrackingTouch(bar: CatalogGlassSlider?) {tracking=true}
                override fun onStopTrackingTouch(bar: CatalogGlassSlider?) {tracking=false;publish(false)}
            })
        }
        panel.addView(manual,LinearLayout.LayoutParams(-1,dp(64)))
        manual.isEnabled=initial.format==NativeGrain8Geometry.Format.MANUAL
        manualValue.alpha=if(manual.isEnabled)1f else .45f
        format.onItemSelectedListener=object: AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?,view: View?,position: Int,id: Long) {
                manual.isEnabled=formats[position]==NativeGrain8Geometry.Format.MANUAL
                manualValue.alpha=if (manual.isEnabled) 1f else .45f
                if(ready && formats[position]!=grainSettings.format)publish(false)
            }
            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
        }
        var seed=initial.seed
        val shuffle=button(if(initial.seed!=current.seed) "已重新随机" else "重新随机", "grain_shuffle",dialogEnvironment) { }
        shuffle.setOnClickListener {
            seed=java.security.SecureRandom().nextInt().toLong() and 0xFFFFFFFFL
            shuffle.text="已重新随机";publish(false)
        }
        panel.addView(shuffle,LinearLayout.LayoutParams(-1,dp(64)).apply {topMargin=dp(8)})
        panel.addView(label("保存时会按原图分辨率呈现颗粒细节。",12f,EditorPalette.muted))
        fun updatePreview(tracking:Boolean) {
            if(loading)return
            if(grainSettings.enabled && grainPreview==null)sourceUri?.let(::loadPhoto)
            else if(original!=null)renderPreview(tracking)
            else sourceUri?.let(::loadPhoto)
        }
        var lastPublished=initial
        publish=publish@ {tracking ->
            if(!ready || publishing)return@publish false
            val candidate=GrainSettings(enabled.isChecked,identifiers[source.selectedItemPosition.coerceAtLeast(0)],strength.progress,
                formats[format.selectedItemPosition.coerceAtLeast(0)],(manual.progress+1)/2f,seed)
            val failure=if(candidate.enabled)runCatching {candidate.resolve(requireNotNull(selectedFilm),grainIdentifiers)}.exceptionOrNull() else null
            if(failure!=null) {
                Toast.makeText(this,failure.message,Toast.LENGTH_LONG).show()
                publishing=true;enabled.isChecked=grainSettings.enabled;publishing=false
                return@publish false
            }
            if(candidate!=lastPublished || !tracking) {
                grainSettings=candidate;lastPublished=candidate;grainSheetLive=candidate
                updatePreview(tracking)
                // P13: while a slider is being dragged every progress event used
                // to call updateControls(), which rebuilds the film strip's card
                // states and notifies the whole library adapter — dozens of view
                // updates per drag. The sheet's own controls already show the live
                // value; refresh the main UI on release or on discrete changes.
                if(!tracking) updateControls()
            }
            true
        }
        val footer=LinearLayout(this).apply {gravity=Gravity.END or Gravity.CENTER_VERTICAL;clipChildren=false;clipToPadding=false}
        val cancel=button("取消", "grain_cancel",dialogEnvironment) {grainDialog?.dismiss()}
        val apply=CatalogGlassButton(this,dialogEnvironment,true).apply {text="应用";tag="grain_apply"}
        footer.addView(cancel,LinearLayout.LayoutParams(dp(112),dp(64)))
        footer.addView(apply,LinearLayout.LayoutParams(dp(112),dp(64)))
        footer.setPadding(dp(8),dp(8),dp(8),dp(8))
        val grainScroll=SliderAxisScrollView(this).apply {
            tag="grain_settings_scroll"
            // This viewport must clip its scrolling content above the pinned
            // actions, while each glass control reserves its own optical gutter.
            clipChildren=true;clipToPadding=true;isVerticalScrollBarEnabled=false
            addOnLayoutChangeListener { view,_,_,_,_,_,_,_,_ ->
                view.clipBounds=android.graphics.Rect(0,0,view.width,view.height)
            }
            addView(panel)
        }
        val grainSheet=LinearLayout(this).apply {
            orientation=LinearLayout.VERTICAL;clipChildren=false;clipToPadding=false
            addView(grainScroll,LinearLayout.LayoutParams(-1,0,1f))
            addView(footer,LinearLayout.LayoutParams(-1,dp(80)))
        }
        panel.requestFocus() // Do not auto-focus a slider and scroll the toggle behind the title.
        val dialog=AlertDialog.Builder(this).setTitle("颗粒设置")
            .setView(catalogSheet(this,dialogEnvironment,grainSheet)).create()
        grainDialog=dialog
        grainSheetBase=current;grainSheetLive=initial
        dialog.setOnDismissListener {
            ready=false;grainDialog=null
            grainSheetBase=null;grainSheetLive=null
            if(!committed && grainSettings!=current) {
                grainSettings=current
                if(!destroyed) {updateControls();updatePreview(false)}
            }
        }
        dialog.setOnShowListener {
            panel.requestFocus();grainScroll.post {grainScroll.scrollTo(0,0)}
            apply.setOnClickListener {
                if(publish(false)) {committed=true;grainSettings.save(preferences);persistActiveRecipe(true);dialog.dismiss();updateControls()}
            }
            source.onItemSelectedListener=object:AdapterView.OnItemSelectedListener {
                override fun onItemSelected(parent:AdapterView<*>?,view:View?,position:Int,id:Long) {
                    if(ready && identifiers[position]!=grainSettings.identifier)publish(false)
                }
                override fun onNothingSelected(parent:AdapterView<*>?) = Unit
            }
            enabled.onCheckedChange={if(ready)publish(false)}
            ready=true
        }
        attachDialogOwners(dialog)
        dialog.show()
        styleSheet(dialog)
        dialog.window?.apply {
            setLayout(-1,(resources.displayMetrics.heightPixels*.58f).toInt())
            setGravity(Gravity.BOTTOM);attributes=attributes.apply {dimAmount=0f}
        }
    }

    @Deprecated("Platform Activity result callback remains supported without extra dependencies")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQUEST_IMPORT_PHOTOS) {
            choosingDestination = false
            val selected = buildList {
                data?.clipData?.let { clip -> for (i in 0 until clip.itemCount) add(clip.getItemAt(i).uri) }
                data?.data?.let(::add)
            }.distinct()
            if (resultCode != RESULT_OK || selected.isEmpty()) {
                updateControls()
                refreshLibraryUi()
            } else {
                val existingUris = libraryPhotos.map { it.uriString }.toSet()
                val baseRecipe = PhotoRecipe(filmToken = defaultFilm()?.token ?: "", intensity = 100)
                val wasEmpty = libraryPhotos.isEmpty()
                // Free the quota first: a `take` past the per-app cap fails into
                // the notice below and leaves an entry that cannot be reopened.
                releaseUnreferencedGrants()
                // P15: the grant and display-name round-trips used to run one by
                // one on the main thread (three binders per URI, and
                // persistedUriPermissions returns the whole list every call).
                // Do the whole batch on the worker and touch only the library
                // list on the UI thread. The single grant snapshot below is
                // read after releaseUnreferencedGrants() freed the quota.
                val heldGrants = if (selected.any { it.scheme == "content" }) {
                    runCatching {
                        contentResolver.persistedUriPermissions
                            .filter { it.isReadPermission }.mapTo(HashSet()) { it.uri }
                    }.getOrDefault(emptySet())
                } else emptySet()
                worker.execute {
                    val added = mutableListOf<LibraryPhoto>()
                    var temporaryAccess = 0
                    try {
                        val pending = selected.filter { it.toString() !in existingUris }
                        val names = libraryStore.displayNames(pending) { destroyed }
                        for (uri in selected) {
                            if (uri.scheme == "content") {
                                runCatching {
                                    contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                }
                                if (uri !in heldGrants) temporaryAccess++
                            }
                            if (uri.toString() !in existingUris) {
                                added += libraryStore.createEntry(uri, baseRecipe, names[uri])
                            }
                        }
                    } catch (_: Throwable) {
                        // Fall through with whatever was created; the UI notice
                        // below still reflects what actually landed in the list.
                    }
                    val access = temporaryAccess
                    runOnUiThread {
                        if (destroyed) return@runOnUiThread
                        if (added.isNotEmpty()) {
                            libraryPhotos.addAll(0, added)
                            saveLibrary(flush = true)
                        }
                        updateControls()
                        refreshLibraryUi()
                        if (wasEmpty && added.size == 1 && !multiSelectMode) {
                            openLibraryPhoto(added.first())
                        } else if (added.isNotEmpty() && librarySaveFailure == null) {
                            Toast.makeText(this, "已导入 ${added.size} 张照片到图库", Toast.LENGTH_SHORT).show()
                        } else if (added.isEmpty()) {
                            Toast.makeText(this, "所选照片已在图库中", Toast.LENGTH_SHORT).show()
                        }
                        if (access > 0) Toast.makeText(this,
                            "$access 张照片未获长期读取授权，重启后可能需要从文件重新选择。原图不会被复制。", Toast.LENGTH_LONG).show()
                    }
                }
            }
        } else if (requestCode == REQUEST_BATCH_DESTINATION) {
            val directory = data?.data
            if (resultCode == RESULT_OK && directory != null) {
                val previousTree = safTreeUri
                runCatching {
                    when (data.flags and (Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)) {
                        Intent.FLAG_GRANT_READ_URI_PERMISSION -> contentResolver.takePersistableUriPermission(directory, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        Intent.FLAG_GRANT_WRITE_URI_PERMISSION -> contentResolver.takePersistableUriPermission(directory, Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
                        (Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION) ->
                            contentResolver.takePersistableUriPermission(directory, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
                    }
                }
                val labelText = formatSafTreeLabel(directory)
                val remembered = hasValidPersistedSafTree(directory)
                safTreeUri = directory.takeIf { remembered }
                // One folder is remembered at a time. Until now the previous
                // one's grant stayed behind for good, counting against the
                // per-app limit that the library's photo grants share.
                if (previousTree != null && previousTree != safTreeUri) {
                    for (mode in intArrayOf(Intent.FLAG_GRANT_READ_URI_PERMISSION, Intent.FLAG_GRANT_WRITE_URI_PERMISSION)) {
                        runCatching { contentResolver.releasePersistableUriPermission(previousTree, mode) }
                    }
                }
                safTreeLabel = if (remembered) labelText else ""
                // Kept for this session only: the grant ends with the process.
                sessionSafTree = if (remembered) null else directory.takeIf(::hasWriteAccess)
                sessionSafTreeLabel = if (sessionSafTree != null) labelText else ""
                preferences.edit()
                    .putString("export.safTreeUri", safTreeUri?.toString())
                    .putString("export.safTreeLabel", safTreeLabel)
                    .apply()
                safPickerLabelView?.text = if (remembered) "已记住文件夹：$labelText" else "本次文件夹：$labelText（重启应用后需重新选择）"
                if (!remembered) Toast.makeText(this, "文件夹未获长期写入授权，本次运行内继续使用，重启应用后需重新选择。", Toast.LENGTH_LONG).show()
                if (safPickerForSettingsOnly) {
                    safPickerForSettingsOnly = false
                } else {
                    val items = pendingBatchItems.toList()
                    pendingBatchItems = emptyList()
                    pendingExportTargetPhotos = emptyList()
                    choosingDestination = false
                    if (items.isNotEmpty() && processor != null) {
                        exitMultiSelect()
                        exportBatchItems(items, DocumentBatchPhotoDestination(applicationContext, directory), "文件夹 · $labelText")
                    } else finishBatchSelection("编辑状态已重建，请重新导出。")
                }
            } else {
                if (safPickerForSettingsOnly) {
                    safPickerForSettingsOnly = false
                } else {
                    finishBatchSelection(if (resultCode == RESULT_OK) "编辑状态已重建，请重新导出。" else "已取消批量保存")
                }
            }
        } else if (requestCode == REQUEST_GRAIN_PACK) {
            choosingDestination = false
            val uri = data?.data
            if (resultCode == RESULT_OK && uri != null) importGrainPack(uri)
            else { status.text="已取消资源包选择"; updateControls() }
        } else if (requestCode == REQUEST_PHOTO && resultCode == RESULT_OK) {
            val uri = data?.data ?: return
            try {
                if (data.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0) {
                    contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
            } catch (_: SecurityException) { /* Some image providers grant this session only. */ }
            loadPhoto(uri)
        } else if (requestCode == REQUEST_EXPORT) {
            choosingDestination = false
            val film = pendingExportFilm
            val exportIntensity = pendingExportIntensity
            pendingExportFilm = null
            val destination = data?.data
            if (resultCode == RESULT_OK && destination != null && film != null && processor != null && sourceUri != null) {
                exportPhoto(destination, film, exportIntensity,pendingExportGrain,pendingExportPreview)
            } else {
                if (resultCode == RESULT_OK && destination != null && destination != sourceUri) {
                    // The system may recreate the editor while its external picker is open.
                    // No render snapshot survives that event; remove the newly created empty
                    // document instead of leaving a misleading successful-looking file.
                    worker.execute { PhotoProcessor.deleteOutputUri(applicationContext, destination) }
                    status.text = "编辑状态已重建，本次保存已取消；照片就绪后请重新导出。"
                } else status.text = "已取消保存"
                updateControls()
            }
        }
    }

    private fun exportPhoto(destination: Uri, film: FilmChoice, exportIntensity: Int,
                            settings: GrainSettings, metadata: PhotoGrainPreview?) {
        val uri = sourceUri ?: return
        val engine = processor ?: return
        val postSnapshot = pendingExportPost
        val exportSnapshot = pendingExportSettings
        previewGeneration.incrementAndGet()
        rendering = false
        previewBarrier.incrementAndGet();pendingPreview=null;previewInteraction=false
        exporting = true
        exportCancelled.set(false)
        progress.progress = 0
        status.text = "正在保存照片…请保持应用前台，退出编辑会取消保存。"
        updateControls()
        worker.execute {
            try {
                val lastProgress = AtomicInteger(-1)
                val layer = if (settings.enabled) {
                    val identifier=settings.resolve(film,grainIdentifiers)
                    requireNotNull(grainStore).prepare(engine.grainRequest(requireNotNull(metadata),film,
                        identifier,settings.format,settings.manualSize,settings.intensity,settings.seed,fullResolution=true))
                } else null
                val result = engine.export(uri, film, destination, { value ->
                    val percent = value.coerceIn(0, 100)
                    if (lastProgress.getAndSet(percent) != percent) runOnUiThread {
                        if (!destroyed && exporting) progress.progress = percent
                    }
                }, { destroyed || exportCancelled.get() }, intensity = exportIntensity,grain=layer,post=postSnapshot,settings=exportSnapshot)
                runOnUiThread {
                    if (!destroyed) {
                        exporting = false
                        status.text = "已保存 ${exportSnapshot.format.name} · ${result.width} × ${result.height} · ${formatSeconds(result.elapsedMillis)} 秒" +
                            if (result.resized) "\n已按输出设置或处理尺寸限制缩小。" else ""
                        updateControls()
                    }
                }
            } catch (error: Throwable) {
                // The same test that refused the export: under another URI the
                // destination can be the original itself.
                if (destination != uri && !engine.overwritesSource(uri, destination)) engine.deleteOutput(destination)
                runOnUiThread {
                    if (!destroyed) {
                        exporting = false
                        status.text = if (exportCancelled.get() || error is CancellationException) "已取消保存" else "保存失败：${failureText(error,"请重试")}"
                        updateControls()
                    }
                }
            }
        }
    }

    private fun showBatchProgressDialog(total: Int, destinationLabel: String) {
        batchProgressDialog?.dismiss()
        batchCancelArmed = false
        val env = CatalogGlassEnvironment().apply { bitmap = glassEnvironment.bitmap }
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(EditorPalette.surface)
            setPadding(dp(18), dp(16), dp(18), dp(12))
            clipChildren = false; clipToPadding = false
        }
        val titleView = label(if (total > 1) "正在批量导出 · $total 张" else "正在导出照片", 20f, EditorPalette.text).apply {
            tag = "batch_progress_title"
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        }
        panel.addView(titleView)

        val itemRow = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(12), 0, dp(10))
        }
        val thumbView = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            background = EditorPalette.rounded(0xFF1A1410.toInt(), dp(10).toFloat())
            clipToOutline = true
        }
        itemRow.addView(thumbView, LinearLayout.LayoutParams(dp(58), dp(58)).apply { marginEnd = dp(12) })
        val detailCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val detailView = label("准备处理…", 13f, EditorPalette.text).apply {
            tag = "batch_progress_detail"
            maxLines = 2; ellipsize = android.text.TextUtils.TruncateAt.MIDDLE
        }
        val statsView = label("目标：$destinationLabel", 11f, EditorPalette.muted).apply {
            tag = "batch_progress_stats"
            setPadding(0, dp(4), 0, 0)
        }
        detailCol.addView(detailView)
        detailCol.addView(statsView)
        itemRow.addView(detailCol, LinearLayout.LayoutParams(0, -2, 1f))
        panel.addView(itemRow)

        val bar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100; progress = 0
            progressTintList = android.content.res.ColorStateList.valueOf(EditorPalette.accent)
        }
        panel.addView(bar, LinearLayout.LayoutParams(-1, dp(8)).apply { bottomMargin = dp(12) })

        val failureText = label("", 12f, EditorPalette.text).apply {
            setPadding(dp(8), dp(8), dp(8), dp(8))
        }
        val failureScroll = ScrollView(this).apply {
            visibility = View.GONE
            background = EditorPalette.rounded(0x28000000, dp(10).toFloat())
            addView(failureText)
        }
        panel.addView(failureScroll, LinearLayout.LayoutParams(-1, dp(140)).apply { bottomMargin = dp(10) })

        val actionBtn = button("取消导出", "batch_progress_action", env) {
            if (!batchExporting) {
                batchProgressDialog?.dismiss()
            } else if (total > 1 && !batchCancelArmed) {
                batchCancelArmed = true
                batchProgressCancel?.text = "再次点击确认取消"
            } else {
                cancelWork()
                batchProgressCancel?.isEnabled = false
                batchProgressCancel?.text = "正在取消…"
            }
        }
        panel.addView(actionBtn, LinearLayout.LayoutParams(-1, dp(60)))

        batchProgressThumb = thumbView
        batchProgressTitle = titleView
        batchProgressDetail = detailView
        batchProgressStats = statsView
        batchProgressBar = bar
        batchProgressCancel = actionBtn
        batchProgressFailureScroll = failureScroll
        batchProgressFailureText = failureText

        val dialog = AlertDialog.Builder(this).setView(catalogSheet(this, env, panel)).create()
        dialog.setCancelable(false)
        dialog.setCanceledOnTouchOutside(false)
        batchProgressDialog = dialog
        dialog.setOnDismissListener {
            batchProgressDialog = null
            batchProgressThumb = null; batchProgressTitle = null; batchProgressDetail = null
            batchProgressStats = null; batchProgressBar = null; batchProgressCancel = null
            batchProgressFailureScroll = null; batchProgressFailureText = null
        }
        attachDialogOwners(dialog); dialog.show(); styleSheet(dialog)
    }

    private fun exportBatchItems(items: List<BatchPhotoItem>, destination: BatchPhotoDestination, destinationLabel: String) {
        val engine = processor ?: return
        val identifiers = grainIdentifiers.toList()
        previewGeneration.incrementAndGet()
        previewBarrier.incrementAndGet();pendingPreview=null;previewInteraction=false
        rendering = false
        exporting = true; batchExporting = true
        exportCancelled.set(false)
        lastBatchPercent = 0; progress.progress = 0
        status.text = "准备导出 ${items.size} 张照片…"
        updateControls()
        showBatchProgressDialog(items.size, destinationLabel)
        worker.execute {
            try {
                val result = BatchPhotoExporter(applicationContext, engine, requireNotNull(grainStore), identifiers).runItems(
                    items, destination, { state ->
                        runOnUiThread {
                            if (!destroyed && batchExporting) {
                                lastBatchPercent = state.percent
                                progress.progress = state.percent
                                batchProgressBar?.progress = state.percent
                                state.uri?.let { u ->
                                    libraryPhotos.firstOrNull { it.uriString == u.toString() }?.let { lp ->
                                        libraryThumbs[lp.id]?.let { bmp -> batchProgressThumb?.setImageBitmap(bmp) }
                                    }
                                }
                                if (!exportCancelled.get()) {
                                    status.text = "${state.index}/${state.total} · ${state.name} · ${state.itemPercent}%\n" +
                                        "已保存 ${state.succeeded} · 失败 ${state.failed} · ${formatSeconds(state.elapsedMillis)} 秒"
                                    batchProgressDetail?.text = "${state.index} / ${state.total} · ${state.name} · ${state.itemPercent}%"
                                    batchProgressStats?.text = "已保存 ${state.succeeded} · 失败 ${state.failed} · ${formatSeconds(state.elapsedMillis)} 秒"
                                }
                            }
                        }
                    }, { destroyed || exportCancelled.get() })
                runOnUiThread {
                    if (!destroyed) {
                        exporting = false; batchExporting = false
                        val summary = "${if(result.cancelled) "已取消导出" else "导出完成"} · 已保存 ${result.succeeded} · 失败 ${result.failures.size}" +
                            if(result.remaining > 0) " · 未处理 ${result.remaining}" else ""
                        status.text = "$summary\n${formatSeconds(result.elapsedMillis)} 秒"
                        batchProgressTitle?.text = if (result.cancelled) "已取消导出" else "导出完成"
                        batchProgressBar?.progress = if (result.cancelled) lastBatchPercent else 100
                        batchProgressDetail?.text = "已保存 ${result.succeeded} 张到 $destinationLabel"
                        batchProgressStats?.text = "失败 ${result.failures.size}${if (result.remaining > 0) " · 未处理 ${result.remaining}" else ""} · 用时 ${formatSeconds(result.elapsedMillis)} 秒"
                        if (result.failures.isNotEmpty()) {
                            batchProgressFailureText?.text = result.failures.joinToString("\n\n") { "${it.name}\n${it.reason}" }
                            batchProgressFailureScroll?.visibility = View.VISIBLE
                        }
                        batchProgressCancel?.isEnabled = true
                        batchProgressCancel?.text = "完成"
                        batchProgressDialog?.setCancelable(true)
                        batchProgressDialog?.setCanceledOnTouchOutside(true)
                        updateControls()
                    }
                }
            } catch (failure: Throwable) {
                runOnUiThread {
                    if (!destroyed) {
                        exporting = false; batchExporting = false
                        val msg = failureText(failure,"请重新选择保存位置")
                        status.text = "批量导出失败：$msg"
                        batchProgressTitle?.text = "导出失败"
                        batchProgressDetail?.text = msg
                        batchProgressCancel?.isEnabled = true
                        batchProgressCancel?.text = "关闭"
                        batchProgressDialog?.setCancelable(true)
                        batchProgressDialog?.setCanceledOnTouchOutside(true)
                        updateControls()
                    }
                }
            }
        }
    }

    private fun showBatchFailures(result: BatchPhotoResult) {
        val details = result.failures.joinToString("\n\n") { "${it.name}\n${it.reason}" }
        val scroll = ScrollView(this).apply {
            addView(label(details, 13f, EditorPalette.text).apply {setPadding(dp(20),dp(12),dp(20),dp(12))})
        }
        val dialog = AlertDialog.Builder(this).setTitle("未能处理的照片 · ${result.failures.size}")
            .setView(scroll).setPositiveButton("完成", null).create()
        batchResultDialog = dialog
        dialog.setOnDismissListener {batchResultDialog = null}
        attachDialogOwners(dialog);dialog.show();styleSheet(dialog)
        dialog.window?.setLayout(-1, minOf(dp(500), (resources.displayMetrics.heightPixels*.7f).toInt()))
    }

    private fun cancelWork() {
        if (importingPack) {
            packCancelled.set(true); cancelButton.isEnabled=false; status.text="正在取消资源包导入…"
            return
        }
        if (exporting) {
            exportCancelled.set(true)
            cancelButton.isEnabled = false
            status.text = if (batchExporting) "正在取消批量处理…已保存的照片会保留。" else "正在取消保存…"
            return
        }
        if (loading) {
            imageGeneration.incrementAndGet()
            sourceUri = null
            loading = false
        }
        previewGeneration.incrementAndGet()
        rendering = false
        status.text = "已取消"
        previewBarrier.incrementAndGet();pendingPreview=null;previewInteraction=false
        updatePhoto()
        updateControls()
    }

    private fun updatePhoto() {
        val bitmap = if (showOriginal || rendered == null) original else rendered
        photo.setImageBitmap(bitmap)
        glassEnvironment.bitmap=bitmap
        photo.comparisonEnabled=rendered!=null && !loading && !rendering
        placeholder.visibility = if (bitmap == null) View.VISIBLE else View.GONE
        if (bitmap == null) placeholder.text = photoLoadFailure?.let {
            "$it\n\n左右滑动可切换上一张 / 下一张"
        } ?: PLACEHOLDER_IDLE
        photo.contentDescription = if (showOriginal || rendered == null) "原图预览" else "胶片效果预览"
        photoInfo.text = original?.let {
            "预览 ${it.width} × ${it.height} · ${if (showOriginal || rendered == null) "原图" else "胶片效果"}"
        } ?: ""
        updateHistogramVisibility()
        // Keep normal strong references until no view or worker needs a bitmap. Android's GC
        // reclaims replaced/stale previews; explicit recycle could invalidate an in-flight draw.
    }

    private fun updateControls() {
        val locked = exporting || choosingDestination || importingPack
        // H1: while the photo is still decoding, `original` is only the quick
        // placeholder. Editing it would cache a blurred frame under the real
        // photo's key; the grain panel already returned early on `loading`.
        val editable = !locked && !loading
        importButton.isEnabled = processor != null && !locked
        filmButton.isEnabled = films.isNotEmpty() && editable
        filmButton.text = selectedFilm?.let {
            "${it.name} · ${it.category}${if (it.experimental) " · 实验" else ""}"
        } ?: "选择胶片"
        filmModuleButton.isEnabled=editable
        if (::grainModuleButton.isInitialized) grainModuleButton.isEnabled=editable
        postModuleButton.isEnabled=editable
        postPanel?.isEnabled=editable
        exportButton.isEnabled = precisePreviewReady && rendered != null && selectedFilm != null && !loading && !rendering && !locked
        intensitySlider.isEnabled = original != null && editable
        resetIntensityButton.isEnabled = original != null && editable && intensity != 100
        grainButton.isEnabled = processor != null && editable
        if (::editorRecipeButton.isInitialized) editorRecipeButton.isEnabled = processor != null && editable
        val grainText = if (!grainSettings.enabled) "颗粒 · 关闭" else
            "颗粒 ${grainSettings.intensity} · " + if (grainSettings.identifier.isEmpty()) "跟随胶片" else grainDisplayName(grainSettings.identifier)
        grainButton.text = grainText
        grainSummaryLabel?.text = if (!grainSettings.enabled) "当前未开启胶片颗粒 · 点击下方配置" else "当前：$grainText"
        updateFilmStrip()
        refreshLibraryUi()
        val busy = loading || rendering || exporting || importingPack
        if (!busy && librarySaveFailure != null) status.text = "图库保存失败：$librarySaveFailure。当前设置仍在内存中，请从图库重试。"
        editorStatusOverlay?.visibility =
            if (busy || status.text.isNotBlank() || sourceBadge?.visibility == View.VISIBLE) View.VISIBLE
            else View.GONE
        if(busy)window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        if(!busy && !locked && ::filmScroll.isInitialized) {
            // Resume viewport work after cancellation, failed render or export too.
            filmScroll.removeCallbacks(thumbnailRefresh);filmScroll.postDelayed(thumbnailRefresh,90)
        }
        progress.visibility = if (busy) View.VISIBLE else View.GONE
        progress.isIndeterminate = loading
        if(batchExporting) progress.progress = lastBatchPercent
        cancelButton.visibility = if (busy) View.VISIBLE else View.GONE
        cancelButton.isEnabled = busy && !(exporting && exportCancelled.get()) && !(importingPack && packCancelled.get())
    }

    override fun onSaveInstanceState(outState: Bundle) {
        // Synchronous flush: the process may die right after this, so the newest
        // editor state (and any queued import/removal) must be on disk before returning.
        persistActiveRecipeNow(markEdited = false)
        super.onSaveInstanceState(outState)
        outState.putString("uri", sourceUri?.toString())
        outState.putString("film", selectedFilm?.token ?: restoredFilmToken)
        outState.putInt("intensity", intensity)
        outState.putBoolean("inEditor", inEditor)
        outState.putString("activePhotoId", activePhotoId)
    }

    override fun onPause() {
        persistActiveRecipeNow(markEdited = false)
        photo.cancelComparison()
        super.onPause()
    }

    override fun onDestroy() {
        destroyed = true
        // Make sure no queued catalog write outlives the Activity (a lingering
        // write would land after the process is killed or after a teardown).
        flushLibrarySave()
        librarySaveExecutor.shutdown()
        histogramGeneration.incrementAndGet()
        imageGeneration.incrementAndGet()
        previewGeneration.incrementAndGet()
        exportCancelled.set(true)
        previewBarrier.incrementAndGet();pendingPreview=null
        packCancelled.set(true)
        exportSettingsDialog?.dismiss()
        libraryRecoveryDialog?.dismiss()
        batchResultDialog?.dismiss();importSourceDialog?.dismiss()
        recipeMenuDialog?.dismiss();copyMaskDialog?.dismiss();batchProgressDialog?.dismiss()
        postDialog?.dismiss()
        filmInfoDialog?.dismiss()
        filmDialog?.dismiss()
        grainDialog?.dismiss()
        if(::filmScroll.isInitialized)filmScroll.removeCallbacks(thumbnailRefresh)
        photo.setImageDrawable(null)
        original = null
        rendered = null
        thumbExecutor.shutdownNow()
        quickThumbExecutor.shutdownNow()
        histogramExecutor.shutdownNow()
        detailWorker.shutdownNow()
        // Lets queued cache writes finish; its thread ends with them.
        if (previewDiskCacheDelegate.isInitialized()) previewDiskCache.close()
        libraryThumbs.values.forEach { it.recycle() }
        libraryThumbs.clear()
        // Queued work observes destroyed/generation flags, then the same worker
        // closes resources. Do not race a close against an active preparation.
        worker.execute { previewBaseCache.close();grainStore?.close(); grainStore=null; processor?.close(); processor=null }
        worker.shutdown()
        super.onDestroy()
    }

    private fun formatSeconds(millis: Long) = String.format(java.util.Locale.ROOT, "%.1f", millis / 1000.0)

    private fun updateIntensityLabel() {
        if (!::intensityValue.isInitialized) return
        intensityValue.text = "强度 $intensity"
        intensityValue.contentDescription = "胶片强度 $intensity"
        if (::intensitySlider.isInitialized && intensitySlider.progress != intensity) {
            intensitySlider.progress = intensity
        }
        if (::resetIntensityButton.isInitialized) resetIntensityButton.isEnabled = original != null && !exporting && !choosingDestination && intensity != 100
    }

    private fun setIntensity(value: Int, render: Boolean) {
        if (exporting || choosingDestination) return
        intensity = value.coerceIn(0, 200)
        applyingIntensity = true
        updateIntensityLabel()
        if (::intensitySlider.isInitialized && intensitySlider.progress != intensity) intensitySlider.progress = intensity
        applyingIntensity = false
        persistActiveRecipe(true)
        if (render && original != null) renderPreview() else updateControls()
    }

    companion object {
        private const val REQUEST_PHOTO = 101
        private const val REQUEST_EXPORT = 102
        private const val REQUEST_GRAIN_PACK = 103
        private const val REQUEST_IMPORT_PHOTOS = 104
        private const val REQUEST_BATCH_DESTINATION = 105
        private const val REQUEST_MEDIA_LOCATION = 106
        /** Shown only when a tile takes long enough to be noticed: the first
         * zoom after an open may have to decode the full frame. */
        private const val DETAIL_STATUS = "正在读取 1:1 细节…"
        /** Memory held by library thumbnails at once; a 360 px cell is under 0.5 MB. */
        private const val LIBRARY_THUMB_BYTES = 64 shl 20
        /** Long edge of the embedded-JPEG placeholder shown while a RAW decodes.
         * Camera previews are typically ~1616 px; 1600 keeps the canvas sharp
         * on a 1080-wide screen and costs ~7 MB as ARGB_8888. */
        private const val EMBEDDED_PLACEHOLDER_MAX_EDGE = 1600
    }
}
