package dev.cxo.filmpack.app

import android.content.Context
import android.net.Uri
import android.content.res.AssetManager
import dev.cxo.filmpack.core.NativeGrain8Resources
import java.io.Closeable
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.CancellationException

/** Worker-owned, bounded and atomic import of the supported external pack.
 * A failed/cancelled replacement never changes the installed pack or loader.
 * Only the original verified v1 bytes are admitted, including every source.
 * The caller must use this store from its worker; opening the bundled 130 MB
 * asset is deliberately synchronous so it cannot accidentally run on UI. */
class GrainPackStore(context: Context) : Closeable {
    private val context = context.applicationContext
    private val directory = File(this.context.filesDir,"grain").apply { mkdirs() }
    private val installed = File(directory,"native-grain8-v1.cxograinpack")
    /** Fixed names, not createTempFile: a process killed mid-copy leaves one
     * behind, and the next attempt overwrites it instead of writing another
     * 130 MB beside it until the device runs out of space. */
    private val importPart = File(directory,"import.part")
    private val bundledPart = File(directory,"bundled.part")
    /** P14: records (length, mtime, verified hash) of the installed pack so a
     * cold process start does not re-hash the 130 MB pack before it can show a
     * preview. See [isStampFresh]. Kept beside (not inside) `grain/`: the
     * existing store contract expects that directory to hold only the pack. */
    private val stampFile = File(this.context.filesDir,"grain-verified.stamp")
    private var resources: NativeGrain8Resources? = null
    private var loader: PhotoGrainLoader? = null
    /** P14: serialises the heavy install/import I/O (130 MB copy, SHA-256,
     * LUT build) separately from the store monitor, which now only guards the
     * loader/resources reference swap and is held for microseconds. */
    private val ioLock = Any()

    init {
        // Earlier versions used unique temp names, so a kill mid-copy could
        // leave several of those behind for good.
        directory.listFiles { file, _ -> file.name.endsWith(".part") }?.forEach {
            if (it != importPart && it != bundledPart) it.delete()
        }
    }

    // install, import, close and prepare all take the store's monitor: prepare
    // is called from the render worker and the detail worker, and an import or
    // a close must not swap the loader out from under either of them.
    // P14: the store monitor only guards the loader/resources swap, so an
    // import's 130 MB copy/verify/build no longer blocks prepare() (called
    // from the render worker and the detail worker). Heavy install I/O is
    // serialised by ioLock; prepare() reads the loader reference under the
    // store monitor and then runs under PhotoGrainLoader's own monitor.
    @Synchronized
    private fun currentLoader(): PhotoGrainLoader? = loader

    fun openInstalled(): List<String> {
        synchronized(ioLock) { ensureInstalledLocked() }
        val active = synchronized(this) { requireNotNull(resources) }
        return active.catalog.definitions().map { it.identifier }
    }

    fun importPack(uri: Uri, progress: (Int) -> Unit, cancelled: () -> Boolean): List<String> {
        synchronized(ioLock) { return importPackLocked(uri, progress, cancelled) }
    }

