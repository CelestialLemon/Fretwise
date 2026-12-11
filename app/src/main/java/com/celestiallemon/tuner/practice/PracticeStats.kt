package com.celestiallemon.tuner.practice

import java.time.LocalDate

enum class Period(val label: String, val bars: Int, val daysPerBar: Int) {
    Week("7 days", 7, 1),
    Month("28 days", 4, 7),
    Quarter("12 weeks", 12, 7),
}

class PracticeStats(history: PracticeHistory, today: LocalDate, val period: Period) {
    val first = today.minusDays((period.bars * period.daysPerBar - 1).toLong())
    private val records = history.entries.filter { it.key.day in first..today }
    val total = records.sumOf { it.value }
    val days = records.distinctBy { it.key.day }.size
    val average = if (days == 0) 0L else total / days
    val bars = List(period.bars) { index ->
        val start = first.plusDays((index * period.daysPerBar).toLong())
        val end = start.plusDays(period.daysPerBar - 1L)
        Bar(start, end, records.filter { it.key.day in start..end }.sumOf { it.value })
    }
    val activities = records.groupBy { it.key.focus.type }.mapValues { it.value.sumOf { entry -> entry.value } }
        .toList().sortedByDescending { it.second }
    val topSongs = records.filter { it.key.focus.songId != null }.groupBy { it.key.focus.songId!! }
        .mapValues { it.value.sumOf { entry -> entry.value } }.toList().sortedByDescending { it.second }.take(5)

    data class Bar(val start: LocalDate, val end: LocalDate, val ms: Long)
}
