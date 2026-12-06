package io.github.mot1us.spare

import android.annotation.SuppressLint
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.text.TextUtils
import android.view.Gravity
import androidx.core.view.isVisible
import android.widget.Button
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView

@SuppressLint("ViewConstructor", "SetTextI18n")
class OnDemandControls(context: Context, button: (String, () -> Unit) -> Button, toggle: () -> Unit, seek: (Long) -> Unit,
    restart: () -> Unit, subtitles: () -> Unit, audio: () -> Unit, next: () -> Unit, library: () -> Unit, live: () -> Unit, stop: () -> Unit, switch: () -> Unit) : LinearLayout(context) {
    private fun dp(n: Int) = (n * resources.displayMetrics.density).toInt()
    private fun label(size: Float, bold: Boolean = false) = TextView(context).apply {
        textSize = size; setTextColor(if (bold) Color.WHITE else 0xFFD1DAE9.toInt())
        typeface = AppFont.face(bold); maxLines = 1; ellipsize = TextUtils.TruncateAt.END
    }
    private val title = label(22f, true)
    private val position = label(13f, true).apply { tag = "on-demand-time" }
    private val remaining = label(12f).apply { tag = "on-demand-remaining" }
    private val quality = label(12f).apply { tag = "on-demand-quality"; visibility = GONE }
    private val issue = label(12f).apply { tag = "on-demand-issue"; setTextColor(0xFFFFD793.toInt()); visibility = GONE }
    private val timeline = SeekBar(context).apply { max = 1000; tag = "on-demand-seek"; keyProgressIncrement = 10 }
    val pause = button("Pause", toggle).apply { tag = "on-demand-pause" }
    val versions = button("Versions", switch).apply { tag = "on-demand-versions"; visibility = GONE }
    private val actions = LinearLayout(context)
    private val nextButton = button("Next episode", next).apply { tag = "on-demand-next" }
    // Watch from start names it Go live: back to the live broadcast at its live edge.
    private val liveButton = button("Live TV", live).apply { tag = "on-demand-live" }
    private var duration = 0L
    private var dragging = false
    init {
        orientation = VERTICAL; visibility = GONE; tag = "on-demand-controls"
        setPadding(dp(24), dp(17), dp(24), dp(19))
        fun pair(left: TextView, right: TextView, gap: Int) {
            val row = LinearLayout(context).apply { gravity = Gravity.CENTER_VERTICAL }
            row.addView(left, LayoutParams(0, -2, 1f).apply { marginEnd = dp(12) })
            row.addView(right, LayoutParams(-2, -2))
            addView(row, LayoutParams(-1, -2).apply { topMargin = dp(gap) })
        }
        pair(title, position, 0)
        pair(quality, remaining, 3)
        addView(issue, LayoutParams(-1, -2).apply { topMargin = dp(6) })
        addView(timeline, LayoutParams(-1, dp(32)))
        listOf(pause, versions, button("Start over", restart).apply { tag = "on-demand-restart" }, button("Subtitles", subtitles),
            button("Audio", audio), nextButton, button("Library", library).apply { tag = "on-demand-library" },
            button("Stop", stop).apply { tag = "on-demand-stop" }, liveButton).forEach(actions::addView)
        addView(android.widget.HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false; isFocusable = false; addView(actions)
        }, LayoutParams(-1, dp(37)))
        appearance()
        timeline.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onStartTrackingTouch(bar: SeekBar) { dragging = true }
            override fun onStopTrackingTouch(bar: SeekBar) { dragging = false; seek(duration * bar.progress / 1000) }
            override fun onProgressChanged(bar: SeekBar, progress: Int, fromUser: Boolean) { if (fromUser && !dragging) seek(duration * progress / 1000) }
        })
    }
    /** [starting]: the title is opening and will play by itself, so it reads "Starting" with Pause, not a paused title. */
    fun update(item: OnDemand, current: Long, total: Long, playing: Boolean, seekable: Boolean, hasNext: Boolean, ended: Boolean, videoInfo: String = "", behindLive: Long? = null, starting: Boolean = false, buffered: Long = 0, message: String = "") {
        if (quality.text != videoInfo) quality.text = videoInfo
        quality.isVisible = videoInfo.isNotBlank()
        issue.isVisible = message.isNotBlank()
        if (issue.text != message) issue.text = message
        versions.isVisible = item.kind == "movie" || item.kind == "episode"
        val episode = if (item.kind == "episode" && item.episode > 0) " · S${item.season.toString().padStart(2, '0')}E${item.episode.toString().padStart(2, '0')}" else ""
        val caption = item.title + episode.takeUnless { it.isNotBlank() && item.title.contains(it.removePrefix(" · "), ignoreCase = true) }.orEmpty() + when (item.kind) { "catchup" -> " · Catch-up"; StartOvers.KIND -> " · From start"; else -> "" }
        if (title.text != caption) title.text = caption
        duration = total.coerceAtLeast(0)
        val left = (duration - current).coerceAtLeast(0L)
        remaining.text = when {
            ended || behindLive != null || left == 0L -> ""
            left < 60_000L -> "${(left + 999) / 1000} sec left"
            else -> "${(left + 59_999L) / 60_000L} min left"
        }
        timeline.secondaryProgress = if (duration > 0) (buffered.coerceIn(0, duration) * 1000 / duration).toInt() else 0
        position.text = if (starting) (if (current > 0) "Starting at ${LibraryController.duration(current)}…" else "Starting…")
            else (if (ended) "Finished · " else "") + LibraryController.duration(current) + (if (duration > 0) " / ${LibraryController.duration(duration)}" else " · Duration unavailable") +
            behindLive?.let { " · ${LibraryController.duration(it)} behind live" }.orEmpty()
        if (!dragging) timeline.progress = if (duration > 0) (current.coerceAtLeast(0) * 1000 / duration).toInt().coerceIn(0, 1000) else 0
        timeline.isEnabled = seekable && duration > 0; pause.text = if (playing || starting) "Pause" else "Play"; nextButton.visibility = if (hasNext) VISIBLE else GONE
        liveButton.text = if (item.kind == StartOvers.KIND) "Go live" else "Live TV"
    }
    fun reveal() {
        val opening = visibility != VISIBLE
        animate().cancel()
        visibility = VISIBLE
        if (opening && Motion.panel > 0L) {
            translationY = dp(14).toFloat(); alpha = 0f
            animate().alpha(1f).translationY(0f).setDuration(Motion.panel)
                .setInterpolator(android.view.animation.DecelerateInterpolator()).start()
        } else { alpha = 1f; translationY = 0f }
    }
    fun hideAnimated() {
        animate().cancel()
        if (Motion.exit == 0 || !isShown) { visibility = GONE; return }
        animate().alpha(0f).translationY(dp(8).toFloat()).setDuration(Motion.exit.toLong())
            .withEndAction { visibility = GONE; alpha = 1f; translationY = 0f }.start()
    }
    fun appearance() {
        val density = resources.displayMetrics.density
        val accent = GuideTheme.current.accent
        background = GuideTheme.playbackSurface(density)
        timeline.progressTintList = ColorStateList.valueOf(accent)
        timeline.secondaryProgressTintList = ColorStateList.valueOf(0x90FFFFFF.toInt())
        timeline.progressBackgroundTintList = ColorStateList.valueOf(0x38FFFFFF)
        timeline.thumbTintList = ColorStateList(arrayOf(intArrayOf(android.R.attr.state_focused), intArrayOf()),
            intArrayOf(Color.WHITE, accent))
        timeline.setPadding(dp(9), 0, dp(9), 0)
        repeat(actions.childCount) {
            val action = actions.getChildAt(it) as Button
            LibraryStyle.control(action)
            action.minHeight = dp(36); action.minimumHeight = dp(36)
        }
        AppFont.apply(this)
    }
}
