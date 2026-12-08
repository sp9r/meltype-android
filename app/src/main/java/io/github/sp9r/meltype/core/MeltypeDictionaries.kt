package io.github.sp9r.meltype.core

import android.content.Context
import java.io.File
import java.text.Normalizer
import java.util.Arrays

interface DictionarySource {
    fun readText(fileName: String): String?
}

class AssetDictionarySource(private val context: Context) : DictionarySource {
    override fun readText(fileName: String): String? {
        return runCatching {
            context.assets.open("dictionaries/$fileName").bufferedReader(Charsets.UTF_8).use { it.readText() }
        }.getOrNull()
    }
}

class FileDictionarySource(private val dir: File) : DictionarySource {
    override fun readText(fileName: String): String? {
        val f = File(dir, fileName)
        return if (f.isFile) f.readText(Charsets.UTF_8) else null
    }
}

/**
 * Compact sorted string array with O(log N) exact lookup and prefix lookup.
 */
class SortedWordList(words: Collection<String>) {
    private val items: Array<String> = words
        .asSequence()
        .map { it.trim().lowercase() }
        .filter { it.isNotEmpty() }
        .distinct()
        .sorted()
        .toList()
        .toTypedArray()

    val size: Int get() = items.size

    fun allWords(): Array<String> = items

    fun contains(word: String): Boolean {
        if (word.isEmpty()) return false
        return Arrays.binarySearch(items, word.lowercase()) >= 0
    }

    fun hasPrefix(prefix: String): Boolean {
        if (prefix.isEmpty() || items.isEmpty()) return false
        val target = prefix.lowercase()
        val idx = Arrays.binarySearch(items, target)
        if (idx >= 0) return true
        val insert = -idx - 1
        return insert < items.size && items[insert].startsWith(target)
    }
}

data class PhraseEntry(
    val reading: String,
    val surface: String,
    val headOnly: Boolean,
    val clauses: List<ConversionClause>
)

data class GreetingEntry(
    val reading: String,
    val phrase: String,
    val start: String
)

data class SupplementalSpan(
    val start: Int,
    val end: Int,
    val reading: String,
    val primary: String,
    val candidates: List<String>,
    val headOnly: Boolean = false,
    val isHighPriorityBrand: Boolean = false
)

private data class SupplementalIndexEntry(
    val reading: String,
    val primary: String,
    val candidates: List<String>,
    val headOnly: Boolean,
    val isHighPriorityBrand: Boolean
)

class MeltypeDictionaries(source: DictionarySource) {
    val englishFocusedWords: SortedWordList
    val englishAllWords: SortedWordList
    val englishReadableWords: SortedWordList
    val englishCommonWords: Set<String>
    val englishTechAndAcronymWords: Set<String>
    val mathFunctionWords: Set<String>
    val englishBoundPrefixes: Set<String>
    val glideBrandLoanwords: Set<String>
    val englishToKatakana: Map<String, List<String>>
    val countryWords: Set<String>
    val countryWordList: SortedWordList
    val englishGlossFreq: Map<String, Int>
    val japaneseWords: SortedWordList
    val japaneseCanonicalWords: List<String>
    val japaneseOriginEnglishWords: Set<String>
    val japaneseNameReadings: Set<String>
    val counterReadings: Set<String>
    val properNounCanonical: Map<String, String>
    val kanaToBrandsAndLoanwords: Map<String, List<String>>
    val priorityBrandCandidates: Map<String, List<String>>
    val phraseEntries: Map<String, PhraseEntry>
    val readingToPhrases: Map<String, String>
    val greetingEntries: List<GreetingEntry>
    val chemicalElements: Map<String, List<String>>
    val keigoConverter: KeigoConverter
    val extraCandidates: Map<String, List<String>>
    /** candidates.txt entries marked with a leading `!`: shown before the engine's own first candidate. */
    val priorityCandidates: Map<String, List<String>>
    val emojiCandidates: Map<String, List<String>>
    val englishEmojiCandidates: Map<String, List<String>>
    val kaomojiList: List<String>
    val misspellingExact: Map<String, String>
    val misspellingRightSet: Set<String>
    val misspellingByShape: Map<String, List<String>>
    val readingsSet: Set<String>
    val readingWithTags: List<Pair<String, List<String>>>
    val commonLatinWordsForGlide: List<String>
    val loadedFileCount: Int
    private val domainRawMap: Map<String, String>
    private val supplementalByPrefix2: Map<String, List<SupplementalIndexEntry>>

