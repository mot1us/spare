package io.github.mot1us.spare

import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** A synthetic Jellyfin server answers through [Jellyfin.transport]; nothing leaves the test. */
class JellyfinTest {
    private val server = Source(id = "jf-test", name = "Test server", kind = Jellyfin.KIND, url = "https://media.example.test", username = "user1", password = "token-abc", allowHttp = false)
    private val requests = mutableListOf<Triple<String, String, Map<String, String>>>()
    private val bodies = mutableListOf<String?>()
    private var answers: (String, String) -> String = { _, _ -> "{}" }
    private val original = Jellyfin.transport

    @Before fun setUp() {
        Jellyfin.transport = { method, url, _, headers, body -> requests += Triple(method, url, headers); bodies += body; answers(method, url) }
    }
    @After fun tearDown() { Jellyfin.transport = original }

    @Test fun addressesGetASchemeAndLoseTheWebPath() {
        assertEquals("https://media.example.test", Jellyfin.address(" media.example.test/ "))
        assertEquals("http://box.local:8096", Jellyfin.address("http://box.local:8096/web/index.html"))
        assertEquals("https://media.example.test/jellyfin", Jellyfin.address("https://media.example.test/jellyfin/web"))
    }

    @Test fun quickConnectSignsInWithTheApprovedCodeAndKeepsOnlyUserAndToken() {
        answers = { _, url -> when {
            url.endsWith("/QuickConnect/Initiate") -> """{"Code":"123456","Secret":"s3cret"}"""
            url.contains("/QuickConnect/Connect?Secret=s3cret") -> """{"Authenticated":true}"""
            url.endsWith("/Users/AuthenticateWithQuickConnect") -> """{"AccessToken":"tok","User":{"Id":"abc-123","Name":"someone"}}"""
            else -> "{}"
        } }
        val code = Jellyfin.startQuickConnect(server.url, false)
        assertEquals("123456", code.code)
        assertTrue(Jellyfin.approved(server.url, false, code))
        val signed = Jellyfin.signIn(server.url, false, code, "Test server")
        assertEquals(Jellyfin.KIND, signed.kind); assertEquals("abc-123", signed.username); assertEquals("tok", signed.password)
        assertEquals("s3cret", JSONObject(bodies.last()!!).getString("Secret"))
        // Before sign-in no token is sent; the client header names Spare.
        assertFalse(requests.last().third.getValue("X-Emby-Authorization").contains("Token="))
        assertTrue(requests.last().third.getValue("X-Emby-Authorization").startsWith("MediaBrowser Client=\"Spare\""))
    }

    @Test fun librariesSkipMusicAndLiveTv() {
        answers = { _, _ -> """{"Items":[{"Id":"m1","Name":"Movies","CollectionType":"movies"},{"Id":"t1","Name":"Shows","CollectionType":"tvshows"},
            {"Id":"l1","Name":"Live","CollectionType":"livetv"},{"Id":"mu","Name":"Music","CollectionType":"music"},{"Id":"bad id!","Name":"Broken"}]}""" }
        assertEquals(listOf("Movies", "Shows"), Jellyfin.libraries(server).map { it.name })
        assertTrue(requests.single().second.startsWith("https://media.example.test/Users/user1/Views"))
        assertTrue(requests.single().third.getValue("X-Emby-Authorization").endsWith("Token=\"token-abc\""))
    }

