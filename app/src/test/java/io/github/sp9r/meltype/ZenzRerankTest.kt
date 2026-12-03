package io.github.sp9r.meltype

import io.github.sp9r.meltype.core.ZenzEngine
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
    fun grammarQuotesCandidate() {
        assertEquals("root ::= \"橋\"", ZenzRerank.grammarFor("橋"))
    }

    @Test
    fun parseResponseHandlesPlainAndChunked() {
        val plain = "HTTP/1.1 200 OK\r\nContent-Length: 4\r\n\r\nabcd".toByteArray()
        assertEquals("abcd", ZenzEngine.parseResponse(plain))
        val chunked = "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n2\r\nab\r\n2\r\ncd\r\n0\r\n\r\n".toByteArray()
        assertEquals("abcd", ZenzEngine.parseResponse(chunked))
        assertNull(ZenzEngine.parseResponse("HTTP/1.1 500 X\r\n\r\nzz".toByteArray()))
        assertNull(ZenzEngine.parseResponse("garbage".toByteArray()))
    }
}