    init {
        var count = 0

        fun readLines(name: String): List<String> {
            val txt = source.readText(name) ?: return emptyList()
            count++
            return txt.lines()
        }

        // 1. english.txt (space-separated, plus section category tracking)
        val engFocused = HashSet<String>()
        val jpOrigin = HashSet<String>()
        val engCommon = HashSet<String>()
        val engTechOrAcronym = HashSet<String>()
        val mathFuncs = HashSet<String>()
        var inJpOrigin = false
        var inTechOrAcronym = false
        var inMathFunctions = false
        for (rawLine in readLines("english.txt")) {
            if (rawLine.startsWith("# ---")) {
                inJpOrigin = rawLine.contains("日本語由来")
                inTechOrAcronym = rawLine.contains("技術用語") ||
                    rawLine.contains("略語・ゲームの名前") ||
                    rawLine.contains("テスターのチャット")
                inMathFunctions = rawLine.contains("数式の関数")
                continue
            }
            val line = stripHashComment(rawLine)
            if (line.isEmpty()) {
                if (inJpOrigin) inJpOrigin = false
                if (inMathFunctions) inMathFunctions = false
                continue
            }
            for (tok in line.splitWhitespace()) {
                val lower = tok.lowercase()
                if (inMathFunctions) {
                    mathFuncs.add(lower)
                    continue
                }
                engFocused.add(lower)
                if (inJpOrigin) {
                    jpOrigin.add(lower)
                } else if (inTechOrAcronym) {
                    engTechOrAcronym.add(lower)
                } else {
                    engCommon.add(lower)
                }
            }
        }
        japaneseOriginEnglishWords = jpOrigin
        englishCommonWords = engCommon
        englishTechAndAcronymWords = engTechOrAcronym
        mathFunctionWords = mathFuncs

        // 1b. english-prefixes.txt (bound English prefixes like kilo, omni, cyber)
        val prefixSet = HashSet<String>()
        for (rawLine in readLines("english-prefixes.txt")) {
            val line = stripHashComment(rawLine)
            for (tok in line.splitWhitespace()) {
                val lower = tok.lowercase()
                if (lower.isNotEmpty()) prefixSet.add(lower)
            }
        }
        englishBoundPrefixes = prefixSet

        // 2. propernouns.txt (case-preserved; tab-delimited lines allow multi-word canonicals)
        val properMap = LinkedHashMap<String, String>()
        for (rawLine in readLines("propernouns.txt")) {
            val line = stripHashComment(rawLine)
            if (line.isEmpty()) continue
            if ('\t' in line) {
                val parts = line.split('\t').map { it.trim() }.filter { it.isNotEmpty() }
                if (parts.size >= 2) {
                    val lower = parts[0].lowercase()
                    val canon = parts[1]
                    properMap.putIfAbsent(lower, canon)
                    engFocused.add(lower)
                }
                continue
            }
            for (tok in line.splitWhitespace()) {
                val lower = tok.lowercase()
                if (lower.isNotEmpty()) {
                    properMap.putIfAbsent(lower, tok)
                    engFocused.add(lower)
                    val stripped = lower.filterNot { it in "-.'/" }
                    if (stripped != lower && stripped.length in 3..18 && stripped.all { it in 'a'..'z' }) {
                        properMap.putIfAbsent(stripped, tok)
                        engFocused.add(stripped)
                    }
                }
            }
        }
        // 2a. countries.txt (CLDR country/region words; skip romaji-valid ones like Oman/San from proper-noun forcing)
        val countrySet = LinkedHashSet<String>()
        for (rawLine in readLines("countries.txt")) {
            val line = stripHashComment(rawLine)
            for (tok in line.splitWhitespace()) {
                if (tok.length < 3) continue
                val asciiTok = Normalizer.normalize(tok, Normalizer.Form.NFD).replace(Regex("\\p{M}+"), "")
                if (!asciiTok.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' }) continue
                val lower = asciiTok.lowercase()
                if (lower.all { it in 'a'..'z' } && lower.length in 3..18) {
                    countrySet.add(lower)
                }
                val rom = RomajiDetector.analyze(lower, strictForDetection = true)
                val validRomaji = rom.isStrictValid && (rom.pendingTail.isEmpty() || rom.pendingTail == "n")
                if (!validRomaji) {
                    if (tok == asciiTok) {
                        properMap.putIfAbsent(lower, tok)
                    }
                    engFocused.add(lower)
                }
            }
        }
        countryWords = countrySet
        countryWordList = SortedWordList(countrySet)
        // Hyphenated canonical forms that users type without the hyphen.
        properMap.putIfAbsent("wifi", "Wi-Fi")
        properNounCanonical = properMap
        englishFocusedWords = SortedWordList(engFocused)

        // 3. english-words.txt (broad English spellcheck dictionary)
        val allEng = HashSet<String>(engFocused)
        allEng.addAll(countrySet)
        for (rawLine in readLines("english-words.txt")) {
            val line = stripHashComment(rawLine)
            if (line.isNotEmpty()) {
                allEng.add(line.lowercase())
            }
        }
        englishAllWords = SortedWordList(allEng)

        // 4. english-readable.txt
        val readable = HashSet<String>()
        for (rawLine in readLines("english-readable.txt")) {
            val line = stripHashComment(rawLine)
            for (tok in line.splitWhitespace()) readable.add(tok.lowercase())
        }
        englishReadableWords = SortedWordList(readable)

        // 5. japanese.txt (canonical Hepburn romaji -> expanded variants)
        val jpCanon = ArrayList<String>()
        val jpVariants = HashSet<String>()
        for (rawLine in readLines("japanese.txt")) {
            val line = stripHashComment(rawLine)
            for (tok in line.splitWhitespace()) {
                val lower = tok.lowercase()
                if (lower.isNotEmpty()) {
                    jpCanon.add(lower)
                    jpVariants.addAll(RomajiDetector.spellingVariants(lower))
                }
            }
        }
        japaneseCanonicalWords = jpCanon
        japaneseWords = SortedWordList(jpVariants)

        // 6. brands.txt + loanwords.txt (reading cand1 cand2 ..., tab-delimited when multi-word)
        val latinCandMap = LinkedHashMap<String, MutableList<String>>()
        val brandOnlyMap = LinkedHashMap<String, MutableList<String>>()
        val glideBrands = LinkedHashSet<String>()
        val enToKata = LinkedHashMap<String, MutableList<String>>()
        for (file in listOf("brands.txt", "loanwords.txt")) {
            val isBrandsFile = (file == "brands.txt")
            for (rawLine in readLines(file)) {
                val line = stripHashComment(rawLine)
                if (line.isEmpty()) continue
                val parts = if ('\t' in line) {
                    line.split('\t').map { it.trim() }.filter { it.isNotEmpty() }
                } else {
                    line.splitWhitespace()
                }
                if (parts.size >= 2) {
                    val reading = parts[0]
                    val readingKata = RomajiDetector.toKatakana(reading)
                    val list = latinCandMap.getOrPut(reading) { ArrayList() }
                    val brandList = if (isBrandsFile) brandOnlyMap.getOrPut(reading) { ArrayList() } else null
                    for (idx in 1 until parts.size) {
                        val w = parts[idx]
                        if (w !in list) list.add(w)
                        if (brandList != null && w !in brandList) brandList.add(w)
                        if (w.any { it in 'a'..'z' || it in 'A'..'Z' } && readingKata.isNotEmpty()) {
                            val enKey = w.lowercase()
                            val kList = enToKata.getOrPut(enKey) { ArrayList(2) }
                            if (readingKata !in kList) kList.add(readingKata)
                        }
                        val cleanAlpha = w.lowercase().filterNot { it in "-.'/" }
                        if (cleanAlpha.all { it in 'a'..'z' } && cleanAlpha.length >= 2) {
                            glideBrands.add(cleanAlpha)
                        }
                    }
                }
            }
        }
        kanaToBrandsAndLoanwords = latinCandMap
        priorityBrandCandidates = brandOnlyMap
        englishToKatakana = enToKata

        // 7. phrases.txt ([^]reading1|reading2\tsurface1|surface2[\tpos])
        val phraseEntryMap = LinkedHashMap<String, PhraseEntry>()
        val phraseMap = LinkedHashMap<String, String>()
        for (rawLine in readLines("phrases.txt")) {
            if (rawLine.isBlank() || rawLine.lstripStartsWithHash()) continue
            val cols = rawLine.split('\t')
            if (cols.size >= 2) {
                var rRaw = cols[0].trim()
                val wRaw = cols[1].trim()
                if (rRaw.isEmpty() || wRaw.isEmpty()) continue
                val headOnly = rRaw.startsWith('^')
                if (headOnly) rRaw = rRaw.substring(1)
                if (rRaw.isEmpty()) continue
                val clauses = if ('|' in rRaw || '|' in wRaw) {
                    val rParts = rRaw.split('|')
                    val wParts = wRaw.split('|')
                    if (rParts.size == wParts.size && rParts.all { it.isNotEmpty() } && wParts.all { it.isNotEmpty() }) {
                        rParts.indices.map { idx -> ConversionClause(rParts[idx], wParts[idx]) }
                    } else {
                        continue
                    }
                } else {
                    listOf(ConversionClause(rRaw, wRaw))
                }
                val plainR = rRaw.replace("|", "")
                val plainW = wRaw.replace("|", "")
                if (plainR.isNotEmpty() && plainW.isNotEmpty()) {
                    phraseEntryMap.putIfAbsent(plainR, PhraseEntry(plainR, plainW, headOnly, clauses))
                    phraseMap.putIfAbsent(plainR, plainW)
                }
            }
        }
        phraseEntries = phraseEntryMap
        readingToPhrases = phraseMap

        // 7b. greetings.txt (reading\tphrase\tstartReading)
        val greetings = ArrayList<GreetingEntry>()
        for (rawLine in readLines("greetings.txt")) {
            if (rawLine.isBlank() || rawLine.lstripStartsWithHash()) continue
            val parts = rawLine.trimEnd('\r').split('\t')
            if (parts.size >= 3 && parts[0].isNotEmpty() && parts[1].isNotEmpty() && parts[2].isNotEmpty()) {
                greetings.add(GreetingEntry(parts[0], parts[1], parts[2]))
            }
        }
        greetingEntries = greetings

        // 7c. chemical-elements.txt (reading\tsymbol\tatomicWeight)
        val elemMap = LinkedHashMap<String, List<String>>()
        for (rawLine in readLines("chemical-elements.txt")) {
            if (rawLine.isBlank() || rawLine.lstripStartsWithHash()) continue
            val parts = rawLine.trimEnd('\r').split('\t')
            if (parts.size >= 3 && parts[0].isNotEmpty() && parts[1].isNotEmpty()) {
                val r = parts[0].trim()
                val sym = parts[1].trim()
                val weight = parts[2].trim()
                elemMap[r] = if (weight == "-") listOf(sym) else listOf(sym, "$sym (AW=$weight)")
            }
        }
        chemicalElements = elemMap

        // 7d. counters.txt (counter readings after digits)
        val counterSet = HashSet<String>(2048)
        for (rawLine in readLines("counters.txt")) {
            if (rawLine.isBlank() || rawLine.lstripStartsWithHash()) continue
            val c = rawLine.trim()
            if (c.isNotEmpty()) counterSet.add(c)
        }
        counterReadings = counterSet

        // 7e. Domain dictionaries (placed after standard candidates, compact \t-joined storage)
        val domMap = HashMap<String, String>(20480)
        for (domFile in DOMAIN_DICTIONARY_FILES) {
            for (rawLine in readLines(domFile)) {
                if (rawLine.isBlank() || rawLine.lstripStartsWithHash()) continue
                val tab = rawLine.indexOf('\t')
                if (tab <= 0 || tab + 1 >= rawLine.length) continue
                val reading = rawLine.substring(0, tab).trim()
                val rest = rawLine.substring(tab + 1).trim()
                if (reading.isEmpty() || rest.isEmpty()) continue
                val existing = domMap[reading]
                if (existing == null) {
                    domMap[reading] = rest
                } else {
                    val seen = existing.split('\t').toMutableList()
                    var changed = false
                    for (item in rest.split('\t')) {
                        val t = item.trim()
                        if (t.isNotEmpty() && t !in seen) {
                            seen.add(t)
                            changed = true
                        }
                    }
                    if (changed) domMap[reading] = seen.joinToString("\t")
                }
            }
        }
        domainRawMap = domMap

        // 7f. keigo.txt (real-time keigo conversion rules)
        val keigoText = source.readText("keigo.txt")
        if (keigoText != null) count++
        keigoConverter = KeigoConverter(keigoText)

        // 8. candidates.txt (reading cand1 cand2 ..., tab-delimited when multi-word)
        val candMap = LinkedHashMap<String, MutableList<String>>()
        val priorityMap = LinkedHashMap<String, MutableList<String>>()
        for (rawLine in readLines("candidates.txt")) {
            var line = stripHashComment(rawLine)
            if (line.isEmpty()) continue
            val isPriority = line.length > 1 && line[0] == '!'
            if (isPriority) line = line.substring(1).trimStart()
            val parts = if ('\t' in line) {
                line.split('\t').map { it.trim() }.filter { it.isNotEmpty() }
            } else {
                line.splitWhitespace()
            }
            if (parts.size >= 2) {
                val r = parts[0]
                val list = candMap.getOrPut(r) { ArrayList() }
                for (idx in 1 until parts.size) {
                    val w = parts[idx]
                    if (w !in list) list.add(w)
                    if (isPriority) {
                        val pl = priorityMap.getOrPut(r) { ArrayList() }
                        if (w !in pl) pl.add(w)
                    }
                }
            }
        }
        extraCandidates = candMap
        priorityCandidates = priorityMap

        // 9. emoji.txt + emoji-cldr.txt (reading\temoji1\temoji2...)
        val emojiMap = LinkedHashMap<String, MutableList<String>>()
        val kaomojis = LinkedHashSet<String>()
        for (file in listOf("emoji.txt", "emoji-cldr.txt")) {
            val isCuratedEmojiFile = (file == "emoji.txt")
            for (rawLine in readLines(file)) {
                if (rawLine.isBlank() || rawLine.lstripStartsWithHash()) continue
                val parts = rawLine.split('\t')
                if (parts.size >= 2) {
                    val r = parts[0].trim()
                    if (r.isEmpty()) continue
                    val list = emojiMap.getOrPut(r) { ArrayList() }
                    for (idx in 1 until parts.size) {
                        val e = parts[idx].trim()
                        if (e.isNotEmpty() && e !in list && list.size < 16) {
                            list.add(e)
                        }
                        if (isCuratedEmojiFile && e.isNotEmpty() && looksLikeKaomoji(e)) {
                            kaomojis.add(e)
                        }
                    }
                }
            }
        }
        emojiCandidates = emojiMap
        kaomojiList = kaomojis.toList()

        // 9b. Build lightweight English keyword -> emoji map from emoji-catalog.txt
        val engEmojiMap = LinkedHashMap<String, MutableList<String>>()
        fun addEngEmoji(word: String, emoji: String) {
            if (word.length < 2) return
            val list = engEmojiMap.getOrPut(word) { ArrayList(4) }
            if (emoji !in list && list.size < 4) list.add(emoji)
        }
        for (rawLine in readLines("emoji-catalog.txt")) {
            if (rawLine.isBlank() || rawLine.lstripStartsWithHash()) continue
            val parts = rawLine.split('\t')
            if (parts.size < 3) continue
            val emoji = parts[1].trim()
            val name = parts[2].trim().lowercase()
            if (emoji.isEmpty() || name.isEmpty()) continue
            val tokens = name.split(' ', '-', '_').filter { it.length >= 2 && it.all { c -> c in 'a'..'z' } }
            if (tokens.size == 1) {
                addEngEmoji(tokens[0], emoji)
            } else if (tokens.size >= 2) {
                val joined = tokens.joinToString("")
                if (joined.length in 3..16) addEngEmoji(joined, emoji)
                tokens.last().let { lastTok ->
                    if (lastTok !in setOf("face", "with", "and", "of", "the", "in", "on", "person")) {
                        addEngEmoji(lastTok, emoji)
                    }
                }
            }
        }
        mapOf(
            "bulb" to "💡",
            "idea" to "💡",
            "fire" to "🔥",
            "heart" to "❤️",
            "star" to "⭐",
            "check" to "✅",
            "ok" to "👌",
            "smile" to "😊",
            "laugh" to "😂",
            "cry" to "😭",
            "thanks" to "🙏",
            "coffee" to "☕",
            "beer" to "🍺",
            "pizza" to "🍕",
            "ramen" to "🍜",
            "car" to "🚗",
            "train" to "🚃",
            "phone" to "📱",
            "music" to "🎵"
        ).forEach { (w, e) ->
            val list = engEmojiMap.getOrPut(w) { ArrayList(4) }
            list.remove(e)
            list.add(0, e)
            if (list.size > 4) list.subList(4, list.size).clear()
        }
        englishEmojiCandidates = engEmojiMap

        // 10. misspellings.txt (wrong\tright or right-only)
        val misExact = LinkedHashMap<String, String>()
        val misRight = HashSet<String>()
        val misShape = LinkedHashMap<String, MutableList<String>>()
        fun registerRightMisspelling(rightKata: String) {
            if (rightKata.isEmpty()) return
            misRight.add(rightKata)
            if (rightKata.length >= 5) {
                val shape = katakanaShapeKey(rightKata)
                val bucket = misShape.getOrPut(shape) { ArrayList(2) }
                if (rightKata !in bucket) bucket.add(rightKata)
            }
        }
        for (rawLine in readLines("misspellings.txt")) {
            val line = stripHashComment(rawLine)
            if (line.isEmpty()) continue
            val parts = line.split('\t').map { it.trim() }.filter { it.isNotEmpty() }
            if (parts.size == 1) {
                registerRightMisspelling(RomajiDetector.toKatakana(parts[0]))
            } else if (parts.size >= 2) {
                val wrongKata = RomajiDetector.toKatakana(parts[0])
                val rightKata = RomajiDetector.toKatakana(parts[1])
                if (wrongKata.isNotEmpty() && rightKata.isNotEmpty()) {
                    misExact.putIfAbsent(wrongKata, rightKata)
                    registerRightMisspelling(rightKata)
                }
            }
        }
        misspellingExact = misExact
        misspellingRightSet = misRight
        misspellingByShape = misShape

        // 11. readings.txt (reading[\tpos])
        val rSet = HashSet<String>()
        val rTagged = ArrayList<Pair<String, List<String>>>()
        for (rawLine in readLines("readings.txt")) {
            if (rawLine.isBlank() || rawLine.lstripStartsWithHash()) continue
            val tab = rawLine.indexOf('\t')
            val r = (if (tab >= 0) rawLine.substring(0, tab) else rawLine).trim()
            if (r.isNotEmpty()) {
                rSet.add(r)
                val tags = if (tab >= 0) {
                    rawLine.substring(tab + 1).trim().split(',', ' ', '/').map { it.trim() }.filter { it.isNotEmpty() }
                } else {
                    emptyList()
                }
                if (tags.isNotEmpty()) {
                    rTagged.add(r to tags)
                }
            }
        }
        readingsSet = rSet
        readingWithTags = rTagged

        // 11b. names.txt (Japanese surname/given-name readings without long vowels for TitleCase detection)
        val nameSet = HashSet<String>(24576)
        for (rawLine in readLines("names.txt")) {
            if (rawLine.isBlank() || rawLine.lstripStartsWithHash()) continue
            val tab = rawLine.indexOf('\t')
            val r = (if (tab >= 0) rawLine.substring(0, tab) else rawLine).trim()
            if (r.isNotEmpty()) {
                nameSet.add(withoutLongVowels(r))
            }
        }
        japaneseNameReadings = nameSet

        // 11. Extract lowercase English word frequencies from JMdict translations.txt
        val glossFreq = HashMap<String, Int>(20000)
        for (rawLine in readLines("translations.txt")) {
            if (rawLine.isEmpty() || rawLine[0] == '#') continue
            val tab1 = rawLine.indexOf('\t')
            if (tab1 < 0) continue
            val tab2 = rawLine.indexOf('\t', tab1 + 1)
            if (tab2 < 0 || tab2 + 1 >= rawLine.length) continue
            val sb = StringBuilder(16)
            var invalid = false
            for (idx in (tab2 + 1) until rawLine.length) {
                val c = rawLine[idx]
                when {
                    c in 'a'..'z' -> if (!invalid) sb.append(c)
                    c in 'A'..'Z' -> if (!invalid) sb.append((c.code + 32).toChar())
                    c in '0'..'9' -> invalid = true
                    else -> {
                        if (!invalid && sb.length in 2..16) {
                            val w = sb.toString()
                            glossFreq[w] = (glossFreq[w] ?: 0) + 1
                        }
                        sb.setLength(0)
                        invalid = false
                    }
                }
            }
            if (!invalid && sb.length in 2..16) {
                val w = sb.toString()
                glossFreq[w] = (glossFreq[w] ?: 0) + 1
            }
        }
        englishGlossFreq = glossFreq
        glideBrandLoanwords = glideBrands

        // 12. Build priority English glide vocabulary list (preserved for callers expecting combined list)
        val glideEng = LinkedHashSet<String>()
        glideEng.addAll(properMap.keys)
        glideEng.addAll(engFocused)
        glideEng.addAll(glideBrands)
        for (rawLine in (source.readText("english-phrases.txt")?.lines() ?: emptyList())) {
            val line = stripHashComment(rawLine)
            for (tok in line.splitWhitespace()) {
                val lower = tok.lowercase()
                if (lower.all { it in 'a'..'z' } && lower.length in 2..18) {
                    glideEng.add(lower)
                }
            }
        }
        commonLatinWordsForGlide = glideEng.toList()
        loadedFileCount = count

        // 13. Build fast 2-char reading prefix index for supplemental spans
        val spanMerged = LinkedHashMap<String, SupplementalIndexEntry>()
        val collidingBrands = setOf("すいか", "しずく", "いめ", "あい", "ご")
        for ((r, entry) in phraseEntryMap) {
            if (r.length >= 3 && entry.clauses.size == 1 && r.all { it in '\u3041'..'\u309F' || it == 'ー' }) {
                val brandCands = brandOnlyMap[r].orEmpty()
                val extraCands = candMap[r].orEmpty()
                val all = (listOf(entry.surface) + brandCands + extraCands).distinct()
                val hasAsciiOrKata = entry.surface.any { it in 'A'..'Z' || it in 'a'..'z' }
                spanMerged[r] = SupplementalIndexEntry(
                    reading = r,
                    primary = entry.surface,
                    candidates = all,
                    headOnly = entry.headOnly,
                    isHighPriorityBrand = hasAsciiOrKata || r in brandOnlyMap
                )
            }
        }
        for ((r, brandList) in brandOnlyMap) {
            if (r.length < 3 || r in collidingBrands || brandList.isEmpty()) continue
            if (!r.all { it in '\u3041'..'\u309F' || it == 'ー' }) continue
            val existing = spanMerged[r]
            if (existing == null) {
                val all = (brandList + candMap[r].orEmpty()).distinct()
                spanMerged[r] = SupplementalIndexEntry(
                    reading = r,
                    primary = all.first(),
                    candidates = all,
                    headOnly = false,
                    isHighPriorityBrand = true
                )
            }
        }
        for ((r, cList) in candMap) {
            if (r.length < 4 || cList.isEmpty()) continue
            if (!r.all { it in '\u3041'..'\u309F' || it == 'ー' }) continue
            if (spanMerged.containsKey(r)) continue
            val primary = cList.first()
            if (primary == r) continue
            spanMerged[r] = SupplementalIndexEntry(
                reading = r,
                primary = primary,
                candidates = cList.distinct(),
                headOnly = false,
                isHighPriorityBrand = false
            )
        }
        val prefixBuckets = HashMap<String, MutableList<SupplementalIndexEntry>>(spanMerged.size)
        for (e in spanMerged.values) {
            val p2 = e.reading.substring(0, 2)
            prefixBuckets.getOrPut(p2) { ArrayList(2) }.add(e)
        }
        for (bucket in prefixBuckets.values) {
            bucket.sortWith(
                compareByDescending<SupplementalIndexEntry> { it.isHighPriorityBrand }
                    .thenByDescending { it.reading.length }
            )
        }
        supplementalByPrefix2 = prefixBuckets
    }

    /**
     * Finds matching supplemental brand/proper-noun/technical-term spans in [hiragana],
     * ordered by start offset ascending, priority/length descending.
     */
    fun findSupplementalSpans(hiragana: String): List<SupplementalSpan> {
        if (hiragana.length < 3 || supplementalByPrefix2.isEmpty()) return emptyList()
        val out = ArrayList<SupplementalSpan>()
        for (i in 0 until hiragana.length - 1) {
            val bucket = supplementalByPrefix2[hiragana.substring(i, i + 2)] ?: continue
            for (e in bucket) {
                if (i + e.reading.length > hiragana.length) continue
                if (!hiragana.startsWith(e.reading, i)) continue
                if (e.headOnly && i > 0 && hiragana[i - 1] == 'っ') continue
                out.add(
                    SupplementalSpan(
                        start = i,
                        end = i + e.reading.length,
                        reading = e.reading,
                        primary = e.primary,
                        candidates = e.candidates,
                        headOnly = e.headOnly,
                        isHighPriorityBrand = e.isHighPriorityBrand
                    )
                )
            }
        }
        return out
    }

    /**
     * Resolves common katakana/loanword misspellings (e.g. しゅみれーしょん -> シミュレーション,
     * ぶれすれっど -> ブレスレット) from misspellings.txt.
     */
    fun resolveMisspelling(readingHiragana: String): List<String> {
        if (readingHiragana.length < 3) return emptyList()
        val kata = RomajiDetector.toKatakana(readingHiragana)
        val out = LinkedHashSet<String>(2)
        misspellingExact[kata]?.let { out.add(it) }
        if (kata.length >= 4 && kata !in misspellingRightSet) {
            val shape = katakanaShapeKey(kata)
            misspellingByShape[shape]?.forEach { cand ->
                if (cand != kata) out.add(cand)
            }
        }
        return out.toList()
    }

    fun isJapaneseNameReading(kana: String): Boolean =
        kana.isNotEmpty() && japaneseNameReadings.contains(withoutLongVowels(kana))

    /**
     * Looks up domain dictionary candidates (IT, stations, Greek letters, laws, proper nouns, medical)
     * for [reading], matching either the full reading or stem + particle/copula suffix.
     */
    fun lookupDomain(reading: String): List<String> {
        if (reading.isEmpty() || domainRawMap.isEmpty()) return emptyList()
        for (len in reading.length downTo 1) {
            if (len == 1 && reading.length > 1) break
            val suffix = reading.substring(len)
            if (suffix !in DOMAIN_ENDINGS) continue
            val raw = domainRawMap[reading.substring(0, len)] ?: continue
            val items = raw.split('\t').map { it.trim() }.filter { it.isNotEmpty() }
            if (items.isNotEmpty()) {
                return if (suffix.isEmpty()) items else items.map { it + suffix }
            }
        }
        return emptyList()
    }

    companion object {
        private val DOMAIN_DICTIONARY_FILES = listOf(
            "domain-greek-letters.txt",
            "domain-it.txt",
            "domain-stations.txt",
            "domain-laws.txt",
            "domain-propernouns.txt",
            "domain-medical.txt"
        )

        private val DOMAIN_ENDINGS = setOf(
            "", "を", "が", "は", "に", "で", "と", "も", "へ", "の",
            "や", "な", "だ", "です", "から", "まで", "より", "って", "とか", "さ", "ね", "よ"
        )
        /** Strips long-vowel trailing う/お after お-row and う after う-row (さとう -> さと, ゆうき -> ゆき). */
        fun withoutLongVowels(kana: String): String {
            val sb = StringBuilder(kana.length)
            for (c in kana) {
                val prev = if (sb.isNotEmpty()) sb[sb.length - 1] else '\u0000'
                val oRow = prev in "おこそとのほもよろをごぞどぼぽょぉ"
                val uRow = prev in "うくすつぬふむゆるぐずづぶぷゅぅ"
                if ((c == 'う' && (oRow || uRow)) || (c == 'お' && oRow)) continue
                sb.append(c)
            }
            return sb.toString()
        }

        internal fun looksLikeKaomoji(token: String): Boolean {
            if (token.length <= 1) return false
            return token.any { ch ->
                ch in ' '..'~' || ch in listOf('ω', '∀', 'Д', 'ﾟ', '▽', '≧', '≦', '・', '｀', '´', 'ノ', '￣', '∩', '•', 'ᴥ')
            }
        }

        internal fun katakanaShapeKey(katakana: String): String {
            val decomposed = Normalizer.normalize(katakana, Normalizer.Form.NFD)
            val sb = StringBuilder(decomposed.length)
            for (ch in decomposed) {
                if (ch == 'ッ' || ch == 'ー' || Character.getType(ch) == Character.NON_SPACING_MARK.toInt()) continue
                sb.append(
                    when (ch) {
                        'ァ' -> 'ア'
                        'ィ' -> 'イ'
                        'ゥ' -> 'ウ'
                        'ェ' -> 'エ'
                        'ォ' -> 'オ'
                        'ャ' -> 'ヤ'
                        'ュ' -> 'ユ'
                        'ョ' -> 'ヨ'
                        'ヮ' -> 'ワ'
                        else -> ch
                    }
                )
            }
            return sb.toString()
        }

        private fun String.lstripStartsWithHash(): Boolean = trimStart().startsWith('#')

        private fun stripHashComment(line: String): String {
            val idx = line.indexOf('#')
            return (if (idx >= 0) line.substring(0, idx) else line).trim()
        }

        private fun String.splitWhitespace(): List<String> {
            if (isEmpty()) return emptyList()
            val out = ArrayList<String>()
            var start = -1
            for (i in indices) {
                if (this[i].isWhitespace()) {
                    if (start >= 0) {
                        out.add(substring(start, i))
                        start = -1
                    }
                } else if (start < 0) {
                    start = i
                }
            }
            if (start >= 0) out.add(substring(start))
            return out
        }
    }
}
