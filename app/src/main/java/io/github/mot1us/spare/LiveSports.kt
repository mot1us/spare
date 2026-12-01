package io.github.mot1us.spare

import org.json.JSONObject
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

data class LiveEvent(val id: String, val teams: Set<String>, val start: Long, val state: String = "in", val networks: List<String> = emptyList(), val scores: Map<String, String> = emptyMap(), val logos: Map<String, String> = emptyMap(), val status: String = "", val scoreboard: Boolean = true, val league: String = "", val records: Map<String, String> = emptyMap(), val situation: String = "", val possession: String = "",
    /** A fight night's name ("UFC 324: Gaethje vs. Pimblett"); empty for team games. */
    val event: String = "",
    /** When a race or tournament ends (golf and tennis run for days); 0 for games, which end about 8 hours after they start. */
    val end: Long = 0)
data class LiveSportsSnapshot(val events: List<LiveEvent>, val checked: Long, val leagues: Set<String>) {
    fun fresh(now: Long) = now - checked in 0..120000L
    /** A partial reply must not erase leagues whose requests are still pending. */
    fun mergeRefresh(update: LiveSportsSnapshot, complete: Boolean = false): LiveSportsSnapshot {
        if (update.events.isEmpty() && update.leagues.isEmpty()) return this
        fun league(event: LiveEvent) = event.league.ifBlank { event.teams.firstNotNullOfOrNull { SportsCatalog.byId[it]?.league }.orEmpty() }
        fun key(event: LiveEvent) = "${league(event)}:${event.id}"
        val incoming = update.events.associateBy(::key)
        val retained = events.filter { key(it) !in incoming && (!complete || league(it) !in update.leagues) }.map { event ->
            if (complete && event.state == "in") event.copy(state = "hold", status = "Saved score · checking live status", situation = "", possession = "") else event
        }
        return LiveSportsSnapshot((retained + update.events).takeLast(2048), maxOf(checked, update.checked), leagues + update.leagues)
    }
    fun confirm(games: List<SportsGame>, now: Long): List<SportsGame> {
        if (!fresh(now)) return emptyList()
        return games.filter { game ->
            game.leagueId in leagues && events.any { event ->
                event.state == "in" && event.teams == game.teams.map { it.id }.toSet() && kotlin.math.abs(game.start - event.start) < 12 * 3600000L
            }
        }
    }
    companion object { val EMPTY = LiveSportsSnapshot(emptyList(), 0, emptySet()) }
}

