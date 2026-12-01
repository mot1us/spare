package io.github.mot1us.spare

/**
 * What Live now, Sports' home page, adds after the live games: today's next games, then today's results, across every
 * chosen league. A few of each, so the page stays a page of top games: your teams first, then the professional leagues
 * before college, then the soonest start (or the latest result).
 */
object SportsHome {
    const val UPCOMING = 12
    const val RESULTS = 8
    /** A game that has not started is still "up next" for a while after its listed start (kickoffs run late). */
    private const val LATE_START_MS = 30 * 60000L

    private fun college(game: SportsGame) = SportsLeagues.byId[game.leagueId]?.college == true
    /**
     * The live games in Top games' order: your teams first, then the professional leagues before college (a college
     * basketball night lists dozens of games before the NBA and NHL tip off), each in the order they started.
     */
    fun live(games: List<SportsGame>, followed: Set<String>): List<SportsGame> =
        games.sortedWith(compareBy<SportsGame>({ game -> game.teams.none { it.id in followed } }, { college(it) }))

    fun after(today: List<SportsGame>, followed: Set<String>, now: Long): List<SportsGame> {
        fun mine(game: SportsGame) = game.teams.any { it.id in followed }
        val upcoming = today.filter { it.state == "pre" && it.start >= now - LATE_START_MS }
            .sortedWith(compareBy<SportsGame>({ !mine(it) }, { college(it) }, { it.start })).take(UPCOMING)
        val results = today.filter { it.state == "post" }
            .sortedWith(compareBy<SportsGame>({ !mine(it) }, { college(it) }, { -it.start })).take(RESULTS)
        return (upcoming + results).distinctBy { it.key }
    }
}
