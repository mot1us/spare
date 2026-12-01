package io.github.mot1us.spare

import java.net.URLDecoder
import java.net.URLEncoder
import java.util.Locale

/**
 * A race weekend, golf tournament or tennis tournament stands in for the teams on its card (issue #9): one "team" named
 * for the event. As with [SportsFighters], the id carries the name, so a schedule saved on this TV reads the same after a
 * restart. Its aliases are the names a TV listing uses for the event ("Qatar Grand Prix", "ATP Finals").
 */
object SportsEvents {
    private const val MARK = ":event:"
    // Tennis tournaments are numbered by year ("339-2026").
    private val number = Regex("[0-9]{1,20}(-[0-9]{4})?")
    private val known = java.util.concurrent.ConcurrentHashMap<String, SportsTeam>()
    fun id(league: String, apiId: String, name: String): String? {
        val clean = name.trim().replace(Regex("\\s+"), " ").take(100)
        if (clean.isEmpty() || !apiId.matches(number) || !SportsLeagues.field(league)) return null
        return league.lowercase(Locale.ROOT) + MARK + apiId + ":" + URLEncoder.encode(clean, "UTF-8")
    }
    fun team(id: String): SportsTeam? {
        known[id]?.let { return it }
        val at = id.indexOf(MARK); if (at <= 0 || id.length > 500) return null
        val league = id.substring(0, at).uppercase(Locale.ROOT); if (!SportsLeagues.field(league)) return null
        val rest = id.substring(at + MARK.length); val apiId = rest.substringBefore(':')
        if (!apiId.matches(number)) return null
        val name = runCatching { URLDecoder.decode(rest.substringAfter(':', ""), "UTF-8") }.getOrNull()?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return SportsTeam(id, league, name, aliases(name), apiId).also { if (known.size < 2048) known[id] = it }
    }
    /** A tournament's days in US Eastern time, as ESPN dates them: "Dec 3 – 6", "Nov 30 – Dec 6". */
    fun days(from: Long, until: Long): String {
        val eastern = java.time.ZoneId.of("America/New_York")
        val first = java.time.Instant.ofEpochMilli(from).atZone(eastern).toLocalDate(); val last = java.time.Instant.ofEpochMilli(until - 1).atZone(eastern).toLocalDate()
        val month = java.time.format.DateTimeFormatter.ofPattern("MMM d", Locale.getDefault())
        return if (!last.isAfter(first)) month.format(first) else if (first.month == last.month) "${month.format(first)} – ${last.dayOfMonth}" else "${month.format(first)} – ${month.format(last)}"
    }
    /** A card's date: a tournament that runs for days gives its days; a race or game its start. */
    fun date(game: SportsGame): String = if (SportsLeagues.field(game.leagueId) && game.end - game.start > 30 * 3600000L) days(game.start, game.end) else GuideClock.sportsDate(game.start)
    /**
     * Names a listing would use. Sponsors lead many event names and listings drop them: "Qatar Airways Qatar Grand Prix" is
     * "Qatar Grand Prix", "Nitto ATP Finals" is "ATP Finals", "NASCAR Cup Series at Miami" is listed as "NASCAR Cup Series".
     * Nothing shorter than two words, so a bare "Open" or "Classic" never matches.
     */
    internal fun aliases(name: String): List<String> {
        val base = name.substringBefore(" presented by ").substringBefore(" Presented by ").trim()
        val result = linkedSetOf(name.trim(), base, base.removePrefix("The ").trim())
        Regex("(\\S+) Grand Prix\\b").find(base)?.let { result.add(it.value) }
        Regex("Grand Prix of \\S+( \\S+)?").find(base)?.let { result.add(it.value) }
        Regex("\\b(ATP|WTA) .+").find(base)?.let { result.add(it.value) }
        base.substringBefore(" at ", "").takeIf { it.isNotBlank() }?.let { result.add(it.trim()) }
        return result.filter { it.split(' ').size >= 2 && it.length >= 6 }.distinct()
    }
}
