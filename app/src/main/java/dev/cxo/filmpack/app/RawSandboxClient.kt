package dev.cxo.filmpack.app

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.DeadObjectException
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.os.RemoteException
import android.os.SystemClock
import android.util.Log
import java.io.File
import java.io.IOException
import java.util.concurrent.CancellationException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Binds the private `:rawsandbox` decode process and mirrors the in-process
 * NativeRawBridge API. Kept distinct from [NativeRawBridge] so the main process
 * never loads the decoder JNI on the sandbox path: only that process does,
 * which is where a native crash is contained. It is a private process under
 * the same UID, not an `isolatedProcess` (the decoders open real files in the
 * shared data directory; see RawSandboxService). One native path deliberately
 * stays in the main process: the JPEG source decoder (`NativeJpegSource`).
 * The embedded-JPEG extraction goes through here too (see [decodeEmbeddedJpeg]).
 *
 * Failure policy (per the a-process-isolation design):
 *  - Service not installed / bind timeout / `debug.cxo.sandbox=off` -> the
 *    caller falls back to the unchanged in-process NativeRawBridge path.
 *  - Service connected but dies mid-call (DeadObjectException) -> rebind and
 *    retry ONCE. We deliberately do NOT fall back in-process here: a decode
 *    that crashed the sandbox would crash the main process too.
 */
internal class RawSandboxClient private constructor(private val appContext: Context) {
    private var binder: IRawSandbox? = null
    private var connectLatch: CountDownLatch? = null
    private val tokenSeq = AtomicInteger(1)

    /** Why the last [connect] returned false: `disabled`, `bind-failed`,
     * `bind-timeout`, `bind-cooldown` or `interrupted`. Diagnostics only — the
     * fallback policy still treats every one of them as "use the in-process
     * decoder". */
    @Volatile private var lastUnavailableReason: String = "unknown"

