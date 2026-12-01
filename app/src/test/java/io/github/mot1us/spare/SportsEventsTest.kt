package io.github.mot1us.spare

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.time.Instant

/** Races, golf and tennis (issue #9, part two): one card per race weekend or tournament. Synthetic ESPN-shaped data. */
class SportsEventsTest {
    private val now = System.currentTimeMillis()
    private val hour = 3600000L
    private val day = 24 * hour

    private fun status(state: String, completed: Boolean = false, period: Int = 0) =
        JSONObject().put("period", period).put("type", JSONObject().put("state", state).put("completed", completed))
    private fun driver(id: String, name: String, order: Int, score: String? = null, winner: Boolean = false) = JSONObject().put("id", id).put("order", order).put("winner", winner)
        .put("athlete", JSONObject().put("displayName", name).put("shortName", name.first() + ". " + name.substringAfterLast(' '))).apply { score?.let { put("score", it) } }
    private fun session(kind: String?, start: Long, state: String, field: List<JSONObject> = emptyList(), completed: Boolean = false, network: String = "Apple TV", period: Int = 0) =
        JSONObject().put("date", Instant.ofEpochMilli(start).toString()).put("status", status(state, completed, period))
            .put("broadcasts", JSONArray().put(JSONObject().put("names", JSONArray().put(network)))).put("competitors", JSONArray(field))
            .apply { kind?.let { put("type", JSONObject().put("abbreviation", it)) } }
    private fun event(id: String, name: String, start: Long, state: String, sessions: List<JSONObject>, end: Long? = null, completed: Boolean = false) =
        JSONObject().put("id", id).put("name", name).put("date", Instant.ofEpochMilli(start).toString()).put("status", status(state, completed))
            .put("competitions", JSONArray(sessions)).apply { end?.let { put("endDate", Instant.ofEpochMilli(it).toString()) } }
    private fun board(vararg events: JSONObject) = JSONObject().put("events", JSONArray(events.toList())).toString()

    @Test fun listingsFindAnEventUnderTheNameTheyUse() {
        assertTrue(SportsEvents.aliases("Qatar Airways Qatar Grand Prix").contains("Qatar Grand Prix"))
        assertTrue(SportsEvents.aliases("Nitto ATP Finals").contains("ATP Finals"))
        assertTrue(SportsEvents.aliases("Next Gen ATP Finals presented by PIF").contains("Next Gen ATP Finals"))
        assertTrue(SportsEvents.aliases("NASCAR Cup Series at Miami").contains("NASCAR Cup Series"))
        assertTrue(SportsEvents.aliases("The RSM Classic").contains("RSM Classic"))
        assertTrue(SportsEvents.aliases("Grand Prix of Monterey").contains("Grand Prix of Monterey"))
        assertTrue("No one-word alias matches unrelated listings", SportsEvents.aliases("Quito Open").all { it.contains(' ') })
    }

    @Test fun aRaceWeekendIsOneCardForItsRace() {
        val race = now + 2 * day
        val weekend = event("700", "Qatar Airways Qatar Grand Prix", race - 2 * day, "in", listOf(
            session("FP1", race - 2 * day, "post", completed = true), session("Qual", race - day, "pre"), session("Race", race, "pre")))
        val card = LiveSports.parse(board(weekend), "F1", now, onlyLive = false, includeCompleted = true).single()
        assertEquals("The card is the race, not Friday practice", race, card.start); assertEquals("pre", card.state)
        assertEquals(race + 4 * hour, card.end); assertEquals(listOf("Apple TV"), card.networks)
        val team = SportsCatalog.byId.getValue(card.teams.single())
        assertEquals("Qatar Airways Qatar Grand Prix", team.name); assertEquals("F1", team.league)
        // A schedule saved on this TV keeps the event and its end after a restart.
        val snapshot = LiveSportsSnapshot(listOf(card), now, setOf("F1"))
        assertEquals(snapshot, SportsSchedule.from(SportsSchedule.json(snapshot)))
        val game = SportsSchedule.games(snapshot, Guide.EMPTY, "league:F1", emptySet(), now, matchChannels = false).single()
        assertEquals("Qatar Airways Qatar Grand Prix", game.title); assertEquals("Formula 1", SportsLeagues.label(game))
        assertEquals(race + 4 * hour, game.end)

        val over = event("701", "NASCAR Cup Series at Miami", now - 6 * hour, "post", listOf(session(null, now - 6 * hour, "post",
            listOf(driver("2", "Tyler Reddick", 2), driver("1", "Ryan Blaney", 1, winner = true)), completed = true, network = "NBC")), completed = true)
        val final = LiveSports.parse(board(over), "NASCAR", now, onlyLive = false, includeCompleted = true).single()
        assertEquals("post", final.state); assertEquals("Final · R. Blaney won", final.status)
        val finalGame = SportsSchedule.games(LiveSportsSnapshot(listOf(final), now, setOf("NASCAR")), Guide.EMPTY, "league:NASCAR", emptySet(), now, matchChannels = false).single()
        assertEquals("Final · R. Blaney won", SportsCardContent.scoreboard(finalGame, hidden = false, startTime = "").message)
    }

