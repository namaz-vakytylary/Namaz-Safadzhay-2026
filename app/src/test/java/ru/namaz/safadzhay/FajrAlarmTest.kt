package ru.namaz.safadzhay

import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class FajrAlarmTest {
    private val days = listOf(
        PrayerDay("2026-12-24", "06:38", "12:00", "15:00", "16:00", "18:00"),
        PrayerDay("2026-12-25", "06:39", "12:00", "15:00", "16:00", "18:00")
    )

    @Test fun alarmUsesTheSelectedLeadAndEachDaysPrayerTime() {
        val now = Instant.parse("2026-12-24T02:37:00Z")
        assertEquals(Instant.parse("2026-12-24T02:38:00Z"), FajrAlarm.nextTime(days, 60, now, null)?.ring?.toInstant())
        assertEquals(Instant.parse("2026-12-24T03:38:00Z"), FajrAlarm.nextTime(days, 0, now, null)?.ring?.toInstant())
        assertEquals(Instant.parse("2026-12-25T02:39:00Z"),
            FajrAlarm.nextTime(days, 60, Instant.parse("2026-12-24T02:38:00Z"), null)?.ring?.toInstant())
    }

    @Test fun skipsAPrayerDateThatAlreadyRangAndDoesNotInventMissingTimes() {
        val now = Instant.parse("2026-12-24T00:00:00Z")
        assertEquals("2026-12-25", FajrAlarm.nextTime(days, 10, now, "2026-12-24")?.date.toString())
        assertNull(FajrAlarm.nextTime(emptyList(), 10, now, null))
    }

    @Test fun alarmCanRingBeforeMidnightOnThePreviousCalendarDate() {
        val day = days.first().copy(fajr = "00:20")
        val now = Instant.parse("2026-12-23T20:19:00Z")
        val alarm = FajrAlarm.nextTime(listOf(day), 60, now, null)
        assertEquals("2026-12-24", alarm?.date.toString())
        assertEquals(Instant.parse("2026-12-23T20:20:00Z"), alarm?.ring?.toInstant())
    }
}
