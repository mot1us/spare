package io.github.mot1us.spare

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** The leagues added in 0.61.0 (issue #9): their teams resolve from scoreboard data, and they start switched off. */
class SportsMoreLeaguesTest {
    @Test fun newLeaguesAreOfferedButNotOnByDefault() {
        val more = SportsLeagues.all.filter { it.more && !it.field }.map { it.id }
        assertEquals(listOf("LALIGA", "SERIEA", "BUND", "LIGUE1", "LIGAMX", "UEL", "EFL", "NWSL", "WNBA", "PWHL", "CFL", "UFL", "AFL"), more)
        assertTrue(more.none { it in SportsLeagues.standard })
        assertTrue("NFL" in SportsLeagues.standard && "UFC" in SportsLeagues.standard)
        assertTrue(SportsLeagues.all.filter { it.more }.all { it.scoreboards().single().startsWith("https://site.api.espn.com/apis/site/v2/sports/${it.path}/scoreboard?") })
    }

    @Test fun scoreboardTeamsOfTheNewLeaguesResolveToOneTeamEach() {
        // A club in two competitions is one team, so following it covers both.
        assertEquals("soccer:86", LiveSports.resolve("LALIGA", "RMA", "Real Madrid", "86"))
        assertEquals("soccer:86", LiveSports.resolve("UCL", "RMA", "Real Madrid", "86"))
        assertEquals("wnba:LV", LiveSports.resolve("WNBA", "LV", "Las Vegas Aces", "17"))
        assertEquals("afl:GEEL", LiveSports.resolve("AFL", "GEEL", "Geelong Cats", "14"))
        assertNull("A team from another league is not guessed", LiveSports.resolve("WNBA", "XYZ", "Nowhere Club", "999999"))
        val ids = SportsCatalog.teams.map { it.id }
        assertEquals("Each team is listed once", ids.size, ids.toSet().size)
        SportsLeagues.all.filter { it.more && !it.field }.forEach { league ->
            assertTrue("${league.name} has its teams", SportsCatalog.teams.count { league.id in it.competitions } >= 8)
        }
    }

    @Test fun periodsReadAsTheirSportCountsThem() {
        fun status(league: String, period: Int) = SportsSituation.status(JSONObject().put("period", period).put("displayClock", "5:00"), JSONObject().put("state", "in"), league)
        assertEquals("Half 2 · 5:00", status("LALIGA", 2))
        assertEquals("Q3 · 5:00", status("WNBA", 3))
        assertEquals("Period 2 · 5:00", status("PWHL", 2))
        assertEquals("Q4 · 5:00", status("AFL", 4))
    }
}
