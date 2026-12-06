package io.github.mot1us.spare

/** A bounded local report with structured numbers only; titles, URLs and account data never enter it. */
class PlaybackJournal {
    enum class Event {
        OPEN, FIRST_FRAME, BUFFERING, RECONNECT, FAILED, DROPPED_FRAMES, SAMPLE, LOAD_ERROR,
        DISCONTINUITY, LIVE_WINDOW_RECOVERY, FAILOVER, NO_STREAM_DATA, SOCKET_TIMEOUT, RANGE_IGNORED, STARTUP_TIMEOUT, VERSION_SWITCH
    }
    private val lines = ArrayDeque<String>()
    private var started = -1L
    @Synchronized fun record(event: Event, now: Long, bufferMs: Long, heapBytes: Long, maxHeapBytes: Long, streams: Int, dropped: Int = 0, code: Int? = null, liveOffsetMs: Long? = null, loading: Boolean? = null) {
        append(now, "${event.name.lowercase().replace('_', ' ')} · main buffer ${bufferMs.coerceAtLeast(0) / 1000}s · Java heap ${heapBytes / 1048576}/${maxHeapBytes / 1048576} MiB · $streams stream(s)" +
            (if (dropped > 0) " · $dropped dropped" else "") + (code?.let { " · code $it" } ?: "") +
            (liveOffsetMs?.takeIf { it >= 0 }?.let { " · live offset ${it / 1000}s" } ?: "") +
            (loading?.let { " · loading $it" } ?: ""))
    }
    @Synchronized fun performance(now: Long, report: String) = append(now, "performance · " + report.replace("\n", " | "))
    @Synchronized fun sports(now: Long, report: String) = append(now, report)
    private fun append(now: Long, value: String) {
        if (started < 0) started = now
        lines.addLast("+${(now - started).coerceAtLeast(0) / 1000}s · $value")
        while (lines.size > 64) lines.removeFirst()
    }
    @Synchronized fun report(version: String) = "Spare $version · Local playback history\nNo channel names, addresses or credentials. Memory is Java heap; hardware decoder/GPU memory is separate.\n\n" + if (lines.isEmpty()) "No playback events yet." else lines.joinToString("\n")
    @Synchronized fun clear() { lines.clear(); started = -1 }
}
