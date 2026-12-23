package com.darius.unison.ui

import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Test

class UiFormattingTest {
    @Test
    fun trackDurationDistinguishesUnknownFromZeroPosition() {
        assertEquals("0:00", formatDuration(0L))
        assertEquals("—:—", formatTrackDuration(0L))
        assertEquals("4:02", formatTrackDuration(242_000L))
    }

    @Test
    fun typedDigitsOfAnyScriptBecomeTheSameRoomCode() {
        assertEquals("1234", "1234".asciiDigits(4))
        assertEquals("1234", "\u06F1\u06F2\u06F3\u06F4".asciiDigits(4))
        assertEquals("1234", "\u0661\u0662\u0663\u0664".asciiDigits(4))
        assertEquals("12", " 1-2 a".asciiDigits(4))
        assertEquals("1234", "123456".asciiDigits(4))
    }

    @Test
    fun exportedNamesKeepEveryScriptAndFallBackOnlyWhenNothingIsLeft() {
        assertEquals("road-trip-2", "Road trip / 2".safeFileName("unison-playlist"))
        assertEquals("ночной-джаз", "Ночной джаз".safeFileName("unison-playlist"))
        assertEquals("unison-playlist", " ?/* ".safeFileName("unison-playlist"))
    }

    @Test
    fun numbersKeepOneSetOfDigitsInEveryPhoneLanguage() {
        val previous = Locale.getDefault()
        try {
            Locale.setDefault(Locale.forLanguageTag("ar-EG"))
            assertEquals("3:08", formatDuration(188_000))
            assertEquals("1:02:03", formatDuration(3_723_000))
            assertEquals("1.5 MB", formatBytes(1_500_000))
        } finally {
            Locale.setDefault(previous)
        }
    }
}
