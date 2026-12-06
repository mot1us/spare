package io.github.mot1us.spare

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView

/** Compact floating channel card; shares the existing player and never takes remote focus. */
@SuppressLint("SetTextI18n")
class NowPlayingBanner(context: Context) : LinearLayout(context) {
    private fun dp(n: Int) = (n * resources.displayMetrics.density).toInt()
    private fun label(size: Float, color: Int) = TextView(context).apply { textSize = size; typeface = AppFont.face(); setTextColor(color); maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END }
    private var surfaceTheme: Any? = null
    private val channel = label(14f, 0xFFDFE6F0.toInt()).apply { typeface = AppFont.face(true) }
    private val programme = label(19f, Color.WHITE).apply { typeface = AppFont.face(true); maxLines = 2 }
    private val timing = label(11f, Color.LTGRAY)
    private val upNext = label(11f, Color.LTGRAY)
    private val hints = label(10f, 0xFFB8C0CC.toInt())
    private val status = PlaybackMessage(context, "channel-banner-message")
    fun message(text: String) = status.show(text)
    private val progress = ProgressBar(context, null, android.R.attr.progressBarStyleHorizontal).apply { max = 1000; progressTintList = android.content.res.ColorStateList.valueOf(Color.WHITE) }
    init {
        orientation = VERTICAL; tag = "channel-banner"; visibility = GONE; setPadding(dp(18), dp(13), dp(18), dp(13))
        elevation = dp(12).toFloat(); clipToOutline = true
        addView(channel); addView(programme, LayoutParams(-1, -2).apply { topMargin = dp(3) }); addView(timing, LayoutParams(-1, -2).apply { topMargin = dp(5) })
        addView(progress, LayoutParams(-1, dp(3)).apply { topMargin = dp(10); bottomMargin = dp(4) })
        addView(upNext, LayoutParams(-1, -2).apply { bottomMargin = dp(8) })
        addView(status, LayoutParams(-1, -2).apply { bottomMargin = dp(5) })
        addView(hints)
    }
    /**
     * As a cable box shows it after any channel change (issue #11): the channel's number and name, what's on with its
     * progress, and what's next. [number] is the channel's place in the list, the number typed to reach it.
     */
    fun update(current: Channel, show: Programme?, quality: VideoInfo?, now: Long = System.currentTimeMillis(), number: Int = 0, next: Programme? = null,
        keys: String = "OK Details    ← Last channel    Back Guide") {
        val theme = GuideTheme.signature
        if (surfaceTheme != theme) {
            surfaceTheme = theme
            background = GuideTheme.playbackSurface(resources.displayMetrics.density)
            progress.progressTintList = android.content.res.ColorStateList.valueOf(GuideTheme.current.accent)
            progress.progressBackgroundTintList = android.content.res.ColorStateList.valueOf(0x45FFFFFF)
        }
        channel.text = if (number <= 0) current.name else android.text.SpannableString("$number   ${current.name}").apply {
            setSpan(android.text.style.ForegroundColorSpan(GuideTheme.current.accent), 0, number.toString().length, android.text.Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        programme.text = show?.title ?: "Live TV"
        timing.text = listOfNotNull(show?.let { "${GuideClock.time(it.start)} – ${GuideClock.time(it.end)}" }, quality?.label()).joinToString("  ·  ")
        timing.visibility = if (timing.text.isEmpty()) GONE else VISIBLE
        progress.visibility = if (show == null) GONE else VISIBLE
        progress.progress = show?.let { ((now - it.start).toDouble() / (it.end - it.start).coerceAtLeast(1) * 1000).toInt().coerceIn(0, 1000) } ?: 0
        upNext.text = next?.let { "Next  ${GuideClock.time(it.start)}  ${it.title}" }.orEmpty(); upNext.visibility = if (next == null) GONE else VISIBLE
        hints.text = keys
        contentDescription = (if (number > 0) "$number " else "") + "${current.name}. ${show?.title ?: "Live TV"}. ${timing.text}" + (next?.let { ". Next ${it.title}" }.orEmpty())
    }
    fun reveal() {
        animate().cancel()
        if (Motion.panel == 0L) { visibility = VISIBLE; alpha = 1f; translationY = 0f; return }
        if (visibility != VISIBLE) { alpha = 0f; translationY = dp(10).toFloat(); visibility = VISIBLE }
        animate().alpha(1f).translationY(0f).setDuration(Motion.panel).start()
    }
    fun hide(immediate: Boolean = false) {
        animate().cancel()
        if (immediate || Motion.exit == 0) { visibility = GONE; alpha = 1f; translationY = 0f }
        else animate().alpha(0f).setDuration(Motion.exit.toLong()).withEndAction { visibility = GONE; alpha = 1f }.start()
    }
}
