package com.darius.unison.ui

import org.junit.Assert.assertEquals
import org.junit.Test

class UiFormattingTest {
    @Test
    fun trackDurationDistinguishesUnknownFromZeroPosition() {
        assertEquals("0:00", formatDuration(0L))
        assertEquals("—:—", formatTrackDuration(0L))
        assertEquals("4:02", formatTrackDuration(242_000L))
    }
}
