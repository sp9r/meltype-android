package io.github.sp9r.meltype

import android.content.Context
import io.github.sp9r.meltype.core.AtomicFileStore
import io.github.sp9r.meltype.core.ClipTextEntry
import io.github.sp9r.meltype.core.ClipboardHistory
import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject
import io.github.sp9r.meltype.core.LearnedBigram
import io.github.sp9r.meltype.core.LearnedPhrase
import io.github.sp9r.meltype.core.NextWordPredictor
import io.github.sp9r.meltype.core.PhraseSuggester
import io.github.sp9r.meltype.core.RomajiDetector
import io.github.sp9r.meltype.core.UserPhrase
import java.io.File

enum class ThemeMode(val key: String, val labelJa: String) {
    SYSTEM("system", "システム連動"),
    LIGHT("light", "ライト"),
    DARK("dark", "ダーク");

    companion object {
        fun fromKey(key: String?): ThemeMode = entries.firstOrNull { it.key == key } ?: SYSTEM
    }
}

enum class OneHandedMode(val key: String, val labelJa: String) {
    FULL("full", "全幅"),
    LEFT("left", "左寄せ"),
    RIGHT("right", "右寄せ");

    companion object {
        fun fromKey(key: String?): OneHandedMode = entries.firstOrNull { it.key == key } ?: FULL
    }
}

enum class PunctuationStyle(val key: String, val comma: String, val period: String, val labelJa: String) {
    JAPANESE("ja", "、", "。", "。、"),
    WIDE_LATIN("wide_latin", "，", "．", "．，"),
    HALF("half", ",", ".", ".,");

    companion object {
        fun fromKey(key: String?): PunctuationStyle = entries.firstOrNull { it.key == key } ?: JAPANESE
    }
}

/**
 * The key between 、 and the space bar, mirroring Gboard's "絵文字キー" / "言語切り替えキー" settings.
 * EMOJI: ☺ key (long-press = 日/英), 、 long-press = ！ (Gboard default).
 * LANGUAGE: 日/英 key, 、 long-press = emoji panel (Gboard with the language key turned on).
 */
enum class BottomKeyMode(val key: String, val labelJa: String) {
    EMOJI("emoji", "絵文字キー"),
    LANGUAGE("lang", "言語切替キー");

    companion object {
        fun fromKey(key: String?): BottomKeyMode = entries.firstOrNull { it.key == key } ?: EMOJI
    }
}

data class UserDictEntry(
    val reading: String,
    val word: String
)

class MeltypeSettings(context: Context) {
    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val dataDir = File(context.applicationContext.filesDir, "data")

    var glideEnabled: Boolean
        get() = prefs.getBoolean(KEY_GLIDE_ENABLED, true)
        set(value) = prefs.edit().putBoolean(KEY_GLIDE_ENABLED, value).apply()

    var glideEnglishOnly: Boolean
        get() = prefs.getBoolean(KEY_GLIDE_ENGLISH_ONLY, true)
        set(value) = prefs.edit().putBoolean(KEY_GLIDE_ENGLISH_ONLY, value).apply()

    var glideSensitivity: Float
        get() = prefs.getFloat(KEY_GLIDE_SENSITIVITY, 1.0f).coerceIn(0.6f, 1.4f)
        set(value) = prefs.edit().putFloat(KEY_GLIDE_SENSITIVITY, value.coerceIn(0.6f, 1.4f)).apply()

    var themeMode: ThemeMode
        get() = ThemeMode.fromKey(prefs.getString(KEY_THEME_MODE, ThemeMode.SYSTEM.key))
        set(value) = prefs.edit().putString(KEY_THEME_MODE, value.key).apply()

    var oneHandedMode: OneHandedMode
        get() = OneHandedMode.fromKey(prefs.getString(KEY_ONE_HANDED, OneHandedMode.FULL.key))
        set(value) = prefs.edit().putString(KEY_ONE_HANDED, value.key).apply()

    var keyboardHeightScale: Float
        get() = prefs.getFloat(KEY_HEIGHT_SCALE, 1.0f).coerceIn(0.65f, 1.55f)
        set(value) = prefs.edit().putFloat(KEY_HEIGHT_SCALE, value.coerceIn(0.65f, 1.55f)).apply()

