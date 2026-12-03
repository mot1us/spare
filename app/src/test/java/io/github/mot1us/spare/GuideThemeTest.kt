package io.github.mot1us.spare

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

class GuideThemeTest {
    private fun luminance(color: Int) = listOf(16 to .2126, 8 to .7152, 0 to .0722).sumOf { (shift, weight) ->
        val c = ((color shr shift) and 0xFF) / 255.0
        weight * if (c <= .04045) c / 12.92 else ((c + .055) / 1.055).pow(2.4)
    }
    private fun contrast(a: Int, b: Int) = (max(luminance(a), luminance(b)) + .05) / (min(luminance(a), luminance(b)) + .05)

    @Test fun everyThemesOnColorStandsApartFromItsAccentAndReadsOnItsBackground() {
        GuideTheme.palettes.forEach { palette ->
            assertTrue("${palette.name}: ${GuideTheme.difference(palette.on, palette.accent)}", GuideTheme.difference(palette.on, palette.accent) >= GuideTheme.MIN_ON_DIFFERENCE)
            assertEquals("${palette.name} uses its own color", palette.on, GuideTheme.onFor(palette))
            assertTrue("${palette.name} on its background", contrast(palette.on, palette.background) >= 4.5)
            assertTrue("${palette.name} against the knob", contrast(palette.on, SettingsMark.KNOB) >= 4.5)
            assertTrue("${palette.name} against an off switch", GuideTheme.difference(palette.on, SettingsMark.OFF) >= 40)
        }
    }

    @Test fun aCustomAccentLikeTheOnColorGetsAnotherOnColor() {
        val mono = GuideTheme.palettes.first()
        val changed = mono.copy(accent = mono.on)
        assertTrue(GuideTheme.difference(GuideTheme.onFor(changed), changed.accent) >= GuideTheme.MIN_ON_DIFFERENCE)
    }
}
