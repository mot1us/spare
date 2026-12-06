package io.github.mot1us.spare

import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable

/** Appearance changes never recreate the player. */
/**
 * How the highlight moves between items and how Guide, Sports and Library appear; chosen in Settings › Theme.
 * "Instant" is the default: fades made fast scrolling feel slower and left a trail of half-lit rows behind the cursor.
 * "Fade in" lights the new item gradually and clears the old one at once, so nothing trails; "Cross-fade" fades both.
 */
/**
 * A focus highlight that fades by the clock each time it is drawn. Android's own state-list fade runs on a posted callback,
 * and when that callback is dropped (fast scrolling, a row refreshed mid-fade) the highlight stays frozen part-way: a grey
 * ghost on a row the cursor left, or a row with no background. Here a missed frame only means the next draw shows the end.
 */
class FocusFade : StateListDrawable() {
    private var from: android.graphics.drawable.Drawable? = null
    private var started = 0L
    override fun onStateChange(stateSet: IntArray): Boolean {
        // Android calls this from the constructor, before any state has a drawable.
        val before: android.graphics.drawable.Drawable? = current
        val changed = super.onStateChange(stateSet)
        val now: android.graphics.drawable.Drawable? = current
        if (changed && before != null && now != null && now !== before && (Motion.enter > 0 || Motion.exit > 0)) { from = before.takeIf { Motion.exit > 0 }; started = android.os.SystemClock.uptimeMillis() }
        return changed
    }
    override fun draw(canvas: android.graphics.Canvas) {
        val elapsed = android.os.SystemClock.uptimeMillis() - started
        val enter = Motion.enter; val exit = Motion.exit
        if (started == 0L || elapsed < 0 || (elapsed >= enter && elapsed >= exit)) { from = null; started = 0L; super.draw(canvas); return }
        from?.takeIf { elapsed < exit }?.let { it.bounds = bounds; it.alpha = (255 - 255 * elapsed / exit).toInt(); it.draw(canvas); it.alpha = 255 }
        val shown: android.graphics.drawable.Drawable? = current
        shown?.let { it.alpha = if (elapsed < enter) (255 * elapsed / enter).toInt() else 255; it.draw(canvas); it.alpha = 255 }
        invalidateSelf()
    }
    override fun jumpToCurrentState() { super.jumpToCurrentState(); from = null; started = 0L; invalidateSelf() }
}

object Motion {
    val styles = listOf("Instant", "Fade in", "Cross-fade")
    val speeds = listOf("Fast", "Normal", "Slow")
    @Volatile var enter = 0; private set
    @Volatile var exit = 0; private set
    /** Fade when switching between Guide, Sports and Library; 0 swaps at once. */
    @Volatile var panel = 0L; private set
    fun use(style: String, speed: String) {
        val ms = when (speed) { "Fast" -> 60; "Slow" -> 180; else -> 110 }
        enter = if (style == "Instant") 0 else ms
        exit = if (style == "Cross-fade") ms else 0
        panel = if (style == "Instant") 0L else ms * 18L / 11
    }
}

