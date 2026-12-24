package sa.pos.callwatch

import java.time.DateTimeException
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.YearMonth
import java.util.Locale

enum class CallKind { ANSWERED, MISSED, REJECTED, OUTGOING }

/** [time] is when it rang, in epoch milliseconds; [duration] is in seconds. */
data class Call(val number: String, val time: Long, val duration: Long, val kind: CallKind) {
    val unanswered get() = kind == CallKind.MISSED || kind == CallKind.REJECTED
    val at: LocalDateTime get() = riyadh(time)
    val shownNumber get() = number.ifEmpty { "رقم مخفي" }

    fun sameNumber(other: Call): Boolean {
        val a = number.filter { it.isDigit() }.takeLast(9)
        return a.length >= 3 && a == other.number.filter { it.isDigit() }.takeLast(9)
    }

    companion object {
        /** [type] as in Android's CallLog.Calls.TYPE. Null for entries that are not calls to the shop. */
        fun classify(type: Int, duration: Long): CallKind? = when (type) {
            1 -> if (duration > 0) CallKind.ANSWERED else CallKind.MISSED
            2 -> CallKind.OUTGOING
            3, 4 -> CallKind.MISSED // 4: went to voicemail
            5 -> CallKind.REJECTED
            7 -> CallKind.ANSWERED // picked up on another device
            else -> null // 6: blocked numbers
        }
    }
}

/**
 * Every [n]th unanswered incoming call in a row, with the calls that led to it. An answered incoming call
 * starts the count again; outgoing calls do not touch it. [calls] are those of one shift.
 */
fun streaks(calls: List<Call>, n: Int): List<List<Call>> {
    val out = mutableListOf<List<Call>>()
    var run = mutableListOf<Call>()
    for (c in calls.sortedBy { it.time }) {
        if (c.kind == CallKind.ANSWERED) run = mutableListOf()
        else if (c.unanswered) {
            run += c
            if (run.size == n) {
                out += run
                run = mutableListOf()
            }
        }
    }
    return out
}

fun streakText(calls: List<Call>, late: Boolean) =
    "📵 " + (if (calls.size == 2) "مكالمتان متتاليتان بدون رد" else "${calls.size} مكالمات متتالية بدون رد") + "\n" +
        calls.joinToString("\n") { "${it.shownNumber} - ${it.at.arabicClock()}" } +
        if (late) "\n(وصلت متأخرة، والأوقات هي أوقات المكالمات يوم ${calls[0].at.toLocalDate()})" else ""

private fun length(seconds: Long) = "%d:%02d".format(Locale.US, seconds / 60, seconds % 60)

/** The calls of one work day. */
class DayReport(val date: LocalDate, calls: List<Call>) {
    private val sorted = calls.sortedBy { it.time }
    val answered = sorted.filter { it.kind == CallKind.ANSWERED }
    val unanswered = sorted.filter { it.unanswered }
    val outgoing = sorted.filter { it.kind == CallKind.OUTGOING }
    val incoming = answered.size + unanswered.size
    val calledBack = unanswered.count { callBack(it) != null }

    /** The best later call to that number: one that was picked up if there is one. */
    fun callBack(missed: Call): Call? = outgoing.filter { it.time > missed.time && it.sameNumber(missed) }.maxByOrNull { it.duration > 0 }

    fun document() = Document(summary("📞 تقرير المكالمات - $date", listOf(this)), listOf(
        Part("لم يُرد عليها (${unanswered.size})", listOf("الوقت", "الرقم", "الحالة", "معاودة الاتصال"), listOf(90, 145, 90, 190), unanswered.map { c ->
            val back = callBack(c)
            listOf(c.at.arabicClock(), c.shownNumber, if (c.kind == CallKind.REJECTED) "مرفوضة" else "فائتة", when {
                back == null -> "لم تتم"
                back.duration > 0 -> "تمت ${back.at.arabicClock()}"
                else -> "اتصلنا ${back.at.arabicClock()} ولم يرد"
            })
        }),
        Part("تم الرد عليها (${answered.size})", listOf("الوقت", "الرقم", "مدة المكالمة"), listOf(130, 210, 175),
            answered.map { listOf(it.at.arabicClock(), it.shownNumber, length(it.duration)) }),
    ).filter { it.rows.isNotEmpty() })
}

/** A table of the PDF. [widths] add up to 515 points. */
class Part(val title: String, val header: List<String>, val widths: List<Int>, val rows: List<List<String>>)

