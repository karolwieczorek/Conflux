package hypnagogia.conflux.node

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * The log of the node, a file on the phone that the user saves wherever they
 * like, for example to Google Drive. It does not go over the network, so it
 * also tells why nothing could connect.
 *
 * Every line is written at once: the last ones before a crash are those that
 * matter. A code, a key and what was typed never go here.
 *
 * Line format: time TAB tag TAB message
 */
object NodeLog {
    /** A full file becomes the older one, and that one is dropped. */
    private const val LIMIT_BYTES = 4L * 1024 * 1024

    private var file: File? = null
    private var out: FileOutputStream? = null
    private var written = 0L
    private val time = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.ROOT)

    @Synchronized
    fun open(target: File) {
        file = target
        written = target.length()
        out = FileOutputStream(target, true)
    }

    /** Does nothing before [open], as in the tests. */
    @Synchronized
    fun log(tag: String, message: String) {
        val stream = out ?: return
        val line = "${time.format(Date())}\t$tag\t${message.replace('\n', ' ')}\n".toByteArray(Charsets.UTF_8)
        try {
            stream.write(line)
            written += line.size
            if (written > LIMIT_BYTES) turnOver()
        } catch (_: IOException) {
            // A full disk is no reason to end the node.
        }
    }

    fun crash(thread: Thread, error: Throwable) {
        log("CRASH", "thread=\"${thread.name}\"")
        error.stackTraceToString().lineSequence().filter { it.isNotBlank() }.forEach { log("CRASH", it.trimEnd()) }
    }

    /** Writes the whole log, the older file first. */
    @Synchronized
    fun copyTo(target: OutputStream) {
        val current = file ?: return
        for (part in listOf(older(current), current)) {
            if (part.exists()) part.inputStream().use { it.copyTo(target) }
        }
    }

    private fun turnOver() {
        val current = file ?: return
        out?.close()
        older(current).delete()
        current.renameTo(older(current))
        out = FileOutputStream(current, true)
        written = 0
    }

    private fun older(current: File) = File(current.path + ".old")
}
