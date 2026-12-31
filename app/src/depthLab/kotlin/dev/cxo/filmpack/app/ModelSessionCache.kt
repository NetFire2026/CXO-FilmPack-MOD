package dev.cxo.filmpack.app

import android.content.ComponentCallbacks2
import android.content.Context
import android.content.res.Configuration
import android.util.Log
import java.io.Closeable
import java.util.concurrent.atomic.AtomicBoolean

/**
 * A reference-counted lease over a native/ORT inference session.
 *
 * Closing the lease is idempotent. The underlying session is closed only after
 * every concurrent user has released it and the entry has been evicted or cleared,
 * so a trim callback or a second export with a different key cannot close a
 * session that is still executing a tile.
 */
internal class ModelLease<T : Closeable>(
    val value: T,
    private val onRelease: () -> Unit,
) : Closeable {
    private val released = AtomicBoolean(false)

    override fun close() {
        if (!released.compareAndSet(false, true)) return
        onRelease()
    }
}

/**
 * Single-slot session cache with lease-based lifetime management.
 *
 * The cache holds at most one active entry (to bound GPU/ORT memory). Creating a
 * session for a different key retires the previous entry; retired entries stay
 * alive until their last lease is closed, then are closed immediately. This avoids
 * the previous race where `acquireModel` returned a session inside a lock but a
 * later `close()` / trim callback could destroy it while inference was in flight
 * (and concurrent callers could share mutable native inBuf/outBuf buffers).
 */
internal class ModelSessionCache<T : Closeable>(private val tag: String) {
    private class Entry<T : Closeable>(val value: T, var refs: Int = 1, var retired: Boolean = false)

    private val lock = Any()
    private val entries = HashMap<String, Entry<T>>()
    private var trimRegistered = false

    /** Returns a lease that must be closed by the caller (preferably in `finally`). */
    fun acquire(key: String, create: () -> T): ModelLease<T> {
        val created: Entry<T>
        synchronized(lock) {
            val existing = entries[key]
            if (existing != null && !existing.retired) {
                existing.refs += 1
                return ModelLease(existing.value) { release(key, existing) }
            }
            created = Entry(create())
            val it = entries.iterator()
            while (it.hasNext()) {
                val entry = it.next().value
                entry.retired = true
                if (entry.refs == 0) {
                    runCatching { entry.value.close() }
                    it.remove()
                }
            }
            entries[key] = created
            Log.i(tag, "SESSION_CACHE key=$key cached=1")
        }
        return ModelLease(created.value) { release(key, created) }
    }

    /** Retires all entries; live ones are closed when their last lease is released. */
    fun clear() {
        synchronized(lock) {
            val it = entries.iterator()
            while (it.hasNext()) {
                val entry = it.next().value
                entry.retired = true
                if (entry.refs == 0) {
                    runCatching { entry.value.close() }
                    it.remove()
                }
            }
        }
    }

    fun registerTrim(context: Context) {
        synchronized(lock) {
            if (trimRegistered) return
            trimRegistered = true
        }
        context.applicationContext.registerComponentCallbacks(object : ComponentCallbacks2 {
            override fun onConfigurationChanged(newConfig: Configuration) = Unit
            @Suppress("OverridingDeprecatedMember")
            override fun onLowMemory() = clear()
            override fun onTrimMemory(level: Int) {
                // TRIM_MEMORY_MODERATE = 60 (the constant itself is deprecated).
                if (level >= 60) clear()
            }
        })
    }

    private fun release(key: String, entry: Entry<T>) {
        synchronized(lock) {
            entry.refs -= 1
            if (entry.refs == 0 && entry.retired) {
                runCatching { entry.value.close() }
                entries.remove(key, entry)
            }
        }
    }
}
