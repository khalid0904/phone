package sa.pos.callwatch

import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId

val RIYADH: ZoneId = ZoneId.of("Asia/Riyadh")

fun riyadh(ms: Long): LocalDateTime = LocalDateTime.ofInstant(Instant.ofEpochMilli(ms), RIYADH)
fun LocalDateTime.millis() = atZone(RIYADH).toInstant().toEpochMilli()

/** Turns Arabic digits into 0-9. */
fun String.latinDigits(): String = map { if (it.isDigit()) '0' + Character.digit(it, 10) else it }.joinToString("")

/** "16:00" or "16" as minutes of the day. */
fun parseClock(text: String): Int? {
    val m = Regex("""(\d{1,2})(?::(\d{2}))?""").matchEntire(text.latinDigits().trim()) ?: return null
    val h = m.groupValues[1].toInt()
    val min = m.groupValues[2].ifEmpty { "0" }.toInt()
    return if (h < 24 && min < 60) h * 60 + min else null
}

fun formatClock(minutes: Int): String = "%d:%02d".format(java.util.Locale.US, minutes / 60, minutes % 60)

/** 12-hour clock as people read it, e.g. "4:16 م". */
fun LocalDateTime.arabicClock(): String =
    "%d:%02d %s".format(java.util.Locale.US, (hour + 11) % 12 + 1, minute, if (hour < 12) "ص" else "م")

/** Minutes of the day. An end at or before the start belongs to the next day; the same time is a whole day. */
data class Period(val start: Int, val end: Int) {
    val length get() = if (end > start) end - start else end - start + 1440
}

data class Shift(val date: LocalDate, val start: LocalDateTime, val end: LocalDateTime)

/** The shop's hours. [restDays] are ISO days: 1 is Monday and 7 is Sunday. */
data class Hours(val periods: List<Period> = emptyList(), val restDays: Set<Int> = emptySet()) {
    /** No two periods may overlap, also not across midnight. */
    fun isValid(): Boolean {
        val s = periods.sortedBy { it.start }
        return s.isNotEmpty() && restDays.size < 7 && s.indices.all { i ->
            val next = if (i + 1 < s.size) s[i + 1].start else s[0].start + 1440
            (s.size == 1 || s[i].start != s[i].end) && s[i].start + s[i].length <= next
        }
    }

    fun shifts(from: LocalDate, to: LocalDate): List<Shift> =
        generateSequence(from) { it.plusDays(1) }.takeWhile { it <= to }.filter { it.dayOfWeek.value !in restDays }.flatMap { day ->
            periods.sortedBy { it.start }.map { p ->
                val start = day.atStartOfDay().plusMinutes(p.start.toLong())
                Shift(day, start, start.plusMinutes(p.length.toLong()))
            }
        }.toList()

    fun shiftAt(time: LocalDateTime): Shift? =
        shifts(time.toLocalDate().minusDays(1), time.toLocalDate()).firstOrNull { time >= it.start && time < it.end }

    /** Days that have begun by [now], the latest first. A shift that passes midnight belongs to the day it began. */
    fun workDays(now: LocalDateTime): List<LocalDate> =
        shifts(now.toLocalDate().minusDays(14), now.toLocalDate()).filter { it.start <= now }.map { it.date }.distinct().reversed()

    /** The work day of a call that was kept under these hours or, before they changed, under other ones. */
    fun dayOf(time: LocalDateTime): LocalDate = shiftAt(time)?.date ?: time.minusHours(5).toLocalDate()

    val allDay get() = periods.size == 1 && periods[0].length == 1440

    fun encode() = periods.joinToString(",") { "${it.start}-${it.end}" } + ";" + restDays.sorted().joinToString(",")

    companion object {
        fun decode(text: String) = Hours(
            text.substringBefore(';').split(',').filter { it.isNotEmpty() }.map { Period(it.substringBefore('-').toInt(), it.substringAfter('-').toInt()) },
            text.substringAfter(';', "").split(',').filter { it.isNotEmpty() }.map { it.toInt() }.toSet())
    }
}

/** When the report about a day that is over at [end] goes out: [delay] minutes later, or the next time the clock shows [at]. */
fun reportTime(end: LocalDateTime, at: Int?, delay: Int): LocalDateTime {
    if (at == null) return end.plusMinutes(delay.toLong())
    val same = end.toLocalDate().atStartOfDay().plusMinutes(at.toLong())
    return if (same >= end) same else same.plusDays(1)
}

/** A Saudi number as people type it, or any international one, as WhatsApp wants it. */
fun internationalNumber(typed: String): String? {
    val d = typed.latinDigits().filter { it.isDigit() }
    val n = when {
        d.startsWith("00") -> d.drop(2)
        d.startsWith("05") && d.length == 10 -> "966" + d.drop(1)
        d.startsWith("5") && d.length == 9 -> "966$d"
        else -> d
    }
    return n.takeIf { it.length in 10..15 && !it.startsWith("0") }
}
