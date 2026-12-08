package io.github.sp9r.meltype

import io.github.sp9r.meltype.core.ZenzRerank
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ZenzRerankTest {
    private val ctxMark = "\uEE02"
    private val readMark = "\uEE00"
    private val outMark = "\uEE01"

    @Test
    fun promptWithContextUsesKatakanaReading() {
        assertEquals(ctxMark + "私は" + readMark + "ハシヲワタル" + outMark, ZenzRerank.prompt("私は", "はしをわたる"))
    }

    @Test
    fun promptWithoutContextOmitsContextMarker() {
        assertEquals(readMark + "ハシ" + outMark, ZenzRerank.prompt(null, "はし"))
        assertEquals(readMark + "ハシ" + outMark, ZenzRerank.prompt("", "はし"))
    }

    @Test
    fun promptNormalizesSpacesAndNewlines() {
        assertEquals(ctxMark + "a\u3000b" + readMark + "ア" + outMark, ZenzRerank.prompt("a b\n", "あ"))
    }

    @Test
    fun scorableRejectsUnsafeText() {
        assertTrue(ZenzRerank.scorable("橋を渡る"))
        assertFalse(ZenzRerank.scorable(""))
        assertFalse(ZenzRerank.scorable("a\"b"))
        assertFalse(ZenzRerank.scorable("a\b"))
        assertFalse(ZenzRerank.scorable("a\nb"))
        assertFalse(ZenzRerank.scorable("\uD83D\uDE00"))
        assertFalse(ZenzRerank.scorable("あ".repeat(25)))
    }

    @Test
    fun selectCandidatesKeepsBaseFirstAndCaps() {
        val out = ZenzRerank.selectCandidates("橋", listOf("端", "橋", "箸", "a\"b", "A", "B", "C", "D"))
        assertEquals("橋", out.first())
        assertEquals(ZenzRerank.MAX_CANDIDATES, out.size)
        assertEquals(out.size, out.toSet().size)
        assertFalse(out.contains("a\"b"))
    }

    @Test
    fun pickRequiresMargin() {
        val scores = mapOf("端" to -1.0, "橋" to -3.0)
        assertNull(ZenzRerank.pick("橋", scores, 3.0))
        assertEquals("端", ZenzRerank.pick("橋", scores, 1.5))
        assertNull(ZenzRerank.pick("橋", mapOf("端" to -1.0), 1.0))
        assertNull(ZenzRerank.pick("橋", mapOf("橋" to Double.NaN, "端" to 0.0), 1.0))
        assertEquals("箸", ZenzRerank.pick("橋", mapOf("橋" to -9.0, "端" to -4.0, "箸" to -1.0), 3.0))
    }

    @Test
    fun zenzGuardsRejectSymbolDropUntypedKanaAndUnknownEnglish() {
        val known: (String) -> Boolean = { it in setOf("google", "github", "meltype") }
        // Keeps symbols
        assertTrue(ZenzRerank.keepsSymbols("なに?", "何?"))
        assertTrue(ZenzRerank.keepsSymbols("なに?", "何？"))
        assertFalse(ZenzRerank.keepsSymbols("なに?", "何"))
        // Untyped reading completion / hallucination
        assertTrue(ZenzRerank.isPlausibleReadingAlignment("はしをわたる", "橋を渡る"))
        assertFalse(ZenzRerank.isPlausibleReadingAlignment("てすと", "テストです"))
        assertFalse(ZenzRerank.isPlausibleReadingAlignment("しゅうちゅう", "集中する"))
        // Unknown ASCII words vs known / literally typed
        assertTrue(ZenzRerank.hasOnlyKnownEnglish("ぐーぐる", "Google", known))
        assertFalse(ZenzRerank.hasOnlyKnownEnglish("ぜい", "Zei", known))
        assertFalse(ZenzRerank.hasOnlyKnownEnglish("かげある", "cageal", known))
        assertTrue(ZenzRerank.hasOnlyKnownEnglish("abc", "ABC", known))

        val filtered = ZenzRerank.selectCandidates(
            base = "テスト",
            candidates = listOf("テストです", "Zei", "てすと"),
            reading = "てすと",
            isKnownEnglish = known
        )
        assertEquals(listOf("テスト", "てすと"), filtered)
    }
}
