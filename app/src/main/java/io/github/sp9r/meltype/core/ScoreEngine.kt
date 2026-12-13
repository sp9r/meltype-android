package io.github.sp9r.meltype.core

enum class SegmentKind {
    JAPANESE,
    ENGLISH,
    LITERAL
}

data class ScoredSegment(
    val kind: SegmentKind,
    val raw: String,
    val startIndex: Int,
    val endIndex: Int,
    val hiragana: String = "",
    val canonicalEnglish: String? = null
)

/**
 * Meltype hybrid Japanese/English detector and boundary segmenter.
 * Segments mixed strings such as "kyouhagoogledekensaku" -> [JP(きょうは), EN(google), JP(でけんさく)]
 * while preserving full English sentences, model numbers (RTX4090), /commands, @mentions, and $vars.
 */
class ScoreEngine(
    private val dictionaries: MeltypeDictionaries,
    private val typoCorrectionEnabled: () -> Boolean = { true }
) {
    val typoEngine: RomajiTypoEngine = RomajiTypoEngine(dictionaries)

    private data class SegmentCacheKey(
        val input: String,
        val overrides: List<Pair<IntRange, SegmentKind>>,
        val typoEnabled: Boolean,
        val englishMode: Boolean
    )

    private val segmentCache = object : LinkedHashMap<SegmentCacheKey, List<ScoredSegment>>(32, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<SegmentCacheKey, List<ScoredSegment>>?): Boolean = size > 32
    }

    fun segment(
        input: String,
        overrides: Map<IntRange, SegmentKind> = emptyMap(),
        englishMode: Boolean = false
    ): List<ScoredSegment> {
        if (input.isEmpty()) return emptyList()
        val key = SegmentCacheKey(
            input = input,
            overrides = if (overrides.isEmpty()) emptyList() else overrides.entries.map { it.key to it.value },
            typoEnabled = typoCorrectionEnabled(),
            englishMode = englishMode
        )
        synchronized(segmentCache) {
            segmentCache[key]?.let { return it }
        }
        val computed = segmentInternal(input, overrides, englishMode)
        synchronized(segmentCache) {
            segmentCache[key] = computed
        }
        return computed
    }

    private fun segmentInternal(
        input: String,
        overrides: Map<IntRange, SegmentKind>,
        englishMode: Boolean
    ): List<ScoredSegment> {

        // 1. Check whole-input English sentence heuristic when spaces exist
        if (input.contains(' ') && isLikelyEnglishSentence(input) && overrides.isEmpty()) {
            val canon = canonicalizeEnglishSentence(input)
            return listOf(ScoredSegment(SegmentKind.LITERAL, input, 0, input.length, canonicalEnglish = canon))
        }

        // 2. Partition input into coarse runs: whitespace/punctuation, literal tokens (/cmd, @user, $var, URL, model numbers), or alpha runs
        val out = ArrayList<ScoredSegment>()
        var i = 0
        while (i < input.length) {
            val ch = input[i]

            // Check explicit user override covering position i
            val overrideEntry = overrides.entries.firstOrNull { it.key.first == i }
            if (overrideEntry != null) {
                val range = overrideEntry.key
                val sub = input.substring(range.first, range.last + 1)
                when (overrideEntry.value) {
                    SegmentKind.JAPANESE -> {
                        val analysis = RomajiDetector.analyze(sub, strictForDetection = false)
                        out.add(
                            ScoredSegment(
                                kind = SegmentKind.JAPANESE,
                                raw = sub,
                                startIndex = range.first,
                                endIndex = range.last + 1,
                                hiragana = analysis.displayKanaOrTail
                            )
                        )
                    }
                    SegmentKind.ENGLISH -> {
                        out.add(
                            ScoredSegment(
                                kind = SegmentKind.ENGLISH,
                                raw = sub,
                                startIndex = range.first,
                                endIndex = range.last + 1,
                                canonicalEnglish = dictionaries.properNounCanonical[sub.lowercase()]
                            )
                        )
                    }
                    SegmentKind.LITERAL -> {
                        out.add(ScoredSegment(SegmentKind.LITERAL, sub, range.first, range.last + 1))
                    }
                }
                i = range.last + 1
                continue
            }

            // URL prefix or sigil tokens (/cmd at token start, @mention, $var)
            if ((ch == '/' && (i == 0 || input[i - 1].isWhitespace())) || ch == '@' || ch == '$') {
                var end = i + 1
                while (end < input.length && !input[end].isWhitespace()) end++
                out.add(ScoredSegment(SegmentKind.LITERAL, input.substring(i, end), i, end))
                i = end
                continue
            }
            if (input.startsWith("http://", i, ignoreCase = true) ||
                input.startsWith("https://", i, ignoreCase = true) ||
                input.startsWith("www.", i, ignoreCase = true)
            ) {
                var end = i
                while (end < input.length && !input[end].isWhitespace()) end++
                out.add(ScoredSegment(SegmentKind.LITERAL, input.substring(i, end), i, end))
                i = end
                continue
            }

            // Domain names (x.com/, github.io, example.co.jp) and ampersand brand pairs (H&M, R&D)
            val specialSpan = detectDomainOrSymbolBrandSpan(input, i, overrides)
            if (specialSpan != null) {
                val (spanKind, spanEnd) = specialSpan
                out.add(ScoredSegment(spanKind, input.substring(i, spanEnd), i, spanEnd))
                i = spanEnd
                continue
            }

            // Utility function calls like hex(dadada), rgb(59,130,246), hsl(...), unix(...), iso(...), uuid()
            val fnEnd = detectUtilityFunctionSpan(input, i, overrides)
            if (fnEnd > i) {
                out.add(ScoredSegment(SegmentKind.LITERAL, input.substring(i, fnEnd), i, fnEnd))
                i = fnEnd
                continue
            }

            // Math function names followed by '(' like sin(30), cos(x), tan(45)
            val mathFnEnd = detectMathFunctionEnd(input, i, overrides)
            if (mathFnEnd > i) {
                out.add(
                    ScoredSegment(
                        kind = SegmentKind.ENGLISH,
                        raw = input.substring(i, mathFnEnd),
                        startIndex = i,
                        endIndex = mathFnEnd
                    )
                )
                i = mathFnEnd
                continue
            }

            // Model numbers / alphanumerics like RTX4090, iPhone16, M4, 16GB, 4K
            if (isAsciiAlpha(ch) || ch.isDigit()) {
                val modelEnd = detectModelNumberSpan(input, i, overrides)
                if (modelEnd > i) {
                    out.add(
                        ScoredSegment(
                            kind = SegmentKind.ENGLISH,
                            raw = input.substring(i, modelEnd),
                            startIndex = i,
                            endIndex = modelEnd
                        )
                    )
                    i = modelEnd
                    continue
                }
            }

            if (isAsciiAlpha(ch)) {
                val hyphenEnglish = detectHyphenatedEnglishSpan(input, i, overrides)
                if (hyphenEnglish != null) {
                    out.add(hyphenEnglish)
                    i = hyphenEnglish.endIndex
                    continue
                }
                var end = i
                while (end < input.length && isAsciiAlpha(input[end])) {
                    if (overrides.keys.any { it.first == end }) break
                    if (end > i) {
                        val canSplitHere = input[end].isUpperCase() ||
                            input[end - 1].lowercaseChar() in charArrayOf('a', 'i', 'u', 'e', 'o', 'n')
                        if (canSplitHere && detectModelNumberSpan(input, end, overrides, requireExplicitPrefix = !input[end].isUpperCase()) > end) {
                            break
                        }
                    }
                    end++
                }
                val alphaRun = input.substring(i, end)
                val followedByDelimiter = end < input.length && (
                    input[end].isWhitespace() ||
                        input[end] in "。、.,!?！？" ||
                        (!input[end].isLetterOrDigit() && input[end] !in charArrayOf('-', '\'', '&', '.', '/'))
                    )
                val precededByDigit = i > 0 && input[i - 1].isDigit()
                // A romaji run touching single "-" (ー) is usually part of a katakana word ("insuto-rushita", "repo-to").
                // Do not let "--" pull an English word like "data--" into katakana reading.
                val nextIsSingleDash = end < input.length && input[end] == '-' && (end + 1 >= input.length || input[end + 1] != '-')
                val prevIsSingleDash = i >= 2 && input[i - 1] == '-' && input[i - 2] != '-' && isAsciiAlpha(input[i - 2])
                val touchesLongVowel = !englishMode && (nextIsSingleDash || prevIsSingleDash)
                out.addAll(
                    segmentAlphaRun(
                        run = alphaRun,
                        baseOffset = i,
                        endedByDelimiter = followedByDelimiter,
                        touchesLongVowel = touchesLongVowel,
                        precededByDigit = precededByDigit
                    )
                )
                i = end
                continue
            }

            // Existing Hiragana/Katakana/Kanji, '-' continuing a Japanese segment,
            // or "--" / "---" in Japanese mode (outside CLI flags like "--help", "--flag").
            val prevIsJpSeg = out.lastOrNull()?.let { it.kind == SegmentKind.JAPANESE && it.endIndex == i } == true
            val dashEnd = if (ch == '-') {
                var de = i
                while (de < input.length && input[de] == '-' && !overrides.keys.any { it.first == de }) {
                    de++
                }
                de
            } else {
                i
            }
            val dashCount = dashEnd - i
            val isJpDashRun = !englishMode && ch == '-' && (
                prevIsJpSeg ||
                    (dashCount >= 2 && !isCliFlagDashPrefix(input, i, dashEnd, overrides))
                )
            if (isJapaneseScript(ch) || ch == 'ー' || isJpDashRun) {
                var end = if (ch == '-') dashEnd else i + 1
                while (end < input.length && !overrides.keys.any { it.first == end }) {
                    val nc = input[end]
                    if (isJapaneseScript(nc) || nc == 'ー') {
                        end++
                    } else if (!englishMode && nc == '-') {
                        end++
                    } else {
                        break
                    }
                }
                val sub = input.substring(i, end)
                val hiraSub = sub.replace('-', 'ー')
                out.add(ScoredSegment(SegmentKind.JAPANESE, sub, i, end, hiragana = hiraSub))
                i = end
                continue
            }

            // Numbers, decimals, fractions, powers, and math expressions (1.6, 1/3, 40, 2^10, 2**10, 128*16=)
            if (ch.isDigit()) {
                var end = i + 1
                while (end < input.length) {
                    if (overrides.keys.any { it.first == end }) break
                    val nc = input[end]
                    if (nc.isDigit()) {
                        end++
                    } else if ((nc == '.' || nc == ',') && end + 1 < input.length && input[end + 1].isDigit() &&
                        !overrides.keys.any { it.first == end + 1 }
                    ) {
                        end++
                    } else if (nc == '*' && end + 2 < input.length && input[end + 1] == '*' &&
                        (input[end + 2].isDigit() || (input[end + 2] == '-' && end + 3 < input.length && input[end + 3].isDigit())) &&
                        !overrides.keys.any { it.first == end + 1 || it.first == end + 2 }
                    ) {
                        end += 2
                    } else if (nc in charArrayOf('+', '-', '*', '/', '^') && end + 1 < input.length &&
                        (input[end + 1].isDigit() || (nc == '^' && input[end + 1] == '-' && end + 2 < input.length && input[end + 2].isDigit())) &&
                        !overrides.keys.any { it.first == end + 1 }
                    ) {
                        end++
                    } else if (nc == '=' && input.substring(i, end).any { it in charArrayOf('+', '-', '*', '/', '^') }) {
                        end++
                        break
                    } else {
                        break
                    }
                }
                out.add(ScoredSegment(SegmentKind.LITERAL, input.substring(i, end), i, end))
                i = end
                continue
            }

            // Brackets (isolate individually or as an empty pair so closing-bracket matching sees clean tokens)
            if (UtilityConverter.isBracketChar(ch)) {
                val end = if (i + 1 < input.length &&
                    UtilityConverter.isBracketChar(input[i + 1]) &&
                    UtilityConverter.bracketCandidates(input.substring(i, i + 2), null).isNotEmpty()
                ) i + 2 else i + 1
                out.add(ScoredSegment(SegmentKind.LITERAL, input.substring(i, end), i, end))
                i = end
                continue
            }

            if (ch == '-') {
                out.add(ScoredSegment(SegmentKind.LITERAL, input.substring(i, dashEnd), i, dashEnd))
                i = dashEnd
                continue
            }

            // Other punctuation, whitespace (stop before '-' / 'ー' so standalone "--" is evaluated cleanly)
            var end = i + 1
            while (end < input.length && !isAsciiAlpha(input[end]) && !isJapaneseScript(input[end]) &&
                input[end] !in charArrayOf('/', '@', '$', 'ー', '-') && !input[end].isDigit() &&
                !UtilityConverter.isBracketChar(input[end])
            ) {
                if (overrides.keys.any { it.first == end }) break
                end++
            }
            out.add(ScoredSegment(SegmentKind.LITERAL, input.substring(i, end), i, end))
            i = end
        }

        // Merge consecutive JAPANESE segments cleanly
        val merged = ArrayList<ScoredSegment>(out.size)
        for (seg in out) {
            val prev = merged.lastOrNull()
            if (prev != null && prev.kind == SegmentKind.JAPANESE && seg.kind == SegmentKind.JAPANESE &&
                prev.endIndex == seg.startIndex
            ) {
                val combinedRaw = prev.raw + seg.raw
                merged[merged.lastIndex] = ScoredSegment(
                    kind = SegmentKind.JAPANESE,
                    raw = combinedRaw,
                    startIndex = prev.startIndex,
                    endIndex = seg.endIndex,
                    hiragana = prev.hiragana + seg.hiragana
                )
            } else {
                merged.add(seg)
            }
        }
        return merged
    }

    /**
     * Evaluates whether a whitespace-separated multi-word string is predominantly an English sentence.
     */
    fun isLikelyEnglishSentence(text: String): Boolean {
        val tokens = text.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
        if (tokens.size < 2) return false
        var englishVotes = 0
        var romajiVotes = 0
        for (tok in tokens) {
            val clean = tok.trim(',', '.', '!', '?', ';', ':', '"', '\'', '(', ')').lowercase()
            if (clean.isEmpty()) continue
            if (clean == "i" || clean == "a") {
                englishVotes++
                continue
            }
            val inEng = dictionaries.englishAllWords.contains(clean) || dictionaries.properNounCanonical.containsKey(clean)
            val analysis = RomajiDetector.analyze(RomajiDetector.readCRow(clean), strictForDetection = true)
            val isJp = dictionaries.japaneseWords.contains(clean) ||
                (clean.length >= 4 && analysis.isStrictValid && analysis.pendingTail.isEmpty() && !inEng)
            if (inEng && (!analysis.isStrictValid || clean !in dictionaries.japaneseOriginEnglishWords)) {
                englishVotes++
            } else if (isJp) {
                romajiVotes++
            }
        }
        return englishVotes >= 2 && englishVotes > romajiVotes
    }

    private fun canonicalizeEnglishSentence(input: String): String? {
        val sb = StringBuilder(input.length)
        var changed = false
        var i = 0
        while (i < input.length) {
            if (isAsciiAlpha(input[i])) {
                var end = i + 1
                while (end < input.length && isAsciiAlpha(input[end])) end++
                val word = input.substring(i, end)
                val lower = word.lowercase()
                val proper = if (word == lower) dictionaries.properNounCanonical[lower] else null
                if (proper != null && proper != word) {
                    sb.append(proper)
                    changed = true
                } else {
                    sb.append(word)
                }
                i = end
            } else {
                sb.append(input[i])
                i++
            }
        }
        return if (changed) sb.toString() else null
    }

    /**
     * Viterbi dynamic programming segmentation of a contiguous ASCII letter run into JAPANESE and ENGLISH segments.
     */
    private fun segmentAlphaRun(
        run: String,
        baseOffset: Int,
        endedByDelimiter: Boolean = false,
        touchesLongVowel: Boolean = false,
        precededByDigit: Boolean = false
    ): List<ScoredSegment> {
        val n = run.length
        if (n == 0) return emptyList()

        // Single-char shortcut (allow trailing 'k', 's', 'n' as pending Japanese, except l/q/v/x or uppercase -> English)
        if (n == 1) {
            val lower = run.lowercase()
            if (lower[0] in charArrayOf('l', 'q', 'v', 'x') || run[0].isUpperCase()) {
                return listOf(ScoredSegment(SegmentKind.ENGLISH, run, baseOffset, baseOffset + 1))
            }
            val a = RomajiDetector.analyze(RomajiDetector.readCRow(lower), strictForDetection = false)
            return listOf(
                ScoredSegment(
                    SegmentKind.JAPANESE,
                    run,
                    baseOffset,
                    baseOffset + 1,
                    hiragana = a.displayKanaOrTail
                )
            )
        }

        // Preserve deliberate TitleCase / UPPERCASE runs when they look English or CamelCase brand,
        // and preserve 2+ char all-uppercase acronyms (e.g. FF, TL, DM) so they aren't parsed as sokuon.
        val lowerRun = run.lowercase()
        val isAllUpperAcronym = n >= 2 && run.all { it.isUpperCase() }
        if (isAllUpperAcronym ||
            (run.any { it.isUpperCase() } && (dictionaries.englishAllWords.contains(lowerRun) || dictionaries.properNounCanonical.containsKey(lowerRun)))
        ) {
            return listOf(
                ScoredSegment(
                    kind = SegmentKind.ENGLISH,
                    raw = run,
                    startIndex = baseOffset,
                    endIndex = baseOffset + n,
                    canonicalEnglish = dictionaries.properNounCanonical[lowerRun]
                )
            )
        }

        data class Choice(
            val score: Double,
            val prevIdx: Int,
            val kind: SegmentKind,
            val hiragana: String = ""
        )

        // Japanese-first guard: when the whole lowercase run is already valid romaji
        // (e.g. "jouhouriron", "chottomatte", "happyounojunbi"), never carve ordinary English
        // words out of it ("hour", "matte", "happy"). Only a few brand words that are
        // themselves readable romaji may still be embedded (e.g. "youtubewomiru").
        val wholeRunReadable = isJapaneseFirstRun(run, lowerRun, endedByDelimiter, touchesLongVowel)
        val mixedCaseSpans = findMixedCaseProperNounSpans(run, lowerRun)
        if (wholeRunReadable && mixedCaseSpans.isEmpty() && READABLE_EMBEDDED_BRANDS.none { lowerRun.contains(it) }) {
            val analysis = RomajiDetector.analyze(lowerRun, strictForDetection = false)
            return listOf(
                ScoredSegment(
                    kind = SegmentKind.JAPANESE,
                    raw = run,
                    startIndex = baseOffset,
                    endIndex = baseOffset + n,
                    hiragana = analysis.displayKanaOrTail
                )
            )
        }

        val dp = Array<Choice?>(n + 1) { null }
        dp[0] = Choice(0.0, -1, SegmentKind.JAPANESE)

        for (i in 0 until n) {
            val cur = dp[i] ?: continue
            val maxEnd = minOf(n, i + 32)
            for (j in (i + 1)..maxEnd) {
                val sub = lowerRun.substring(i, j)
                val isAtEnd = (j == n)
                val cutsMixed = cutsMixedCaseSpan(mixedCaseSpans, i, j)

                // Option A: JAPANESE segment (keep clean intra-DP free of mid-syllable typo mutations)
                val jpEval = if (cutsMixed) {
                    null
                } else {
                    scoreJapaneseSpan(
                        sub = sub,
                        allowPendingTail = isAtEnd && !endedByDelimiter,
                        prevWasEnglish = (i > 0 && cur.kind == SegmentKind.ENGLISH),
                        isAtEnd = isAtEnd,
                        finalizePendingN = endedByDelimiter && isAtEnd,
                        precededByDigit = (i == 0 && precededByDigit)
                    )
                }
                if (jpEval != null) {
                    val mergeBonus = if (i > 0 && cur.kind == SegmentKind.JAPANESE) -2.0 else 0.0
                    val boundPrefixPenalty = if (i > 0 && cur.kind == SegmentKind.ENGLISH &&
                        lowerRun.substring(cur.prevIdx.coerceAtLeast(0), i) in dictionaries.englishBoundPrefixes &&
                        !PARTICLES.any { sub.startsWith(it) }
                    ) -4.0 else 0.0
                    val candidateScore = cur.score + jpEval.first + mergeBonus + boundPrefixPenalty
                    val existing = dp[j]
                    if (existing == null || candidateScore > existing.score) {
                        dp[j] = Choice(candidateScore, i, SegmentKind.JAPANESE, jpEval.second)
                    }
                }

                // Option B: ENGLISH segment (avoid 1-char splits unless invalid romaji like q/l/v/x at boundary)
                val enScore = if (wholeRunReadable && sub !in READABLE_EMBEDDED_BRANDS) {
                    null
                } else if (cutsMixed) {
                    null
                } else {
                    scoreEnglishSpan(sub, run.substring(i, j), prevIdx = i, nextPos = j, totalLen = n, fullRun = lowerRun, fullOriginalRun = run)
                }
                if (enScore != null) {
                    val enSplitPenalty = if (i > 0 && cur.kind == SegmentKind.ENGLISH) -6.0 else 0.0
                    val candidateScore = cur.score + enScore + enSplitPenalty
                    val existing = dp[j]
                    if (existing == null || candidateScore > existing.score) {
                        dp[j] = Choice(candidateScore, i, SegmentKind.ENGLISH)
                    }
                }
            }
        }
        // Fallback if DP failed
        if (dp[n] == null) {
            val a = RomajiDetector.analyze(lowerRun, strictForDetection = false)
            return listOf(ScoredSegment(SegmentKind.JAPANESE, run, baseOffset, baseOffset + n, hiragana = a.displayKanaOrTail))
        }

        val reversed = ArrayList<ScoredSegment>()
        var cursor = n
        while (cursor > 0) {
            val ch = dp[cursor]!!
            val prev = ch.prevIdx
            val rawSlice = run.substring(prev, cursor)
            val lowerSlice = rawSlice.lowercase()
            reversed.add(
                ScoredSegment(
                    kind = ch.kind,
                    raw = rawSlice,
                    startIndex = baseOffset + prev,
                    endIndex = baseOffset + cursor,
                    hiragana = ch.hiragana,
                    canonicalEnglish = if (ch.kind == SegmentKind.ENGLISH) dictionaries.properNounCanonical[lowerSlice] else null
                )
            )
            cursor = prev
        }
        reversed.reverse()
        val unknownEnglish = collapseUnknownEnglishRun(reversed, run, lowerRun, baseOffset, wholeRunReadable)
        if (unknownEnglish != null) return unknownEnglish
        return if (typoCorrectionEnabled()) {
            rescueUnreadableJapaneseSlices(reversed, run, baseOffset, endedByDelimiter)
        } else {
            reversed
        }
    }

    /**
     * Unknown English words (brand and service names such as "aliexpress", "vaultwarden") are not in
     * any dictionary, so the DP carves them into fragments (あlいExpress). When the run contains a
     * letter pattern that romaji never produces (x/q/l outside small-kana, e.g. "xp", "lt") and the
     * DP result is fragmentary, treat the whole lowercase run as one English word instead.
     */
    private fun collapseUnknownEnglishRun(
        dp: List<ScoredSegment>,
        run: String,
        lowerRun: String,
        baseOffset: Int,
        wholeRunReadable: Boolean
    ): List<ScoredSegment>? {
        if (wholeRunReadable || run.length < 5 || dp.size < 2) return null
        if (!run.all { it in 'a'..'z' }) return null
        if (!hasRomajiAlienLetter(lowerRun)) return null
        if (dp.none { it.kind == SegmentKind.ENGLISH }) return null
        // A real Japanese chunk (particle + verb tail, typo-prone word) means this is a Japanese/English mix.
        if (dp.any { it.kind == SegmentKind.JAPANESE && it.raw.length >= 3 }) return null
        val fragmentary = dp.any { it.kind == SegmentKind.ENGLISH && it.raw.length == 1 } ||
            dp.zipWithNext().any { (a, b) -> a.kind == SegmentKind.ENGLISH && b.kind == SegmentKind.ENGLISH }
        if (!fragmentary) return null
        return listOf(
            ScoredSegment(
                kind = SegmentKind.ENGLISH,
                raw = run,
                startIndex = baseOffset,
                endIndex = baseOffset + run.length,
                canonicalEnglish = dictionaries.properNounCanonical[lowerRun]
            )
        )
    }

    private fun hasRomajiAlienLetter(lower: String): Boolean {
        for (i in lower.indices) {
            val c = lower[i]
            if (c != 'x' && c != 'l' && c != 'q') continue
            val rest = lower.substring(i + 1)
            val ok = rest.startsWith("a") || rest.startsWith("i") || rest.startsWith("u") ||
                rest.startsWith("e") || rest.startsWith("o") || rest.startsWith("tu") ||
                rest.startsWith("tsu") || rest.startsWith("ya") || rest.startsWith("yu") ||
                rest.startsWith("yo") || rest.startsWith("wa") || rest.startsWith("ka") ||
                rest.startsWith("ke")
            if (!ok) return true
        }
        return false
    }

    private fun isWeakEnglishFragment(
        segments: List<ScoredSegment>,
        idx: Int
    ): Boolean {
        val seg = segments[idx]
        if (seg.kind != SegmentKind.ENGLISH) return false
        if (seg.raw.any { it.isUpperCase() }) return false
        val lower = seg.raw.lowercase()
        if (lower in SHORT_CLI_COMMANDS) {
            val prevSeg = segments.getOrNull(idx - 1)
            val nextSeg = segments.getOrNull(idx + 1)
            if (prevSeg == null && (nextSeg == null || (nextSeg.kind == SegmentKind.JAPANESE && nextSeg.raw.length >= 3))) {
                return false
            }
        }
        if (!dictionaries.englishAllWords.contains(lower)) return true
        if (lower.length <= 2) {
            val nextSeg = segments.getOrNull(idx + 1)
            val prevSeg = segments.getOrNull(idx - 1)
            val nextTinyJp = nextSeg != null && nextSeg.kind == SegmentKind.JAPANESE && nextSeg.raw.length <= 2
            val prevTinyJp = prevSeg != null && prevSeg.kind == SegmentKind.JAPANESE && prevSeg.raw.length <= 2
            val surroundedByJp = prevSeg?.kind == SegmentKind.JAPANESE && nextSeg?.kind == SegmentKind.JAPANESE
            if (!dictionaries.englishFocusedWords.contains(lower) || nextTinyJp || prevTinyJp || surroundedByJp) {
                return true
            }
        }
        return false
    }

    private fun rescueUnreadableJapaneseSlices(
        segments: List<ScoredSegment>,
        fullRun: String,
        baseOffset: Int,
        endedByDelimiter: Boolean
    ): List<ScoredSegment> {
        var hasWeak = false
        for (idx in segments.indices) {
            val s = segments[idx]
            if (isWeakEnglishFragment(segments, idx) ||
                (s.kind == SegmentKind.JAPANESE &&
                    typoEngine.firstUnreadableOffset(
                        s.raw.lowercase(),
                        final = endedByDelimiter || idx < segments.lastIndex
                    ) >= 0)
            ) {
                hasWeak = true
                break
            }
        }
        if (!hasWeak) return segments

        val out = ArrayList<ScoredSegment>(segments.size)
        var i = 0
        while (i < segments.size) {
            val s = segments[i]
            val strongEnglish = (s.kind == SegmentKind.ENGLISH && !isWeakEnglishFragment(segments, i))
            if (strongEnglish) {
                out.add(s)
                i++
                continue
            }
            var j = i + 1
            while (j < segments.size) {
                val next = segments[j]
                if (next.kind == SegmentKind.ENGLISH && !isWeakEnglishFragment(segments, j)) break
                j++
            }
            val startOff = segments[i].startIndex - baseOffset
            val endOff = segments[j - 1].endIndex - baseOffset
            val sliceRaw = fullRun.substring(startOff, endOff)
            val sliceLower = sliceRaw.lowercase()
            val isFinal = endedByDelimiter || j < segments.size
            val fix = typoEngine.fixUnreadable(sliceLower, final = isFinal)
            val containsSingleOrEmbeddedWeakEn = (i until j).any { k ->
                segments[k].kind == SegmentKind.ENGLISH && segments[k].raw.length <= 2
            }
            val resolvedKana = if (fix != null) {
                fix.kana
            } else if (sliceLower.length >= 4 &&
                sliceLower.all { it in 'a'..'z' } &&
                containsSingleOrEmbeddedWeakEn
            ) {
                val sliceHira = RomajiDetector.analyze(sliceLower, strictForDetection = false).finalizedHiragana()
                val readableFixes = typoEngine.suggestReadableTypos(
                    sliceLower,
                    sliceHira,
                    allowFinalTailTrim = isFinal
                )
                readableFixes.firstOrNull { it.isSingleWholeWord || typoEngine.isKnownReading(it.kana) }?.kana
            } else {
                null
            }
            if (resolvedKana != null) {
                out.add(
                    ScoredSegment(
                        kind = SegmentKind.JAPANESE,
                        raw = sliceRaw,
                        startIndex = baseOffset + startOff,
                        endIndex = baseOffset + endOff,
                        hiragana = resolvedKana
                    )
                )
            } else {
                for (k in i until j) out.add(segments[k])
            }
            i = j
        }
        return out
    }

    private fun scoreJapaneseSpan(
        sub: String,
        allowPendingTail: Boolean,
        prevWasEnglish: Boolean,
        allowTypoRecovery: Boolean = false,
        allowFinalTypoTrim: Boolean = false,
        isAtEnd: Boolean = false,
        finalizePendingN: Boolean = false,
        precededByDigit: Boolean = false
    ): Pair<Double, String>? {
        var effectiveSub = sub
        var cRead = RomajiDetector.readCRow(sub)
        var analysis = RomajiDetector.analyze(cRead, strictForDetection = true)
        var typoPenalty = if (cRead != sub && (dictionaries.countryWordList.contains(sub) || dictionaries.englishFocusedWords.contains(sub) || dictionaries.englishAllWords.contains(sub))) 5.0 else 0.0

        if (!analysis.isStrictValid || (analysis.pendingTail.isNotEmpty() && !allowPendingTail)) {
            if (allowTypoRecovery && sub.length >= 4 && !dictionaries.englishAllWords.contains(sub)) {
                val fix = typoEngine.fixUnreadable(sub, final = allowFinalTypoTrim)
                if (fix != null) {
                    effectiveSub = fix.right
                    cRead = RomajiDetector.readCRow(fix.right)
                    analysis = RomajiDetector.analyze(cRead, strictForDetection = true)
                    typoPenalty = if (fix.isSingleWholeWord) 0.25 else 1.4
                }
            }
        }

        val canFinalizeTrailingN = finalizePendingN && analysis.pendingTail == "n" && analysis.hiragana.isNotEmpty()
        if (!analysis.isStrictValid) return null
        if (analysis.pendingTail.isNotEmpty() && !allowPendingTail && !canFinalizeTrailingN) return null
        if (prevWasEnglish && analysis.hiragana.isEmpty()) return null
        // Never treat a bare 1-vowel tail at the end of an English word ("van" + "u", "cot" + "e") as Japanese.
        if (prevWasEnglish && isAtEnd && effectiveSub.length == 1 && effectiveSub[0].lowercaseChar() in charArrayOf('a', 'i', 'u', 'e', 'o')) {
            return null
        }
        // Never chop off a broken 1-kana incomplete tail right after an English word ("ill" + "いt")
        if (prevWasEnglish && analysis.hiragana.length <= 1 && analysis.pendingTail.isNotEmpty() && !canFinalizeTrailingN &&
            !PARTICLES.any { effectiveSub.startsWith(it) }
        ) {
            return null
        }

        val hira = if (canFinalizeTrailingN) analysis.finalizedHiragana() else analysis.displayKanaOrTail
        var score = effectiveSub.length * 1.15 - typoPenalty

        // Strong Japanese features boost
        score += analysis.strongYouon * 3.2
        score += analysis.tsuCount * 2.8
        score += analysis.sokuonCount * 1.6
        score += analysis.longVowels * 1.4

        if (dictionaries.japaneseWords.contains(effectiveSub) || dictionaries.japaneseWords.contains(cRead)) {
            score += 4.5
        }
        val finalizedHira = analysis.finalizedHiragana()
        if (finalizedHira.length >= 2 && (dictionaries.readingsSet.contains(finalizedHira) || dictionaries.readingToPhrases.containsKey(finalizedHira))) {
            score += 3.8
        } else if (typoPenalty > 0.0 && typoPenalty <= 0.3 && finalizedHira.length >= 2 && typoEngine.isKnownWord(finalizedHira)) {
            score += 3.0
        }

        // Counter reading immediately after digits (e.g., 30pungo -> 30 + ぷんご, 1ponn -> 1 + ぽん)
        if (precededByDigit && finalizedHira.isNotEmpty() && dictionaries.counterReadings.isNotEmpty()) {
            val counterMatched = (2..minOf(6, finalizedHira.length)).any { len ->
                finalizedHira.substring(0, len) in dictionaries.counterReadings
            } || finalizedHira in dictionaries.counterReadings
            if (counterMatched) {
                score += 4.5
            }
        }

        // Particle transitions at boundaries (e.g. "kyouha", "dekensaku", "wotsuika")
        val leadingParticle = PARTICLES.firstOrNull { effectiveSub.startsWith(it) && effectiveSub.length > it.length }
        if (leadingParticle != null) {
            val restHira = RomajiDetector.analyze(effectiveSub.substring(leadingParticle.length)).finalizedHiragana()
            if (dictionaries.readingsSet.contains(restHira) || dictionaries.japaneseWords.contains(effectiveSub.substring(leadingParticle.length))) {
                score += if (prevWasEnglish) 5.5 else 3.2
            } else if (prevWasEnglish && restHira.length >= 2) {
                score += 2.2
            }
        }
        val trailingParticle = PARTICLES.firstOrNull { effectiveSub.endsWith(it) && effectiveSub.length > it.length }
        if (trailingParticle != null) {
            val stemHira = RomajiDetector.analyze(effectiveSub.dropLast(trailingParticle.length)).finalizedHiragana()
            if (dictionaries.readingsSet.contains(stemHira) || dictionaries.japaneseWords.contains(effectiveSub.dropLast(trailingParticle.length))) {
                score += 4.2
            }
        }

        // Penalize long random-looking romaji only if it's ALSO an uncolliding English word
        if (effectiveSub.length >= 2 && dictionaries.englishAllWords.contains(effectiveSub) &&
            !dictionaries.japaneseWords.contains(effectiveSub) &&
            !dictionaries.readingsSet.contains(finalizedHira) &&
            finalizedHira !in COMMON_COLLIDING_KANA &&
            effectiveSub !in dictionaries.japaneseOriginEnglishWords
        ) {
            if (dictionaries.properNounCanonical.containsKey(effectiveSub) || dictionaries.englishFocusedWords.contains(effectiveSub)) {
                score -= 3.5
            }
        }

        // Penalize incomplete pending tail slightly when an alternative complete split exists
        if (analysis.pendingTail.isNotEmpty() && analysis.pendingTail != "n") {
            score -= 0.8
        }

        return score to hira
    }

    private fun isJapanesePersonNameRun(fullOriginalRun: String, fullLower: String): Int {
        if (fullOriginalRun.length < 2 || !fullOriginalRun[0].isUpperCase() || !fullOriginalRun.drop(1).all { it.isLowerCase() }) {
            return -1
        }
        val aFull = RomajiDetector.analyze(fullLower, strictForDetection = true)
        if (aFull.isStrictValid && (aFull.pendingTail.isEmpty() || aFull.pendingTail == "n") &&
            dictionaries.isJapaneseNameReading(aFull.finalizedHiragana())
        ) {
            return fullOriginalRun.length
        }
        for (p in PARTICLES) {
            if (fullLower.length > p.length + 1 && fullLower.endsWith(p)) {
                val stemLen = fullLower.length - p.length
                val aStem = RomajiDetector.analyze(fullLower.substring(0, stemLen), strictForDetection = true)
                if (aStem.isStrictValid && (aStem.pendingTail.isEmpty() || aStem.pendingTail == "n") &&
                    dictionaries.isJapaneseNameReading(aStem.finalizedHiragana())
                ) {
                    return stemLen
                }
            }
        }
        return -1
    }

    private fun scoreEnglishSpan(
        sub: String,
        originalSlice: String,
        prevIdx: Int,
        nextPos: Int,
        totalLen: Int,
        fullRun: String,
        fullOriginalRun: String
    ): Double? {
        val len = sub.length
        val analysisStrict = RomajiDetector.analyze(sub, strictForDetection = true)
        val isPureStrictRomaji = analysisStrict.isStrictValid
        val isCompleteRomaji = isPureStrictRomaji && (analysisStrict.pendingTail.isEmpty() || analysisStrict.pendingTail == "n")
        val hasNonChC = sub.indices.any { sub[it] == 'c' && sub.getOrNull(it + 1) != 'h' }
        val isRomajiLike = isPureStrictRomaji && !(len >= 3 && hasNonChC)
        val hasUppercase = originalSlice.any { it.isUpperCase() }
        val isAllUpper = len >= 2 && originalSlice.all { it.isUpperCase() }
        val isTitleCase = len >= 2 && originalSlice[0].isUpperCase() && (1 until len).all { originalSlice[it].isLowerCase() }

        // Single-char uppercase (e.g. Xnopost, Zjiku) or l/q/v/x fallback; never split a capitalized Japanese name or known English word at char 1.
        if (len == 1) {
            if (originalSlice[0].isUpperCase()) {
                val nextLower = nextPos < totalLen && fullOriginalRun[nextPos].isLowerCase()
                val nextParticle = nextPos < totalLen && PARTICLES.any { fullRun.startsWith(it, nextPos) }
                if (!nextLower || nextParticle) return 2.5
                val fullRom = RomajiDetector.analyze(fullRun, strictForDetection = true)
                val fullValidRomaji = fullRom.isStrictValid && (fullRom.pendingTail.isEmpty() || fullRom.pendingTail == "n")
                if (!fullValidRomaji && isJapanesePersonNameRun(fullOriginalRun, fullRun) < 0 &&
                    !dictionaries.englishAllWords.contains(fullRun) &&
                    !dictionaries.properNounCanonical.containsKey(fullRun)
                ) {
                    return 1.5
                }
                return null
            }
            return if (sub[0] in charArrayOf('l', 'q', 'v', 'x')) -1.5 else null
        }

        val isProper = dictionaries.properNounCanonical.containsKey(sub)
        val isFocused = dictionaries.englishFocusedWords.contains(sub)
        val isWord = dictionaries.englishAllWords.contains(sub)
        val isReadable = dictionaries.englishReadableWords.contains(sub)
        val isJpOrigin = sub in dictionaries.japaneseOriginEnglishWords
        val isJpPersonName = isTitleCase && isPureStrictRomaji &&
            (analysisStrict.pendingTail.isEmpty() || analysisStrict.pendingTail == "n") &&
            dictionaries.isJapaneseNameReading(analysisStrict.finalizedHiragana())

        // All-uppercase acronym run (e.g. USENsama, AInomodel): keep contiguous uppercase run as ENGLISH.
        if (isAllUpper && (prevIdx == 0 || !fullOriginalRun[prevIdx - 1].isUpperCase()) &&
            (nextPos == totalLen || !fullOriginalRun[nextPos].isUpperCase())
        ) {
            var score = len * 1.45 + 12.0
            if (nextPos == totalLen) {
                score += 1.0
            } else {
                val remaining = fullRun.substring(nextPos)
                if (PARTICLES.any { remaining.startsWith(it) } || dictionaries.japaneseWords.hasPrefix(remaining)) {
                    score += 2.2
                }
            }
            return score
        }

        // If sub is a standalone prefix typing of an English word at the end of input (length >= 3 & non-romaji or dangling consonant)
        if (!isWord && !isFocused && !isProper && !isJpPersonName) {
            if (!isPureStrictRomaji || (len >= 3 && !isCompleteRomaji && prevIdx == 0 && nextPos == totalLen)) {
                val precededByParticle = prevIdx > 0 && PARTICLES.any { fullRun.substring(0, prevIdx).endsWith(it) }
                val isPrefix = len >= 2 && (len >= 3 || prevIdx == 0 || precededByParticle || nextPos < totalLen) && (
                    dictionaries.englishFocusedWords.hasPrefix(sub) ||
                        dictionaries.englishAllWords.hasPrefix(sub) ||
                        dictionaries.countryWordList.hasPrefix(sub)
                    )
                val nextIsBoundary = (nextPos == totalLen) || PARTICLES.any { fullRun.startsWith(it, nextPos) }
                if (isPrefix && nextIsBoundary) {
                    return len * 1.35 + 2.5
                }
                if (!isPureStrictRomaji) {
                    // Unknown non-romaji whole alpha run (e.g. uncatalogued brand or unknown English word):
                    // keep as one ENGLISH segment unless typoEngine can repair it as Japanese.
                    if (prevIdx == 0 && nextPos == totalLen && len >= 3 &&
                        (!typoCorrectionEnabled() || typoEngine.fixUnreadable(sub, final = true) == null)
                    ) {
                        return len * 1.15 + 1.5
                    }
                    // Disallow splitting off unknown uncapitalized 2-char tails at run end (e.g. "au" + "st")
                    if (prevIdx > 0 && nextPos == totalLen && len <= 2 && !hasUppercase && !precededByParticle && sub !in SHORT_CLI_COMMANDS) {
                        return null
                    }
                    // Fallback for unknown non-romaji token (e.g., 2-letter acronyms like ls before Japanese, or code identifier).
                    // Never swallow a leading TitleCase 2-char prefix like "Zj" in "Zjiku" when the tail is readable Japanese.
                    val isTitleCase2Prefix = len == 2 && nextPos < totalLen &&
                        originalSlice[0].isUpperCase() && originalSlice[1].isLowerCase()
                    if (nextPos == totalLen || len >= 3 ||
                        (!isTitleCase2Prefix && len == 2 && typoEngine.firstUnreadableOffset(fullRun.substring(nextPos), final = true) < 0)
                    ) {
                        return len * 0.7 - (if (len == 2) 0.5 else 3.0)
                    }
                }
                return null
            }
            return null
        }

        // Known English word or capitalized Japanese name!
        if (isJpOrigin && isPureStrictRomaji && !hasUppercase) {
            // Word like "sushi", "karaoke", "anime": favor Japanese unless surrounded by English context
            return 0.5
        }

        // Very short <= 2-char lowercase romaji-valid English words ("be", "on", "to", "in", "go")
        // must never be carved out of a longer romaji/mixed run unless uppercase or CLI command.
        if (len <= 2 && isPureStrictRomaji && !hasUppercase && sub !in SHORT_CLI_COMMANDS && (prevIdx > 0 || nextPos < totalLen)) {
            return null
        }

        // Very short 2-char lowercase words inside runs should not carve up English/Japanese words
        // unless cleanly flanked by Japanese particles (or explicitly marked proper/uppercase).
        if (len <= 2 && !isProper && !hasUppercase && (prevIdx > 0 || nextPos < totalLen)) {
            if (!isFocused) return -5.5
            if (prevIdx > 0 && nextPos < totalLen) {
                val prevPrefix = fullRun.substring(0, prevIdx)
                val nextSuffix = fullRun.substring(nextPos)
                val flankedByParticles = PARTICLES.any { prevPrefix.endsWith(it) } &&
                    PARTICLES.any { nextSuffix.startsWith(it) }
                if (!flankedByParticles) return -5.5
            }
        }
        // Very short 2-3 char romaji-valid lowercase English words ("to", "ha", "be", "pa", "on", "go", "he", "ma", ...)
        // should NOT split Japanese strings unless typed with uppercase or as an isolated single word.
        if (len <= 3 && isRomajiLike && !hasUppercase) {
            if (len == 3 && !isCompleteRomaji && prevIdx == 0 && nextPos == totalLen) {
                return len * 1.45 + (if (isFocused) 4.0 else 2.0)
            }
            if (len == 3 && isProper && prevIdx == 0 && nextPos == totalLen &&
                sub !in SHORT_AMBIGUOUS_STOPWORDS &&
                !dictionaries.japaneseWords.contains(sub) &&
                !dictionaries.readingsSet.contains(analysisStrict.finalizedHiragana())
            ) {
                return len * 1.45 + 7.0
            }
            val midRunWithoutParticles = prevIdx > 0 && nextPos < totalLen &&
                !PARTICLES.any { fullRun.substring(0, prevIdx).endsWith(it) } &&
                !PARTICLES.any { fullRun.substring(nextPos).startsWith(it) }
            if (midRunWithoutParticles && !isProper) {
                return -6.0
            }
            if (len <= 2 && !isProper && (prevIdx > 0 || nextPos < totalLen)) {
                return -5.5
            }
            if (isReadable || sub in SHORT_AMBIGUOUS_STOPWORDS || isProper) {
                return -4.0
            }
            if (!isFocused && (prevIdx > 0 || nextPos < totalLen)) {
                return -5.5
            }
            return 1.2
        }

        var score = len * 1.45
        val subKana = if (isPureStrictRomaji) analysisStrict.finalizedHiragana() else ""
        val isCommonJpReading = isPureStrictRomaji && subKana.length >= 2 && (
            dictionaries.japaneseWords.contains(sub) ||
                dictionaries.readingsSet.contains(subKana) ||
                subKana in COMMON_COLLIDING_KANA
            )
        val isLowerStrictCollidingProper = isProper && !hasUppercase && isPureStrictRomaji && isCommonJpReading

        if (isJpPersonName) {
            score += 10.0
        } else if (isProper && (len >= 3 || hasUppercase)) {
            if (isLowerStrictCollidingProper && isCommonJpReading) {
                return -2.5
            }
            score += if (isLowerStrictCollidingProper) 1.5 else 9.0
        } else if (isFocused) {
            score += 6.0
        } else if (!isRomajiLike || (len >= 4 && !isCompleteRomaji)) {
            // Contains non-romaji sequence or trailing consonant (e.g. robot, meet/meeting, cat) + in English dict => strong signal
            score += 7.0
        } else {
            // Valid pure romaji AND in broad English dictionary (e.g. "time", "banana", "radio", "camera", "hero").
            val precededByParticle = prevIdx > 0 && PARTICLES.any { fullRun.substring(0, prevIdx).endsWith(it) }
            val fullAnalysis = RomajiDetector.analyze(fullRun, strictForDetection = true)
            val fullIsPureJp = isStrictJapaneseRomaji(fullAnalysis)
            if (!isFocused && !isProper && !hasUppercase && ((prevIdx > 0 && !precededByParticle) || (prevIdx == 0 && nextPos < totalLen && fullIsPureJp))) {
                return -4.0
            }
            score += if (isReadable) 1.5 else 3.2
            if (dictionaries.japaneseWords.contains(sub) ||
                dictionaries.readingsSet.contains(subKana)
            ) {
                score -= 2.8
            }
        }

        // Prevent splitting a capitalized Japanese name mid-word before non-particle Japanese (Takemoto != Take+もと)
        if (prevIdx == 0 && hasUppercase && nextPos < totalLen) {
            val expectedNameEnd = isJapanesePersonNameRun(fullOriginalRun, fullRun)
            if (expectedNameEnd > 0 && nextPos != expectedNameEnd) {
                return null
            }
        }

        // Guard against lowercase romaji-valid English words or colliding proper nouns ("make", "home", "node", "deno", "miro", "siri")
        // chopping contiguous lowercase Japanese stems ("makenai", "tsukaretanodekaeru", "kokodenohanashi", "mitemiro").
        if (isPureStrictRomaji &&
            (analysisStrict.pendingTail.isEmpty() || (isProper && analysisStrict.pendingTail == "n")) &&
            (!isProper || isLowerStrictCollidingProper) &&
            !hasUppercase &&
            (prevIdx > 0 || nextPos < totalLen)
        ) {
            val fullAnalysis = RomajiDetector.analyze(fullRun, strictForDetection = true)
            val fullIsPureJp = isStrictJapaneseRomaji(fullAnalysis)
            if (fullIsPureJp) {
                val precededByParticle = prevIdx > 0 && PARTICLES.any { fullRun.substring(0, prevIdx).endsWith(it) }
                val followedByParticle = nextPos < totalLen && CASE_PARTICLES.any { fullRun.startsWith(it, nextPos) }
                val missingBoundary = (prevIdx > 0 && !precededByParticle) ||
                    (nextPos < totalLen && !followedByParticle) ||
                    (len <= 4 && isCommonJpReading)
                if (missingBoundary) {
                    return -5.0
                }
            }
        }

        // Guard against English splits inside a locally readable Japanese run (even when a typo
        // elsewhere in the run breaks whole-run Japanese detection, e.g. "onqjikuraino" -> "rain",
        // or "sent"/"hose" inside a long Japanese sentence ending in a typo).
        if (!hasUppercase && !isProper && sub !in READABLE_EMBEDDED_BRANDS &&
            (prevIdx > 0 || nextPos < totalLen) &&
            isInsideLocalJapaneseRun(fullRun, prevIdx, nextPos)
        ) {
            return -5.0
        }

        if (hasUppercase) {
            score += if (isProper && originalSlice == dictionaries.properNounCanonical[sub]) 6.0 else 4.0
        }

        // Context boundary check: preceded by boundary/particle, followed by end/particle
        if (prevIdx > 0) {
            val prevPrefix = fullRun.substring(0, prevIdx)
            if (PARTICLES.any { prevPrefix.endsWith(it) }) score += 2.0
        }
        if (nextPos == totalLen) {
            score += 1.0
        } else {
            val remaining = fullRun.substring(nextPos)
            if (PARTICLES.any { remaining.startsWith(it) } ||
                (!isPureStrictRomaji && remaining.length >= 2 && dictionaries.japaneseWords.hasPrefix(remaining))
            ) {
                score += 2.2
            } else {
                // Followed by consonant/non-particle -> slightly less likely clean split unless itself is English
                score -= 0.5
            }
        }

        return score
    }

    private fun detectUtilityFunctionSpan(
        input: String,
        start: Int,
        overrides: Map<IntRange, SegmentKind>
    ): Int {
        if (start > 0 && (isAsciiAlpha(input[start - 1]) || input[start - 1].isDigit())) return -1
        var p = start
        while (p < input.length && isAsciiAlpha(input[p])) p++
        if (p == start || p >= input.length || input[p] != '(') return -1
        val name = input.substring(start, p).lowercase()
        val close = input.indexOf(')', p + 1)
        if (close < 0) return -1
        for (pos in start..close) {
            if (overrides.keys.any { it.first == pos }) return -1
        }
        val args = input.substring(p + 1, close)
        if ('\n' in args || '\r' in args) return -1
        return if (UtilityConverter.isUtilityFunctionCall(name, args)) close + 1 else -1
    }

    private fun detectMathFunctionEnd(
        input: String,
        start: Int,
        overrides: Map<IntRange, SegmentKind>
    ): Int {
        if (dictionaries.mathFunctionWords.isEmpty()) return -1
        if (start > 0 && (isAsciiAlpha(input[start - 1]) || input[start - 1].isDigit())) return -1
        if (!isAsciiAlpha(input[start])) return -1
        var p = start + 1
        while (p < input.length && isAsciiAlpha(input[p])) p++
        if (p >= input.length || input[p] != '(') return -1
        val name = input.substring(start, p).lowercase()
        if (name !in dictionaries.mathFunctionWords) return -1
        for (pos in (start + 1) until p) {
            if (overrides.keys.any { it.first == pos }) return -1
        }
        return p
    }

    /**
     * Precomputes mixed-case proper noun spans (e.g. iPhone, GitHub, macOS) in [fullOriginalRun]
     * in O(N) when no uppercase/lowercase mix exists and bounded O(N * 32) otherwise.
     */
    private fun findMixedCaseProperNounSpans(fullOriginalRun: String, fullLower: String): List<IntRange> {
        val len = fullOriginalRun.length
        if (len < 3) return emptyList()
        var hasUpper = false
        var hasLower = false
        for (idx in 0 until len) {
            val ch = fullOriginalRun[idx]
            if (ch.isUpperCase()) hasUpper = true
            else if (ch.isLowerCase()) hasLower = true
            if (hasUpper && hasLower) break
        }
        if (!hasUpper || !hasLower) return emptyList()

        val spans = ArrayList<IntRange>(4)
        for (mStart in 0 until len) {
            if (!fullOriginalRun[mStart].isLetter()) continue
            val maxEnd = minOf(len, mStart + 32)
            for (mEnd in (mStart + 2)..maxEnd) {
                val origSlice = fullOriginalRun.substring(mStart, mEnd)
                var sliceInternalUpper = false
                var sliceLower = false
                for (k in origSlice.indices) {
                    val c = origSlice[k]
                    if (k > 0 && c.isUpperCase()) sliceInternalUpper = true
                    if (c.isLowerCase()) sliceLower = true
                    if (sliceInternalUpper && sliceLower) break
                }
                if (!sliceInternalUpper || !sliceLower) continue
                val canon = dictionaries.properNounCanonical[fullLower.substring(mStart, mEnd)] ?: continue
                if (canon == origSlice) {
                    spans.add(mStart until mEnd)
                }
            }
        }
        return spans
    }

    private fun cutsMixedCaseSpan(spans: List<IntRange>, start: Int, end: Int): Boolean {
        if (spans.isEmpty()) return false
        for (span in spans) {
            val mStart = span.first
            val mEnd = span.last + 1
            if (mStart == start && mEnd == end) continue
            val cutsStart = start > mStart && start < mEnd
            val cutsEnd = end > mStart && end < mEnd
            if (cutsStart || cutsEnd) return true
        }
        return false
    }

    private fun isInsideLocalJapaneseRun(fullRun: String, prevIdx: Int, nextPos: Int): Boolean {
        fun isJpLetterAt(k: Int): Boolean {
            val c = fullRun[k]
            if (c !in 'a'..'z') return false
            if (c == 'l' || c == 'q' || c == 'x' || c == 'v') return false
            if (c == 'c' && fullRun.getOrNull(k + 1) != 'h') return false
            return true
        }
        for (k in prevIdx until nextPos) {
            if (!isJpLetterAt(k)) return false
        }
        var lo = prevIdx
        while (lo > 0 && isJpLetterAt(lo - 1)) lo--
        var hi = nextPos
        while (hi < fullRun.length && isJpLetterAt(hi)) hi++

        while (lo < prevIdx || hi > nextPos) {
            val slice = fullRun.substring(lo, hi)
            val bad = typoEngine.firstUnreadableOffset(slice, final = (hi == fullRun.length))
            if (bad < 0) break
            val absBad = lo + bad
            if (absBad < prevIdx) {
                lo = absBad + 1
            } else if (absBad >= nextPos) {
                hi = absBad
            } else {
                return false
            }
        }
        if (hi - lo <= nextPos - prevIdx) return false
        val slice = fullRun.substring(lo, hi)
        if (!isJapaneseFirstRun(slice, slice, endedByDelimiter = (hi == fullRun.length), touchesLongVowel = false)) {
            return false
        }
        val precededByParticle = prevIdx == lo || PARTICLES.any { fullRun.substring(lo, prevIdx).endsWith(it) }
        val followedByParticle = nextPos == hi || CASE_PARTICLES.any { fullRun.startsWith(it, nextPos) }
        val subLast = fullRun[nextPos - 1]
        val splitsSyllable = nextPos < hi &&
            subLast !in charArrayOf('a', 'i', 'u', 'e', 'o', 'n') &&
            fullRun[nextPos] in charArrayOf('a', 'i', 'u', 'e', 'o', 'y')
        return splitsSyllable || !precededByParticle || !followedByParticle
    }

    private fun detectModelNumberSpan(
        input: String,
        start: Int,
        overrides: Map<IntRange, SegmentKind> = emptyMap(),
        requireExplicitPrefix: Boolean = false
    ): Int {
        fun hasOverrideAt(pos: Int): Boolean = overrides.keys.any { it.first == pos }
        if (start >= input.length) return -1
        val first = input[start]

        if (isAsciiAlpha(first)) {
            var alphaEnd = start
            while (alphaEnd < input.length && isAsciiAlpha(input[alphaEnd]) && !hasOverrideAt(alphaEnd)) {
                alphaEnd++
            }
            if (alphaEnd >= input.length) return -1
            var idx = alphaEnd
            if ((input[idx] == '-' || input[idx] == '_') && idx + 1 < input.length &&
                input[idx + 1].isDigit() && !hasOverrideAt(idx) && !hasOverrideAt(idx + 1)
            ) {
                idx++
            }
            if (idx >= input.length || !input[idx].isDigit() || hasOverrideAt(idx)) return -1

            val prefix = input.substring(start, alphaEnd)
            val prefixLower = prefix.lowercase()
            val hasUpper = prefix.any { it.isUpperCase() }
            if (requireExplicitPrefix && !hasUpper && !(prefix.length >= 2 && prefixLower in TECH_MODEL_PREFIXES)) {
                return -1
            }
            if (!hasUpper && prefix.length >= 2 && prefixLower !in TECH_MODEL_PREFIXES) {
                val a = RomajiDetector.analyze(prefixLower, strictForDetection = true)
                if ((a.isStrictValid && a.pendingTail.isEmpty()) ||
                    dictionaries.englishAllWords.contains(prefixLower) ||
                    dictionaries.properNounCanonical.containsKey(prefixLower)
                ) {
                    return -1
                }
            }

            while (idx < input.length && !hasOverrideAt(idx)) {
                val c = input[idx]
                if (c.isDigit()) {
                    idx++
                } else if ((c == '-' || c == '_' || c == '.') && idx + 1 < input.length && !hasOverrideAt(idx + 1) &&
                    (input[idx + 1].isDigit() || (c != '.' && isAsciiAlpha(input[idx + 1])))
                ) {
                    if (c != '.' && isAsciiAlpha(input[idx + 1])) {
                        var aEnd = idx + 1
                        while (aEnd < input.length && isAsciiAlpha(input[aEnd]) && !hasOverrideAt(aEnd)) aEnd++
                        val rem = input.substring(idx + 1, aEnd).lowercase()
                        if (PARTICLES.any { rem.startsWith(it) } || rem.startsWith("de") || rem.startsWith("kara")) {
                            break
                        }
                    }
                    idx++
                } else if (isAsciiAlpha(c)) {
                    var aEnd = idx
                    while (aEnd < input.length && isAsciiAlpha(input[aEnd]) && !hasOverrideAt(aEnd)) aEnd++
                    val tail = input.substring(idx, aEnd)
                    val tailLower = tail.lowercase()
                    if (PARTICLES.any { tailLower.startsWith(it) } || tailLower.startsWith("de") || tailLower.startsWith("kara")) {
                        break
                    }
                    if (tail.any { it.isUpperCase() }) {
                        var p = idx
                        var seenUp = false
                        while (p < aEnd) {
                            if (input[p].isUpperCase()) {
                                seenUp = true
                            } else if (seenUp) {
                                val rem = input.substring(p, aEnd).lowercase()
                                if (PARTICLES.any { rem.startsWith(it) } || rem.startsWith("de") || rem.startsWith("kara")) {
                                    break
                                }
                            }
                            p++
                        }
                        idx = p
                        if (idx < aEnd) break
                    } else if (tailLower in NUMERIC_UNIT_SUFFIXES) {
                        idx = aEnd
                    } else {
                        val unitMatch = NUMERIC_UNIT_SUFFIXES.filter { it.length >= 2 && tailLower.startsWith(it) }
                            .sortedByDescending { it.length }
                            .firstOrNull { u ->
                                val rem = tailLower.substring(u.length)
                                PARTICLES.any { rem.startsWith(it) } || rem.startsWith("de") || rem.startsWith("kara")
                            }
                        if (unitMatch != null) {
                            idx += unitMatch.length
                            break
                        }
                        if (aEnd < input.length && input[aEnd].isDigit() && !hasOverrideAt(aEnd)) {
                            idx = aEnd
                        } else {
                            val ta = RomajiDetector.analyze(tailLower, strictForDetection = true)
                            if (ta.isStrictValid && (ta.pendingTail.isEmpty() || ta.pendingTail == "n")) {
                                break
                            }
                            idx = aEnd
                        }
                    }
                } else {
                    break
                }
            }
            return idx
        }

        if (first.isDigit()) {
            var numEnd = start
            while (numEnd < input.length && !hasOverrideAt(numEnd)) {
                val c = input[numEnd]
                if (c.isDigit()) {
                    numEnd++
                } else if (c == '.' && numEnd + 1 < input.length && input[numEnd + 1].isDigit() && !hasOverrideAt(numEnd + 1)) {
                    numEnd++
                } else {
                    break
                }
            }
            if (numEnd >= input.length || !isAsciiAlpha(input[numEnd]) || hasOverrideAt(numEnd)) return -1

            var alphaEnd = numEnd
            while (alphaEnd < input.length && isAsciiAlpha(input[alphaEnd]) && !hasOverrideAt(alphaEnd)) {
                alphaEnd++
            }
            val tail = input.substring(numEnd, alphaEnd)
            val tailLower = tail.lowercase()

            if (tail.any { it.isUpperCase() }) {
                var p = numEnd
                var seenUp = false
                while (p < alphaEnd) {
                    if (input[p].isUpperCase()) {
                        seenUp = true
                    } else if (seenUp) {
                        val rem = input.substring(p, alphaEnd).lowercase()
                        if (PARTICLES.any { rem.startsWith(it) } || rem.startsWith("de") || rem.startsWith("kara")) {
                            break
                        }
                    }
                    p++
                }
                if (p > numEnd && seenUp) return p
            }
            if (tailLower in NUMERIC_UNIT_SUFFIXES) {
                return alphaEnd
            }
            val unitPrefix = NUMERIC_UNIT_SUFFIXES.filter { it.length >= 2 && tailLower.startsWith(it) }
                .sortedByDescending { it.length }
                .firstOrNull { u ->
                    val rem = tailLower.substring(u.length)
                    PARTICLES.any { rem.startsWith(it) } || rem.startsWith("de") || rem.startsWith("kara")
                }
            if (unitPrefix != null) {
                return numEnd + unitPrefix.length
            }
            if (alphaEnd < input.length && input[alphaEnd].isDigit() && !hasOverrideAt(alphaEnd)) {
                var idx = alphaEnd
                while (idx < input.length && !hasOverrideAt(idx) &&
                    (input[idx].isDigit() || isAsciiAlpha(input[idx]) ||
                        ((input[idx] == '-' || input[idx] == '_') && idx + 1 < input.length &&
                            (input[idx + 1].isDigit() || isAsciiAlpha(input[idx + 1]))))
                ) {
                    idx++
                }
                return idx
            }
            return -1
        }

        return -1
    }

    private fun detectDomainOrSymbolBrandSpan(
        input: String,
        start: Int,
        overrides: Map<IntRange, SegmentKind>
    ): Pair<SegmentKind, Int>? {
        fun hasOverrideIn(from: Int, toExclusive: Int): Boolean =
            overrides.keys.any { it.first < toExclusive && it.last >= from }

        val first = input[start]
        if (!isAsciiAlpha(first) && !first.isDigit()) return null

        // 1. Short ampersand pairs like "H&M", "h&m", "R&D", "Q&A"
        if (isAsciiAlpha(first) && (start == 0 || !isAsciiAlpha(input[start - 1]))) {
            var leftEnd = start + 1
            while (leftEnd < input.length && isAsciiAlpha(input[leftEnd]) && leftEnd - start < 2) leftEnd++
            if (leftEnd - start in 1..2 && leftEnd < input.length && input[leftEnd] == '&') {
                val rightStart = leftEnd + 1
                var rightEnd = rightStart
                while (rightEnd < input.length && isAsciiAlpha(input[rightEnd]) && rightEnd - rightStart < 2) rightEnd++
                if (rightEnd - rightStart in 1..2 &&
                    (rightEnd == input.length || !isAsciiAlpha(input[rightEnd])) &&
                    !hasOverrideIn(start, rightEnd)
                ) {
                    return SegmentKind.ENGLISH to rightEnd
                }
            }
        }

        // 2. Domain names / URL paths without http:// prefix (e.g. "x.com/", "github.io", "example.co.jp")
        if (start > 0 && (isAsciiAlpha(input[start - 1]) || input[start - 1].isDigit() || input[start - 1] == '.')) {
            return null
        }
        var labelEnd = start
        while (labelEnd < input.length && (isAsciiAlpha(input[labelEnd]) || input[labelEnd].isDigit() || input[labelEnd] == '-')) {
            labelEnd++
        }
        if (labelEnd == start || labelEnd >= input.length || input[labelEnd] != '.') return null
        if (input.substring(start, labelEnd).all { it.isDigit() }) {
            // Pure numbers like "192.168..." or "1.6" are handled by numeric literal branch, unless followed by a TLD
            val dotCheck = labelEnd + 1
            if (dotCheck >= input.length || input[dotCheck].isDigit()) return null
        }
        var cur = labelEnd
        var lastTldEnd = -1
        while (cur < input.length && input[cur] == '.') {
            val segStart = cur + 1
            var segEnd = segStart
            while (segEnd < input.length && (isAsciiAlpha(input[segEnd]) || input[segEnd].isDigit() || input[segEnd] == '-')) {
                segEnd++
            }
            if (segEnd == segStart) break
            val segText = input.substring(segStart, segEnd).lowercase()
            if (segText in KNOWN_TLDS) {
                lastTldEnd = segEnd
            }
            cur = segEnd
        }
        if (lastTldEnd > 0) {
            var finalEnd = lastTldEnd
            if (finalEnd < input.length && input[finalEnd] == '/') {
                while (finalEnd < input.length && !input[finalEnd].isWhitespace() &&
                    input[finalEnd] !in charArrayOf('。', '、', '！', '？')
                ) {
                    finalEnd++
                }
            } else if (finalEnd < input.length && isAsciiAlpha(input[finalEnd])) {
                return null
            }
            if (!hasOverrideIn(start, finalEnd)) {
                return SegmentKind.LITERAL to finalEnd
            }
        }
        return null
    }

    private fun isJapaneseFirstRun(
        run: String,
        lowerRun: String,
        endedByDelimiter: Boolean,
        touchesLongVowel: Boolean
    ): Boolean {
        if (run.any { it.isUpperCase() }) return false
        // q/v and a bare 'c' are rare in everyday romaji; l/x are only valid when consumed by explicit small-kana prefixes (ltu, xtu, lya, ...)
        if (lowerRun.any { it == 'q' || it == 'v' }) return false
        for (k in lowerRun.indices) {
            if (lowerRun[k] == 'c' && lowerRun.getOrNull(k + 1) != 'h') return false
        }
        val hasSmallLx = lowerRun.any { it == 'l' || it == 'x' }
        val strictCheck = if (hasSmallLx) {
            RomajiDetector.analyze(lowerRun, strictForDetection = true)
        } else {
            null
        }
        if (strictCheck != null) {
            if (!strictCheck.isStrictValid || strictCheck.pendingTail.length > 2) return false
            if (dictionaries.englishAllWords.contains(lowerRun)) return false
        }
        if (typoEngine.firstUnreadableOffset(lowerRun, final = endedByDelimiter) >= 0) return false
        val analysis = strictCheck ?: RomajiDetector.analyze(lowerRun, strictForDetection = false)
        // Rare youon spellings (gwo, kwa, twe, ...) usually mean an English word was read as romaji
        // ("meeting" -> め・え・ち・ん・ぐぉ...).
        if (analysis.chunks.any { c -> c.rawRomaji.length >= 3 && c.rawRomaji[1] == 'w' && c.rawRomaji[0] != 'w' }) return false
        // A trailing consonant still being typed ("jouhourir", "...ron") does not make the run English.
        if (analysis.pendingTail.length > 2) return false
        val kana = analysis.hiragana
        if (analysis.pendingTail.isNotEmpty() && analysis.pendingTail != "n" && kana.length < 3) return false
        if (kana.any { it in 'a'..'z' }) return false
        if (hasSmallLx && analysis.chunks.any { it.rawRomaji in RomajiDetector.SMALL_SOKUON_KEYS } && kana.length >= 2) {
            return true
        }
        if (touchesLongVowel && kana.length >= 2) return true
        return kana.length >= 5 || typoEngine.isKnownReading(kana)
    }

    /**
     * Recognizes hyphenated English words and proper nouns (e.g. "co-op", "e-mail", "t-shirt",
     * "wi-fi", "TP-Link", "dry-run") before single-hyphen splitting turns a short prefix into kana.
     */
    private fun detectHyphenatedEnglishSpan(
        input: String,
        start: Int,
        overrides: Map<IntRange, SegmentKind>
    ): ScoredSegment? {
        if (start > 0 && isAsciiAlpha(input[start - 1])) return null
        val parts = ArrayList<IntRange>(4)
        var p = start
        while (p < input.length && isAsciiAlpha(input[p])) {
            val partStart = p
            while (p < input.length && isAsciiAlpha(input[p])) {
                if (p > start && overrides.keys.any { it.first == p }) break
                p++
            }
            if (p > partStart) {
                parts.add(partStart until p)
            }
            if (p < input.length && input[p] == '-' && p + 1 < input.length && isAsciiAlpha(input[p + 1]) &&
                !overrides.keys.any { it.first == p || it.first == p + 1 }
            ) {
                p++
            } else {
                break
            }
        }
        if (parts.size < 2) return null

        val fullEnd = parts.last().last + 1
        val fullRaw = input.substring(start, fullEnd)
        val fullLower = fullRaw.lowercase()
        dictionaries.properNounCanonical[fullLower]?.let { canon ->
            return ScoredSegment(SegmentKind.ENGLISH, fullRaw, start, fullEnd, canonicalEnglish = canon)
        }

        fun isNonRomajiPart(lp: String): Boolean {
            val a = RomajiDetector.analyze(lp, strictForDetection = true)
            val hasNonChC = lp.length >= 3 && lp.indices.any { lp[it] == 'c' && lp.getOrNull(it + 1) != 'h' }
            return !a.isStrictValid || (a.pendingTail.isNotEmpty() && a.pendingTail != "n") || hasNonChC
        }

        val lowerParts = parts.map { input.substring(it.first, it.last + 1).lowercase() }
        val joinedLower = lowerParts.joinToString("")
        if (lowerParts.any { isNonRomajiPart(it) } &&
            dictionaries.englishAllWords.contains(joinedLower) &&
            !dictionaries.japaneseWords.contains(joinedLower)
        ) {
            return ScoredSegment(SegmentKind.ENGLISH, fullRaw, start, fullEnd)
        }

        // Handle trailing Japanese particle attached to a hyphenated English word (e.g. "wi-fide", "e-mailwo")
        val lastRange = parts.last()
        val lastLower = lowerParts.last()
        val prefixWithHyphen = input.substring(start, lastRange.first).lowercase()
        val prefixJoined = lowerParts.dropLast(1).joinToString("")
        val prefixHasNonRomaji = lowerParts.dropLast(1).any { isNonRomajiPart(it) }
        for (particle in PARTICLES) {
            if (lastLower.length > particle.length && lastLower.endsWith(particle)) {
                val stemLower = lastLower.dropLast(particle.length)
                val stemEnd = lastRange.last + 1 - particle.length
                val candCanonKey = prefixWithHyphen + stemLower
                dictionaries.properNounCanonical[candCanonKey]?.let { canon ->
                    return ScoredSegment(
                        SegmentKind.ENGLISH,
                        input.substring(start, stemEnd),
                        start,
                        stemEnd,
                        canonicalEnglish = canon
                    )
                }
                val candJoined = prefixJoined + stemLower
                if ((prefixHasNonRomaji || isNonRomajiPart(stemLower)) &&
                    dictionaries.englishAllWords.contains(candJoined) &&
                    !dictionaries.japaneseWords.contains(candJoined)
                ) {
                    return ScoredSegment(
                        SegmentKind.ENGLISH,
                        input.substring(start, stemEnd),
                        start,
                        stemEnd
                    )
                }
            }
        }

        if (lowerParts.any { isNonRomajiPart(it) }) {
            val allPartsKnown = lowerParts.all { lp ->
                dictionaries.englishAllWords.contains(lp) ||
                    lp in dictionaries.englishBoundPrefixes ||
                    (lp.length == 1 && lp[0] in charArrayOf('e', 't', 'x', 'u', 'v', 'c', 'a', 'i'))
            }
            val jpSuffixGuard = parts.size == 2 && lowerParts[1] in HYPHEN_JP_SUFFIX_GUARD
            if (allPartsKnown && !jpSuffixGuard) {
                return ScoredSegment(SegmentKind.ENGLISH, fullRaw, start, fullEnd)
            }
        }

        return null
    }

    /**
     * Returns true when a 2-hyphen "--" at [dashStart, dashEnd) introduces a CLI flag (e.g. "--help", "--flag").
     */
    private fun isCliFlagDashPrefix(
        input: String,
        dashStart: Int,
        dashEnd: Int,
        overrides: Map<IntRange, SegmentKind>
    ): Boolean {
        if (dashEnd - dashStart != 2) return false
        if (dashStart > 0) {
            val prev = input[dashStart - 1]
            val validBoundary = prev.isWhitespace() ||
                prev in charArrayOf('(', '[', '{', '"', '\'', '`', '=', ':', ',', ';', '「', '『', '（', '【')
            if (!validBoundary) return false
        }
        if (dashEnd >= input.length || !isAsciiAlpha(input[dashEnd])) return false
        if (overrides.entries.any { it.key.first == dashEnd && it.value == SegmentKind.JAPANESE }) return false
        if (overrides.entries.any { it.key.first == dashEnd && it.value == SegmentKind.ENGLISH }) return true
        if (detectModelNumberSpan(input, dashEnd, overrides) > dashEnd) return true
        if (detectHyphenatedEnglishSpan(input, dashEnd, overrides) != null) return true

        var alphaEnd = dashEnd
        while (alphaEnd < input.length && isAsciiAlpha(input[alphaEnd])) {
            if (overrides.keys.any { it.first == alphaEnd }) break
            alphaEnd++
        }
        val alphaRun = input.substring(dashEnd, alphaEnd)
        val followedByDelimiter = alphaEnd >= input.length ||
            input[alphaEnd].isWhitespace() ||
            input[alphaEnd] in "。、.,!?！？" ||
            !input[alphaEnd].isLetterOrDigit()
        val segs = segmentAlphaRun(
            run = alphaRun,
            baseOffset = dashEnd,
            endedByDelimiter = followedByDelimiter,
            touchesLongVowel = false,
            precededByDigit = false
        )
        return segs.firstOrNull()?.kind == SegmentKind.ENGLISH
    }

    companion object {
        /** Brand words that are also readable romaji; still allowed as English inside a readable run. */
        private val READABLE_EMBEDDED_BRANDS = setOf(
            "youtube", "wifi", "amazon", "notion", "gemini", "java", "ubuntu", "office",
            "yahoo", "google", "claude", "twitter", "github", "wordle", "vscode", "codex"
        )
        private val SHORT_CLI_COMMANDS = setOf("ls", "cd", "cp", "mv", "rm", "ln", "wc", "df", "ps", "tr")
        private val KNOWN_TLDS = setOf(
            "com", "jp", "net", "org", "io", "dev", "app", "ai", "me", "co", "uk", "au",
            "edu", "gov", "info", "biz", "xyz", "tv", "cc", "us", "ca", "de", "fr",
            "html", "pdf", "json"
        )
        private val PARTICLES = listOf("kara", "made", "ha", "ga", "wo", "ni", "de", "to", "no", "mo", "wa", "he", "ya")
        private val HYPHEN_JP_SUFFIX_GUARD = setOf(
            "san", "kun", "chan", "sama", "kara", "made", "ha", "ga", "wo", "ni", "de", "to", "no", "mo", "wa", "he", "ya"
        )
        private val CASE_PARTICLES = listOf("kara", "made", "ha", "ga", "wo", "ni", "de", "mo")
        private val COMMON_COLLIDING_KANA = setOf("での", "みろ", "ので", "しり", "すいか", "かれん", "まや", "かめん", "かれ", "くれ", "とり", "もり")
        private val TECH_MODEL_PREFIXES = setOf(
            "v", "p", "q", "x", "h", "usb", "ps", "mp", "utf", "gpt", "api", "http", "ipv",
            "sha", "md", "iso", "arm", "win", "ios", "macos", "qwen", "llama", "cuda", "avx",
            "ddr", "ssd", "hdd", "pcie", "hdmi", "wifi", "cat", "px", "dp", "sp",
            "m", "a", "b", "c", "s", "r", "e", "f", "g", "i", "k", "l", "n", "t", "u", "w", "z"
        )
        private val NUMERIC_UNIT_SUFFIXES = setOf(
            "st", "nd", "rd", "th", "gb", "mb", "kb", "tb", "pb", "hz", "khz", "mhz", "ghz",
            "px", "dp", "sp", "cm", "mm", "km", "kg", "mg", "ml", "ms", "us", "ns", "fps",
            "rpm", "bps", "kbps", "mbps", "gbps", "bit", "ch", "mah", "kwh", "mw", "kw", "db",
            "pt", "em", "rem", "vw", "vh", "d", "k", "g", "m", "s", "h", "v", "w", "a", "l", "x"
        )

        private fun isStrictJapaneseRomaji(analysis: RomajiAnalysis): Boolean {
            return analysis.isStrictValid && (analysis.pendingTail.isEmpty() || analysis.pendingTail == "n")
        }

        private val SHORT_AMBIGUOUS_STOPWORDS = setOf(
            "a", "an", "as", "at", "be", "by", "do", "go", "ha", "he", "hi", "in", "is", "it",
            "ma", "me", "mo", "my", "na", "ne", "no", "oh", "ok", "on", "or", "pa", "so", "to",
            "up", "us", "we", "yo", "ya", "are", "ate", "ban", "bar", "bin", "bit", "bun", "bus",
            "can", "dan", "den", "die", "don", "era", "fan", "fun", "gen", "gin", "gun", "han",
            "hat", "hen", "her", "hit", "hon", "hot", "inn", "ion", "ire", "its", "kin", "man",
            "mar", "mat", "men", "met", "min", "mom", "mon", "nan", "net", "nin", "non", "not",
            "now", "nun", "oat", "one", "ore", "our", "out", "pan", "pen", "per", "pin", "pun",
            "ran", "rat", "red", "ren", "rim", "rot", "run", "san", "sat", "see", "sen", "set",
            "she", "sin", "sir", "sit", "son", "sue", "sum", "sun", "tan", "ten", "the", "tie",
            "tin", "toe", "ton", "too", "top", "tor", "tot", "two", "use", "wan", "war", "was",
            "way", "wee", "who", "win", "wit", "won", "woo", "zen"
        )

        private fun isAsciiAlpha(c: Char): Boolean = (c in 'a'..'z') || (c in 'A'..'Z')

        private fun isJapaneseScript(c: Char): Boolean {
            return c in '\u3041'..'\u309F' || // Hiragana
                c in '\u30A1'..'\u30FF' ||    // Katakana
                c in '\u4E00'..'\u9FFF'       // Common Kanji
        }
    }
}
