package io.github.mot1us.spare

/** Independent schedules; zero means manual. Launch refresh never blocks the saved guide. */
data class RefreshPolicy(val playlistHours: Int = 0, val epgHours: Int = 0, val playlistOnLaunch: Boolean = false, val epgOnLaunch: Boolean = false) {
    fun playlistDue(last: Long, now: Long, launch: Boolean = false) = due(playlistHours, last, now) || launch && playlistOnLaunch
    fun epgDue(last: Long, now: Long, launch: Boolean = false) = due(epgHours, last, now) || launch && epgOnLaunch
    private fun due(hours: Int, last: Long, now: Long) = hours > 0 && (last <= 0 || now < last || now - last >= hours * 3600000L)
    companion object {
        /** Defaults for a playlist nobody has changed: the channel list once a day, the TV guide every 6 hours. */
        const val PLAYLIST_HOURS = 24; const val EPG_HOURS = 6
        val intervals = listOf(0, 1, 3, 6, 12, 24, 48)
        /** Only the extra guide link failed: the channels and the provider's own guide updated. */
        fun onlyGuideLink(error: String) = error.startsWith("Guide link") && "Playlist:" !in error && "EPG:" !in error
        fun label(hours: Int) = when (hours) { 0 -> "Only when you choose Update now"; 1 -> "Every hour"; 24 -> "Once a day"; 48 -> "Every 2 days"; else -> "Every $hours hours" }
    }
}
