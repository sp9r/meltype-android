package io.github.sp9r.meltype.core

import java.nio.ByteBuffer
import java.security.SecureRandom
import java.text.DecimalFormat
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID
import kotlin.math.abs
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * Utility conversions: date/era/time shortcuts, relative dates/times,
 * Western <-> Japanese era conversion, color (hex/rgb/hsl), timestamp (unix/iso/epoch),
 * UUID v4/v7 generation, chemical elements, matching closing brackets,
 * numeric formatting, and inline calculator expressions (including ^ and ** powers).
 */
object UtilityConverter {

    private val random = SecureRandom()

    private data class EraInfo(val reading: String, val name: String, val startYear: Int)
    private val ERAS = listOf(
        EraInfo("めいじ", "明治", 1868),
        EraInfo("たいしょう", "大正", 1912),
        EraInfo("しょうわ", "昭和", 1926),
        EraInfo("へいせい", "平成", 1989),
        EraInfo("れいわ", "令和", 2019)
    )

    private val WEEKDAYS_JP = arrayOf("日", "月", "火", "水", "木", "金", "土")
    private val DAYS_FROM_MONDAY = listOf("げつ", "か", "すい", "もく", "きん", "ど", "にち")

    private val RELATIVE_CAL_REGEX = Regex("^([0-9０-９]{1,3})(にち|しゅうかん|かげつ)(ご|まえ)$")
    private val RELATIVE_WEEKDAY_REGEX = Regex("^(せんしゅう|こんしゅう|らいしゅう|さらいしゅう)の(げつ|か|すい|もく|きん|ど|にち)ようび$")
    private val RELATIVE_CLOCK_REGEX = Regex("^(?:([0-9０-９]{1,3})じかん(?:(はん)|([0-9０-９]{1,3})(?:ふん|ぷん))?|([0-9０-９]{1,3})(?:ふん|ぷん))(ご|まえ)$")
    private val ERA_REGEX = Regex("^(めいじ|たいしょう|しょうわ|へいせい|れいわ)?([0-9０-９]{1,4}|がん)ねん$")

    private val HEX_ARGS_REGEX = Regex("^#?([0-9a-fA-F]{3}|[0-9a-fA-F]{4}|[0-9a-fA-F]{6}|[0-9a-fA-F]{8})$")
    private val RGB_ARGS_REGEX = Regex("^(\\d{1,3})\\s*(?:,\\s*|\\s+)(\\d{1,3})\\s*(?:,\\s*|\\s+)(\\d{1,3})(?:\\s*(?:,|/)\\s*(\\d+(?:\\.\\d+)?%?|\\.\\d+%?))?$")
    private val HSL_ARGS_REGEX = Regex("^(-?\\d+(?:\\.\\d+)?)\\s*(?:,\\s*|\\s+)(\\d+(?:\\.\\d+)?)%\\s*(?:,\\s*|\\s+)(\\d+(?:\\.\\d+)?)%(?:\\s*(?:,|/)\\s*(\\d+(?:\\.\\d+)?%?|\\.\\d+%?))?$")

    private val FUNCTION_NAMES = setOf("hex", "rgb", "rgba", "hsl", "hsla", "iso", "unix", "epoch", "uuid", "guid")

    private enum class BracketGroup { ROUND, SQUARE, CURLY, ANGLE }
    private data class BracketEntry(val pair: String, val group: BracketGroup, val otherWidth: String? = null)

    private val BRACKET_ENTRIES = listOf(
        BracketEntry("「」", BracketGroup.SQUARE, "｢｣"),
        BracketEntry("『』", BracketGroup.SQUARE),
        BracketEntry("（）", BracketGroup.ROUND, "()"),
        BracketEntry("()", BracketGroup.ROUND, "（）"),
        BracketEntry("［］", BracketGroup.SQUARE, "[]"),
        BracketEntry("[]", BracketGroup.SQUARE, "［］"),
        BracketEntry("｛｝", BracketGroup.CURLY, "{}"),
        BracketEntry("{}", BracketGroup.CURLY, "｛｝"),
        BracketEntry("【】", BracketGroup.SQUARE),
        BracketEntry("〈〉", BracketGroup.ANGLE),
        BracketEntry("《》", BracketGroup.ANGLE),
        BracketEntry("〔〕", BracketGroup.SQUARE),
        BracketEntry("｢｣", BracketGroup.SQUARE, "「」"),
        BracketEntry("＜＞", BracketGroup.ANGLE, "<>"),
        BracketEntry("<>", BracketGroup.ANGLE, "＜＞")
    )

