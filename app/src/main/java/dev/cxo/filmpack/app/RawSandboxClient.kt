package dev.cxo.filmpack.app

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.DeadObjectException
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.os.RemoteException
import android.util.Log
import java.io.File
import java.io.IOException
import java.util.concurrent.CancellationException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Binds the isolated `:rawsandbox` decode service and mirrors the in-process
 * NativeRawBridge API. Kept distinct from [NativeRawBridge] so the main process
 * never loads the decoder JNI on the sandbox path: only the isolated process
 * does, which is where a native crash is contained.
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

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder) {
            synchronized(this@RawSandboxClient) {
                binder = IRawSandbox.Stub.asInterface(service)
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
        if (!enabled) return false
        synchronized(this) { if (binder != null) return true }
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
                if (!ok) connectLatch = null
            }
        }
        // Wait on whichever latch is currently in flight (may be another call's).
        val active = synchronized(this) { connectLatch } ?: return false
        return try {
            active.await(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }.let { synchronized(this) { binder != null } }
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
        if (!connect()) throw SandboxUnavailable("RAW sandbox unavailable")
        var lastCrash: Throwable? = null
        // One retry after a service crash: rebind, then run the same decode.
        for (attempt in 0..1) {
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
            } finally {
                watcher.stop()
            }
        }
        throw IOException("RAW sandbox decode failed", lastCrash)
    }

    fun probeRaw(input: File, cancelled: () -> Boolean): Boolean {
        if (!connect()) throw SandboxUnavailable("RAW sandbox unavailable")
        val token = tokenSeq.getAndIncrement()
        val watcher = CancellationWatcher(token, cancelled)
        watcher.start()
        try {
            return ParcelFileDescriptor.open(input, ParcelFileDescriptor.MODE_READ_ONLY).use { pfd ->
                unwrap(currentBinder().probeRaw(pfd, token), cancelled)?.toBooleanStrictOrNull() ?: false
            }
        } finally { watcher.stop() }
    }

    fun probeDimensions(input: File, cancelled: () -> Boolean): Long {
        if (!connect()) throw SandboxUnavailable("RAW sandbox unavailable")
        val token = tokenSeq.getAndIncrement()
        val watcher = CancellationWatcher(token, cancelled)
        watcher.start()
        try {
            return ParcelFileDescriptor.open(input, ParcelFileDescriptor.MODE_READ_ONLY).use { pfd ->
                unwrap(currentBinder().probeDimensions(pfd, token), cancelled)?.toLongOrNull() ?: 0L
            }
        } finally { watcher.stop() }
    }

    fun decodeEmbeddedJpeg(input: File, cancelled: () -> Boolean): ByteArray {
        if (!connect()) throw SandboxUnavailable("RAW sandbox unavailable")
        val token = tokenSeq.getAndIncrement()
        val watcher = CancellationWatcher(token, cancelled)
        watcher.start()
        try {
            return ParcelFileDescriptor.open(input, ParcelFileDescriptor.MODE_READ_ONLY).use { pfd ->
                currentBinder().decodeEmbeddedJpeg(pfd, token).jpeg
                    ?: throw IOException("RAW sandbox returned no embedded JPEG")
            }
        } finally { watcher.stop() }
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
     * separate thread: poll the caller's flag and flip the remote token once. */
    private inner class CancellationWatcher(private val token: Int, private val cancelled: () -> Boolean) {
        private val sent = AtomicBoolean(false)
        private val thread = Thread({
            try {
                while (!sent.get()) {
                    if (cancelled()) {
                        try { currentBinder().cancel(token) } catch (_: Throwable) { }
                        sent.set(true)
                        break
                    }
                    Thread.sleep(25)
                }
            } catch (_: InterruptedException) { }
        }, "cxo-sandbox-cancel").apply { isDaemon = true }

        fun start() { thread.start() }

        fun stop() {
            sent.set(true)
            thread.interrupt()
        }
    }

    /** Signals the caller to use the in-process decoder; never thrown on a
     * service crash (those become IOException). */
    class SandboxUnavailable(message: String) : IOException(message)

    companion object {
        @Volatile
        private var INSTANCE: RawSandboxClient? = null

        fun get(context: Context): RawSandboxClient =
            INSTANCE ?: synchronized(this) {
                INSTANCE ?: RawSandboxClient(context.applicationContext).also { INSTANCE = it }
            }
    }
}
