package watchman.relay

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import watchman.relay.Palette.Gold
import watchman.relay.Palette.Ink
import watchman.relay.Palette.Orange
import watchman.relay.Palette.Plum
import watchman.relay.Palette.PlumLight
import watchman.relay.Palette.Yellow
import watchman.relay.Palette.plumOnInk

// WCAG AA for every colour pair the two apps draw: 4.5:1 for text, 3:1 for rings, outlines, icons and bars.
// Never used for text, on purpose: gold on plum 3.75, yellow on orange 2.8, ink on PlumLight 4.0, orange on plumOnInk(0.35) 3.7.
class PaletteTest {
    private val surfaces = listOf(0.15f, 0.25f, 0.35f, 0.45f).map(::plumOnInk)

    private fun atLeast(min: Double, fg: Long, bg: Long) {
        val c = contrast(fg, bg)
        assertTrue("%08X on %08X is %.2f, under %.1f".format(fg, bg, c, min), c >= min)
    }

    @Test fun formulaMatchesWcag() {
        assertEquals(21.0, contrast(0xFF000000, 0xFFFFFFFF), 1e-9)
        assertEquals(1.0, contrast(Ink, Ink), 1e-9)
        assertEquals(contrast(Yellow, Ink), contrast(Ink, Yellow), 1e-12)
    }

    @Test fun blendIsOpaqueAndEndsAtItsInputs() {
        assertEquals(Plum, Palette.blend(Plum, 1f, Ink))
        assertEquals(Ink, Palette.blend(Plum, 0f, Ink))
        assertEquals(0xFF000000, Palette.blend(Plum, 0.5f, Ink) and 0xFF000000)
    }

    @Test fun textPairsPassAA() {
        for (fg in listOf(Yellow, Gold, Orange)) atLeast(4.5, fg, Ink)
        for (bg in listOf(Yellow, Orange, Gold)) atLeast(4.5, Ink, bg)
        atLeast(4.5, Yellow, Plum)
        for (bg in surfaces) { atLeast(4.5, Yellow, bg); atLeast(4.5, Gold, bg) }
    }

    @Test fun graphicsPairsPass3To1() {
        for (fg in listOf(PlumLight, Yellow, Gold, Orange)) atLeast(3.0, fg, Ink)
    }
}
