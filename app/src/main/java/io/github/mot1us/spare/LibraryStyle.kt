package io.github.mot1us.spare

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import androidx.core.graphics.ColorUtils
import androidx.core.view.isVisible

/** The selected section has a small marker. Only the remote cursor gets a filled control. */
internal object LibraryStyle {
    fun surface(density: Float, color: Int, radius: Int = 7) = GradientDrawable().apply {
        cornerRadius = density * radius
        setColor(color)
    }

    fun control(view: TextView, tab: Boolean = false, overlay: Boolean = false) {
        val density = view.resources.displayMetrics.density
        val accent = GuideTheme.current.accent
        val idle = if (tab) Color.TRANSPARENT else if (overlay) 0x88090D14.toInt() else 0x24FFFFFF
        val focused = intArrayOf(android.R.attr.state_focused)
        val selected = intArrayOf(android.R.attr.state_selected)
        view.background = FocusFade().apply {
            addState(focused, surface(density, accent))
            if (tab) addState(selected, GuideTheme.marked(surface(density, Color.TRANSPARENT), density, accent))
            addState(intArrayOf(), surface(density, idle))
        }
        view.setTextColor(ColorStateList(arrayOf(focused, selected, intArrayOf()),
            intArrayOf(GuideTheme.focusText, Color.WHITE, if (tab) 0xFFBEC6D2.toInt() else Color.WHITE)))
        view.setPadding((density * 14).toInt(), 0, (density * 14).toInt(), 0)
        view.minWidth = 0
        view.minimumWidth = 0
    }
}

/**
 * Keep the previous picture behind the incoming one. Only the settled title starts a request,
 * and only its binding can reveal the result. Neither layer affects focus or the size of a shelf.
 */
@android.annotation.SuppressLint("ViewConstructor") // Created in code with its panel's artwork cache.
internal class LibraryBackdrop(context: Context, private val loader: LogoLoader) : FrameLayout(context) {
    private fun layer() = ImageView(context).apply {
        scaleType = ImageView.ScaleType.CENTER_CROP
        visibility = INVISIBLE
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }
    private var current = layer()
    private var incoming = layer()
    private val shade = View(context)
    private var displayed = ""
    private var requested = ""
    private var consent = false
    private var generation = 0
    private val load = Runnable { loadPicture() }
    private val retire = Runnable { release(incoming) }

    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        addView(current, LayoutParams(-1, -1, Gravity.END))
        addView(incoming, LayoutParams(-1, -1, Gravity.END))
        addView(shade, LayoutParams(-1, -1))
        appearance()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        // The subject stays on the right of the title, with less vertical cropping than a full-width image.
        val inset = (MeasureSpec.getSize(widthMeasureSpec) * .28f).toInt()
        (current.layoutParams as LayoutParams).leftMargin = inset
        (incoming.layoutParams as LayoutParams).leftMargin = inset
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }

    fun appearance() {
        val base = GuideTheme.current.background or Color.BLACK
        val tint = ColorUtils.blendARGB(base, GuideTheme.current.accent, .10f)
        background = GradientDrawable(GradientDrawable.Orientation.BL_TR, intArrayOf(base, tint))
        fun gradient(orientation: GradientDrawable.Orientation, vararg opacity: Int) =
            GradientDrawable(orientation, IntArray(opacity.size) { ColorUtils.setAlphaComponent(base, opacity[it]) })
        shade.background = LayerDrawable(arrayOf(
            gradient(GradientDrawable.Orientation.LEFT_RIGHT, 255, 255, 255, 216, 132, 42, 0, 0),
            gradient(GradientDrawable.Orientation.BOTTOM_TOP, 255, 124, 39, 0, 0, 20, 114)
        ))
    }

    fun show(url: String, http: Boolean, settle: Boolean = true) {
        if (url.isBlank()) { clear(); return }
        if (requested == url && http == consent) return
        removeCallbacks(load)
        removeCallbacks(retire)
        ++generation
        current.animate().cancel()
        current.alpha = 1f
        release(incoming)
        if (http != consent) { release(current); displayed = "" }
        requested = url
        consent = http
        if (displayed == url) return
        if (settle) postDelayed(load, 190L) else loadPicture()
    }

    private fun loadPicture() {
        val token = generation
        val target = incoming
        // INVISIBLE keeps the loader's own poster fade off. This view owns the cross-fade.
        loader.bind(target, requested, consent) { bitmap ->
            if (token != generation || target !== incoming) return@bind
            if (bitmap == null) {
                if (loader.unavailable(requested)) { release(current); displayed = "" }
                return@bind
            }
            incoming = current
            current = target
            displayed = requested
            current.bringToFront()
            shade.bringToFront()
            val duration = Motion.panel
            current.alpha = if (duration > 0L) 0f else 1f
            current.isVisible = true
            if (duration > 0L) {
                current.animate().alpha(1f).setDuration(duration).start()
                postDelayed(retire, duration)
            } else release(incoming)
        }
    }

    private fun release(view: ImageView) {
        view.animate().cancel()
        view.visibility = INVISIBLE
        loader.bind(view, "")
    }

    fun clear() {
        removeCallbacks(load)
        removeCallbacks(retire)
        ++generation
        displayed = ""
        requested = ""
        release(current)
        release(incoming)
    }
}
