package hypnagogia.conflux.quest

/**
 * The processor time this app has used up to one moment, in all and for each
 * of its threads.
 *
 * This file is kept apart from Android, so that it can be tested on the PC.
 * [ProcessorReader] is what makes a sample.
 */
class ProcessorSample(
    val atMs: Long,
    /** Processor time of the whole app since it started, in milliseconds. */
    val appMs: Long,
    /** The same for each thread that is alive, by the number the system gives it. */
    val threads: Map<Int, ThreadTime>,
    /** How many cores the headset has. */
    val cores: Int,
)

/** [name] is what the system keeps of the name of a thread: its first fifteen characters. */
class ThreadTime(val name: String, val ms: Long, val main: Boolean = false)

/**
 * How much of the processor this app uses, and which of its threads use it,
 * as the mean of the last half minute.
 *
 * A share is in percent of one core, so an app that keeps two cores busy
 * uses 200%. The headset does not tell an app how busy the processor is as a
 * whole, so this is the part of this app and nothing more.
 *
 * Used from the main thread only.
 */
class ProcessorWatch {

    /** A group of threads and its share. */
    class Part(val name: String, val percent: Int)

    /** The share of the whole app, null until two samples are there. */
    var percent: Int? = null
        private set

    /** The shares of its threads, the largest first. */
    var parts: List<Part> = emptyList()
        private set

    private var cores = 0
    private val samples = ArrayDeque<ProcessorSample>()
    private var loggedAtMs: Long? = null

    /** Takes a sample and returns the line it is worth in the log, if any. [log] is what the settings say. */
    fun take(now: ProcessorSample, log: Boolean): String? {
        samples.addLast(now)
        while (samples.size > 2 && now.atMs - samples[1].atMs >= WINDOW_MS) samples.removeFirst()
        cores = now.cores

        val first = samples.first()
        val wallMs = now.atMs - first.atMs
        if (wallMs <= 0) return null
        percent = share(now.appMs - first.appMs, wallMs)

        val groups = HashMap<String, Long>()
        for ((id, thread) in now.threads) {
            // A thread the first sample does not have was started after it,
            // so all of its time falls into these seconds.
            val used = thread.ms - (first.threads[id]?.ms ?: 0)
            if (used <= 0) continue
            val group = groupOf(thread.name, thread.main)
            groups[group] = (groups[group] ?: 0L) + used
        }
        parts = groups.map { Part(it.key, share(it.value, wallMs)) }
            .sortedWith(compareByDescending<Part> { it.percent }.thenBy { it.name })

        val due = loggedAtMs?.let { now.atMs - it >= LOG_EVERY_MS } ?: true
        if (!log || !due) return null
        loggedAtMs = now.atMs
        val listed = parts.filter { it.percent > 0 }.take(LOGGED_PARTS).joinToString("; ") { "${it.name}=${it.percent}" }
        return "app_pct=$percent cores=$cores window_s=${wallMs / 1000} parts=\"$listed\""
    }

    private fun share(usedMs: Long, wallMs: Long): Int = Math.round(usedMs * 100f / wallMs)

    // --- The texts of the settings panel -----------------------------------

    fun percentText(): String = percent?.let { "$it%" } ?: "measuring"

    fun percentDetail(): String =
        "Of one core, as the mean of the last half minute." + if (cores > 0) " The headset has $cores cores." else ""

    /**
     * The largest shares, one to a line, and what is left of the whole as
     * the rest. Threads that ended in these seconds are part of the rest.
     */
    fun partsText(): String {
        val whole = percent ?: return ""
        val shown = parts.filter { it.percent > 0 }.take(SHOWN_PARTS)
        val rest = whole - shown.sumOf { it.percent }
        return (shown.map { "${it.name} · ${it.percent}%" } + listOfNotNull("Rest · $rest%".takeIf { rest > 0 }))
            .joinToString("\n")
    }

    companion object {
        const val WINDOW_MS = 30_000L
        const val LOG_EVERY_MS = 60_000L
        const val SHOWN_PARTS = 6
        const val LOGGED_PARTS = 16

        private val MONITOR = Regex("""^pc=(\d+) monitor=(\d+)""")
        private val OF_A_PC = Regex("""^pc=(\d+) (video|audio|input)""")
        private val NUMBER = Regex("""\d+""")

        /**
         * The group a thread belongs to. The links of the app name their
         * threads so that this can tell them apart. Any other thread goes by
         * the name the system has for it, with its numbers taken out, so
         * that the threads of one pool count as one.
         */
        fun groupOf(name: String, main: Boolean): String {
            if (main) return "Main thread"
            MONITOR.find(name)?.let { return "Picture of PC ${it.groupValues[1]}, monitor ${it.groupValues[2]}" }
            OF_A_PC.find(name)?.let {
                return when (it.groupValues[2]) {
                    "video" -> "Picture of PC ${it.groupValues[1]}"
                    "audio" -> "Sound"
                    else -> "Input and logs"
                }
            }
            return when {
                name.startsWith("AudioTrack") -> "Sound"
                name == "remote-log" || name == "close-link" || name.startsWith("pair pc=") -> "Input and logs"
                else -> name.replace(NUMBER, "#")
            }
        }

        /**
         * Reads one `stat` file of `/proc`: the name of the thread and the
         * ticks of processor time it has used, for the user and for the
         * system together. Null for a line that is not one.
         */
        fun parseStat(line: String): Pair<String, Long>? {
            // The name stands in brackets and may itself hold brackets and spaces.
            val open = line.indexOf('(')
            val close = line.lastIndexOf(')')
            if (open < 0 || close < open) return null
            val fields = line.substring(close + 1).trim().split(' ')
            // After the name come the state and ten more fields, then the two times.
            val user = fields.getOrNull(11)?.toLongOrNull() ?: return null
            val system = fields.getOrNull(12)?.toLongOrNull() ?: return null
            return line.substring(open + 1, close) to user + system
        }
    }
}
