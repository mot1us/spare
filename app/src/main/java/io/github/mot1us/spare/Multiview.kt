package io.github.mot1us.spare

import android.annotation.SuppressLint
import android.graphics.Color
import android.text.TextUtils
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.ui.PlayerView

/** Up to three extra players exist only during an explicitly opened multiview session. */
@UnstableApi
@SuppressLint("SetTextI18n")
class Multiview(private val root: FrameLayout, private val primary: PlayerView, private val main: ExoPlayer,
    private val button: (String, () -> Unit) -> Button, private val factory: DataSource.Factory,
    private val store: SecureStore, private val fullScreen: (Channel) -> Unit, private val back: () -> Unit,
    private val sourceFor: (Channel) -> Source? = { null }, private val currentChannel: () -> Channel? = { null }) {
    private val context = root.context
    private fun dp(n: Int) = (n * context.resources.displayMetrics.density).toInt()
    private data class Extra(val channel: Channel, val player: ExoPlayer, val view: PlayerView, var error: String = "", val sourceId: String = "")
    private val extras = mutableListOf<Extra>()
    private var overlay: FrameLayout? = null
    private val tiles = mutableListOf<MultiviewTile>()
    private var savedLayout: android.view.ViewGroup.LayoutParams? = null
    private var primaryVolume = 1f
    private var primaryName = ""
    private var primaryId = ""
    private var selected = 0
    private var fourUp = false
    private var status: TextView? = null
    private var hint: TextView? = null
    private var addButton: Button? = null
    private var removeButton: Button? = null
    private var twoButton: Button? = null
    private var rendered = ""
    private val primaryState = object : Player.Listener {
        override fun onPlaybackStateChanged(playbackState: Int) {
            if (visible && selected == 0) updateStatus()
        }
    }
    var browsing = false
        private set
    val active get() = overlay != null
    val visible get() = active && !browsing
    val count get() = if (active) 1 + extras.size else 0
    var fullScreenMain: () -> Unit = {}
    var addGame: () -> Unit = {}
    var addChannel: () -> Unit = {}
    var finished: () -> Unit = {}
    fun contains(id: String) = active && (id == primaryId || extras.any { it.channel.id == id })
    fun start(channel: Channel, url: String, primaryName: String, primaryId: String = "") {
        if (!active) open(primaryName, primaryId)
        if (contains(channel.id)) { present(); return }
        if (extras.size >= 3) { present(); notice("Four streams are already open. Select a view and choose Remove view to replace it."); return }
        val provider = sourceFor(channel)
        val used = extras.count { it.sourceId == provider?.id } + if (currentChannel()?.let(sourceFor)?.id == provider?.id) 1 else 0
        if (provider != null && (!provider.enabled || provider.maxStreams > 0 && used >= provider.maxStreams)) { present(); notice("${provider.name} connection limit reached. Choose a feed from another playlist or remove a view."); return }
        val streamFactory = if (provider == null) factory else DataSource.Factory { LiveProviderDataSource { provider.allowHttp } }
        val player = ExoPlayer.Builder(context, DefaultRenderersFactory(context).setEnableDecoderFallback(true))
            .setMediaSourceFactory(DefaultMediaSourceFactory(streamFactory, DefaultExtractorsFactory().setTsSubtitleFormats(CaptionTracks.compatibility)).setLoadErrorHandlingPolicy(ProviderLoadErrors()))
            .setLoadControl(DefaultLoadControl.Builder().setBufferDurationsMs(25000, 45000, 1500, 8000).setTargetBufferBytes(PlaybackLoadControl.bufferBytes(multiview = true)).setPrioritizeTimeOverSizeThresholds(false).build())
            .setVideoChangeFrameRateStrategy(C.VIDEO_CHANGE_FRAME_RATE_STRATEGY_OFF).build()
        player.volume = 0f
        val view = PlayerView(context).apply { useController = false; setKeepContentOnPlayerReset(true); this.player = player; tag = when (extras.size) { 0 -> "multiview-second"; 1 -> "multiview-third"; else -> "multiview-fourth" } }
        SubtitleAppearance.apply(view, store.subtitleSize, store.subtitleStyle)
        val extra = Extra(channel, player, view, sourceId = provider?.id.orEmpty()); extras.add(extra); root.addView(view)
        if (extras.size > 1) fourUp = true
        var alternate = false
        player.addListener(object : Player.Listener {
            override fun onCues(cueGroup: androidx.media3.common.text.CueGroup) { SubtitleAppearance.render(view, cueGroup.cues, store.subtitleSize) }
            override fun onPlaybackStateChanged(playbackState: Int) {
                if (visible && extras.getOrNull(selected - 1) === extra) updateStatus()
            }
            override fun onPlayerError(error: PlaybackException) {
                val next = if (!alternate && PlaybackErrors.httpFailure(error)?.responseCode in setOf(404, 415)) StreamUrls.alternate(url) else null
                if (next != null) { alternate = true; player.setMediaItem(MediaItem.fromUri(next)); player.prepare(); player.play() }
                else {
                    extra.error = if (error.errorCodeName.contains("DECOD")) "Device decoder limit reached. Remove a view or use Two-up." else PlaybackErrors.message(error) + " Check the provider connection limit."
                    // An asynchronous failure must not rebuild the grid or move the viewer's cursor.
                    if (visible) updateStatus()
                }
            }
        })
        player.setMediaItem(MediaItem.fromUri(url)); player.prepare(); player.play(); selected = extras.size; present()
    }
    fun removePlaylist(id: String) {
        val removed = extras.filter { it.sourceId == id }
        removed.forEach { it.view.player = null; it.player.release(); root.removeView(it.view) }
        extras.removeAll(removed.toSet())
        if (removed.isNotEmpty() && active) { selected = 0; if (count <= 2) fourUp = false; rebuild() }
    }
    fun open(name: String, id: String) {
        if (active) { present(); return }
        primaryName = name; primaryId = id; primaryVolume = main.volume; savedLayout = primary.layoutParams; selected = 0; fourUp = false
        main.addListener(primaryState)
        overlay = FrameLayout(context).apply { tag = "multiview-controls" }; root.addView(overlay, FrameLayout.LayoutParams(-1, -1)); rebuild()
    }
    fun chooseGame() { browse(addGame) }
    private fun browse(action: () -> Unit) {
        if (extras.size >= 3) { notice("Four streams are open. Remove a view first."); return }
        browsing = true; overlay?.visibility = View.GONE
        // Keep decoder surfaces attached while the guide covers them. Visibility changes
        // can destroy surfaces on older Android versions and interrupt both streams.
        extras.forEach { it.view.translationX = root.width.toFloat() }
        savedLayout?.let { primary.layoutParams = it }; action()
    }
    fun present() {
        if (!active) return
        browsing = false; extras.forEach { it.view.translationX = 0f }; rebuild()
    }
    private fun select(index: Int) {
        if (index >= count) return
        selected = index; main.volume = if (index == 0) primaryVolume else 0f
        extras.forEachIndexed { at, extra -> extra.player.volume = if (index == at + 1) primaryVolume else 0f }; updateStatus()
    }
    private fun notice(message: String) {
        hint?.visibility = View.GONE
        status?.apply { maxLines = 2; text = message }
    }
    private fun updateStatus() {
        if (!active) return
        val extra = extras.getOrNull(selected - 1)
        val name = extra?.channel?.name ?: primaryName
        val state = (extra?.player ?: main).playbackState
        val error = extra?.error.orEmpty()
        tiles.forEachIndexed { index, tile ->
            tile.showAudio(index == selected && primaryVolume > 0f, extras.getOrNull(index - 1)?.error.orEmpty())
        }
        if (error.isNotEmpty()) notice("View ${selected + 1} · $error")
        else {
            val audio = if (primaryVolume > 0f) "Audio" else "Muted"
            val waiting = if (state == Player.STATE_BUFFERING) " · Buffering" else ""
            val text = "$audio · View ${selected + 1}$waiting · $name"
            hint?.visibility = View.VISIBLE
            status?.let { if (it.maxLines != 1) it.maxLines = 1; if (it.text != text) it.text = text }
        }
        removeButton?.isEnabled = selected > 0; removeButton?.alpha = if (selected > 0) 1f else .35f; twoButton?.isEnabled = count <= 2; twoButton?.alpha = if (count <= 2) 1f else .35f
    }
    private fun rebuild() {
        val surface = overlay ?: return
        if (browsing) return
        surface.visibility = View.VISIBLE
        val signature = "$fourUp:${root.width}:${root.height}:$primaryId:" + extras.joinToString { it.channel.id }
        if (rendered == signature) {
            layoutPlayers(); root.bringChildToFront(surface); select(selected.coerceAtMost(count - 1)); tiles.getOrNull(selected)?.requestFocus(); return
        }
        rendered = signature; surface.removeAllViews(); tiles.clear()
        val columns = 2; val rows = if (fourUp) 2 else 1
        val width = root.width / columns; val height = (root.height - dp(92)).coerceAtLeast(dp(200)) / rows
        fun params(index: Int) = FrameLayout.LayoutParams(width, height).apply { leftMargin = index % columns * width; topMargin = index / columns * height }
        layoutPlayers()
        extras.forEachIndexed { index, extra -> extra.view.tag = when (index) { 0 -> "multiview-second"; 1 -> "multiview-third"; else -> "multiview-fourth" } }
        repeat(columns * rows) { index ->
            val name = if (index == 0) primaryName else extras.getOrNull(index - 1)?.channel?.name
            val tile = MultiviewTile(context, index, name).apply {
                setOnFocusChangeListener { _, focused ->
                    if (focused) {
                        if (index < count) {
                            hint?.text = "OK for full screen  ·  Back to Guide"
                            select(index)
                        } else hint?.text = "OK to add a channel  ·  Back to Guide"
                    }
                }
                setOnClickListener { if (index >= count) browse(addChannel) else { val channel = extras.getOrNull(index - 1)?.channel; close(); if (channel == null) fullScreenMain() else fullScreen(channel) } }
                setOnKeyListener { _, key, event -> when (key) {
                    KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN -> {
                        if (event.action == KeyEvent.ACTION_DOWN) {
                            val next = when (key) {
                                KeyEvent.KEYCODE_DPAD_LEFT -> if (index % 2 == 1) index - 1 else index
                                KeyEvent.KEYCODE_DPAD_RIGHT -> if (index % 2 == 0) index + 1 else index
                                KeyEvent.KEYCODE_DPAD_UP -> if (index >= 2) index - 2 else index
                                else -> index + 2
                            }
                            if (next >= tiles.size) addButton?.requestFocus() else if (next != index) tiles[next].requestFocus()
                        }
                        true
                    }
                    else -> false
                } }
            }
            tiles.add(tile); surface.addView(tile, params(index))
        }
        val controls = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL; background = GuideTheme.playbackSurface(resources.displayMetrics.density)
            setPadding(dp(12), dp(4), dp(12), dp(8))
        }
        // Give remote hints their own space, even for very long or duplicate channel names.
        val line = LinearLayout(context).apply { gravity = Gravity.CENTER_VERTICAL }
        status = TextView(context).apply {
            tag = "multiview-status"; textSize = 11f; setTextColor(Color.WHITE); maxLines = 1; ellipsize = TextUtils.TruncateAt.END
        }.also { line.addView(it, LinearLayout.LayoutParams(0, -2, 1f)) }
        hint = TextView(context).apply {
            tag = "multiview-hint"; textSize = 11f; setTextColor(0xFFCCD7E7.toInt()); maxLines = 1
            text = "OK for full screen  ·  Back to Guide"
        }.also { line.addView(it, LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(12); marginEnd = dp(6) }) }
        controls.addView(line, LinearLayout.LayoutParams(-1, 0, 1f))
        val actions = LinearLayout(context)
        addButton = button("Add game") { chooseGame() }.apply { tag = "multiview-add-game" }
        val addAny = button("Add channel") { browse(addChannel) }.apply { tag = "multiview-add-channel" }
        twoButton = button("Two-up") { if (count <= 2) { fourUp = false; rebuild() } }.apply { tag = "multiview-two-up" }
        val four = button("Four-up") { fourUp = true; rebuild() }.apply { tag = "multiview-four-up" }
        removeButton = button("Remove view") { if (selected > 0) { val extra = extras.removeAt(selected - 1); extra.view.player = null; extra.player.release(); root.removeView(extra.view); selected = 0; if (count <= 2) fourUp = false; select(0); rebuild() } }.apply { tag = "multiview-remove" }
        listOf(addButton!!, addAny, twoButton!!, four, removeButton!!, button("Close") { close(); back() }).forEach { control ->
            control.setPadding(dp(4), 0, dp(4), 0)
            actions.addView(control, LinearLayout.LayoutParams(0, dp(34), 1f).apply { marginEnd = dp(6) })
            control.setOnFocusChangeListener { _, focused -> if (focused) hint?.text = "↑ Return to video  ·  Back to Guide" }
            control.setOnKeyListener { _, key, event ->
                if (key == KeyEvent.KEYCODE_DPAD_UP) {
                    if (event.action == KeyEvent.ACTION_DOWN) tiles.getOrNull(selected)?.requestFocus()
                    true
                } else false
            }
        }
        controls.addView(actions); surface.addView(controls, FrameLayout.LayoutParams(-1, dp(82), Gravity.BOTTOM).apply { marginStart = dp(12); marginEnd = dp(12); bottomMargin = dp(6) })
        root.bringChildToFront(surface); select(selected.coerceAtMost(count - 1)); tiles.getOrNull(selected)?.requestFocus()
    }
    private fun layoutPlayers() {
        val width = root.width / 2; val height = (root.height - dp(92)).coerceAtLeast(dp(200)) / if (fourUp) 2 else 1
        fun place(view: PlayerView, index: Int) {
            val left = index % 2 * width; val top = index / 2 * height
            val old = view.layoutParams as? FrameLayout.LayoutParams
            if (old?.width != width || old.height != height || old.leftMargin != left || old.topMargin != top || old.gravity != -1)
                view.layoutParams = FrameLayout.LayoutParams(width, height).apply { leftMargin = left; topMargin = top }
        }
        place(primary, 0); extras.forEachIndexed { index, extra -> place(extra.view, index + 1) }
    }
    fun appearance() { extras.forEach { SubtitleAppearance.apply(it.view, store.subtitleSize, store.subtitleStyle) } }
    val streamCount get() = if (active) 1 + extras.size else 1
    fun close() {
        if (!active) return
        main.removeListener(primaryState)
        extras.forEach { it.view.player = null; it.player.release(); root.removeView(it.view) }; extras.clear()
        overlay?.let(root::removeView); overlay = null; rendered = ""; tiles.clear(); savedLayout?.let { primary.layoutParams = it }; savedLayout = null
        status = null; hint = null; addButton = null; removeButton = null; twoButton = null
        main.volume = primaryVolume; browsing = false; finished()
    }
}
