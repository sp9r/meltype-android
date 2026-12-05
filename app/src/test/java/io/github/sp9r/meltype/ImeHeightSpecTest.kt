package io.github.sp9r.meltype

import io.github.sp9r.meltype.core.ImeHeightSpec
import io.github.sp9r.meltype.core.ImeHeightSpec.BodyState
import io.github.sp9r.meltype.core.ImeHeightSpec.HeaderState
import io.github.sp9r.meltype.core.ImeHeightSpec.LayerSpec
import org.junit.Assert.assertEquals
import org.junit.Test

class ImeHeightSpecTest {

    @Test
    fun headerHeightIsConstantAcrossAllStates() {
        assertEquals(32, ImeHeightSpec.UPPER_BAR_HEIGHT_DP)
        assertEquals(42, ImeHeightSpec.CANDIDATE_BAR_HEIGHT_DP)
        val expected = ImeHeightSpec.TOP_BAR_HEIGHT_DP
        assertEquals(74, expected)
        for (state in HeaderState.entries) {
            assertEquals(
                "Header height must stay ${expected}dp in $state",
                expected,
                ImeHeightSpec.headerHeightDp(state)
            )
        }
    }

    @Test
    fun keyboardBaseAndBodyHeightAreConstantAcrossAllLayers() {
        for (showNumberRow in listOf(true, false)) {
            val expectedBase = if (showNumberRow) 248f else 210f
            for (layer in LayerSpec.entries) {
                assertEquals(
                    "Base height must match across $layer (showNumberRow=$showNumberRow)",
                    expectedBase,
                    ImeHeightSpec.keyboardBaseHeightDp(showNumberRow, layer),
                    0.001f
                )
            }
        }
    }

    @Test
    fun totalAndBodyHeightStayConstantAcrossAllStatesLayersAndTabs() {
        val scales = listOf(0.65f, 0.85f, 1.0f, 1.15f, 1.55f)
        for (showNumberRow in listOf(true, false)) {
            for (scale in scales) {
                val expectedBody = ImeHeightSpec.bodyHeightDp(showNumberRow, scale, LayerSpec.QWERTY, BodyState.KEYBOARD)
                val expectedTotal = 74 + 1 + expectedBody

                for (layer in LayerSpec.entries) {
                    for (headerState in HeaderState.entries) {
                        for (bodyState in BodyState.entries.filterNot { ImeHeightSpec.isPicker(it) }) {
                            val body = ImeHeightSpec.bodyHeightDp(showNumberRow, scale, layer, bodyState)
                            val total = ImeHeightSpec.totalHeightDp(showNumberRow, scale, layer, headerState, bodyState)
                            assertEquals(
                                "Body height jumped for showNumberRow=$showNumberRow scale=$scale layer=$layer body=$bodyState",
                                expectedBody,
                                body
                            )
                            assertEquals(
                                "Total height jumped for showNumberRow=$showNumberRow scale=$scale layer=$layer header=$headerState body=$bodyState",
                                expectedTotal,
                                total
                            )
                        }
                    }
                }
            }
        }
    }

    @Test
    fun pickerPanelsOpenTallerButStayWithinScreen() {
        val keyboard = ImeHeightSpec.bodyHeightDp(true, 1.0f)
        val emoji = ImeHeightSpec.bodyHeightDp(true, 1.0f, LayerSpec.QWERTY, BodyState.EXPANDED_EMOJI)
        val kaomoji = ImeHeightSpec.bodyHeightDp(true, 1.0f, LayerSpec.QWERTY, BodyState.EXPANDED_KAOMOJI)
        assertEquals(397, emoji)
        assertEquals(emoji, kaomoji)
        // 縦向き(約915dp)では1.6倍そのまま、横向き(約412dp)ではキーボードの高さまで縮む
        assertEquals(397, ImeHeightSpec.pickerBodyHeightDp(true, 1.0f, 915))
        assertEquals(keyboard, ImeHeightSpec.pickerBodyHeightDp(true, 1.0f, 412))
        val mid = ImeHeightSpec.pickerBodyHeightDp(true, 1.0f, 700)
        assertEquals((700 * 0.62f).let { Math.round(it) } - 75, mid)
    }

    @Test
    fun heightScaleIsClampedToSupportedBounds() {
        assertEquals(
            ImeHeightSpec.bodyHeightDp(true, 0.65f),
            ImeHeightSpec.bodyHeightDp(true, 0.10f)
        )
        assertEquals(
            ImeHeightSpec.bodyHeightDp(true, 1.55f),
            ImeHeightSpec.bodyHeightDp(true, 3.00f)
        )
        assertEquals(
            ImeHeightSpec.totalHeightDp(false, 0.65f),
            ImeHeightSpec.totalHeightDp(false, 0.20f)
        )
        assertEquals(
            ImeHeightSpec.totalHeightDp(false, 1.55f),
            ImeHeightSpec.totalHeightDp(false, 2.50f)
        )
    }
}
