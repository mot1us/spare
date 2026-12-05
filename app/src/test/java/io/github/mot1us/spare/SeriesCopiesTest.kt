package io.github.mot1us.spare

import org.junit.Assert.assertEquals
import org.junit.Test

class SeriesCopiesTest {
    private fun series(id: Int, title: String, playlist: String = "one", year: String = "", category: String = "") =
        OnDemand("series:$id", title, category, kind = "series", year = year, playlistId = playlist)
    private fun ids(vararg items: OnDemand) = SeriesCopies.group(items.toList()).map { copies -> copies.map { "${it.playlistId}:${it.id.substringAfter(':')}" } }

    @Test fun theSameSeriesInTwoPlaylistsIsOneGroupInTheOrderFound() {
        assertEquals(listOf(listOf("one:1", "two:7", "two:8"), listOf("one:2")), ids(
            series(1, "Ninety Days: Café"), series(2, "Ninety Days"), series(7, "EN - Ninety Days - Cafe", "two"), series(8, "4K: Ninety Days: Cafe (2019)", "two", "2019")))
    }
    @Test fun remakesAndCountryVersionsStayApart() {
        assertEquals(listOf(listOf("one:1", "two:3"), listOf("one:2")), ids(series(1, "Fixture Force", year = "2018"), series(2, "Fixture Force (2004)"), series(3, "Fixture Force (2018)", "two")))
        assertEquals(listOf(listOf("one:1"), listOf("two:2")), ids(series(1, "US| Fixture Island"), series(2, "[UK] Fixture Island", "two")))
        assertEquals("A season's year is one off in some catalogs", listOf(listOf("one:1", "two:2")), ids(series(1, "Fixture Island", year = "2018"), series(2, "Fixture Island", "two", "2019")))
    }
    @Test fun moviesAndEpisodesAreLeftAlone() {
        val movie = OnDemand("movie:1", "Fixture Force", "", playlistId = "one")
        assertEquals(listOf(listOf(movie), listOf(movie.copy(id = "movie:2"))), SeriesCopies.group(listOf(movie, movie.copy(id = "movie:2"))))
    }
    @Test fun anEpisodeIsListedOnlyByItsOwnSeriesInItsOwnPlaylist() {
        val found = SeriesCopies.keys(listOf(series(1, "Fixture Force"), series(9, "Fixture Force", "two"), OnDemand("movie:5", "Fixture Force", "")))
        fun episode(of: String, playlist: String) = OnDemand("episode:3", "Fixture Force - S01E01", "", kind = "episode", seriesId = of, playlistId = playlist)
        assertEquals(listOf(true, true, false, false, false), listOf(episode("series:1", "one"), episode("series:9", "two"), episode("series:1", "two"), episode("series:2", "one"), episode("", "one")).map { SeriesCopies.listed(it, found) })
        assertEquals(setOf("one" to "series:1", "two" to "series:9"), found)
    }
    @Test fun buttonsNameThePlaylistAndWhatTellsItsCopiesApart() {
        val copies = listOf(series(1, "Fixture Force"), series(2, "Fixture Force", "two", category = "Drama"), series(3, "Fixture Force", "two", category = "Reality"), series(4, "4K: Fixture Force", "two", category = "Drama"))
        assertEquals(listOf("one", "two · 1", "two · Reality", "two · 4K"), SeriesCopies.names(copies) { it.playlistId })
        assertEquals(listOf("two · Standard", "two · 4K"), SeriesCopies.names(listOf(copies[1], copies[3])) { it.playlistId })
    }
    @Test fun aServerEpisodeFindsTheSameSeasonAndEpisodeInAPlaylistList() {
        fun episode(id: Int, season: Int, number: Int, url: String = "https://fixture.invalid/$id.mkv") = OnDemand("episode:$id", "Episode $number", "Season $season", url, kind = "episode", season = season, episode = number)
        val entries = listOf(episode(1, 1, 1), episode(2, 1, 2), episode(3, 2, 1), episode(4, 2, 2, url = ""))
        assertEquals("episode:3", SeriesCopies.episodeAt(entries, 2, 1)?.id)
        assertEquals(null, SeriesCopies.episodeAt(entries, 2, 2)) // no address to play
        assertEquals(null, SeriesCopies.episodeAt(entries, 3, 1))
        assertEquals(null, SeriesCopies.episodeAt(entries, 0, 1)) // the server gave no numbers
    }
    @Test fun aPlaylistCopyOfAServerEpisodeFindsItsPlaceForNext() {
        fun server(season: Int, number: Int) = OnDemand("jf:e$season$number", "Episode $number", "Season $season", kind = "episode", seriesId = "jf:s1", season = season, episode = number)
        val list = listOf(server(1, 1), server(1, 2), server(2, 1))
        val isServer: (OnDemand) -> Boolean = { it.id.startsWith("jf:") }
        assertEquals(1, SeriesCopies.placeOf(list, server(1, 2), isServer))
        assertEquals(1, SeriesCopies.placeOf(list, OnDemand("episode:77", "Episode 2", "Season 1", kind = "episode", season = 1, episode = 2), isServer))
        assertEquals(-1, SeriesCopies.placeOf(list, OnDemand("episode:78", "Special", "", kind = "episode"), isServer))
        assertEquals(-1, SeriesCopies.placeOf(list, OnDemand("movie:1", "Film", "", season = 1, episode = 2), isServer))
    }
}