    private val BRACKET_CHARS: Set<Char> by lazy {
        buildSet {
            for (e in BRACKET_ENTRIES) {
                add(e.pair[0])
                add(e.pair[1])
            }
        }
    }

    fun isBracketChar(ch: Char): Boolean = ch in BRACKET_CHARS

    /**
     * Generates candidate brackets/pairs for [input]. When [input] is a closing bracket and
     * [precedingText] contains an unclosed opener in the same line and bracket group,
     * places the matching closer first.
     */
    fun bracketCandidates(input: String, precedingText: String?): List<String> {
        if (input.length !in 1..2) return emptyList()
        val first = BRACKET_ENTRIES.firstOrNull { e ->
            if (input.length == 2) e.pair == input else input[0] in e.pair
        } ?: return emptyList()
        val side = when {
            input.length == 2 -> -1
            first.pair[0] == input[0] -> 0
            else -> 1
        }
        val preferred = if (side == 1) unclosedOpener(precedingText, first.group) ?: first else first
        val ordered = BRACKET_ENTRIES
            .filter { it.group == first.group }
            .sortedBy {
                when (it) {
                    preferred -> 0
                    preferred.let { p -> BRACKET_ENTRIES.firstOrNull { o -> o.pair == p.otherWidth } } -> 1
                    else -> 2
                }
            }
        return ordered.map { if (side < 0) it.pair else it.pair[side].toString() }.distinct()
    }

    private fun unclosedOpener(precedingText: String?, group: BracketGroup): BracketEntry? {
        if (precedingText.isNullOrEmpty()) return null
        val start = precedingText.lastIndexOfAny(charArrayOf('\r', '\n')) + 1
        val open = ArrayList<BracketEntry>()
        for (i in start until precedingText.length) {
            val c = precedingText[i]
            val entry = BRACKET_ENTRIES.firstOrNull { it.group == group && (it.pair[0] == c || it.pair[1] == c) }
                ?: continue
            if (entry.pair[0] == c) {
                open.add(entry)
            } else {
                val matched = open.lastIndexOf(entry)
                if (matched >= 0) {
                    while (open.size > matched) open.removeAt(open.lastIndex)
                }
            }
        }
        return open.lastOrNull()
    }

    fun isUtilityFunctionCall(name: String, args: String): Boolean {
        val lower = name.lowercase(Locale.US)
        if (lower !in FUNCTION_NAMES) return false
        return evaluateFunction("$lower($args)").isNotEmpty()
    }

    /**
     * Evaluates function-style utility conversions:
     * - hex(dadada), rgb(59,130,246), rgba(...), hsl(217,91%,60%), hsla(...)
     * - unix(...), iso(...), epoch(...)
     * - uuid(), guid(), uuid(v4), uuid(v7), uuid(n)
     */
    fun evaluateFunction(raw: String, now: Date = Date()): List<String> {
        val trimmed = raw.trim()
        val open = trimmed.indexOf('(')
        if (open <= 0 || !trimmed.endsWith(')')) return emptyList()
        val name = trimmed.substring(0, open).lowercase(Locale.US)
        if (name !in FUNCTION_NAMES || !name.all { it in 'a'..'z' }) return emptyList()
        val args = trimmed.substring(open + 1, trimmed.length - 1).trim()
        return when (name) {
            "hex", "rgb", "rgba", "hsl", "hsla" -> convertColorFunction(name, args)
            "iso", "unix", "epoch" -> convertTimestampFunction(name, args, now)
            "uuid", "guid" -> convertUuidFunction(args, now)
            else -> emptyList()
        }
    }

