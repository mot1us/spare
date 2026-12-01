package io.github.mot1us.spare

import org.junit.Assert.*
import org.junit.Test

class SportsHomeTest {
    private val now = 1800000000000L
    private val nfl = listOf(SportsCatalog.byId.getValue("nfl:SEA"), SportsCatalog.byId.getValue("nfl:SF"))
    private val nba = SportsCatalog.teams.filter { it.league == "NBA" }.take(2)
    private val college = SportsCatalog.teams.filter { SportsLeagues.byId[it.league]?.college == true }.let { all -> all.filter { it.league == all.first().league }.take(2) }
    private fun game(id: String, teams: List<SportsTeam>, start: Long, state: String) = SportsGame(teams, start, start + 3 * 3600000, emptyList(), eventId = id, state = state, competition = teams.first().league)

    @Test fun nextGamesComeBeforeResultsWithYourTeamsAndTheProLeaguesFirst() {
        val games = listOf(
            game("final-early", nba, now - 5 * 3600000, "post"), game("final-late", nba, now - 3 * 3600000, "post"),
            game("college-soon", college, now + 600000, "pre"), game("nba-later", nba, now + 7200000, "pre"),
            game("mine-latest", nfl, now + 9 * 3600000, "pre"), game("late-start", nba, now - 10 * 60000, "pre"),
            game("long-overdue", nba, now - 2 * 3600000, "pre"), game("live", nba, now - 600000, "in"))
        val home = SportsHome.after(games, setOf("nfl:SEA"), now).map { it.eventId }
        assertEquals(listOf("mine-latest", "late-start", "nba-later", "college-soon", "final-late", "final-early"), home)
    }

    @Test fun aBusyDayIsCutToAFewOfEach() {
        val games = (1..40).map { game("pre-$it", nba, now + it * 60000L, "pre") } + (1..40).map { game("post-$it", nba, now - it * 600000L, "post") }
        val home = SportsHome.after(games, emptySet(), now)
        assertEquals(SportsHome.UPCOMING + SportsHome.RESULTS, home.size)
        assertEquals("pre-1", home.first().eventId); assertEquals("post-1", home[SportsHome.UPCOMING].eventId)
    }

    @Test fun liveGamesPutYourTeamsThenTheProLeaguesFirstInTheOrderTheyStarted() {
        // Already in start order, as Sports' own ordering hands them over.
        val games = listOf(game("college-early", college, now - 7200000, "in"), game("nba-early", nba, now - 3600000, "in"),
            game("college-late", college, now - 1200000, "in"), game("nfl-mine", nfl, now - 900000, "in"), game("nba-late", nba, now - 600000, "in"))
        assertEquals(listOf("nfl-mine", "nba-early", "nba-late", "college-early", "college-late"), SportsHome.live(games, setOf("nfl:SEA")).map { it.eventId })
        assertEquals(listOf("nba-early", "nfl-mine", "nba-late", "college-early", "college-late"), SportsHome.live(games, emptySet()).map { it.eventId })
    }
}
