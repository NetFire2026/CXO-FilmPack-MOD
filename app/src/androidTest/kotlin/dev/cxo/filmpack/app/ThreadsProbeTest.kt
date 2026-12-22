package dev.cxo.filmpack.app

import android.net.Uri
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.test.InstrumentationTestCase
import android.util.Log
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest

/**
 * A-3 probe: process-wide worker ceiling via `debug.cxo.threads`.
 * Opt-in through -e threadsProbe N -e threadsFixture name.
 * The property is applied before PhotoProcessor construction because
 * defaultExportWorkers() reads CxoThreads.cap() at construction time.
 * Every timing is reported through a cxoProbe status line.
 */
@Suppress("DEPRECATION")
class ThreadsProbeTest : InstrumentationTestCase() {
    private val context get() = instrumentation.targetContext

    private fun stage(name: String): File {
        val target = File(context.cacheDir, "threads-probe/$name")
        if (target.isFile && target.length() > 1_000_000) return target
        target.parentFile?.mkdirs()
        ParcelFileDescriptor.AutoCloseInputStream(instrumentation.uiAutomation.executeShellCommand(
            "cat /data/local/tmp/$name")).use { input -> target.outputStream().use { input.copyTo(it) } }
        assertTrue("stage $name", target.length() > 1_000_000)
        return target
    }

    private fun runShell(command: String): String {
        val stream = ParcelFileDescriptor.AutoCloseInputStream(
            instrumentation.uiAutomation.executeShellCommand(command))
        return ByteArrayOutputStream().use { out ->
            stream.use { input ->
                val buf = ByteArray(4096)
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    out.write(buf, 0, n)
                }
            }
            out.toString("UTF-8").trim()
        }
    }

    private fun setThreads(n: Int): String {
        runShell("setprop debug.cxo.threads $n")
        return runShell("getprop debug.cxo.threads")
    }

    fun testExportThreadsProbe() {
        val args = (instrumentation as android.test.InstrumentationTestRunner).arguments
        val probe = args.getString("threadsProbe") ?: return
        val name = args.getString("threadsFixture") ?: return
        require(name.matches(Regex("[A-Za-z0-9._-]+")))
        require(probe.matches(Regex("\\d+")))

        val readBack = setThreads(probe.toInt())
        val source = stage(name)
        val output = File(context.cacheDir, "threads-probe/export.jpg")
        val filmToken = "KodakPortra400"

        PhotoProcessor(context).use { engine ->
            val film = engine.films.single { it.token == filmToken }
            val result = engine.export(Uri.fromFile(source), film, Uri.fromFile(output), {}, { false })
            val elapsed = result.elapsedMillis
            output.delete()
            instrumentation.sendStatus(2, Bundle().apply {
                putString("cxoProbe", "threads=$probe readBack=$readBack fixture=$name " +
                        "width=${result.width} height=${result.height} elapsedMs=$elapsed " +
                        "resized=${result.resized}")
            })
        }
    }
}
