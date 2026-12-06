package io.github.mot1us.spare

import org.json.JSONArray
import java.util.UUID

/**
 * Movies and Series catalogs live in [CatalogDb], one encrypted row per title, and are read a page or a row at a time.
 * Memory holds only a compact [Index] per catalog (search key, category, date and rating per title) so filtering,
 * search and the rows home never need the titles themselves until they are on screen. No catalog URLs reach plaintext storage.
 */
class LibraryCatalog(private val store: SecureStore) {
    /** Only searchable/display fields. Reconstruct standard URLs instead of repeating credentials per title. */
    data class Title(val id: String, val name: String, val category: String, val extension: String, val year: String, val poster: String, val direct: String, val externalId: String = "", val savedCanonical: String = "", val added: Long = 0, val rating: Float = 0f) {
        val key = ChannelSearch.key(name)
        /** Computed once at import and saved; restoring a large catalog must not repeat the title cleanup per title. */
        val canonical = savedCanonical.ifEmpty { VodStart.titleKey(OnDemand(id, name, category, year = year)) }
        fun item(source: Source) = OnDemand(id, name, category, if (id.startsWith("series:")) "" else direct.ifBlank { VodCatalog.streamUrl(source, "movie", id.substringAfter(':'), extension) }, id.substringBefore(':'), poster = poster, year = year, externalId = externalId, playlistId = source.id, added = added, rating = rating)
        fun json() = JSONArray(listOf(id, name, category, extension, year, poster, direct, externalId, canonical, added.toString(), rating.toString()))
        companion object {
            private val idPattern = Regex("(?:movie|series):[0-9]{1,20}")
            fun from(item: OnDemand, source: Source): Title {
                val ext = item.url.substringBefore('?').substringAfterLast('.', "mp4").lowercase(java.util.Locale.ROOT)
                val standard = if (item.kind == "movie") VodCatalog.streamUrl(source, "movie", item.id.substringAfter(':'), ext) else ""
                return Title(item.id, item.title, item.category, ext, item.year, item.poster, item.url.takeUnless { it == standard }.orEmpty(), item.externalId, added = item.added, rating = item.rating)
            }
            /** One saved title as its list of text fields (see [json]); older catalogs have fewer of them. */
            fun from(values: List<String>): Title {
                require(values.size in 7..11 && values[0].matches(idPattern))
                fun at(index: Int) = values.getOrNull(index).orEmpty()
                return Title(values[0], values[1].take(256), values[2].take(128), values[3].take(16), values[4].take(16), values[5].take(4096), values[6].take(16384), at(7).take(128), at(8).take(256), at(9).toLongOrNull() ?: 0L, at(10).toFloatOrNull()?.takeIf { it.isFinite() } ?: 0f)
            }
            fun from(json: JSONArray): Title {
                require(json.length() in 7..11 && json.getString(0).matches(idPattern))
                return Title(json.getString(0), json.getString(1).take(256), json.getString(2).take(128), json.getString(3).take(16), json.getString(4).take(16), json.getString(5).take(4096), json.getString(6).take(16384), json.optString(7).take(128), json.optString(8).take(256), json.optString(9).toLongOrNull() ?: 0L, json.optString(10).toFloatOrNull()?.takeIf { it.isFinite() } ?: 0f)
            }
        }
    }
    data class Chunk(val file: String, val count: Int, val groups: List<String>, val keys: List<String> = emptyList(), val titles: List<Title> = emptyList())
    data class Snapshot(val updated: Long, val chunks: List<Chunk>, val count: Int, val labels: Map<String, String>, val complete: Boolean = true, val scopeGroup: String? = null, val source: Source? = null,
        /** A saved category lives in [CatalogDb]: its titles are read a page at a time, never held in [chunks]. */
        val dbScope: String? = null, val dbGen: String? = null,
        /** Titles in [scopeGroup] when this is one category's view of the whole catalog; [count] stays the catalog total for paging. */
        val scopeCount: Int? = null, val schema: Int = SCHEMA,
        /** The whole Movies or Series catalog, saved in [CatalogDb] with an [Index] in memory. */
        val whole: Boolean = false,
        /** The title limit in force when this copy stopped at Spare's import limits; 0 when it holds the provider's whole list. */
        val capped: Int = 0) {
        val shown get() = scopeCount ?: count
        fun label(group: String) = labels[group.removePrefix("Category ")] ?: group
        val categories: Map<String, String> get() = chunks.flatMap { it.groups }.distinct().associateWith(::label)
        val groups: List<String> get() = categories.values.distinct()
    }
    data class Page(val entries: List<OnDemand>, val cursor: Int, val more: Boolean)
    /** What browsing filters on, per title position, for a whole catalog. About 100 bytes a title instead of every field. */
    class Index(val keys: Array<String>, private val canonical: IntArray, val cats: Array<String>, val added: LongArray, val rating: FloatArray,
        /** Each title's provider number ("movie:123" → 123), so a title can be found again (see [positionOf]). */
        private val ids: LongArray = LongArray(keys.size),
        /**
         * Versions of one movie ("4KDV: A Film", "4K: A Film", "A Film") share the position of the first of them in [first],
         * and [next] links them in provider order (-1 ends the list). A title on its own is its own first.
         */
        private val first: IntArray = IntArray(keys.size) { it }, private val next: IntArray = IntArray(keys.size) { -1 },
        /** False for an index saved before versions were grouped; [LibraryCatalog] groups it again in the background. */
        val grouped: Boolean = true,
        /** Hashes of the titles' IMDb/TMDB ids, sorted, and each one's position: a server title finds its copies by id. */
        private val externalHashes: LongArray = LongArray(0), private val externalAt: IntArray = IntArray(0)) {
        val size get() = keys.size
        /** Titles per category, each movie once however many of its versions the category holds. */
        val counts: Map<String, Int> = HashMap<String, Int>().also { counts ->
            for (pos in cats.indices) if (!repeatsInCategory(pos)) counts[cats[pos]] = (counts[cats[pos]] ?: 0) + 1
        }
        /** Movies, not entries: the versions of one movie count once. */
        val works: Int = (0 until size).count { first[it] == it }
        /** Whether an earlier version of the same movie also passes [accept], so a list that shows that one leaves this one out. */
        fun hidden(pos: Int, accept: (Int) -> Boolean): Boolean {
            if (first[pos] == pos) return false
            var at = first[pos]
            while (at in 0 until pos) { if (accept(at)) return true; at = next[at] }
            return false
        }
        /** Whether an earlier version of the same movie is in this one's category: a category list shows only that one. */
        fun repeatsInCategory(pos: Int): Boolean {
            if (first[pos] == pos) return false
            var at = first[pos]
            while (at in 0 until pos) { if (cats[at] == cats[pos]) return true; at = next[at] }
            return false
        }
        /** Every version of the movie at [pos], in provider order. */
        fun members(pos: Int): List<Int> {
            val result = ArrayList<Int>(2); var at = first[pos]
            while (at >= 0 && result.size < 32) { result.add(at); at = next[at] }
            return result
        }
        fun versions(pos: Int) = if (first[pos] == pos && next[pos] < 0) 1 else members(pos).size
        fun positionOf(id: String): Int {
            val number = id.substringAfter(':').toLongOrNull() ?: return -1
            for (pos in ids.indices) if (ids[pos] == number) return pos
            return -1
        }
        /** Positions of the titles with this IMDb ("tt…") or TMDB ("tmdb:…") id; an index saved before 0.73.0 has none. */
        fun external(id: String): List<Int> {
            if (!numbered.containsMatchIn(id) || externalHashes.isEmpty()) return emptyList()
            val hash = externalHash(id); var at = java.util.Arrays.binarySearch(externalHashes, hash)
            if (at < 0) return emptyList()
            while (at > 0 && externalHashes[at - 1] == hash) at--
            val found = ArrayList<Int>(2)
            while (at < externalHashes.size && externalHashes[at] == hash && found.size < 32) { found.add(externalAt[at]); at++ }
            return found
        }
        /** Positions whose matching key (see [Title.canonical]) has this hash; the caller checks the titles themselves. */
        fun canonical(key: String): List<Int> { val hash = key.hashCode(); return (0 until size).filter { canonical[it] == hash }.takeLast(64) }
        /** Keep just enough positions for each shelf, in the same order as the full stable sort, one version of each movie. */
        internal fun homeRanks(limit: Int): Pair<List<Int>, List<Int>> {
            if (limit <= 0) return emptyList<Int>() to emptyList()
            val newest = compareByDescending<Int> { added[it] }.thenBy { it }
            val topRated = compareByDescending<Int> { rating[it] }.then(newest)
            val recent = java.util.PriorityQueue(limit, newest.reversed())
            val top = java.util.PriorityQueue(limit, topRated.reversed())
            fun keep(queue: java.util.PriorityQueue<Int>, order: Comparator<Int>, position: Int) {
                if (queue.size < limit) queue.add(position)
                else if (order.compare(position, queue.peek()) < 0) {
                    queue.remove()
                    queue.add(position)
                }
            }
            val dated: (Int) -> Boolean = { added[it] > 0 }; val rated: (Int) -> Boolean = { rating[it] > 0f }
            for (position in 0 until size) {
                if (Thread.currentThread().isInterrupted) throw java.io.InterruptedIOException("Library rows cancelled")
                if (added[position] > 0 && !hidden(position, dated)) keep(recent, newest, position)
                if (rating[position] > 0f && !hidden(position, rated)) keep(top, topRated, position)
            }
            return recent.sortedWith(newest) to top.sortedWith(topRated)
        }
        fun bytes(gen: String): ByteArray {
            val out = java.io.ByteArrayOutputStream(size * 64)
            java.io.DataOutputStream(out).use { data ->
                data.writeInt(if (grouped) 4 else 2); data.writeUTF(gen); data.writeInt(size)
                for (pos in 0 until size) {
                    data.writeUTF(keys[pos]); data.writeInt(canonical[pos]); data.writeUTF(cats[pos]); data.writeLong(added[pos]); data.writeFloat(rating[pos])
                    if (grouped) { data.writeLong(ids[pos]); data.writeInt(first[pos]) }
                }
                if (grouped) { data.writeInt(externalHashes.size); for (i in externalHashes.indices) { data.writeLong(externalHashes[i]); data.writeInt(externalAt[i]) } }
            }
            return out.toByteArray()
        }
        companion object {
            /** Version 2 files (before 0.52.0) have no versions: the index reads with [grouped] false. Version 3 (before 0.73.0) has no ids. */
            fun read(bytes: ByteArray, gen: String): Index? = runCatching {
                java.io.DataInputStream(bytes.inputStream()).use { data ->
                    val version = data.readInt(); require(version in 2..4); if (data.readUTF() != gen) return@runCatching null
                    val size = data.readInt(); require(size in 0..500_000)
                    val builder = Builder(size)
                    repeat(size) { at ->
                        builder.add(data.readUTF().take(256), data.readInt(), data.readUTF().take(128), data.readLong(), data.readFloat().takeIf { it.isFinite() } ?: 0f)
                        if (version >= 3) { builder.identify(at, data.readLong()); builder.join(at, data.readInt()) }
                    }
                    if (version == 4) { val count = data.readInt(); require(count in 0..size); repeat(count) { builder.external(data.readLong(), data.readInt()) } }
                    builder.build(grouped = version >= 3)
                }
            }.getOrNull()
            internal fun externalHash(id: String) = hash("id:$id")
            private fun hash(text: String): Long {
                var value = -0x340d631b7bdddcdbL
                for (char in text) { value = value xor char.code.toLong(); value *= 0x100000001b3L }
                return value
            }
            private val numbered = Regex("[1-9]")
            /** What makes two titles versions of one movie: the same cleaned-up title and year, or the same provider movie ID and year. */
            internal fun versionKeys(title: Title): LongArray {
                val item = OnDemand(title.id, title.name, title.category, year = title.year)
                // Worked out again from the name: a copy saved by an older version kept the older cleanup.
                val name = if (title.savedCanonical.isEmpty()) title.canonical else VodStart.titleKey(item)
                val year = VodStart.release(item)
                val external = title.externalId.takeIf { numbered.containsMatchIn(it) }
                return when {
                    name.length < 2 && external == null -> LongArray(0)
                    name.length < 2 -> longArrayOf(hash("x:$external|$year"))
                    external == null -> longArrayOf(hash("t:$name|$year"))
                    else -> longArrayOf(hash("t:$name|$year"), hash("x:$external|$year"))
                }
            }
        }
        /** [versions]: group the versions of one movie (Movies only; a series' versions differ episode by episode). */
        class Builder(capacity: Int = 1024, private val versions: Boolean = false) {
            private val keys = ArrayList<String>(capacity); private val cats = ArrayList<String>(capacity)
            private var canonical = IntArray(capacity); private var added = LongArray(capacity); private var rating = FloatArray(capacity)
            private var ids = LongArray(capacity); private var parent = IntArray(capacity)
            private var externalHashes = LongArray(0); private var externalAt = IntArray(0); private var externals = 0
            private val shared = HashMap<String, String>()
            private val works = LongIntMap()
            val size get() = keys.size
            fun add(title: Title) {
                val at = keys.size
                add(title.key, title.canonical.hashCode(), title.category, title.added, title.rating)
                identify(at, title.id.substringAfter(':').toLongOrNull() ?: 0L)
                title.externalId.takeIf { numbered.containsMatchIn(it) }?.let { external(externalHash(it), at) }
                if (versions) for (key in versionKeys(title)) { val other = works.putIfAbsent(key, at); if (other >= 0) join(at, other) }
            }
            fun add(key: String, canonicalHash: Int, category: String, date: Long, score: Float) {
                val at = keys.size
                if (at == added.size) { val grown = maxOf(16, at * 2); canonical = canonical.copyOf(grown); added = added.copyOf(grown); rating = rating.copyOf(grown); ids = ids.copyOf(grown); parent = parent.copyOf(grown) }
                keys.add(key); cats.add(shared.getOrPut(category) { category }); canonical[at] = canonicalHash; added[at] = date; rating[at] = score; parent[at] = at
            }
            internal fun identify(at: Int, id: Long) { ids[at] = id }
            internal fun external(hash: Long, at: Int) {
                if (at !in 0 until keys.size) return
                if (externals == externalHashes.size) { val grown = maxOf(16, externals * 2); externalHashes = externalHashes.copyOf(grown); externalAt = externalAt.copyOf(grown) }
                externalHashes[externals] = hash; externalAt[externals] = at; externals++
            }
            private fun root(position: Int): Int {
                var top = position; while (parent[top] != top) top = parent[top]
                var at = position; while (parent[at] != top) { val up = parent[at]; parent[at] = top; at = up }
                return top
            }
            /** The first (lowest) position stays the root, so it is the version every list shows unless a filter skips it. */
            internal fun join(a: Int, b: Int) {
                if (b !in 0 until keys.size) return
                val x = root(a); val y = root(b)
                if (x < y) parent[y] = x else if (y < x) parent[x] = y
            }
            fun build(grouped: Boolean = true): Index {
                val count = size
                val first = IntArray(count) { root(it) }; val next = IntArray(count) { -1 }; val last = IntArray(count) { -1 }
                for (pos in 0 until count) { val top = first[pos]; if (top != pos && last[top] >= 0) next[last[top]] = pos; last[top] = pos }
                val order = (0 until externals).sortedWith(compareBy<Int> { externalHashes[it] }.thenBy { externalAt[it] })
                return Index(keys.toTypedArray(), canonical.copyOf(count), cats.toTypedArray(), added.copyOf(count), rating.copyOf(count), ids.copyOf(count), first, next, grouped,
                    LongArray(order.size) { externalHashes[order[it]] }, IntArray(order.size) { externalAt[order[it]] })
            }
        }
        /** Work key → first position, without boxing: a 130,000-title catalog adds up to two keys a title. */
        private class LongIntMap {
            private var keys = LongArray(1024); private var values = IntArray(1024) { -1 }; private var used = BooleanArray(1024); private var count = 0
            /** The position already stored for [key], or -1 after storing [value]. */
            fun putIfAbsent(key: Long, value: Int): Int {
                if (count * 2 >= keys.size) grow()
                var slot = ((key xor (key ushr 29)) and (keys.size - 1).toLong()).toInt()
                while (used[slot]) { if (keys[slot] == key) return values[slot]; slot = (slot + 1) and (keys.size - 1) }
                used[slot] = true; keys[slot] = key; values[slot] = value; count++
                return -1
            }
            private fun grow() {
                val oldKeys = keys; val oldValues = values; val oldUsed = used
                keys = LongArray(oldKeys.size * 2); values = IntArray(oldKeys.size * 2) { -1 }; used = BooleanArray(oldKeys.size * 2); count = 0
                for (i in oldKeys.indices) if (oldUsed[i]) putIfAbsent(oldKeys[i], oldValues[i])
            }
        }
    }
    private fun indexKey(scope: String, gen: String) = "$scope\n$gen"
    /** Shared by every [LibraryCatalog] in the process (Library and Search each have one); rebuilt from the database if missing. */
    private fun indexOf(snapshot: Snapshot): Index? {
        if (!snapshot.whole || snapshot.dbScope == null || snapshot.dbGen == null) return null
        val key = indexKey(snapshot.dbScope, snapshot.dbGen)
        indexes[key]?.let { return it }
        return synchronized(indexes) { indexes[key] ?: runCatching { rebuildIndex(snapshot.dbScope, snapshot.dbGen, versions = snapshot.dbScope.endsWith(":movie:")) }.getOrNull()?.takeIf { it.size > 0 }?.also { indexes[key] = it } }
    }
    private val grouping = java.util.concurrent.Executors.newSingleThreadExecutor { task -> Thread({ android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND); task.run() }, "spare-catalog-versions") }
    /**
     * A Movies index saved before versions were grouped (0.51.x) opens as it is, and is grouped again here from the saved
     * titles. On a 130,000-title catalog that reads every title, so Library does not wait for it.
     */
    private fun groupLater(scope: String, gen: String, prefix: String) {
        val key = indexKey(scope, gen)
        if (!regrouping.add(key)) return
        grouping.execute {
            val began = Timings.now()
            runCatching { rebuildIndex(scope, gen, versions = true) }.onSuccess { built ->
                if (indexes.replace(key, built) != null) {
                    runCatching { store.write("${prefix}keys.enc", built.bytes(gen)) }
                    "Movie versions grouped in ${(Timings.now() - began) / 1000} s · ${built.works} movies from ${built.size} titles".let { Diagnostics.library(it); Diagnostics.action(it) }
                    changed?.invoke()
                }
            }.onFailure { regrouping.remove(key) }
        }
    }
    /** Whether a catalog has titles in provider category [scope]. */
    fun hasCategory(snapshot: Snapshot, scope: String) = hasGroup(snapshot, "Category $scope")
    fun hasGroup(snapshot: Snapshot, group: String): Boolean = indexOf(snapshot)?.let { (it.counts[group] ?: 0) > 0 } ?: snapshot.chunks.any { group in it.groups }
    private val memory = object : LinkedHashMap<String, List<OnDemand>>(16, .75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, List<OnDemand>>?) = size > 16
    }
    private data class LoadKey(val source: Source, val mode: String, val scope: String)
    /**
     * Downloads the Library's loading screen is waiting on, with how many screens wait. These run at normal priority.
     * At background priority Android gave the download a sliver of the processor while a 4K channel played behind the
     * Library: on an onn 4K Plus a first Movies list came in at about 25 KB a second and never finished loading.
     */
    private val awaited = java.util.concurrent.ConcurrentHashMap<LoadKey, Int>()
    internal fun awaitedPriority(waiting: Boolean) = if (waiting) android.os.Process.THREAD_PRIORITY_DEFAULT else android.os.Process.THREAD_PRIORITY_BACKGROUND
    private val jobs = SharedJobs<LoadKey, Snapshot>(java.util.concurrent.Executors.newFixedThreadPool(2) { task -> Thread({ android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND); task.run() }, "spare-catalog-import") })
    // A category someone is waiting on must never queue behind whole-catalog search warming.
    private val categoryJobs = SharedJobs<LoadKey, Snapshot>(java.util.concurrent.Executors.newFixedThreadPool(3) { task -> Thread(task, "spare-catalog-category") })
    private val restoreLocks = java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.locks.ReentrantLock>()
    fun invalidate(sourceId: String) {
        runCatching { store.catalogDb.deleteSource(sourceId) }
        jobs.cancel { it.source.id == sourceId }; categoryJobs.cancel { it.source.id == sourceId }
        synchronized(publishLock) { writers.keys.removeAll { it.startsWith("catalog-$sourceId-") } }
        synchronized(snapshots) { snapshots.keys.removeAll { it.startsWith("catalog-$sourceId-") } }
        synchronized(memory) { memory.keys.removeAll { it.startsWith("catalog-$sourceId-") } }
        indexes.keys.removeAll { it.startsWith("$sourceId:") }; missing.keys.removeAll { it.startsWith("$sourceId:") }
        synchronized(publishLock) { held.keys.removeAll { it.startsWith("$sourceId:") } }
    }
    fun close() { jobs.close(); categoryJobs.close(); grouping.shutdownNow() }
    private val publishLock = Any()
    private val writers = mutableMapOf<String, String>()
    /**
     * Saved copies ("scope\ngen") that Library rows and grids on screen still read, with the Library visit that last held
     * each. A refresh that finishes keeps their titles.
     */
    private val held = HashMap<String, Int>()
    private fun heldGens(scope: String) = held.keys.filter { it.startsWith("$scope\n") }.map { it.substringAfter('\n') }
    /**
     * Keep this whole catalog's titles readable until [release], even if a refresh replaces it meanwhile. False when it
     * has already been replaced: its titles may be gone, so the caller should read the current copy instead. Off the UI thread.
     */
    fun hold(snapshot: Snapshot, visit: Int): Boolean {
        val scope = snapshot.dbScope; val gen = snapshot.dbGen
        if (!snapshot.whole || !snapshot.complete || scope == null || gen == null) return true
        return synchronized(publishLock) {
            val saved = runCatching { store.catalogDb.meta(scope)?.gen }.getOrElse { return@synchronized true }
            (saved == gen).also { current -> if (current) { val key = indexKey(scope, gen); held[key] = maxOf(held[key] ?: 0, visit) } }
        }
    }
    /** Library visit [visit] (and every earlier one) closed: delete the copies they held that a refresh has replaced since. Off the UI thread. */
    fun release(visit: Int) {
        val released = synchronized(publishLock) { held.filterValues { it <= visit }.keys.toList().onEach { held.remove(it) } }
        released.forEach { key ->
            runCatching { if (store.catalogDb.dropSuperseded(key.substringBefore('\n'), key.substringAfter('\n'))) indexes.remove(key) }
        }
    }
    private val snapshots = object : LinkedHashMap<String, Snapshot>(8, .75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Snapshot>?) = size > 8
    }
    private val missing = java.util.concurrent.ConcurrentHashMap<String, Long>()
    var changed: (() -> Unit)? = null
    fun memory(source: Source, mode: String): Snapshot? = synchronized(snapshots) { snapshots[prefix(source, mode)]?.takeIf { it.source == source } }
    /** Bounded artwork seed from a saved catalog. A cold start reads a handful of records, without restoring the index. */
    internal fun idlePosters(source: Source, mode: String): List<String> {
        val scope = store.catalogDb.scopeKey(source, mode, "")
        val meta = store.catalogDb.meta(scope)?.takeIf { it.complete && it.provider == source.providerKey() } ?: return emptyList()
        val ranks = indexes[indexKey(scope, meta.gen)]?.homeRanks(8)
        val seed = if (ranks != null) store.catalogDb.titlesAt(scope, meta.gen, (ranks.first + ranks.second).distinct()) else emptyList()
        return (seed + store.catalogDb.titles(scope, meta.gen, 0, 8)).asSequence()
            .map { it.poster }.filter { it.isNotBlank() }.map(PosterUrls::sized).distinct().take(16).toList()
    }
    /** One category of the whole catalog: no provider request, and its titles are read from the database a page at a time. */
    fun category(source: Source, mode: String, scope: String, names: Map<String, String>): Snapshot? {
        val full = memory(source, mode)?.takeIf { it.complete && it.whole } ?: return null
        val group = "Category $scope"
        val size = indexOf(full)?.counts?.get(group) ?: 0
        return if (size == 0) null else full.copy(labels = names, scopeGroup = group, scopeCount = size)
    }
    class HomeRows(val recent: List<OnDemand>, val top: List<OnDemand>, val categories: Map<String, List<OnDemand>>, val counts: Map<String, Int>)
    /** The titles at [positions], read from the database; a movie with several versions is listed under its name without version tags. */
    private fun listed(snapshot: Snapshot, index: Index, positions: List<Int>, label: (String) -> String) = listedAt(snapshot, index, positions, label).map { it.second }
    private fun listedAt(snapshot: Snapshot, index: Index, positions: List<Int>, label: (String) -> String): List<Pair<Int, OnDemand>> {
        val source = snapshot.source ?: return emptyList(); val scope = snapshot.dbScope ?: return emptyList(); val gen = snapshot.dbGen ?: return emptyList()
        if (positions.isEmpty()) return emptyList()
        val titles = store.catalogDb.titlesAt(scope, gen, positions)
        // titlesAt skips positions that are gone, so pair titles back to positions by reading them one at a time then.
        val paired = if (titles.size == positions.size) positions.zip(titles) else positions.mapNotNull { pos -> store.catalogDb.titlesAt(scope, gen, listOf(pos)).firstOrNull()?.let { pos to it } }
        return paired.filter { available(source, it.second.id) }.map { (pos, title) ->
            val shown = if (index.versions(pos) > 1) title.copy(name = MovieVersions.title(title.name)) else title
            pos to shown.item(source).let { it.copy(category = label(it.category)) }
        }
    }
    /** A resumed episode may have no open series page. Resolve its parent only inside its own playlist. */
    fun savedSeries(source: Source, id: String): OnDemand? {
        val snapshot = cached(source, "series") ?: return null
        val scope = snapshot.dbScope ?: return null
        val gen = snapshot.dbGen ?: return null
        val at = indexOf(snapshot)?.positionOf(id)?.takeIf { it >= 0 } ?: return null
        return store.catalogDb.titlesAt(scope, gen, listOf(at)).singleOrNull()?.item(source)?.takeIf { it.id == id }
    }

    /** Every version of [item]'s movie in the saved Movies catalog, in provider order; just [item] when it has no others. */
    fun versions(source: Source, item: OnDemand): List<OnDemand> {
        if (item.kind != "movie") return listOf(item)
        val snapshot = memory(source, "movie")?.takeIf { it.whole && it.dbScope != null && it.dbGen != null } ?: return listOf(item)
        val index = indexOf(snapshot) ?: return listOf(item)
        val pos = index.positionOf(item.id).takeIf { it >= 0 } ?: return listOf(item)
        val members = index.members(pos).takeIf { it.size > 1 } ?: return listOf(item)
        return store.catalogDb.titlesAt(snapshot.dbScope!!, snapshot.dbGen!!, members).filter { available(source, it.id) }
            .map { title -> title.item(source).let { it.copy(category = snapshot.label(it.category)) } }.ifEmpty { listOf(item) }
    }
    /**
     * The same movie in another playlist's saved Movies catalog: every title there with the same cleaned-up title and year.
     * Only a catalog already in memory is read (Search loads every enabled playlist's).
     */
    fun sameMovie(source: Source, item: OnDemand, includeUndated: Boolean = false): List<OnDemand> {
        val work = MovieVersions.work(item); val key = work?.substringBefore('|')
        if (work == null && item.externalId.isBlank()) return emptyList()
        val snapshot = memory(source, "movie")?.takeIf { it.whole && it.dbScope != null && it.dbGen != null } ?: return emptyList()
        val index = indexOf(snapshot) ?: return emptyList()
        // The same IMDb/TMDB id finds a copy under another name; every version of it comes too.
        val byId = index.external(item.externalId).flatMap(index::members).distinct()
        val candidates = LinkedHashSet<Int>(byId)
        if (key != null) for (pos in 0 until index.size) { if (index.keys[pos].contains(key)) { candidates.add(pos); if (candidates.size >= 64 + byId.size) break } }
        if (candidates.isEmpty()) return emptyList()
        val titles = store.catalogDb.titlesAt(snapshot.dbScope!!, snapshot.dbGen!!, candidates.toList())
        // Titles reached by id stay, with the versions grouped with them (one version may not give the id).
        val viaId = titles.take(byId.size).filter { SearchTitles.sameId(item, it.item(source)) }.let { if (it.isEmpty()) emptySet() else titles.take(byId.size).mapTo(HashSet()) { title -> title.id } }
        return titles.filter { available(source, it.id) }
            .map { title -> title.item(source).let { it.copy(category = snapshot.label(it.category)) } }
            .filter { copy ->
                val candidate = MovieVersions.work(copy)
                !SearchTitles.conflictingIds(item, copy) && (copy.id in viaId || work != null &&
                    (candidate == work || includeUndated && candidate == "$key|"))
            }
    }
    /** The playlist's listings of the show [series] names (any country tag; years within one), for a server episode's backup. */
    fun sameSeries(source: Source, series: OnDemand): List<OnDemand> {
        val key = SeriesCopies.name(series).takeIf { it.length >= 2 }
        if (key == null && series.externalId.isBlank()) return emptyList()
        val snapshot = memory(source, "series")?.takeIf { it.whole && it.dbScope != null && it.dbGen != null } ?: return emptyList()
        val index = indexOf(snapshot) ?: return emptyList()
        val candidates = LinkedHashSet<Int>(index.external(series.externalId))
        val byId = candidates.size
        if (key != null) for (pos in 0 until index.size) { if (index.keys[pos].contains(key)) { candidates.add(pos); if (candidates.size >= 64 + byId) break } }
        if (candidates.isEmpty()) return emptyList()
        return store.catalogDb.titlesAt(snapshot.dbScope!!, snapshot.dbGen!!, candidates.toList()).filter { available(source, it.id) }
            .map { title -> title.item(source).let { it.copy(category = snapshot.label(it.category)) } }.filter { SearchTitles.sameId(series, it) || !SearchTitles.conflictingIds(series, it) && SeriesCopies.same(series, it) }
    }
    /** How many titles to say a catalog has: each movie once, however many versions the provider lists. */
    /** Never reads the database (it is called on the UI thread): a catalog without its index in memory gives its entry count. */
    fun titleCount(snapshot: Snapshot): Int =
        if (snapshot.whole && snapshot.dbScope != null && snapshot.dbGen != null) indexes[indexKey(snapshot.dbScope, snapshot.dbGen)]?.works ?: snapshot.count else snapshot.count
    /**
     * The rows home: newest, best rated, how many titles each category has, and the first titles of the first [eager]
     * categories. Every other category row reads its titles with [row] when it scrolls into view.
     */
    fun home(snapshot: Snapshot, names: Map<String, String>, perRow: Int = 20, special: Int = 40, eager: Int = 3): HomeRows {
        val homeBegan = Timings.now()
        val index = indexOf(snapshot); val scope = snapshot.dbScope; val gen = snapshot.dbGen
        if (index == null || scope == null || gen == null) return HomeRows(emptyList(), emptyList(), emptyMap(), emptyMap())
        val counts = index.counts.mapKeys { it.key.removePrefix("Category ") }
        val first = names.keys.filter { (counts[it] ?: 0) > 0 }.take(eager)
        val wanted = first.associateWith { ArrayList<Int>(perRow) }
        var remaining = wanted.size * perRow
        for (pos in 0 until index.size) {
            if (remaining == 0) break
            val list = wanted[index.cats[pos].removePrefix("Category ")] ?: continue
            if (list.size < perRow && !index.repeatsInCategory(pos)) {
                list.add(pos)
                remaining--
            }
        }
        val (recent, top) = index.homeRanks(special)
        val positions = (recent + top + wanted.values.flatten()).distinct()
        val pickedAt = Timings.now()
        val byPos = listedAt(snapshot, index, positions) { names[it.removePrefix("Category ")] ?: it }.toMap()
        Diagnostics.library("Rows picked in ${pickedAt - homeBegan} ms · ${byPos.size} titles read in ${Timings.now() - pickedAt} ms")
        fun at(list: List<Int>) = list.mapNotNull(byPos::get)
        val builtAt = Timings.now()
        return HomeRows(at(recent), at(top), wanted.mapValues { at(it.value) }, counts).also { Diagnostics.library("Rows built in ${Timings.now() - builtAt} ms") }
    }
    /** The first titles of one category row of the whole catalog. */
    fun row(snapshot: Snapshot, scope: String, names: Map<String, String>, perRow: Int = 20): List<OnDemand> {
        val index = indexOf(snapshot) ?: return emptyList(); val group = "Category $scope"
        val positions = ArrayList<Int>(perRow)
        for (pos in 0 until index.size) { if (index.cats[pos] == group && !index.repeatsInCategory(pos)) { positions.add(pos); if (positions.size == perRow) break } }
        return listed(snapshot, index, positions) { names[it.removePrefix("Category ")] ?: it }
    }
    /** Titles matching a guide programme (Watch from start): found through the in-memory index, read from the database. */
    fun matches(source: Source, request: VodStart.Request): List<OnDemand> {
        val kinds = if (request.episode == null) listOf("movie", "series") else listOf("series")
        val key = ChannelSearch.key(request.query)
        return VodStart.matches(request, kinds.flatMap { kind ->
            val snapshot = memory(source, kind)?.takeIf { it.whole } ?: return@flatMap emptyList()
            val positions = indexOf(snapshot)?.canonical(key)?.takeIf { it.isNotEmpty() } ?: return@flatMap emptyList()
            runCatching { store.catalogDb.titlesAt(snapshot.dbScope!!, snapshot.dbGen!!, positions) }.getOrDefault(emptyList()).filter { it.canonical == key }
        }.filter { available(source, it.id) }.map { it.item(source) })
    }
    fun markMissing(source: Source, item: OnDemand) { missing["${source.id}:${item.id}"] = System.currentTimeMillis() + 3600000; changed?.invoke() }
    private fun available(source: Source, id: String) = (missing["${source.id}:$id"] ?: 0) <= System.currentTimeMillis()
    private fun remember(key: String, snapshot: Snapshot) {
        synchronized(snapshots) {
            val previous = snapshots[key]
            if (previous == null || previous.source != snapshot.source || snapshot.complete || !previous.complete || snapshot.count >= previous.count) snapshots[key] = snapshot
        }
        changed?.invoke()
    }
    private fun prefix(source: Source, mode: String, scope: String = ""): String { require(mode in setOf("movie", "series") && (scope.isEmpty() || scope.matches(Regex("[0-9]{1,20}")))); return "catalog-${source.id}-$mode-${if (scope.isEmpty()) "" else "category-$scope-"}" }
    fun cached(source: Source, mode: String, scope: String = ""): Snapshot? {
        val lock = restoreLocks.getOrPut(prefix(source, mode, scope)) { java.util.concurrent.locks.ReentrantLock() }
        lock.lockInterruptibly()
        try { return restore(source, mode, scope) } finally { lock.unlock() }
    }
    private fun restore(source: Source, mode: String, scope: String): Snapshot? {
        val prefix = prefix(source, mode, scope)
        synchronized(snapshots) { snapshots[prefix]?.takeIf { it.source == source } }?.let { return it }
        val restoreBegan = Timings.now()
        if (scope.isNotEmpty()) {
            val key = store.catalogDb.scopeKey(source, mode, scope)
            val meta = store.catalogDb.meta(key) ?: return null
            if (meta.provider != source.providerKey()) return null
            return Snapshot(meta.updated, emptyList(), meta.count, meta.labels, complete = meta.complete, source = source, dbScope = key, dbGen = meta.gen, capped = meta.capped)
                .also { remember(prefix, it); Timings.since("Saved category", restoreBegan) }
        }
        val wholeKey = store.catalogDb.scopeKey(source, mode, "")
        store.catalogDb.meta(wholeKey)?.let { meta ->
            Diagnostics.library("$mode database opened in ${Timings.now() - restoreBegan} ms")
            if (meta.provider != source.providerKey()) return null
            val fileBegan = Timings.now(); val file = store.read("${prefix}keys.enc")
            Diagnostics.library("$mode index file read in ${Timings.now() - fileBegan} ms · ${(file?.size ?: 0) / 1024} KB")
            val parseBegan = Timings.now()
            val index = file?.let { Index.read(it, meta.gen) }?.also { Diagnostics.library("$mode index parsed in ${Timings.now() - parseBegan} ms · ${it.size} titles") }
                ?: rebuildIndex(wholeKey, meta.gen, versions = mode == "movie").also { Diagnostics.library("$mode index rebuilt from the database in ${Timings.now() - parseBegan} ms"); runCatching { store.write("${prefix}keys.enc", it.bytes(meta.gen)) } }
            indexes[indexKey(wholeKey, meta.gen)] = index
            if (mode == "movie" && !index.grouped) groupLater(wholeKey, meta.gen, prefix)
            return Snapshot(meta.updated, emptyList(), index.size, meta.labels, complete = meta.complete, source = source, dbScope = wholeKey, dbGen = meta.gen, whole = true, capped = meta.capped)
                .also { remember(prefix, it); Timings.since("Saved category", restoreBegan) }
        }
        // A catalog saved before the database (one large encrypted file): move it in once, reading it a title at a time.
        store.read("${prefix}index.enc")?.let { bytes -> return migrate(source, mode, prefix, bytes).also { Timings.since("Saved category", restoreBegan) } }
        // One-time migration runs on the repository worker, never on the UI thread.
        if (scope.isNotEmpty()) return null
        val old = store.catalog(source, mode) ?: return null
        val writer = Writer(source, mode, old.first)
        old.second.chunked(64).forEach(writer::append)
        return writer.finish(emptyMap()).also { store.delete("library-${source.id}-$mode.enc") }
    }
    private fun rebuildIndex(scope: String, gen: String, versions: Boolean): Index {
        val builder = Index.Builder(versions = versions); var offset = 0
        while (true) { val page = store.catalogDb.titles(scope, gen, offset, 500); if (page.isEmpty()) break; page.forEach(builder::add); offset += page.size }
        return builder.build()
    }
    private fun migrate(source: Source, mode: String, prefix: String, bytes: ByteArray): Snapshot? {
        var schema = 0; var provider: String? = null; var updated = System.currentTimeMillis(); var complete = true
        val labels = LinkedHashMap<String, String>(); var writer: Writer? = null
        fun strings(reader: android.util.JsonReader, limit: Int): List<String> {
            val values = ArrayList<String>(); reader.beginArray()
            while (reader.hasNext()) { require(values.size < limit); if (reader.peek() == android.util.JsonToken.NULL) { reader.nextNull(); values.add("") } else values.add(reader.nextString()) }
            reader.endArray(); return values
        }
        android.util.JsonReader(bytes.inputStream().reader(Charsets.UTF_8)).use { reader ->
            reader.beginObject()
            while (reader.hasNext()) when (reader.nextName()) {
                "schema" -> schema = reader.nextInt()
                "provider" -> provider = reader.nextString()
                "updated" -> updated = reader.nextLong()
                "complete" -> complete = reader.nextBoolean()
                "labels" -> { reader.beginObject(); while (reader.hasNext()) { val name = reader.nextName(); labels[name] = reader.nextString() }; reader.endObject() }
                "pages" -> {
                    val target = Writer(source, mode, updated).also { writer = it }
                    reader.beginArray(); var pages = 0
                    while (reader.hasNext()) {
                        require(++pages <= 2000)
                        reader.beginObject()
                        while (reader.hasNext()) when (reader.nextName()) {
                            "titles" -> { val read = ArrayList<Title>(); reader.beginArray(); while (reader.hasNext()) { require(read.size < 512); read.add(Title.from(strings(reader, 11))) }; reader.endArray(); target.appendTitles(read) }
                            else -> reader.skipValue()
                        }
                        reader.endObject()
                    }
                    reader.endArray()
                }
                else -> reader.skipValue()
            }
            reader.endObject()
        }
        require(schema in 1..SCHEMA)
        val done = writer ?: return null
        if (provider != null && provider != source.providerKey() || provider == null && !store.legacyProviderMatches(source)) return null
        // Older saved formats (no titles in the index) are re-downloaded instead.
        if (done.size == 0) return null
        return (if (complete) done.finish(labels) else done.checkpoint(labels)).copy(schema = schema)
            .also { store.delete("${prefix}index.enc"); runCatching { store.pruneCatalog(prefix, setOf("${prefix}keys.enc")) } }
    }
    /** Shared by background warming, explicit search and Library; consumers receive useful partial pages. */
    /** [waiting]: a screen shows nothing else until this download is saved, so it runs at normal priority. */
    fun load(source: Source, mode: String, scope: String = "", force: Boolean = false, labels: Map<String, String> = emptyMap(), waiting: Boolean = false, progress: (Snapshot) -> Unit = {}): Snapshot =
        load(source, mode, scope, force, labels, waiting, 0L, progress)!!
    /**
     * The whole list, waiting at most [waitMs] for it at normal priority (0: until it is saved). A list still arriving then
     * keeps downloading in the background for the next caller, and this returns null. On an onn 4K Plus with a 4K channel playing, about 130,000
     * movies took several minutes, and Library showed only its loading steps all that time.
     */
    fun loadWithin(source: Source, mode: String, force: Boolean, labels: Map<String, String>, waitMs: Long): Snapshot? =
        load(source, mode, "", force, labels, true, waitMs) {}
    private fun load(source: Source, mode: String, scope: String, force: Boolean, labels: Map<String, String>, waiting: Boolean, waitMs: Long, progress: (Snapshot) -> Unit): Snapshot? {
        fun fresh(value: Snapshot?) = value?.complete == true && value.chunks.all { it.titles.size == it.count } && !due(value, System.currentTimeMillis())
        val saved = cached(source, mode, scope)
        if (saved != null) progress(saved)
        if (!force && fresh(saved)) return saved!!
        val key = LoadKey(source.copy(name = ""), mode, scope)
        if (waiting) awaited.merge(key, 1, Int::plus)
        try { return loadShared(key, source, mode, scope, force, labels, waitMs, progress) }
        catch (_: java.util.concurrent.TimeoutException) { return null }
        finally { if (waiting) awaited.computeIfPresent(key) { _, count -> (count - 1).takeIf { it > 0 } } }
    }
    private fun loadShared(key: LoadKey, source: Source, mode: String, scope: String, force: Boolean, labels: Map<String, String>, waitMs: Long, progress: (Snapshot) -> Unit): Snapshot {
        fun fresh(value: Snapshot?) = value?.complete == true && value.chunks.all { it.titles.size == it.count } && !due(value, System.currentTimeMillis())
        return (if (scope.isEmpty()) jobs else categoryJobs).await(key, progress, waitMs) { publish ->
            val latest = cached(source, mode, scope)
            if (!force && fresh(latest)) return@await latest!!
            // Refreshing a complete catalog happens out of sight: Library keeps reading the complete copy in memory until
            // the new one is whole. Showing the half-downloaded copy pushed every screen onto its slow path for a minute.
            val quiet = scope.isEmpty() && latest?.complete == true && latest.schema >= SCHEMA && latest.count > 0
            fun download(paced: Boolean): Snapshot {
                val writer = Writer(source, mode, scope = scope, indexOnly = true, quiet = quiet)
                var published = 0L; var checkpoint = 0L
                var worked = android.os.SystemClock.currentThreadTimeMillis()
                // Whole catalogs download on background threads; while a screen waits for this one it runs at normal priority.
                val whole = scope.isEmpty(); var waited: Boolean? = null
                fun prioritize() { val now = awaited.containsKey(key); if (whole && now != waited) { waited = now; android.os.Process.setThreadPriority(awaitedPriority(now)) } }
                prioritize()
                val capped = try {
                    VodCatalog.stream(source, mode, scope.takeIf { it.isNotEmpty() }, lean = true) { batch ->
                        prioritize()
                        writer.append(batch)
                        // A refresh nobody is waiting for gives the processor back to a playing channel: it pauses for half the
                        // time it just worked. Waiting on the provider costs no processor time, so it adds no pause. A fixed
                        // 40 ms per 64 titles stretched a 32,000-title download past a minute, and that provider resets any
                        // response still running after about a minute, so the refresh never finished.
                        if (paced && waited != true) {
                            val used = android.os.SystemClock.currentThreadTimeMillis() - worked
                            if (used > 1) Thread.sleep(minOf(used / 2, QUIET_PAUSE_MS))
                            worked = android.os.SystemClock.currentThreadTimeMillis()
                        }
                        val now = android.os.SystemClock.elapsedRealtime()
                        if (!quiet && (published == 0L || now - published >= 750)) { publish(writer.snapshot(labels)); published = now }
                        if (latest?.complete != true && now - checkpoint >= 20000) { writer.checkpoint(labels); checkpoint = now }
                    }
                    false
                } catch (limit: SourceFailure) {
                    // A catalog past Spare's limits keeps the titles that fit. Failing left an unfinished copy, so every Library
                    // visit downloaded the same titles again (85 s on an onn 4K Pro) and still ended without the rows.
                    if (limit.problem != SourceProblem.LIMIT || writer.size == 0) throw limit
                    true
                }
                return writer.finish(labels, if (capped) VodCatalog.maxTitles else 0).also { saved ->
                    if (capped) "${if (mode == "movie") "Movies" else "Series"} list is larger than Spare keeps · first ${saved.count} titles saved".let { Diagnostics.library(it); Diagnostics.action(it) }
                }
            }
            val began = android.os.SystemClock.elapsedRealtime()
            try {
                try { download(paced = quiet) } catch (cut: java.io.IOException) {
                    // A provider that cuts off a long response gets one more try straight away, without pauses.
                    if (!quiet || cut is java.io.InterruptedIOException || Thread.currentThread().isInterrupted) throw cut
                    Diagnostics.library("Background check cut off after ${(android.os.SystemClock.elapsedRealtime() - began) / 1000} s · trying again without pauses")
                    download(paced = false)
                }.also(publish)
            } finally {
                // The pool thread goes back to background priority for whatever it runs next.
                if (scope.isEmpty()) android.os.Process.setThreadPriority(awaitedPriority(false))
            }
        }
    }
    inner class Writer(private val source: Source, private val mode: String, private val stamp: Long = System.currentTimeMillis(), private val scope: String = "", @Suppress("unused") private val indexOnly: Boolean = false, private val quiet: Boolean = false) {
        private val prefix = prefix(source, mode, scope)
        private val generation = UUID.randomUUID().toString()
        private val pending = ArrayList<Title>(512)
        private var count = 0
        private val whole = scope.isEmpty()
        private val dbKey = store.catalogDb.scopeKey(source, mode, scope)
        private val index = if (whole) Index.Builder(versions = mode == "movie") else null
        val size get() = count + pending.size
        init { synchronized(publishLock) { writers[prefix] = generation } }
        private fun requireCurrent() {
            if (Thread.currentThread().isInterrupted || writers[prefix] != generation) throw java.io.InterruptedIOException("Catalog import superseded")
        }
        fun append(entries: List<OnDemand>) {
            require(entries.size <= 64)
            appendTitles(entries.map { Title.from(it, source) })
        }
        fun appendTitles(titles: List<Title>) = synchronized(publishLock) {
            requireCurrent()
            if (titles.isEmpty()) return@synchronized
            pending.addAll(titles)
            // Show the first handful immediately, then amortize encryption and disk writes over larger pages.
            if (count == 0 || pending.size >= 512) flush()
        }
        private fun flush() {
            if (pending.isEmpty()) return
            val titles = pending.toList(); pending.clear()
            titles.chunked(512).forEach { page ->
                store.catalogDb.insert(dbKey, generation, count, page)
                index?.let { builder -> page.forEach(builder::add) }
                count += page.size
            }
        }
        private fun register(): Snapshot {
            val built = index?.build()
            if (built != null) indexes[indexKey(dbKey, generation)] = built
            return Snapshot(stamp, emptyList(), count, emptyMap(), complete = false, source = source, dbScope = dbKey, dbGen = generation, whole = whole)
        }
        fun snapshot(labels: Map<String, String>): Snapshot = synchronized(publishLock) {
            // Invalidation must cover partial publication as well as the saved copy.
            requireCurrent(); flush()
            register().copy(labels = labels).also { if (!quiet) remember(prefix, it) }
        }
        fun checkpoint(labels: Map<String, String>): Snapshot = save(labels, false)
        /** [capped]: the title limit this download stopped at, when it did. */
        fun finish(labels: Map<String, String>, capped: Int = 0): Snapshot = save(labels, true, capped)
        private fun save(labels: Map<String, String>, complete: Boolean, capped: Int = 0): Snapshot = synchronized(publishLock) {
            requireCurrent(); flush()
            val value = register().copy(labels = labels, complete = complete, capped = capped)
            val keep = heldGens(dbKey)
            store.catalogDb.publish(dbKey, generation, stamp, complete, count, source.providerKey(), labels, keep, capped)
            if (whole) indexes[indexKey(dbKey, generation)]?.let { built -> runCatching { store.write("${prefix}keys.enc", built.bytes(generation)) } }
            // Saving made this copy current and removed older copies' titles from the database: drop their indexes too,
            // except copies Library still has on screen (see [hold]).
            if (whole) indexes.keys.removeAll { it.startsWith(dbKey + "\n") && it != indexKey(dbKey, generation) && it.substringAfter('\n') !in keep }
            remember(prefix, value)
            value
        }
    }
    /** Sorted browsing materializes one category's matches once, then pages through that list. */
    // Compared by identity: a Snapshot holds every title, so structural equality would rescan the catalog.
    private class Sorted(val snapshot: Snapshot, val group: String?, val query: String, val sort: String, val items: List<OnDemand>) {
        fun matches(other: Snapshot, group: String?, query: String, sort: String) = snapshot === other && this.group == group && this.query == query && this.sort == sort
    }
    @Volatile private var sorted: Sorted? = null
    /** One saved category: read and decrypt only the rows a page needs. */
    /** Filter and search on the in-memory index, then read only the matching page of titles from the database. */
    private fun queryWhole(snapshot: Snapshot, group: String?, query: String, cursor: Int, limit: Int): Page {
        val index = indexOf(snapshot) ?: return Page(emptyList(), snapshot.count, false)
        if (snapshot.source == null) return Page(emptyList(), snapshot.count, false)
        val search = ChannelSearch.Query(query); val key = search.key
        val selected = (group ?: snapshot.scopeGroup)?.let { wanted -> if (wanted.startsWith("Category ")) wanted else snapshot.labels.entries.firstOrNull { it.value == wanted }?.let { "Category ${it.key}" } ?: wanted }
        val end = minOf(snapshot.count, index.size); val picked = ArrayList<Int>(limit); var pos = cursor.coerceAtLeast(0)
        // One version of each movie: a version is left out when an earlier one of the same movie also matches.
        val accept: (Int) -> Boolean = { at -> (selected == null || index.cats[at] == selected) && (key.isEmpty() || search.matches(index.keys[at])) }
        while (pos < end && picked.size < limit) {
            if (accept(pos) && !index.hidden(pos, accept)) picked.add(pos)
            pos++
            if (pos and 4095 == 0 && Thread.currentThread().isInterrupted) throw java.io.InterruptedIOException("Catalog query cancelled")
        }
        return Page(listed(snapshot, index, picked, snapshot::label), pos, picked.size == limit && pos < end)
    }
    private fun queryStored(snapshot: Snapshot, query: String, cursor: Int, limit: Int): Page {
        val source = snapshot.source!!; val search = ChannelSearch.Query(query); val key = search.key; val result = mutableListOf<OnDemand>(); var offset = cursor
        while (true) {
            if (Thread.currentThread().isInterrupted) throw java.io.InterruptedIOException("Catalog query cancelled")
            val rows = store.catalogDb.titles(snapshot.dbScope!!, snapshot.dbGen!!, offset, 160)
            if (rows.isEmpty()) break
            rows.forEachIndexed { index, title ->
                if (available(source, title.id) && (key.isEmpty() || search.matches(title.key))) {
                    result.add(title.item(source).let { it.copy(category = snapshot.label(it.category)) })
                    if (result.size == limit) { val next = offset + index + 1; return Page(result, next, next < snapshot.count) }
                }
            }
            offset += rows.size
        }
        return Page(result, snapshot.count, false)
    }
    fun query(snapshot: Snapshot, group: String?, query: String, cursor: Int = 0, limit: Int = 80, sort: String = SORT_PROVIDER): Page {
        require(limit in 1..160 && sort in SORTS)
        if (sort != SORT_PROVIDER) {
            val all = sorted?.takeIf { it.matches(snapshot, group, query, sort) }?.items ?: run {
                val matches = ArrayList<OnDemand>(); var next = 0
                while (true) { val page = query(snapshot, group, query, next, 160); matches.addAll(page.entries); if (!page.more || page.entries.isEmpty()) break; next = page.cursor }
                sortTitles(matches, sort).also { sorted = Sorted(snapshot, group, query, sort, it) }
            }
            val end = minOf(all.size, cursor + limit)
            return Page(if (cursor < end) all.subList(cursor, end).toList() else emptyList(), end, end < all.size)
        }
        if (snapshot.whole && snapshot.dbScope != null && snapshot.dbGen != null && snapshot.source != null) return queryWhole(snapshot, group, query, cursor, limit)
        if (snapshot.dbScope != null && snapshot.dbGen != null && snapshot.source != null) return queryStored(snapshot, query, cursor, limit)
        val search = ChannelSearch.Query(query); val key = search.key; val result = mutableListOf<OnDemand>(); var offset = 0
        val selectedGroup = group ?: snapshot.scopeGroup
        for (chunk in snapshot.chunks) {
            if (Thread.currentThread().isInterrupted) throw java.io.InterruptedIOException("Catalog query cancelled")
            if (offset + chunk.count <= cursor || (selectedGroup != null && chunk.groups.none { it == selectedGroup || snapshot.label(it) == selectedGroup }) ||
                (key.isNotEmpty() && chunk.keys.isNotEmpty() && chunk.keys.none { search.matches(it) })) { offset += chunk.count; continue }
            val items = if (chunk.titles.isNotEmpty() && snapshot.source != null) chunk.titles.map { it.item(snapshot.source) } else synchronized(memory) { memory[chunk.file] } ?: run {
                val bytes = store.read(chunk.file) ?: error("Catalog page missing")
                val array = JSONArray(bytes.toString(Charsets.UTF_8)); require(array.length() <= 512)
                List(array.length()) { OnDemand.from(array.getJSONObject(it)) }.also { synchronized(memory) { memory[chunk.file] = it } }
            }
            items.forEachIndexed { index, item ->
                if (offset + index >= cursor && (snapshot.source == null || available(snapshot.source, item.id)) && (selectedGroup == null || item.category == selectedGroup || snapshot.label(item.category) == selectedGroup) && (key.isEmpty() || search.matches(chunk.keys.getOrNull(index) ?: ChannelSearch.key(item.title)))) {
                    result.add(item.copy(category = snapshot.label(item.category)))
                    if (result.size == limit) { val next = offset + index + 1; return Page(result, next, next < snapshot.count) }
                }
            }
            offset += chunk.count
        }
        return Page(result, snapshot.count, false)
    }
    companion object {
        private val indexes = java.util.concurrent.ConcurrentHashMap<String, Index>()
        private val regrouping = java.util.Collections.newSetFromMap(java.util.concurrent.ConcurrentHashMap<String, Boolean>())
        /** 4 adds each title's provider "added" time and rating; older saved catalogs are refreshed once. */
        const val SCHEMA = 4
        /** The longest pause a background refresh takes after one batch of titles. */
        internal const val QUIET_PAUSE_MS = 40L
        /** A saved catalog this old is refreshed in the background when Library opens it. */
        const val REFRESH_AFTER = 6 * 3600000L
        /** Whether a saved copy is old enough (or from an older format) to refresh. */
        fun due(snapshot: Snapshot, now: Long) = snapshot.schema < SCHEMA || outgrown(snapshot) || now - snapshot.updated !in 0 until REFRESH_AFTER
        /** A copy cut short by a lower title limit than Spare has now: it downloads again at once, not after [REFRESH_AFTER]. */
        fun outgrown(snapshot: Snapshot) = snapshot.capped in 1 until VodCatalog.maxTitles
        const val SORT_PROVIDER = "Provider order"
        const val SORT_TITLE = "A–Z"
        const val SORT_NEWEST = "Newest"
        val SORTS = listOf(SORT_PROVIDER, SORT_TITLE, SORT_NEWEST)
        private val providerPrefix = Regex("^\\s*[A-Za-z0-9]{2,4}\\s*[|:]\\s*")
        private val article = Regex("^(?:the|a|an)\\s+", RegexOption.IGNORE_CASE)
        /** A–Z ignores provider tags ("EN | ") and leading articles ("The Batman" sorts under B). */
        internal fun sortKey(title: String) = ChannelSearch.key(article.replace(providerPrefix.replace(title, ""), ""))
        internal fun sortTitles(items: List<OnDemand>, sort: String): List<OnDemand> {
            if (sort != SORT_TITLE && sort != SORT_NEWEST) return items
            // sortedBy would recompute the key on every comparison (millions of regex runs for a big category).
            class Keyed(val item: OnDemand, val key: String, val year: Int)
            val keyed = items.map { Keyed(it, sortKey(it.title), if (sort == SORT_NEWEST) it.year.toIntOrNull() ?: 0 else 0) }
            return (if (sort == SORT_TITLE) keyed.sortedBy { it.key } else keyed.sortedWith(compareByDescending<Keyed> { it.year }.thenBy { it.key })).map { it.item }
        }
    }
}
