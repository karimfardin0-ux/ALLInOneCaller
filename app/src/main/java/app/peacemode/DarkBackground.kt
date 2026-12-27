package app.peacemode

import java.util.Locale
import kotlin.math.pow

internal const val DEFAULT_DARK_BACKGROUND = 0xFF403D3D.toInt()
internal const val DARK_PRIMARY_TEXT = 0xFFF5F3F2.toInt()
internal const val DARK_SECONDARY_TEXT = 0xFFC2BEBE.toInt()
private const val BLACK = 0xFF000000.toInt()
private const val WHITE = 0xFFFFFFFF.toInt()

internal data class DarkBackgroundPreset(val label: String, val color: Int)

internal val darkBackgroundPresets = listOf(
    DarkBackgroundPreset("Warm Charcoal", DEFAULT_DARK_BACKGROUND),
    DarkBackgroundPreset("Slate Graphite", 0xFF2B2E33.toInt()),
    DarkBackgroundPreset("Soft Obsidian", 0xFF1C1E22.toInt()),
    DarkBackgroundPreset("Pitch Black", BLACK),
    DarkBackgroundPreset("Deep Espresso", 0xFF38312E.toInt())
)

internal fun rgbHex(color: Int) = String.format(Locale.ROOT, "#%06X", color and 0xFFFFFF)

internal fun parseRgbHex(value: String): Int? {
    val hex = value.trim().removePrefix("#")
    if (hex.length != 6 || hex.any { it !in "0123456789abcdefABCDEF" }) return null
    return hex.toInt(16) or BLACK
}

internal fun darkAccentSurface(background: Int) = ColorUtils.blendARGB(background, WHITE, .08f)

internal fun readableDarkBackground(color: Int): Int {
    val opaque = color or BLACK
    fun readable(background: Int) = ColorUtils.contrast(DARK_SECONDARY_TEXT, darkAccentSurface(background)) >= 4.5
    if (readable(opaque)) return opaque

    // Blend toward black just far enough to preserve contrast on the lightest content surface.
    var low = 0f
    var high = 1f
    repeat(12) {
        val amount = (low + high) / 2f
        val darkened = ColorUtils.blendARGB(opaque, BLACK, amount)
        if (readable(darkened)) high = amount else low = amount
    }
    return ColorUtils.blendARGB(opaque, BLACK, high)
}

// The palette needs only ARGB interpolation and opaque-color contrast.
internal object ColorUtils {
    fun blendARGB(first: Int, second: Int, ratio: Float): Int {
        fun blend(shift: Int): Int {
            val start = (first ushr shift) and 0xff
            val end = (second ushr shift) and 0xff
            return (start + (end - start) * ratio).toInt() shl shift
        }
        return blend(24) or blend(16) or blend(8) or blend(0)
    }

    fun contrast(first: Int, second: Int): Double {
        val a = luminance(first)
        val b = luminance(second)
        return (maxOf(a, b) + .05) / (minOf(a, b) + .05)
    }

    private fun luminance(color: Int): Double {
        fun linear(shift: Int): Double {
            val component = ((color ushr shift) and 0xff) / 255.0
            return if (component <= .04045) component / 12.92 else ((component + .055) / 1.055).pow(2.4)
        }
        return .2126 * linear(16) + .7152 * linear(8) + .0722 * linear(0)
    }
}
