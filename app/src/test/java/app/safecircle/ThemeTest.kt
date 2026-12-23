package app.safecircle

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

/** Every theme, light and dark, must keep text readable: WCAG AA, 4.5:1 for text, 3:1 for edges and big shapes. */
class ThemeTest {
    private fun lum(c: Color): Double {
        fun ch(v: Float) = if (v <= 0.03928) v / 12.92 else ((v + 0.055) / 1.055).pow(2.4)
        return 0.2126 * ch(c.red) + 0.7152 * ch(c.green) + 0.0722 * ch(c.blue)
    }

    private fun ratio(a: Color, b: Color) = (max(lum(a), lum(b)) + 0.05) / (min(lum(a), lum(b)) + 0.05)

    private val failures = mutableListOf<String>()

    private fun check(what: String, fg: Color, bg: Color, need: Double = 4.5) {
        val r = ratio(fg, bg)
        if (r < need) failures += "$what: %.2f < $need".format(r)
    }

    @Test
    fun everyThemeIsReadable() {
        for (p in PALETTES) for (dark in listOf(false, true)) {
            val t = if (dark) p.dark else p.light
            val s = if (dark) DarkStatus else LightStatus
            val n = "${p.key} ${if (dark) "dark" else "light"}"
            val surfaces = listOf("page" to t.page, "lowest" to t.lowest, "low" to t.low, "mid" to t.mid, "high" to t.high, "highest" to t.highest)
            for ((sn, bg) in surfaces) {
                check("$n ink on $sn", t.ink, bg)
                check("$n ink2 on $sn", t.ink2, bg)
                check("$n ok text on $sn", s.ok, bg)
                check("$n warn text on $sn", s.warn, bg)
                check("$n alarm text on $sn", s.alarmText, bg)
            }
            check("$n ink on tonal button", t.ink, t.tonal)
            check("$n button text", t.onAccent, t.accent)
            check("$n button on page", t.accent, t.page, 3.0)
            check("$n outline on page", t.line, t.page, 3.0)
            check("$n ok pill", s.ok, s.okBg)
            check("$n warn pill", s.warn, s.warnBg)
            check("$n alarm pill", s.alarmText, s.alarmBg)
            check("$n white on SOS red", Color.White, s.alarm)
            check("$n white on the SOS screens' darker panels", Color.White, Recess.compositeOver(s.alarm)) // M14
            check("$n ink on amber screen", t.ink, s.warnBg) // "Are you OK?"
            check("$n ink on green tint", t.ink, s.okBg)
        }
        // M21 accents: the band's text on its tint. The fill only paints pictures, never text or anything to read.
        for (a in ACCENTS) for (dark in listOf(false, true)) {
            val t = if (dark) a.dark else a.light
            check("${a.key} ${if (dark) "dark" else "light"} band text", t.ink, t.bg)
        }
        assertTrue(failures.joinToString("\n"), failures.isEmpty())
    }

    @Test
    fun brokenColoursAreCaught() { // the check itself must fail on a bad pair
        check("pale grey", Color(0xFFBBBBBB), Color.White)
        assertTrue(failures.size == 1)
    }
}