    @Test fun itemsBecomeLibraryTitlesWithResumePointsAndIds() {
        answers = { _, _ -> """{"TotalRecordCount":2,"Items":[
            {"Id":"mov1","Type":"Movie","Name":"A Film","ProductionYear":2011,"RunTimeTicks":64200000000,"ProviderIds":{"Imdb":"tt0123456","Tmdb":"99"},
             "ImageTags":{"Primary":"p1"},"BackdropImageTags":["b1"],"UserData":{"PlaybackPositionTicks":6000000000,"Played":false},"Genres":["Drama"],"CommunityRating":7.4},
            {"Id":"ser1","Type":"Series","Name":"A Show","ProviderIds":{"Tmdb":"42"},"UserData":{"Played":true}},
            {"Id":"aud1","Type":"Audio","Name":"Song"}]}""" }
        val (items, total) = Jellyfin.items(server, "m1")
        assertEquals(2, total); assertEquals(listOf("jf:mov1", "jf:ser1"), items.map { it.id })
        val film = items[0]
        assertEquals("movie", film.kind); assertEquals("2011", film.year); assertEquals("1h 47m", film.runtime); assertEquals("tt0123456", film.externalId)
        assertEquals(server.id, film.playlistId); assertEquals("", film.url)
        assertEquals("https://media.example.test/Items/mov1/Images/Primary?maxHeight=450&quality=90&tag=p1", film.poster)
        assertEquals(600_000L, Jellyfin.resumeAt("jf:mov1"))
        assertEquals("tmdb:42", items[1].externalId); assertTrue(Jellyfin.played("jf:ser1"))
        // Playing here moves the resume point at once; finishing marks it watched.
        Jellyfin.watched("jf:mov1", 900_000L, 6_420_000L, false); assertEquals(900_000L, Jellyfin.resumeAt("jf:mov1"))
        Jellyfin.watched("jf:mov1", 6_410_000L, 6_420_000L, false); assertEquals(0L, Jellyfin.resumeAt("jf:mov1")); assertTrue(Jellyfin.played("jf:mov1"))
    }

    @Test fun catalogPagesContinueBeyondThreeHundredAndRespectTheRawOffset() {
        answers = { _, url ->
            val start = Regex("StartIndex=([0-9]+)").find(url)!!.groupValues[1].toInt()
            val items = (start until minOf(start + 60, 321)).joinToString(",") { """{"Id":"m$it","Type":"Movie","Name":"Movie $it"}""" }
            """{"TotalRecordCount":321,"Items":[$items]}"""
        }
        val ids = mutableSetOf<String>()
        var offset = 0
        do {
            val page = Jellyfin.browse(server, "movies", "movie", offset, 60)
            ids.addAll(page.items.map { it.id }); offset = page.next
        } while (page.more)
        assertEquals(321, ids.size)
        assertTrue("jf:m320" in ids)
    }

    @Test fun genreRequiredViewsKeepTheChosenFilterAndParentOnEveryPage() {
        answers = { _, url -> when {
            url.endsWith("/Views") -> """{"Items":[{"Id":"popular-m","Name":"Popular","Path":"/aiostreams/movie/tmdb","aiostreams":{"genreRequired":true}},{"Id":"popular-s","Name":"Popular","Path":"/aiostreams/series/tmdb","aiostreams":{"genreRequired":true}}]}"""
            "/Genres?" in url -> """{"Items":[{"Name":"Action"},{"Name":"All genres"}]}"""
            "Genres=All+genres" in url -> """{"Items":[{"Id":"show","Name":"Returned","Type":"Series"}],"TotalRecordCount":2}"""
            else -> error("Unexpected catalog request")
        } }
        val views = Jellyfin.libraries(server)
        assertEquals(listOf("Movies", "Series"), views.map { it.mediaLabel })
        val first = Jellyfin.browse(server, views.last(), "", 0, 1)
        assertEquals("jf:show", first.items.single().id)
        assertEquals(listOf("All genres", "Action"), first.listing.genres)
        assertTrue(first.more)
        val last = Jellyfin.browse(server, views.last(), "", first.next, 1, first.listing)
        assertFalse(last.more)
        assertEquals(4, requests.size)
        assertTrue(requests.drop(1).all { "ParentId=popular-s" in it.second })
        assertTrue("StartIndex=1" in requests.last().second)
    }

    @Test fun anEmptyAddonPageCanUseItsOwnLatestFeedWithoutLosingTheTypeFilter() {
        answers = { _, url ->
            if ("/Items/Latest?" in url) """[{"Id":"f1","Type":"Movie","Name":"One"},{"Id":"s1","Type":"Series","Name":"Two"}]"""
            else """{"Items":[],"TotalRecordCount":0}"""
        }
        val view = Jellyfin.Library("lib", "Top rated", "", addon = true)
        val page = Jellyfin.browse(server, view, "series", 0, 30)
        assertEquals("jf:s1", page.items.single().id)
        assertTrue(page.listing.latest); assertFalse(page.more)
        assertTrue(requests.all { "ParentId=lib" in it.second })
        assertEquals(3, requests.size)
        assertTrue(Jellyfin.browse(server, view.copy(addon = false), "", 0, 30).items.isEmpty())
        assertEquals("Real empty Jellyfin folders stay empty", 4, requests.size)
    }

