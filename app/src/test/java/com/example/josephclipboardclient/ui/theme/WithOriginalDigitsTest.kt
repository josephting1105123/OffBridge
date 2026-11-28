package com.EntropicSoftwareLab.ClipboardShare.ui.theme

import androidx.compose.ui.text.font.FontFamily
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class WithOriginalDigitsTest {

    @Test
    fun singleDigitRunInSentence_wrapsOnlyDigitsWithSerif() {
        val result = withOriginalDigits("3 selected")
        assertEquals("3 selected", result.text)
        assertEquals(1, result.spanStyles.size)
        val span = result.spanStyles[0]
        assertEquals(0, span.start)
        assertEquals(1, span.end)
        assertEquals(FontFamily.Serif, span.item.fontFamily)
    }

    @Test
    fun decimalSize_splitsAroundSeparatorIntoTwoSerifRanges() {
        val result = withOriginalDigits("12.5 MB")
        assertEquals("12.5 MB", result.text)
        assertEquals(2, result.spanStyles.size)

        assertEquals(0, result.spanStyles[0].start)
        assertEquals(2, result.spanStyles[0].end)
        assertEquals(FontFamily.Serif, result.spanStyles[0].item.fontFamily)

        assertEquals(3, result.spanStyles[1].start)
        assertEquals(4, result.spanStyles[1].end)
        assertEquals(FontFamily.Serif, result.spanStyles[1].item.fontFamily)
    }

    @Test
    fun textWithoutDigits_hasZeroRanges() {
        val result = withOriginalDigits("Send")
        assertEquals("Send", result.text)
        assertTrue(result.spanStyles.isEmpty())
    }

    @Test
    fun emptyString_returnsEmptyTextAndZeroRanges() {
        val result = withOriginalDigits("")
        assertEquals("", result.text)
        assertTrue(result.spanStyles.isEmpty())
    }

    @Test
    fun allDigitString_wrapsEntireStringInSingleRange() {
        val result = withOriginalDigits("42")
        assertEquals("42", result.text)
        assertEquals(1, result.spanStyles.size)
        assertEquals(0, result.spanStyles[0].start)
        assertEquals(2, result.spanStyles[0].end)
        assertEquals(FontFamily.Serif, result.spanStyles[0].item.fontFamily)
    }
}
