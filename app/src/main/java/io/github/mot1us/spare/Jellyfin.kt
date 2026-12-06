package io.github.mot1us.spare

import androidx.media3.common.MimeTypes
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URI
import java.net.URLEncoder

/**
 * A Jellyfin server as a Library source: a real Jellyfin server, or an add-on service that answers as one (AIOStreams).
 * It never joins the live lineup. Its sign-in is kept as a [Source] of kind [KIND] in its own encrypted file: [Source.url]
 * is the server address, [Source.username] the user's ID and [Source.password] the access token Quick Connect gave.
 *
 * Titles become [OnDemand] items whose IDs start with `jf:` and whose playlist is the server. Every request carries the
 * client header Jellyfin expects; tokens never go into logs or diagnostics.
 */
object Jellyfin {
    const val KIND = "jellyfin"
    const val PREFIX = "jf:"
    private const val LIMIT = 8 * 1024 * 1024
    private const val TICKS = 10_000L
    private val idPattern = Regex("[A-Za-z0-9-]{1,64}")

    /** One installation's device ID, kept so the server lists Spare once however often it signs in. */
    @Volatile var deviceId = "spare"
    @Volatile var version = BuildConfig.VERSION_NAME

    fun authorization(token: String = "") = "MediaBrowser Client=\"Spare\", Device=\"Android TV\", DeviceId=\"$deviceId\", Version=\"$version\"" +
        if (token.isBlank()) "" else ", Token=\"$token\""

    /** The address as typed: a scheme is added when it is missing, and a trailing slash or `/web` is dropped. */
    fun address(typed: String): String {
        var value = typed.trim().trimEnd('/')
        if (value.isNotEmpty() && !value.contains("://")) value = "https://$value"
        value = value.removeSuffix("/web/index.html").removeSuffix("/web").trimEnd('/')
        return value
    }

    data class Info(val name: String, val version: String, val quickConnect: Boolean)
    data class Code(val code: String, val secret: String)
    /** A playable copy of a title: its server version ID, link, label and what this box needs to play it. */
    data class Version(val id: String, val url: String, val label: String, val size: Long, val videoCodec: String,
        val range: String, val height: Int, val manifestMimeType: String? = null)
    data class Versions(val list: List<Version>, val playSession: String)

    internal var transport: (method: String, url: String, http: Boolean, headers: Map<String, String>, body: String?) -> String = ::request

    private fun request(method: String, url: String, http: Boolean, headers: Map<String, String>, body: String?): String {
        if (!Network.allowed(url, http)) throw SourceFailure(if (url.startsWith("http:", true) && !http) SourceProblem.HTTP_REQUIRED else SourceProblem.ADDRESS)
        if (Thread.currentThread().isInterrupted) throw java.io.InterruptedIOException("Request cancelled")
        val connection = URI(url).toURL().openConnection() as HttpURLConnection
        try {
            connection.instanceFollowRedirects = false
            connection.connectTimeout = 12000; connection.readTimeout = 30000
            connection.requestMethod = method
            headers.forEach { (key, value) -> connection.setRequestProperty(key, value) }
            connection.setRequestProperty("Accept", "application/json")
            if (body != null) {
                connection.doOutput = true; connection.setRequestProperty("Content-Type", "application/json")
                connection.outputStream.use { it.write(body.toByteArray()) }
            }
            val status = connection.responseCode
            if (status !in 200..299) throw HttpFailure(status)
            if (status == 204) return ""
            return connection.inputStream.use { Network.readLimited(it, LIMIT) }.toString(Charsets.UTF_8)
        } finally { connection.disconnect() }
    }

    private fun get(server: Source, path: String) = JSONObject(transport("GET", server.url + path, server.allowHttp, auth(server), null).ifBlank { "{}" })
    private fun post(server: Source, path: String, body: JSONObject) = transport("POST", server.url + path, server.allowHttp, auth(server), body.toString())
    private fun auth(server: Source) = authorization(server.password).let { mapOf("X-Emby-Authorization" to it, "Authorization" to it) }
    private fun bare(url: String, http: Boolean) = authorization().let { mapOf("X-Emby-Authorization" to it, "Authorization" to it) }
    private fun encode(value: String) = URLEncoder.encode(value, "UTF-8")

