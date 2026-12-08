package io.github.sp9r.meltype.core

/**
 * Pure logic for the optional zenz (neural kana-kanji model) rerank: prompt format, candidate filtering and the
 * margin rule. No Android or process code here so it can be unit tested.
 */
object ZenzRerank {
    /** zenz must beat the displayed candidate's log-likelihood by this much (nats) before it replaces it. */
    const val MARGIN = 3.0

    /** Readings shorter than this are not reranked (the model is unreliable on tiny fragments). */
    const val MIN_READING_LENGTH = 3

    /** How many candidates (displayed one included) are scored per clause. */
    const val MAX_CANDIDATES = 6

    private const val MAX_LEFT_CONTEXT = 40
    private const val MAX_CANDIDATE_LENGTH = 24

    /** zenz v3 prompt: optional left context, katakana reading, then the model writes the converted text. */
    fun prompt(left: String?, reading: String): String {
        val kata = RomajiDetector.toKatakana(toHalfWidthAscii(reading))
        val ctx = toHalfWidthAscii(left.orEmpty())
            .replace("\n", "")
            .replace("\r", "")
            .replace(' ', '　')
            .takeLast(MAX_LEFT_CONTEXT)
        val sb = StringBuilder()
        if (ctx.isNotEmpty()) sb.append('').append(ctx)
        sb.append('').append(kata).append('')
        return sb.toString()
    }

    /** Candidate kinds worth scoring (short, BMP-only, no quotes or control characters). */
    fun scorable(text: String): Boolean {
        if (text.isEmpty() || text.length > MAX_CANDIDATE_LENGTH) return false
        for (ch in text) {
            if (ch == '"' || ch == '\\' || ch == '\n' || ch == '\r' || ch.isISOControl()) return false
            if (Character.isSurrogate(ch)) return false // emoji and other non-BMP candidates
        }
        return true
    }

    /**
     * Guards against zenz choosing a candidate that drops input symbols, hallucinates untyped
     * trailing/inserted kana, or emits unknown ASCII spellings.
     */
    fun isAcceptable(
        reading: String,
        candidate: String,
        isKnownEnglish: ((String) -> Boolean)? = null
    ): Boolean {
        if (!scorable(candidate)) return false
        if (!keepsSymbols(reading, candidate)) return false
        if (!isPlausibleReadingAlignment(reading, candidate)) return false
        if (isKnownEnglish != null && !hasOnlyKnownEnglish(reading, candidate, isKnownEnglish)) return false
        return true
    }

    fun keepsSymbols(reading: String, candidate: String): Boolean {
        val candNorm = toHalfWidthAscii(candidate)
        val readNorm = toHalfWidthAscii(reading)
        val needed = HashMap<Char, Int>()
        for (ch in readNorm) {
            if (isTrackedSymbol(ch)) {
                needed[ch] = (needed[ch] ?: 0) + 1
            }
        }
        if (needed.isEmpty()) return true
        val present = HashMap<Char, Int>()
        for (ch in candNorm) {
            if (isTrackedSymbol(ch)) {
                present[ch] = (present[ch] ?: 0) + 1
            }
        }
        for ((sym, count) in needed) {
            val actual = present[sym] ?: 0
            if (actual < count) return false
        }
        return true
    }

    fun isPlausibleReadingAlignment(reading: String, candidate: String): Boolean {
        val r = normalizeKana(reading)
        if (r.isEmpty()) return true
        val segs = ArrayList<AlignSeg>()
        var i = 0
        while (i < candidate.length) {
            val ch = candidate[i]
            val hira = toHiraganaChar(ch)
            if (hira != null) {
                segs.add(AlignSeg.Kana(hira))
                i++
            } else {
                while (i < candidate.length && toHiraganaChar(candidate[i]) == null) {
                    i++
                }
                segs.add(AlignSeg.Opaque)
            }
        }
        if (segs.isEmpty()) return false
        // dp[s][p] = can segs[0 until s] align to r[0 until p]
        val m = segs.size
        val n = r.length
        var cur = BooleanArray(n + 1)
        cur[0] = true
        for (s in 0 until m) {
            val next = BooleanArray(n + 1)
            when (val seg = segs[s]) {
                is AlignSeg.Kana -> {
                    for (p in 0 until n) {
                        if (cur[p] && kanaMatches(r[p], seg.ch)) {
                            next[p + 1] = true
                        }
                    }
                }
                AlignSeg.Opaque -> {
                    var seen = false
                    for (p in 0 until n) {
                        if (cur[p]) seen = true
                        if (seen) next[p + 1] = true
                    }
                }
            }
            cur = next
        }
        return cur[n]
    }

