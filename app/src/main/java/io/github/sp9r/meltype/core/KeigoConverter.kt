package io.github.sp9r.meltype.core

data class KeigoInputClause(
    val reading: String,
    val text: String,
    val isEnglish: Boolean
)

data class KeigoRewrite(
    val start: Int,
    val count: Int,
    val candidates: List<String>
)

/**
 * Real-time keigo (honorific / humble / polite business Japanese) converter driven by dictionaries/keigo.txt.
 * Ports upstream Meltype's KeigoRule.cs rules: multi-clause idioms, subject-aware respectful/humble
 * selection, te-auxiliary verbs, mid-clause connectors, questions, and in-text lexical replacements.
 */
class KeigoConverter(rawText: String?) {

    private data class SuffixRule(val suffix: String, val replacement: String)
    private data class ReadingPrefixRule(val readingPrefix: String, val keigoPrefix: String, val allowsParticle: Boolean)
    private data class InTextRule(val from: String, val to: String, val requireEndBoundary: Boolean)
    private data class SuruOrGodanRule(val suffix: String, val suruReplacement: String, val godanSaReplacement: String?)
    private data class PoliteFollowerRule(val readings: Set<String>, val nextReadings: List<String>, val nextTexts: List<String>)

    private enum class SubjectRole { UNKNOWN, OTHER, SELF }

    private class Span(
        val start: Int,
        val count: Int,
        val reading: String,
        val original: String,
        val isEnglish: Boolean
    ) {
        val forms = ArrayList<String>()
        var text: String
            get() = if (forms.isNotEmpty()) forms[0] else original
            set(value) {
                forms.add(0, value)
            }
    }

    private val alreadyKeigoEndings: List<String>
    private val alreadyPoliteEndings: List<String>
    private val readingWords: Map<String, String>
    private val respectfulReadingMap: Map<String, String>
    private val respectfulTextSuffixBuckets: Map<Char, List<SuffixRule>>
    private val otherSubjectTokens: List<String>
    private val selfSubjectTokens: List<String>
    private val questionReadingMap: Map<String, String>
    private val questionSuffixBuckets: Map<Char, List<SuffixRule>>
    private val tailReadingMap: Map<String, String>
    private val midClauseSuffixBuckets: Map<Char, List<SuffixRule>>
    private val respectfulMidClauseSuffixBuckets: Map<Char, List<SuffixRule>>
    private val tekureteVerbs: List<SuffixRule>
    private val gratitudeFollowingReadings: List<String>
    private val inTextReplacements: List<InTextRule>
    private val particles: List<String>
    private val readingPrefixBuckets: Map<Char, List<ReadingPrefixRule>>
    private val tailTextSuffixBuckets: Map<Char, List<SuffixRule>>
    private val suruOrGodanSuffixes: List<SuruOrGodanRule>
    private val politeAdjectiveEndings: List<String>
    private val nonRequestTeEndings: List<String>

    val isLoaded: Boolean