    fun info(url: String, http: Boolean): Info {
        val j = JSONObject(transport("GET", "$url/System/Info/Public", http, bare(url, http), null))
        val name = j.optString("ServerName").take(80).ifBlank { "Jellyfin" }
        val quick = runCatching { transport("GET", "$url/QuickConnect/Enabled", http, bare(url, http), null).trim() == "true" }.getOrDefault(false)
        return Info(name, j.optString("Version").take(40), quick)
    }
    fun startQuickConnect(url: String, http: Boolean): Code {
        val j = JSONObject(transport("POST", "$url/QuickConnect/Initiate", http, bare(url, http), null))
        return Code(j.getString("Code").take(16), j.getString("Secret").take(256))
    }
    fun approved(url: String, http: Boolean, code: Code): Boolean =
        JSONObject(transport("GET", "$url/QuickConnect/Connect?Secret=${encode(code.secret)}", http, bare(url, http), null)).optBoolean("Authenticated")
    /** Trades an approved code for the server sign-in Spare keeps. */
    fun signIn(url: String, http: Boolean, code: Code, name: String): Source {
        val j = JSONObject(transport("POST", "$url/Users/AuthenticateWithQuickConnect", http, bare(url, http), JSONObject().put("Secret", code.secret).toString()))
        val token = j.getString("AccessToken").take(512); val user = j.getJSONObject("User").getString("Id").take(64)
        require(idPattern.matches(user) && token.isNotBlank())
        return Source(name = name, kind = KIND, url = url, username = user, password = token, allowHttp = http)
    }

    private const val FIELDS = "Overview,Genres,ProductionYear,ProviderIds,PrimaryImageAspectRatio,CommunityRating,RunTimeTicks,UserData,People,PremiereDate"
    private fun user(server: Source) = "/Users/${encode(server.username)}"

    data class Library(val id: String, val name: String, val kind: String, val genreRequired: Boolean = false,
        val addon: Boolean = false) {
        val mediaLabel get() = when (kind) { "movies" -> "Movies"; "tvshows" -> "Series"; else -> "" }
    }
    /** The user's libraries that hold movies or shows, in the server's order. */
    fun libraries(server: Source): List<Library> = get(server, "${user(server)}/Views").optJSONArray("Items").objects().mapNotNull { j ->
        val type = j.optString("CollectionType")
        val id = j.optString("Id").takeIf(idPattern::matches) ?: return@mapNotNull null
        if (type in setOf("livetv", "music", "musicvideos", "books", "photos", "playlists")) return@mapNotNull null
        val path = j.optString("Path")
        val extra = j.optJSONObject("aiostreams")
        val kind = when {
            type == "movies" || type == "tvshows" -> type
            path.startsWith("/aiostreams/movie/") -> "movies"
            path.startsWith("/aiostreams/series/") -> "tvshows"
            else -> type
        }
        Library(id, j.optString("Name").take(120), kind, extra?.optBoolean("genreRequired") == true,
            extra != null || path.startsWith("/aiostreams/") || server.name.contains("AIOStreams", true))
    }
    fun items(server: Source, library: String, start: Int = 0, limit: Int = 40): Pair<List<OnDemand>, Int> {
        val page = browse(server, library, "", start, limit)
        return page.items to (page.total ?: page.items.size)
    }

    /** Keep the winning request with the cursor. Never switch sources halfway through a page. */
    data class Listing(val genre: String = "", val genres: List<String> = emptyList(), val plain: Boolean = false,
        val latest: Boolean = false)
    data class Page(val items: List<OnDemand>, val next: Int, val more: Boolean, val total: Int?, val listing: Listing = Listing())

    fun browse(server: Source, library: String, kind: String, start: Int, limit: Int) =
        browse(server, Library(library, "", ""), kind, start, limit)

