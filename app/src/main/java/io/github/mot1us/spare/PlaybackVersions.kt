package io.github.mot1us.spare

import org.json.JSONArray
import org.json.JSONObject

/** A link lives only as long as the chooser. Keep the server report separate until a copy is selected. */
internal class PlaybackCopy(val item: OnDemand, val source: String, val quality: String,
    val report: Jellyfin.Report? = null, val caution: Boolean = false) {
    val key = VersionMemory.key(item, report)

    companion object {
        /** Never guess between remakes, conflicting identifiers or truncated undated search results. */
        fun match(probe: OnDemand, results: List<OnDemand>): OnDemand? =
            SearchTitles.Matches(SearchTitles.server(results)).owner(probe, complete = results.size < 40)
        fun episode(probe: OnDemand, results: List<OnDemand>): OnDemand? {
            if (probe.season <= 0 || probe.episode <= 0) return null
            return results.singleOrNull { it.kind == "episode" && it.season == probe.season && it.episode == probe.episode }
        }
    }
}

/** An encrypted, bounded list of outcomes on this TV. Never persist a playback URL or a server session. */
internal class VersionMemory {
    companion object {
        const val FILE = "playback-versions.enc"
        const val SUCCESS_MS = 30L * 24 * 60 * 60 * 1000
        const val FAILURE_MS = 30L * 60 * 1000
        fun key(item: OnDemand, report: Jellyfin.Report?): String =
            key(item.playlistId, item.id, if (Jellyfin.native(item.id) != null) report?.version.orEmpty() else "")
        fun key(source: String, item: String, version: String = "") =
            "${source.length}:$source${item.length}:$item$version"
    }
    private val results = LinkedHashMap<String, Long>()
    // Positive timestamps mean sustained playback. A short penalty lets a temporarily bad host recover.
    @Synchronized fun outcome(key: String, now: Long = System.currentTimeMillis()): Int {
        val at = results[key] ?: return 0
        val age = now - kotlin.math.abs(at)
        return when {
            at > 0 && age in 0 until SUCCESS_MS -> 1
            at < 0 && age in 0 until FAILURE_MS -> -1
            else -> 0
        }
    }
    @Synchronized fun record(key: String, good: Boolean, now: Long = System.currentTimeMillis()) {
        results.remove(key)
        results[key] = if (good) now else -now
        while (results.size > 160) results.remove(results.keys.first())
    }
    @Synchronized fun bytes(): ByteArray {
        val data = JSONArray()
        results.forEach { (id, at) -> data.put(JSONObject().put("key", id).put("at", at)) }
        return data.toString().toByteArray()
    }
    @Synchronized fun restore(data: ByteArray?) {
        if (data == null) return
        val list = JSONArray(String(data, Charsets.UTF_8))
        for (i in maxOf(0, list.length() - 160) until list.length()) {
            val obj = list.optJSONObject(i) ?: continue
            val id = obj.optString("key")
            if (id.length in 1..512 && !results.containsKey(id)) results[id] = obj.optLong("at")
        }
    }

    /** Quality order is the tie-breaker. Keep Dolby Vision-only files behind usable SDR/HDR copies. */
    fun playlists(items: List<OnDemand>, dolby: Boolean, owner: String = ""): List<OnDemand> {
        val now = System.currentTimeMillis()
        // A player's outcome can change on the UI thread while the catalog worker sorts.
        // Score each copy once, so comparisons stay consistent throughout the sort.
        return MovieVersions.order(items, dolby).map { item ->
            val score = if (!dolby && MovieVersions.label(item.title).dolbyVision) -2
                else outcome(key(item.playlistId.ifBlank { owner }, item.id), now)
            item to score
        }.sortedByDescending { it.second }.map { it.first }
    }
    fun server(server: Source, item: OnDemand, playable: List<Jellyfin.Version>): List<Jellyfin.Version> {
        val now = System.currentTimeMillis()
        // AIOStreams already applies the user's filters and quality ordering. Preserve that order for ties.
        return playable.map { it to outcome(key(server.id, item.id, it.id), now) }
            .sortedByDescending { it.second }.map { it.first }
    }
    fun preferPlaylist(server: Source, item: OnDemand, first: Jellyfin.Version?, backup: OnDemand?, dolby: Boolean): Boolean {
        backup ?: return false
        if (first == null) return true
        if (!dolby && MovieVersions.label(backup.title).dolbyVision) return false
        return outcome(key(backup, null)) > outcome(key(server.id, item.id, first.id))
    }
}