    /** キーボード左右の余白(dp)。0〜40dpを2dp刻み。既定12dp。 */
    var keyboardSideMarginDp: Int
        get() = snapSideMarginDp(prefs.getInt(KEY_SIDE_MARGIN_DP, DEFAULT_SIDE_MARGIN_DP))
        set(value) = prefs.edit().putInt(KEY_SIDE_MARGIN_DP, snapSideMarginDp(value)).apply()

    var showNumberRow: Boolean
        get() = prefs.getBoolean(KEY_SHOW_NUMBER_ROW, true)
        set(value) = prefs.edit().putBoolean(KEY_SHOW_NUMBER_ROW, value).apply()

    var bottomKeyMode: BottomKeyMode
        get() {
            if (!prefs.contains(KEY_BOTTOM_KEY)) {
                // Existing installs keep the language key they already had; fresh installs follow Gboard.
                val mode = if (prefs.all.isEmpty()) BottomKeyMode.EMOJI else BottomKeyMode.LANGUAGE
                prefs.edit().putString(KEY_BOTTOM_KEY, mode.key).apply()
                return mode
            }
            return BottomKeyMode.fromKey(prefs.getString(KEY_BOTTOM_KEY, null))
        }
        set(value) = prefs.edit().putString(KEY_BOTTOM_KEY, value.key).apply()

    var autoReturnFromSymbols: Boolean
        get() = prefs.getBoolean(KEY_AUTO_RETURN_SYMBOLS, false)
        set(value) = prefs.edit().putBoolean(KEY_AUTO_RETURN_SYMBOLS, value).apply()

    var flickSensitivity: Float
        get() = prefs.getFloat(KEY_FLICK_SENSITIVITY, 1.0f).coerceIn(0.50f, 1.50f)
        set(value) = prefs.edit().putFloat(KEY_FLICK_SENSITIVITY, value.coerceIn(0.50f, 1.50f)).apply()

    var autoCommitOnPunctuation: Boolean
        get() = prefs.getBoolean(KEY_AUTO_COMMIT_PUNCT, false)
        set(value) = prefs.edit().putBoolean(KEY_AUTO_COMMIT_PUNCT, value).apply()

    var punctuationStyle: PunctuationStyle
        get() = PunctuationStyle.fromKey(prefs.getString(KEY_PUNCT_STYLE, PunctuationStyle.JAPANESE.key))
        set(value) = prefs.edit().putString(KEY_PUNCT_STYLE, value.key).apply()

    var hapticFeedback: Boolean
        get() = prefs.getBoolean(KEY_HAPTIC, true)
        set(value) = prefs.edit().putBoolean(KEY_HAPTIC, value).apply()

    var showSubLabels: Boolean
        get() = prefs.getBoolean(KEY_SUB_LABELS, true)
        set(value) = prefs.edit().putBoolean(KEY_SUB_LABELS, value).apply()

    var letterFlickEnabled: Boolean
        get() = prefs.getBoolean(KEY_LETTER_FLICK, true)
        set(value) = prefs.edit().putBoolean(KEY_LETTER_FLICK, value).apply()

    var learningEnabled: Boolean
        get() = prefs.getBoolean(KEY_LEARNING, true)
        set(value) = prefs.edit().putBoolean(KEY_LEARNING, value).apply()

    var typoCorrectionEnabled: Boolean
        get() = prefs.getBoolean(KEY_TYPO_CORRECTION, true)
        set(value) = prefs.edit().putBoolean(KEY_TYPO_CORRECTION, value).apply()

    /** Left/right arrow keys move a text caret through the whole composition instead of resizing the clause. */
    var arrowKeysMoveCaret: Boolean
        get() = prefs.getBoolean(KEY_ARROW_CARET, false)
        set(value) = prefs.edit().putBoolean(KEY_ARROW_CARET, value).apply()

    /** Prefix completion chips (user phrases + frequently committed phrases). */
    var phraseSuggestEnabled: Boolean
        get() = prefs.getBoolean(KEY_PHRASE_SUGGEST, true)
        set(value) = prefs.edit().putBoolean(KEY_PHRASE_SUGGEST, value).apply()

