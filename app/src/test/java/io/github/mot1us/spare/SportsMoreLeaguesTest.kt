package io.github.mot1us.spare

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** The leagues added in 0.61.0 (issue #9): their teams resolve from scoreboard data, and they start switched off. */
class SportsMoreLeaguesTest {
    @Test fun newLeaguesAreOfferedButNotOnByDefault() {
        val more = SportsLeagues.all.filter { it.more && !it.field }.map { it.id }
        assertEquals(listOf("LALIGA", "SERIEA", "BUND", "LIGUE1", "LIGAMX", "UEL", "EFL", "NWSL", "WNBA", "PWHL", "CFL", "UFL", "AFL",
            "SIXN", "PREMR", "TOP14", "URC", "CHAMPCUP", "SUPERR", "RCHAMP", "RWC", "NRL",
            "FACUP", "ERED", "PRIM", "SUPERLIG", "SAUDI", "BRASIL", "ARGLPF", "ALEAGUE", "NBL"), more)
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
            // The Rugby Championship has four nations, the Six Nations six; every other league has more.
            assertTrue("${league.name} has its teams", SportsCatalog.teams.count { league.id in it.competitions } >= 4)
        }
    }

    @Test fun rugbyNrlAndNblTeamsResolveWithoutTakingOtherTeamsNames() {
        // One national side across competitions: following Ireland covers the Six Nations and the World Cup.
        val ireland = SportsCatalog.teams.single { it.league == "Rugby" && it.name == "Ireland" }
        assertTrue(setOf("SIXN", "RWC").all { it in ireland.competitions })
        assertEquals(ireland.id, LiveSports.resolve("SIXN", "IRE", "Ireland", ireland.apiId))
        assertEquals(ireland.id, LiveSports.resolve("RWC", "IRE", "Ireland", ireland.apiId))
        val eels = SportsCatalog.teams.single { it.league == "NRL" && it.name == "Parramatta Eels" }
        assertEquals(eels.id, LiveSports.resolve("NRL", "PAR", "Eels", eels.apiId))
        val ids = SportsCatalog.teams.map { it.id }; assertEquals("Each team is listed once", ids.size, ids.toSet().size)
        // A new team never borrows a nickname or city another team already goes by.
        val sydney = SportsCatalog.teams.single { it.league == "NBL" && it.name == "Sydney Kings" }
        assertFalse(sydney.aliases.contains("Kings")); assertTrue(sydney.aliases.contains("Sydney Kings"))
        assertFalse(SportsCatalog.teams.single { it.name == "Brisbane Broncos" }.aliases.contains("Broncos"))
        assertFalse(SportsCatalog.teams.single { it.name == "Melbourne United" }.aliases.contains("United"))
        assertEquals("nba:SAC", LiveSports.resolve("NBA", "SAC", "Sacramento Kings", "23"))
    }

    @Test fun periodsReadAsTheirSportCountsThem() {
        fun status(league: String, period: Int) = SportsSituation.status(JSONObject().put("period", period).put("displayClock", "5:00"), JSONObject().put("state", "in"), league)
        assertEquals("Half 2 · 5:00", status("LALIGA", 2))
        assertEquals("Q3 · 5:00", status("WNBA", 3))
        assertEquals("Period 2 · 5:00", status("PWHL", 2))
        assertEquals("Q4 · 5:00", status("AFL", 4))
        assertEquals("Half 2 · 5:00", status("SIXN", 2)); assertEquals("Half 1 · 5:00", status("NRL", 1)); assertEquals("Q3 · 5:00", status("NBL", 3))
    }
}
