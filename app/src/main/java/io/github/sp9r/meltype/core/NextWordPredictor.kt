package io.github.sp9r.meltype.core

/** A pair of consecutively committed texts; [count] is how often [next] followed [prev], [lastUsed] epoch millis. */
data class LearnedBigram(val prev: String, val next: String, val count: Int, val lastUsed: Long)

/**
 * Next-word prediction shown in the idle candidate bar after a commit: the texts that most often
 * followed the last committed text. Pure logic so it can be unit tested; storage lives in MeltypeSettings
 * and stays on this device.
 */
object NextWordPredictor {
    const val MIN_COUNT = 2
    const val MAX_BIGRAMS = 500
    const val MAX_SUGGESTIONS = 4
    private const val MAX_TEXT_LEN = 24

    private fun usable(s: String) = s.isNotEmpty() && s.length <= MAX_TEXT_LEN && s.any { it.isLetterOrDigit() }

    /** Fixed set phrases that are offered right after a commit until the user's own history takes over. */
    private val STATIC_NEXT: Map<String, List<String>> = mapOf(
        "よろしく" to listOf("お願いします", "お願いいたします"),
        "ありがとう" to listOf("ございます", "ございました"),
        "お願い" to listOf("します", "いたします"),
        "お疲れ" to listOf("様です", "様でした"),
        "おはよう" to listOf("ございます"),
        "こんにちは" to listOf("。"),
        "すみません" to listOf("、"),
        "申し訳" to listOf("ございません", "ありません"),
        "失礼" to listOf("いたします", "します"),
        "承知" to listOf("しました", "いたしました"),
        "了解" to listOf("です", "しました"),
        "確認" to listOf("します", "お願いします"),
    )

    fun predict(learned: List<LearnedBigram>, prev: String, limit: Int = MAX_SUGGESTIONS): List<String> {
        val p = prev.trim()
        if (p.isEmpty()) return emptyList()
        val fromHistory = learned
            .filter { it.prev == p && it.count >= MIN_COUNT && it.next != p }
            .sortedWith(compareByDescending<LearnedBigram> { it.count }.thenByDescending { it.lastUsed })
            .map { it.next }
        return (fromHistory + (STATIC_NEXT[p] ?: emptyList()))
            .distinct()
            .take(limit)
    }

    /** Records that [next] followed [prev]; returns the list capped to [MAX_BIGRAMS] (rarest / oldest dropped). */
    fun record(learned: List<LearnedBigram>, prev: String, next: String, now: Long): List<LearnedBigram> {
        val p = prev.trim()
        val n = next.trim()
        if (!usable(p) || !usable(n)) return learned
        val existing = learned.firstOrNull { it.prev == p && it.next == n }
        val updated = if (existing != null) {
            learned.map { if (it === existing) it.copy(count = it.count + 1, lastUsed = now) else it }
        } else {
            learned + LearnedBigram(p, n, 1, now)
        }
        return if (updated.size <= MAX_BIGRAMS) updated
        else updated.sortedWith(compareByDescending<LearnedBigram> { it.count }.thenByDescending { it.lastUsed }).take(MAX_BIGRAMS)
    }
}
