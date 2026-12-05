package io.github.sp9r.meltype.core

import kotlin.math.roundToInt

/**
 * Single source of truth for fixed IME header/body/total heights across all
 * layers, composing states, expanded tabs, and emoji search.
 */
object ImeHeightSpec {
    const val UPPER_BAR_HEIGHT_DP = 32
    const val CANDIDATE_BAR_HEIGHT_DP = 42
    const val TOP_BAR_HEIGHT_DP = UPPER_BAR_HEIGHT_DP + CANDIDATE_BAR_HEIGHT_DP
    const val DIVIDER_HEIGHT_DP = 1
    const val BASE_HEIGHT_WITH_NUMBER_ROW_DP = 248f
    const val BASE_HEIGHT_WITHOUT_NUMBER_ROW_DP = 210f
    const val MIN_HEIGHT_SCALE = 0.65f
    const val MAX_HEIGHT_SCALE = 1.55f

    /** 絵文字・顔文字を選ぶ間だけ、パネルをキーボードより高く開く倍率(v1.17.0)。 */
    const val PICKER_HEIGHT_FACTOR = 1.6f

    /** 高く開いたときも、画面の高さに対するIME全体の割合はこれを超えない。 */
    const val PICKER_MAX_SCREEN_FRACTION = 0.62f

    enum class HeaderState {
        IDLE,
        COMPOSING,
        CONVERTING,
        EDITING,
        CLAUSE_SUBMODE,
        EMOJI_SEARCH,
        CLIPBOARD_CHIP,
        INLINE_AUTOFILL,
        UNDO_CHIP
    }

    enum class BodyState {
        KEYBOARD,
        EXPANDED_CANDIDATES,
        EXPANDED_EMOJI,
        EXPANDED_KAOMOJI,
        EXPANDED_TEMPLATES,
        EXPANDED_CLIPBOARD,
        EXPANDED_EDIT
    }

    enum class LayerSpec {
        QWERTY,
        SYM1,
        SYM2,
        NUMPAD
    }

    fun keyboardBaseHeightDp(
        showNumberRow: Boolean,
        @Suppress("UNUSED_PARAMETER") layer: LayerSpec = LayerSpec.QWERTY
    ): Float = if (showNumberRow) BASE_HEIGHT_WITH_NUMBER_ROW_DP else BASE_HEIGHT_WITHOUT_NUMBER_ROW_DP

    fun bodyHeightDp(
        showNumberRow: Boolean,
        heightScale: Float,
        layer: LayerSpec = LayerSpec.QWERTY,
        bodyState: BodyState = BodyState.KEYBOARD
    ): Int {
        val clampedScale = heightScale.coerceIn(MIN_HEIGHT_SCALE, MAX_HEIGHT_SCALE)
        val base = keyboardBaseHeightDp(showNumberRow, layer) * clampedScale
        return (if (isPicker(bodyState)) base * PICKER_HEIGHT_FACTOR else base).roundToInt()
    }

    /** 高く開く(キーボードと高さが変わる)パネルか。それ以外はキーボードと同じ高さで切り替わる。 */
    fun isPicker(bodyState: BodyState): Boolean =
        bodyState == BodyState.EXPANDED_EMOJI || bodyState == BodyState.EXPANDED_KAOMOJI

    /**
     * 高く開くパネルの本体の高さ。画面が低い(横向き等)ときは、IME全体が画面の
     * [PICKER_MAX_SCREEN_FRACTION]を超えないよう縮める。ただしキーボードより低くはしない。
     */
    fun pickerBodyHeightDp(showNumberRow: Boolean, heightScale: Float, screenHeightDp: Int): Int {
        val keyboard = bodyHeightDp(showNumberRow, heightScale, LayerSpec.QWERTY, BodyState.KEYBOARD)
        val wanted = bodyHeightDp(showNumberRow, heightScale, LayerSpec.QWERTY, BodyState.EXPANDED_EMOJI)
        val cap = (screenHeightDp * PICKER_MAX_SCREEN_FRACTION).roundToInt() - TOP_BAR_HEIGHT_DP - DIVIDER_HEIGHT_DP
        return wanted.coerceAtMost(cap).coerceAtLeast(keyboard)
    }

    fun headerHeightDp(@Suppress("UNUSED_PARAMETER") headerState: HeaderState = HeaderState.IDLE): Int =
        TOP_BAR_HEIGHT_DP

    fun totalHeightDp(
        showNumberRow: Boolean,
        heightScale: Float,
        layer: LayerSpec = LayerSpec.QWERTY,
        headerState: HeaderState = HeaderState.IDLE,
        bodyState: BodyState = BodyState.KEYBOARD
    ): Int = headerHeightDp(headerState) + DIVIDER_HEIGHT_DP + bodyHeightDp(showNumberRow, heightScale, layer, bodyState)
}