    @Test fun emptyLatestBodyStillAllowsTheCatalogsGenreListing() {
        answers = { _, url -> when {
            "/Items/Latest?" in url -> ""
            "/Genres?" in url -> """{"Items":[{"Name":"Drama"}]}"""
            "Genres=Drama" in url -> """{"Items":[{"Id":"drama","Type":"Series","Name":"Drama series"}]}"""
            else -> """{"Items":[]}"""
        } }
        val view = Jellyfin.Library("collection", "Top rated", "tvshows", addon = true)
        val page = Jellyfin.browse(server, view, "", 0, 30)
        assertEquals("jf:drama", page.items.single().id)
        assertEquals("Drama", page.listing.genre)
        assertTrue(requests.all { "ParentId=collection" in it.second })
    }

    @Test fun addonPagesNeverProbePastAnAccessErrorOrTheEndOfACatalog() {
        val view = Jellyfin.Library("catalog", "Catalog", "movies", addon = true)
        answers = { _, _ -> throw HttpFailure(403) }
        assertEquals(403, (runCatching { Jellyfin.browse(server, view, "", 0, 30) }.exceptionOrNull() as HttpFailure).status)
        assertEquals(1, requests.size)
        answers = { _, _ -> """{"Items":[]}""" }
        assertFalse(Jellyfin.browse(server, view, "", 30, 30).more)
        assertEquals(2, requests.size)
    }

    @Test fun newEpisodeBadgesUseLocalAirDaysAndExcludeWatchedFutureAndStartedEpisodes() {
        val zone = java.time.ZoneId.of("America/Los_Angeles")
        val now = java.time.Instant.parse("2026-12-06T03:00:00Z").toEpochMilli()
        val today = java.time.Instant.parse("2026-12-05T00:00:00Z").toEpochMilli()
        val day = 86400000L
        assertTrue(EpisodeAirs.newlyAired(today, now, false, 0, zone))
        assertTrue(EpisodeAirs.newlyAired(today - 6 * day, now, false, 0, zone))
        assertFalse(EpisodeAirs.newlyAired(today - 7 * day, now, false, 0, zone))
        assertFalse(EpisodeAirs.newlyAired(today + day, now, false, 0, zone))
        assertFalse(EpisodeAirs.newlyAired(now + 60000, now, false, 0, zone))
        assertFalse(EpisodeAirs.newlyAired(today, now, true, 0, zone))
        assertFalse(EpisodeAirs.newlyAired(today, now, false, 1, zone))
        assertFalse(EpisodeAirs.newlyAired(0, now, false, 0, zone))
        val json = org.json.JSONArray("""[{"Id":"date-only","Name":"Today","Type":"Episode","PremiereDate":"2026-12-05"}]""")
        assertEquals(today, Jellyfin.airDate(Jellyfin.parse(server, json).single().id))
    }

    @Test fun episodeArtworkAndProgressSurviveASparseCatalogResponse() {
        val episode = org.json.JSONObject("""{"Id":"still01","Type":"Episode","Name":"First night","SeriesId":"show01",
            "RunTimeTicks":18000000000,"ImageTags":{"Primary":"still"},"SeriesPrimaryImageTag":"cover",
            "UserData":{"PlaybackPositionTicks":3000000000}}""")
        fun read() = Jellyfin.parse(server, org.json.JSONArray().put(episode)).single()
        val card = read()
        assertTrue(card.poster.contains("/Items/show01/Images/Primary"))
        assertTrue(card.episodeStill.contains("/Items/still01/Images/Primary"))
        assertEquals(1_800_000L, card.durationMs)
        episode.remove("UserData")
        assertEquals(300_000L, Jellyfin.resumeAt(read().id))
        episode.put("UserData", org.json.JSONObject().put("PlaybackPositionTicks", 0))
        assertEquals(0L, Jellyfin.resumeAt(read().id))
    }

