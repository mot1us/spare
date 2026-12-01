package io.github.mot1us.spare

import android.os.Handler
import android.os.Looper
import java.time.LocalDate
import java.util.concurrent.Executors

/** Date requests are debounced, bounded and independent of playlist/player work. */
class SportsCalendarLoader(private val store: SecureStore,
    private val load: (LocalDate, Set<String>) -> LiveSportsSnapshot,
    private val update: (LocalDate, LiveSportsSnapshot, Boolean, Boolean) -> Unit) {
    private val handler = Handler(Looper.getMainLooper())
    private val worker = Executors.newFixedThreadPool(1) { task -> Thread({ android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND); task.run() }, "spare-calendar") } as java.util.concurrent.ThreadPoolExecutor
    // Main thread only. Holds the month being filled (issue #16) plus a few days around it.
    private val cache = linkedMapOf<String, LiveSportsSnapshot>()
    private fun key(day: LocalDate, leagues: Set<String>) = "$day:${leagues.sorted().joinToString(",")}"
    private fun remember(key: String, snapshot: LiveSportsSnapshot) { cache.remove(key); cache[key] = snapshot; while (cache.size > CACHE_DAYS) cache.remove(cache.keys.first()) }
    private val prefetcher = Executors.newSingleThreadExecutor { task -> Thread({ android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND); task.run() }, "spare-calendar-month") }
    @Volatile private var prefetchEpoch = 0
    private var prefetchTask: java.util.concurrent.Future<*>? = null
    /**
     * Fills a month in the background so every day shows its games without being visited (issue #16). ESPN answers one
     * day at a time (date ranges are rejected), so days load one by one, nearest to [from] first, with a pause between
     * them; a day already loaded counts at once. A new month, new leagues or closing the calendar stops it.
     *
     * [count] runs on the loading thread. [counted] gets the day counts in batches, at most about once a second, with how
     * many of the month's days are done: each batch redraws the calendar over the playing video, and on an onn 4K Pro a
     * redraw per day (with the day count computed on the screen thread) cost the video a frame now and then.
     */
    fun prefetch(days: List<LocalDate>, from: LocalDate, leagues: Set<String>, count: (LocalDate, LiveSportsSnapshot) -> Int,
        counted: (Map<LocalDate, Int>, Int, Int) -> Unit) {
        stopPrefetch(); if (closed || leagues.isEmpty()) return
        val token = prefetchEpoch; val now = System.currentTimeMillis(); val today = LocalDate.now()
        val order = days.distinct().sortedWith(compareBy({ kotlin.math.abs(java.time.temporal.ChronoUnit.DAYS.between(from, it)) }, { it }))
        // A saved day is kept for half an hour; today's games change, so today is always asked again.
        val saved = order.associateWith { cache[key(it, leagues)] }
        val wanted = order.filter { day -> saved[day].let { it == null || day == today || now - it.checked !in 0..PREFETCH_KEEP_MS } }
        val total = order.size
        prefetchTask = prefetcher.submit {
            val batch = linkedMapOf<LocalDate, Int>(); var done = 0; var posted = 0L
            fun post(final: Boolean) {
                if (batch.isEmpty() && !final) return
                val counts = batch.toMap(); val finished = done; batch.clear(); posted = System.currentTimeMillis()
                handler.post { if (!closed && token == prefetchEpoch) counted(counts, finished, total) }
            }
            fun stopped() = Thread.currentThread().isInterrupted || token != prefetchEpoch
            saved.forEach { (day, snapshot) -> if (snapshot != null && day !in wanted) { runCatching { batch[day] = count(day, snapshot) }; done++ } }
            post(wanted.isEmpty())
            for (day in wanted) {
                if (stopped()) return@submit
                val fresh = runCatching { load(day, leagues) }.getOrNull()
                if (stopped()) return@submit
                if (fresh != null && (fresh.leagues.isNotEmpty() || fresh.events.isNotEmpty())) {
                    runCatching { batch[day] = count(day, fresh) }
                    handler.post { if (!closed && token == prefetchEpoch) remember(key(day, leagues), fresh) }
                } else saved[day]?.let { old -> runCatching { batch[day] = count(day, old) } }
                done++
                if (done == total) post(true) else if (System.currentTimeMillis() - posted >= PREFETCH_BATCH_MS) post(false)
                try { Thread.sleep(PREFETCH_PAUSE_MS) } catch (_: InterruptedException) { return@submit }
            }
        }
    }
    fun stopPrefetch() { ++prefetchEpoch; prefetchTask?.cancel(true); prefetchTask = null }
    private companion object { const val CACHE_DAYS = 48; const val PREFETCH_PAUSE_MS = 250L; const val PREFETCH_BATCH_MS = 1000L; const val PREFETCH_KEEP_MS = 30 * 60000L }
    private var task: java.util.concurrent.Future<*>? = null
    private var epoch = 0
    private var closed = false
    private var activeKey: String? = null
    private var running = false
    fun request(day: LocalDate, leagues: Set<String>, seed: LiveSportsSnapshot, force: Boolean = false) {
        val key = key(day, leagues)
        if (!force && activeKey == key && running) return
        cancel(); if (closed) return
        val token = epoch; activeKey = key; running = true
        val cached = cache[key]
        // A day the month fill loaded in the last half hour opens as it is (not today: today's games change). Measured on
        // an onn 4K Pro: asking again on every day the cursor crossed kept the main thread busy and the spinner drawing.
        val now = System.currentTimeMillis()
        val usable = cached != null && cached.leagues.containsAll(leagues) && (cached.fresh(now) || day != LocalDate.now() && now - cached.checked in 0..PREFETCH_KEEP_MS)
        if (!force && cached != null && usable) { running = false; update(day, cached, false, false); refreshLater(day, leagues, cached, token); return }
        val initial = cached ?: seed
        update(day, initial, true, false)
        handler.postDelayed({
            if (closed || token != epoch) return@postDelayed
            task = worker.submit {
                val disk = if (cached == null) runCatching { store.read("sports-schedule-$day.enc")?.let { SportsSchedule.from(org.json.JSONObject(it.toString(Charsets.UTF_8))) } }.getOrNull() else null
                if (disk != null) handler.post { if (!closed && token == epoch) update(day, disk, true, false) }
                val fresh = runCatching { load(day, leagues) }.getOrDefault(LiveSportsSnapshot.EMPTY)
                handler.post {
                    if (closed || token != epoch) return@post
                    running = false
                    val available = fresh.leagues.isNotEmpty() || fresh.events.isNotEmpty()
                    val result = if (available) fresh else disk ?: initial
                    if (available) remember(key, fresh)
                    update(day, result, false, !fresh.leagues.containsAll(leagues))
                    refreshLater(day, leagues, result, token)
                }
            }
        }, 350)
    }
    private fun refreshLater(day: LocalDate, leagues: Set<String>, saved: LiveSportsSnapshot, token: Int) {
        if (day == LocalDate.now()) handler.postDelayed({ if (!closed && token == epoch) request(day, leagues, saved, true) }, 60000)
    }
    fun cancel() { ++epoch; activeKey = null; running = false; handler.removeCallbacksAndMessages(null); task?.cancel(true); worker.queue.clear() }
    fun close() { closed = true; cancel(); stopPrefetch(); worker.shutdownNow(); prefetcher.shutdownNow(); cache.clear() }
}