    /** Predictive conversion: input-so-far completions (Mozc) and next-word chips after a commit. */
    var predictionEnabled: Boolean
        get() = prefs.getBoolean(KEY_PREDICTION, true)
        set(value) = prefs.edit().putBoolean(KEY_PREDICTION, value).apply()

    /**
     * Neural kana-kanji rerank with the bundled zenz model (on-device only; uses extra memory while typing Japanese).
     * Off by default: the measured gain over Mozc is small and it can override habits Mozc has learned.
     */
    var zenzEnabled: Boolean
        get() = prefs.getBoolean(KEY_ZENZ, false)
        set(value) = prefs.edit().putBoolean(KEY_ZENZ, value).apply()

    /** Real-time keigo conversion in Japanese clauses (off by default). */
    var realtimeKeigoEnabled: Boolean
        get() = prefs.getBoolean(KEY_REALTIME_KEIGO, false)
        set(value) = prefs.edit().putBoolean(KEY_REALTIME_KEIGO, value).apply()

    /** Local usage log (commits, candidate picks, language switches) to find what to improve. */
    var usageLoggingEnabled: Boolean
        get() = prefs.getBoolean(KEY_USAGE_LOGGING, true)
        set(value) = prefs.edit().putBoolean(KEY_USAGE_LOGGING, value).apply()

    /**
     * One-time change for existing installs (v1.7.0, the owner's requests): the language key becomes
     * the bottom-row key (emoji on long-press) and 。、 no longer commit the composition.
     */
    fun migrateV170() {
        if (prefs.getBoolean(KEY_MIGRATED_V170, false)) return
        val edit = prefs.edit()
        if (prefs.all.isNotEmpty()) {
            edit.putString(KEY_BOTTOM_KEY, BottomKeyMode.LANGUAGE.key)
            edit.putBoolean(KEY_AUTO_COMMIT_PUNCT, false)
        }
        edit.putBoolean(KEY_MIGRATED_V170, true).apply()
    }

    /**
     * One-time change for v1.7.4: glide defaults to English-only decoding and letter-key
     * vertical flick symbol input is enabled for both existing and new installs.
     */
    fun migrateV174() {
        if (prefs.getBoolean(KEY_MIGRATED_V174, false)) return
        prefs.edit()
            .putBoolean(KEY_GLIDE_ENGLISH_ONLY, true)
            .putBoolean(KEY_LETTER_FLICK, true)
            .putBoolean(KEY_MIGRATED_V174, true)
            .apply()
    }

    var glideEvalLoggingEnabled: Boolean
        get() = prefs.getBoolean(KEY_GLIDE_EVAL_LOGGING, false)
        set(value) = prefs.edit().putBoolean(KEY_GLIDE_EVAL_LOGGING, value).apply()

    var activePromptId: String
        get() = prefs.getString(KEY_ACTIVE_PROMPT_ID, "") ?: ""
        set(value) = prefs.edit().putString(KEY_ACTIVE_PROMPT_ID, value).apply()

    var activePromptExpected: String
        get() = prefs.getString(KEY_ACTIVE_PROMPT_EXPECTED, "") ?: ""
        set(value) = prefs.edit().putString(KEY_ACTIVE_PROMPT_EXPECTED, value).apply()

    var activePromptIndex: Int
        get() = prefs.getInt(KEY_ACTIVE_PROMPT_INDEX, 0).coerceAtLeast(0)
        set(value) = prefs.edit().putInt(KEY_ACTIVE_PROMPT_INDEX, value.coerceAtLeast(0)).apply()

    fun getRecentEmojis(): List<String> = readStringList(KEY_RECENT_EMOJIS)

    fun addRecentEmoji(emoji: String) {
        val clean = emoji.trim()
        if (clean.isEmpty()) return
        val next = (listOf(clean) + getRecentEmojis().filterNot { it == clean }).take(27)
        saveStringList(KEY_RECENT_EMOJIS, next)
    }

