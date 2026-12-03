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
        val kata = RomajiDetector.toKatakana(reading)
        val ctx = left.orEmpty().replace("\n", "").replace("\r", "").replace(' ', '　').takeLast(MAX_LEFT_CONTEXT)
        val sb = StringBuilder()
        if (ctx.isNotEmpty()) sb.append('').append(ctx)
        sb.append('').append(kata).append('')
        return sb.toString()
    }

    /** Characters the grammar-constrained scoring can carry safely, and candidate kinds worth scoring. */
    fun scorable(text: String): Boolean {
        if (text.isEmpty() || text.length > MAX_CANDIDATE_LENGTH) return false
        for (ch in text) {
            if (ch == '"' || ch == '\\' || ch == '\n' || ch == '\r' || ch.isISOControl()) return false
            if (Character.isSurrogate(ch)) return false // emoji and other non-BMP candidates
        }
        return true
    }

    /** The displayed text first, then the other scorable candidates, capped at [MAX_CANDIDATES]. */
    fun selectCandidates(base: String, candidates: List<String>): List<String> {
        val out = LinkedHashSet<String>()
        if (scorable(base)) out.add(base)
        for (c in candidates) {
            if (out.size >= MAX_CANDIDATES) break
            if (scorable(c)) out.add(c)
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

    /** GBNF grammar that only allows [text] followed by the end of the sequence. */
    fun grammarFor(text: String): String = "root ::= \"$text\""
}