    init {
        val alreadyKeigo = ArrayList<String>()
        val alreadyPolite = ArrayList<String>()
        val rWords = HashMap<String, String>()
        val respReadings = HashMap<String, String>()
        val respSuffixes = ArrayList<SuffixRule>()
        val otherMarkers = ArrayList<String>()
        val selfMarkers = ArrayList<String>()
        val qReadings = HashMap<String, String>()
        val qSuffixes = ArrayList<SuffixRule>()
        val tReadings = HashMap<String, String>()
        val midSuffixes = ArrayList<SuffixRule>()
        val respMidSuffixes = ArrayList<SuffixRule>()
        val tekurete = ArrayList<SuffixRule>()
        val gratitude = ArrayList<String>()
        val inText = ArrayList<InTextRule>()
        val partList = ArrayList<String>()
        val rPrefixes = ArrayList<ReadingPrefixRule>()
        val tailSuffixes = ArrayList<SuffixRule>()
        val suruGodan = ArrayList<SuruOrGodanRule>()
        val politeAdjs = ArrayList<String>()
        val nonReqTe = ArrayList<String>()

        var section = ""
        if (!rawText.isNullOrEmpty()) {
            for (raw in rawText.split('\n')) {
                val line = raw.trimEnd('\r')
                val trimmed = line.trim()
                if (trimmed.isEmpty()) continue
                if (trimmed.startsWith('#')) {
                    val afterHash = trimmed.substring(1).trimStart()
                    if (afterHash.startsWith('[') && afterHash.endsWith(']')) {
                        section = afterHash.substring(1, afterHash.length - 1)
                    }
                    continue
                }
                val f = line.split('\t')
                when (section) {
                    "already_keigo" -> if (f.isNotEmpty()) alreadyKeigo.add(f[0])
                    "already_polite" -> if (f.isNotEmpty()) alreadyPolite.add(f[0])
                    "particles" -> if (f.isNotEmpty()) partList.add(f[0])
                    "other_subjects" -> if (f.isNotEmpty()) otherMarkers.add(f[0])
                    "self_subjects" -> if (f.isNotEmpty()) selfMarkers.add(f[0])
                    "gratitude_following" -> if (f.isNotEmpty()) gratitude.add(f[0])
                    "polite_adjectives" -> if (f.isNotEmpty()) politeAdjs.add(f[0])
                    "non_request_te" -> if (f.isNotEmpty()) nonReqTe.add(f[0])
                    "reading_words" -> if (f.size >= 2) rWords[f[0]] = f[1]
                    "respectful_readings" -> if (f.size >= 2) respReadings[f[0]] = f[1]
                    "respectful_suffixes" -> if (f.size >= 2) respSuffixes.add(SuffixRule(f[0], f[1]))
                    "question_readings" -> if (f.size >= 2) qReadings[f[0]] = f[1]
                    "question_suffixes" -> if (f.size >= 2) qSuffixes.add(SuffixRule(f[0], f[1]))
                    "tail_readings" -> if (f.size >= 2) tReadings[f[0]] = f[1]
                    "mid_clause_suffixes" -> if (f.size >= 2) midSuffixes.add(SuffixRule(f[0], f[1]))
                    "respectful_mid_clause_suffixes" -> if (f.size >= 2) respMidSuffixes.add(SuffixRule(f[0], f[1]))
                    "tekurete_verbs" -> if (f.size >= 2) tekurete.add(SuffixRule(f[0], f[1]))
                    "tail_text_suffixes" -> if (f.size >= 2) tailSuffixes.add(SuffixRule(f[0], f[1]))
                    "reading_prefixes" -> if (f.size >= 3) rPrefixes.add(ReadingPrefixRule(f[0], f[1], f[2] == "1"))
                    "in_text_replacements" -> if (f.size >= 3) inText.add(InTextRule(f[0], f[1], f[2] == "1"))
                    "suru_or_godan_suffixes" -> if (f.size >= 2) {
                        suruGodan.add(SuruOrGodanRule(f[0], f[1], if (f.size > 2) f[2] else null))
                    }
                }
            }
        }

        alreadyKeigoEndings = alreadyKeigo
        alreadyPoliteEndings = alreadyKeigo + alreadyPolite
        readingWords = rWords
        respectfulReadingMap = respReadings
        respectfulTextSuffixBuckets = buildSuffixBuckets(respSuffixes)
        otherSubjectTokens = buildSubjectTokens(otherMarkers)
        selfSubjectTokens = buildSubjectTokens(selfMarkers)
        questionReadingMap = qReadings
        questionSuffixBuckets = buildSuffixBuckets(qSuffixes)
        tailReadingMap = tReadings
        midClauseSuffixBuckets = buildSuffixBuckets(midSuffixes)
        respectfulMidClauseSuffixBuckets = buildSuffixBuckets(respMidSuffixes)
        tekureteVerbs = tekurete
        gratitudeFollowingReadings = gratitude
        inTextReplacements = inText
        particles = partList
        readingPrefixBuckets = rPrefixes.filter { it.readingPrefix.isNotEmpty() }.groupBy { it.readingPrefix[0] }
        tailTextSuffixBuckets = buildSuffixBuckets(tailSuffixes)
        suruOrGodanSuffixes = suruGodan
        politeAdjectiveEndings = buildAdjectiveEndings(politeAdjs)
        nonRequestTeEndings = nonReqTe
        isLoaded = rWords.isNotEmpty() || tReadings.isNotEmpty() || tailSuffixes.isNotEmpty()
    }

    fun propose(clauses: List<KeigoInputClause>, before: String?): List<KeigoRewrite> {
        if (!isLoaded || clauses.isEmpty()) return emptyList()
        val spans = convert(
            clauses.mapIndexed { idx, c -> Span(idx, 1, c.reading, c.text, c.isEnglish) }.toMutableList(),
            before
        )
        return spans.filter { it.count > 1 || it.text != it.original }
            .map { s ->
                val cands = (if (s.forms.isNotEmpty()) s.forms + s.original else listOf(s.original)).distinct()
                KeigoRewrite(s.start, s.count, cands)
            }
    }