object GuideTheme {
    /** [on]: what marks a setting as on, told apart from the [accent] the cursor and the rest of the theme use (owner, 2026-12-02). */
    data class Palette(val name: String, val accent: Int, val background: Int, val on: Int) {
        // A palette is immutable. Reuse its ink across Guide draws and repeated remote moves.
        val focusText: Int by lazy(LazyThreadSafetyMode.NONE) { contrastingInk(accent) }
    }
    val palettes = listOf(
        Palette("Monochrome", Color.WHITE, 0x000B1018, 0xFF6EDC9A.toInt()),
        Palette("Ocean", 0xFF90CAFF.toInt(), 0x00091325, 0xFF6FE3B4.toInt()),
        Palette("Mint", 0xFF8CE5C1.toInt(), 0x000A1B17, 0xFF86C5FF.toInt()),
        Palette("Amber", 0xFFFFD28A.toInt(), 0x001E160B, 0xFFA8E08A.toInt()),
        Palette("Rose", 0xFFFFADC9.toInt(), 0x00200F19, 0xFFC79BFF.toInt()),
        Palette("Violet", 0xFFC6B5FF.toInt(), 0x00160E26, 0xFF7FD8FF.toInt()),
        Palette("Sky", 0xFF99E1FF.toInt(), 0x000A1D27, 0xFF8CF0B4.toInt()),
        Palette("Coral", 0xFFFFAD9B.toInt(), 0x00221110, 0xFFFFE14F.toInt()),
        Palette("Lime", 0xFFD3EFA0.toInt(), 0x00151C0B, 0xFF6FE0C0.toInt()),
        Palette("Ice", 0xFFD5E9F1.toInt(), 0x0010191E, 0xFF7CC8FF.toInt()),
        Palette("Copper", 0xFFEBC09E.toInt(), 0x001E1510, 0xFF9FDDA0.toInt()),
        Palette("Phosphor", 0xFFB2F59B.toInt(), 0x00081108, 0xFFFFE27A.toInt()),
        Palette("Slate", 0xFFBAC8DC.toInt(), 0x00141A23, 0xFF5FD9A8.toInt()),
        Palette("Cobalt", 0xFF9DB8FF.toInt(), 0x00080F28, 0xFF6FEBC8.toInt()),
        Palette("Sunset", 0xFFFFC7A4.toInt(), 0x00201422, 0xFFFF7FB8.toInt()),
        Palette("Forest", 0xFFB7D9B2.toInt(), 0x000D1912, 0xFFF2D479.toInt()),
        Palette("Sand", 0xFFE9DCBE.toInt(), 0x001B1810, 0xFFA7D98C.toInt()),
        Palette("Teal", 0xFF8DDDD5.toInt(), 0x000A1A1D, 0xFFF5D67A.toInt()),
        Palette("Cherry", 0xFFFFAEB5.toInt(), 0x00210E15, 0xFFFFD85C.toInt()),
        // Bolder palettes: saturated accents over tinted backgrounds, so themes read as different at a glance.
        Palette("Neon", 0xFF00E5FF.toInt(), 0x00050B1F, 0xFF5CFF9D.toInt()),
        Palette("Synthwave", 0xFFFF4FD8.toInt(), 0x00170630, 0xFF4FE3FF.toInt()),
        Palette("Crimson", 0xFFFF4D6A.toInt(), 0x001C060C, 0xFFFFB14D.toInt()),
        Palette("Gold", 0xFFFFC53D.toInt(), 0x00161008, 0xFF7EE08A.toInt()),
        Palette("Electric", 0xFF8C7BFF.toInt(), 0x000E0A2E, 0xFF5CE1E6.toInt()),
        Palette("Emerald", 0xFF2EE59D.toInt(), 0x00041C14, 0xFF4FD0FF.toInt()),
        Palette("Tangerine", 0xFFFF9447.toInt(), 0x001F1006, 0xFFFFE05C.toInt()),
        Palette("Aurora", 0xFF5CF2C9.toInt(), 0x00071C2E, 0xFFB59BFF.toInt()),
        Palette("Lagoon", 0xFF3DD9FF.toInt(), 0x00031F2B, 0xFF6BF2A5.toInt()),
        Palette("Ultraviolet", 0xFFD07BFF.toInt(), 0x00120624, 0xFF5CE0FF.toInt()),
    )
    val styles = listOf("Glass", "Flat", "Grid", "Soft", "Outline", "Cinema", "Nostalgia", "Rounded", "Broadcast", "Terminal")
    var style = "Glass"
        private set
    fun selectStyle(name: String) { style = name.takeIf { it in styles } ?: "Glass" }
    var current = palettes.first()
        private set
    fun select(name: String) { current = palettes.firstOrNull { it.name == name } ?: palettes.first() }
    /** The colour of a switch or radio mark that is on. A custom accent close to the theme's own gets another. */
    val on get() = onFor(current)
    fun onFor(palette: Palette) = palette.on.takeIf { difference(it, palette.accent) >= MIN_ON_DIFFERENCE } ?: ON_FALLBACKS.maxBy { difference(it, palette.accent) }
    /** Distance between two colours, 0 to 441. */
    fun difference(a: Int, b: Int): Double = kotlin.math.sqrt(listOf(16, 8, 0).sumOf { shift -> (((a shr shift) and 0xFF) - ((b shr shift) and 0xFF)).let { (it * it).toDouble() } })
    const val MIN_ON_DIFFERENCE = 60.0
    private val ON_FALLBACKS = listOf(0xFF6EDC9A.toInt(), 0xFF86C5FF.toInt(), 0xFFFFDD7A.toInt())
    var rowHeightDp = 32; private set
    var rowGapDp = 3; private set
    var textScale = 1f; private set
    private var customRadius = -1
    private var customBorder = -1
    val cornerRadiusDp get() = if (customRadius >= 0) customRadius.toFloat() else when (style) { "Glass" -> 6f; "Soft" -> 14f; "Outline" -> 3f; "Cinema" -> 8f; "Rounded" -> 20f; "Broadcast" -> 2f; else -> 0f }
    private val radius get() = cornerRadiusDp
    /** Changes whenever anything that affects drawn styling changes; views cache against it. */
    val signature get() = listOf(style, current, customRadius, customBorder, rowHeightDp, rowGapDp, textScale)
    fun configure(accent: Int, background: Int, corner: Int, border: Int, rowHeight: Int, rowGap: Int, textPercent: Int) {
        current = current.copy(accent = if (accent == 0) current.accent else accent or 0xFF000000.toInt(), background = if (background < 0) current.background else panelTint(background))
        customRadius = corner.coerceIn(-1, 20); customBorder = border.coerceIn(-1, 3)
        rowHeightDp = rowHeight.coerceIn(28, 44); rowGapDp = rowGap.coerceIn(2, 8); textScale = textPercent.coerceIn(85, 120) / 100f
    }
    /** Background is a tint on a dark TV surface so arbitrary colors retain readable white type. */
    fun panelTint(rgb: Int, maxLuminance: Float = .10f): Int {
        var color = rgb or Color.BLACK
        repeat(12) {
            if (Color.luminance(color) <= maxLuminance) return color and 0xFFFFFF
            color = Color.rgb((Color.red(color) * .82f).toInt(), (Color.green(color) * .82f).toInt(), (Color.blue(color) * .82f).toInt())
        }
        return color and 0xFFFFFF
    }
    private fun stroke(density: Float, default: Int = 1) = (density * (if (customBorder >= 0) customBorder else default)).toInt().coerceAtLeast(0)
    /** A quiet surface for text over moving video. Use the same light and edge on live and on-demand controls. */
    fun playbackSurface(density: Float): GradientDrawable {
        if (style == "Nostalgia") return glass(density)
        val base = current.background or Color.BLACK
        val tint = androidx.core.graphics.ColorUtils.blendARGB(base, current.accent, .12f)
        return GradientDrawable(GradientDrawable.Orientation.TL_BR,
            intArrayOf(androidx.core.graphics.ColorUtils.setAlphaComponent(tint, 244),
                androidx.core.graphics.ColorUtils.setAlphaComponent(base, 248), 0xFA05080F.toInt())).apply {
            cornerRadius = (if (customRadius >= 0) customRadius else 13) * density
            setStroke(stroke(density), 0x26FFFFFF)
        }
    }
    fun glass(density: Float) = GradientDrawable(GradientDrawable.Orientation.TL_BR, when (style) {
        "Glass" -> intArrayOf(current.background or 0xEE202020.toInt(), current.background or 0xE8080808.toInt())
        "Cinema" -> intArrayOf(current.background or 0xC0000000.toInt(), current.background or 0xA0000000.toInt())
        else -> intArrayOf(current.background or 0xF0000000.toInt(), current.background or 0xF0000000.toInt())
    }).apply {
        cornerRadius = (if (style == "Glass" && customRadius < 0) 12f else radius) * density
        setStroke(stroke(density, if (style == "Nostalgia") 2 else 1), when (style) { "Nostalgia" -> GuideTheme.current.accent; "Flat", "Cinema", "Soft" -> Color.TRANSPARENT; "Outline", "Terminal" -> GuideTheme.current.accent; else -> 0x40FFFFFF })
    }
    /** The same look as a see-through color over black, as a solid color the TV can draw without blending. */
    fun overBlack(color: Int): Int { val a = color ushr 24; return (0xFF shl 24) or ((Color.red(color) * a / 255) shl 16) or ((Color.green(color) * a / 255) shl 8) or (Color.blue(color) * a / 255) }
    /** [solid] is for when nothing shows behind the guide (the channel plays in the small preview). */
    fun guideBackground(opacity: Int, solid: Boolean) = guideBackground(opacity).apply { if (solid) colors = colors?.map(::overBlack)?.toIntArray() }
    fun guideBackground(opacity: Int = -1) = GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT, if (opacity >= 0) IntArray(2) { (current.background and 0x00FFFFFF) or ((opacity.coerceIn(0, 100) * 255 / 100) shl 24) } else when (style) {
        "Cinema" -> intArrayOf(current.background or 0xC8000000.toInt(), current.background or 0x88000000.toInt())
        "Flat", "Soft" -> intArrayOf(current.background or 0xF6000000.toInt(), current.background or 0xE8000000.toInt())
        else -> intArrayOf(current.background or 0xF2000000.toInt(), current.background or 0xC9000000.toInt())
    })
    /** Retain the theme's gradient and darker opacity choices. Even a white frame behind Settings
     * must leave its light grey notes legible. The Guide itself still honours the full opacity range. */
    fun settingsBackground(opacity: Int = -1) = guideBackground(opacity).apply {
        val tint = panelTint(GuideTheme.current.background, maxLuminance = .02f)
        colors = colors?.map { tint or (maxOf(210, Color.alpha(it)) shl 24) }?.toIntArray()
    }
    /** Compare black and white against the actual accent, including unapplied editor previews. */
    fun contrastingInk(accent: Int): Int {
        val light = Color.luminance(accent) + .05f
        return if (light / .05f >= 1.05f / light) Color.BLACK else Color.WHITE
    }
    val focusText get() = current.focusText
    fun ink() = ColorStateList(arrayOf(intArrayOf(android.R.attr.state_focused), intArrayOf()), intArrayOf(focusText, Color.WHITE))
    /**
     * A card's banner: across the card's top edge, its top corners rounded like the card's (less the card's border) so
     * the banner meets the card's outline instead of sitting inside it with square corners (owner, 2026-11-30).
     */
    fun banner(colors: IntArray, density: Float) = GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT, colors).apply {
        val corner = ((cornerRadiusDp - 1f).coerceAtLeast(0f)) * density
        cornerRadii = floatArrayOf(corner, corner, corner, corner, 0f, 0f, 0f, 0f)
    }
    /** A chosen control's mark: a short line along the bottom edge, in place of a tick (owner, 2026-11-30). */
    fun marked(base: android.graphics.drawable.Drawable, density: Float, color: Int) = android.graphics.drawable.LayerDrawable(arrayOf(base,
        GradientDrawable().apply { setColor(color); cornerRadius = density * 2 })).apply {
        setLayerHeight(1, (3 * density).toInt())
        setLayerGravity(1, android.view.Gravity.BOTTOM or android.view.Gravity.FILL_HORIZONTAL); setLayerInset(1, (10 * density).toInt(), 0, (10 * density).toInt(), (3 * density).toInt())
    }
    /** Keep white text legible on a bright frame, including with the Guide panel fully transparent. */
    fun guideRow(density: Float, category: Boolean = false) =
        background(density, idle = 0xAA202832.toInt(), selected = 0xD43F4754.toInt(), marker = category)

    /**
     * [marker]: a chosen button shows a short accent line along its bottom edge instead of a tick in its label, so choosing
     * it never changes its width (owner, 2026-11-30).
     */
    fun background(density: Float, idle: Int = Color.TRANSPARENT, selected: Int = 0x553F4754, marker: Boolean = false): StateListDrawable {
        fun shape(color: Int) = GradientDrawable().apply {
            setColor(color); cornerRadius = radius * density
            setStroke(stroke(density), when {
                style == "Nostalgia" || style == "Terminal" -> GuideTheme.current.accent and 0x88FFFFFF.toInt()
                style == "Outline" -> if (color == GuideTheme.current.accent) Color.TRANSPARENT else GuideTheme.current.accent and 0x66FFFFFF
                style == "Flat" || style == "Soft" || style == "Cinema" || color == Color.TRANSPARENT -> Color.TRANSPARENT
                else -> 0x22FFFFFF
            })
        }
        return FocusFade().apply {
            // Focused and chosen: the line stays, in the focused ink, so a choice shows while the cursor is still on it.
            if (marker) addState(intArrayOf(android.R.attr.state_focused, android.R.attr.state_selected), marked(shape(GuideTheme.current.accent), density, focusText))
            addState(intArrayOf(android.R.attr.state_focused), shape(GuideTheme.current.accent))
            addState(intArrayOf(android.R.attr.state_selected), if (!marker) shape(selected) else marked(shape(selected), density, GuideTheme.current.accent))
            addState(intArrayOf(), shape(idle))
        }
    }
}