/** [summary] is both the message and the top of the PDF. */
class Document(val summary: String, val parts: List<Part>)

fun percent(part: Int, all: Int) = if (all == 0) 0 else Math.round(part * 100.0 / all).toInt()

private fun summary(title: String, days: List<DayReport>): String {
    val incoming = days.sumOf { it.incoming }
    val answered = days.sumOf { it.answered.size }
    return "$title\nالواردة: $incoming\n✅ تم الرد: $answered (${percent(answered, incoming)}%)\n❌ لم يُرد: ${days.sumOf { it.unanswered.size }}\n" +
        "↩️ لم يُرد عليها وتمت معاودة الاتصال: ${days.sumOf { it.calledBack }}\n📤 الصادرة: ${days.sumOf { it.outgoing.size }}"
}

private val DAYS = listOf("الإثنين", "الثلاثاء", "الأربعاء", "الخميس", "الجمعة", "السبت", "الأحد")

fun monthDocument(month: YearMonth, calls: Map<LocalDate, List<Call>>): Document {
    val days = calls.filterKeys { YearMonth.from(it) == month }.map { (d, list) -> DayReport(d, list) }.sortedBy { it.date }
    val first = days.firstOrNull()?.date
    return Document(summary("📞 تقرير مكالمات الشهر - $month", days) + if (first != null && first.dayOfMonth > 1) "\nأول يوم محفوظ: $first" else "", listOf(
        Part("أيام الشهر", listOf("اليوم", "الواردة", "تم الرد", "لم يُرد", "المعاودة", "نسبة الرد"), listOf(165, 70, 70, 70, 70, 70), days.map {
            listOf("${DAYS[it.date.dayOfWeek.value - 1]} ${it.date}", "${it.incoming}", "${it.answered.size}", "${it.unanswered.size}", "${it.calledBack}", "${percent(it.answered.size, it.incoming)}%")
        })).filter { it.rows.isNotEmpty() })
}

/** What an owner asked for by WhatsApp. Exactly one of the two is set. */
data class Wanted(val day: LocalDate? = null, val month: YearMonth? = null)

/**
 * Null for anything that is not a request, because the owners also chat with the shop.
 * [workDays] are the ones that have begun, the latest first.
 */
fun wanted(message: String, workDays: List<LocalDate>, today: LocalDate): Wanted? {
    val words = message.latinDigits().filter { it !in '\u064B'..'\u0652' && it != 'ـ' }
        .replace(Regex("[أإآ]"), "ا").replace('ة', 'ه').replace('ى', 'ي').replace(Regex("[.!؟?،,\"]"), " ").trim().split(Regex("\\s+"))
    if (words[0] !in setOf("تقرير", "التقرير")) return null
    val current = workDays.firstOrNull() ?: today
    return when (val rest = words.drop(1).joinToString(" ").removePrefix("مكالمات ").removePrefix("المكالمات ").removePrefix("يوم ")) {
        "", "اليوم", "المكالمات", "مكالمات", "يومي" -> Wanted(current)
        "امس", "البارح", "البارحه" -> Wanted(workDays.getOrNull(1) ?: current.minusDays(1))
        "الشهر", "شهر", "شهري", "الشهري", "هذا الشهر", "الشهر الحالي" -> Wanted(month = YearMonth.from(current))
        "الشهر الماضي", "الشهر السابق", "الشهر اللي فات", "الشهر الي فات" -> Wanted(month = YearMonth.from(current).minusMonths(1))
        else -> date(rest, today)?.let { Wanted(it) }
    }
}

/** 2026-12-20, 20/12/2026, or 20/12 for the last one there was. */
private fun date(text: String, today: LocalDate): LocalDate? {
    val n = Regex("""(\d{1,4})[-/](\d{1,2})(?:[-/](\d{1,4}))?""").matchEntire(text)?.groupValues?.drop(1)?.filter { it.isNotEmpty() }?.map { it.toInt() } ?: return null
    return try {
        when {
            n.size == 2 -> LocalDate.of(today.year, n[1], n[0]).let { if (it > today) it.minusYears(1) else it }
            n[0] > 31 -> LocalDate.of(n[0], n[1], n[2])
            else -> LocalDate.of(n[2], n[1], n[0])
        }.takeIf { it <= today }
    } catch (e: DateTimeException) { null }
}