    private fun convert(clauses: MutableList<Span>, before: String?): List<Span> {
        val result = mergeMultiClauseIdioms(clauses)
        var lastContentIndex = result.size - 1
        while (lastContentIndex >= 0 && isPunctuationOnly(result[lastContentIndex].text)) {
            lastContentIndex--
        }

        if (result.size == 1 && before.isNullOrEmpty()) {
            convertSingle(result[0])
            return result
        }

        val lastBefore = lastSentenceOf(before)
        val currentSentence = StringBuilder(lastBefore)
        var quoteDepth = updateQuoteDepth(0, lastBefore)

        for (i in result.indices) {
            val clauseText = result[i].text
            val clauseReading = result[i].reading
            currentSentence.append(clauseText)

            val startsInQuote = quoteDepth > 0
            quoteDepth = updateQuoteDepth(quoteDepth, clauseText)

            if (result[i].isEnglish) continue

            if (isPunctuationOnly(clauseText) && isPunctuationOnly(clauseReading)) {
                if (hasSentenceBreak(clauseText) || (hasClauseComma(clauseText) && (i == 0 || !endsWithSubjectToken(result[i - 1].text)))) {
                    currentSentence.setLength(0)
                }
                continue
            }

            if ((startsInQuote && quoteDepth > 0) || isFullyQuoted(clauseText)) continue

            convertInSentence(result, i, lastContentIndex, currentSentence)
        }
        return result
    }

    private fun convertSingle(c: Span) {
        if (isPunctuationOnly(c.text) && isPunctuationOnly(c.reading)) return
        val role = detectSubjectRole(c.text)
        val converted = convertClause(
            reading = c.reading,
            text = c.text,
            isSentenceEnd = true,
            nextIsQuestion = false,
            gratitudeFollows = false,
            subjectRole = role,
            prevReading = "",
            hasNextContent = false
        )
        if (converted != null && converted != c.text) {
            c.text = converted
        }
    }

    private fun convertInSentence(
        result: List<Span>,
        i: Int,
        lastContentIndex: Int,
        currentSentence: StringBuilder
    ) {
        val clauseText = result[i].text
        val clauseReading = result[i].reading
        val hasSentenceBreak = hasSentenceBreak(clauseText) || hasSentenceBreak(clauseReading)
        val nextIsPunct = i + 1 < result.size && isPunctuationOnly(result[i + 1].text)
        val nextIsSentenceBreak = nextIsPunct && hasSentenceBreak(result[i + 1].text)
        val hasNextContent = i < lastContentIndex
        val isSentenceEnd = !hasNextContent || hasSentenceBreak || nextIsSentenceBreak
        val nextIsQuestion = nextIsPunct && isQuestion(result[i + 1].text)

        val prevReading = if (i > 0) result[i - 1].reading else ""
        val nextReading = if (i + 1 < result.size) result[i + 1].reading else ""
        val nextText = if (i + 1 < result.size) result[i + 1].text else ""

        if (!nextIsPunct && isAlreadyFollowedByPolite(clauseReading, nextReading, nextText)) return

        val subjectRole = detectSubjectRole(currentSentence.toString())
        val gratitudeFollows = i + 1 < result.size && isGratitudeFollowing(nextReading, nextText)

        val converted = convertClause(
            reading = clauseReading,
            text = clauseText,
            isSentenceEnd = isSentenceEnd,
            nextIsQuestion = nextIsQuestion,
            gratitudeFollows = gratitudeFollows,
            subjectRole = subjectRole,
            prevReading = prevReading,
            hasNextContent = hasNextContent
        )
        if (converted != null && converted != clauseText) {
            result[i].text = converted
        }

        if (hasSentenceBreak || (hasClauseComma(clauseText) && !endsWithSubjectToken(clauseText))) {
            currentSentence.setLength(0)
        }
    }

    private fun mergeMultiClauseIdioms(clauses: List<Span>): MutableList<Span> {
        val mergedList = clauses.toMutableList()
        var i = 0
        while (i < mergedList.size - 1) {
            val maxSpan = minOf(3, mergedList.size - i)
            for (span in maxSpan downTo 2) {
                if (isPunctuationOnly(mergedList[i + span - 1].reading)) continue
                val reading = mergedList.subList(i, i + span).joinToString("") { it.reading }
                val (core, trail) = splitTrailingPunctuation(reading)
                if (isQuestion(trail)) continue

                val isAtEnd = i + span == mergedList.size ||
                    isPunctuationOnly(mergedList[i + span].text) ||
                    hasSentenceBreak(trail)
                val matched = readingWords[core] ?: if (isAtEnd) tailReadingMap[core] else null
                if (matched == null) continue

                val parts = mergedList.subList(i, i + span).toList()
                val merged = Span(
                    start = parts[0].start,
                    count = parts.sumOf { it.count },
                    reading = reading,
                    original = parts.joinToString("") { it.text },
                    isEnglish = false
                ).apply {
                    text = matched + trail
                }
                repeat(span) { mergedList.removeAt(i) }
                mergedList.add(i, merged)
                break
            }
            i++
        }
        return mergedList
    }