    @Test fun episodesComeInSeasonsWithSpecialsLast() {
        answers = { _, _ -> """{"Items":[
            {"Id":"e0","Type":"Episode","Name":"Special","ParentIndexNumber":0,"IndexNumber":1,"SeriesId":"ser1","SeriesName":"A Show"},
            {"Id":"e1","Type":"Episode","Name":"Pilot","ParentIndexNumber":1,"IndexNumber":1,"SeriesId":"ser1","SeriesName":"A Show"},
            {"Id":"e2","Type":"Episode","Name":"Second","ParentIndexNumber":1,"IndexNumber":2,"SeriesId":"ser1","SeriesName":"A Show"}]}""" }
        val series = OnDemand("jf:ser1", "A Show", "Test server", kind = "series", playlistId = server.id)
        val episodes = Jellyfin.episodes(server, series)
        assertEquals(listOf("jf:e1", "jf:e2", "jf:e0"), episodes.map { it.id })
        assertEquals(listOf("Season 1", "Season 1", "Specials"), episodes.map { it.category })
        assertTrue(episodes.all { it.seriesId == "jf:ser1" && it.kind == "episode" })
        assertEquals("A Show", Jellyfin.seriesName(episodes[0]))
        assertTrue(requests.single().second.contains("/Shows/ser1/Episodes?UserId=user1"))
    }

    @Test fun versionsKeepTheServersOrderAndSkipWhatThisBoxCannotDecode() {
        answers = { _, _ -> """{"PlaySessionId":"ps1","MediaSources":[
            {"Id":"v1","Protocol":"Http","Path":"https://cdn.example.test/a.mkv","Size":38200000000,"MediaStreams":[
                {"Type":"Video","Codec":"hevc","Height":2160,"Width":3840,"VideoRangeType":"DOVI"},{"Type":"Audio","Codec":"truehd","Channels":8,"DisplayTitle":"TrueHD Atmos 7.1","IsDefault":true}]},
            {"Id":"v2","Protocol":"Http","Path":"https://cdn.example.test/b.mkv","Size":12000000000,"MediaStreams":[
                {"Type":"Video","Codec":"hevc","Height":2160,"Width":3840,"VideoRangeType":"HDR10"},{"Type":"Audio","Codec":"eac3","Channels":6,"DisplayTitle":"DD+ 5.1"}]},
            {"Id":"v3","Protocol":"File","Path":"/media/c.mkv","Size":900000000,"MediaStreams":[{"Type":"Video","Codec":"h264","Height":1080,"Width":1920}]},
            {"Id":"v4","Protocol":"Http","Path":"http://plain.example.test/d.mkv","MediaStreams":[{"Type":"Video","Codec":"vc1","Height":1080}]}]}""" }
        val movie = OnDemand("jf:mov1", "A Film", "", kind = "movie", playlistId = server.id)
        val versions = Jellyfin.versions(server, movie)
        assertEquals("ps1", versions.playSession)
        // A file on the server, or a plain-HTTP link on a server without HTTP allowed, streams through the server instead.
        assertEquals(listOf("v1", "v2", "v3", "v4"), versions.list.map { it.id })
        assertTrue(versions.list[3].url.startsWith("https://media.example.test/Videos/mov1/stream?"))
        assertEquals("4K · Dolby Vision · HEVC · TrueHD Atmos 7.1 · 38.2 GB", versions.list[0].label)
        assertEquals("4K · HDR10 · HEVC · DD+ 5.1 · 12.0 GB", versions.list[1].label)
        assertEquals("https://media.example.test/Videos/mov1/stream?static=true&MediaSourceId=v3&api_key=token-abc", versions.list[2].url)
        assertEquals("POST", requests.single().first)
        val noDolbyVision = Jellyfin.playable(versions.list, { true }, dolbyVision = false)
        assertEquals(listOf("v2", "v3", "v4"), noDolbyVision.map { it.id })
        assertEquals(listOf("v3"), Jellyfin.playable(versions.list, { it == "video/avc" }, dolbyVision = true).map { it.id })
    }

