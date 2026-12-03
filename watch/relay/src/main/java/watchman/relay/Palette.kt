package watchman.relay

import kotlin.math.pow
import kotlin.math.roundToLong

// The owner's palette, as opaque ARGB: the only colours in both apps, aside from blends of them.
// The launcher icon XML and the phone's themes.xml repeat them. Contrast of every text pair: PaletteTest.
object Palette {
    const val Ink = 0xFF160B0C
    const val Orange = 0xFFC86236
    const val Plum = 0xFF864474
    const val Yellow = 0xFFF7D543
    const val Gold = 0xFFD2C16D

    // fg at alpha over an opaque bg, per sRGB channel (what Compose's compositeOver gives over an opaque colour).
    fun blend(fg: Long, alpha: Float, bg: Long): Long {
        fun ch(c: Long, shift: Int) = (c shr shift) and 0xFF
        fun mix(shift: Int) = (ch(fg, shift) * alpha + ch(bg, shift) * (1 - alpha)).roundToLong() shl shift
        return 0xFF000000 or mix(16) or mix(8) or mix(0)
    }

    // Plum surfaces on ink, from faint (0.15) to strong (0.45).
    fun plumOnInk(alpha: Float) = blend(Plum, alpha, Ink)

    // Plain plum is 2.84:1 on ink; lifted with gold to 4:1 so rings, outlines and tracks clear 3:1.
    val PlumLight = blend(Gold, 0.25f, Plum)
}

// WCAG 2.x contrast ratio of two opaque colours, 1.0 to 21.0.
fun contrast(a: Long, b: Long): Double {
    fun lin(c: Long): Double {
        val s = (c and 0xFF) / 255.0
        return if (s <= 0.04045) s / 12.92 else ((s + 0.055) / 1.055).pow(2.4)
    }
    fun lum(c: Long) = 0.2126 * lin(c shr 16) + 0.7152 * lin(c shr 8) + 0.0722 * lin(c)
    val (x, y) = lum(a) to lum(b)
    return (maxOf(x, y) + 0.05) / (minOf(x, y) + 0.05)
}
