package hypnagogia.conflux.quest

import android.os.Process
import android.os.SystemClock
import android.system.Os
import android.system.OsConstants
import java.io.File

/**
 * Reads how much processor time this app and each of its threads have used.
 * Android gives an app this about itself and about no other app.
 *
 * A read opens a small file for every thread, so it is made on a thread of
 * its own and not on the one that carries the mouse to the PC.
 */
class ProcessorReader {

    /** How long one tick of the times in `/proc` is. */
    private val msPerTick = 1000.0 / Os.sysconf(OsConstants._SC_CLK_TCK).coerceAtLeast(1)

    fun read(): ProcessorSample {
        val pid = Process.myPid()
        val threads = HashMap<Int, ThreadTime>()
        for (entry in File("/proc/self/task").listFiles().orEmpty()) {
            val id = entry.name.toIntOrNull() ?: continue
            // A thread can end between the listing and the read.
            val line = try {
                File(entry, "stat").readText()
            } catch (e: Exception) {
                continue
            }
            val (name, ticks) = ProcessorWatch.parseStat(line) ?: continue
            threads[id] = ThreadTime(name, (ticks * msPerTick).toLong(), main = id == pid)
        }
        return ProcessorSample(
            atMs = SystemClock.elapsedRealtime(),
            appMs = Process.getElapsedCpuTime(),
            threads = threads,
            cores = Runtime.getRuntime().availableProcessors(),
        )
    }
}
