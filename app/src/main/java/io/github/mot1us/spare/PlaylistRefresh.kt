package io.github.mot1us.spare

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.Process
import java.util.concurrent.Executors

/** One bounded background queue shared by the app and Android jobs. Never touches a player. */
object PlaylistRefresh {
    data class Result(val guide: Guide?, val error: String = "", val playlistChanged: Boolean = false)
    const val FILLING = "Filling gaps from the playlist's guide…"
    private val worker = Executors.newSingleThreadExecutor { work -> Thread({ Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND); work.run() }, "spare-refresh") }
    private val handler = Handler(Looper.getMainLooper())
    // Requests may share a saved ID while an account/address edit replaces its owner.
    // Only the exact source snapshot may receive another request's cached result.
    private val pending = mutableMapOf<Source, MutableList<(Result) -> Unit>>()
    private val listeners = mutableMapOf<Any, (Source, Result) -> Unit>()
    fun listen(owner: Any, changed: (Source, Result) -> Unit) { listeners[owner] = changed }
    fun unlisten(owner: Any) { listeners.remove(owner) }
    private val progress = mutableMapOf<Source, String>()
    fun running(id: String) = synchronized(pending) { pending.keys.any { it.id == id } }
    fun stage(id: String) = synchronized(pending) { progress.entries.lastOrNull { it.key.id == id }?.value.orEmpty() }
    /** The optional extra guide link failed, in plain words; a refused link usually needs a VPN or has expired. */
    internal fun guideLinkProblem(failure: Throwable): String {
        val message = SourceErrors.message(failure)
        return if (message.contains("HTTP 401") || message.contains("HTTP 403")) "Guide link refused access · it may need your VPN, or it has expired · your provider's own guide is used"
        else "Guide link: $message"
    }
    fun request(context: Context, source: Source, playlist: Boolean, epg: Boolean, done: (Result) -> Unit): Boolean {
        synchronized(pending) { pending[source]?.let { if (it.size < 8) it.add(done); return false }; pending[source] = mutableListOf(done); progress[source] = "Refreshing in background…" }
        val app = context.applicationContext
        worker.execute {
            val store = SecureStore(app)
            fun stage(text: String) { synchronized(pending) { progress[source] = text } }
            val result = runCatching {
                var cached = store.cachedLineup(source) ?: Guide.EMPTY
                var changed = false; val errors = mutableListOf<String>()
                if (playlist || cached.channels.isEmpty() || !store.epgMappingReady(source)) {
                    runCatching {
                        stage("Downloading playlist…")
                        val lineup = if (source.kind == "xtream") {
                            // A lineup read from the backup server plays from it too, until the main server answers again.
                            Importers.withBackup(source) { Importers.xtream(it) }
                        } else {
                            // Keep provider URLs in memory and exclude parser work from the socket budget.
                            Network.consume(source.url, source.allowHttp, networkTimeOnly = true, deadlineMs = Network.LARGE_DEADLINE_MS, stallBytes = Network.STALL_BYTES) { input ->
                                Importers.m3u(input.bufferedReader(Charsets.UTF_8), source.allowHttp)
                            }
                        }
                        require(lineup.channels.isNotEmpty()) { "The provider returned an empty playlist" }
                        // Source edits/removal must invalidate an in-flight response.
                        require(store.sources().any { it == source })
                        cached = Guide(lineup.channels, emptyMap(), lineup.categoryOrder)
                        store.saveLineup(source, cached, lineup.epgUrl); store.markArchiveMetadataAttempted(source); store.markPlaylistRefreshed(source); changed = true
                    }.onFailure { errors.add("Playlist: ${SourceErrors.message(it)}") }
                }
                val savedStamp = store.programmesStamp(source)
                val saved = runCatching { store.cachedProgrammes(source) }.getOrDefault(emptyMap())
                var programmes = saved
                if (epg && cached.channels.isNotEmpty()) {
                    runCatching {
                        stage("Updating programme guide…")
                        // The playlist's own guide. A guide link from an older Spare was saved in its place; it is replaced
                        // with the playlist's guide on the next playlist download.
                        val own = store.guideUrl(source).takeIf { it != source.epgUrl }.orEmpty().ifBlank { if (source.kind == "xtream") Importers.endpoint(source, "xmltv.php") else "" }
                        val scratch = java.io.File(app.cacheDir, "guide-download/guide.xml")
                        fun read(url: String, channels: List<Channel>, from: Source, budget: Int) = FullEpg.load(from, channels, url, scratch, budget) { stage(it) }
                        var linkFailure: Throwable? = null; var ownFailure: Throwable? = null
                        val linked = if (source.epgUrl.isBlank()) emptyMap() else runCatching { read(source.epgUrl, cached.channels, source, ProgrammeBudget.MAX) }
                            .onFailure { linkFailure = it }.getOrDefault(emptyMap())
                        // A guide link wins where it has a channel and the playlist's own guide fills the channels it lacks.
                        // When the link fails, its saved programmes stay and only channels with nothing ahead are filled.
                        // Removing the link returns to the playlist's guide alone.
                        val started = System.currentTimeMillis()
                        val missing = cached.channels.filter { channel -> val key = channel.guideId.ifBlank { channel.id }
                            key !in linked && (linkFailure == null || saved[key].orEmpty().none { it.end > started }) }
                        val room = ProgrammeBudget.MAX - linked.values.sumOf { it.size }
                        val provided = if (own.isBlank() || missing.isEmpty() || room <= 0) emptyMap() else {
                            if (source.epgUrl.isNotBlank()) stage(FILLING)
                            runCatching { read(own, missing, source.copy(epgUrl = ""), room) }.onFailure { ownFailure = it }.getOrDefault(emptyMap())
                        }
                        val fullFailure = linkFailure ?: ownFailure
                        val full = provided + linked
                        if (full.isNotEmpty() || source.kind == "xtream") linkFailure?.let { errors.add(guideLinkProblem(it)) }
                        if (full.isNotEmpty()) programmes = saved + full
                        else if (source.kind == "xtream") {
                            // Unsupported XMLTV never blocks browsing: the visible guide still uses short EPG.
                            // Keep scheduled fallback work bounded instead of querying the entire playlist.
                            stage("Updating recently watched channels…")
                            val wanted = (listOf(store.last(source)) + store.recent(source) + store.favorites(source)).toSet()
                            val seed = !store.fullEpgAttempted(source)
                            val at = System.currentTimeMillis()
                            val targets = (cached.channels.filter { it.id in wanted } + cached.channels.filter { it.id in saved.keys }.take(4) + cached.channels.take(4)).distinctBy { it.id }
                                .filter { channel -> !seed || saved[channel.guideId.ifBlank { channel.id }].orEmpty().none { at >= it.start && at < it.end } }.take(8)
                            val updated = linkedMapOf<String, List<Programme>>(); var failure: Throwable? = null
                            targets.forEach { channel -> runCatching { XtreamEpg.load(source, channel, 24, timeoutMs = 6000) }.onSuccess { if (it.isNotEmpty()) updated[channel.guideId.ifBlank { channel.id }] = it }.onFailure { failure = it } }
                            if (updated.isEmpty() && failure != null) throw failure
                            programmes = saved + updated
                        } else if (fullFailure != null) throw fullFailure
                        // Retain archive history and any visible-channel data saved during the download.
                        val latest = if (store.programmesStamp(source) == savedStamp) saved else runCatching { store.cachedProgrammes(source) }.getOrDefault(saved)
                        val now = System.currentTimeMillis()
                        val days = HashMap<String, Int>()
                        cached.channels.forEach { channel -> val key = channel.guideId.ifBlank { channel.id }; days[key] = maxOf(days[key] ?: 0, channel.catchupDays) }
                        programmes = latest + programmes.mapValues { (key, entries) -> GuideHistory.merge(latest[key].orEmpty(), entries, days[key] ?: 0, now) }
                        require(store.sources().any { it == source })
                        store.cacheProgrammes(source, programmes, System.currentTimeMillis()); store.markEpgRefreshed(source)
                    }.onFailure { errors.add("EPG: ${SourceErrors.message(it)}") }
                    if (store.epgMappingReady(source)) store.markFullEpgAttempted(source)
                }
                Result(cached.takeIf { it.channels.isNotEmpty() }?.copy(programmes = programmes), errors.joinToString(" · "), changed)
            }.getOrElse { Result(null, SourceErrors.message(it)) }
            store.refreshError(source, result.error)
            val callbacks = synchronized(pending) { progress.remove(source); pending.remove(source).orEmpty() }
            handler.post { RefreshJobs.configure(app, store.sources()); listeners.values.toList().forEach { it(source, result) }; callbacks.forEach { it(result) } }
        }
        return true
    }
}