    @Test fun aGolfTournamentRunsForDaysAndShowsItsLeaders() {
        val start = now - day - 3 * hour; val lastDay = start + 3 * day
        val live = event("800", "Hero World Challenge", start, "in", listOf(session(null, start, "in", listOf(
            driver("3", "Akshay Bhatia", 2, "-7"), driver("4", "Michael Brennan", 3, "-6"), driver("5", "Si Woo Kim", 1, "-8"), driver("6", "Somebody Else", 4, "-1")),
            network = "Golf Chnl", period = 2)), end = lastDay)
        val card = LiveSports.parse(board(live), "PGA", now).single()
        assertEquals("in", card.state); assertEquals("Round 2 · S. Kim -8 · A. Bhatia -7 · M. Brennan -6", card.status)
        assertEquals("The final day counts", lastDay + day, card.end)
        val game = SportsSchedule.games(LiveSportsSnapshot(listOf(card), now, setOf("PGA")), Guide.EMPTY, "live", emptySet(), now, matchChannels = false).single()
        assertTrue(game.live(now)); assertEquals(lastDay + day, game.end)
        assertEquals("Round 2 · S. Kim -8 · A. Bhatia -7 · M. Brennan -6", SportsCardContent.scoreboard(game, hidden = false, startTime = "").message)
        val next = event("801", "The RSM Classic", now + 3 * day, "pre", listOf(session(null, now + 3 * day, "pre")), end = now + 6 * day)
        val upcoming = LiveSports.parse(board(next), "LPGA", now, onlyLive = false).single()
        assertTrue("An upcoming tournament gives its dates, not a midnight start", upcoming.status.contains("–"))
        val upcomingGame = SportsSchedule.games(LiveSportsSnapshot(listOf(upcoming), now, setOf("LPGA")), Guide.EMPTY, "league:LPGA", emptySet(), now, matchChannels = false).single()
        assertEquals(upcoming.status, SportsCardContent.scoreboard(upcomingGame, hidden = false, startTime = "12:00 AM").message)
    }

    @Test fun aTennisTournamentSaysWhichMatchIsOn() {
        fun match(a: String, b: String, state: String) = JSONObject().put("date", Instant.ofEpochMilli(now).toString()).put("status", status(state))
            .put("competitors", JSONArray(listOf(driver("1", a, 1), driver("2", b, 2))))
        val tournament = event("339-2026", "Nitto ATP Finals", now - 2 * day, "in", emptyList(), end = now + 4 * day)
            .put("groupings", JSONArray().put(JSONObject().put("grouping", JSONObject().put("displayName", "Men's Doubles")).put("competitions", JSONArray().put(match("Doubles One", "Doubles Two", "in"))))
                .put(JSONObject().put("grouping", JSONObject().put("displayName", "Men's Singles")).put("competitions", JSONArray(listOf(match("Done Player", "Other Player", "post"), match("Jannik Sinner", "Carlos Alcaraz", "in"))))))
        val card = LiveSports.parse(board(tournament), "ATP", now).single()
        assertEquals("in", card.state); assertEquals("Now: J. Sinner vs C. Alcaraz", card.status)
        assertEquals(now + 4 * day, card.end)
    }

    @Test fun anEventsStreamsAreListingsThatNameIt() {
        val start = now - hour
        val card = LiveSports.parse(board(event("702", "Qatar Airways Qatar Grand Prix", start, "in", listOf(
            session("Race", start, "in", listOf(driver("1", "George Russell", 1)))))), "F1", now).single()
        assertEquals("Leader: G. Russell", card.status)
        val game = SportsSchedule.games(LiveSportsSnapshot(listOf(card), now, setOf("F1")), Guide.EMPTY, "live", emptySet(), now, matchChannels = false).single()
        val listed = Channel("listed", "UK: Sky Sports F1", "Sports", "https://example.test/1")
        val other = Channel("other", "UK: Sky Sports Main Event", "Sports", "https://example.test/2")
        val named = Channel("named", "EVENT 03: Formula 1 Qatar Grand Prix", "Events", "https://example.test/3")
        val guide = Guide(listOf(listed, other, named), mapOf(
            listed.id to listOf(Programme(listed.id, "Formula 1: Qatar Grand Prix - Race", start - 30 * 60000L, start + 3 * hour)),
            other.id to listOf(Programme(other.id, "Formula 1: Abu Dhabi Grand Prix Preview", start - 30 * 60000L, start + 3 * hour))))
        val matched = SportsSchedule.match(game, guide, emptySet(), now)
        assertEquals("Only the listing that names this race", listOf("listed"), matched.broadcasts.map { it.channel.id })
        assertEquals("An event channel named for the race", listOf("named"), matched.titleMatches.map { it.id })
    }

    @Test fun theGamesBarLabelsTeamsByTheirCodeNotTheirNumber() {
        assertEquals("SEA", SportsCatalog.byId.getValue("nfl:SEA").code)
        // College and soccer teams are ESPN numbers ("ncaam:2277" showed as "2277").
        SportsCatalog.teams.filter { it.league in setOf("NCAAM", "NCAAF", "EPL", "LALIGA") }.forEach { team ->
            assertFalse("${team.name}: ${team.code}", team.code.all(Char::isDigit)); assertTrue(team.code.length in 2..6)
        }
        assertEquals("ACU", SportsCatalog.byId.getValue("ncaaf:2000").code)
    }

    @Test fun racesAndTournamentsAreOffUntilChosenAndHaveNoTeamPages() {
        val field = SportsLeagues.all.filter { it.field }.map { it.id }
        assertEquals(listOf("F1", "INDY", "NASCAR", "PGA", "LPGA", "DPWT", "ATP", "WTA"), field)
        assertTrue(field.none { it in SportsLeagues.standard })
        assertTrue(SportsLeagues.all.filter { it.field }.all { it.more && it.events })
        assertTrue("No team chooser entries for races or tournaments", SportsCatalog.teams.none { SportsLeagues.field(it.league) })
        assertNull("An event id from a team league is not an event", SportsEvents.team("nfl:event:1:Somebody"))
    }
}