    fun utilityCandidates(
        readingHiragana: String,
        rawAscii: String,
        dictionaries: MeltypeDictionaries? = null,
        now: Date = Date()
    ): List<String> {
        val out = linkedSetOf<String>()
        val cal = Calendar.getInstance().apply { time = now }

        fun addDateFormats(d: Date, c: Calendar) {
            out.add(SimpleDateFormat("yyyy/MM/dd", Locale.JAPAN).format(d))
            out.add(SimpleDateFormat("yyyy-MM-dd", Locale.JAPAN).format(d))
            out.add(SimpleDateFormat("M月d日(E)", Locale.JAPAN).format(d))
            val reiwaYear = c.get(Calendar.YEAR) - 2018
            if (reiwaYear >= 1) {
                val month = c.get(Calendar.MONTH) + 1
                val day = c.get(Calendar.DAY_OF_MONTH)
                val yearLabel = if (reiwaYear == 1) "令和元年" else "令和${reiwaYear}年"
                out.add("${yearLabel}${month}月${day}日")
            }
        }

        when (readingHiragana) {
            "きょう" -> addDateFormats(now, cal)
            "あした", "あす" -> {
                cal.time = now
                cal.add(Calendar.DAY_OF_MONTH, 1)
                addDateFormats(cal.time, cal)
            }
            "あさって" -> {
                cal.time = now
                cal.add(Calendar.DAY_OF_MONTH, 2)
                addDateFormats(cal.time, cal)
            }
            "しあさって" -> {
                cal.time = now
                cal.add(Calendar.DAY_OF_MONTH, 3)
                addDateFormats(cal.time, cal)
            }
            "きのう" -> {
                cal.time = now
                cal.add(Calendar.DAY_OF_MONTH, -1)
                addDateFormats(cal.time, cal)
            }
            "おととい" -> {
                cal.time = now
                cal.add(Calendar.DAY_OF_MONTH, -2)
                addDateFormats(cal.time, cal)
            }
            "ことし" -> {
                val y = cal.get(Calendar.YEAR)
                out.add("${y}年")
                if (y >= 2019) {
                    val rw = y - 2018
                    out.add(if (rw == 1) "令和元年" else "令和${rw}年")
                }
            }
            "いま", "なう" -> {
                out.add(SimpleDateFormat("HH:mm", Locale.JAPAN).format(now))
                out.add(SimpleDateFormat("H時mm分", Locale.JAPAN).format(now))
                out.add(SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.JAPAN).format(now))
            }
            "たいむすたんぷ", "えぽっく" -> {
                out.addAll(formatTimestamp(now.time, unixFirst = false))
            }
            "ゆーゆーあいでぃー" -> {
                out.addAll(generateUuids(now, ""))
            }
        }

        out.addAll(relativeDateAndClockCandidates(readingHiragana, now))
        out.addAll(eraCandidates(readingHiragana, now))

        if (dictionaries != null && readingHiragana.isNotEmpty()) {
            dictionaries.chemicalElements[readingHiragana]?.let { out.addAll(it) }
        }

        val lowerRaw = rawAscii.trim().lowercase(Locale.US)
        if (lowerRaw == "uuid" || lowerRaw == "guid") {
            out.addAll(generateUuids(now, ""))
        }

        val fnCands = evaluateFunction(rawAscii, now)
        if (fnCands.isNotEmpty()) {
            out.addAll(fnCands)
        }

