package io.github.mot1us.spare

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class WatchlistCopyTest {
    private val film = OnDemand("jf:m1", "Sand Planet", "", year = "2021", externalId = "tt0000201", playlistId = "server")
    private val oldFilm = OnDemand("jf:m2", "Sand Planet", "", year = "1984", playlistId = "server")
    private val show = OnDemand("jf:s1", "Harbor Crew", "", kind = "series", year = "2013", playlistId = "server")

    @Test fun theServerIsAskedForTheNameAlone() {
        assertEquals("Sand Planet", WatchlistCopy.query(OnDemand("movie:1", "EN - 4K: Sand Planet (2021)", "")))
        assertEquals("Harbor Crew", WatchlistCopy.query(OnDemand("series:1", "[UK] Harbor Crew", "", kind = "series")))
    }
    @Test fun aSavedTitleMatchesByIdThenByNameAndYear() {
        val found = listOf(film, oldFilm, show)
        assertEquals(film, WatchlistCopy.match(OnDemand("movie:1", "Sand Planet: Part One", "", externalId = "tt0000201"), found))
        assertEquals(oldFilm, WatchlistCopy.match(OnDemand("movie:2", "4K: Sand Planet (1984)", ""), found))
        assertNull("Two films of that name: which one is unknown", WatchlistCopy.match(OnDemand("movie:3", "Sand Planet", ""), found))
        assertEquals(show, WatchlistCopy.match(OnDemand("series:1", "EN - Harbor Crew", "", kind = "series"), found))
        assertNull("A movie never matches a series", WatchlistCopy.match(OnDemand("movie:4", "Harbor Crew", ""), found))
    }
    @Test fun eachSavedTitleIsCopiedOnce() {
        val one = LibraryFavorites(listOf(LibraryFavorites.Entry(OnDemand("movie:1", "4K: Sand Planet (2021)", "")), LibraryFavorites.Entry(OnDemand("series:1", "Harbor Crew", "", kind = "series"))))
        val two = LibraryFavorites(listOf(LibraryFavorites.Entry(OnDemand("movie:9", "Sand Planet (2021)", "", playlistId = "two")), LibraryFavorites.Entry(OnDemand("movie:8", "Night Shift", "", externalId = "tmdb:4"))))
        assertEquals(listOf("movie:1", "series:1", "movie:8"), WatchlistCopy.titles(listOf(one, two)).map { it.id })
    }
}