    /** AIOStreams publishes some catalogs as genre-required. An unfiltered Items call there is a
     * successful empty page. Older bridges may omit that flag. Only probe on an empty first page. */
    fun browse(server: Source, view: Library, kind: String, start: Int, limit: Int, listing: Listing? = null): Page {
        val parent = "ParentId=${encode(view.id)}"
        val userId = "UserId=${encode(server.username)}"
        val types = when (kind) { "movie" -> "Movie"; "series" -> "Series"; else -> "Movie,Series" }
        fun titles(entries: JSONArray?) = parse(server, entries).filter {
            if (kind.isEmpty()) it.kind == "movie" || it.kind == "series" else it.kind == kind
        }
        fun read(route: Listing): Page {
            val genre = if (route.genre.isEmpty()) "" else "&Genres=${encode(route.genre)}"
            val query = "$parent&StartIndex=$start&Limit=$limit$genre"
            val path = if (route.plain) "/Items?$userId&$query" else
                "${user(server)}/Items?$query&Recursive=true&IncludeItemTypes=$types&Fields=$FIELDS&EnableTotalRecordCount=true"
            val json = get(server, path)
            val entries = json.optJSONArray("Items")
            val count = entries?.length() ?: 0
            val next = start + count
            val total = json.optInt("TotalRecordCount", -1).takeIf { it >= 0 }
            return Page(titles(entries), next, count > 0 && (total?.let { next < it } ?: (count >= limit)), total, route)
        }
        fun latest(): Page {
            val path = "${user(server)}/Items/Latest?$parent&Limit=$limit&Fields=$FIELDS"
            val raw = transport("GET", server.url + path, server.allowHttp, auth(server), null).trim()
            val entries = when {
                raw.isEmpty() -> null
                raw.startsWith("[") -> JSONArray(raw)
                else -> JSONObject(raw).optJSONArray("Items")
            }
            val items = titles(entries).take(limit)
            return Page(items, items.size, false, items.size, Listing(latest = true))
        }
        if (listing != null) return if (listing.latest) latest() else read(listing)
        if (start > 0 || !view.addon && !view.genreRequired) return read(Listing())
        // Authentication, throttling and timeouts remain real failures, never trigger a request storm.
        fun optional(call: () -> Page): Page? = try { call() } catch (e: HttpFailure) {
            if (e.status !in setOf(400, 404, 405)) throw e
            null
        }
        val original = if (view.genreRequired) null else read(Listing())
        if (original != null && (original.items.isNotEmpty() || original.more || original.next > 0)) return original
        if (!view.genreRequired) {
            // Some bridges only serve an unfiltered folder listing or their Home /Latest endpoint.
            optional { read(Listing(plain = true)) }?.takeIf { it.items.isNotEmpty() }?.let { return it }
            optional { latest() }?.takeIf { it.items.isNotEmpty() }?.let { return it }
        }
        val genres = try {
            get(server, "/Genres?$userId&$parent&Limit=100").optJSONArray("Items").objects()
                .map { it.optString("Name").trim() }.filter { it.length in 1..100 }.distinct().take(100)
        } catch (e: HttpFailure) {
            if (e.status !in setOf(400, 404, 405)) throw e
            emptyList()
        }
        // Prefer the catalog's own all-genres entry. Expose any narrower selection by name.
        val choices = genres.sortedByDescending { it.equals("All", true) || it.equals("All genres", true) }
        val options = if (choices.isEmpty() && view.genreRequired) listOf("All") else choices
        var empty = original
        for (genre in options.take(2)) {
            val page = optional { read(Listing(genre, options)) } ?: continue
            if (page.items.isNotEmpty() || page.more) return page
            if (empty == null) empty = page
        }
        return empty ?: Page(emptyList(), 0, false, 0)
    }
    fun resume(server: Source, limit: Int = 30) = parse(server, get(server, "${user(server)}/Items/Resume?Limit=$limit&MediaTypes=Video&Fields=$FIELDS").optJSONArray("Items"))
    fun nextUp(server: Source, limit: Int = 30) = parse(server, get(server, "/Shows/NextUp?UserId=${encode(server.username)}&Limit=$limit&Fields=$FIELDS").optJSONArray("Items"))
    /** Episodes of the user's shows that have not aired yet, soonest first (AIOStreams lists its favorites' next episodes). */
    fun upcoming(server: Source, limit: Int = 30) = parse(server, get(server, "/Shows/Upcoming?UserId=${encode(server.username)}&Limit=$limit&Fields=$FIELDS").optJSONArray("Items"))
    /** What the user finished most recently, newest first. */
    fun history(server: Source, limit: Int = 30) =
        parse(server, get(server, "${user(server)}/Items?Filters=IsPlayed&Recursive=true&IncludeItemTypes=Movie,Episode&SortBy=DatePlayed&SortOrder=Descending&Limit=$limit&Fields=$FIELDS").optJSONArray("Items"))
    fun favorites(server: Source, limit: Int = 100) =
        parse(server, get(server, "${user(server)}/Items?Filters=IsFavorite&Recursive=true&IncludeItemTypes=Movie,Series&SortBy=SortName&Limit=$limit&Fields=$FIELDS").optJSONArray("Items"))
            .onEach { favorite.add(it.id) }
    fun search(server: Source, text: String, limit: Int = 40) =
        parse(server, get(server, "${user(server)}/Items?searchTerm=${encode(text.take(120))}&Recursive=true&IncludeItemTypes=Movie,Series&Limit=$limit&Fields=$FIELDS").optJSONArray("Items"))
    /** Every episode of a series, in order; specials come last. */
    fun episodes(server: Source, series: OnDemand): List<OnDemand> {
        val id = native(series.id) ?: return emptyList()
        val all = parse(server, get(server, "/Shows/${encode(id)}/Episodes?UserId=${encode(server.username)}&Fields=$FIELDS").optJSONArray("Items"), series)
        return all.filter { it.season > 0 } + all.filter { it.season <= 0 }
    }
    fun item(server: Source, id: String): OnDemand? = native(id)?.let { parse(server, JSONArray().put(get(server, "${user(server)}/Items/${encode(it)}?Fields=$FIELDS"))).firstOrNull() }

