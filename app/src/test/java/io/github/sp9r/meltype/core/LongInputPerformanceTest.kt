package io.github.sp9r.meltype

import io.github.sp9r.meltype.core.AndroidMozcConverter
import io.github.sp9r.meltype.core.CompositionSession
import io.github.sp9r.meltype.core.ConversionClause
import io.github.sp9r.meltype.core.FileDictionarySource
import io.github.sp9r.meltype.core.KanjiConverter
import io.github.sp9r.meltype.core.MeltypeDictionaries
import io.github.sp9r.meltype.core.ScoreEngine
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.BeforeClass
import org.junit.Test
import java.io.File

class LongInputPerformanceTest {

    companion object {
        private lateinit var dictionaries: MeltypeDictionaries

        @JvmStatic
        @BeforeClass
        fun setUpClass() {
            val candidates = listOf(
                File("src/main/assets/dictionaries"),
                File("app/src/main/assets/dictionaries")
            )
            val dictDir = candidates.first { it.isDirectory && File(it, "english.txt").isFile }
            dictionaries = MeltypeDictionaries(FileDictionarySource(dictDir))
        }
    }

    private class CountingConverter(private val delegate: AndroidMozcConverter) : KanjiConverter {
        var convertClausesCalls = 0
        var candidatesCalls = 0
        override val engineName: String get() = delegate.engineName

        override fun convertClauses(hiragana: String, context: String?): List<ConversionClause>? {
            convertClausesCalls++
            return delegate.convertClauses(hiragana, context)
        }

        override fun candidates(reading: String): List<String> {
            candidatesCalls++
            return delegate.candidates(reading)
        }

        override fun learn(context: String?, clauses: List<ConversionClause>): Boolean =
            delegate.learn(context, clauses)

        override fun suggest(hiragana: String, context: String?, limit: Int): List<String> =
            delegate.suggest(hiragana, context, limit)

        override fun isPinned(reading: String, text: String): Boolean =
            delegate.isPinned(reading, text)
    }

    private fun runKeyByKeyTrace(label: String, text: String, keigo: Boolean): Triple<Double, Double, Pair<Int, Int>> {
        val scoreEngine = ScoreEngine(dictionaries)
        val counting = CountingConverter(AndroidMozcConverter(dictionaries))
        val session = CompositionSession(
            dictionaries = dictionaries,
            scoreEngine = scoreEngine,
            converter = counting,
            realtimeKeigoEnabled = { keigo }
        )
        var maxStepMs = 0.0
        val startNs = System.nanoTime()
        for (ch in text) {
            val t0 = System.nanoTime()
            session.appendChar(ch)
            val dtMs = (System.nanoTime() - t0) / 1_000_000.0
            if (dtMs > maxStepMs) maxStepMs = dtMs
        }
        val totalMs = (System.nanoTime() - startNs) / 1_000_000.0
        println(
            "TRACE[$label] len=${text.length} keigo=$keigo total=${"%.2f".format(totalMs)}ms " +
                "maxKey=${"%.2f".format(maxStepMs)}ms convertCalls=${counting.convertClausesCalls} " +
                "candCalls=${counting.candidatesCalls} clauses=${session.snapshot.clauses.size}"
        )
        return Triple(totalMs, maxStepMs, counting.convertClausesCalls to counting.candidatesCalls)
    }

    private fun runSingleAppendAfterBulk(label: String, text: String, keigo: Boolean): Double {
        val scoreEngine = ScoreEngine(dictionaries)
        val counting = CountingConverter(AndroidMozcConverter(dictionaries))
        val session = CompositionSession(
            dictionaries = dictionaries,
            scoreEngine = scoreEngine,
            converter = counting,
            realtimeKeigoEnabled = { keigo }
        )
        session.appendText(text.dropLast(1))
        counting.convertClausesCalls = 0
        counting.candidatesCalls = 0
        val t0 = System.nanoTime()
        session.appendChar(text.last())
        val stepMs = (System.nanoTime() - t0) / 1_000_000.0
        println(
            "SINGLE[$label] len=${text.length} keigo=$keigo step=${"%.2f".format(stepMs)}ms " +
                "convertCalls=${counting.convertClausesCalls} candCalls=${counting.candidatesCalls} " +
                "clauses=${session.snapshot.clauses.size}"
        )
        return stepMs
    }

    @Test
    fun benchmarkLongRomajiAndMixedInput() {
        val sample20 = "kyouhaiitenkidesunee"
        val sample40 = "kyouhagoogledekensakushitekaranihonnosup"
        val sample60 = "kyouhagoogledekensakushitekaranihonnosupakonwoshirabeteashit"
        val sample100 =
            "kyouhagoogledekensakushitekaranihonnosupakonwoshirabeteashitanokaigishiryouwozenbumatometeteishutsushimasu"
        val sample160 =
            "watashihakonoshuukannokadainotsuzukiwokaitemasukyouhagooglenokensakudekakomonwoatumatemeteyakusokunojikanmadekakituzuketeirunodesugasororogoukakudekisoudesuyo"
        val pureJp160 =
            "watashihakonoshuukannokadainotsuzukiwokaitemasukyouhanihongononagaibunshouwooshietekudasaimadatakusankakukotogaarunodesugayoroshikuonegaishitashimasuyo"

        runKeyByKeyTrace("warmup20", sample20, false)

        runKeyByKeyTrace("jp20", sample20, false)
        runKeyByKeyTrace("mix40", sample40, false)
        runKeyByKeyTrace("mix60", sample60, false)
        val (total100, max100, _) = runKeyByKeyTrace("mix100_full", sample100, false)
        val (total160, max160, _) = runKeyByKeyTrace("jp160_full", sample160, true)
        val (totalPure160, maxPure160, _) = runKeyByKeyTrace("pureJp160_full", pureJp160, true)

        val step100 = runSingleAppendAfterBulk("mix100_1key", sample100, false)
        val step160 = runSingleAppendAfterBulk("jp160_1key", sample160, true)

        assertTrue("mix100 full too slow: total=$total100 max=$max100", total100 < 2500.0 && max100 < 100.0)
        assertTrue("jp160 full too slow: total=$total160 max=$max160", total160 < 4000.0 && max160 < 120.0)
        assertTrue("pureJp160 full too slow: total=$totalPure160 max=$maxPure160", totalPure160 < 2000.0 && maxPure160 < 80.0)
        assertTrue("single keystroke too slow: step100=$step100 step160=$step160", step100 < 60.0 && step160 < 60.0)
    }

    @Test
    fun longHiraganaOver100CharsConvertsCleanlyWithoutDropping() {
        val converter = AndroidMozcConverter(dictionaries)
        val longHira = "きょうはいいてんきですね。".repeat(10) // 130 chars > 100
        val clauses = converter.convertClauses(longHira, null)
        assertNotNull(clauses)
        val joinedReading = clauses!!.joinToString("") { it.reading }
        assertTrue("Expected full reading length ${longHira.length}, got ${joinedReading.length}", joinedReading == longHira)
    }
}
