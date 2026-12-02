package io.github.mot1us.spare

/** Small immutable text model, built only for the cards actually on screen. */
internal data class SportsCardTeamLine(val name: String, val record: String?, val score: String?, val possession: Boolean, val leading: Boolean) {
    val label get() = name + record?.let { " ($it)" }.orEmpty()
}
internal data class SportsCardScoreboard(val message: String?, val values: List<String>)

internal object SportsCardContent {
    fun scoreboard(display: SportsGame, hidden: Boolean, startTime: String): SportsCardScoreboard {
        val message = when {
            hidden -> "Score hidden"
            display.status == SportsScoreDelay.WAITING -> "Score delayed"
            // A golf or tennis tournament's card gives its dates ("Dec 3 – 6"), not a midnight start time.
            display.state == "pre" -> display.status.takeIf { SportsLeagues.field(display.leagueId) && it.isNotBlank() } ?: startTime
            // A fight night has no score: its status says who is fighting now, or who won the main event.
            display.scores.isEmpty() && SportsLeagues.fights(display.leagueId) -> display.status.ifBlank { if (display.state == "post") "Final" else "Fight night" }
            // A race or tournament's status is its leaders ("Round 2 · S. Kim -8") or who won.
            display.scores.isEmpty() && SportsLeagues.field(display.leagueId) -> display.status.ifBlank { if (display.state == "post") "Final" else "In progress" }
            display.scores.isEmpty() -> "Score unavailable"
            else -> null
        }
        return SportsCardScoreboard(message, if (message != null) emptyList() else display.teams.map { display.scores[it.id] ?: "–" })
    }
    fun teams(display: SportsGame, hidden: Boolean): List<SportsCardTeamLine> {
        val showScore = !hidden && display.state != "pre"
        val scores = if (showScore) display.teams.map { display.scores[it.id]?.toIntOrNull() } else emptyList()
        val leader = scores.takeIf { it.size == 2 && it.all { value -> value != null } && it[0] != it[1] }?.maxOf { it!! }
        return display.teams.map { team ->
            val score = display.scores[team.id].takeIf { showScore }
            SportsCardTeamLine(team.name, display.records[team.id].takeUnless { hidden && display.state == "post" }, score,
                !hidden && display.state == "in" && display.possession == team.id,
                leader != null && score?.toIntOrNull() == leader)
        }
    }
    fun situation(display: SportsGame, hidden: Boolean): String =
        if (hidden || display.status == SportsScoreDelay.WAITING || display.state != "in") "" else display.situation
}
