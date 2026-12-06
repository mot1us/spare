package io.github.mot1us.spare

import android.graphics.Bitmap
import android.graphics.Color
import android.widget.FrameLayout
import android.widget.ImageView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@androidx.media3.common.util.UnstableApi
@RunWith(AndroidJUnit4::class)
class LogoLoaderDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private fun png() = ByteArrayOutputStream().also { output ->
        Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888).apply {
            eraseColor(Color.BLUE); compress(Bitmap.CompressFormat.PNG, 100, output); recycle()
        }
    }.toByteArray()

    private fun withActivity(test: (ActivityScenario<MainActivity>) -> Unit) {
        val store = SecureStore(context); val sources = store.sources(); val active = store.active
        store.saveSources(emptyList())
        try { ActivityScenario.launch(MainActivity::class.java).use(test) }
        finally { store.saveSources(sources); store.active = active }
    }
    private fun await(message: String, timeout: Long = 5000, condition: () -> Boolean) {
        val end = android.os.SystemClock.uptimeMillis() + timeout
        while (android.os.SystemClock.uptimeMillis() < end) {
            if (condition()) return
            Thread.sleep(30)
        }
        assertTrue(message, condition())
    }
    private fun hasImage(image: ImageView): Boolean {
        var ready = false
        instrumentation.runOnMainSync { ready = image.drawable != null }
        return ready
    }

    @Test fun aSlowDownloadNeverHoldsUpLookingForOtherSavedImages() {
        val files = GuideLogoFiles(context, "lock-test-"); val bytes = png(); val hold = CountDownLatch(1); val started = CountDownLatch(1)
        val slow = Thread { runCatching { files.bytes("https://images.example/slow.png") { started.countDown(); hold.await(10, TimeUnit.SECONDS); bytes } } }.apply { start() }
        try {
            assertTrue(started.await(5, TimeUnit.SECONDS))
            val began = android.os.SystemClock.uptimeMillis()
            // More names than there are shared locks, so some of them share the slow download's lock.
            repeat(200) { assertNull(files.saved("https://images.example/other-$it.png")) }
            assertTrue("Saved-image checks waited for an unrelated download", android.os.SystemClock.uptimeMillis() - began < 2000)
            hold.countDown(); slow.join(5000)
            assertArrayEquals(bytes, files.saved("https://images.example/slow.png"))
        } finally {
            hold.countDown(); slow.join(5000)
            context.filesDir.listFiles { _, name -> name.startsWith("lock-test-") }?.forEach { it.delete() }
        }
    }

    @Test fun posterQueueKeepsTheNewestWorkInLeftToRightOrder() {
        val bytes = png()
        val first = CountDownLatch(1)
        val release = CountDownLatch(1)
        val order = java.util.Collections.synchronizedList(mutableListOf<Int>())
        val loader = LogoLoader(files = object : ImageFiles {
            override fun bytes(url: String, fetch: () -> ByteArray): ByteArray {
                order += url.substringAfterLast('/').toInt()
                first.countDown()
                check(release.await(8, TimeUnit.SECONDS))
                return bytes
            }
        }, threads = 1, dropOldest = true)
        val answered = AtomicInteger()
        fun request(index: Int) { loader.get("https://images.example/$index", false) { answered.incrementAndGet() } }
        try {
            instrumentation.runOnMainSync { request(0) }
            assertTrue(first.await(5, TimeUnit.SECONDS))
            instrumentation.runOnMainSync { (1..69).forEach(::request) }
            // The busy worker forces a backlog. The surviving row should still load from its first tile.
            await("On overflow, 37 queued posters are dropped") { answered.get() == 37 }
            release.countDown()
            await("All requests have finished") { answered.get() == 70 }
            assertEquals(listOf(0) + (38..69).toList(), order)
        } finally {
            release.countDown()
            instrumentation.runOnMainSync { loader.close() }
        }
    }

    @Test fun bannerRevealsLateArtworkAndSkipsTitlesPassedOnTheRemote() = withActivity { scenario ->
        val bytes = png()
        val gate = CountDownLatch(1)
        val hits = java.util.concurrent.CopyOnWriteArrayList<String>()
        val loader = LogoLoader(opaque = true, files = object : ImageFiles {
            override fun bytes(url: String, fetch: () -> ByteArray): ByteArray {
                hits.add(url.substringAfterLast('/'))
                check(gate.await(5, TimeUnit.SECONDS))
                return bytes
            }
        })
        lateinit var art: LibraryBackdrop
        fun visible(): List<ImageView> = (0 until art.childCount).map { art.getChildAt(it) }
            .filterIsInstance<ImageView>().filter { it.isShown && it.drawable != null && it.alpha == 1f }
        try {
            scenario.onActivity { activity ->
                art = LibraryBackdrop(activity, loader)
                activity.addContentView(art, FrameLayout.LayoutParams(640, 220))
                art.show("https://images.example/first.png", false)
                assertTrue(visible().isEmpty())
            }
            gate.countDown()
            await("Cold artwork is revealed when it arrives") {
                var shown = false
                instrumentation.runOnMainSync { shown = visible().size == 1 }
                shown
            }
            scenario.onActivity {
                art.show("https://images.example/second.png", false)
                art.show("https://images.example/passed.png", false)
            }
            // A burst of separate presses can be slower than the first tap's normal settle delay.
            Thread.sleep(240)
            scenario.onActivity {
                art.show("https://images.example/last.png", false)
                assertEquals("The previous artwork stays until its replacement arrives", 1, visible().size)
            }
            await("Settled title requested") { hits.contains("last.png") }
            assertEquals(listOf("first.png", "last.png"), hits.toList())
            scenario.onActivity { art.clear(); assertTrue(visible().isEmpty()) }
        } finally { gate.countDown(); instrumentation.runOnMainSync { loader.close() } }
    }

    @Test fun shelfPostersDrawOneRoundedCropAndResetOnReuse() = withActivity { scenario ->
        scenario.onActivity { activity ->
            val tile = LibraryPosterTile(activity, artworkOnly = true)
            val image = tile.findViewWithTag<ImageView>("poster-artwork")
            val placeholder = tile.findViewWithTag<android.widget.TextView>("poster-placeholder")
            fun render(view: android.view.View, width: Int = 100, height: Int = 150): Bitmap {
                view.measure(android.view.View.MeasureSpec.makeMeasureSpec(width, android.view.View.MeasureSpec.EXACTLY),
                    android.view.View.MeasureSpec.makeMeasureSpec(height, android.view.View.MeasureSpec.EXACTLY))
                view.layout(0, 0, width, height)
                return Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).apply { view.draw(android.graphics.Canvas(this)) }
            }
            assertFalse("A poster has no extra clip around its entire stack", (image.parent as android.view.View).clipToOutline)
            val waiting = render(placeholder)
            assertEquals(0, Color.alpha(waiting.getPixel(0, 0)))
            assertEquals(255, Color.alpha(waiting.getPixel(50, 75)))

            // A landscape source in a tall cell must show the middle strip, with no stretching or letterbox.
            val stripes = Bitmap.createBitmap(300, 100, Bitmap.Config.ARGB_8888).apply {
                eraseColor(Color.RED)
                android.graphics.Canvas(this).drawRect(110f, 0f, 190f, 100f, android.graphics.Paint().apply { color = Color.BLUE })
            }
            image.setImageBitmap(stripes)
            val portrait = render(image)
            assertEquals(0, Color.alpha(portrait.getPixel(0, 0)))
            assertEquals(Color.BLUE, portrait.getPixel(50, 1))
            assertEquals(Color.BLUE, portrait.getPixel(2, 75))
            image.imageAlpha = 120
            assertEquals("The placeholder shows through a partly faded poster", 120, Color.alpha(render(image).getPixel(50, 75)))
            image.imageAlpha = 255
            val landscape = render(image, 300, 100)
            assertEquals(Color.RED, landscape.getPixel(10, 50))
            assertEquals(Color.BLUE, landscape.getPixel(150, 50))

            image.setImageBitmap(Bitmap.createBitmap(12, 12, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.GREEN) })
            assertEquals(Color.GREEN, render(image).getPixel(50, 75))
            image.setImageDrawable(null)
            assertEquals(Color.TRANSPARENT, render(image).getPixel(50, 75))

            // The same grid holder can later show captions and use its original rectangular image.
            val grid = LibraryPosterTile(activity)
            val cover = grid.findViewWithTag<ImageView>("poster-artwork")
            cover.setImageBitmap(stripes)
            for (captioned in listOf(false, true, false)) {
                grid.configure(LibraryPosterTile.Layout.GRID, captioned)
                grid.appearance()
                assertEquals(if (captioned) 255 else 0, Color.alpha(render(cover).getPixel(0, 0)))
            }

            val wide = LibraryPosterTile(activity, artworkOnly = true, wide = true)
            val still = wide.findViewWithTag<ImageView>("poster-artwork")
            assertTrue("A watch card still clips its footer together with its artwork", (still.parent as android.view.View).clipToOutline)
        }
    }

    @Test fun shelfPlaceholderStaysVisibleDuringPosterFade() = withActivity { scenario ->
        val bytes = png()
        val loading = CountDownLatch(1)
        val loader = LogoLoader(opaque = true, files = object : ImageFiles {
            override fun bytes(url: String, fetch: () -> ByteArray): ByteArray {
                check(loading.await(8, TimeUnit.SECONDS))
                return bytes
            }
        })
        lateinit var label: android.widget.TextView
        lateinit var image: ImageView
        val store = SecureStore(context)
        try {
            scenario.onActivity { activity ->
                Motion.use("Fade in", "Slow")
                val tile = LibraryPosterTile(activity, artworkOnly = true)
                activity.addContentView(tile, FrameLayout.LayoutParams(160, 240))
                val title = "A Library title"
                tile.bind("fixture", LibraryPosterTile.Content(title, "", "https://images.example/shelf.png"), loader, false)
                label = tile.findViewWithTag("poster-placeholder")
                image = tile.findViewWithTag("poster-artwork")
                assertEquals(title, label.text.toString())
                assertEquals(android.view.View.VISIBLE, label.visibility)
                assertTrue(label.background is android.graphics.drawable.GradientDrawable)
                // Recycled rows may share art. The pending request belongs to the second binding now.
                tile.bind("next", LibraryPosterTile.Content("Next title", "", "https://images.example/shelf.png"), loader, false)
                assertEquals("Next title", label.text.toString())
                assertNull("The artwork area draws no fill of its own under the placeholder and poster", (image.parent as android.view.View).background)
            }
            loading.countDown()
            await("Artwork fades in over the title") {
                var bothVisible = false
                instrumentation.runOnMainSync {
                    bothVisible = image.drawable != null && image.alpha < 1f && label.visibility == android.view.View.VISIBLE
                }
                bothVisible
            }
            await("The title disappears after the fade") {
                var hidden = false
                instrumentation.runOnMainSync { hidden = label.visibility == android.view.View.INVISIBLE }
                hidden
            }
        } finally {
            loading.countDown()
            instrumentation.runOnMainSync {
                loader.close()
                Motion.use(store.navigationAnimation, store.navigationSpeed)
            }
        }
    }

    @Test fun returningToAnUnchangedShelfRestoresOnlyInterruptedPosters() = withActivity { scenario ->
        val bytes = png()
        val reads = AtomicInteger()
        val running = CountDownLatch(1)
        val release = CountDownLatch(1)
        val url = "https://images.example/return.png"
        val loader = LogoLoader(opaque = true, files = object : ImageFiles {
            override fun bytes(url: String, fetch: () -> ByteArray): ByteArray {
                reads.incrementAndGet()
                running.countDown()
                check(release.await(8, TimeUnit.SECONDS))
                return bytes
            }
        })
        val content = LibraryPosterTile.Content("Slow poster", "", url)
        lateinit var shelf: android.widget.LinearLayout
        lateinit var tiles: List<LibraryPosterTile>
        fun image(tile: LibraryPosterTile) = tile.findViewWithTag<ImageView>("poster-artwork")
        try {
            scenario.onActivity { activity ->
                shelf = android.widget.LinearLayout(activity)
                activity.addContentView(shelf, FrameLayout.LayoutParams(640, 240))
                tiles = List(3) { index ->
                    val tile = LibraryPosterTile(activity, artworkOnly = true)
                    shelf.addView(tile, android.widget.LinearLayout.LayoutParams(160, 240))
                    tile.bind("title$index", content, loader, false)
                    tile
                }
                tiles.first().requestFocus()
            }
            assertTrue("The shared artwork started loading", running.await(3, TimeUnit.SECONDS))
            scenario.onActivity { loader.pause(); shelf.visibility = android.view.View.GONE }
            release.countDown()
            await("An in-flight read may populate memory while the Library is closed") { loader.peek(url) != null }
            val began = android.os.SystemClock.elapsedRealtime()
            scenario.onActivity {
                assertTrue("A paused loader never paints over another page", tiles.none { image(it).drawable != null })
                // The same shelf returns without a list refresh. One tile is rebound, another is recycled.
                shelf.visibility = android.view.View.VISIBLE
                loader.resume()
                tiles[1].bind("title1", content, loader, false)
                tiles[2].bind("new", LibraryPosterTile.Content("No poster", "", ""), loader, false)
                tiles.first().requestFocus()
            }
            await("Both unchanged titles should regain their cached posters", 2000) {
                var count = 0
                instrumentation.runOnMainSync { count = tiles.take(2).count { image(it).drawable != null } }
                count == 2
            }
            android.util.Log.i("SpareTest", "Interrupted posters recovered in ${android.os.SystemClock.elapsedRealtime() - began} ms, reads=${reads.get()}")
            scenario.onActivity {
                assertNull("Recycled tiles must ignore late artwork", image(tiles.last()).drawable)
                assertTrue("Restoring artwork preserves focus", tiles.first().hasFocus())
                assertEquals("One read across all bindings and the return", 1, reads.get())
            }
        } finally {
            release.countDown()
            instrumentation.runOnMainSync { loader.close() }
        }
    }

    @Test fun heldScrollReturnsToColdPostersWithoutRefetchingCompleteTiles() = withActivity { scenario ->
        val bytes = png()
        val readyReads = AtomicInteger()
        val coldReads = AtomicInteger()
        val earlyReads = AtomicInteger()
        val readyUrl = "https://images.example/already-drawn.png"
        val coldUrl = "http://images.example/held.png"
        val revokedUrl = "http://images.example/revoked.png"
        val revokedReads = AtomicInteger()
        var allowed = true
        lateinit var loader: LogoLoader
        loader = LogoLoader(opaque = true, files = object : ImageFiles {
            override fun bytes(url: String, fetch: () -> ByteArray): ByteArray {
                if (url == revokedUrl) revokedReads.incrementAndGet()
                else if (url == readyUrl) readyReads.incrementAndGet() else {
                    if (loader.quietFor() > 0) earlyReads.incrementAndGet()
                    if (coldReads.incrementAndGet() == 1) throw IOException("Temporary image failure")
                }
                return bytes
            }
        })
        lateinit var shelf: android.widget.LinearLayout
        lateinit var ready: LibraryPosterTile
        lateinit var cold: LibraryPosterTile
        lateinit var revoked: LibraryPosterTile
        lateinit var readyImage: ImageView
        lateinit var coldImage: ImageView
        try {
            scenario.onActivity { activity ->
                shelf = android.widget.LinearLayout(activity)
                activity.addContentView(shelf, FrameLayout.LayoutParams(480, 240))
                ready = LibraryPosterTile(activity, artworkOnly = true)
                cold = LibraryPosterTile(activity, artworkOnly = true, allowHttpOnReturn = { true })
                revoked = LibraryPosterTile(activity, artworkOnly = true, allowHttpOnReturn = { allowed })
                for (tile in listOf(ready, cold, revoked)) shelf.addView(tile, android.widget.LinearLayout.LayoutParams(160, 240))
                readyImage = ready.findViewWithTag("poster-artwork")
                coldImage = cold.findViewWithTag("poster-artwork")
                ready.bind("ready", LibraryPosterTile.Content("Visible", "", readyUrl), loader, false)
            }
            await("The first poster was shown") { hasImage(readyImage) }
            scenario.onActivity {
                loader.quiet(10000)
                cold.bind("held", LibraryPosterTile.Content("On return", "", coldUrl), loader, true)
                revoked.bind("revoked", LibraryPosterTile.Content("Permission changed", "", revokedUrl), loader, true)
                loader.pause()
                allowed = false
                shelf.visibility = android.view.View.GONE
                loader.trim()
                loader.resume()
                loader.quiet(300)
                shelf.visibility = android.view.View.VISIBLE
            }
            await("Deferred poster retries one temporary failure after the remote rests", 6000) { hasImage(coldImage) }
            assertEquals(0, earlyReads.get())
            assertEquals("Revoked HTTP permission applies before any resumed image read", 0, revokedReads.get())
            assertEquals(2, coldReads.get())
            assertTrue(hasImage(readyImage))
            assertEquals("An already displayed image survives cache eviction", 1, readyReads.get())
        } finally { instrumentation.runOnMainSync { loader.close() } }
    }

    @Test fun visibleFailedLogoRetriesWithoutRebindingAndPauseCancelsRetry() = withActivity { scenario ->
        val bytes = png(); val attempts = AtomicInteger()
        val loader = LogoLoader(files = object : ImageFiles {
            override fun bytes(url: String, fetch: () -> ByteArray): ByteArray {
                if (attempts.incrementAndGet() == 1) throw IOException("Synthetic temporary CDN failure")
                return bytes
            }
        })
        lateinit var image: ImageView
        try {
            scenario.onActivity { activity ->
                image = ImageView(activity)
                activity.addContentView(image, FrameLayout.LayoutParams(64, 64))
                loader.bind(image, "https://images.example/transient.png")
            }
            await("A visible failed logo must recover without another bind") { hasImage(image) }
            assertEquals("Exactly one automatic retry", 2, attempts.get())
        } finally { instrumentation.runOnMainSync { loader.close() } }

        val failures = AtomicInteger()
        val paused = LogoLoader(files = object : ImageFiles {
            override fun bytes(url: String, fetch: () -> ByteArray): ByteArray {
                failures.incrementAndGet(); throw IOException("Synthetic CDN unavailable")
            }
        })
        val url = "https://images.example/paused.png"
        try {
            scenario.onActivity { paused.bind(image, url) }
            await("Initial failure completed") { paused.unavailable(url) }
            instrumentation.runOnMainSync { paused.pause(); paused.resume() }
            Thread.sleep(1800)
            assertEquals("Pausing drops scheduled retries until a new bind", 1, failures.get())
        } finally { instrumentation.runOnMainSync { paused.close() } }
    }

    @Test fun instantMotionShowsNewPosterAtFullOpacity() = withActivity { scenario ->
        val bytes = png()
        val alpha = AtomicReference<Float>()
        val loader = LogoLoader(opaque = true, files = object : ImageFiles {
            override fun bytes(url: String, fetch: () -> ByteArray) = bytes
        })
        val store = SecureStore(context)
        try {
            scenario.onActivity { activity ->
                Motion.use("Instant", "Normal")
                val image = ImageView(activity).also {
                    activity.addContentView(it, FrameLayout.LayoutParams(64, 64))
                }
                loader.bind(image, "https://images.example/instant.png") { bitmap ->
                    if (bitmap != null) {
                        assertTrue(image.isShown)
                        alpha.set(image.alpha)
                    }
                }
            }
            await("Poster arrived") { alpha.get() != null }
            assertEquals(1f, alpha.get(), 0f)
        } finally {
            instrumentation.runOnMainSync {
                loader.close()
                Motion.use(store.navigationAnimation, store.navigationSpeed)
            }
        }
    }

    @Test fun warmedPosterIsDecodedWhilePausedAndShownWithoutAnotherFetch() = withActivity { scenario ->
        val bytes = png(); val reads = AtomicInteger(); val url = "https://images.example/warm.png"
        val loader = LogoLoader(files = object : ImageFiles {
            override fun bytes(url: String, fetch: () -> ByteArray): ByteArray { reads.incrementAndGet(); return bytes }
        })
        try {
            instrumentation.runOnMainSync { loader.pause() }
            loader.warm(url)
            await("A paused loader still warms the requested poster") { reads.get() == 1 && loader.get(url, false) {} != null }
            lateinit var image: ImageView
            scenario.onActivity { activity ->
                loader.resume(); image = ImageView(activity); activity.addContentView(image, FrameLayout.LayoutParams(64, 64))
                loader.bind(image, url)
            }
            await("The warmed poster binds from memory") { hasImage(image) }
            assertEquals("Opening Library must not fetch the warmed poster again", 1, reads.get())
        } finally { instrumentation.runOnMainSync { loader.close() } }
    }

    @Test fun posterSamplingAvoidsDiscardedDecodesAndPreservesFallbacks() {
        fun verify(edge: Int, target: Int, expected: List<Int>, failFirst: Boolean = false) {
            val calls = mutableListOf<Int>()
            val result = sampleArtwork(edge, target) { sample ->
                calls.add(sample)
                if (failFirst && calls.size == 1) null
                else Bitmap.createBitmap(1, edge / sample, Bitmap.Config.RGB_565)
            }
            try {
                assertNotNull(result)
                assertEquals("Source $edge, target $target", expected, calls)
            } finally { result?.recycle() }
        }
        verify(513, 256, listOf(2))
        verify(513, 384, listOf(1))
        verify(513, 480, listOf(1))
        verify(900, 256, listOf(4))
        verify(96, 256, listOf(1))
        verify(4096, 64, listOf(64))
        verify(513, 256, listOf(2, 4), failFirst = true)
        verify(383, 256, listOf(2, 1)) // A decoder that rounds 191.5 down needs one larger sample.
    }

    @Test fun commonPosterSizesKeepTheirQualityOnColdDecode() {
        // Same aspect ratio and odd edge length as a typical w342 poster.
        val bytes = ByteArrayOutputStream().also { output ->
            Bitmap.createBitmap(342, 513, Bitmap.Config.ARGB_8888).apply {
                val pixels = IntArray(width * height) { i ->
                    val x = i % width; val y = i / width
                    Color.rgb((x + y) % 256, x * 3 % 256, y * 7 % 256)
                }
                setPixels(pixels, 0, width, 0, 0, width, height)
                compress(Bitmap.CompressFormat.JPEG, 86, output)
                recycle()
            }
        }.toByteArray()
        val loader = LogoLoader(maxDimension = 480, opaque = true)
        val sizes = intArrayOf(256, 384, 480)
        fun runBatch() {
            for (target in sizes) {
                val poster = requireNotNull(loader.decode(bytes, target))
                try {
                    assertTrue("Unexpected size ${poster.width}x${poster.height} for $target", poster.height in target * 3 / 4..target + target / 8)
                    assertTrue(kotlin.math.abs(poster.width * 3 - poster.height * 2) <= 2)
                    assertEquals(Bitmap.Config.RGB_565, poster.config)
                } finally { poster.recycle() }
            }
        }
        try {
            runBatch()
            val samples = List(5) {
                val start = android.os.Debug.threadCpuTimeNanos()
                repeat(5) { runBatch() }
                (android.os.Debug.threadCpuTimeNanos() - start) / 1000
            }.sorted()
            android.util.Log.i("SpareTest", "15 uncached w342 decodes: $samples us CPU, median ${samples[2]}")
        } finally { instrumentation.runOnMainSync { loader.close() } }
    }

    @Test fun postersFetchTheSmallTmdbRenditionAndDecodeAtTheRequestedTileSize() = withActivity { scenario ->
        // A 600x900 poster, as a provider or TMDB's w780 would send it.
        val bytes = ByteArrayOutputStream().also { output ->
            Bitmap.createBitmap(600, 900, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.RED); compress(Bitmap.CompressFormat.JPEG, 80, output); recycle() }
        }.toByteArray()
        val fetched = java.util.concurrent.CopyOnWriteArrayList<String>()
        val loader = LogoLoader(480, 8 * 1024 * 1024, object : ImageFiles {
            override fun bytes(url: String, fetch: () -> ByteArray): ByteArray { fetched.add(url); return bytes }
        }, opaque = true, source = PosterUrls::sized)
        val tmdb = "https://image.tmdb.org/t/p/w780/synthetic.jpg"; val other = "https://images.example/t/p/w780/synthetic.jpg"
        fun bitmap(image: ImageView): Bitmap? { var value: Bitmap? = null; instrumentation.runOnMainSync { value = (image.drawable as? android.graphics.drawable.BitmapDrawable)?.bitmap }; return value }
        try {
            lateinit var tile: ImageView; lateinit var cover: ImageView; lateinit var plain: ImageView
            scenario.onActivity { activity ->
                tile = ImageView(activity); cover = ImageView(activity); plain = ImageView(activity)
                listOf(tile, cover, plain).forEach { activity.addContentView(it, FrameLayout.LayoutParams(64, 96)) }
                loader.bind(tile, tmdb, dimension = 256)
            }
            await("The tile-sized poster is decoded") { bitmap(tile) != null }
            assertEquals("TMDB artwork is requested and saved at w342, whatever size the provider listed", listOf("https://image.tmdb.org/t/p/w342/synthetic.jpg"), fetched.toList())
            bitmap(tile)!!.let { assertTrue("Decoded near the 256 px tile, not at 480: ${it.width}x${it.height}", maxOf(it.width, it.height) in 192..288); assertEquals(Bitmap.Config.RGB_565, it.config) }
            assertNotNull("The tile's copy can stand in for the details cover", loader.peek(tmdb, 256)); assertNull("No larger copy was decoded for it", loader.peek(tmdb))
            // The details cover asks for the loader's full size: a separate, larger bitmap of the same saved image.
            scenario.onActivity { loader.bind(cover, tmdb); loader.bind(plain, other, dimension = 256) }
            await("The larger copy and the other host's poster are decoded") { bitmap(cover) != null && bitmap(plain) != null }
            bitmap(cover)!!.let { assertTrue("${it.width}x${it.height}", maxOf(it.width, it.height) in 400..480) }
            assertNotSame(bitmap(tile), bitmap(cover))
            // The two loads run in parallel, so their order is not fixed.
            assertEquals("Other hosts are fetched exactly as supplied; the larger copy reads the same w342 address", setOf("https://image.tmdb.org/t/p/w342/synthetic.jpg", other), fetched.toSet())
            // Rebinding the same poster at the same size is served from memory.
            val reads = fetched.size
            scenario.onActivity { loader.bind(plain, tmdb, dimension = 256) }
            await("Bound from memory") { bitmap(plain) === bitmap(tile) }
            assertEquals(reads, fetched.size)
        } finally { instrumentation.runOnMainSync { loader.close() } }
    }

    @Test fun heldKeyScrollingDefersPostersUntilItStops() = withActivity { scenario ->
        val bytes = png(); val reads = AtomicInteger()
        val loader = LogoLoader(files = object : ImageFiles {
            override fun bytes(url: String, fetch: () -> ByteArray): ByteArray { reads.incrementAndGet(); return bytes }
        })
        lateinit var image: ImageView
        try {
            scenario.onActivity { activity ->
                image = ImageView(activity); activity.addContentView(image, FrameLayout.LayoutParams(64, 64))
                loader.quiet(600); loader.bind(image, "https://images.example/held.png")
            }
            Thread.sleep(300)
            assertEquals("Nothing is fetched while the key is held", 0, reads.get()); assertFalse(hasImage(image))
            await("The visible poster loads once scrolling stops") { hasImage(image) }
            assertEquals(1, reads.get())
        } finally { instrumentation.runOnMainSync { loader.close() } }
    }

    @Test fun queueRejectedLogoWaitsUntilVisibleThenRetriesWithoutRebinding() = withActivity { scenario ->
        val bytes = png(); val running = CountDownLatch(2); val release = CountDownLatch(1)
        val targetReads = AtomicInteger(); val target = "https://images.example/queue-target.png"
        val loader = LogoLoader(files = object : ImageFiles {
            override fun bytes(url: String, fetch: () -> ByteArray): ByteArray {
                if (url == target) targetReads.incrementAndGet()
                else { running.countDown(); check(release.await(5, TimeUnit.SECONDS)) }
                return bytes
            }
        })
        lateinit var image: ImageView
        try {
            repeat(2) { loader.prefetch("https://images.example/running-$it.png") }
            assertTrue(running.await(2, TimeUnit.SECONDS))
            repeat(48) { loader.prefetch("https://images.example/queued-$it.png") }
            scenario.onActivity { activity -> image = ImageView(activity); loader.bind(image, target) }
            release.countDown()
            Thread.sleep(1200)
            assertEquals("Detached images do not retry in the background", 0, targetReads.get())
            scenario.onActivity { it.addContentView(image, FrameLayout.LayoutParams(64, 64)) }
            await("A queue-rejected logo retries once it is attached and visible") { hasImage(image) }
            assertEquals(1, targetReads.get())
        } finally { release.countDown(); instrumentation.runOnMainSync { loader.close() } }
    }

    @Test fun corruptSportsArtworkIsReplacedAndInvalidResponsesAreNeverCached() {
        val files = ArtworkFiles(context); val bytes = png()
        val urls = (1..2).map { "https://images.example/corrupt-${System.nanoTime()}-$it.png" }
        val paths = urls.map { File(context.cacheDir, "sports-images/${Channel.stableId(it)}.img") }
        try {
            paths[0].writeBytes(bytes.copyOf(40))
            var reads = 0
            assertArrayEquals(bytes, files.bytes(urls[0]) { reads++; bytes })
            assertArrayEquals(bytes, files.bytes(urls[0]) { fail("Valid replacement must be reused"); bytes })
            assertEquals(1, reads)
            assertTrue(runCatching { files.bytes(urls[1]) { "Temporary CDN error".toByteArray() } }.isFailure)
            assertFalse("An invalid response must not poison the disk cache", paths[1].exists())
            assertArrayEquals(bytes, files.bytes(urls[1]) { bytes })
        } finally { paths.forEach { android.util.AtomicFile(it).delete() } }
    }
}
