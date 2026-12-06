package io.github.mot1us.spare

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import androidx.core.content.edit
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

class SecureStore(private val context: Context) {
    private val preferences = context.getSharedPreferences("view-state", Context.MODE_PRIVATE)
    var localLocation: String
        get() = preferences.getString("local-location", "").orEmpty()
        set(value) { preferences.edit { putString("local-location", LocalRegions.saved(value)) } }
    var guideOpacity: Int
        get() = preferences.getInt("guide-opacity", DEFAULT_GUIDE_OPACITY).coerceIn(-1, 100)
        set(value) { preferences.edit { putInt("guide-opacity", value.coerceIn(-1, 100)) } }
    var customAccent: Int
        get() = preferences.getInt("theme-accent", 0)
        set(value) { preferences.edit { putInt("theme-accent", value) } }
    var customBackground: Int
        get() = preferences.getInt("theme-background", -1).coerceIn(-1, 0xFFFFFF)
        set(value) { preferences.edit { putInt("theme-background", value.coerceIn(-1, 0xFFFFFF)) } }
    var cornerRadius: Int
        get() = preferences.getInt("theme-corner", -1).coerceIn(-1, 20)
        set(value) { preferences.edit { putInt("theme-corner", value.coerceIn(-1, 20)) } }
    var borderWidth: Int
        get() = preferences.getInt("theme-border", -1).coerceIn(-1, 3)
        set(value) { preferences.edit { putInt("theme-border", value.coerceIn(-1, 3)) } }
    var guideTextScale: Int
        get() = preferences.getInt("guide-text-scale", 100).coerceIn(85, 120)
        set(value) { preferences.edit { putInt("guide-text-scale", value.coerceIn(85, 120)) } }
    var guideRowHeight: Int
        get() = preferences.getInt("guide-row-height", 32).coerceIn(28, 44)
        set(value) { preferences.edit { putInt("guide-row-height", value.coerceIn(28, 44)) } }
    var guideRowGap: Int
        get() = preferences.getInt("guide-row-gap", 3).coerceIn(2, 8)
        set(value) { preferences.edit { putInt("guide-row-gap", value.coerceIn(2, 8)) } }
    private val key: SecretKey by lazy { synchronized(keyLock) {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey("spare-v1", null) as? SecretKey) ?: KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
            init(KeyGenParameterSpec.Builder("spare-v1", KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
        }.generateKey()
    } }
    /** Large caches use a random data key wrapped once by the Android Keystore key. Keystore AES over tens of megabytes
     * is very slow on TV hardware; the unwrapped key lets the normal, hardware-accelerated provider do the bulk work. */
    private val dataKey: SecretKey by lazy { synchronized(keyLock) {
        val file = AtomicFile(File(context.filesDir, "datakey.bin"))
        val existing = if (file.baseFile.exists()) runCatching {
            val bytes = file.openRead().use { it.readBytes() }
            require(bytes.size == 1 + 12 + 32 + 16 && bytes[0] == 1.toByte())
            val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, bytes.copyOfRange(1, 13))) }
            SecretKeySpec(cipher.doFinal(bytes, 13, bytes.size - 13), "AES")
        }.getOrNull() else null
        existing ?: run {
            val raw = ByteArray(32).also(java.security.SecureRandom()::nextBytes)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, key) }
            val output = file.startWrite()
            try { output.write(byteArrayOf(1)); output.write(cipher.iv); output.write(cipher.doFinal(raw)); file.finishWrite(output) }
            catch (e: Exception) { file.failWrite(output); throw e }
            SecretKeySpec(raw, "AES")
        }
    } }
    /** Seal one small value (a catalog row or label set) with the data key; IV travels in front of the ciphertext. */
    fun seal(plain: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, dataKey) }
        return cipher.iv + cipher.doFinal(plain)
    }
    fun open(sealed: ByteArray): ByteArray {
        require(sealed.size >= 28)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.DECRYPT_MODE, dataKey, GCMParameterSpec(128, sealed, 0, 12)) }
        return cipher.doFinal(sealed, 12, sealed.size - 12)
    }
    /** The saved-category database; deleted with the rest of a provider's cache. */
    val catalogDb: CatalogDb get() = CatalogDb.get(context)
    fun write(name: String, bytes: ByteArray) = synchronized(fileLock(name)) {
        require(name.matches(Regex("[a-zA-Z0-9_.-]+")))
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, dataKey) }
        val file = AtomicFile(File(context.filesDir, name)); val output = file.startWrite()
        try { output.write(byteArrayOf(2)); output.write(cipher.iv); output.write(cipher.doFinal(bytes)); file.finishWrite(output) }
        catch (e: Exception) { file.failWrite(output); throw e }
    }
    private fun writeEncrypted(name: String, body: (java.io.OutputStream) -> Unit) = synchronized(fileLock(name)) {
        require(name.matches(Regex("[a-zA-Z0-9_.-]+")))
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, dataKey) }
        val file = AtomicFile(File(context.filesDir, name))
        val output = file.startWrite()
        try {
            output.write(byteArrayOf(2)); output.write(cipher.iv)
            val sink = object : java.io.OutputStream() {
                override fun write(value: Int) = write(byteArrayOf(value.toByte()), 0, 1)
                override fun write(bytes: ByteArray, offset: Int, length: Int) { cipher.update(bytes, offset, length)?.let(output::write) }
                override fun flush() = output.flush()
            }
            body(sink)
            output.write(cipher.doFinal())
            file.finishWrite(output)
        } catch (e: Exception) { file.failWrite(output); throw e }
    }
    fun read(name: String): ByteArray? = synchronized(fileLock(name)) {
        require(name.matches(Regex("[a-zA-Z0-9_.-]+")))
        val file = AtomicFile(File(context.filesDir, name))
        if (!file.baseFile.exists()) return@synchronized null
        val bytes = file.openRead().use { Network.readLimited(it, 128 * 1024 * 1024) }
        require(bytes.size >= 29 && (bytes[0] == 1.toByte() || bytes[0] == 2.toByte()))
        val legacy = bytes[0] == 1.toByte()
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(Cipher.DECRYPT_MODE, if (legacy) key else dataKey, GCMParameterSpec(128, bytes.copyOfRange(1, 13)))
        }
        val decryptBegan = Timings.now()
        val plain = cipher.doFinal(bytes, 13, bytes.size - 13)
        if (bytes.size > 256 * 1024) Timings.since("Decrypt ${name.substringBefore('-').substringBefore('.')}", decryptBegan)
        // Rewrite Keystore-encrypted files once so every later read uses the fast key. Cached posters are read
        // by several threads at once, and each Keystore call is a slow cross-process request.
        if (legacy) runCatching { write(name, plain) }
        plain
    }
    fun delete(name: String) = synchronized(fileLock(name)) {
        require(name.matches(Regex("[a-zA-Z0-9_.-]+")))
        val base = File(context.filesDir, name)
        AtomicFile(base).delete()
        // AtomicFile ignores File.delete failures. Do not unlock an edited account's
        // cache while an old base, pending write or recoverable backup still exists.
        if (listOf("", ".new", ".bak").any { File(base.path + it).exists() })
            throw java.io.IOException("Encrypted cache could not be removed")
    }
    private fun encryptedNames(): Set<String> {
        val files = context.filesDir.listFiles() ?: throw java.io.IOException("Encrypted cache directory is unavailable")
        // An interrupted write may leave only its sidecar; prune its base name too.
        return files.map { it.name.removeSuffix(".new").removeSuffix(".bak") }.filter { it.endsWith(".enc") }.toSet()
    }
    fun pruneCatalog(prefix: String, keep: Set<String>) {
        require(prefix.matches(Regex("catalog-[a-zA-Z0-9_-]+-")))
        encryptedNames().filter { it.startsWith(prefix) && it !in keep }.forEach(::delete)
    }
    private fun pruneProviderFiles(prefix: String) {
        require(prefix.matches(Regex("(?:watch|library-favorites|library-followed|library-categories)-[a-zA-Z0-9_-]+-")))
        encryptedNames().filter { it.startsWith(prefix) }.forEach(::delete)
    }
    fun sources(): List<Source> = (read("sources.enc")?.let { bytes ->
        val array = JSONArray(bytes.toString(Charsets.UTF_8)); List(array.length()) { Source.from(array.getJSONObject(it)) }
    } ?: emptyList()).also(Network::useSources)
    fun saveSources(sources: List<Source>) { Network.useSources(sources); write("sources.enc", JSONArray(sources.map { it.json() }).toString().toByteArray()) }
    /** Jellyfin servers for Library (see [Jellyfin]): kept apart from playlists, so they never join the live lineup. */
    fun jellyfinServers(): List<Source> = runCatching { read("jellyfin-servers.enc")?.let { bytes ->
        val array = JSONArray(bytes.toString(Charsets.UTF_8)); List(array.length()) { Source.from(array.getJSONObject(it)) }.filter { it.kind == Jellyfin.KIND }.take(4)
    } }.getOrNull() ?: emptyList()
    fun saveJellyfinServers(servers: List<Source>) { if (servers.isEmpty()) delete("jellyfin-servers.enc") else write("jellyfin-servers.enc", JSONArray(servers.take(4).map { it.json() }).toString().toByteArray()) }
    /** This installation's ID for Jellyfin servers, so each lists Spare as one device. */
    val jellyfinDevice: String get() = preferences.getString("jellyfin-device", null)?.takeIf { it.matches(Regex("[a-f0-9-]{36}")) }
        ?: java.util.UUID.randomUUID().toString().also { preferences.edit { putString("jellyfin-device", it) } }
    fun cache(source: Source, guide: Guide) { saveLineup(source, guide); cacheProgrammes(source, guide.programmes, System.currentTimeMillis()) }
    fun saveLineup(source: Source, guide: Guide, url: String = guideUrl(source)) {
        synchronized(cacheLock) {
            if (!providerCurrent(source)) return

        write("lineup-${source.id}.enc", GuideDisk.lineupBytes(guide))
        preferences.edit { putBoolean("epg-mapping-${source.id}", true) }
        if (guide.channels.isNotEmpty() && guide.channels.all { it.archiveMetadataKnown }) preferences.edit { putBoolean("archive-metadata-${source.id}", true) }
        if (url.isNotBlank()) write("guide-url-${source.id}.enc", url.toByteArray())
            }
    }
    fun archiveMetadataReady(source: Source) = source.kind != "xtream" || preferences.getBoolean("archive-metadata-${source.id}", false)
    fun markArchiveMetadataAttempted(source: Source) { if (providerCurrent(source)) preferences.edit { putBoolean("archive-metadata-${source.id}", true) } }
    fun guideUrl(source: Source) = synchronized(cacheLock) {
        if (!providerCurrent(source)) "" else runCatching { read("guide-url-${source.id}.enc")?.toString(Charsets.UTF_8).orEmpty() }.getOrDefault("")
    }
    fun cachedLineup(source: Source): Guide? {
        val saved = synchronized(cacheLock) {
            if (!providerCurrent(source)) return null
            read("lineup-${source.id}.enc")?.let { it to false } ?: read("cache-${source.id}.enc")?.let { it to true }
        } ?: return null
        // Parse outside the account-transition lock; a large guide must not hold up UI binding.
        val parseBegan = Timings.now()
        // A lineup still saved as JSON by an older version is saved again in the compact form, once.
        val json = saved.first.firstOrNull() == '{'.code.toByte()
        return GuideDisk.lineup(saved.first).also { Timings.since("Parse lineup", parseBegan) }.also { if (saved.second || json) saveLineup(source, it) }
    }
    fun cachedProgrammes(source: Source): Map<String, List<Programme>> {
        val saved = synchronized(cacheLock) {
            if (!providerCurrent(source)) return emptyMap()
            read("epg-${source.id}.enc")?.let { it to false } ?: read("cache-${source.id}.enc")?.let { it to true }
        } ?: return emptyMap()
        val parseBegan = Timings.now()
        val entries = GuideDisk.programmes(saved.first).also { Timings.since("Parse guide", parseBegan) }
        if (saved.second) {
            cacheProgrammes(source, entries, System.currentTimeMillis())
            synchronized(cacheLock) {
                if (providerCurrent(source) && File(context.filesDir, "lineup-${source.id}.enc").exists()) delete("cache-${source.id}.enc")
            }
        }
        return entries
    }
    fun programmesStamp(source: Source) = preferences.getLong("epg-cache-${source.id}", 0)
    fun cacheProgrammes(source: Source, programmes: Map<String, List<Programme>>, observedAt: Long) = synchronized(cacheLock) {
        if (!providerCurrent(source)) return@synchronized
        if (observedAt >= preferences.getLong("epg-cache-${source.id}", 0)) {
            writeEncrypted("epg-${source.id}.enc") { output ->
                val writer = android.util.JsonWriter(java.io.BufferedWriter(java.io.OutputStreamWriter(output, Charsets.UTF_8), 16384))
                GuideDisk.writeProgrammes(writer, programmes); writer.flush()
            }
            preferences.edit { putLong("epg-cache-${source.id}", observedAt) }
        }
    }
    fun cached(source: Source): Guide? = cachedLineup(source)?.copy(programmes = cachedProgrammes(source))
    // Before 0.62.0 the channel list was manual unless changed, so categories went stale (a Halloween category in
    // December). The schedule moved to a new key: an old manual setting becomes the daily default, a chosen interval stays.
    fun refreshPolicy(source: Source) = RefreshPolicy(
        if (preferences.contains("playlist-update-hours-${source.id}")) preferences.getInt("playlist-update-hours-${source.id}", RefreshPolicy.PLAYLIST_HOURS)
        else preferences.getInt("playlist-hours-${source.id}", 0).takeIf { it > 0 } ?: RefreshPolicy.PLAYLIST_HOURS,
        preferences.getInt("epg-hours-${source.id}", RefreshPolicy.EPG_HOURS), preferences.getBoolean("playlist-launch-${source.id}", false), preferences.getBoolean("epg-launch-${source.id}", false))
    fun setRefreshPolicy(source: Source, policy: RefreshPolicy) { preferences.edit {
        putInt("playlist-update-hours-${source.id}", policy.playlistHours); putInt("epg-hours-${source.id}", policy.epgHours)
        putBoolean("playlist-launch-${source.id}", policy.playlistOnLaunch); putBoolean("epg-launch-${source.id}", policy.epgOnLaunch)
    } }
    fun epgRefreshed(source: Source) = preferences.getLong("epg-refreshed-${source.id}", 0)
    fun epgMappingReady(source: Source) = source.kind != "xtream" || preferences.getBoolean("epg-mapping-${source.id}", false)
    fun fullEpgAttempted(source: Source) = preferences.getBoolean("epg-full-attempt-${source.id}", false)
    fun markFullEpgAttempted(source: Source) { if (providerCurrent(source)) preferences.edit { putBoolean("epg-full-attempt-${source.id}", true) } }
    fun markEpgRefreshed(source: Source) = synchronized(cacheLock) { if (providerCurrent(source)) preferences.edit { putLong("epg-refreshed-${source.id}", System.currentTimeMillis()) } }
    fun refreshError(source: Source) = preferences.getString("refresh-error-${source.id}", "").orEmpty()
    fun refreshError(source: Source, value: String) = synchronized(cacheLock) { if (providerCurrent(source)) preferences.edit { putString("refresh-error-${source.id}", value.take(600)) } }
    companion object { /** The guide sits over the playing channel at half opacity unless the viewer chooses otherwise. */ const val DEFAULT_GUIDE_OPACITY = 50
        /** Every league Spare offered before fight promotions, for TVs that chose leagues before [addNewSportsLeagues] existed. */
        internal val LEAGUES_BEFORE_FIGHTS = setOf("NFL", "MLB", "NBA", "NHL", "EPL", "MLS", "UCL", "NCAAF", "NCAAM", "NCAAW", "NCAABSB"); private val cacheLock = Any(); private val keyLock = Any(); private val fileLocks = Array(64) { Any() }; private fun fileLock(name: String) = fileLocks[(name.hashCode() and Int.MAX_VALUE) % fileLocks.size] }
    fun catalog(source: Source, kind: String): Pair<Long, List<OnDemand>>? {
        require(kind in setOf("movie", "series"))
        val bytes = synchronized(cacheLock) { if (providerCurrent(source)) read("library-${source.id}-$kind.enc") else null } ?: return null
        val root = JSONObject(bytes.toString(Charsets.UTF_8)); val entries = root.getJSONArray("entries")
        require(entries.length() <= Importers.MAX_CHANNELS)
        return root.getLong("updated") to List(entries.length()) { OnDemand.from(entries.getJSONObject(it)) }
    }
    fun cacheCatalog(source: Source, kind: String, entries: List<OnDemand>) = synchronized(cacheLock) {
        require(kind in setOf("movie", "series"))
        if (!providerCurrent(source)) return@synchronized
        write("library-${source.id}-$kind.enc", JSONObject().put("updated", System.currentTimeMillis()).put("entries", JSONArray(entries.map { it.json() })).toString().toByteArray())
        preferences.edit { putInt("catalog-schema-${source.id}-$kind", 2) }
    }
    @Synchronized fun watchProgress(source: Source): List<WatchProgress> = providerRead("watch", source)?.let { bytes ->
        val entries = JSONArray(bytes.toString(Charsets.UTF_8)); require(entries.length() <= 100)
        List(entries.length()) { WatchProgress.from(entries.getJSONObject(it)) }
    }.orEmpty()
    @Synchronized fun saveWatchProgress(source: Source, item: OnDemand, position: Long, duration: Long, ended: Boolean = false) {
        val entries = runCatching { watchProgress(source) }.getOrDefault(emptyList()).filter { it.item.id != item.id }.toMutableList()
        if (!ended && position >= 10000 && (duration <= 0 || position < duration - 30000)) entries.add(WatchProgress(item, position, duration.coerceAtLeast(0), System.currentTimeMillis()))
        write(providerFile("watch", source), JSONArray(entries.takeLast(100).map { it.json() }).toString().toByteArray())
        if (item.kind == "episode" && (ended || duration > 0 && position >= maxOf(10000L, duration - 30000L)))
            editLibraryFavorites(source) { it.completed(listOf(item.id)) }
    }
    @Synchronized fun libraryFavorites(source: Source): LibraryFavorites = providerRead("library-favorites", source)?.let { LibraryFavorites.from(JSONObject(it.toString(Charsets.UTF_8))) } ?: LibraryFavorites()
    @Synchronized fun editLibraryFavorites(source: Source, change: (LibraryFavorites) -> LibraryFavorites): LibraryFavorites {
        val before = libraryFavorites(source); val next = change(before)
        if (next != before) write(providerFile("library-favorites", source), next.json().toString().toByteArray())
        return next
    }
    /** Series you have started, tracked for Up next like Watchlist series (same model, separate file). */
    @Synchronized fun followedSeries(source: Source): LibraryFavorites = providerRead("library-followed", source)?.let { LibraryFavorites.from(JSONObject(it.toString(Charsets.UTF_8))) } ?: LibraryFavorites()
    @Synchronized fun editFollowedSeries(source: Source, change: (LibraryFavorites) -> LibraryFavorites): LibraryFavorites {
        val before = followedSeries(source); val next = change(before)
        if (next != before) write(providerFile("library-followed", source), next.json().toString().toByteArray())
        return next
    }
    /** Preserve user preferences, but never reuse derived data from a different server/account. */
    fun bindProvider(source: Source): Boolean = synchronized(cacheLock) {
        val key = "provider-identity-${source.id}"; val value = source.providerKey(); val old = preferences.getString(key, null)
        val changed = old != null && old != value
        preferences.edit {
            if (!preferences.contains("legacy-provider-${source.id}")) putString("legacy-provider-${source.id}", old ?: value)
            putString(key, value)
            if (changed) {
                // File cleanup stays on the worker. Until it finishes, neither an old
                // response nor the new account may read or overwrite these shared names.
                putBoolean("provider-cache-pending-${source.id}", true)
                listOf("video-info", "unavailable", "last", "previous", "recent", "playlist-refreshed", "epg-refreshed", "epg-cache", "epg-mapping", "epg-full-attempt", "refresh-error", "archive-metadata", "library-metadata", "provider-quality").forEach { remove("$it-${source.id}") }
            }
        }
        // A process can exit after binding but before its worker deletes old files.
        changed || preferences.getBoolean("provider-cache-pending-${source.id}", false)
    }
    private fun providerCurrent(source: Source) = preferences.getString("provider-identity-${source.id}", source.providerKey()) == source.providerKey() &&
        !preferences.getBoolean("provider-cache-pending-${source.id}", false)
    fun invalidateProviderFiles(source: Source) = synchronized(cacheLock) {
        // An obsolete or repeated cleanup must not delete the replacement account's cache.
        if (preferences.getString("provider-identity-${source.id}", null) != source.providerKey() ||
            !preferences.getBoolean("provider-cache-pending-${source.id}", false)) return@synchronized
        pruneCatalog("catalog-${source.id}-", emptySet()); runCatching { catalogDb.deleteSource(source.id) }
        pruneProviderFiles("library-categories-${source.id}-")
        listOf("cache-${source.id}.enc", "lineup-${source.id}.enc", "epg-${source.id}.enc", "local-matches-${source.id}.enc", "guide-url-${source.id}.enc", "sports-replays-${source.id}.enc", "library-${source.id}-movie.enc", "library-${source.id}-series.enc").forEach(::delete)
        preferences.edit { remove("provider-cache-pending-${source.id}") }
    }
    private fun providerFile(prefix: String, source: Source) = "$prefix-${source.id}-${source.providerKey().take(16)}.enc"
    fun legacyProviderMatches(source: Source) = preferences.getString("legacy-provider-${source.id}", source.providerKey()) == source.providerKey()
    private fun providerRead(prefix: String, source: Source): ByteArray? = read(providerFile(prefix, source)) ?: if (legacyProviderMatches(source)) read("$prefix-${source.id}.enc") else null
    fun removeCache(source: Source) = synchronized(cacheLock) {
        // Keep a non-secret tombstone: removing the identity would make a late
        // background writer look like a never-bound source and recreate deleted data.
        preferences.edit { putString("provider-identity-${source.id}", "") }
        pruneCatalog("catalog-${source.id}-", emptySet()); catalogDb.deleteSource(source.id)
        pruneProviderFiles("watch-${source.id}-"); pruneProviderFiles("library-favorites-${source.id}-"); pruneProviderFiles("library-followed-${source.id}-"); pruneProviderFiles("library-categories-${source.id}-")
        delete("cache-${source.id}.enc")
        delete("sports-replays-${source.id}.enc")
        listOf("lineup-${source.id}.enc", "local-matches-${source.id}.enc", "epg-${source.id}.enc", "guide-url-${source.id}.enc", "library-${source.id}-movie.enc", "library-${source.id}-series.enc", "watch-${source.id}.enc", "library-favorites-${source.id}.enc").forEach { delete(it) }
        preferences.edit { listOf("provider-cache-pending", "legacy-provider", "min-height", "sixty", "excluded-fps", "groups", "stream-format", "video-info", "unavailable", "favorites", "last", "previous", "category-order", "playlist-refreshed", "channel-captions", "library-metadata", "provider-quality", "archive-metadata", "recent", "playlist-hours", "playlist-update-hours", "epg-hours", "epg-refreshed", "epg-cache", "epg-mapping", "epg-full-attempt", "epg-full-window", "playlist-launch", "epg-launch", "refresh-error").forEach { remove("$it-${source.id}") } }
    }
    fun filters(source: Source) = GuideFilters(groups = preferences.getStringSet("groups-${source.id}", emptySet()).orEmpty().toSet())
    fun setFilters(source: Source, value: GuideFilters) { preferences.edit { putStringSet("groups-${source.id}", value.groups) } }
    // Reuse the old quality keys so existing choices become Sports-only without a destructive migration.
    fun sportsFilters(source: Source) = GuideFilters(preferences.getInt("min-height-${source.id}", 0), if (preferences.contains("excluded-fps-${source.id}")) preferences.getStringSet("excluded-fps-${source.id}", emptySet()).orEmpty().mapNotNull { it.toIntOrNull() }.toSet() else if (preferences.getBoolean("sixty-${source.id}", false)) FrameRateFilter.onlySixty else emptySet())
    fun setSportsFilters(source: Source, value: GuideFilters) { preferences.edit {
        putInt("min-height-${source.id}", value.minHeight); remove("sixty-${source.id}"); putStringSet("excluded-fps-${source.id}", value.excludedFps.map { it.toString() }.toSet())
    } }
    fun streamFormat(source: Source) = preferences.getString("stream-format-${source.id}", "auto").orEmpty()
    fun setStreamFormat(source: Source, value: String) { preferences.edit { putString("stream-format-${source.id}", value) } }
    fun usaFirst(source: Source) = preferences.getBoolean("category-order-${source.id}", false)
    fun setUsaFirst(source: Source, value: Boolean) { preferences.edit { putBoolean("category-order-${source.id}", value) } }
    fun playlistRefreshed(source: Source) = preferences.getLong("playlist-refreshed-${source.id}", 0)
    fun markPlaylistRefreshed(source: Source) = synchronized(cacheLock) { if (providerCurrent(source)) preferences.edit { putLong("playlist-refreshed-${source.id}", System.currentTimeMillis()); putBoolean("library-metadata-${source.id}", true); putBoolean("provider-quality-${source.id}", true) } }
    fun videoInfo(source: Source): MutableMap<String, VideoInfo> = runCatching {
        val j = JSONObject(preferences.getString("video-info-${source.id}", "{}").orEmpty())
        j.keys().asSequence().associateWith {
            val value = j.getJSONObject(it); val info = VideoInfo.from(value)
            if (value.optInt("detector") < 4) info.copy(fps = 0f, encodedFps = 0f, evidence = "needs verification") else info
        }.toMutableMap()
    }.getOrDefault(mutableMapOf())
    fun saveVideoInfo(source: Source, values: Map<String, VideoInfo>) {
        synchronized(cacheLock) {
            if (!providerCurrent(source)) return

        val j = JSONObject(); values.entries.toList().takeLast(5000).forEach { j.put(it.key, it.value.json()) }
        preferences.edit { putString("video-info-${source.id}", j.toString()) }
            }
    }
    fun unavailable(source: Source): UnavailableChannels = runCatching {
        val json = JSONObject(preferences.getString("unavailable-${source.id}", "{}").orEmpty())
        UnavailableChannels(json.keys().asSequence().associateWith { json.getLong(it) }.toMutableMap())
    }.getOrDefault(UnavailableChannels())
    fun saveUnavailable(source: Source, channels: UnavailableChannels) {
        synchronized(cacheLock) {
            if (!providerCurrent(source)) return

        preferences.edit { putString("unavailable-${source.id}", JSONObject(channels.snapshot()).toString()) }
            }
    }
    fun channelCaptions(source: Source, channel: Channel): String? = runCatching {
        JSONObject(preferences.getString("channel-captions-${source.id}", "{}").orEmpty()).optString(channel.nativeId).takeIf { it.isNotBlank() }
    }.getOrNull()
    fun setChannelCaptions(source: Source, channel: Channel, mode: String?) {
        val entries = runCatching { JSONObject(preferences.getString("channel-captions-${source.id}", "{}").orEmpty()) }.getOrDefault(JSONObject())
        entries.remove(channel.nativeId)
        if (mode != null) entries.put(channel.nativeId, mode)
        while (entries.length() > 5000) entries.remove(entries.keys().next())
        preferences.edit { putString("channel-captions-${source.id}", entries.toString()) }
    }
    var hideCompletedScores: Boolean
        get() = preferences.getBoolean("sports-hide-completed-scores", true)
        set(value) { preferences.edit { putBoolean("sports-hide-completed-scores", value) } }
    var hideLiveScores: Boolean
        get() = preferences.getBoolean("sports-hide-live-scores", false)
        set(value) { preferences.edit { putBoolean("sports-hide-live-scores", value) } }
    var sportsFollowedOnly: Boolean
        get() = preferences.getBoolean("sports-followed-only", false)
        set(value) { preferences.edit { putBoolean("sports-followed-only", value) } }
    var sportsAutoPlay: Boolean
        // OK on a live game plays it; holding OK still offers streams and actions.
        get() = preferences.getBoolean("sports-auto-play", true)
        set(value) { preferences.edit { putBoolean("sports-auto-play", value) } }
    var sportsTeam: String
        get() = preferences.getString("sports-team-selected", "").orEmpty()
        set(value) { preferences.edit { putString("sports-team-selected", value.takeIf { it in SportsCatalog.byId || it in setOf("today", "followed") || it.removePrefix("league:") in SportsLeagues.byId }.orEmpty()) } }
    var followedTeams: Set<String>
        get() = preferences.getStringSet("sports-teams", emptySet()).orEmpty().filter { it in SportsCatalog.byId }.toSet()
        set(value) { preferences.edit { putStringSet("sports-teams", value.filter { it in SportsCatalog.byId }.toSet()) } }
    var sportsLeagues: Set<String>
        get() = preferences.getStringSet("sports-leagues", null)?.filter { it in SportsLeagues.byId }?.toSet()?.takeIf { it.isNotEmpty() } ?: SportsLeagues.standard
        set(value) { val valid = value.filter { it in SportsLeagues.byId }.toSet(); require(valid.isNotEmpty()); preferences.edit { putStringSet("sports-leagues", valid); putStringSet("sports-leagues-known", SportsLeagues.byId.keys) } }
    val sportsLeaguesChosen get() = preferences.contains("sports-leagues")
    /**
     * A league added in a later version (UFC and PFL in 0.60.0) joins the leagues a viewer chose, once. Turning it off
     * afterwards is kept: only leagues this TV has never offered are added.
     */
    fun addNewSportsLeagues() {
        if (!sportsLeaguesChosen) return
        val known = preferences.getStringSet("sports-leagues-known", null) ?: LEAGUES_BEFORE_FIGHTS
        // The 0.61.0 leagues ([SportsLeague.more]) wait to be turned on in Settings.
        val added = SportsLeagues.standard - known
        if (added.isEmpty()) return
        preferences.edit { putStringSet("sports-leagues", sportsLeagues + added); putStringSet("sports-leagues-known", SportsLeagues.byId.keys) }
    }
    var sportsLastLeague: String
        get() = preferences.getString("sports-last-league", null)?.takeIf { it in sportsLeagues }
            ?: SportsLeagues.all.first { it.id in sportsLeagues }.id
        set(value) { require(value in sportsLeagues); preferences.edit { putString("sports-last-league", value) } }
    fun resetSportsLeagues() { preferences.edit { remove("sports-leagues"); remove("sports-last-league") } }
    var sportsScoreDelay: Int
        get() = preferences.getInt("sports-score-delay", 0).coerceIn(0, SportsScoreDelay.MAX_SECONDS)
        set(value) { preferences.edit { putInt("sports-score-delay", value.coerceIn(0, SportsScoreDelay.MAX_SECONDS)) } }
    fun channelScoreDelay(id: String): Int? = "sports-score-delay-${Channel.stableId(id)}".let { key -> if (preferences.contains(key)) preferences.getInt(key, 0).coerceIn(0, SportsScoreDelay.MAX_SECONDS) else null }
    fun setChannelScoreDelay(id: String, seconds: Int?) { preferences.edit { val key = "sports-score-delay-${Channel.stableId(id)}"; if (seconds == null) remove(key) else putInt(key, seconds.coerceIn(0, SportsScoreDelay.MAX_SECONDS)) } }
    fun resetScoreDelays() { preferences.edit { preferences.all.keys.filter { it == "sports-score-delay" || it.startsWith("sports-score-delay-") }.forEach(::remove) } }
    var theme: String
        get() = preferences.getString("theme", "Monochrome").orEmpty()
        set(value) { preferences.edit { putString("theme", value) } }
    var librarySort: String
        get() = preferences.getString("library-sort", LibraryCatalog.SORT_PROVIDER).orEmpty().takeIf { it in LibraryCatalog.SORTS } ?: LibraryCatalog.SORT_PROVIDER
        set(value) { preferences.edit { putString("library-sort", value) } }
    var themeStyle: String
        get() = preferences.getString("theme-style", "Glass").orEmpty()
        set(value) { preferences.edit { putString("theme-style", value) } }
    var subtitleSize: String
        get() = preferences.getString("subtitle-size", "Small").orEmpty()
        set(value) { preferences.edit { putString("subtitle-size", value) } }
    var subtitleStyle: String
        get() = preferences.getString("subtitle-style", "Outline").orEmpty()
        set(value) { preferences.edit { putString("subtitle-style", value) } }
    var font: String
        get() = preferences.getString("font", "Default").orEmpty()
        set(value) { preferences.edit { putString("font", value) } }
    var clock24: Boolean
        get() = preferences.getBoolean("clock-24", false)
        set(value) { preferences.edit { putBoolean("clock-24", value) } }
    var captions: Boolean
        get() = preferences.getBoolean("captions", false)
        set(value) { preferences.edit { putBoolean("captions", value) } }
    /** Settings › Guide › Navigation sound: a soft tick as the cursor moves (see [NavigationSound]). */
    var navigationSound: Boolean
        get() = preferences.getBoolean("navigation-sound", true)
        set(value) { preferences.edit { putBoolean("navigation-sound", value) } }
    var hiddenDock: Boolean
        get() = preferences.getBoolean("hidden-dock", true)
        set(value) { preferences.edit { putBoolean("hidden-dock", value) } }
    var guideAutoCategories: Boolean
        get() = preferences.getBoolean("guide-auto-categories", true)
        set(value) { preferences.edit { putBoolean("guide-auto-categories", value) } }
    /** First-run setup finished or skipped; later launches without a playlist open Add playlist directly. */
    var onboarded: Boolean
        get() = preferences.getBoolean("onboarded", false)
        set(value) { preferences.edit { putBoolean("onboarded", value) } }
    /** The version whose What's new list was last shown (see [WhatsNew]); null before Spare had the list. */
    var whatsNewSeen: String?
        get() = preferences.getString("whats-new-seen", null)
        set(value) { preferences.edit { putString("whats-new-seen", value) } }
    var guideOpenFullscreen: Boolean
        get() = preferences.getBoolean("guide-open-fullscreen", true)
        set(value) { preferences.edit { putBoolean("guide-open-fullscreen", value) } }
    var autoVoiceSearch: Boolean
        get() = preferences.getBoolean("auto-voice-search", true)
        set(value) { preferences.edit { putBoolean("auto-voice-search", value) } }
    var voicePermissionAsked: Boolean
        get() = preferences.getBoolean("voice-permission-asked", false)
        set(value) { preferences.edit { putBoolean("voice-permission-asked", value) } }
    /** Settings › Guide › Fast scrolling (see [HeldScroll]); on unless turned off. */
    var guideFastScroll: Boolean
        get() = preferences.getBoolean("guide-fast-scroll", true)
        set(value) { preferences.edit { putBoolean("guide-fast-scroll", value) } }
    var guideLoopChannels: Boolean
        get() = preferences.getBoolean("guide-loop-channels", true)
        set(value) { preferences.edit { putBoolean("guide-loop-channels", value) } }
    var scoreOverlayPinned: Boolean
        get() = preferences.getBoolean("score-overlay-pinned", false)
        set(value) { preferences.edit { putBoolean("score-overlay-pinned", value) } }
    /**
     * Seconds without a key press before the games bar tucks itself away; 0 keeps it until Back (Settings › Sports ›
     * Sports overlay). Before 0.65.0 this was on/off: off still means never, on the old 8 seconds.
     */
    var gamesBarHideSeconds: Int
        get() = if (preferences.contains("games-bar-hide-seconds")) preferences.getInt("games-bar-hide-seconds", 8).coerceIn(0, 300)
            else if (preferences.getBoolean("games-bar-auto-hide", true)) 8 else 0
        set(value) { preferences.edit { putInt("games-bar-hide-seconds", value.coerceIn(0, 300)) } }
    var gamesBarAutoHide: Boolean
        get() = gamesBarHideSeconds > 0
        set(value) { gamesBarHideSeconds = if (value) 8 else 0 }
    var scoreOverlayPosition: String
        get() = preferences.getString("score-overlay-position", "Bottom").takeIf { it in setOf("Top", "Bottom") } ?: "Bottom"
        set(value) { preferences.edit { putString("score-overlay-position", if (value == "Top") "Top" else "Bottom") } }
    var sportsAutoFailover: Boolean
        get() = preferences.getBoolean("sports-auto-failover", false)
        set(value) { preferences.edit { putBoolean("sports-auto-failover", value) } }
    var sportsFailoverSeconds: Int
        get() = preferences.getInt("sports-failover-seconds", 15).takeIf { it in listOf(10, 15, 20, 30) } ?: 15
        set(value) { preferences.edit { putInt("sports-failover-seconds", value.takeIf { it in listOf(10, 15, 20, 30) } ?: 15) } }
    /** The TV's video hardware times frames (tunneled playback); on by default, switched off for good if a channel fails to start with it. */
    /** Settings › Playback › Surround sound: decode Dolby and DTS on this box instead of sending them on (see [AudioOutput]). */
    var decodeAudioOnBox: Boolean
        get() = preferences.getBoolean("decode-audio-on-box", false)
        set(value) { preferences.edit { putBoolean("decode-audio-on-box", value) } }
    var tunneledPlayback: Boolean
        get() = preferences.getBoolean("tunneled-playback", true)
        set(value) { preferences.edit { putBoolean("tunneled-playback", value); if (value) putBoolean("tunneling-failed", false) } }
    var tunnelingFailed: Boolean
        get() = preferences.getBoolean("tunneling-failed", false)
        set(value) { preferences.edit { putBoolean("tunneling-failed", value) } }
    var frameRateMatching: Boolean
        get() = preferences.getBoolean("frame-rate-matching", true)
        set(value) { preferences.edit { putBoolean("frame-rate-matching", value); if (value) putBoolean("frame-rate-matching-stalled", false) } }
    /** Frame-rate matching was switched off because the picture kept stalling with video buffered (see [PresentationStalls]). */
    var frameRateMatchingStalled: Boolean
        get() = preferences.getBoolean("frame-rate-matching-stalled", false)
        set(value) { preferences.edit { putBoolean("frame-rate-matching-stalled", value) } }
    var performanceOverlay: Boolean
        get() = preferences.getBoolean("performance-overlay", false)
        set(value) { preferences.edit { putBoolean("performance-overlay", value) } }
    /** Off by default: the channel plays behind the see-through guide unless the viewer picks the small preview. */
    var smallPreview: Boolean
        get() = preferences.getBoolean("small-preview", false)
        set(value) { preferences.edit { putBoolean("small-preview", value) } }
    /** Settings › Theme: how the highlight and sections move. Instant unless the viewer picks a fade. */
    var navigationAnimation: String
        get() = preferences.getString("navigation-animation", null).takeIf { it in Motion.styles } ?: Motion.styles.first()
        set(value) { preferences.edit { putString("navigation-animation", value) } }
    var nostalgiaLoading: Boolean
        get() = preferences.getBoolean("nostalgia-loading", false)
        set(value) { preferences.edit { putBoolean("nostalgia-loading", value) } }
    var navigationSpeed: String
        get() = preferences.getString("navigation-speed", null).takeIf { it in Motion.speeds } ?: "Normal"
        set(value) { preferences.edit { putString("navigation-speed", value) } }
    var active: String
        get() = preferences.getString("active", "").orEmpty()
        set(value) { preferences.edit { putString("active", value) } }
    var catalogRoot: String
        get() = preferences.getString("catalog-root", "").orEmpty()
        set(value) { preferences.edit { putString("catalog-root", value) } }
    /** Searches that led to a chosen result, newest first. Kept on this TV only. */
    var recentSearches: List<String>
        get() = runCatching { JSONArray(preferences.getString("recent-searches", "[]")).let { a -> List(minOf(a.length(), 8)) { a.getString(it) } } }.getOrDefault(emptyList())
        set(value) { preferences.edit { putString("recent-searches", JSONArray(value.map { it.trim().take(64) }.filter { it.isNotEmpty() }.distinctBy { it.lowercase() }.take(8)).toString()) } }
    var recentFeeds: List<String>
        get() = runCatching { JSONArray(preferences.getString("recent-feeds", "[]")).let { a -> List(minOf(a.length(), 12)) { a.getString(it) } } }.getOrDefault(emptyList())
        set(value) { preferences.edit { putString("recent-feeds", JSONArray(value.distinct().take(12)).toString()) } }
    fun playlistCollapsed(id: String) = preferences.getBoolean("playlist-collapsed-$id", id != active)
    fun setPlaylistCollapsed(id: String, value: Boolean) { preferences.edit { putBoolean("playlist-collapsed-$id", value) } }
    fun last(source: Source) = preferences.getString("last-${source.id}", "").orEmpty()
    fun previous(source: Source) = preferences.getString("previous-${source.id}", "").orEmpty()
    fun recent(source: Source): List<String> = runCatching {
        val entries = JSONArray(preferences.getString("recent-${source.id}", "[]"))
        (List(minOf(entries.length(), 12)) { entries.optString(it) } + listOf(last(source), previous(source))).filter { it.isNotBlank() }.distinct().take(12)
    }.getOrDefault(listOf(last(source), previous(source)).filter { it.isNotBlank() }.distinct())
    // Called only after a rendered frame: a failed tune must not replace watch history.
    fun setLast(source: Source, channel: Channel) {
        val prior = last(source)
        val history = (listOf(channel.nativeId) + recent(source)).distinct().take(12)
        preferences.edit {
            putString("recent-${source.id}", JSONArray(history).toString())
            if (prior.isNotBlank() && prior != channel.nativeId) putString("previous-${source.id}", prior)
            putString("last-${source.id}", channel.nativeId)
        }
    }
    fun favorites(source: Source) = preferences.getStringSet("favorites-${source.id}", emptySet()).orEmpty().toSet()
    fun toggleFavorite(source: Source, channel: Channel) {
        val favorites = favorites(source).toMutableSet()
        if (!favorites.add(channel.nativeId)) favorites.remove(channel.nativeId)
        preferences.edit { putStringSet("favorites-${source.id}", favorites) }
    }
    var lastUpdateCheck: Long
        get() = preferences.getLong("update-check", 0)
        set(value) { preferences.edit { putLong("update-check", value) } }
}
