package io.github.mot1us.spare

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView

/** The border follows remote focus, including an empty slot. The speaker follows the audio selection. */
@SuppressLint("ViewConstructor", "SetTextI18n")
internal class MultiviewTile(context: Context, private val index: Int, private val name: String?) : FrameLayout(context) {
    private fun dp(n: Int) = (n * resources.displayMetrics.density).toInt()
    private var speaker: TextView? = null
    private var failure: TextView? = null
    private var audio = false
    private var error = ""

    init {
        tag = "multiview-tile:$index"; isFocusableInTouchMode = true; isClickable = true
        fun outline(width: Int, color: Int) = GradientDrawable().apply { setColor(Color.TRANSPARENT); setStroke(dp(width), color) }
        foreground = StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_focused), outline(3, GuideTheme.current.accent))
            addState(intArrayOf(), outline(1, 0x44FFFFFF))
        }
        if (name == null) {
            addView(TextView(context).apply {
                text = "＋  Add channel"; textSize = 15f; gravity = Gravity.CENTER
                setBackgroundColor(GuideTheme.current.background or Color.BLACK); setTextColor(Color.WHITE)
                importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
            }, LayoutParams(-1, -1))
            contentDescription = "View ${index + 1}. Empty. OK to add a channel."
        } else {
            val header = LinearLayout(context).apply {
                gravity = Gravity.CENTER_VERTICAL; setBackgroundColor(0xC0070D17.toInt())
                setPadding(dp(9), dp(5), dp(8), dp(4))
                importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            }
            header.addView(TextView(context).apply {
                text = name; textSize = 11f; setTextColor(Color.WHITE); maxLines = 1; ellipsize = TextUtils.TruncateAt.END
            }, LinearLayout.LayoutParams(0, -2, 1f))
            speaker = TextView(context).apply {
                tag = "multiview-audio:$index"; text = "Audio"; textSize = 10f; typeface = AppFont.face(true)
                setPadding(dp(6), dp(2), dp(7), dp(2)); setTextColor(GuideTheme.focusText)
                background = GradientDrawable().apply { cornerRadius = dp(9).toFloat(); setColor(GuideTheme.current.accent) }
                val icon = context.getDrawable(R.drawable.ic_multiview_audio)!!.mutate().apply { setTint(GuideTheme.focusText) }
                setCompoundDrawablesRelativeWithIntrinsicBounds(icon, null, null, null); compoundDrawablePadding = dp(3)
                visibility = INVISIBLE // Keep long names at the same width when switching audio.
            }.also { header.addView(it, LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(8) }) }
            addView(header, LayoutParams(-1, -2, Gravity.TOP))
            describe()
        }
    }

    fun showAudio(selected: Boolean, message: String) {
        if (name == null) return
        val show = selected && message.isEmpty()
        if (audio == show && error == message) return
        audio = show; error = message
        speaker?.visibility = if (show) VISIBLE else INVISIBLE
        if (message.isNotBlank() && failure == null) {
            failure = TextView(context).apply {
                tag = "multiview-error:$index"; gravity = Gravity.CENTER; setPadding(dp(20), dp(20), dp(20), dp(20))
                textSize = 13f; setTextColor(Color.WHITE); setBackgroundColor(0xDA070D17.toInt())
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }.also { addView(it, 0, LayoutParams(-1, -1)) }
        }
        failure?.let { it.text = message; it.visibility = if (message.isBlank()) GONE else VISIBLE }
        describe()
    }

    private fun describe() {
        val state = when {
            error.isNotEmpty() -> error
            audio -> "Audio selected."
            else -> "Focus for audio."
        }
        contentDescription = "View ${index + 1}. $state $name. OK for full screen."
    }
}