    private fun isGratitudeFollowing(nextReading: String, nextText: String): Boolean {
        if (nextReading.isEmpty()) return false
        if (gratitudeFollowingReadings.any { nextReading.startsWith(it) }) return true
        return nextText.startsWith("感謝") || nextText.startsWith("恐縮")
    }

    private fun endsWithSubjectToken(text: String): Boolean {
        val core = text.trimEnd('、', '，', ',')
        return otherSubjectTokens.any { core.endsWith(it) } || selfSubjectTokens.any { core.endsWith(it) }
    }

    private fun lastSentenceOf(before: String?): String {
        if (before.isNullOrEmpty()) return ""
        val lastBreak = before.lastIndexOfAny(charArrayOf('\r', '\n', '。', '！', '？', '!', '?'))
        val sentence = if (lastBreak >= 0) before.substring(lastBreak + 1) else before
        val lastComma = sentence.lastIndexOfAny(charArrayOf('、', '，', ','))
        if (lastComma >= 0 && !endsWithSubjectToken(sentence.substring(0, lastComma))) {
            return sentence.substring(lastComma + 1)
        }
        return sentence
    }

    private fun detectSubjectRole(text: String): SubjectRole {
        if (text.length < 2) return SubjectRole.UNKNOWN
        val lastOther = lastTokenEnd(text, otherSubjectTokens)
        val lastSelf = lastTokenEnd(text, selfSubjectTokens)
        if (lastOther < 0 && lastSelf < 0) return SubjectRole.UNKNOWN
        return if (lastOther > lastSelf) SubjectRole.OTHER else SubjectRole.SELF
    }

    private fun lastTokenEnd(text: String, tokens: List<String>): Int {
        var best = -1
        for (token in tokens) {
            val idx = text.lastIndexOf(token)
            if (idx >= 0) {
                val end = idx + token.length
                if (end > best) best = end
            }
        }
        return best
    }

    private fun isAlreadyFollowedByPolite(reading: String, nextReading: String, nextText: String): Boolean =
        nextReading.isNotEmpty() && POLITE_FOLLOWERS.any { rule ->
            reading in rule.readings &&
                (rule.nextReadings.any { nextReading.startsWith(it) } || rule.nextTexts.any { nextText.startsWith(it) })
        }

    private fun convertClause(
        reading: String,
        text: String,
        isSentenceEnd: Boolean,
        nextIsQuestion: Boolean,
        gratitudeFollows: Boolean,
        subjectRole: SubjectRole,
        prevReading: String,
        hasNextContent: Boolean
    ): String? {
        val (readingCore, readingPunct) = splitTrailingPunctuation(reading)
        val (textCore, textPunct) = splitTrailingPunctuation(text)
        val punct = textPunct.ifEmpty { readingPunct }
        if (readingCore.isEmpty()) return null

        val prevEndsWithTe = prevReading.endsWith('て') || prevReading.endsWith('で')
        val isQuestion = isQuestion(punct) || nextIsQuestion

        if (isSentenceEnd && prevEndsWithTe) {
            tryConvertTeAuxiliary(readingCore, punct, isQuestion)?.let { return it }
        }
        if (isSentenceEnd && isQuestion) {
            return convertQuestion(readingCore, textCore, punct, subjectRole)
        }
        if (textCore.endsWith("くれて") || readingCore.endsWith("くれて")) {
            tryConvertTekurete(textCore, gratitudeFollows, subjectRole)?.let { return it + punct }
        }
        if (isSentenceEnd && subjectRole == SubjectRole.OTHER && !isAlreadyKeigo(textCore)) {
            val respectful = replaceSuffix(applyInTextReplacements(textCore), respectfulTextSuffixBuckets)
                ?: respectfulReadingMap[readingCore]
            if (respectful != null) return respectful + punct
        }

        readingWords[readingCore]?.let { return it + punct }
        if (isSentenceEnd) {
            val tailWord = tailReadingMap[readingCore]
            if (tailWord != null && !isAmbiguousKanjiTailReading(readingCore, textCore)) {
                return tailWord + punct
            }
        }

        tryConvertWithReadingPrefix(readingCore) { rest -> convertReadingRemainder(rest, isSentenceEnd) }
            ?.let { return it + punct }

        val rewritten = rewriteText(textCore, punct, isSentenceEnd, subjectRole, prevReading, hasNextContent)
        return if (rewritten != textCore) rewritten + punct else null
    }

    private fun rewriteText(
        textCore: String,
        punct: String,
        isSentenceEnd: Boolean,
        subjectRole: SubjectRole,
        prevReading: String,
        hasNextContent: Boolean
    ): String {
        var rewritten = applyInTextReplacements(textCore)
        val hasTrailingComma = punct == "、" || punct == "，" || punct == ","
        if ((!isSentenceEnd || hasTrailingComma) && rewritten.length >= 2) {
            rewritten = applyMidClausePolite(rewritten, subjectRole, prevReading)
        }
        return if (isSentenceEnd && !hasTrailingComma) politeSentenceEnd(rewritten, hasNextContent) else rewritten
    }

