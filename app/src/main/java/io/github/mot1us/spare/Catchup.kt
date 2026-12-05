package io.github.mot1us.spare

import java.net.URI
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import kotlin.math.ceil

/** Only advertised archive formats are used; live URLs are never guessed into archives. */
object Catchup {
    private const val DAY = 86400000L
    private val modes = setOf("xc", "default", "append", "shift")
    private val templates = setOf("default", "append")
    fun supported(channel: Channel) = channel.archiveMetadataKnown && channel.catchupDays > 0 && channel.catchupMode in modes &&
        (channel.catchupMode !in templates || channel.catchupTemplate.isNotBlank())
    /** Capabilities come from every playlist entry, independent of guide/category filters. */
    fun channels(guide: Guide) = guide.channels.filter { !it.media && supported(it) }.distinctBy { it.id }
    /**
     * What the playlist says about catch-up, for Settings › About Spare › Performance report: how many channels advertise
     * an archive, for how long, in which format and category. Every provider differs, so this shows what this one gives.
     */
    fun report(channels: List<Channel>): String {
        val live = channels.filter { !it.media }.distinctBy { it.id }
        if (live.isEmpty()) return ""
        val archived = live.filter(::supported)
        fun label(mode: String) = when (mode) { "xc" -> "Xtream"; "shift" -> "M3U timeshift"; "append" -> "M3U append"; "default" -> "M3U template"; else -> mode }
        return buildString {
            append("Catch-up from the playlist\n${archived.size} of ${live.size} live channels advertise an archive")
            if (archived.isNotEmpty()) {
                append("\n" + archived.groupingBy { it.catchupDays }.eachCount().toSortedMap().entries.joinToString(" · ") { "${it.key} ${if (it.key == 1) "day" else "days"}: ${it.value}" })
                append("\nFormat: " + archived.groupingBy { it.catchupMode }.eachCount().entries.sortedByDescending { it.value }.joinToString(" · ") { "${label(it.key)} ${it.value}" })
                val groups = archived.groupingBy { it.group.ifBlank { "No category" } }.eachCount().entries.sortedByDescending { it.value }
                append("\nBy category: " + groups.take(20).joinToString(" · ") { "${it.key} ${it.value}" } + if (groups.size > 20) " · ${groups.size - 20} more" else "")
            }
            live.count { !it.archiveMetadataKnown }.takeIf { it > 0 }?.let { append("\n$it channels come from a playlist saved before archive details were kept; refresh the playlist to read them.") }
            append("\nA channel counts when the provider marks an archive and gives its length in days; From start and replays use only these.")
        }
    }
    fun available(channel: Channel, programme: Programme, now: Long = System.currentTimeMillis()) = supported(channel) &&
        programme.start >= now - channel.catchupDays * DAY && programme.start > 0 && programme.end <= now && programme.end > programme.start && programme.end - programme.start <= DAY
    /** Where the provider's archive for [start] begins: Xtream asks by the minute, so it starts on the whole minute. */
    fun begins(channel: Channel, start: Long, later: Boolean = false): Long {
        if (channel.catchupMode != "xc") return start
        val minute = start - Math.floorMod(start, 60_000L)
        return if (later && minute < start) minute + 60_000L else minute
    }
    fun url(channel: Channel, programme: Programme, http: Boolean, now: Long = System.currentTimeMillis()): String? {
        if (!available(channel, programme, now)) return null
        val seconds = (programme.end - programme.start) / 1000
        val start = programme.start / 1000; val end = programme.end / 1000
        val value = when (channel.catchupMode) {
            "xc" -> {
                val uri = runCatching { URI(channel.url) }.getOrNull() ?: return null
                val parts = uri.rawPath.trimEnd('/').split('/'); val at = parts.indexOfLast { it == "live" }
                val user = if (at >= 0) at + 1 else parts.size - 3
                if (user < 1 || parts.size != user + 3 || parts[user].isBlank() || parts[user + 1].isBlank()) return null
                val id = parts.last().substringBefore('.').takeIf { it.matches(Regex("[0-9]{1,20}")) } ?: return null
                val base = "${uri.scheme}://${uri.rawAuthority}${parts.take(if (at >= 0) at else user).joinToString("/")}"
                val date = DateTimeFormatter.ofPattern("uuuu-MM-dd:HH-mm").withZone(ZoneOffset.UTC).format(Instant.ofEpochMilli(programme.start))
                "$base/timeshift/${parts[user]}/${parts[user + 1]}/${ceil(seconds / 60.0).toLong()}/$date/$id.ts"
            }
            "shift" -> channel.url + (if ('?' in channel.url) "&" else "?") + "utc=$start&lutc=${now / 1000}"
            else -> {
                var template = channel.catchupTemplate
                val values = mapOf("utc" to start, "start" to start, "utcend" to end, "end" to end, "duration" to seconds, "lutc" to now / 1000, "now" to now / 1000, "timestamp" to now / 1000)
                values.forEach { (key, value) -> template = template.replace("\${$key}", value.toString()).replace("{$key}", value.toString()) }
                val date = Instant.ofEpochMilli(programme.start).atZone(ZoneOffset.UTC)
                mapOf("Y" to date.year.toString(), "m" to "%02d".format(date.monthValue), "d" to "%02d".format(date.dayOfMonth), "H" to "%02d".format(date.hour), "M" to "%02d".format(date.minute), "S" to "%02d".format(date.second)).forEach { (key, value) -> template = template.replace("{$key}", value) }
                template = Regex("\\{duration:([0-9]+)}").replace(template) { m -> (m.groupValues[1].toLongOrNull()?.takeIf { it > 0 }?.let { seconds / it }?.toString() ?: "{unsupported}") }
                if (template.contains('{') || template.contains('}')) return null
                if (channel.catchupMode == "append") channel.url + template else template
            }
        }
        return value.takeIf { Network.allowed(it, http) }
    }
    fun load(source: Source, channel: Channel, timeoutMs: Int = 20000): List<Programme> {
        return load(source, channel, timeoutMs) { url, timeout -> Network.get(url, source.allowHttp, 4 * 1024 * 1024, timeout) }
    }
    /** Hold Left's list: the provider's listings [days] back, archived or not, and the starts of those it archives. */
    fun history(source: Source, channel: Channel, days: Int, timeoutMs: Int = 20000): Pair<List<Programme>, Set<Long>> =
        history(source, channel, days, timeoutMs) { url, timeout -> Network.get(url, source.allowHttp, 4 * 1024 * 1024, timeout) }
    internal fun history(source: Source, channel: Channel, days: Int, timeoutMs: Int, get: (String, Int) -> ByteArray): Pair<List<Programme>, Set<Long>> {
        val archived = HashSet<Long>()
        val entries = table(source, channel, timeoutMs, get) { text ->
            archived.clear(); XtreamEpg.parse(text, channel.guideId.ifBlank { channel.id }, pastDays = days, keepUnarchived = true, archived = archived)
        }
        return entries to archived.toSet()
    }
    internal fun load(source: Source, channel: Channel, timeoutMs: Int, get: (String, Int) -> ByteArray): List<Programme> =
        table(source, channel, timeoutMs, get) { text -> XtreamEpg.parse(text, channel.guideId.ifBlank { channel.id }, pastDays = channel.catchupDays) }
    private fun table(source: Source, channel: Channel, timeoutMs: Int, get: (String, Int) -> ByteArray, parse: (String) -> List<Programme>): List<Programme> {
        require(source.kind == "xtream" && channel.nativeId.matches(Regex("xc:[0-9]{1,20}")))
        val deadline = System.nanoTime() + timeoutMs * 1_000_000L
        fun request(action: String): List<Programme> {
            if (Thread.currentThread().isInterrupted) throw InterruptedException()
            val left = ((deadline - System.nanoTime()) / 1_000_000L).coerceAtMost(timeoutMs.toLong()).toInt()
            if (left <= 0) throw java.net.SocketTimeoutException("Archive lookup deadline exceeded")
            val url = Importers.endpoint(source, "player_api.php", action) + "&stream_id=${channel.nativeId.removePrefix("xc:")}"
            return parse(get(url, left).toString(Charsets.UTF_8))
        }
        val primary = runCatching { request("get_simple_data_table") }
        primary.getOrNull()?.takeIf { it.isNotEmpty() }?.let { return it }
        // Older Xtream panels use this misspelled action. Both share one deadline.
        return try { request("get_simple_date_table") } catch (failure: Exception) {
            if (Thread.currentThread().isInterrupted) throw failure
            primary.getOrNull() ?: throw failure
        }
    }
}
