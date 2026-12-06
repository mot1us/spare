package io.github.mot1us.spare

import android.annotation.SuppressLint
import android.content.Context
import android.text.TextUtils
import android.widget.TextView

/** Feedback stays inside the transport or banner that owns it, above its remote actions. */
@SuppressLint("ViewConstructor")
internal class PlaybackMessage(context: Context, key: String) : TextView(context) {
    init {
        tag = key
        typeface = AppFont.face()
        textSize = 12f
        setTextColor(0xFFFFD793.toInt())
        maxLines = 2
        ellipsize = TextUtils.TruncateAt.END
        accessibilityLiveRegion = ACCESSIBILITY_LIVE_REGION_POLITE
        visibility = GONE
    }

    fun show(message: String) {
        if (TextUtils.equals(text, message)) return
        text = message
        visibility = if (message.isBlank()) GONE else VISIBLE
    }
}
