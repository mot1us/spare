package io.github.mot1us.spare

import android.graphics.Bitmap
import android.graphics.Color
import androidx.core.graphics.scale

/**
 * A team's color for its card banner, read from its logo: no color table to download or keep up to date. The logo is
 * shrunk to 16×16 and its pixels are grouped by hue; the hue with the most strongly colored, opaque pixels wins.
 * Black, white and grey logos have no clear color and return null (the card keeps the league's color).
 */
object TeamColors {
    fun main(logo: Bitmap): Int? = runCatching {
        val soft = if (logo.config == Bitmap.Config.HARDWARE) logo.copy(Bitmap.Config.ARGB_8888, false) else logo
        val small = soft.scale(16, 16)
        val pixels = IntArray(256).also { small.getPixels(it, 0, 16, 0, 0, 16, 16) }
        if (small !== soft) small.recycle(); if (soft !== logo) soft.recycle()
        dominant(pixels)
    }.getOrNull()

    /** The strongest hue among [pixels] (ARGB), averaged; null when nothing is clearly colored. */
    internal fun dominant(pixels: IntArray): Int? {
        val weight = DoubleArray(12); val red = DoubleArray(12); val green = DoubleArray(12); val blue = DoubleArray(12)
        val hsv = FloatArray(3)
        for (pixel in pixels) {
            if (Color.alpha(pixel) < 180) continue
            Color.colorToHSV(pixel, hsv)
            if (hsv[1] < 0.3f || hsv[2] < 0.18f) continue
            val bucket = ((hsv[0] / 30f).toInt()).coerceIn(0, 11); val w = (hsv[1] * hsv[2]).toDouble()
            weight[bucket] += w; red[bucket] += Color.red(pixel) * w; green[bucket] += Color.green(pixel) * w; blue[bucket] += Color.blue(pixel) * w
        }
        val best = weight.indices.maxByOrNull { weight[it] } ?: return null
        if (weight[best] < 2.0) return null
        return Color.rgb((red[best] / weight[best]).toInt(), (green[best] / weight[best]).toInt(), (blue[best] / weight[best]).toInt())
    }

    /** A team color darkened for a banner, so the logo on it still stands out. */
    fun banner(color: Int): Int {
        val dark = 0xFF0E1622.toInt(); val keep = 0.45f
        fun mix(a: Int, b: Int) = (a * keep + b * (1 - keep)).toInt()
        return Color.rgb(mix(Color.red(color), Color.red(dark)), mix(Color.green(color), Color.green(dark)), mix(Color.blue(color), Color.blue(dark)))
    }
}