    private fun replaceSuffix(
        text: String,
        buckets: Map<Char, List<SuffixRule>>,
        replacesOneCharWord: Boolean = true
    ): String? {
        if (text.isEmpty()) return null
        val bucket = buckets[text.last()] ?: return null
        for (rule in bucket) {
            if (text.endsWith(rule.suffix) &&
                (replacesOneCharWord || text.length > rule.suffix.length || rule.suffix.length >= 2)
            ) {
                return appendWithoutDuplicatePrefix(text.dropLast(rule.suffix.length), rule.replacement)
            }
        }
        return null
    }

    private fun politeSentenceEnd(rewritten: String, hasNextContent: Boolean): String {
        if (rewritten.isNotEmpty() && !isAlreadyKeigo(rewritten)) {
            val replaced = replaceSuffix(rewritten, tailTextSuffixBuckets, replacesOneCharWord = false)
                ?: trySuruOrGodanSa(rewritten)
            if (replaced != null) return replaced
        }
        if (isAlreadyPolite(rewritten)) return rewritten
        if (rewritten.length >= 2 && rewritten.endsWith('だ') && isNominalStem(rewritten[rewritten.length - 2])) {
            return rewritten.dropLast(1) + "です"
        }
        tryPoliteAdjective(rewritten)?.let { return it }
        if (!hasNextContent && isRequestTeForm(rewritten)) return rewritten + "ください"
        return rewritten
    }

    private fun tryConvertTeAuxiliary(readingCore: String, punct: String, isQuestion: Boolean): String? {
        if (isQuestion) {
            return when (readingCore) {
                "ほしい", "くれ", "ちょうだい", "もらえる", "もらえます", "もらえますか", "くれます", "くれますか" -> "いただけますでしょうか$punct"
                "くれない", "くれませんか", "もらえない", "もらえませんか" -> "いただけませんでしょうか$punct"
                "いい", "いいです", "いいですか", "よい", "よいです", "よいですか" -> "よろしいでしょうか$punct"
                "いる", "います", "るの", "いるの" -> "おりますでしょうか$punct"
                "いた", "いました", "たの", "いたの" -> "おりましたでしょうか$punct"
                "みる", "みます" -> "みますでしょうか$punct"
                "みた", "みました" -> "みましたでしょうか$punct"
                "ある", "あります", "あるの" -> "ありますでしょうか$punct"
                "あった", "ありました", "あったの" -> "ありましたでしょうか$punct"
                "おく", "おきます" -> "おきますでしょうか$punct"
                "おいた", "おきました" -> "おきましたでしょうか$punct"
                else -> null
            }
        }
        return when (readingCore) {
            "ほしい", "くれ", "ちょうだい", "もらえる" -> "いただけますでしょうか$punct"
            "くれない", "もらえない" -> "いただけませんでしょうか$punct"
            "いい" -> "よろしいでしょうか$punct"
            "いる", "る", "います" -> "おります$punct"
            "いた", "た", "いました" -> "おりました$punct"
            "いない", "ない", "いません" -> "おりません$punct"
            "いなかった", "なかった", "いませんでした" -> "おりませんでした$punct"
            "もらう", "もらいます" -> "いただきます$punct"
            "もらった", "もらいました" -> "いただきました$punct"
            "くれる", "くれます" -> "くださいます$punct"
            "くれた", "くれました" -> "くださいました$punct"
            "みる", "みます" -> "みます$punct"
            "みた", "みました" -> "みました$punct"
            "みて" -> "みてください$punct"
            "ある", "あります" -> "あります$punct"
            "あった", "ありました" -> "ありました$punct"
            "おく", "おきます" -> "おきます$punct"
            "おいた", "おきました" -> "おきました$punct"
            "いく", "いきます" -> "まいります$punct"
            "いった", "いきました" -> "まいりました$punct"
            "くる", "きます" -> "まいります$punct"
            "きた", "きました" -> "まいりました$punct"
            "しまう", "しまいます" -> "しまいます$punct"
            "しまった", "しまいました" -> "しまいました$punct"
            else -> null
        }
    }

    private fun isRequestTeForm(text: String): Boolean {
        if (text.length < 2) return false
        if (nonRequestTeEndings.any { text.endsWith(it) }) return false
        if (text.endsWith("して")) return true
        if (isKanaOnly(text)) return false
        if (text.endsWith('で')) {
            return text.endsWith("んで") || text.endsWith("いで")
        }
        return text.endsWith('て')
    }

