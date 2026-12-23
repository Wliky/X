package com.x.ui.components

import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.LocalDateTime

class DateTimePickerLogicTest {

    @Test
    fun weekdayNamesAndCaptionFollowIsoWeekOrder() {
        assertEquals("周一", DateTimePickerLogic.weekdayName(1))
        assertEquals("周日", DateTimePickerLogic.weekdayName(7))
        assertEquals("周一", DateTimePickerLogic.weekdayName(0))
        assertEquals("周日", DateTimePickerLogic.weekdayName(9))
        val value = LocalDateTime.of(2026, 12, 23, 20, 5, 9)
        assertEquals("2026-12-23 20:05:09 周三", DateTimePickerLogic.caption(value))
    }

    @Test
    fun clampDateKeepsTimeAndFixesOutOfRangeDays() {
        val leap = LocalDateTime.of(2024, 1, 31, 8, 30, 15)
        assertEquals(LocalDateTime.of(2024, 2, 29, 8, 30, 15),
                DateTimePickerLogic.clampDate(leap, month = 2, maxYear = 2027))
        assertEquals(LocalDateTime.of(2025, 2, 28, 8, 30, 15),
                DateTimePickerLogic.clampDate(leap, year = 2025, month = 2, maxYear = 2027))
        assertEquals(LocalDateTime.of(2011, 1, 31, 8, 30, 15),
                DateTimePickerLogic.clampDate(leap, year = 1900, maxYear = 2027))
    }

    @Test
    fun shiftWeekdayMovesWithinTheSameIsoWeekAndCrossesMonthBoundary() {
        val wednesday = LocalDateTime.of(2026, 12, 30, 9, 15, 0)
        assertEquals(LocalDateTime.of(2027, 1, 3, 9, 15, 0),
                DateTimePickerLogic.shiftWeekday(wednesday, 7, maxYear = 2027))
        assertEquals(LocalDateTime.of(2026, 12, 28, 9, 15, 0),
                DateTimePickerLogic.shiftWeekday(wednesday, 1, maxYear = 2027))
        assertEquals(wednesday, DateTimePickerLogic.shiftWeekday(wednesday, 3, maxYear = 2027))
    }
}
