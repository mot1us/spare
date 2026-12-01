package io.github.mot1us.spare

/**
 * [fights]: a fight promotion. Its cards are fight nights, with the main event's two fighters in place of teams and no score.
 * [more]: added in 0.61.0 (issue #9); off until turned on in Settings › Sports › Leagues, and not offered in first-run setup.
 * [field]: races, golf and tennis (0.62.0, issue #9). A card is a race weekend or tournament, named for it, with its leaders
 * in place of a score; see [SportsEvents].
 */
data class SportsLeague(val id: String, val name: String, val path: String, val groups: List<Int> = emptyList(), val fights: Boolean = false,
    val more: Boolean = false, val field: Boolean = false) {
    /** Cards for events rather than two teams: fight nights, races and tournaments. No team pages or followed teams. */
    val events get() = fights || field
    val soccer get() = path.startsWith("soccer/")
    val college get() = "college-" in path
    fun scoreboards(day: java.time.LocalDate? = null): List<String> {
        val query = day?.let { "dates=${it.format(java.time.format.DateTimeFormatter.BASIC_ISO_DATE)}&" }.orEmpty() + "limit=${if (college) 500 else 100}"
        val base = "https://site.api.espn.com/apis/site/v2/sports/$path/scoreboard?$query"
        return if (groups.isEmpty()) listOf(base) else groups.map { "$base&groups=$it" }
    }
}
object SportsLeagues {
    val all = listOf(SportsLeague("NFL", "NFL", "football/nfl"), SportsLeague("MLB", "MLB", "baseball/mlb"),
        SportsLeague("NBA", "NBA", "basketball/nba"), SportsLeague("NHL", "NHL", "hockey/nhl"),
        SportsLeague("EPL", "Premier League", "soccer/eng.1"), SportsLeague("MLS", "MLS", "soccer/usa.1"),
        SportsLeague("UCL", "Champions League", "soccer/uefa.champions"),
        SportsLeague("NCAAF", "NCAA Football", "football/college-football", listOf(80, 81)),
        SportsLeague("NCAAM", "NCAA Men's Basketball", "basketball/mens-college-basketball", listOf(50)),
        SportsLeague("NCAAW", "NCAA Women's Basketball", "basketball/womens-college-basketball", listOf(50)),
        SportsLeague("NCAABSB", "NCAA Baseball", "baseball/college-baseball"),
        SportsLeague("UFC", "UFC", "mma/ufc", fights = true), SportsLeague("PFL", "PFL", "mma/pfl", fights = true),
        // More leagues from the same public scoreboards (issue #9); scripts/sports_world_teams.py lists their teams.
        SportsLeague("LALIGA", "La Liga", "soccer/esp.1", more = true), SportsLeague("SERIEA", "Serie A", "soccer/ita.1", more = true),
        SportsLeague("BUND", "Bundesliga", "soccer/ger.1", more = true), SportsLeague("LIGUE1", "Ligue 1", "soccer/fra.1", more = true),
        SportsLeague("LIGAMX", "Liga MX", "soccer/mex.1", more = true), SportsLeague("UEL", "Europa League", "soccer/uefa.europa", more = true),
        SportsLeague("EFL", "EFL Championship", "soccer/eng.2", more = true), SportsLeague("NWSL", "NWSL", "soccer/usa.nwsl", more = true),
        SportsLeague("WNBA", "WNBA", "basketball/wnba", more = true), SportsLeague("PWHL", "PWHL", "hockey/pwhl", more = true),
        SportsLeague("CFL", "CFL", "football/cfl", more = true), SportsLeague("UFL", "UFL", "football/ufl", more = true),
        SportsLeague("AFL", "AFL", "australian-football/afl", more = true),
        // Races and tournaments from the same scoreboards (issue #9, part two).
        SportsLeague("F1", "Formula 1", "racing/f1", more = true, field = true), SportsLeague("INDY", "IndyCar", "racing/irl", more = true, field = true),
        SportsLeague("NASCAR", "NASCAR Cup", "racing/nascar-premier", more = true, field = true),
        SportsLeague("PGA", "PGA Tour", "golf/pga", more = true, field = true), SportsLeague("LPGA", "LPGA", "golf/lpga", more = true, field = true),
        SportsLeague("DPWT", "DP World Tour", "golf/eur", more = true, field = true),
        SportsLeague("ATP", "ATP Tennis", "tennis/atp", more = true, field = true), SportsLeague("WTA", "WTA Tennis", "tennis/wta", more = true, field = true))
    val byId = all.associateBy { it.id }
    /** Every league but the 0.61.0 additions: what a TV shows before anyone picks leagues. */
    val standard: Set<String> = all.filterNot { it.more }.mapTo(linkedSetOf()) { it.id }
    fun label(id: String) = byId[id]?.name ?: id
    /** Several leagues in the bar's order: "NFL + NBA". */
    fun names(ids: Set<String>) = all.filter { it.id in ids }.joinToString(" + ") { it.name }.ifEmpty { ids.joinToString(" + ") }
    fun fights(id: String) = byId[id]?.fights == true
    fun field(id: String) = byId[id]?.field == true
    fun events(id: String) = byId[id]?.events == true
    /** A card's league line: a fight night says its event ("UFC 324", "UFC Fight Night"), other games their league. */
    fun label(game: SportsGame) = game.event.takeIf { fights(game.leagueId) }?.substringBefore(':')?.trim()?.takeIf { it.isNotEmpty() }?.take(40) ?: label(game.leagueId)
}