    private fun applyMidClausePolite(text: String, subjectRole: SubjectRole, prevReading: String): String {
        val prevEndsWithTe = prevReading.endsWith('て') || prevReading.endsWith('で')
        if (!prevEndsWithTe) {
            if (text == "あれば" || text == "あったら") return "ございましたら"
            if (text == "なければ" || text == "なかったら") return "ございませんでしたら"
        }
        if (subjectRole == SubjectRole.OTHER) {
            respectfulMidClauseSuffixBuckets[text.last()]?.let { respBucket ->
                for (rule in respBucket) {
                    if (text.endsWith(rule.suffix)) {
                        return appendWithoutDuplicatePrefix(text.dropLast(rule.suffix.length), rule.replacement)
                    }
                }
            }
        }
        midClauseSuffixBuckets[text.last()]?.let { bucket ->
            for (rule in bucket) {
                if (!text.endsWith(rule.suffix)) continue
                val stem = text.dropLast(rule.suffix.length)
                if ((rule.suffix == "だけど" || rule.suffix == "だけれど" || rule.suffix == "だから") &&
                    (stem.isEmpty() || !isNominalStem(stem.last()))
                ) {
                    continue
                }
                return stem + rule.replacement
            }
        }
        for ((suffix, replacement) in MID_SURU_CONNECTORS) {
            if (text.endsWith(suffix) && isVerbalNounStem(text.dropLast(suffix.length))) {
                return text.dropLast(suffix.length) + replacement
            }
        }
        return text
    }

    private fun tryConvertTekurete(textCore: String, gratitudeFollows: Boolean, subjectRole: SubjectRole): String? {
        val aux = if (gratitudeFollows) "いただき" else if (subjectRole == SubjectRole.OTHER) "くださり" else "いただき"
        for (rule in tekureteVerbs) {
            if (textCore.endsWith(rule.suffix)) {
                val head = textCore.dropLast(rule.suffix.length)
                return appendWithoutDuplicatePrefix(head, rule.replacement) + aux
            }
        }
        if (textCore.endsWith("してくれて")) {
            val stem = textCore.dropLast("してくれて".length)
            if (isVerbalNounStem(stem)) return stem + aux
        }
        if (textCore.length > "くれて".length && (textCore.endsWith("てくれて") || textCore.endsWith("でくれて"))) {
            return textCore.dropLast("くれて".length) + aux
        }
        return null
    }

    private fun trySuruOrGodanSa(text: String): String? {
        for (rule in suruOrGodanSuffixes) {
            if (!text.endsWith(rule.suffix)) continue
            val stem = text.dropLast(rule.suffix.length)
            if (isVerbalNounStem(stem)) return stem + rule.suruReplacement
            if (rule.godanSaReplacement != null && stem.isNotEmpty() && !isKanaOnly(stem)) {
                return stem + rule.godanSaReplacement
            }
            return null
        }
        return null
    }

    private fun convertQuestion(
        readingCore: String,
        textCore: String,
        punct: String,
        subjectRole: SubjectRole
    ): String? {
        if (subjectRole == SubjectRole.SELF) {
            val humble = tailReadingMap[readingCore] ?: replaceSuffix(applyInTextReplacements(textCore), tailTextSuffixBuckets)
            if (humble != null) return humble + "でしょうか" + punct
        }
        questionReadingMap[readingCore]?.let { return it + punct }
        tryConvertWithReadingPrefix(readingCore) { tail -> questionReadingMap[tail] }
            ?.let { return it + punct }
        val text = applyInTextReplacements(textCore)
        val rewritten = replaceSuffix(text, questionSuffixBuckets) ?: politeQuestion(text)
        return if (rewritten != textCore) rewritten + punct else null
    }

    private fun politeQuestion(text: String): String {
        if (POLITE_QUESTION_ENDINGS.any { text.endsWith(it) }) return text
        if (text.endsWith("した") && isVerbalNounStem(text.dropLast(2))) return text.dropLast(2) + "されましたでしょうか"
        if (text.endsWith("する") && isVerbalNounStem(text.dropLast(2))) return text.dropLast(2) + "されますでしょうか"
        if (text.length >= 2 && text.endsWith('だ') && isNominalStem(text[text.length - 2])) return text.dropLast(1) + "でしょうか"
        if (tryPoliteAdjective(text) != null) return text + "でしょうか"
        return text
    }