        val calc = evaluateCalculator(rawAscii)
        if (calc != null) {
            out.add(calc)
        }
        out.addAll(numericCandidates(rawAscii))
        return out.toList()
    }

    fun relativeDateAndClockCandidates(reading: String, now: Date = Date()): List<String> {
        if (reading.isEmpty()) return emptyList()
        val calNow = Calendar.getInstance().apply { time = now }

        RELATIVE_CLOCK_REGEX.matchEntire(reading)?.let { m ->
            val hours = m.groupValues[1].takeIf { it.isNotEmpty() }?.let { parseJpDigits(it) } ?: 0
            val half = m.groupValues[2].isNotEmpty()
            val mins = when {
                half -> 30
                m.groupValues[3].isNotEmpty() -> parseJpDigits(m.groupValues[3])
                m.groupValues[4].isNotEmpty() -> parseJpDigits(m.groupValues[4])
                else -> 0
            }
            val sign = if (m.groupValues[5] == "ご") 1 else -1
            val target = Calendar.getInstance().apply {
                time = now
                add(Calendar.MINUTE, (hours * 60 + mins) * sign)
            }
            val sameDay = target.get(Calendar.YEAR) == calNow.get(Calendar.YEAR) &&
                target.get(Calendar.DAY_OF_YEAR) == calNow.get(Calendar.DAY_OF_YEAR)
            val hhmm = SimpleDateFormat("HH:mm", Locale.US).format(target.time)
            val jpTime = SimpleDateFormat("H時mm分", Locale.JAPAN).format(target.time)
            return if (sameDay) {
                listOf(hhmm, jpTime)
            } else {
                listOf(
                    "${SimpleDateFormat("yyyy-MM-dd", Locale.US).format(target.time)} $hhmm",
                    "${formatDateJp(target)}$jpTime"
                )
            }
        }

        val targetCal: Calendar? = when {
            RELATIVE_WEEKDAY_REGEX.matchEntire(reading) != null -> {
                val m = RELATIVE_WEEKDAY_REGEX.matchEntire(reading)!!
                val weekOffset = when (m.groupValues[1]) {
                    "せんしゅう" -> -1
                    "らいしゅう" -> 1
                    "さらいしゅう" -> 2
                    else -> 0
                }
                val targetDayIdx = DAYS_FROM_MONDAY.indexOf(m.groupValues[2])
                val todayMonIdx = (calNow.get(Calendar.DAY_OF_WEEK) - Calendar.MONDAY + 7) % 7
                Calendar.getInstance().apply {
                    time = now
                    add(Calendar.DAY_OF_MONTH, weekOffset * 7 + targetDayIdx - todayMonIdx)
                }
            }
            RELATIVE_CAL_REGEX.matchEntire(reading) != null -> {
                val m = RELATIVE_CAL_REGEX.matchEntire(reading)!!
                val amount = parseJpDigits(m.groupValues[1]) * (if (m.groupValues[3] == "ご") 1 else -1)
                Calendar.getInstance().apply {
                    time = now
                    when (m.groupValues[2]) {
                        "かげつ" -> add(Calendar.MONTH, amount)
                        "しゅうかん" -> add(Calendar.DAY_OF_MONTH, amount * 7)
                        else -> add(Calendar.DAY_OF_MONTH, amount)
                    }
                }
            }
            reading == "せんげつまつ" -> monthEnd(calNow, -1)
            reading == "こんげつまつ" -> monthEnd(calNow, 0)
            reading == "らいげつまつ" -> monthEnd(calNow, 1)
            else -> null
        }

        if (targetCal == null) return emptyList()
        val jpDate = formatDateJp(targetCal)
        val weekday = WEEKDAYS_JP[targetCal.get(Calendar.DAY_OF_WEEK) - 1]
        val slashDate = SimpleDateFormat("yyyy/MM/dd", Locale.US).format(targetCal.time)
        val isoDate = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(targetCal.time)
        return listOf("$jpDate($weekday)", jpDate, slashDate, isoDate)
    }

    fun eraCandidates(reading: String, now: Date = Date()): List<String> {
        val m = ERA_REGEX.matchEntire(reading) ?: return emptyList()
        val eraReading = m.groupValues[1]
        val numberStr = m.groupValues[2]
        var year = if (numberStr == "がん") 1 else parseJpDigits(numberStr)
        if (year <= 0) return emptyList()

        val result = ArrayList<String>(4)
        if (eraReading.isNotEmpty()) {
            val idx = ERAS.indexOfFirst { it.reading == eraReading }
            if (idx < 0) return emptyList()
            year += ERAS[idx].startYear - 1
            if (idx + 1 < ERAS.size && year > ERAS[idx + 1].startYear) return emptyList()
            result.add("${year}年")
        } else {
            if (numberStr == "がん" || year < ERAS[0].startYear) return emptyList()
            for (i in ERAS.indices.reversed()) {
                val e = ERAS[i]
                if (e.startYear <= year && (i + 1 == ERAS.size || year <= ERAS[i + 1].startYear)) {
                    val wareki = if (year == e.startYear) "元" else (year - e.startYear + 1).toString()
                    result.add("${e.name}${wareki}年")
                }
            }
        }
        val currentYear = Calendar.getInstance().apply { time = now }.get(Calendar.YEAR)
        val age = currentYear - year
        if (age in 0..150) {
            result.add(if (age > 0) "今年${age}歳（${age - 1}〜${age}歳）" else "今年0歳")
        }
        return result
    }

    private fun monthEnd(base: Calendar, monthOffset: Int): Calendar =
        (base.clone() as Calendar).apply {
            add(Calendar.MONTH, monthOffset)
            set(Calendar.DAY_OF_MONTH, getActualMaximum(Calendar.DAY_OF_MONTH))
        }

    private fun formatDateJp(c: Calendar): String =
        "${c.get(Calendar.YEAR)}年${c.get(Calendar.MONTH) + 1}月${c.get(Calendar.DAY_OF_MONTH)}日"

    private fun parseJpDigits(s: String): Int {
        val ascii = buildString(s.length) {
            for (ch in s) {
                append(if (ch in '０'..'９') (ch.code - '０'.code + '0'.code).toChar() else ch)
            }
        }
        return ascii.toIntOrNull() ?: 0
    }

    // ---- Color conversion ----

    private data class ParsedColor(
        val r: Int,
        val g: Int,
        val b: Int,
        val alpha: Double?,
        val shortHex: String? = null
    )

    private fun parseColorArgs(args: String): ParsedColor? {
        HEX_ARGS_REGEX.matchEntire(args)?.let { m ->
            val hex = m.groupValues[1]
            return when (hex.length) {
                3 -> ParsedColor(expandNibble(hex[0]), expandNibble(hex[1]), expandNibble(hex[2]), null, "#${hex.lowercase(Locale.US)}")
                4 -> ParsedColor(expandNibble(hex[0]), expandNibble(hex[1]), expandNibble(hex[2]), expandNibble(hex[3]) / 255.0, "#${hex.lowercase(Locale.US)}")
                6 -> ParsedColor(hex.substring(0, 2).toInt(16), hex.substring(2, 4).toInt(16), hex.substring(4, 6).toInt(16), null)
                8 -> ParsedColor(hex.substring(0, 2).toInt(16), hex.substring(2, 4).toInt(16), hex.substring(4, 6).toInt(16), hex.substring(6, 8).toInt(16) / 255.0)
                else -> null
            }
        }
        RGB_ARGS_REGEX.matchEntire(args)?.let { m ->
            val r = m.groupValues[1].toIntOrNull() ?: return null
            val g = m.groupValues[2].toIntOrNull() ?: return null
            val b = m.groupValues[3].toIntOrNull() ?: return null
            if (r !in 0..255 || g !in 0..255 || b !in 0..255) return null
            val alpha = if (m.groupValues[4].isNotEmpty()) parseAlpha(m.groupValues[4]) ?: return null else null
            return ParsedColor(r, g, b, alpha)
        }
        HSL_ARGS_REGEX.matchEntire(args)?.let { m ->
            val h = m.groupValues[1].toDoubleOrNull() ?: return null
            val s = m.groupValues[2].toDoubleOrNull()?.takeIf { it in 0.0..100.0 } ?: return null
            val l = m.groupValues[3].toDoubleOrNull()?.takeIf { it in 0.0..100.0 } ?: return null
            val alpha = if (m.groupValues[4].isNotEmpty()) parseAlpha(m.groupValues[4]) ?: return null else null
            val (r, g, b) = hslToRgb(h, s, l)
            return ParsedColor(r, g, b, alpha)
        }
        return null
    }

    private fun convertColorFunction(name: String, args: String): List<String> {
        val parsed = parseColorArgs(args) ?: return emptyList()
        val out = linkedSetOf<String>()
        if (name == "hex" && parsed.shortHex != null) {
            out.add(parsed.shortHex)
        }
        addFormattedColorCandidates(out, parsed.r, parsed.g, parsed.b, parsed.alpha, preferredName = name)
        return out.toList()
    }

    private fun addFormattedColorCandidates(
        out: LinkedHashSet<String>,
        r: Int,
        g: Int,
        b: Int,
        alpha: Double?,
        preferredName: String = "hex"
    ) {
        val hexLower: String
        val hexUpper: String
        val rgbStr: String
        val hslStr: String
        if (alpha != null) {
            val ab = (alpha * 255.0).roundToInt().coerceIn(0, 255)
            hexLower = String.format(Locale.US, "#%02x%02x%02x%02x", r, g, b, ab)
            hexUpper = String.format(Locale.US, "#%02X%02X%02X%02X", r, g, b, ab)
            rgbStr = "rgba($r, $g, $b, ${formatAlpha(alpha)})"
            val (h, s, l) = rgbToHsl(r, g, b)
            hslStr = "hsla($h, $s%, $l%, ${formatAlpha(alpha)})"
        } else {
            hexLower = String.format(Locale.US, "#%02x%02x%02x", r, g, b)
            hexUpper = String.format(Locale.US, "#%02X%02X%02X", r, g, b)
            rgbStr = "rgb($r, $g, $b)"
            val (h, s, l) = rgbToHsl(r, g, b)
            hslStr = "hsl($h, $s%, $l%)"
        }
        when (preferredName) {
            "rgb", "rgba" -> {
                out.add(rgbStr); out.add(hexLower); out.add(hexUpper); out.add(hslStr)
            }
            "hsl", "hsla" -> {
                out.add(hslStr); out.add(hexLower); out.add(hexUpper); out.add(rgbStr)
            }
            else -> {
                out.add(hexLower); out.add(hexUpper); out.add(rgbStr); out.add(hslStr)
            }
        }
    }

    private fun expandNibble(c: Char): Int {
        val v = when (c) {
            in '0'..'9' -> c - '0'
            in 'a'..'f' -> c - 'a' + 10
            else -> c - 'A' + 10
        }
        return (v shl 4) or v
    }

    private fun parseAlpha(s: String): Double? = if (s.endsWith('%')) {
        s.dropLast(1).toDoubleOrNull()?.takeIf { it in 0.0..100.0 }?.div(100.0)
    } else {
        s.toDoubleOrNull()?.takeIf { it in 0.0..1.0 }
    }

    private fun formatAlpha(a: Double): String {
        val rounded = (a * 1000.0).roundToInt() / 1000.0
        return if (abs(rounded - rounded.toInt()) < 1e-9) {
            rounded.toInt().toString()
        } else {
            String.format(Locale.US, "%.3f", rounded).trimEnd('0').trimEnd('.')
        }
    }

    private fun rgbToHsl(rByte: Int, gByte: Int, bByte: Int): Triple<Int, Int, Int> {
        val r = rByte / 255.0
        val g = gByte / 255.0
        val b = bByte / 255.0
        val max = maxOf(r, g, b)
        val min = minOf(r, g, b)
        val d = max - min
        val l = (max + min) / 2.0
        if (d == 0.0) return Triple(0, 0, (l * 100.0).roundToInt())
        val s = if (l > 0.5) d / (2.0 - max - min) else d / (max + min)
        val h = when (max) {
            r -> ((g - b) / d + (if (g < b) 6.0 else 0.0)) * 60.0
            g -> ((b - r) / d + 2.0) * 60.0
            else -> ((r - g) / d + 4.0) * 60.0
        }
        return Triple(((h.roundToInt() % 360) + 360) % 360, (s * 100.0).roundToInt(), (l * 100.0).roundToInt())
    }

    private fun hslToRgb(hDeg: Double, sPct: Double, lPct: Double): Triple<Int, Int, Int> {
        val h = (((hDeg % 360.0) + 360.0) % 360.0) / 360.0
        val s = sPct / 100.0
        val l = lPct / 100.0
        if (s == 0.0) {
            val gray = (l * 255.0).roundToInt().coerceIn(0, 255)
            return Triple(gray, gray, gray)
        }
        val q = if (l < 0.5) l * (1.0 + s) else l + s - l * s
        val p = 2.0 * l - q
        val r = (hueToRgb(p, q, h + 1.0 / 3.0) * 255.0).roundToInt().coerceIn(0, 255)
        val g = (hueToRgb(p, q, h) * 255.0).roundToInt().coerceIn(0, 255)
        val b = (hueToRgb(p, q, h - 1.0 / 3.0) * 255.0).roundToInt().coerceIn(0, 255)
        return Triple(r, g, b)
    }

    private fun hueToRgb(p: Double, q: Double, tInit: Double): Double {
        var t = tInit
        if (t < 0.0) t += 1.0
        if (t > 1.0) t -= 1.0
        return when {
            t < 1.0 / 6.0 -> p + (q - p) * 6.0 * t
            t < 0.5 -> q
            t < 2.0 / 3.0 -> p + (q - p) * (2.0 / 3.0 - t) * 6.0
            else -> p
        }
    }

    // ---- Timestamp conversion ----

    private fun convertTimestampFunction(name: String, args: String, now: Date): List<String> {
        val parsed = tryParseTimestamp(args, now) ?: return emptyList()
        val (millis, isNumeric) = parsed
        val unixFirst = !isNumeric && !name.equals("iso", ignoreCase = true)
        return formatTimestamp(millis, unixFirst)
    }

    private fun tryParseTimestamp(input: String, now: Date): Pair<Long, Boolean>? {
        val lower = input.lowercase(Locale.US)
        when (lower) {
            "", "now" -> return now.time to false
            "today" -> return dayStart(now, 0) to false
            "tomorrow" -> return dayStart(now, 1) to false
            "yesterday" -> return dayStart(now, -1) to false
        }
        val isoPatterns = listOf(
            "yyyy-MM-dd'T'HH:mm:ss.SSSXXX",
            "yyyy-MM-dd'T'HH:mm:ssXXX",
            "yyyy-MM-dd'T'HH:mmXXX",
            "yyyy-MM-dd'T'HH:mm:ss'Z'",
            "yyyy-MM-dd'T'HH:mm'Z'"
        )
        for (pat in isoPatterns) {
            val fmt = SimpleDateFormat(pat, Locale.US).apply {
                isLenient = false
                if (pat.endsWith("'Z'")) timeZone = TimeZone.getTimeZone("UTC")
            }
            runCatching { fmt.parse(input) }.getOrNull()?.let { return it.time to false }
        }
        for (pat in listOf("yyyy-MM-dd", "yyyyMMdd", "yyyyMMddHHmmss")) {
            val fmt = SimpleDateFormat(pat, Locale.US).apply { isLenient = false }
            runCatching { fmt.parse(input) }.getOrNull()?.let { return it.time to false }
        }
        val num = input.toLongOrNull() ?: return null
        val digits = input.trimStart('-', '+').length
        val millis = when {
            digits <= 10 -> num * 1000L
            digits <= 13 -> num
            digits <= 16 -> num / 1000L
            else -> num / 1_000_000L
        }
        return millis to true
    }

    private fun dayStart(now: Date, offsetDays: Int): Long {
        val cal = Calendar.getInstance().apply {
            time = now
            add(Calendar.DAY_OF_MONTH, offsetDays)
            set(Calendar.HOUR_OF_DAY, 0)
            set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }
        return cal.timeInMillis
    }

    private fun formatTimestamp(millis: Long, unixFirst: Boolean): List<String> {
        val d = Date(millis)
        val seconds = (millis / 1000L).toString()
        val msStr = millis.toString()
        val localIso = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssXXX", Locale.US).format(d)
        val utcIso = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }.format(d)
        val plain = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(d)
        return if (unixFirst) {
            listOf(seconds, msStr, localIso, utcIso, plain)
        } else {
            listOf(localIso, utcIso, seconds, msStr, plain)
        }.distinct()
    }

    // ---- UUID conversion ----

    private fun convertUuidFunction(args: String, now: Date): List<String> {
        val mode = toHalfWidthAscii(args).trim().lowercase(Locale.US)
        if (mode !in setOf("", "v4", "v7", "n")) return emptyList()
        return generateUuids(now, mode)
    }

    private fun generateUuids(now: Date, mode: String): List<String> {
        val v4 = UUID.randomUUID().toString().lowercase(Locale.US)
        val v7 = createUuidV7(now.time).toString().lowercase(Locale.US)
        val upper = v4.uppercase(Locale.US)
        val compact = v4.replace("-", "")
        return when (mode) {
            "v7" -> listOf(v7, v7.uppercase(Locale.US), v7.replace("-", ""))
            "v4" -> listOf(v4, upper, compact)
            "n" -> listOf(compact, v7.replace("-", ""), v4, upper)
            else -> listOf(v4, v7, upper, compact)
        }
    }

    private fun createUuidV7(epochMillis: Long): UUID {
        val rand = ByteArray(10)
        random.nextBytes(rand)
        val msb = ((epochMillis and 0xFFFFFFFFFFFFL) shl 16) or
            (0x7000L) or
            (((rand[0].toInt() and 0x0F) shl 8).toLong() or (rand[1].toInt() and 0xFF).toLong())
        val lsbBytes = ByteArray(8)
        System.arraycopy(rand, 2, lsbBytes, 0, 8)
        lsbBytes[0] = ((lsbBytes[0].toInt() and 0x3F) or 0x80).toByte()
        val lsb = ByteBuffer.wrap(lsbBytes).long
        return UUID(msb, lsb)
    }

    private fun toHalfWidthAscii(s: String): String = buildString(s.length) {
        for (c in s) {
            append(
                when {
                    c in '！'..'～' -> (c.code - 0xFEE0).toChar()
                    c == '　' -> ' '
                    else -> c
                }
            )
        }
    }

    fun punctuationCandidates(input: String): List<String> = when (input) {
        "、" -> listOf("、", "，", ",", "・", "〜", "…")
        "。" -> listOf("。", "．", ".", "！", "？", "…")
        "，" -> listOf("，", "、", ",")
        "．" -> listOf("．", "。", ".")
        "," -> listOf(",", "、", "，")
        "." -> listOf(".", "。", "．", "…")
        "-" -> listOf("-", "ー", "−", "―")
        else -> emptyList()
    }

    fun numericCandidates(input: String): List<String> {
        val trimmed = input.trim()
        if (trimmed.isEmpty() || trimmed.length > 15 || !trimmed.all { it in '0'..'9' }) return emptyList()
        val out = linkedSetOf<String>()
        val num = trimmed.toLongOrNull()
        if (num != null) {
            if (trimmed.length >= 4) {
                out.add(DecimalFormat("#,###").format(num))
            }
            toKanjiFinancialOrReading(num)?.let { out.add(it) }
        }
        out.add(toFullWidthDigits(trimmed))
        if (trimmed.length in 1..4) {
            val positional = trimmed.map { KANJI_DIGITS[it - '0'] }.joinToString("")
            out.add(positional)
        }
        return out.toList()
    }

    fun evaluateCalculator(input: String): String? {
        val normalized = input.trim()
            .replace("×", "*")
            .replace("÷", "/")
            .replace("＋", "+")
            .replace("－", "-")
            .replace("＾", "^")
            .replace("**", "^")
        val hasEquals = normalized.endsWith("=")
        val expr = if (hasEquals) normalized.dropLast(1).trim() else normalized
        if (hasEquals && normalized.length < 4) return null
        if (!hasEquals && expr.length < 3) return null
        if (!expr.any { it in charArrayOf('+', '-', '*', '/', '^') }) return null
        if (!hasEquals && !expr.any { it.isDigit() }) return null
        if (!expr.all { it in '0'..'9' || it in charArrayOf('.', '+', '-', '*', '/', '^', '(', ')', ' ') }) return null
        if (!hasEquals) {
            val opIdx = expr.indexOfAny(charArrayOf('+', '-', '*', '/', '^'), startIndex = 1)
            if (opIdx < 1 || opIdx >= expr.length - 1) return null
            if (!expr.substring(opIdx + 1).any { it.isDigit() }) return null
        }
        return runCatching {
            val value = ExprParser(expr).parse()
            if (value.isNaN() || value.isInfinite() || abs(value) >= 1e15) return null
            if (abs(value - value.toLong()) < 1e-9) {
                value.toLong().toString()
            } else {
                String.format(Locale.US, "%.6f", value).trimEnd('0').trimEnd('.')
            }
        }.getOrNull()
    }

    private fun toFullWidthDigits(s: String): String {
        val sb = StringBuilder(s.length)
        for (c in s) {
            sb.append(if (c in '0'..'9') (c.code - '0'.code + '０'.code).toChar() else c)
        }
        return sb.toString()
    }

    private fun toKanjiFinancialOrReading(n: Long): String? {
        if (n < 0 || n >= 1_0000_0000_0000L) return null
        if (n == 0L) return "〇"
        val bigUnits = arrayOf("", "万", "億", "兆")
        val sb = StringBuilder()
        var rem = n
        var unitIdx = 0
        while (rem > 0) {
            val chunk = (rem % 10000).toInt()
            if (chunk > 0) {
                val chunkStr = fourDigitsToKanji(chunk)
                sb.insert(0, chunkStr + bigUnits[unitIdx])
            }
            rem /= 10000
            unitIdx++
        }
        return sb.toString()
    }

    private fun fourDigitsToKanji(chunk: Int): String {
        val smallUnits = arrayOf("", "十", "百", "千")
        val digits = intArrayOf(chunk / 1000, (chunk / 100) % 10, (chunk / 10) % 10, chunk % 10)
        val sb = StringBuilder()
        for (i in 0 until 4) {
            val d = digits[i]
            if (d == 0) continue
            val unitPos = 3 - i
            if (d > 1 || unitPos == 0) {
                sb.append(KANJI_DIGITS[d])
            }
            sb.append(smallUnits[unitPos])
        }
        return sb.toString()
    }

    private val KANJI_DIGITS = charArrayOf('〇', '一', '二', '三', '四', '五', '六', '七', '八', '九')

    private class ExprParser(private val expr: String) {
        private var pos = 0

        fun parse(): Double {
            val res = parseExpression()
            skipWs()
            if (pos != expr.length) throw IllegalArgumentException("Trailing chars")
            return res
        }

        private fun skipWs() {
            while (pos < expr.length && expr[pos] == ' ') pos++
        }

        private fun parseExpression(): Double {
            var x = parseTerm()
            while (true) {
                skipWs()
                if (pos >= expr.length) return x
                when (expr[pos]) {
                    '+' -> { pos++; x += parseTerm() }
                    '-' -> { pos++; x -= parseTerm() }
                    else -> return x
                }
            }
        }

        private fun parseTerm(): Double {
            var x = parseUnary()
            while (true) {
                skipWs()
                if (pos >= expr.length) return x
                when (expr[pos]) {
                    '*' -> { pos++; x *= parseUnary() }
                    '/' -> {
                        pos++
                        val d = parseUnary()
                        if (d == 0.0) throw IllegalArgumentException("Division by zero")
                        x /= d
                    }
                    else -> return x
                }
            }
        }

        private fun parseUnary(): Double {
            skipWs()
            if (pos < expr.length && expr[pos] == '+') {
                pos++
                return parseUnary()
            }
            if (pos < expr.length && expr[pos] == '-') {
                pos++
                return -parseUnary()
            }
            var value = parsePrimary()
            skipWs()
            if (pos < expr.length && expr[pos] == '^') {
                pos++
                val exp = parseUnary()
                value = value.pow(exp)
            }
            return value
        }

        private fun parsePrimary(): Double {
            skipWs()
            if (pos < expr.length && expr[pos] == '(') {
                pos++
                val v = parseExpression()
                skipWs()
                if (pos >= expr.length || expr[pos] != ')') throw IllegalArgumentException("Missing ')'")
                pos++
                return v
            }
            val start = pos
            while (pos < expr.length && (expr[pos] in '0'..'9' || expr[pos] == '.')) pos++
            if (start == pos) throw IllegalArgumentException("Unexpected char")
            return expr.substring(start, pos).toDouble()
        }
    }
}
