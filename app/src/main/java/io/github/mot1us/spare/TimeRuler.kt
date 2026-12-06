package io.github.mot1us.spare

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.view.View

class TimeRuler(context: Context, private val start: () -> Long) : View(context) {
    constructor(context: Context) : this(context, { System.currentTimeMillis() })
    private val scale = resources.displayMetrics.density
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.LTGRAY; textSize = 10f * scale }
    private var window = Long.MIN_VALUE
    private var formats: GuideClock.Formats? = null
    private var clock24 = false
    private val labels = Array(6) { "" }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val first = start()
        val display = GuideClock.formats()
        val use24 = GuideClock.use24Hour
        if (first != window || formats !== display || clock24 != use24) {
            window = first; formats = display; clock24 = use24
            for (i in labels.indices) labels[i] = display.time(first + i * GuideTimeline.SLOT, use24)
        }
        val left = GuideAdapter.CHANNEL_WIDTH_DP * scale
        val baseline = (height - paint.ascent() - paint.descent()) / 2
        canvas.drawText("Channel", 8 * scale, baseline, paint)
        for (i in labels.indices) {
            val x = left + (width - left) * i / labels.size + 8 * scale
            canvas.drawText(labels[i], x, baseline, paint)
        }
    }
}