    /** Clipboard history (text) on/off. Stored only in app-private storage. */
    var clipboardHistoryEnabled: Boolean
        get() = prefs.getBoolean(KEY_CLIPBOARD_HISTORY_ENABLED, true)
        set(value) = prefs.edit().putBoolean(KEY_CLIPBOARD_HISTORY_ENABLED, value).apply()

    fun getClipboardEntries(): List<ClipTextEntry> {
        val arr = readAtomicJsonArrayOrNull(FILE_CLIPBOARD_ENTRIES, KEY_CLIPBOARD_ENTRIES)
        if (arr != null) {
            return buildList {
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val t = o.optString("t")
                    if (t.isNotEmpty()) add(ClipTextEntry(t, o.optBoolean("p", false)))
                }
            }
        }
        val legacyRaw = prefs.getString(KEY_CLIPBOARD_ENTRIES, null)
        if (legacyRaw == null) return readStringList(KEY_CLIPBOARD_HISTORY).map { ClipTextEntry(it, false) }
        return emptyList()
    }

    fun saveClipboardEntries(entries: List<ClipTextEntry>) {
        val arr = JSONArray()
        for (e in entries) arr.put(JSONObject().put("t", e.text).put("p", e.pinned))
        writeAtomicJsonArray(FILE_CLIPBOARD_ENTRIES, arr, allowEmptyOverwrite = true, legacyPrefsKey = KEY_CLIPBOARD_ENTRIES)
    }

    fun addClipboardItem(text: String) {
        saveClipboardEntries(ClipboardHistory.add(getClipboardEntries(), text))
    }

    private fun readStringList(key: String): List<String> {
        val raw = prefs.getString(key, null) ?: return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            buildList {
                for (i in 0 until arr.length()) {
                    val v = arr.optString(i)
                    if (v.isNotEmpty()) add(v)
                }
            }
        }.getOrDefault(emptyList())
    }

    private fun saveStringList(key: String, items: List<String>) {
        val arr = JSONArray()
        for (item in items) arr.put(item)
        prefs.edit().putString(key, arr.toString()).apply()
    }

    private enum class ArrayReadStatus { OK, MISSING, CORRUPT }

    private data class ArrayRead(val status: ArrayReadStatus, val array: JSONArray?)

    private fun readAtomicJsonArrayWithStatus(fileName: String, legacyPrefsKey: String): ArrayRead {
        val file = File(dataDir, fileName)
        return when (val res = AtomicFileStore.readWithBackup(file) { text -> runCatching { JSONArray(text) }.getOrNull() }) {
            is AtomicFileStore.ReadResult.Ok -> ArrayRead(ArrayReadStatus.OK, res.value)
            is AtomicFileStore.ReadResult.Corrupt -> ArrayRead(ArrayReadStatus.CORRUPT, null)
            is AtomicFileStore.ReadResult.Missing -> {
                val legacyRaw = prefs.getString(legacyPrefsKey, null) ?: return ArrayRead(ArrayReadStatus.MISSING, null)
                val parsed = runCatching { JSONArray(legacyRaw) }.getOrNull()
                    ?: return ArrayRead(ArrayReadStatus.CORRUPT, null)
                AtomicFileStore.writeAtomic(file, parsed.toString(), allowEmptyOverwrite = true)
                ArrayRead(ArrayReadStatus.OK, parsed)
            }
        }
    }

    private fun readAtomicJsonArrayOrNull(fileName: String, legacyPrefsKey: String): JSONArray? =
        readAtomicJsonArrayWithStatus(fileName, legacyPrefsKey).array

    private fun writeAtomicJsonArray(
        fileName: String,
        arr: JSONArray,
        allowEmptyOverwrite: Boolean,
        legacyPrefsKey: String? = null
    ) {
        val json = arr.toString()
        val ok = AtomicFileStore.writeAtomic(File(dataDir, fileName), json, allowEmptyOverwrite = allowEmptyOverwrite)
        if (ok && legacyPrefsKey != null && (arr.length() > 0 || allowEmptyOverwrite)) {
            prefs.edit().putString(legacyPrefsKey, json).apply()
        }
    }

    fun getUserDictionary(): List<UserDictEntry> {
        val arr = readAtomicJsonArrayOrNull(FILE_USER_DICT, KEY_USER_DICT) ?: return emptyList()
        return buildList {
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val reading = obj.optString("reading").trim()
                val word = obj.optString("word").trim()
                if (reading.isNotEmpty() && word.isNotEmpty()) {
                    add(UserDictEntry(reading, word))
                }
            }
        }
    }

    fun addUserDictEntry(reading: String, word: String) {
        val r = RomajiDetector.toHiragana(reading.trim())
        val w = word.trim()
        if (r.isEmpty() || w.isEmpty()) return
        val read = readAtomicJsonArrayWithStatus(FILE_USER_DICT, KEY_USER_DICT)
        if (read.status == ArrayReadStatus.CORRUPT) return
        val current = getUserDictionary().filterNot { it.reading == r && it.word == w }.toMutableList()
        current.add(0, UserDictEntry(r, w))
        saveUserDict(current, allowEmptyOverwrite = false)
    }

    fun updateUserDictEntry(oldReading: String, oldWord: String, newReading: String, newWord: String) {
        val r = RomajiDetector.toHiragana(newReading.trim())
        val w = newWord.trim()
        if (r.isEmpty() || w.isEmpty()) return
        val read = readAtomicJsonArrayWithStatus(FILE_USER_DICT, KEY_USER_DICT)
        if (read.status == ArrayReadStatus.CORRUPT) return
        val list = getUserDictionary()
        val idx = list.indexOfFirst { it.reading == oldReading && it.word == oldWord }
        if (idx < 0) {
            addUserDictEntry(r, w)
            return
        }
        val next = list.toMutableList()
        next[idx] = UserDictEntry(r, w)
        saveUserDict(next.distinctBy { it.reading to it.word }, allowEmptyOverwrite = false)
    }

    fun removeUserDictEntry(reading: String, word: String) {
        val read = readAtomicJsonArrayWithStatus(FILE_USER_DICT, KEY_USER_DICT)
        if (read.status == ArrayReadStatus.CORRUPT) return
        val current = getUserDictionary().filterNot { it.reading == reading && it.word == word }
        saveUserDict(current, allowEmptyOverwrite = true)
    }

    private fun saveUserDict(entries: List<UserDictEntry>, allowEmptyOverwrite: Boolean = false) {
        val arr = JSONArray()
        for (e in entries) {
            arr.put(JSONObject().apply {
                put("reading", e.reading)
                put("word", e.word)
            })
        }
        writeAtomicJsonArray(FILE_USER_DICT, arr, allowEmptyOverwrite = allowEmptyOverwrite, legacyPrefsKey = KEY_USER_DICT)
    }

    fun getUserPhrases(): List<UserPhrase> {
        val arr = readAtomicJsonArrayOrNull(FILE_USER_PHRASES, KEY_USER_PHRASES) ?: return emptyList()
        return buildList {
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val text = obj.optString("text")
                if (text.isNotEmpty()) add(UserPhrase(obj.optString("trigger").trim(), text))
            }
        }
    }

    fun addUserPhrase(trigger: String, text: String) {
        val t = text.trim()
        if (t.isEmpty()) return
        val read = readAtomicJsonArrayWithStatus(FILE_USER_PHRASES, KEY_USER_PHRASES)
        if (read.status == ArrayReadStatus.CORRUPT) return
        val trig = trigger.trim()
        val next = listOf(UserPhrase(trig, t)) + getUserPhrases().filterNot { it.text == t }
        saveUserPhrases(next, allowEmptyOverwrite = false)
    }

    /** Replaces the phrase whose text is [oldText] (edit); keeps its position. */
    fun updateUserPhrase(oldText: String, trigger: String, text: String) {
        val t = text.trim()
        if (t.isEmpty()) return
        val read = readAtomicJsonArrayWithStatus(FILE_USER_PHRASES, KEY_USER_PHRASES)
        if (read.status == ArrayReadStatus.CORRUPT) return
        val list = getUserPhrases()
        val idx = list.indexOfFirst { it.text == oldText }
        if (idx < 0) { addUserPhrase(trigger, t); return }
        val next = list.toMutableList()
        next[idx] = UserPhrase(trigger.trim(), t)
        saveUserPhrases(next.distinctBy { it.text }, allowEmptyOverwrite = false)
    }

    fun removeUserPhrase(text: String) {
        val read = readAtomicJsonArrayWithStatus(FILE_USER_PHRASES, KEY_USER_PHRASES)
        if (read.status == ArrayReadStatus.CORRUPT) return
        saveUserPhrases(getUserPhrases().filterNot { it.text == text }, allowEmptyOverwrite = true)
    }

    private fun saveUserPhrases(items: List<UserPhrase>, allowEmptyOverwrite: Boolean = false) {
        val arr = JSONArray()
        for (p in items) arr.put(JSONObject().apply { put("trigger", p.trigger); put("text", p.text) })
        writeAtomicJsonArray(FILE_USER_PHRASES, arr, allowEmptyOverwrite = allowEmptyOverwrite, legacyPrefsKey = KEY_USER_PHRASES)
    }

    /** Commit history for phrase completion; stored on this device only. */
    fun getLearnedPhrases(): List<LearnedPhrase> {
        val arr = readAtomicJsonArrayOrNull(FILE_LEARNED_PHRASES, KEY_LEARNED_PHRASES) ?: return emptyList()
        return buildList {
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val text = o.optString("text")
                if (text.isNotEmpty()) add(LearnedPhrase(o.optString("reading"), text, o.optInt("count", 1), o.optLong("last", 0L)))
            }
        }
    }

    fun recordCommittedPhrase(reading: String, text: String) {
        val read = readAtomicJsonArrayWithStatus(FILE_LEARNED_PHRASES, KEY_LEARNED_PHRASES)
        if (read.status == ArrayReadStatus.CORRUPT) return
        val cur = getLearnedPhrases()
        val next = PhraseSuggester.recordCommit(cur, reading, text, System.currentTimeMillis())
        if (next === cur) return
        val arr = JSONArray()
        for (l in next) arr.put(JSONObject().apply {
            put("reading", l.reading); put("text", l.text); put("count", l.count); put("last", l.lastUsed)
        })
        writeAtomicJsonArray(FILE_LEARNED_PHRASES, arr, allowEmptyOverwrite = false, legacyPrefsKey = KEY_LEARNED_PHRASES)
    }

    /** Next-word history (what followed what); stored on this device only. */
    fun getLearnedBigrams(): List<LearnedBigram> {
        val arr = readAtomicJsonArrayOrNull(FILE_LEARNED_BIGRAMS, KEY_LEARNED_BIGRAMS) ?: return emptyList()
        return buildList {
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val prev = o.optString("p")
                val next = o.optString("n")
                if (prev.isNotEmpty() && next.isNotEmpty()) add(LearnedBigram(prev, next, o.optInt("c", 1), o.optLong("t", 0L)))
            }
        }
    }

    fun recordBigram(prev: String, next: String) {
        val read = readAtomicJsonArrayWithStatus(FILE_LEARNED_BIGRAMS, KEY_LEARNED_BIGRAMS)
        if (read.status == ArrayReadStatus.CORRUPT) return
        val cur = getLearnedBigrams()
        val updated = NextWordPredictor.record(cur, prev, next, System.currentTimeMillis())
        if (updated === cur) return
        val arr = JSONArray()
        for (b in updated) arr.put(JSONObject().apply { put("p", b.prev); put("n", b.next); put("c", b.count); put("t", b.lastUsed) })
        writeAtomicJsonArray(FILE_LEARNED_BIGRAMS, arr, allowEmptyOverwrite = false, legacyPrefsKey = KEY_LEARNED_BIGRAMS)
    }

    fun clearLearnedBigrams() {
        writeAtomicJsonArray(FILE_LEARNED_BIGRAMS, JSONArray(), allowEmptyOverwrite = true, legacyPrefsKey = KEY_LEARNED_BIGRAMS)
        prefs.edit().remove(KEY_LEARNED_BIGRAMS).apply()
    }

    fun clearLearnedPhrases() {
        writeAtomicJsonArray(FILE_LEARNED_PHRASES, JSONArray(), allowEmptyOverwrite = true, legacyPrefsKey = KEY_LEARNED_PHRASES)
        prefs.edit().remove(KEY_LEARNED_PHRASES).apply()
    }

    companion object {
        private const val KEY_ARROW_CARET = "arrow_keys_move_caret"
        private const val KEY_PREDICTION = "prediction_enabled"
        private const val KEY_ZENZ = "zenz_enabled"
        private const val KEY_REALTIME_KEIGO = "realtime_keigo_enabled"
        private const val FILE_USER_DICT = "user_dictionary.json"
        private const val FILE_USER_PHRASES = "user_phrases.json"
        private const val FILE_LEARNED_PHRASES = "learned_phrases.json"
        private const val FILE_LEARNED_BIGRAMS = "learned_bigrams.json"
        private const val FILE_CLIPBOARD_ENTRIES = "clipboard_entries.json"
        private const val KEY_LEARNED_BIGRAMS = "learned_bigrams"
        private const val KEY_PHRASE_SUGGEST = "phrase_suggest_enabled"
        private const val KEY_USER_PHRASES = "user_phrases"
        private const val KEY_LEARNED_PHRASES = "learned_phrases"
        private const val PREFS_NAME = "meltype_prefs"
        private const val KEY_GLIDE_ENABLED = "glide_enabled"
        private const val KEY_GLIDE_ENGLISH_ONLY = "glide_english_only"
        private const val KEY_GLIDE_SENSITIVITY = "glide_sensitivity"
        private const val KEY_THEME_MODE = "theme_mode"
        private const val KEY_ONE_HANDED = "one_handed_mode"
        private const val KEY_HEIGHT_SCALE = "keyboard_height_scale"
        private const val KEY_SIDE_MARGIN_DP = "keyboard_side_margin_dp"
        const val DEFAULT_SIDE_MARGIN_DP = 12
        const val MAX_SIDE_MARGIN_DP = 40

        /** 0〜40dpに丸め、2dp刻みへ揃える。 */
        fun snapSideMarginDp(value: Int): Int = ((value.coerceIn(0, MAX_SIDE_MARGIN_DP) + 1) / 2) * 2
        private const val KEY_SHOW_NUMBER_ROW = "show_number_row"
        private const val KEY_BOTTOM_KEY = "bottom_key_mode"
        private const val KEY_AUTO_RETURN_SYMBOLS = "auto_return_symbols"
        private const val KEY_FLICK_SENSITIVITY = "flick_sensitivity"
        private const val KEY_AUTO_COMMIT_PUNCT = "auto_commit_punct"
        private const val KEY_PUNCT_STYLE = "punct_style"
        private const val KEY_HAPTIC = "haptic_feedback"
        private const val KEY_SUB_LABELS = "show_sub_labels"
        private const val KEY_LETTER_FLICK = "letter_flick_enabled"
        private const val KEY_LEARNING = "learning_enabled"
        private const val KEY_TYPO_CORRECTION = "typo_correction_enabled"
        private const val KEY_GLIDE_EVAL_LOGGING = "glide_eval_logging"
        private const val KEY_USAGE_LOGGING = "usage_logging"
        private const val KEY_MIGRATED_V170 = "migrated_v170"
        private const val KEY_MIGRATED_V174 = "migrated_v174"
        private const val KEY_ACTIVE_PROMPT_ID = "glide_eval_prompt_id"
        private const val KEY_ACTIVE_PROMPT_EXPECTED = "glide_eval_prompt_expected"
        private const val KEY_ACTIVE_PROMPT_INDEX = "glide_eval_prompt_index"
        private const val KEY_RECENT_EMOJIS = "recent_emojis"
        private const val KEY_CLIPBOARD_HISTORY = "clipboard_history"
        private const val KEY_CLIPBOARD_ENTRIES = "clipboard_entries_v2"
        private const val KEY_CLIPBOARD_HISTORY_ENABLED = "clipboard_history_enabled"
        private const val KEY_USER_DICT = "user_dictionary"
    }
}
