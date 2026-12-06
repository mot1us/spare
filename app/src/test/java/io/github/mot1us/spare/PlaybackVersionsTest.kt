package io.github.mot1us.spare

import androidx.media3.common.PlaybackException
import org.junit.Assert.*
import org.junit.Test

class PlaybackVersionsTest {
    private val playlist = Source(id = "a", name = "Cinema", kind = "xtream", url = "https://playlist.example")
    private val media = Source(id = "b", name = "Library", kind = Jellyfin.KIND, url = "https://media.example")
    private val film = OnDemand("movie:1", "Sample (2011)", "Movies", "https://playlist.example/secret", playlistId = playlist.id)
    private val serverFilm = film.copy(id = "jf:movie", playlistId = media.id)
    private val high = Jellyfin.Version("hdr", "https://media.example/hdr", "4K", 0, "hevc", "HDR10", 2160)
    private val small = high.copy(id = "sd", url = "https://media.example/sd", label = "1080p", height = 1080)
    @Test fun preferProvenVersionsTemporarilyWithoutStoringLinksOrMixingOwners() {
        val history = VersionMemory()
        val first = film.copy(title = "Sample (2011) 4K")
        val other = film.copy(title = "Sample (2011) HD", playlistId = "other")
        val dolby = film.copy(id = "movie:3", title = "Sample (2011) 4K Dolby Vision")
        val copies = listOf(other, first, dolby)
        assertEquals(first, history.playlists(copies, false).first())
        history.record(VersionMemory.key(other, null), true)
        history.record(VersionMemory.key(dolby, null), true)
        val stored = history.bytes()
        assertFalse(stored.decodeToString().contains("secret"))
        val restored = VersionMemory().apply { restore(stored) }
        assertEquals(listOf(other, first, dolby), restored.playlists(copies, false))
        val key = VersionMemory.key(other, null)
        restored.record(key, false, 1_000)
        assertEquals(-1, restored.outcome(key, 1_001))
        assertEquals(0, restored.outcome(key, 1_000 + VersionMemory.FAILURE_MS))
        assertEquals(0, restored.outcome(VersionMemory.key(first, null)))
        restored.record(key, true, 100)
        assertEquals(0, restored.outcome(key, 100 + VersionMemory.SUCCESS_MS))
        assertEquals(0, restored.outcome(key, 90))
    }
    @Test fun preserveServerOrderForTiesAndOfferProvenPlaylistOverBrokenServer() {
        val history = VersionMemory()
        val versions = listOf(high, small)
        assertEquals(versions, history.server(media, serverFilm, versions))
        assertFalse(history.preferPlaylist(media, serverFilm, high, film, true))
        history.record(VersionMemory.key(media.id, serverFilm.id, high.id), false)
        assertEquals(small, history.server(media, serverFilm, versions).first())
        assertTrue(history.preferPlaylist(media, serverFilm, high, film, true))
        history.record(VersionMemory.key(film, null), true)
        assertTrue(history.preferPlaylist(media, serverFilm, small, film, true))
        assertFalse(history.preferPlaylist(media, serverFilm, small, film.copy(title = "Sample 4K DV"), false))
        val unsupported = small.copy(videoCodec = "av1")
        assertEquals(listOf(high), Jellyfin.playable(listOf(high, unsupported), { it == "video/hevc" }, true))
    }
    @Test fun versionLookupRejectsRemakesConflictingIdsAndAmbiguousEpisodes() {
        assertEquals(serverFilm, PlaybackCopy.match(film, listOf(serverFilm)))
        assertNull(PlaybackCopy.match(film, listOf(serverFilm.copy(title = "Sample (2020)"))))
        assertNull(PlaybackCopy.match(film.copy(externalId = "tt1234567"), listOf(serverFilm.copy(externalId = "tt7654321"))))
        val episode = film.copy(kind = "episode", season = 1, episode = 2)
        assertEquals(episode, PlaybackCopy.episode(episode, listOf(episode.copy(season = 2), episode)))
        assertNull(PlaybackCopy.episode(episode, listOf(episode, episode.copy(id = "other"))))
        assertNull(PlaybackCopy.episode(episode.copy(season = 0), listOf(episode)))
    }
    @Test fun onlyTheSameAccountCanReopenAndOnlyAUniqueChannelCanReplaceARenumberedOne() {
        val original = Channel("1", "The news", "Shows", "https://example.test/one")
        val next = original.copy(id = "9")
        val last = LastViewing.live(playlist, original)
        assertTrue(last.belongsTo(playlist.copy(name = "Renamed")))
        assertFalse(last.belongsTo(playlist.copy(password = "changed")))
        assertFalse(last.belongsTo(playlist.copy(enabled = false)))
        assertEquals(original, last.live(listOf(next, original)))
        assertEquals(next, last.live(listOf(next)))
        assertNull(last.live(listOf(next, next.copy(id = "10"))))
        assertNull(last.live(listOf(next.copy(media = true))))
    }
    @Test fun explainDeliveryConnectionAndDecoderEvidenceWithoutGuessing() {
        assertEquals(PlaybackInsight.SLOW, PlaybackInsight.stall(200, 15_000, 100, 2.0, 5.0, 0))
        assertEquals(PlaybackInsight.NO_DATA, PlaybackInsight.stall(200, 15_000, 6000, 0.0, 5.0, 0))
        assertEquals(PlaybackInsight.WAITING, PlaybackInsight.stall(200, 500, 100, 0.0, 0.0, 0))
        assertEquals(PlaybackInsight.RENDER, PlaybackInsight.stall(10_000, 15_000, 6000, 0.0, 5.0, 12))
        assertEquals(PlaybackInsight.DECODER, PlaybackInsight.failure(PlaybackException.ERROR_CODE_DECODING_FAILED, null, false, false))
        assertEquals(PlaybackInsight.TIMEOUT, PlaybackInsight.failure(0, null, false, true))
        assertEquals(PlaybackInsight.RANGE, PlaybackInsight.failure(0, null, true, false))
        assertTrue(PlaybackInsight.failure(0, 403, false, false)!!.contains("403"))
        assertNull(PlaybackInsight.failure(0, null, false, false))
    }
}