    private fun applyInTextReplacements(text: String): String {
        if (text.length < 2) return text
        var rewritten = text
        for (rule in inTextReplacements) {
            var searchFrom = 0
            while (searchFrom <= rewritten.length - rule.from.length) {
                val idx = rewritten.indexOf(rule.from, searchFrom)
                if (idx < 0) break
                val endIdx = idx + rule.from.length
                if (!isInsideQuotes(rewritten, idx) &&
                    isReplacementBoundary(rewritten, idx) &&
                    (!rule.requireEndBoundary || isReplacementEndBoundary(rewritten, endIdx))
                ) {
                    if ((rule.from == "問題ない" || rule.from == "大丈夫") &&
                        endIdx < rewritten.length &&
                        rewritten[endIdx] in charArrayOf('か', 'で', 'だ', 'と', 'は', 'み', 'そ')
                    ) {
                        searchFrom = idx + 1
                        continue
                    }
                    rewritten = rewritten.substring(0, idx) + rule.to + rewritten.substring(endIdx)
                    searchFrom = idx + rule.to.length
                } else {
                    searchFrom = idx + 1
                }
            }
        }
        return rewritten
    }

    private fun tryPoliteAdjective(text: String): String? {
        if (text.length < 2 || (text.last() != 'い' && text.last() != 'た')) return null
        for (ending in politeAdjectiveEndings) {
            if (text.endsWith(ending)) return text + "です"
        }
        return null
    }

    private fun isAlreadyKeigo(text: String): Boolean =
        text.isNotEmpty() &&
            text.last() in charArrayOf('す', 'た', 'ん', 'か', 'い') &&
            alreadyKeigoEndings.any { text.endsWith(it) }

    private fun isAlreadyPolite(text: String): Boolean =
        text.isNotEmpty() &&
            text.last() in charArrayOf('す', 'た', 'ん', 'か', 'い', 'せ', 'う') &&
            alreadyPoliteEndings.any { text.endsWith(it) }

    private fun convertReadingRemainder(reading: String, isSentenceEnd: Boolean): String? {
        readingWords[reading]?.let { return it }
        if (isSentenceEnd) tailReadingMap[reading]?.let { return it }
        return tryConvertWithReadingPrefix(reading) { rest -> convertReadingRemainder(rest, isSentenceEnd) }
    }

    private fun tryConvertWithReadingPrefix(reading: String, convertRest: (String) -> String?): String? {
        if (reading.isEmpty()) return null
        val bucket = readingPrefixBuckets[reading[0]] ?: return null
        for (rule in bucket) {
            if (!reading.startsWith(rule.readingPrefix)) continue
            val rest = reading.substring(rule.readingPrefix.length)
            if (rest.isEmpty()) return rule.keigoPrefix
            if (rule.allowsParticle) {
                for (particle in particles) {
                    if (!rest.startsWith(particle)) continue
                    val tail = rest.substring(particle.length)
                    if (tail.isEmpty()) return rule.keigoPrefix + particle
                    convertRest(tail)?.let { return rule.keigoPrefix + particle + it }
                }
            }
            convertRest(rest)?.let { return rule.keigoPrefix + it }
        }
        return null
    }