/** Public ESPN scoreboards provide event state, never stream URLs. No playlist data is sent. */
object LiveSports {
    fun load(now: Long = System.currentTimeMillis(), get: (String) -> String = { Network.get(it, limit = 2 * 1024 * 1024, timeoutMs = 4000).toString(Charsets.UTF_8) }): LiveSportsSnapshot {
        val date = Instant.ofEpochMilli(now).atZone(ZoneId.of("America/New_York")).toLocalDate()
        val events = mutableListOf<LiveEvent>(); val leagues = mutableSetOf<String>()
        listOf("NFL" to "football/nfl", "MLB" to "baseball/mlb").forEach { (league, path) ->
            if (Thread.currentThread().isInterrupted) return LiveSportsSnapshot.EMPTY
            // Single dates are supported by both scoreboards; ranges are rejected by some leagues.
            // Include yesterday for games still in progress after midnight Eastern.
            listOf(date, date.minusDays(1)).forEach { day ->
                if (Thread.currentThread().isInterrupted) return LiveSportsSnapshot.EMPTY
                runCatching { parse(get("https://site.api.espn.com/apis/site/v2/sports/$path/scoreboard?dates=${day.format(DateTimeFormatter.BASIC_ISO_DATE)}&limit=100"), league, now) }
                    .onSuccess { events.addAll(it); leagues.add(league) }
            }
        }
        return LiveSportsSnapshot(events.distinctBy { it.id }, now, leagues)
    }
    fun parse(text: String, league: String, now: Long, onlyLive: Boolean = true, includeCompleted: Boolean = false): List<LiveEvent> {
        require(league in SportsLeagues.byId)
        if (SportsLeagues.fights(league)) return fights(text, league, now, onlyLive, includeCompleted)
        if (SportsLeagues.field(league)) return fieldEvents(text, league, now, onlyLive, includeCompleted)
        val entries = JSONObject(text).getJSONArray("events"); require(entries.length() <= 500)
        val result = mutableListOf<LiveEvent>()
        for (index in 0 until entries.length()) {
            val event = entries.optJSONObject(index) ?: continue
            val competitions = event.optJSONArray("competitions") ?: continue
            for (match in 0 until minOf(competitions.length(), 8)) {
                val competition = competitions.optJSONObject(match) ?: continue
                val timing = competition.optJSONObject("status") ?: event.optJSONObject("status") ?: continue
                val status = timing.optJSONObject("type") ?: continue
                val state = status.optString("name")
                val live = status.optString("state") == "in" && !status.optBoolean("completed") && state in setOf("STATUS_IN_PROGRESS", "STATUS_HALFTIME", "STATUS_END_PERIOD", "STATUS_OVERTIME", "STATUS_INTERMISSION", "STATUS_FIRST_HALF", "STATUS_SECOND_HALF", "STATUS_EXTRA_TIME", "STATUS_SHOOTOUT")
                val upcoming = !onlyLive && status.optString("state") == "pre" && state == "STATUS_SCHEDULED" && !status.optBoolean("completed")
                if (!live && !upcoming && !includeCompleted) continue
                val date = competition.optString("date").ifBlank { event.optString("date") }
                val start = runCatching { java.time.OffsetDateTime.parse(date).toInstant().toEpochMilli() }.getOrNull() ?: continue
                // A malformed or stale schedule cannot turn a future/old listing into a live event.
                if (live && (start > now + 60000L || start < now - 18 * 3600000L)) continue
                if (upcoming && !includeCompleted && (start < now - 300000L || start > now + 370 * 86400000L)) continue
                if (kotlin.math.abs(start - now) > 370 * 86400000L) continue
                val competitors = competition.optJSONArray("competitors") ?: continue
                if (competitors.length() != 2) continue
                val teams = (0 until competitors.length()).mapNotNull { i ->
                    val team = competitors.optJSONObject(i)?.optJSONObject("team") ?: return@mapNotNull null
                    resolve(league, team.optString("abbreviation"), team.optString("displayName"), team.optString("id"))
                }.toSet()
                if (teams.size == 2) {
                    val networks = mutableListOf<String>()
                    competition.optJSONArray("broadcasts")?.let { array -> for (i in 0 until minOf(array.length(), 20)) {
                        val names = array.optJSONObject(i)?.optJSONArray("names") ?: continue
                        for (n in 0 until minOf(names.length(), 20)) networks.add(names.optString(n).take(80))
                    } }
                    competition.optJSONArray("geoBroadcasts")?.let { array -> for (i in 0 until minOf(array.length(), 20)) array.optJSONObject(i)?.optJSONObject("media")?.optString("shortName")?.takeIf { it.isNotBlank() }?.let { networks.add(it.take(80)) } }
                    val scores = linkedMapOf<String, String>(); val logos = linkedMapOf<String, String>(); val records = linkedMapOf<String, String>()
                    for (i in 0 until competitors.length()) {
                        val side = competitors.getJSONObject(i); val team = side.getJSONObject("team")
                        val id = resolve(league, team.optString("abbreviation"), team.optString("displayName"), team.optString("id")) ?: continue
                        val summaries = side.optJSONArray("records")
                        val overall = (0 until minOf(summaries?.length() ?: 0, 12)).mapNotNull { summaries?.optJSONObject(it) }
                            .firstOrNull { it.optString("type") == "total" || it.optString("name").equals("overall", true) }
                        overall?.optString("summary")?.takeIf { it.matches(Regex("[0-9]{1,3}-[0-9]{1,3}(-[0-9]{1,3})?")) }?.let { records[id] = it }
                        val score = side.optJSONObject("score")?.optString("displayValue") ?: side.optString("score")
                        if (score.matches(Regex("[0-9]{1,3}"))) scores[id] = score
                        val logo = team.optString("logo").ifBlank { team.optJSONArray("logos")?.optJSONObject(0)?.optString("href").orEmpty() }
                        if (logo.length <= 2048 && Network.allowed(logo, false)) logos[id] = if (runCatching { java.net.URI(logo).host }.getOrNull() == "a.espncdn.com") logo.replace("/500/scoreboard/", "/500/").replace("/500-dark/scoreboard/", "/500-dark/") else logo
                    }
                    val ball = competition.optJSONObject("situation").takeIf { live }
                    val possessionApi = ball?.optString("possession").orEmpty()
                    val possession = (0 until competitors.length()).firstNotNullOfOrNull { i ->
                        val team = competitors.optJSONObject(i)?.optJSONObject("team") ?: return@firstNotNullOfOrNull null
                        if (possessionApi.isBlank() || team.optString("id") != possessionApi) null
                        else resolve(league, team.optString("abbreviation"), team.optString("displayName"), possessionApi)
                    }.orEmpty()
                    result.add(LiveEvent(event.optString("id").take(80), teams, start, when { live -> "in"; status.optBoolean("completed") || status.optString("state") == "post" -> "post"; upcoming -> "pre"; else -> "hold" }, networks.distinct(), scores, logos, SportsSituation.status(timing, status, league), league = league, records = records, situation = SportsSituation.detail(ball, league), possession = possession))
                }
            }
        }
        return result.distinctBy { it.id }
    }
    /**
     * Fight nights: one event per card, named for its main event (the card's last bout), with those two fighters in place of
     * teams. Its start is the first bout's, so the card is live from the prelims on; there is no score.
     */
    internal fun fights(text: String, league: String, now: Long, onlyLive: Boolean, includeCompleted: Boolean): List<LiveEvent> {
        val entries = JSONObject(text).getJSONArray("events"); require(entries.length() <= 500)
        val result = mutableListOf<LiveEvent>()
        for (index in 0 until entries.length()) {
            val event = entries.optJSONObject(index) ?: continue
            val type = event.optJSONObject("status")?.optJSONObject("type") ?: continue
            val bouts = event.optJSONArray("competitions") ?: continue
            val cards = (0 until minOf(bouts.length(), 40)).mapNotNull { bouts.optJSONObject(it) }.filter { (it.optJSONArray("competitors")?.length() ?: 0) == 2 }
            val main = cards.lastOrNull() ?: continue
            val start = runCatching { java.time.OffsetDateTime.parse(event.optString("date")).toInstant().toEpochMilli() }.getOrNull() ?: continue
            val completed = type.optBoolean("completed") || type.optString("state") == "post"
            val live = type.optString("state") == "in" && !completed && start <= now + 60000L && start >= now - 18 * 3600000L
            val upcoming = !onlyLive && type.optString("state") == "pre" && !completed
            if (!live && !upcoming && !(includeCompleted && completed)) continue
            if (upcoming && !includeCompleted && start < now - 300000L) continue
            if (kotlin.math.abs(start - now) > 370 * 86400000L) continue
            val sides = main.getJSONArray("competitors")
            val fighters = (0 until 2).mapNotNull { i -> sides.optJSONObject(i)?.let { side -> side.optJSONObject("athlete")?.let { athlete ->
                SportsFighters.id(league, side.optString("id"), athlete.optString("displayName").ifBlank { athlete.optString("fullName") })?.let { id -> id to side } } } }
            if (fighters.size != 2 || fighters[0].first == fighters[1].first) continue
            val records = linkedMapOf<String, String>(); val flags = linkedMapOf<String, String>()
            fighters.forEach { (id, side) ->
                val summaries = side.optJSONArray("records")
                (0 until minOf(summaries?.length() ?: 0, 12)).mapNotNull { summaries?.optJSONObject(it) }
                    .firstOrNull { it.optString("type") == "total" || it.optString("name").equals("overall", true) }
                    ?.optString("summary")?.takeIf { it.matches(Regex("[0-9]{1,3}-[0-9]{1,3}(-[0-9]{1,3})?")) }?.let { records[id] = it }
                side.optJSONObject("athlete")?.optJSONObject("flag")?.optString("href")?.takeIf { it.length <= 2048 && Network.allowed(it, false) }?.let { flags[id] = it }
            }
            val networks = mutableListOf<String>()
            main.optJSONArray("broadcasts")?.let { array -> for (i in 0 until minOf(array.length(), 20)) {
                val names = array.optJSONObject(i)?.optJSONArray("names") ?: continue
                for (n in 0 until minOf(names.length(), 20)) networks.add(names.optString(n).take(80))
            } }
            fun name(side: JSONObject) = side.optJSONObject("athlete")?.let { it.optString("shortName").ifBlank { it.optString("displayName") } }.orEmpty().take(60)
            val status = when {
                live -> cards.firstOrNull { it.optJSONObject("status")?.optJSONObject("type")?.optString("state") == "in" }?.optJSONArray("competitors")
                    ?.let { now -> if (now.length() == 2) "Now: ${name(now.getJSONObject(0))} vs ${name(now.getJSONObject(1))}" else null } ?: "Fight night"
                completed -> fighters.firstOrNull { it.second.optBoolean("winner") }?.let { "Final · ${name(it.second)} won the main event" } ?: "Final"
                else -> runCatching { java.time.OffsetDateTime.parse(main.optString("date")).toInstant().toEpochMilli() }.getOrNull()
                    ?.takeIf { it > start }?.let { "Main card ${GuideClock.time(it)}" }.orEmpty()
            }
            result.add(LiveEvent(event.optString("id").take(80), fighters.map { it.first }.toSet(), start, if (live) "in" else if (completed) "post" else "pre",
                networks.filter { it.isNotBlank() }.distinct(), emptyMap(), flags, status, league = league, records = records, event = event.optString("name").take(120)))
        }
        return result.distinctBy { it.id }
    }
    /**
     * Races and tournaments: one card per race weekend or tournament, with its leaders as the status. A race weekend's card
     * is its race (the last session), not Friday practice. Golf and tennis run for days, so their cards carry an end time.
     */
    internal fun fieldEvents(text: String, league: String, now: Long, onlyLive: Boolean, includeCompleted: Boolean): List<LiveEvent> {
        val entries = JSONObject(text).getJSONArray("events"); require(entries.length() <= 500)
        val path = SportsLeagues.byId.getValue(league).path
        val golf = path.startsWith("golf/"); val tennis = path.startsWith("tennis/")
        fun time(value: String) = runCatching { java.time.OffsetDateTime.parse(value).toInstant().toEpochMilli() }.getOrNull()
        fun short(side: JSONObject) = side.optJSONObject("athlete")?.let { it.optString("shortName").ifBlank { it.optString("displayName") } }.orEmpty().trim().take(40)
        fun score(side: JSONObject) = (side.optJSONObject("score")?.optString("displayValue") ?: side.optString("score")).trim().takeIf { it.matches(Regex("[-+]?[0-9]{1,3}|E")) }
        fun days(from: Long, until: Long) = SportsEvents.days(from, until)
        val result = mutableListOf<LiveEvent>()
        for (index in 0 until entries.length()) {
            val event = entries.optJSONObject(index) ?: continue
            val name = event.optString("name").trim().take(100)
            val id = SportsEvents.id(league, event.optString("id"), name) ?: continue
            val sessions = event.optJSONArray("competitions")
            val competitions = (0 until minOf(sessions?.length() ?: 0, 12)).mapNotNull { sessions?.optJSONObject(it) }
            val main = competitions.lastOrNull { it.optJSONObject("type")?.optString("abbreviation") == "Race" } ?: competitions.lastOrNull()
            val start = time(main?.optString("date").orEmpty()) ?: time(event.optString("date")) ?: continue
            val listed = time(event.optString("endDate"))
            val end = when {
                path.startsWith("racing/") -> start + 4 * 3600000L
                // A golf event's end date is the start of its final day; a tennis event's is the end of it.
                golf && listed != null && listed >= start -> listed + 24 * 3600000L
                listed != null && listed > start -> listed
                else -> start + 24 * 3600000L
            }
            if (end - start > 21 * 86400000L) continue
            val type = (main?.optJSONObject("status") ?: event.optJSONObject("status"))?.optJSONObject("type") ?: event.optJSONObject("status")?.optJSONObject("type")
                // A tournament weeks away may have no status yet: it is upcoming.
                ?: JSONObject().put("state", "pre")
            val completed = type.optBoolean("completed") || type.optString("state") == "post"
            val live = type.optString("state") == "in" && !completed && start <= now + 60000L && now < end + 6 * 3600000L
            val upcoming = !onlyLive && !completed && type.optString("state") != "in"
            if (!live && !upcoming && !(includeCompleted && completed)) continue
            if (upcoming && !includeCompleted && end < now) continue
            if (kotlin.math.abs(start - now) > 370 * 86400000L) continue
            val sides = main?.optJSONArray("competitors")
            val field = (0 until minOf(sides?.length() ?: 0, 400)).mapNotNull { sides?.optJSONObject(it) }.sortedBy { it.optInt("order", Int.MAX_VALUE) }
            val winner = field.firstOrNull { it.optBoolean("winner") } ?: field.firstOrNull()
            val matches = if (!tennis) emptyList() else {
                val groupings = event.optJSONArray("groupings")
                (0 until minOf(groupings?.length() ?: 0, 8)).mapNotNull { groupings?.optJSONObject(it) }
                    .filter { it.optJSONObject("grouping")?.optString("displayName").orEmpty().contains("Singles") }
                    .flatMap { group -> val list = group.optJSONArray("competitions"); (0 until minOf(list?.length() ?: 0, 200)).mapNotNull { list?.optJSONObject(it) } }
            }
            val status = when {
                tennis && live -> matches.firstOrNull { it.optJSONObject("status")?.optJSONObject("type")?.optString("state") == "in" }?.optJSONArray("competitors")
                    ?.let { pair -> if (pair.length() == 2) "Now: ${short(pair.getJSONObject(0))} vs ${short(pair.getJSONObject(1))}" else null } ?: "Tournament on · ${days(start, end)}"
                tennis -> if (completed) "Final" else days(start, end)
                completed && winner != null && short(winner).isNotEmpty() -> "Final · ${short(winner)} won" + (if (golf) score(winner)?.let { " at $it" }.orEmpty() else "")
                completed -> "Final"
                live && golf -> listOf("Round ${(main?.optJSONObject("status") ?: event.optJSONObject("status"))?.optInt("period") ?: 0}".takeUnless { it == "Round 0" })
                    .plus(field.take(3).mapNotNull { side -> score(side)?.let { "${short(side)} $it" } }).filterNotNull().joinToString(" · ").ifBlank { "In progress" }
                live -> field.firstOrNull()?.let(::short)?.takeIf { it.isNotEmpty() }?.let { "Leader: $it" } ?: "Race on"
                golf -> days(start, end)
                else -> ""
            }
            val networks = mutableListOf<String>()
            (listOfNotNull(main) + matches.take(40)).forEach { competition -> competition.optJSONArray("broadcasts")?.let { array -> for (i in 0 until minOf(array.length(), 20)) {
                val names = array.optJSONObject(i)?.optJSONArray("names") ?: continue
                for (n in 0 until minOf(names.length(), 20)) names.optString(n).trim().takeIf { it.isNotEmpty() }?.let { networks.add(it.take(80)) }
            } } }
            result.add(LiveEvent(event.optString("id").take(80), setOf(id), start, if (live) "in" else if (completed) "post" else "pre", networks.distinct().take(12),
                status = status.take(120), league = league, event = name, end = end))
        }
        return result.distinctBy { it.id }
    }
    /** (competition, provider team id) → the first catalog team with it, as a scan of the catalog would find. */
    private val teamsByApiId: Map<Pair<String, String>, String> by lazy {
        HashMap<Pair<String, String>, String>().apply {
            SportsCatalog.teams.forEach { team -> if (team.apiId.isNotBlank()) team.competitions.forEach { putIfAbsent(it to team.apiId, team.id) } }
        }
    }
    /**
     * (competition, cleaned-up team name) → the first catalog team with it. Built once: comparing every unrecognized
     * competitor with every catalog team's cleaned-up name was most of a scoreboard load, and with ten leagues on an
     * onn 4K Pro the video behind Sports dropped frames for about 13 seconds while it ran.
     */
    private val teamsByName: Map<Pair<String, String>, String> by lazy {
        HashMap<Pair<String, String>, String>().apply {
            SportsCatalog.teams.forEach { team -> val key = SportsCatalog.normalize(team.name); team.competitions.forEach { putIfAbsent(it to key, team.id) } }
        }
    }
    internal fun resolve(league: String, code: String, name: String, apiId: String = ""): String? {
        if (apiId.isNotBlank()) teamsByApiId[league to apiId]?.let { return it }
        val aliases = when (league to code.uppercase(java.util.Locale.ROOT)) { "NFL" to "WSH", "NFL" to "WAS" -> "WSH"; "NFL" to "JAC" -> "JAX"; "MLB" to "OAK" -> "ATH"; else -> code.uppercase(java.util.Locale.ROOT) }
        return SportsCatalog.byId["${league.lowercase(java.util.Locale.ROOT)}:$aliases"]?.id ?: teamsByName[league to SportsCatalog.normalize(name)]
    }
}
