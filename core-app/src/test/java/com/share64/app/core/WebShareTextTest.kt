package com.share64.app.core

import org.junit.Assert.assertEquals
import org.junit.Test

class WebShareTextTest {
    @Test fun countdownShowsMinutesAndSeconds() {
        assertEquals("14:32", WebShareText.countdown(14 * 60_000L + 32_000))
        assertEquals("0:05", WebShareText.countdown(5_000))
        assertEquals("5:00", WebShareText.countdown(300_000))
    }

    @Test fun countdownRoundsUpAndNeverGoesNegative() {
        assertEquals("0:01", WebShareText.countdown(1))
        assertEquals("0:00", WebShareText.countdown(0))
        assertEquals("0:00", WebShareText.countdown(-5_000))
    }

    @Test fun countdownShowsHoursFromOneHour() {
        assertEquals("1:00:00", WebShareText.countdown(3_600_000))
        assertEquals("2:59:59", WebShareText.countdown(3 * 3_600_000L - 1_000))
    }

    @Test fun pinIsSpacedOut() {
        assertEquals("4 8 2 1", WebShareText.spacedPin("4821"))
        assertEquals("0 0 4 2", WebShareText.spacedPin("0042"))
    }

    @Test fun downloadsTextFollowsTheLimit() {
        assertEquals("0 of 1 file downloaded", WebShareText.downloads(0, 1))
        assertEquals("2 of 5 files downloaded", WebShareText.downloads(2, 5))
    }
}
