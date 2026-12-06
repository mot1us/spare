package io.github.mot1us.spare

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.os.SystemClock
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import androidx.core.graphics.ColorUtils
import androidx.core.graphics.createBitmap
import androidx.core.graphics.drawable.toDrawable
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
        scaleType = ImageView.ScaleType.MATRIX
        addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> crop(this) }
        visibility = INVISIBLE
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }
    private fun crop(view: ImageView) {
        val image = view.drawable ?: return
        val w = image.intrinsicWidth; val h = image.intrinsicHeight
        if (w <= 0 || h <= 0 || view.width <= 0 || view.height <= 0) return
        val zoom = maxOf(view.width.toFloat() / w, view.height.toFloat() / h)
        // In a short banner, centre-cropping a landscape still often cuts off the faces at the top.
        val anchor = if (w > h) .24f else .36f
        view.imageMatrix = Matrix().apply {
            setScale(zoom, zoom)
            postTranslate((view.width - w * zoom) * .5f, (view.height - h * zoom) * anchor)
        }
    }
    private var current = layer()
    private var incoming = layer()
    private val shade = View(context)
    private var displayed = ""
    private var requested = ""
    private var consent = false
    private var generation = 0
    private var lastChange = 0L
    private var emptyBackground: GradientDrawable? = null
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
        emptyBackground = GradientDrawable(GradientDrawable.Orientation.BL_TR, intArrayOf(base, tint))
        background = if (displayed.isEmpty()) emptyBackground else null
        fun gradient(orientation: GradientDrawable.Orientation, vararg opacity: Int) =
            GradientDrawable(orientation, IntArray(opacity.size) { ColorUtils.setAlphaComponent(base, opacity[it]) })
        // These two gradients never move. Flatten them once per theme, so the TV blends a single
        // small texture over the picture during every scale, scroll and cross-fade.
        val mask = createBitmap(192, 96)
        LayerDrawable(arrayOf(
            gradient(GradientDrawable.Orientation.LEFT_RIGHT, 255, 255, 255, 216, 132, 42, 0, 0),
            gradient(GradientDrawable.Orientation.BOTTOM_TOP, 255, 124, 39, 0, 0, 20, 114)
        )).apply {
            setBounds(0, 0, mask.width, mask.height)
            draw(Canvas(mask))
        }
        shade.background = mask.toDrawable(resources).apply { isFilterBitmap = true }
    }

    fun show(url: String, http: Boolean, settle: Boolean = true) {
        if (url.isBlank() || !Network.allowed(url, http)) {
            if (url.isNotBlank() || http != consent || Motion.panel == 0L || displayed.isEmpty()) { clear(); return }
            if (requested.isEmpty()) return
            removeCallbacks(load); removeCallbacks(retire)
            val token = ++generation
            requested = ""; background = emptyBackground
            release(incoming)
            current.animate().cancel()
            current.animate().alpha(0f).setDuration(Motion.panel).withEndAction {
                if (generation == token) clear()
            }.start()
            return
        }
        if (requested == url && http == consent) return
        removeCallbacks(load)
        removeCallbacks(retire)
        ++generation
        current.animate().cancel()
        current.alpha = 1f
        release(incoming)
        if (http != consent) { release(current); displayed = ""; background = emptyBackground }
        requested = url
        consent = http
        val now = SystemClock.uptimeMillis()
        val scanning = lastChange != 0L && now - lastChange < 500L
        lastChange = now
        if (displayed == url) return
        // A series of separate taps often comes just outside the normal delay. Keep one still
        // behind the moving cursor until that burst ends. Opening a detail page stays immediate.
        if (settle) postDelayed(load, if (scanning) 400L else 190L) else loadPicture()
    }

    private fun loadPicture() {
        val token = generation
        val target = incoming
        // INVISIBLE keeps the loader's own poster fade off. This view owns the cross-fade.
        loader.bind(target, requested, consent) { bitmap ->
            if (token != generation || target !== incoming) return@bind
            if (bitmap == null) {
                if (loader.unavailable(requested)) { release(current); displayed = ""; background = emptyBackground }
                return@bind
            }
            incoming = current
            current = target
            displayed = requested
            background = null
            crop(current)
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
        lastChange = 0L
        background = emptyBackground
        release(current)
        release(incoming)
    }
}
