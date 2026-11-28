package com.spotilyric.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LrcParserTest {
    @Test
    fun parsesCentisecondsAndMilliseconds() {
        val lines = LrcParser.parse(
            """
            [00:01.25]첫 줄
            [00:03.125]둘째 줄
            """.trimIndent(),
            totalDurationMs = 5_000L,
        )

        assertEquals(2, lines.size)
        assertEquals(1_250L, lines[0].startTimeMs)
        assertEquals(3_125L, lines[0].endTimeMs)
        assertEquals(5_000L, lines[1].endTimeMs)
    }

    @Test
    fun supportsMultipleTimestampsOnOneLine() {
        val lines = LrcParser.parse("[00:01.00][00:02.00]반복", 3_000L)

        assertEquals(listOf(1_000L, 2_000L), lines.map { it.startTimeMs })
        assertEquals(listOf("반복", "반복"), lines.map { it.text })
    }

    @Test
    fun keepsVibeKoreanLinesAndOriginalMillisecondTiming() {
        val lines = vibeTimedLines(
            listOf(1.25, 3.375, 7.5),
            listOf("첫 줄", "", "둘째 줄"),
            12_000L,
        )

        assertEquals(
            listOf(LyricLine(1_250L, 3_375L, "첫 줄"), LyricLine(7_500L, 12_000L, "둘째 줄")),
            lines,
        )
    }

    @Test
    fun matchesBilingualCatalogNamesWithoutMatchingUnrelatedNames() {
        assertTrue(namesMatch("아이유 (IU)", "IU"))
        assertTrue(namesMatch("좋은날", "Good Day (좋은 날)"))
        assertFalse(namesMatch("좋은 날", "아주 좋은 날"))
    }

    @Test
    fun parsesGenieMillisecondsAndPreservesKoreanDuringInstrumentalGaps() {
        val body = """GenieCallback({"7000":"다음 가사","3000":"","1250":"첫 가사"});"""
        val lines = parseGenieTiming(body, 12_000L)
        assertEquals(
            listOf(LyricLine(1_250, 3_000, "첫 가사"), LyricLine(7_000, 12_000, "다음 가사")),
            lines,
        )
        assertTrue(parseGenieTiming("NOT FOUND LYRICS", 12_000L).isEmpty())
    }
}