    /** The server's versions of a title in the server's order (AIOStreams applies the user's own sorting and filters). */
    fun versions(server: Source, item: OnDemand): Versions {
        val id = native(item.id) ?: return Versions(emptyList(), "")
        val profile = JSONObject().put("DeviceProfile", JSONObject().put("DirectPlayProfiles", JSONArray().put(JSONObject().put("Type", "Video"))))
        val j = JSONObject(post(server, "/Items/${encode(id)}/PlaybackInfo?UserId=${encode(server.username)}&AutoOpenLiveStream=false", profile).ifBlank { "{}" })
        val list = j.optJSONArray("MediaSources").objects().take(60).mapNotNull { source -> version(server, id, source) }
        return Versions(list, j.optString("PlaySessionId").take(128))
    }
    private fun version(server: Source, item: String, source: JSONObject): Version? {
        val sourceId = source.optString("Id").take(128).ifBlank { return null }
        val path = source.optString("Path")
        val url = if (source.optString("Protocol").equals("Http", true) && Network.allowed(path, server.allowHttp)) path.take(16384)
            else "${server.url}/Videos/${encode(item)}/stream?static=true&MediaSourceId=${encode(sourceId)}&api_key=${encode(server.password)}"
        if (!Network.allowed(url, server.allowHttp)) return null
        val streams = source.optJSONArray("MediaStreams").objects()
        val video = streams.firstOrNull { it.optString("Type") == "Video" }
        val audio = streams.firstOrNull { it.optString("Type") == "Audio" && it.optBoolean("IsDefault") } ?: streams.firstOrNull { it.optString("Type") == "Audio" }
        val height = video?.optInt("Height") ?: 0
        // A resolver URL can hide the manifest extension. Leave ordinary files to Media3's extractors.
        val manifest = when (source.optString("Container").trim().lowercase()) {
            "hls", "m3u8", "application/vnd.apple.mpegurl", "application/x-mpegurl" -> MimeTypes.APPLICATION_M3U8
            "dash", "mpd", "application/dash+xml" -> MimeTypes.APPLICATION_MPD
            else -> null
        }
        return Version(sourceId, url, label(video, audio, source.optLong("Size")), source.optLong("Size"),
            video?.optString("Codec").orEmpty().lowercase(), video?.optString("VideoRangeType").orEmpty(), height, manifest)
    }
    /** "4K · Dolby Vision · HEVC · TrueHD Atmos 7.1 · 38.2 GB", from the version's streams rather than its decorated name. */
    internal fun label(video: JSONObject?, audio: JSONObject?, size: Long): String {
        val parts = mutableListOf<String>()
        val height = video?.optInt("Height") ?: 0; val width = video?.optInt("Width") ?: 0
        when { height >= 1600 || width >= 3200 -> "4K"; height >= 1000 || width >= 1800 -> "1080p"; height >= 700 || width >= 1200 -> "720p"; height > 0 -> "${height}p"; else -> null }?.let(parts::add)
        when (video?.optString("VideoRangeType").orEmpty().uppercase()) {
            "DOVI", "DOVIWITHHDR10", "DOVIWITHHLG", "DOVIWITHSDR", "DOVIWITHHDR10PLUS" -> "Dolby Vision"; "HDR10PLUS" -> "HDR10+"; "HDR10" -> "HDR10"; "HLG" -> "HLG"; else -> null
        }?.let(parts::add)
        when (video?.optString("Codec").orEmpty().lowercase()) { "hevc", "h265" -> "HEVC"; "h264", "avc" -> "H.264"; "av1" -> "AV1"; "vp9" -> "VP9"; "" -> null; else -> video?.optString("Codec")?.uppercase() }?.let(parts::add)
        audio?.let { a ->
            val title = a.optString("DisplayTitle")
            val codec = when (a.optString("Codec").lowercase()) { "truehd" -> "TrueHD"; "eac3" -> "DD+"; "ac3" -> "DD"; "dts" -> if (title.contains("MA", true)) "DTS-HD MA" else "DTS"; "aac" -> "AAC"; "flac" -> "FLAC"; "opus" -> "Opus"; else -> a.optString("Codec").uppercase() }
            val atmos = if (title.contains("Atmos", true)) " Atmos" else ""
            val channels = when (a.optInt("Channels")) { 8 -> " 7.1"; 6 -> " 5.1"; 2 -> " 2.0"; 0 -> ""; else -> " ${a.optInt("Channels")} ch" }
            if (codec.isNotBlank()) parts.add(codec + atmos + channels)
        }
        if (size > 0) parts.add(if (size >= 1_000_000_000L) "%.1f GB".format(java.util.Locale.US, size / 1e9) else "${size / 1_000_000} MB")
        return parts.joinToString(" · ").ifBlank { "Version" }
    }
    /** Versions this box can decode, in the server's order. Dolby Vision without a fallback layer needs a Dolby Vision decoder. */
    fun playable(versions: List<Version>, decodes: (String) -> Boolean, dolbyVision: Boolean): List<Version> = versions.filter { v ->
        val mime = when (v.videoCodec) { "hevc", "h265" -> "video/hevc"; "h264", "avc" -> "video/avc"; "av1" -> "video/av01"; "vp9" -> "video/x-vnd.on2.vp9"; "mpeg2video" -> "video/mpeg2"; "vc1" -> "video/wvc1"; else -> "" }
        (mime.isEmpty() || decodes(mime)) && (v.range.uppercase() != "DOVI" || dolbyVision)
    }

