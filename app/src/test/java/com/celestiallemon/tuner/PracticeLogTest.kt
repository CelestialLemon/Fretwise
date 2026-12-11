package com.celestiallemon.tuner

import com.celestiallemon.tuner.practice.*
import com.celestiallemon.tuner.playalong.ChordEvent
import com.celestiallemon.tuner.ui.progressions
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

class PracticeLogTest {
    private val today = LocalDate.parse("2026-11-03")
    private fun key(daysAgo: Long, type: ActivityType, id: String? = null) =
        PracticeKey(today.minusDays(daysAgo), PracticeFocus(type, id))

    @Test fun chartRetainsPickupBeatsAndRepeatedChordsInOrder() {
        val events = listOf(
            ChordEvent("C", 0.0, 0.5), ChordEvent("G", 0.5, 4.0, "Verse"),
            ChordEvent("G", 4.5, 2.0), ChordEvent("D", 6.5, 3.0, "Chorus"),
        )
        assertEquals(listOf(1, 2, 1), events.progressions().map { it.size })
        assertEquals(events, events.progressions().flatten())
    }

    @Test fun keysPreserveImportedIdsAndIgnoreUnknownTypes() {
        for (k in listOf(key(0, ActivityType.Chords, "one/two"), key(1, ActivityType.Free))) {
            assertEquals(k, PracticeKey.parse(k.key))
        }
        assertNull(PracticeKey.parse("2026-12-30/invalid/1"))
        assertNull(PracticeKey.parse("2026-14-04/Free/"))
    }

    @Test fun splitsElapsedTimeAtLocalMidnightEvenOnClockChangeDays() {
        val end = Instant.parse("2026-11-02T05:00:03Z")
        val pieces = splitDays(end, 25 * 3_600_000L + 5_000, ZoneId.of("America/New_York"))
        assertEquals(
            mapOf(today.minusDays(3) to 2000L, today.minusDays(2) to 25 * 3_600_000L, today.minusDays(1) to 3000L),
            pieces,
        )
        assertEquals(emptyMap<LocalDate, Long>(), splitDays(end, 0, ZoneId.of("UTC")))
    }

    @Test fun rangeMixAndSongTotalsUseOnlyTimeInRange() {
        val history = mapOf(
            key(0, ActivityType.Free) to 700L,
            key(0, ActivityType.Chords, "a") to 1_300L,
            key(1, ActivityType.Strumming, "b") to 3_000L,
            key(6, ActivityType.Song, "a") to 4_000L,
            key(7, ActivityType.Strumming, "b") to 10_000L,
            key(-1, ActivityType.Chords) to 20_000L,
        )
        val week = PracticeStats(history, today, Period.Week)
        assertEquals(9000L, week.total)
        assertEquals(3000L, week.average)
        assertEquals(3, week.days)
        assertEquals(2, history.streak(today))
        assertEquals(2000L, history.onDay(today))
        assertEquals(listOf("a" to 5300L, "b" to 3000L), week.topSongs)
        assertEquals(ActivityType.Song to 4000L, week.activities.first())
        assertEquals(listOf(4000L, 0L, 0L, 0L, 0L, 3000L, 2000L), week.bars.map { it.ms })
        for (period in listOf(Period.Month, Period.Quarter)) {
            val stats = PracticeStats(history, today, period)
            assertEquals(19000L, stats.total)
            assertEquals(stats.total, stats.bars.sumOf { it.ms })
            assertEquals(9000L, stats.bars.last().ms)
        }
    }

    @Test fun streakAllowsTodayUntilMidnightAndEmptyDataHasNoPhantomPractice() {
        val history = mapOf(key(1, ActivityType.Tuning) to 1000L, key(2, ActivityType.Free) to 6000L)
        assertEquals(2, history.streak(today))
        assertEquals(0, history.streak(today.plusDays(1)))
        assertEquals(0, emptyMap<PracticeKey, Long>().streak(today))
        assertEquals(0L, PracticeStats(emptyMap(), today, Period.Week).average)
        assertEquals("00:59", clockTime(59_999))
        assertEquals("1:01:25", clockTime(3_685_000))
    }
}
