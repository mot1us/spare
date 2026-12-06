package io.github.mot1us.spare

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.core.graphics.scale
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.View
import android.widget.ImageView
import java.lang.ref.WeakReference
import java.util.WeakHashMap
import android.util.LruCache
import java.util.concurrent.ConcurrentHashMap

/**
 * Ask for the final power-of-two sample up front. A 513 px poster at a 256 px target
 * previously decoded at quarter size only to discard it and decode again at half size.
 */
internal inline fun sampleArtwork(edge: Int, target: Int, read: (Int) -> Bitmap?): Bitmap? {
    require(target > 0 && edge in 1..4096)
    var sample = 1
    while ((edge + sample - 1) / sample > target) sample *= 2
    val minimum = target * 3 / 4
    if (sample > 1 && (edge + sample - 1) / sample < minimum) {
        // Even rounded up this would be too small. Keep the smaller sample as a decoder fallback.
        return read(sample / 2) ?: read(sample)
    }
    val image = read(sample) ?: return null
    // A decoder may round down on an odd edge exactly at the threshold.
    if (sample == 1 || maxOf(image.width, image.height) >= minimum) return image
    val larger = read(sample / 2) ?: return image
    image.recycle()
    return larger
}

/**
 * Posters pass [opaque] = true: RGB_565 halves memory (twice as many fit in the cache) and they never need mipmaps.
 * [source] maps the catalog's address to the one actually downloaded and saved (a smaller rendition of the same image).
 * Callers that draw the same image at different sizes pass a decode size below [maxDimension]; each size is cached on its own.
 */
