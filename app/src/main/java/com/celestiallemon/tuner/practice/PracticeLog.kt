package com.celestiallemon.tuner.practice

import android.content.Context
import android.content.SharedPreferences
import android.os.SystemClock
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.Locale

enum class ActivityType(val label: String) {
    Tuning("Tuning"), Chords("Chord changes"), Strumming("Strumming"),
    Song("Songs"), Metronome("Metronome"), Free("Free play"),
}

data class PracticeFocus(val type: ActivityType, val songId: String? = null)
data class PracticeKey(val day: LocalDate, val focus: PracticeFocus) {
    val key get() = "$day/${focus.type}/${focus.songId.orEmpty()}"

    companion object {
        fun parse(key: String): PracticeKey? = runCatching {
            val (date, type, id) = key.split('/', limit = 3)
            PracticeKey(LocalDate.parse(date), PracticeFocus(ActivityType.valueOf(type), id.ifEmpty { null }))
        }.getOrNull()
    }
}

typealias PracticeHistory = Map<PracticeKey, Long>

fun PracticeHistory.onDay(day: LocalDate) = entries.filter { it.key.day == day }.sumOf { it.value }

fun PracticeHistory.streak(today: LocalDate): Int {
    val days = keys.mapTo(mutableSetOf()) { it.day }
    var day = if (today in days) today else today.minusDays(1)
    var count = 0
    while (day in days) {
        count++
        day = day.minusDays(1)
    }
    return count
}

fun clockTime(ms: Long): String {
    val seconds = ms / 1000
    return if (seconds < 3600) String.format(Locale.ROOT, "%02d:%02d", seconds / 60, seconds % 60)
    else String.format(Locale.ROOT, "%d:%02d:%02d", seconds / 3600, seconds / 60 % 60, seconds % 60)
}

/** Use the wall clock for local calendar boundaries only. Duration always comes from elapsedRealtime. */
internal fun splitDays(end: Instant, elapsedMs: Long, zone: ZoneId): Map<LocalDate, Long> {
    val days = mutableMapOf<LocalDate, Long>()
    var cursor = end.minusMillis(elapsedMs)
    while (cursor < end) {
        val day = cursor.atZone(zone).toLocalDate()
        val next = minOf(day.plusDays(1).atStartOfDay(zone).toInstant(), end)
        days[day] = next.toEpochMilli() - cursor.toEpochMilli()
        cursor = next
    }
    return days
}

/** One total per day, activity and song. No recording, song titles or file paths go into this log. */
class PracticeLog(private val prefs: SharedPreferences) {
    var history by mutableStateOf<PracticeHistory>(emptyMap())
        private set

    fun refresh() {
        history = prefs.all.mapNotNull { (key, value) ->
            if (value !is Long || value <= 0) return@mapNotNull null
            PracticeKey.parse(key)?.let { it to value }
        }.toMap()
    }

    fun record(focus: PracticeFocus, elapsedMs: Long, end: Instant = Instant.now()) {
        if (elapsedMs <= 0) return
        val edit = prefs.edit()
        val updated = history.toMutableMap()
        for ((day, duration) in splitDays(end, elapsedMs, ZoneId.systemDefault())) {
            val key = PracticeKey(day, focus)
            val total = prefs.getLong(key.key, 0L) + duration
            edit.putLong(key.key, total)
            updated[key] = total
        }
        edit.apply()
        history = updated
    }
}

/** MainActivity and the landscape player hand off at pause/resume. Always flush the last partial interval. */
@Composable
fun rememberPracticeLog(focus: PracticeFocus?): PracticeLog {
    val context = LocalContext.current
    val owner = LocalLifecycleOwner.current
    val log = remember(context) { PracticeLog(context.getSharedPreferences("practice_time", Context.MODE_PRIVATE)) }
    LifecycleResumeEffect(log) {
        log.refresh()
        onPauseOrDispose { }
    }
    LifecycleResumeEffect(log, focus) {
        var last = SystemClock.elapsedRealtime()
        fun checkpoint() {
            if (focus == null) return
            val now = SystemClock.elapsedRealtime()
            log.record(focus, now - last)
            last = now
        }
        val job = if (focus == null) null else owner.lifecycleScope.launch {
            while (true) {
                delay(10_000)
                checkpoint()
            }
        }
        onPauseOrDispose {
            job?.cancel()
            checkpoint()
        }
    }
    return log
}