    data class Report(val server: Source, val item: String, val version: String, val session: String, val manifestMimeType: String? = null)
    private val reports = java.util.Collections.synchronizedMap(object : LinkedHashMap<String, Report>() { override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Report>?) = size > 200 })
    /** Remembers which server playback of a version link reports to; [report] finds it again when that link plays. */
    private val labels = java.util.Collections.synchronizedMap(object : LinkedHashMap<String, String>() { override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>?) = size > 200 })
    fun remember(url: String, report: Report, label: String = "") { reports[url] = report; if (label.isNotBlank()) labels[url] = label }
    fun forgetReport(url: String) { reports.remove(url); labels.remove(url) }
    fun report(url: String): Report? = reports[url]
    /** The version's label ("4K · HDR10 · …") for a link played from a server. */
    fun label(url: String): String = labels[url].orEmpty()
    fun started(report: Report, position: Long) = playing(report, "/Sessions/Playing", position, false)
    fun progress(report: Report, position: Long, paused: Boolean) = playing(report, "/Sessions/Playing/Progress", position, paused)
    fun stopped(report: Report, position: Long) = playing(report, "/Sessions/Playing/Stopped", position, false)
    private fun playing(report: Report, path: String, position: Long, paused: Boolean) {
        post(report.server, path, JSONObject().put("ItemId", report.item).put("MediaSourceId", report.version).put("PlaySessionId", report.session)
            .put("PositionTicks", position.coerceAtLeast(0) * TICKS).put("IsPaused", paused).put("CanSeek", true).put("PlayMethod", "DirectPlay"))
    }

    fun native(id: String): String? = id.removePrefix(PREFIX).takeIf { id.startsWith(PREFIX) && idPattern.matches(it) }
    /** Where a title was left, from the server: the position Continue watching resumes. */
    fun position(item: JSONObject) = (item.optJSONObject("UserData")?.optLong("PlaybackPositionTicks") ?: 0L) / TICKS

    private val resumes = java.util.concurrent.ConcurrentHashMap<String, Long>()
    private val seriesNames = java.util.concurrent.ConcurrentHashMap<String, String>()
    private val watched = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private val favorite = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private val airs = java.util.concurrent.ConcurrentHashMap<String, Long>()
    /** When an episode parsed this session airs or aired (epoch milliseconds), or 0 when the server did not say. */
    fun airDate(id: String) = airs[id] ?: 0L
    /** Whether the server lists an item parsed this session among the user's Favorites. */
    fun isFavorite(id: String) = id in favorite
    /** Adds a movie or series to the server's Favorites, or removes it; returns the server's answer. */
    fun setFavorite(server: Source, id: String, enabled: Boolean): Boolean {
        val native = native(id) ?: return false
        val answer = transport(if (enabled) "POST" else "DELETE", server.url + "${user(server)}/FavoriteItems/${encode(native)}", server.allowHttp, auth(server), null)
        val now = runCatching { JSONObject(answer).getBoolean("IsFavorite") }.getOrDefault(enabled)
        if (now) favorite.add(id) else favorite.remove(id)
        return now
    }
    /** Whether the server counts an item parsed this session as watched. */
    fun played(id: String) = id in watched
    /** The server's resume point for an item parsed this session (milliseconds). */
    fun resumeAt(id: String) = resumes[id] ?: 0L
    /** Playback here moves the resume point at once, before the server's own lists catch up. */
    fun watched(id: String, position: Long, duration: Long, ended: Boolean) {
        val done = ended || duration > 0 && position >= maxOf(10000L, duration - 30000L)
        if (done) { resumes.remove(id); watched.add(id) } else if (position >= 10000L) resumes[id] = position
    }

    internal fun parse(server: Source, items: JSONArray?, parent: OnDemand? = null): List<OnDemand> = items.objects().take(500).mapNotNull { j ->
        val id = j.optString("Id").takeIf(idPattern::matches) ?: return@mapNotNull null
        val kind = when (j.optString("Type")) { "Movie" -> "movie"; "Series" -> "series"; "Episode" -> "episode"; else -> return@mapNotNull null }
        val season = j.optInt("ParentIndexNumber"); val episode = j.optInt("IndexNumber")
        val seriesId = if (kind == "episode") j.optString("SeriesId").takeIf(idPattern::matches)?.let { PREFIX + it } ?: parent?.id.orEmpty() else ""
        val ticks = j.optLong("RunTimeTicks")
        val minutes = (ticks / TICKS / 60000L).toInt()
        val runtime = if (minutes <= 0) "" else if (minutes >= 60) "${minutes / 60}h ${minutes % 60}m" else "$minutes min"
        val primary = j.optJSONObject("ImageTags")?.optString("Primary").orEmpty()
        val poster = when {
            kind == "episode" && j.optString("SeriesPrimaryImageTag").isNotBlank() && parent == null -> image(server, j.optString("SeriesId"), "Primary", j.optString("SeriesPrimaryImageTag"), 450)
            primary.isNotBlank() -> image(server, id, "Primary", primary, 450)
            else -> parent?.poster.orEmpty()
        }
        val backdropTag = j.optJSONArray("BackdropImageTags")?.optString(0).orEmpty()
        val backdrop = if (backdropTag.isNotBlank()) image(server, id, "Backdrop/0", backdropTag, 1280, width = true)
            else j.optJSONArray("ParentBackdropImageTags")?.optString(0)?.takeIf { it.isNotBlank() }?.let { image(server, j.optString("ParentBackdropItemId"), "Backdrop/0", it, 1280, width = true) }
            ?: parent?.backdrop.orEmpty()
        val ids = j.optJSONObject("ProviderIds")
        val external = ids?.optString("Imdb")?.takeIf { it.matches(Regex("tt[0-9]{5,12}")) } ?: ids?.optString("Tmdb")?.takeIf { it.matches(Regex("[0-9]{1,12}")) }?.let { "tmdb:$it" } ?: ""
        val cast = j.optJSONArray("People").objects().filter { it.optString("Type") == "Actor" }.take(6).joinToString(", ") { it.optString("Name").take(60) }
        val title = j.optString("Name").take(256).ifBlank { return@mapNotNull null }
        // A catalog or search result can arrive after Resume and omit some or all user fields.
        // Only an explicit position (including zero) or completion can clear the existing bar.
        j.optJSONObject("UserData")?.let { data ->
            val key = PREFIX + id
            if (data.has("PlaybackPositionTicks") || data.optBoolean("Played")) {
                position(j).takeIf { it > 0 }?.let { resumes[key] = it } ?: resumes.remove(key)
            }
            if (data.has("Played")) { if (data.optBoolean("Played")) watched.add(key) else watched.remove(key) }
            if (data.has("IsFavorite")) { if (data.optBoolean("IsFavorite")) favorite.add(key) else favorite.remove(key) }
        }
        j.optString("PremiereDate").takeIf(String::isNotBlank)?.let { value ->
            runCatching {
                if (value.length == 10) java.time.LocalDate.parse(value).atStartOfDay(java.time.ZoneOffset.UTC).toInstant()
                else java.time.Instant.parse(value)
            }.getOrNull()?.let { airs[PREFIX + id] = it.toEpochMilli() }
        }
        j.optString("SeriesName").takeIf { kind == "episode" && it.isNotBlank() && seriesId.isNotBlank() }?.let { seriesNames[seriesId] = it.take(256) }
        OnDemand(PREFIX + id, title, if (kind == "episode") (if (season > 0) "Season $season" else "Specials") else j.optString("SeriesName").ifBlank { server.name }.take(120),
            kind = kind, description = j.optString("Overview").take(2000), seriesId = seriesId, season = season, episode = episode,
            poster = poster, backdrop = backdrop, year = j.optInt("ProductionYear").takeIf { it > 0 }?.toString().orEmpty(),
            genre = j.optJSONArray("Genres").strings().take(3).joinToString(", "), runtime = runtime, cast = cast, externalId = external, playlistId = server.id,
            rating = j.optDouble("CommunityRating", 0.0).toFloat().coerceIn(0f, 10f),
            durationMs = (ticks / TICKS).coerceAtLeast(0L),
            episodeStill = if (kind == "episode" && primary.isNotBlank()) image(server, id, "Primary", primary, 480, width = true) else "")
    }
    /** The series an episode belongs to, enough to open its episodes. */
    fun seriesOf(episode: OnDemand, server: Source) = OnDemand(episode.seriesId, seriesName(episode), server.name, kind = "series", playlistId = server.id, poster = episode.poster, backdrop = episode.backdrop)
    fun seriesName(episode: OnDemand) = seriesNames[episode.seriesId] ?: episode.title
    /** The series name the server gave with this episode, or null when it gave none (the episode title is no stand-in for it). */
    fun knownSeriesName(episode: OnDemand): String? = seriesNames[episode.seriesId]
    private fun image(server: Source, id: String, type: String, tag: String, size: Int, width: Boolean = false): String {
        if (!idPattern.matches(id)) return ""
        val url = "${server.url}/Items/${encode(id)}/Images/$type?${if (width) "maxWidth" else "maxHeight"}=$size&quality=90&tag=${encode(tag.take(64))}"
        return url.takeIf { Network.allowed(it, server.allowHttp) }.orEmpty()
    }
    private fun JSONArray?.objects(): List<JSONObject> = if (this == null) emptyList() else (0 until length()).mapNotNull { optJSONObject(it) }
    private fun JSONArray?.strings(): List<String> = if (this == null) emptyList() else (0 until length()).mapNotNull { optString(it).takeIf { s -> s.isNotBlank() } }
}
