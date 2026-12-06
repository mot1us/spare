package io.github.mot1us.spare

/** Immutable lookup built off-thread; category changes do not scan every provider's channels. */
class GuideChannelIndex {
    private data class Index(val channels: List<Channel>, val groups: Map<String, List<Channel>>, val playlists: Map<String, List<Channel>>, val byId: Map<String, Channel>)
    @Volatile private var index: Index? = null
    fun prepare(channels: List<Channel>, legacy: String) {
        if (index?.channels === channels) return
        index = Index(channels, channels.groupBy { it.group }, channels.groupBy { it.playlistId.ifBlank { legacy } }, HashMap<String, Channel>(channels.size + channels.size / 3 + 1).apply {
            for (channel in channels) putIfAbsent(channel.id, channel)
        })
    }
    fun candidates(channels: List<Channel>, playlist: String?, group: String?): List<Channel> {
        val ready = index?.takeIf { it.channels === channels } ?: return channels
        return when { group != null -> ready.groups[group].orEmpty(); playlist != null -> ready.playlists[playlist].orEmpty(); else -> channels }
    }
    fun contains(channels: List<Channel>, id: String) = find(channels, id) != null
    fun find(channels: List<Channel>, id: String?): Channel? {
        if (id.isNullOrEmpty()) return null
        val ready = index
        return if (ready != null && ready.channels === channels) ready.byId[id] else channels.firstOrNull { it.id == id }
    }
    /** Use the off-thread index for details. During a refresh retain only the requested channels. */
    fun recent(channels: List<Channel>, ids: List<String>): List<Channel> {
        if (ids.isEmpty()) return emptyList()
        val ready = index
        if (ready != null && ready.channels === channels) return ids.mapNotNull(ready.byId::get)
        val wanted = ids.toHashSet()
        val found = HashMap<String, Channel>(wanted.size)
        for (channel in channels) if (wanted.remove(channel.id)) {
            found[channel.id] = channel
            if (wanted.isEmpty()) break
        }
        return ids.mapNotNull(found::get)
    }
}