    private fun importPackLocked(uri: Uri, progress: (Int) -> Unit, cancelled: () -> Boolean): List<String> {
        val temporary = importPart
        var candidate: NativeGrain8Resources? = null
        try {
            fun checkCancellation() {
                if (cancelled() || Thread.currentThread().isInterrupted) throw CancellationException("已取消资源包导入")
            }
            val digest = MessageDigest.getInstance("SHA-256")
            var total = 0L; var last = -1
            checkCancellation()
            requireNotNull(context.contentResolver.openInputStream(uri)) { "无法读取资源包" }.use { input ->
                FileOutputStream(temporary).use { output ->
                    val buffer = ByteArray(64*1024)
                    while (true) {
                        checkCancellation()
                        val count = input.read(buffer)
                        if (count == -1) break
                        total += count
                        require(total <= PACK_BYTES) { "不是支持的颗粒资源包或文件过大" }
                        digest.update(buffer,0,count); output.write(buffer,0,count)
                        val percent = (total*99/PACK_BYTES).toInt()
                        if (percent != last) { last=percent; progress(percent) }
                    }
                    output.fd.sync()
                }
            }
            require(total == PACK_BYTES && digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) } == PACK_SHA256) {
                "资源包不完整或版本不支持，请重新选择原始颗粒资源包"
            }
            checkCancellation()
            candidate = NativeGrain8Resources.open(temporary)
            // Build the LUT before committing so a preparation/allocation failure
            // cannot replace a working installation. Same-directory rename is atomic.
            val newLoader = PhotoGrainLoader.fromResources(candidate)
            val identifiers = candidate.catalog.definitions().map { it.identifier }
            checkCancellation()
            // This rename is the commit point. Cancellation is checked before
            // it; after it the successful installation is retained.
            check(temporary.renameTo(installed)) { "无法安装资源包，请检查存储空间" }
            writeVerifiedStamp(installed)
            val previousLoader: PhotoGrainLoader?
            val previousResources: NativeGrain8Resources?
            synchronized(this) {
                previousLoader = loader; previousResources = resources
                resources = candidate; loader = newLoader
            }
            candidate = null
            previousLoader?.clear(); previousResources?.close()
            progress(100)
            return identifiers
        } finally {
            candidate?.close(); temporary.delete()
        }
    }

    fun interactive(request: PhotoGrainRequest, width: Int, height: Int): PhotoGrainLayer {
        currentLoader()?.let { return it.interactive(request, width, height) }
        synchronized(ioLock) { ensureInstalledLocked() }
        return requireNotNull(currentLoader()).interactive(request, width, height)
    }

    fun prepare(request: PhotoGrainRequest, targetDisplayWidth: Int = 0,
                targetDisplayHeight: Int = 0): PhotoGrainLayer {
        currentLoader()?.let { return it.prepare(request, targetDisplayWidth, targetDisplayHeight) }
        synchronized(ioLock) { ensureInstalledLocked() }
        return requireNotNull(currentLoader()).prepare(request, targetDisplayWidth, targetDisplayHeight)
    }

    /** Caller holds [ioLock]. */
    private fun openResourcesLocked() {
        if (resources != null && loader != null) return
        require(installed.isFile) { "缺少内置颗粒资源包" }
        val opened = NativeGrain8Resources.open(installed)
        try {
            val newLoader = PhotoGrainLoader.fromResources(opened)
            synchronized(this) { loader = newLoader; resources = opened }
        } catch (failure: Throwable) { opened.close(); throw failure }
    }

    /** Reuse a verified installation, otherwise restore the canonical bundled
     * asset. Never remove the previous file before the verified atomic commit. */
    /** Caller holds [ioLock]. */
    private fun ensureInstalledLocked() {
        if (loader != null && resources != null) return
        if (installed.isFile) {
            val verified = try {
                requireVerified(installed)
                true
            } catch (_: IllegalArgumentException) {
                false // Wrong length/hash: recover from the shipped canonical bytes.
            } catch (_: IOException) {
                false // An unreadable installation may also be replaced atomically.
            }
            if (verified) {
                openResourcesLocked()
                return
            }
        }
        val temporary = bundledPart
        var candidate: NativeGrain8Resources? = null
        try {
            copyAndVerify(context.assets, BUNDLED_ASSET, temporary)
            candidate = NativeGrain8Resources.open(temporary)
            val newLoader = PhotoGrainLoader.fromResources(candidate)
            require(temporary.renameTo(installed)) { "无法安装内置颗粒资源包，请检查存储空间" }
            writeVerifiedStamp(installed)
            synchronized(this) { resources = candidate; loader = newLoader }
            candidate = null
        } finally {
            candidate?.close()
            temporary.delete()
        }
    }

    /** P14: hash the installed pack only when its (length, mtime) does not
     * match the stamp written after a verified install. The stamp lives in
     * app-private storage (one level above the pack, so the `grain/` directory
     * still holds only the pack): it detects truncation or an unintended
     * replacement without hashing 130 MB on every cold start, but it is not a
     * defence against code already running as this app. */
    private fun isStampFresh(file: File): Boolean = runCatching {
        val parts = stampFile.readText().trim().split(':')
        parts.size == 3 && parts[0].toLong() == file.length() &&
            parts[1].toLong() == file.lastModified() && parts[2] == PACK_SHA256
    }.getOrDefault(false)

    private fun writeVerifiedStamp(file: File) {
        runCatching { stampFile.writeText("${file.length()}:${file.lastModified()}:$PACK_SHA256") }
    }

    private fun requireVerified(file: File) {
        require(file.length() == PACK_BYTES) { "已安装颗粒资源包大小不正确" }
        if (isStampFresh(file)) return
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val count = input.read(buffer)
                if (count == -1) break
                digest.update(buffer, 0, count)
            }
        }
        require(digest.hexDigest() == PACK_SHA256) { "已安装颗粒资源包校验失败" }
        writeVerifiedStamp(file)
    }

    private fun copyAndVerify(assets: AssetManager, name: String, destination: File) {
        val digest = MessageDigest.getInstance("SHA-256")
        var total = 0L
        assets.open(name, AssetManager.ACCESS_STREAMING).use { input ->
            FileOutputStream(destination).use { output ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val count = input.read(buffer)
                    if (count == -1) break
                    total += count
                    require(total <= PACK_BYTES) { "内置颗粒资源包大小不正确" }
                    digest.update(buffer, 0, count)
                    output.write(buffer, 0, count)
                }
                output.fd.sync()
            }
        }
        require(total == PACK_BYTES && digest.hexDigest() == PACK_SHA256) {
            "内置颗粒资源包校验失败"
        }
    }

    override fun close() {
        val oldLoader: PhotoGrainLoader?
        val oldResources: NativeGrain8Resources?
        synchronized(this) { oldLoader = loader; oldResources = resources; loader = null; resources = null }
        oldLoader?.clear(); oldResources?.close()
    }

    companion object {
        const val BUNDLED_ASSET = "native-grain8-v1.cxograinpack"
        const val PACK_BYTES = 129_743_465L
        const val PACK_SHA256 = "4772ae8a5ba44192595b8f9b87c5fc8e7ad949cb14882046517cff0d0d14e21e"
    }
}

private fun MessageDigest.hexDigest(): String = digest().joinToString("") { "%02x".format(it.toInt() and 255) }