    fun hasOnlyKnownEnglish(
        reading: String,
        candidate: String,
        isKnownEnglish: (String) -> Boolean
    ): Boolean {
        val readLower = toHalfWidthAscii(reading).lowercase()
        var i = 0
        while (i < candidate.length) {
            val ch = candidate[i]
            if (ch in 'a'..'z' || ch in 'A'..'Z') {
                var j = i + 1
                while (j < candidate.length && (candidate[j] in 'a'..'z' || candidate[j] in 'A'..'Z')) j++
                val word = candidate.substring(i, j)
                if (word.length >= 2) {
                    val lower = word.lowercase()
                    if (!readLower.contains(lower) && !isKnownEnglish(lower)) {
                        return false
                    }
                }
                i = j
            } else {
                i++
            }
        }
        return true
    }

    private sealed class AlignSeg {
        data class Kana(val ch: Char) : AlignSeg()
        data object Opaque : AlignSeg()
    }

    private fun isTrackedSymbol(ch: Char): Boolean {
        if (ch.isLetterOrDigit()) return false
        if (ch == 'ー' || ch == '・') return false
        if (ch in '\u3040'..'\u309F' || ch in '\u30A0'..'\u30FF') return false
        if (ch == ' ' || ch == '\u3000') return false
        return true
    }

    private fun toHiraganaChar(ch: Char): Char? = when (ch) {
        in '\u3041'..'\u3096' -> ch
        in '\u30A1'..'\u30F6' -> (ch.code - 0x60).toChar()
        'ー' -> 'ー'
        else -> null
    }

    private fun normalizeKana(s: String): String = buildString(s.length) {
        for (ch in toHalfWidthAscii(s)) {
            append(toHiraganaChar(ch) ?: ch.lowercaseChar())
        }
    }

    private fun kanaMatches(rc: Char, kc: Char): Boolean {
        if (rc == kc) return true
        if (kc == 'ー' && rc in "あいうえおうー") return true
        if (rc == 'ー' && kc in "あいうえおうー") return true
        return false
    }

    private fun toHalfWidthAscii(s: String): String = buildString(s.length) {
        for (ch in s) {
            when (ch) {
                '\u3000' -> append(' ')
                in '\uFF01'..'\uFF5E' -> append((ch.code - 0xFEE0).toChar())
                else -> append(ch)
            }
        }
    }

    /** The displayed text first, then the other scorable (and optionally guarded) candidates, capped at [MAX_CANDIDATES]. */
    fun selectCandidates(
        base: String,
        candidates: List<String>,
        reading: String? = null,
        isKnownEnglish: ((String) -> Boolean)? = null
    ): List<String> {
        val out = LinkedHashSet<String>()
        if (scorable(base)) out.add(base)
        for (c in candidates) {
            if (out.size >= MAX_CANDIDATES) break
            val ok = if (reading != null) isAcceptable(reading, c, isKnownEnglish) else scorable(c)
            if (ok) out.add(c)
        }
        return out.toList()
    }

    /**
     * The replacement for [base], or null to keep it. [scores] holds log-likelihoods; a missing or non-finite
     * score disqualifies a candidate, and a missing base score keeps the base.
     */
    fun pick(base: String, scores: Map<String, Double>, margin: Double = MARGIN): String? {
        val baseScore = scores[base]?.takeIf { it.isFinite() } ?: return null
        var best: String? = null
        var bestScore = baseScore + margin
        for ((text, s) in scores) {
            if (text == base || !s.isFinite()) continue
            if (s > bestScore) {
                best = text
                bestScore = s
            }
        }
        return best
    }

    fun cacheKey(left: String?, reading: String, base: String, candidates: List<String>): String =
        left.orEmpty().takeLast(MAX_LEFT_CONTEXT) + "\u0001" + reading + "\u0001" + base + "\u0001" + candidates.joinToString("\u0002")
}
