package dev.cxo.filmpack.app

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import java.io.File

/**
 * Names the build that filled a decode cache.
 *
 * A cached base is only as good as the decoder that produced it. Keying the
 * cache directory on this makes every install start cold, so a build whose
 * decode differs never serves what the previous one wrote, and nothing has to
 * remember to bump a schema constant by hand.
 */
internal object DecoderGeneration {
    /** Version code and install time: reinstalling the same version (a debug
     *  build under development) must not keep serving the previous decode. */
    @Suppress("DEPRECATION")
    fun read(context: Context): String = try {
        val info = context.packageManager.getPackageInfo(context.packageName, 0)
        val code = if (Build.VERSION.SDK_INT >= 28) info.longVersionCode else info.versionCode.toLong()
        "$code-${info.lastUpdateTime}"
    } catch (unavailable: PackageManager.NameNotFoundException) {
        "unknown"
    }

    /** Deletes every sibling directory whose name starts with [prefix], except [current]. */
    fun retireOthers(parent: File, prefix: String, current: File) {
        parent.listFiles()?.forEach { stale ->
            if (stale != current && stale.isDirectory && stale.name.startsWith(prefix)) stale.deleteRecursively()
        }
    }
}