class LogoLoader(private val maxDimension: Int = 256, cacheBytes: Int = 4 * 1024 * 1024, private val files: ImageFiles? = null, private val opaque: Boolean = false, threads: Int = 2,
    private val source: (String) -> String = { it },
    /** Let new work replace an old backlog while drawing each newly visible row in bind order. */
    private val dropOldest: Boolean = false) {
    private class Job(val drop: () -> Unit, private val work: () -> Unit) : Runnable { override fun run() = work() }
    private class RecentQueue(private val limit: Int) : java.util.concurrent.LinkedBlockingQueue<Runnable>() {
        override fun offer(job: Runnable): Boolean {
            super.offer(job)
            while (size > limit) {
                val oldest = poll() as? Job ?: break
                oldest.drop()
            }
            return true
        }
    }
    /** Names this loader's images in the Sports opening trace of the performance report. */
    var trace: String? = null
    private fun pool(threads: Int) = java.util.concurrent.ThreadPoolExecutor(threads, threads, 0L, java.util.concurrent.TimeUnit.MILLISECONDS,
        if (dropOldest) RecentQueue(32) else java.util.concurrent.LinkedBlockingQueue(), namedThreads("artwork"))
    private val waitingLimit = if (dropOldest) 80 else 48
    private fun size(dimension: Int) = if (dimension <= 0) maxDimension else dimension.coerceAtMost(maxDimension)
    private fun key(url: String, dimension: Int) = if (dimension == maxDimension) url else "$url\n$dimension"
    private val cache = object : LruCache<String, Bitmap>(cacheBytes) { override fun sizeOf(key: String, value: Bitmap) = value.byteCount }
    private val pending = mutableMapOf<String, MutableList<(Bitmap?) -> Unit>>()
    private class Binding(val url: String, val http: Boolean, val dimension: Int, var loaded: ((Bitmap?) -> Unit)?) {
        var waiting = false
        var complete = false
        var attempts = 0
        var retryAt = 0L
        var deadline = SystemClock.uptimeMillis() + 30000
        var attached: View.OnAttachStateChangeListener? = null
        var laidOut: View.OnLayoutChangeListener? = null
    }
    private val bindings = WeakHashMap<ImageView, Binding>()
    private val retries = WeakHashMap<ImageView, Binding>()
    private class Failure(val until: Long, val attempts: Int)
    private val failed = ConcurrentHashMap<String, Failure>()
    private val workers = pool(threads)
    /** One thread, in order: saved images are quick to read, and a strict order keeps the download line bounded. */
    private val readers = pool(1)
    /**
     * Images accepted but not yet started by a download thread: in either line, or in the reader's hands between them.
     * One count for the whole path; checking each line separately let an image through while another was moving
     * between lines, and a detached one then downloaded in the background.
     */
    private val waiting = java.util.concurrent.atomic.AtomicInteger()
    private fun started() { waiting.updateAndGet { maxOf(0, it - 1) } }
    private val handler = Handler(Looper.getMainLooper())
    @Volatile private var closed = false
    @Volatile private var paused = false
    @Volatile private var generation = 0
    /** A retained Library tile can outlive the callbacks cancelled by pause(). */
    internal val bindingSession: Int? get() = if (paused || closed) null else generation
    private var retryPosted = false
    private var retryWhen = 0L
    private val visibleBounds = android.graphics.Rect()
    private val retryImages = Runnable {
        retryPosted = false
        if (!closed && !paused) {
            val now = SystemClock.uptimeMillis()
            var checked = 0
            // Taking one snapshot allows load() and forget() to change the retry set safely.
            for ((view, binding) in retries.map { it.key to it.value }) {
                if (retries[view] !== binding) continue
                when {
                    now >= binding.deadline -> forget(view, binding)
                    !visible(view) -> scheduleRetryAt(binding.deadline)
                    now < binding.retryAt -> scheduleRetryAt(minOf(binding.retryAt, binding.deadline))
                    checked >= 4 -> scheduleRetryAt(now)
                    else -> {
                        checked++
                        load(view, binding)
                    }
                }
            }
        }
    }
    fun get(url: String, http: Boolean, dimension: Int = 0, redraw: () -> Unit): Bitmap? = request(url, http, size(dimension), { redraw() })
    /** An already decoded copy at this size, without starting a load. */
    fun peek(url: String, dimension: Int = 0): Bitmap? = if (url.isBlank()) null else cache.get(key(url, size(dimension)))

    /** Deliver the decoded bitmap to this binding, even if the memory cache evicts it.
     * A completed image never triggers another card's fetch or whole-rail redraw. */
    fun bind(view: ImageView, url: String, http: Boolean = false, dimension: Int = 0, loaded: ((Bitmap?) -> Unit)? = null) {
        val previous = bindings[view]
        if (previous?.url == url && previous.http == http && previous.dimension == size(dimension)) {
            // Rows can share a poster URL. A recycled tile owns the eventual fade and placeholder now.
            if (!previous.complete && loaded != null) previous.loaded = loaded
            return
        }
        if (previous != null) forget(view, previous)
        if (closed || paused || url.isBlank() || !Network.allowed(url, http)) {
            view.setImageDrawable(null); loaded?.invoke(null); return
        }
        val binding = Binding(url, http, size(dimension), loaded); bindings[view] = binding
        binding.attached = object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) {
                binding.deadline = SystemClock.uptimeMillis() + 30000
                scheduleRetry(v as ImageView, binding)
            }
            override fun onViewDetachedFromWindow(v: View) = Unit
        }.also(view::addOnAttachStateChangeListener)
        // Attachment precedes the first layout: it can still have an empty visible
        // rectangle then. Wake again once layout makes the image eligible to retry.
        binding.laidOut = View.OnLayoutChangeListener { image, _, _, _, _, _, _, _, _ -> scheduleRetry(image as ImageView, binding) }
            .also(view::addOnLayoutChangeListener)
        load(view, binding, initial = true)
    }

    private fun load(view: ImageView, binding: Binding, initial: Boolean = false) {
        retries.remove(view)
        val target = WeakReference(view)
        fun apply(bitmap: Bitmap?, arrived: Boolean = false) {
            val image = target.get() ?: return
            if (bindings[image] !== binding) return
            binding.waiting = false
            binding.complete = bitmap != null
            if (bitmap == null) { if (image.drawable != null) image.setImageDrawable(null) }
            else if ((image.drawable as? android.graphics.drawable.BitmapDrawable)?.bitmap !== bitmap) {
                image.setImageBitmap(bitmap)
                image.animate().cancel()
                val duration = Motion.panel
                if (arrived && opaque && image.isShown && duration > 0L) {
                    image.alpha = 0f
                    image.animate().alpha(1f).setDuration(duration).setInterpolator(android.view.animation.DecelerateInterpolator()).start()
                } else image.alpha = 1f
            }
            val loaded = binding.loaded
            if (bitmap != null) binding.loaded = null
            loaded?.invoke(bitmap)
            if (bindings[image] !== binding) return
            if (bitmap != null) {
                binding.attached?.let(image::removeOnAttachStateChangeListener); binding.attached = null
                binding.laidOut?.let(image::removeOnLayoutChangeListener); binding.laidOut = null
            } else if (binding.attempts >= 3 || SystemClock.uptimeMillis() >= binding.deadline) forget(image, binding)
            else {
                binding.retryAt = maxOf(SystemClock.uptimeMillis() + 1000, failed[binding.url]?.until ?: 0)
                scheduleRetry(image, binding)
            }
        }
        // While a remote key is held the list is flying past: show placeholders and load what is on screen once it stops.
        if (SystemClock.uptimeMillis() < quietUntil && cache.get(key(binding.url, binding.dimension)) == null) {
            if (initial) { if (view.drawable != null) view.setImageDrawable(null); binding.loaded?.invoke(null) }
            binding.retryAt = quietUntil; scheduleRetry(view, binding); return
        }
        val bitmap = request(binding.url, binding.http, binding.dimension, { apply(it, arrived = true) }) { binding.waiting = true; binding.attempts++ }
        if (bitmap != null) apply(bitmap)
        else if (initial) {
            if (view.drawable != null) view.setImageDrawable(null)
            binding.loaded?.invoke(null)
        }
        // Queue pressure and a cooldown do not have a completion callback. Keep the
        // visible binding alive so it can join the bounded worker queue later.
        if (bitmap == null && !binding.waiting && bindings[view] === binding) {
            binding.retryAt = maxOf(SystemClock.uptimeMillis() + 1000, failed[binding.url]?.until ?: 0)
            scheduleRetry(view, binding)
        }
    }

    private fun visible(view: ImageView) = view.isAttachedToWindow && view.isShown && view.getGlobalVisibleRect(visibleBounds)
    private fun forget(view: ImageView, binding: Binding) {
        if (bindings[view] === binding) { bindings.remove(view); retries.remove(view) }
        binding.loaded = null
        binding.attached?.let(view::removeOnAttachStateChangeListener); binding.attached = null
        binding.laidOut?.let(view::removeOnLayoutChangeListener); binding.laidOut = null
    }
    private fun scheduleRetry(view: ImageView, binding: Binding) {
        if (closed || paused || binding.waiting || binding.complete || bindings[view] !== binding) return
        retries[view] = binding
        scheduleRetryAt(minOf(binding.retryAt, binding.deadline))
    }
    /** Scheduling a single image never walks the other views or calculates their visibility. */
    private fun scheduleRetryAt(next: Long) {
        val now = SystemClock.uptimeMillis()
        val whenReady = maxOf(now + 60, next)
        if (retryPosted && retryWhen <= whenReady) return
        handler.removeCallbacks(retryImages)
        retryPosted = true
        retryWhen = whenReady
        handler.postDelayed(retryImages, whenReady - now)
    }

    private fun request(url: String, http: Boolean, dimension: Int, redraw: (Bitmap?) -> Unit, warm: Boolean = false, queued: () -> Unit = {}): Bitmap? {
        if (url.isBlank() || !Network.allowed(url, http)) return null
        val key = key(url, dimension)
        cache.get(key)?.let { return it }
        if (closed || (paused && !warm) || !Network.allowed(url, http) || unavailable(url)) return null
        synchronized(pending) {
            pending[key]?.let { if (it.size < 32) { it.add(redraw); queued() }; return null }
            if (waiting.get() >= waitingLimit) return null
            pending[key] = mutableListOf(redraw); queued(); waiting.incrementAndGet()
        }
        val token = generation; val queuedAt = SystemClock.uptimeMillis()
        fun stale() = closed || (paused && !warm) || token != generation
        fun finish(bitmap: Bitmap?, startedAt: Long) {
            if (bitmap != null && !closed) cache.put(key, bitmap)
            if (opaque) Diagnostics.poster(startedAt - queuedAt, SystemClock.uptimeMillis() - startedAt, bitmap != null)
            trace?.let { Diagnostics.sports("$it ${if (bitmap != null) "loaded" else "failed"} · waited ${startedAt - queuedAt} ms · took ${SystemClock.uptimeMillis() - startedAt} ms") }
            if (token != generation) return
            if (bitmap == null) {
                val attempts = ((failed[url]?.attempts ?: 0) + 1).coerceAtMost(3)
                val delay = when (attempts) { 1 -> 1500L; 2 -> 5000L; else -> 30000L }
                failed[url] = Failure(SystemClock.uptimeMillis() + delay, attempts)
            } else failed.remove(url)
            while (failed.size > 256) failed.keys.firstOrNull()?.let(failed::remove)
            val callbacks = synchronized(pending) { pending.remove(key).orEmpty() }
            handler.post { if (!closed && !paused && token == generation) callbacks.forEach { it(bitmap) } }
        }
        // The sized address is worked out on the image threads, never the screen's.
        fun address() = source(url).takeIf { it == url || Network.allowed(it, http) } ?: url
        // Let go before it started: free its place and tell its image, which asks again if it is still on screen.
        fun giveUp() {
            started()
            val callbacks = synchronized(pending) { pending.remove(key).orEmpty() }
            handler.post { if (!closed && !paused && token == generation) callbacks.forEach { it(null) } }
        }
        fun download() = workers.execute(Job(::giveUp) {
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND)
            started()
            if (stale()) return@Job
            val startedAt = SystemClock.uptimeMillis()
            val address = address()
            val fetch = { Network.get(address, http, 2 * 1024 * 1024, timeoutMs = 4000) }
            finish(runCatching { decode(files?.bytes(address, fetch) ?: fetch(), dimension) }.getOrNull(), startedAt)
        })
        // Posters already saved on this TV are read and decoded by their own threads, so they never wait in line
        // behind downloads that can take seconds each.
        if (files == null) download() else readers.execute(Job(::giveUp) {
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND)
            if (stale()) { started(); return@Job }
            val startedAt = SystemClock.uptimeMillis()
            val saved = runCatching { files?.saved(address()) }.getOrNull()
            // A saved copy, or giving up, ends this image's wait here; a download keeps it counted until a thread takes it.
            if (saved != null) started()
            if (saved == null) {
                // No saved copy and the download line is full: give up this time, as request() does, so a visible
                // image retries later and a detached one is simply forgotten instead of waiting in a long line.
                if ((dropOldest || workers.queue.size < 48) && !closed && runCatching { download() }.isSuccess) return@Job
                giveUp()
                return@Job
            }
            finish(runCatching { decode(saved, dimension) }.getOrNull(), startedAt)
        })
        return null
    }
    internal fun decode(bytes: ByteArray, dimension: Int): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }; BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        require(bounds.outWidth in 1..4096 && bounds.outHeight in 1..4096)
        val decoded = sampleArtwork(maxOf(bounds.outWidth, bounds.outHeight), dimension) { sample ->
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply {
                inSampleSize = sample
                if (opaque) inPreferredConfig = Bitmap.Config.RGB_565
            })
        } ?: return null
        // A small overshoot keeps artwork sharp. Bound larger results to the tile's cache budget.
        val edge = maxOf(decoded.width, decoded.height)
        val sized = if (edge <= dimension + dimension / 8) decoded else {
            val scale = dimension.toFloat() / edge
            decoded.scale(maxOf(1, (decoded.width * scale).toInt()), maxOf(1, (decoded.height * scale).toInt()), filter = true)
                .also { if (it !== decoded) decoded.recycle() }
        }
        return sized.apply { if (!opaque) setHasMipMap(true) }
    }
    fun unavailable(url: String): Boolean = failed[url]?.let { SystemClock.uptimeMillis() < it.until } ?: false
    fun prefetch(url: String, http: Boolean = false, dimension: Int = 0) { if (SystemClock.uptimeMillis() >= quietUntil) get(url, http, dimension) {} }
    @Volatile private var quietUntil = 0L
    /** Hold new poster loads for [millis]; called on every repeat of a held remote key. Posters already in memory still show at once. */
    fun quiet(millis: Long = 250) { quietUntil = SystemClock.uptimeMillis() + millis }
    /** Milliseconds until held-key scrolling is considered over; 0 when it already is. */
    fun quietFor(): Long = (quietUntil - SystemClock.uptimeMillis()).coerceAtLeast(0)
    /** Images asked for and not yet started: read-ahead waits until the ones on screen have all begun. */
    val backlog get() = waiting.get()
    /** Load into the caches while the panel is closed, so the next open shows posters at once. */
    fun warm(url: String, http: Boolean = false, dimension: Int = 0) { request(url, http, size(dimension), {}, warm = true) }
    private fun clearBindings() { bindings.entries.toList().forEach { (view, binding) -> forget(view, binding) } }
    fun trim() { cache.evictAll() }
    fun pause() { clearBindings(); paused = true; ++generation; workers.queue.clear(); readers.queue.clear(); waiting.set(0); synchronized(pending) { pending.clear() }; handler.removeCallbacksAndMessages(null); retryPosted = false }
    fun resume() { paused = false }
    fun close() { clearBindings(); closed = true; workers.shutdownNow(); readers.shutdownNow(); synchronized(pending) { pending.clear() }; handler.removeCallbacksAndMessages(null); retryPosted = false; cache.evictAll() }
}