    @Test fun opaqueManifestLinksUseTheContainerOfTheirOwnVersion() {
        answers = { _, _ -> """{"MediaSources":[
            {"Id":"a","Protocol":"Http","Path":"https://fixture.test/open/1","Container":"m3u8"},
            {"Id":"b","Protocol":"Http","Path":"https://fixture.test/open/2","Container":"DASH"},
            {"Id":"c","Protocol":"File","Path":"/media/sample.mkv","Container":"mkv"},
            {"Id":"d","Protocol":"Http","Path":"https://fixture.test/open/4","Container":"mp4"}]}""" }
        val movie = OnDemand("jf:mov1", "A Film", "", kind = "movie", playlistId = server.id)
        val sources = Jellyfin.versions(server, movie).list
        assertEquals(listOf(androidx.media3.common.MimeTypes.APPLICATION_M3U8,
            androidx.media3.common.MimeTypes.APPLICATION_MPD, null, null), sources.map { it.manifestMimeType })
    }

    @Test fun playbackIsReportedInTicksToTheRightSession() {
        val report = Jellyfin.Report(server, "mov1", "v2", "ps1")
        Jellyfin.remember("https://cdn.example.test/b.mkv", report)
        assertEquals(report, Jellyfin.report("https://cdn.example.test/b.mkv"))
        Jellyfin.started(report, 1000L); Jellyfin.progress(report, 61_000L, paused = true); Jellyfin.stopped(report, 62_000L)
        assertEquals(listOf("/Sessions/Playing", "/Sessions/Playing/Progress", "/Sessions/Playing/Stopped"), requests.map { it.second.removePrefix(server.url) })
        val progress = JSONObject(bodies[1]!!)
        assertEquals("mov1", progress.getString("ItemId")); assertEquals("v2", progress.getString("MediaSourceId")); assertEquals("ps1", progress.getString("PlaySessionId"))
        assertEquals(610_000_000L, progress.getLong("PositionTicks")); assertTrue(progress.getBoolean("IsPaused"))
    }

    @Test fun favoritesAreSavedOnTheServerAndUpcomingEpisodesKeepTheirAirDay() {
        answers = { method, url -> when {
            url.contains("/Shows/Upcoming") -> """{"Items":[{"Id":"e9","Type":"Episode","Name":"Next one","ParentIndexNumber":13,"IndexNumber":9,"SeriesId":"ser1","SeriesName":"A Show",
                "PremiereDate":"2026-12-08T01:00:00.000Z","UserData":{"IsFavorite":false}}]}"""
            url.contains("/FavoriteItems/") -> if (method == "POST") """{"IsFavorite":true}""" else """{"IsFavorite":false}"""
            else -> """{"Items":[{"Id":"ser1","Type":"Series","Name":"A Show","UserData":{"IsFavorite":true}}]}"""
        } }
        val upcoming = Jellyfin.upcoming(server)
        assertEquals(listOf("jf:e9"), upcoming.map { it.id }); assertEquals(1_796_691_600_000L, Jellyfin.airDate("jf:e9")); assertEquals("A Show", Jellyfin.seriesName(upcoming[0]))
        assertTrue(requests.last().second.contains("/Shows/Upcoming?UserId=user1"))
        Jellyfin.favorites(server); assertTrue(Jellyfin.isFavorite("jf:ser1"))
        assertFalse(Jellyfin.setFavorite(server, "jf:ser1", false)); assertFalse(Jellyfin.isFavorite("jf:ser1"))
        assertEquals("DELETE" to "https://media.example.test/Users/user1/FavoriteItems/ser1", requests.last().first to requests.last().second)
        assertTrue(Jellyfin.setFavorite(server, "jf:ser1", true)); assertTrue(Jellyfin.isFavorite("jf:ser1")); assertEquals("POST", requests.last().first)
        // Only a server's own IDs are sent.
        assertFalse(Jellyfin.setFavorite(server, "vod:1", true)); assertEquals(4, requests.size)
    }

    @Test fun onlyServerIdsAreNative() {
        assertEquals("abc-1", Jellyfin.native("jf:abc-1"))
        assertEquals(null, Jellyfin.native("vod:123"))
        assertEquals(null, Jellyfin.native("jf:../x"))
    }
}
