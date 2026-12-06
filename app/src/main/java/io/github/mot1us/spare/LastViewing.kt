package io.github.mot1us.spare

import org.json.JSONObject

/** Local to this TV. Never save a resolved server URL, token, or play session. */
internal class LastViewing(val source: String, val account: String, val channel: String = "", val name: String = "",
    val item: OnDemand? = null, val position: Long = 0, val paused: Boolean = false, val version: String = "",
    val server: String = "", val serverAccount: String = "", val serverItem: String = "") {
    fun belongsTo(owner: Source) = owner.enabled && owner.id == source && account == owner.providerKey()
    fun matchesServer(owner: Source) = owner.enabled && owner.id == server && serverAccount == owner.providerKey()
    fun live(entries: List<Channel>): Channel? {
        if (channel.isEmpty()) return null
        return entries.firstOrNull { !it.media && it.nativeId == channel }
            ?: name.takeIf(String::isNotBlank)?.let { saved -> entries.singleOrNull { !it.media && it.name.equals(saved, true) } }
    }
    fun save(store: SecureStore) {
        val value = JSONObject().put("owner", source).put("account", account).put("channel", channel).put("name", name)
            .put("position", position).put("paused", paused).put("version", version).put("server", server)
            .put("serverAccount", serverAccount).put("serverItem", serverItem)
        item?.let { value.put("item", it.json()) }
        store.write(FILE, value.toString().toByteArray())
    }
    companion object {
        const val FILE = "last-viewing.enc"
        fun live(owner: Source, channel: Channel) = LastViewing(owner.id, owner.providerKey(), channel.nativeId, channel.name)
        fun title(owner: Source, item: OnDemand, position: Long, paused: Boolean, report: Jellyfin.Report?): LastViewing {
            val server = report?.server
            val clean = item.copy(url = if (Jellyfin.native(item.id) == null) item.url else "",
                poster = "", backdrop = "", description = "", cast = "", episodeStill = "")
            return LastViewing(owner.id, owner.providerKey(), item = clean, position = position.coerceAtLeast(0),
                paused = paused, version = report?.version.orEmpty(), server = server?.id.orEmpty(),
                serverAccount = server?.providerKey().orEmpty(), serverItem = report?.item.orEmpty())
        }
        fun read(store: SecureStore): LastViewing? {
            val value = JSONObject(String(store.read(FILE) ?: return null, Charsets.UTF_8))
            return LastViewing(value.getString("owner"), value.getString("account"), value.optString("channel"),
                value.optString("name"), value.optJSONObject("item")?.let(OnDemand::from), value.optLong("position").coerceAtLeast(0),
                value.optBoolean("paused"), value.optString("version"), value.optString("server"),
                value.optString("serverAccount"), value.optString("serverItem"))
        }
    }
}