    companion object {
        private val MID_SURU_CONNECTORS = listOf(
            "したので" to "いたしましたので",
            "したから" to "いたしましたので",
            "したけど" to "いたしましたが",
            "したけれど" to "いたしましたが",
            "するので" to "いたしますので",
            "するから" to "いたしますので",
            "するけど" to "いたしますが"
        )

        private val POLITE_QUESTION_ENDINGS = listOf("でしょうか", "ますか", "ましたか", "ですか", "ませんか")

        private val POLITE_FOLLOWERS = listOf(
            PoliteFollowerRule(setOf("ありがとう", "ありがと"), listOf("ござい"), emptyList()),
            PoliteFollowerRule(setOf("よろしく", "おねがい"), listOf("おねがい", "いたし"), emptyList()),
            PoliteFollowerRule(setOf("おつかれ", "おつかれさま"), listOf("さま", "です"), emptyList()),
            PoliteFollowerRule(setOf("だいじょうぶ", "もんだいない"), listOf("です"), listOf("です")),
            PoliteFollowerRule(setOf("おせわ"), listOf("にな"), listOf("にな")),
            PoliteFollowerRule(setOf("おまたせ", "しつれい"), listOf("いたし", "しま"), emptyList()),
            PoliteFollowerRule(setOf("おわび", "かんしゃ"), listOf("もうし", "いたし", "しま"), emptyList()),
            PoliteFollowerRule(setOf("おてすう"), listOf("をおかけ", "ですが"), emptyList()),
            PoliteFollowerRule(setOf("おさきに"), listOf("しつれい"), listOf("失礼")),
            PoliteFollowerRule(setOf("りょうかい"), listOf("いたし", "しま", "です"), emptyList())
        )

        private fun buildSuffixBuckets(rules: List<SuffixRule>): Map<Char, List<SuffixRule>> =
            rules.filter { it.suffix.isNotEmpty() }.groupBy { it.suffix.last() }

        private fun buildSubjectTokens(markers: List<String>): List<String> = buildList(markers.size * 3) {
            for (m in markers) {
                add(m + "は")
                add(m + "が")
                add(m + "も")
            }
        }

        private fun buildAdjectiveEndings(adjs: List<String>): List<String> = buildList(adjs.size * 2) {
            for (adj in adjs) {
                if (adj.isEmpty()) continue
                add(adj)
                add(adj.dropLast(1) + "かった")
            }
        }

        private fun hasClauseComma(text: String): Boolean =
            text.isNotEmpty() && text.last() in charArrayOf('、', '，', ',')

        private fun hasSentenceBreak(text: String): Boolean =
            text.isNotEmpty() && text.last() in charArrayOf('。', '！', '？', '!', '?')

        private fun isPunctuationChar(c: Char): Boolean =
            c in charArrayOf('。', '、', '．', '，', '.', ',', '！', '？', '!', '?', '…', '‥')

        private fun isPunctuationOnly(text: String): Boolean =
            text.isNotEmpty() && text.all { isPunctuationChar(it) }

        private fun isQuestion(punct: String): Boolean = punct.contains('？') || punct.contains('?')

        private fun isKanji(c: Char): Boolean = (c in '\u4E00'..'\u9FFF') || c == '々'

        private fun isKatakana(c: Char): Boolean = (c in '\u30A1'..'\u30FA') || c == 'ー'

        private fun isVerbalNounStem(stem: String): Boolean {
            if (stem.length < 2) return false
            val a = stem[stem.length - 2]
            val b = stem[stem.length - 1]
            return (isKanji(a) && isKanji(b)) || (isKatakana(a) && isKatakana(b))
        }

        private fun isNominalStem(c: Char): Boolean =
            isKanji(c) || isKatakana(c) || c in charArrayOf('%', '％', '）', ')', '」') ||
                (c in 'a'..'z') || (c in 'A'..'Z') || (c in '0'..'9')

        private fun isKanaOnly(text: String): Boolean =
            text.all { (it in '\u3041'..'\u3096') || (it in '\u30A1'..'\u30FA') || it == 'ー' }

        private fun appendWithoutDuplicatePrefix(stem: String, replacement: String): String {
            if (stem.isNotEmpty() && replacement.isNotEmpty()) {
                if ((stem.endsWith('ご') && replacement.startsWith('ご')) ||
                    (stem.endsWith('お') && replacement.startsWith('お'))
                ) {
                    return stem.dropLast(1) + replacement
                }
            }
            return stem + replacement
        }

        private fun isAmbiguousKanjiTailReading(readingCore: String, textCore: String): Boolean =
            (readingCore in setOf("あげる", "あげます", "あげた", "あげました") && !isKanaOnly(textCore)) ||
                (readingCore == "いった" && textCore.contains('言')) ||
                (readingCore in setOf("きた", "きます", "きました") && !isKanaOnly(textCore) && !textCore.contains('来'))

        private fun updateQuoteDepth(depthStart: Int, text: String): Int {
            var depth = depthStart
            for (c in text) {
                if (c == '「' || c == '『') depth++
                else if ((c == '」' || c == '』') && depth > 0) depth--
            }
            return depth
        }

        private fun isFullyQuoted(text: String): Boolean {
            val (core, _) = splitTrailingPunctuation(text)
            return core.length >= 2 && ((core.first() == '「' && core.last() == '」') || (core.first() == '『' && core.last() == '』'))
        }

        private fun isInsideQuotes(text: String, index: Int): Boolean {
            var depth = 0
            for (i in 0 until index) {
                if (text[i] == '「' || text[i] == '『') depth++
                else if ((text[i] == '」' || text[i] == '』') && depth > 0) depth--
            }
            return depth > 0
        }

        private fun isReplacementBoundary(text: String, index: Int): Boolean {
            if (index == 0) return true
            val prev = text[index - 1]
            return prev in charArrayOf(
                '、', '。', '，', '．', ',', '.', '！', '？', '!', '?', ' ', '　', '（', '(',
                'は', 'が', 'を', 'に', 'で', 'と', 'も', 'の', 'へ', 'か', 'て'
            )
        }

        private fun isReplacementEndBoundary(text: String, endIndex: Int): Boolean {
            if (endIndex >= text.length) return true
            val next = text[endIndex]
            return next in charArrayOf(
                '、', '。', '，', '．', ',', '.', '！', '？', '!', '?', ' ', '　', '」', '）', ')',
                'は', 'が', 'を', 'に', 'で', 'と', 'も', 'の', 'へ', 'か', 'だ', 'で'
            )
        }

        private fun splitTrailingPunctuation(text: String): Pair<String, String> {
            if (text.isEmpty() || !isPunctuationChar(text.last())) return text to ""
            var end = text.length - 1
            while (end > 0 && isPunctuationChar(text[end - 1])) end--
            return text.substring(0, end) to text.substring(end)
        }
    }
}