    /** M7: after a bind times out the latch is dropped and a short cooldown
     * stops every later decode from paying another 1.5 s wait against a
     * service that is never going to connect (crash loop / ROM restriction).
     * A late onServiceConnected still clears it, so a slow first bind recovers. */
    @Volatile private var bindCooldownUntil: Long = 0L

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder) {
            synchronized(this@RawSandboxClient) {
                binder = IRawSandbox.Stub.asInterface(service)
                bindCooldownUntil = 0L
                connectLatch?.countDown()
            }
            Log.i("CXOSandbox", "connected")
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            // The process was killed (possibly by a decoder crash). Drop the
            // stub; the next call rebinds. The main process stays alive.
            synchronized(this@RawSandboxClient) {
                binder = null
            }
            Log.w("CXOSandbox", "service disconnected; will rebind on next decode")
        }
    }

    val enabled: Boolean
        get() = DebugFlags.flag("debug.cxo.sandbox", true)

    /** True when a binder handle is currently available. Never blocks. */
    fun isConnected(): Boolean = synchronized(this) { binder != null }

    /** Attempt to bind; returns true if a usable binder is present afterwards. */
    fun connect(timeoutMs: Long = 1500): Boolean {
        if (!enabled) {
            lastUnavailableReason = "disabled"
            return false
        }
        synchronized(this) { if (binder != null) return true }
        // M7: inside the cooldown a bind that just timed out is not retried on
        // every decode; the caller goes straight to the in-process decoder.
        if (SystemClock.elapsedRealtime() < bindCooldownUntil) {
            lastUnavailableReason = "bind-cooldown"
            return false
        }
        val latch = CountDownLatch(1)
        val intent = Intent(appContext, RawSandboxService::class.java)
        synchronized(this) {
            if (binder != null) return true
            if (connectLatch == null) {
                connectLatch = latch
                val ok = try {
                    appContext.bindService(intent, connection, Context.BIND_AUTO_CREATE)
                } catch (error: Throwable) {
                    Log.w("CXOSandbox", "bindService failed: ${error.message}")
                    false
                }
                if (!ok) {
                    connectLatch = null
                    lastUnavailableReason = "bind-failed"
                }
            }
        }
        // Wait on whichever latch is currently in flight (may be another call's).
        val active = synchronized(this) { connectLatch }
        if (active == null) {
            lastUnavailableReason = "bind-failed"
            return false
        }
        val awaited = try {
            active.await(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            lastUnavailableReason = "interrupted"
            return false
        }
        val ready = synchronized(this) { binder != null }
        if (!ready) {
            // await() returning false means the bind did not complete in time.
            // M7: drop the latch and cool down so the next decodes do not each
            // wait another full timeout. A late onServiceConnected still works
            // (it sets binder and clears the cooldown); the next connect then
            // returns true immediately.
            if (!awaited) {
                lastUnavailableReason = "bind-timeout"
                synchronized(this) {
                    if (binder == null) {
                        connectLatch = null
                        // Drop the pending bind too, so the retry after the
                        // cooldown starts from a clean ref count (a second
                        // bindService without an unbind would leak a binding).
                        try { appContext.unbindService(connection) } catch (_: Throwable) { }
                    }
                }
                bindCooldownUntil = SystemClock.elapsedRealtime() + BIND_COOLDOWN_MS
            }
        }
        return ready
    }

    /** Force a clean unbind (used by tests and on store close). */
    fun disconnect() {
        synchronized(this) {
            if (binder != null || connectLatch != null) {
                try { appContext.unbindService(connection) } catch (_: Throwable) { }
                binder = null
                connectLatch = null
            }
        }
    }

    /**
     * Decode into [output] from [input]. Returns metadata JSON, or null for a
     * decoder that declines the file (NOT_RAW). Throws IOException /
     * CancellationException with the same identity the in-process path uses.
     * [SandboxUnavailable] signals the caller to use the in-process fallback.
     */
    fun decode(mode: Int, input: File, output: File, cancelled: () -> Boolean): String? {
        if (!connect()) throw unavailable()
        var lastCrash: Throwable? = null
        // One retry after a service crash: rebind, then run the same decode.
        for (attempt in 0..1) {
            val token = tokenSeq.getAndIncrement()
            val watcher = CancellationWatcher(token, cancelled)
            watcher.start()
            try {
                val result = if (pathTransportEnabled) {
                    currentBinder().decodePath(mode, input.absolutePath, output.absolutePath, token)
                } else {
                    ParcelFileDescriptor.open(input, ParcelFileDescriptor.MODE_READ_ONLY).use { inPfd ->
                        ParcelFileDescriptor.open(output,
                            ParcelFileDescriptor.MODE_READ_WRITE or ParcelFileDescriptor.MODE_CREATE or
                                ParcelFileDescriptor.MODE_TRUNCATE).use { outPfd ->
                            currentBinder().decode(mode, inPfd, outPfd, token)
                        }
                    }
                }
                // The path transport refused the shared-cache paths (never
                // expected for the app's own cacheDir): fall back to the
                // stream-copy transport once instead of failing the decode.
                if (pathTransportEnabled && result.status == RawSandboxResult.STATUS_REJECTED) {
                    Log.w("CXOSandbox", "path transport rejected: ${result.metadata}; using PFD")
                    return decodePfd(mode, input, output, cancelled)
                }
                afterWatch(watcher)
                return unwrap(result, cancelled)
            } catch (crash: DeadObjectException) {
                lastCrash = crash
                Log.w("CXOSandbox", "service died mid-decode (attempt ${attempt + 1})")
                disconnect(); connect(1000)
                if (attempt == 1) throw IOException("RAW sandbox crashed twice", crash)
            } catch (remote: RemoteException) {
                lastCrash = remote
                disconnect(); connect(1000)
                if (attempt == 1) throw IOException("RAW sandbox transport failed", remote)
            } catch (security: SecurityException) {
                // A path the sandbox process cannot open (never expected for the
                // shared cache tree): fall back to the PFD transport once.
                Log.w("CXOSandbox", "path transport refused: ${security.message}; using PFD")
                return decodePfd(mode, input, output, cancelled)
            } finally {
                watcher.stop()
            }
        }
        throw IOException("RAW sandbox decode failed", lastCrash)
    }

    /** Original PFD transport: used when the path transport is disabled or a
     * path is refused. Streams the input and output through the sandbox's
     * private cache. */
    private fun decodePfd(mode: Int, input: File, output: File, cancelled: () -> Boolean): String? {
        val token = tokenSeq.getAndIncrement()
        val watcher = CancellationWatcher(token, cancelled)
        watcher.start()
        try {
            val result = ParcelFileDescriptor.open(input, ParcelFileDescriptor.MODE_READ_ONLY).use { inPfd ->
                ParcelFileDescriptor.open(output,
                    ParcelFileDescriptor.MODE_READ_WRITE or ParcelFileDescriptor.MODE_CREATE or
                        ParcelFileDescriptor.MODE_TRUNCATE).use { outPfd ->
                    currentBinder().decode(mode, inPfd, outPfd, token)
                }
            }
            afterWatch(watcher)
            return unwrap(result, cancelled)
        } finally { watcher.stop() }
    }

    /** Path transport is the default; `debug.cxo.sandbox=pfd` restores the
     * original stream-copy transport for A/B measurement. */
    internal val pathTransportEnabled: Boolean
        get() = DebugFlags.text("debug.cxo.sandbox")?.trim()?.lowercase() != "pfd"

    fun probeRaw(input: File, cancelled: () -> Boolean): Boolean {
        if (!connect()) throw unavailable()
        val token = tokenSeq.getAndIncrement()
        val watcher = CancellationWatcher(token, cancelled)
        watcher.start()
        try {
            if (pathTransportEnabled) {
                val result = currentBinder().probeRawPath(input.absolutePath, token)
                if (result.status != RawSandboxResult.STATUS_REJECTED)
                    return unwrap(result, cancelled)?.toBooleanStrictOrNull() ?: false
                Log.w("CXOSandbox", "probeRawPath rejected: ${result.metadata}; using PFD")
            }
            return ParcelFileDescriptor.open(input, ParcelFileDescriptor.MODE_READ_ONLY).use { pfd ->
                unwrap(currentBinder().probeRaw(pfd, token), cancelled)?.toBooleanStrictOrNull() ?: false
            }
        } finally { watcher.stop() }
    }

    fun probeDimensions(input: File, cancelled: () -> Boolean): Long {
        if (!connect()) throw unavailable()
        val token = tokenSeq.getAndIncrement()
        val watcher = CancellationWatcher(token, cancelled)
        watcher.start()
        try {
            if (pathTransportEnabled) {
                val result = currentBinder().probeDimensionsPath(input.absolutePath, token)
                if (result.status != RawSandboxResult.STATUS_REJECTED)
                    return unwrap(result, cancelled)?.toLongOrNull() ?: 0L
                Log.w("CXOSandbox", "probeDimensionsPath rejected: ${result.metadata}; using PFD")
            }
            return ParcelFileDescriptor.open(input, ParcelFileDescriptor.MODE_READ_ONLY).use { pfd ->
                unwrap(currentBinder().probeDimensions(pfd, token), cancelled)?.toLongOrNull() ?: 0L
            }
        } finally { watcher.stop() }
    }

    /**
     * Largest embedded JPEG of [input], extracted in the sandbox through the
     * path transport: the source is read in place and only the JPEG crosses
     * the process boundary, through a shared cache file (a multi-MB array
     * cannot ride a Binder transaction). A refused path is not retried over
     * the PFD transport: staging a whole RAW to fetch a few hundred KB of
     * thumbnail is the cost this route exists to avoid, so it surfaces as
     * [SandboxUnavailable] and the caller extracts in-process. `debug.cxo.sandbox=pfd`
     * selects that stream-copy transport explicitly, for A/B only. A service
     * crash is retried once and then reported as an IOException, never
     * downgraded to an in-process call (the same policy as [decode]).
     */
    fun decodeEmbeddedJpeg(input: File, cancelled: () -> Boolean): ByteArray {
        if (!connect()) throw unavailable()
        var lastCrash: Throwable? = null
        for (attempt in 0..1) {
            val token = tokenSeq.getAndIncrement()
            val watcher = CancellationWatcher(token, cancelled)
            watcher.start()
            // The temp lives under the app cache so the sandbox's sharedPath() accepts it.
            val out = File(appContext.cacheDir, "raw-sandbox-embedded-$token.jpg")
            try {
                val result = if (pathTransportEnabled) {
                    val path = currentBinder().decodeEmbeddedJpegPathToFile(input.absolutePath, out.absolutePath, token)
                    if (path.status == RawSandboxResult.STATUS_REJECTED) {
                        Log.w("CXOSandbox", "decodeEmbeddedJpegPathToFile rejected: ${path.metadata}")
                        throw unavailable("embedded path refused")
                    }
                    path
                } else {
                    ParcelFileDescriptor.open(input, ParcelFileDescriptor.MODE_READ_ONLY).use { pfd ->
                        currentBinder().decodeEmbeddedJpegToFile(pfd, out.absolutePath, token)
                    }
                }
                afterWatch(watcher)
                unwrap(result, cancelled)
                if (result.status == RawSandboxResult.STATUS_OK && out.isFile) return out.readBytes()
                throw IOException("RAW sandbox returned no embedded JPEG")
            } catch (crash: DeadObjectException) {
                lastCrash = crash
                Log.w("CXOSandbox", "service died mid-extract (attempt ${attempt + 1})")
                disconnect(); connect(1000)
                if (attempt == 1) throw IOException("RAW sandbox crashed twice", crash)
            } catch (remote: RemoteException) {
                lastCrash = remote
                disconnect(); connect(1000)
                if (attempt == 1) throw IOException("RAW sandbox transport failed", remote)
            } catch (security: SecurityException) {
                // A path this process cannot even hand over: not worth the copy
                // transport either, the caller's own decoder opens it directly.
                Log.w("CXOSandbox", "embedded path transport refused: ${security.message}")
                throw unavailable("embedded path refused")
            } finally {
                out.delete()
                watcher.stop()
            }
        }
        throw IOException("RAW sandbox embedded extraction failed", lastCrash)
    }

    /** Test hook: crash the sandbox process and confirm the main app survives. */
    fun crashForTest(): Boolean {
        if (!connect()) return false
        return try {
            currentBinder().crashForTest()
            true
        } catch (_: Throwable) {
            false
        }
    }

    private fun currentBinder(): IRawSandbox =
        synchronized(this) { binder } ?: throw DeadObjectException("RAW sandbox not connected")

    private fun unwrap(result: RawSandboxResult, cancelled: () -> Boolean): String? = when (result.status) {
        RawSandboxResult.STATUS_OK -> result.metadata
        RawSandboxResult.STATUS_NOT_RAW -> null
        RawSandboxResult.STATUS_CANCELLED -> throw CancellationException("RAW 沙箱解码已取消")
        RawSandboxResult.STATUS_REJECTED -> throw IOException(result.metadata ?: "RAW 解码被拒绝")
        RawSandboxResult.STATUS_ERROR -> throw IOException(result.metadata ?: "RAW 沙箱解码失败")
        else -> throw IOException("Unknown RAW sandbox status=${result.status}")
    }

    /** Binder calls are synchronous, so cancellation must be pumped from a
     * separate thread: poll the caller's flag and flip the remote token once.
     * M6: also treat the caller thread's interrupt as cancellation (the
     * in-process path checks it too via checkCancelled) and enforce a hard
     * deadline so a stuck native decode cannot hold a worker forever.
     * C-7: all watchers share one poller thread (25 ms tick over the active
     * set) instead of creating a thread per binder call. */
    private inner class CancellationWatcher(private val token: Int, private val cancelled: () -> Boolean) {
        private val sent = AtomicBoolean(false)
        private val caller: Thread = Thread.currentThread()
        private val deadline = SystemClock.elapsedRealtime() + DECODE_TIMEOUT_MS
        @Volatile var timedOut: Boolean = false
            private set
        @Volatile var callerInterrupted: Boolean = false
            private set

        fun start() { SandboxCancelPump.register(this) }

        fun stop() {
            sent.set(true)
            SandboxCancelPump.unregister(this)
        }

        /** One poll tick from the shared pump; returns true once the watcher is
         * finished and can be dropped from the active set. */
        fun poll(): Boolean {
            if (sent.get()) return true
            val interrupted = caller.isInterrupted
            val expired = SystemClock.elapsedRealtime() >= deadline
            if (!(cancelled() || interrupted || expired)) return false
            if (!cancelled()) {
                if (expired) timedOut = true
                else callerInterrupted = true
            }
            try { currentBinder().cancel(token) } catch (_: Throwable) { }
            sent.set(true)
            return true
        }
    }

    /** C-7: single daemon poller shared by every CancellationWatcher. It starts
     * on demand, ticks every 25 ms while watchers are registered, and parks
     * (waiting on the monitor) when the set drains, so an idle process keeps
     * no polling thread. */
    private object SandboxCancelPump {
        private val active = java.util.Collections.newSetFromMap(
            java.util.concurrent.ConcurrentHashMap<CancellationWatcher, Boolean>())
        private var thread: Thread? = null
        private val lock = Any()

        private fun ensureThread() {
            synchronized(lock) {
                if (thread != null) return
                val worker = Runnable {
                    while (true) {
                        try {
                            Thread.sleep(25)
                        } catch (_: InterruptedException) { }
                        val snapshot = active.toTypedArray()
                        if (snapshot.isEmpty()) {
                            synchronized(lock) {
                                if (active.isEmpty()) {
                                    thread = null
                                    return@Runnable
                                }
                            }
                            continue
                        }
                        for (watcher in snapshot) {
                            val done = try { watcher.poll() } catch (_: Throwable) { true }
                            if (done) active.remove(watcher)
                        }
                    }
                }
                thread = Thread(worker, "cxo-sandbox-cancel").apply { isDaemon = true }
                thread!!.start()
            }
        }

        fun register(watcher: CancellationWatcher) {
            active.add(watcher)
            ensureThread()
        }

        fun unregister(watcher: CancellationWatcher) {
            active.remove(watcher)
        }
    }

    /** Turns a watcher's timeout/interrupt outcome into the same exceptions the
     * in-process path would produce, so callers need no extra branches. */
    private fun afterWatch(watcher: CancellationWatcher) {
        if (watcher.callerInterrupted) throw CancellationException("RAW 沙箱解码已取消")
        if (watcher.timedOut) {
            Log.w("CXOSandbox", "decode timed out after ${DECODE_TIMEOUT_MS}ms; token cancelled")
            throw IOException("RAW 沙箱解码超时")
        }
    }

    /** Signals the caller to use the in-process decoder; never thrown on a
     * service crash (those become IOException). [reason] distinguishes a bind
     * timeout from a disabled service for diagnostics; the fallback policy is
     * deliberately the same for every reason. */
    private fun unavailable(detail: String = lastUnavailableReason): SandboxUnavailable =
        SandboxUnavailable("RAW sandbox unavailable ($detail)")

    class SandboxUnavailable(message: String) : IOException(message)

    companion object {
        /** M7: how long a timed-out bind is remembered before trying again. */
        private const val BIND_COOLDOWN_MS = 10_000L
        /** M6: a single binder decode that outlives this is treated as stuck;
         * the watcher cancels the remote token and [afterWatch] throws an
         * IOException("RAW 沙箱解码超时"). Callers only catch SandboxUnavailable
         * to fall back in-process, so a timeout does NOT fall back: the caller
         * fails fast instead of hanging the worker or risking the main process. */
        private const val DECODE_TIMEOUT_MS = 120_000L
        @Volatile
        private var INSTANCE: RawSandboxClient? = null

        fun get(context: Context): RawSandboxClient =
            INSTANCE ?: synchronized(this) {
                INSTANCE ?: RawSandboxClient(context.applicationContext).also { INSTANCE = it }
            }
    }
}
