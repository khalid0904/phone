package sa.pos.callwatch

import java.time.DateTimeException
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.YearMonth
import java.util.Locale

enum class CallKind { ANSWERED, MISSED, REJECTED, OUTGOING }

/** [time] is when it rang, in epoch milliseconds; [duration] is in seconds. */
data class Call(val number: String, val time: Long, val duration: Long, val kind: CallKind, val name: String = "") {
    val unanswered get() = kind == CallKind.MISSED || kind == CallKind.REJECTED
    val at: LocalDateTime get() = riyadh(time)
    val shownNumber get() = number.ifEmpty { "رقم مخفي" }
    val who get() = if (name.isEmpty()) shownNumber else "$name - $shownNumber"
    val key get() = numberKey(number)

    fun sameNumber(other: Call) = key.isNotEmpty() && key == other.key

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

/** The same for 0500000001 and +966500000001. Empty for a hidden number. */
fun numberKey(number: String) = number.latinDigits().filter { it.isDigit() }.takeLast(9).takeIf { it.length >= 3 }.orEmpty()

/** The number's own page at Truecaller, for someone to look at. Only for Saudi numbers. */
fun truecallerPage(number: String) = internationalNumber(number)?.takeIf { it.startsWith("966") && it.length == 12 }?.let { "https://www.truecaller.com/search/sa/0${it.drop(3)}" }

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
        calls.joinToString("\n") { "${it.who} - ${it.at.arabicClock()}" } +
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
        Part("لم يُرد عليها (${unanswered.size})", listOf("الوقت", "الرقم", "الحالة", "معاودة الاتصال"), listOf(75, 210, 70, 160), unanswered.map { c ->
            val back = callBack(c)
            listOf(c.at.arabicClock(), c.who, if (c.kind == CallKind.REJECTED) "مرفوضة" else "فائتة", when {
                back == null -> "لم تتم"
                back.duration > 0 -> "تمت ${back.at.arabicClock()}"
                else -> "اتصلنا ${back.at.arabicClock()} ولم يرد"
            })
        }),
        Part("تم الرد عليها (${answered.size})", listOf("الوقت", "الرقم", "مدة المكالمة"), listOf(100, 280, 135),
            answered.map { listOf(it.at.arabicClock(), it.who, length(it.duration)) }),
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
    val before = calls.filterKeys { it < month.atDay(1) }.values.flatten()
    val now = days.flatMap { it.answered + it.unanswered }
    return Document(summary("📞 تقرير مكالمات الشهر - $month", days) + "\n" + customersLine(now, before) + if (first != null && first.dayOfMonth > 1) "\nأول يوم محفوظ: $first" else "", listOf(
        Part("أيام الشهر", listOf("اليوم", "الواردة", "تم الرد", "لم يُرد", "المعاودة", "نسبة الرد"), listOf(165, 70, 70, 70, 70, 70), days.map {
            listOf("${name(it.date)} ${it.date}", "${it.incoming}", "${it.answered.size}", "${it.unanswered.size}", "${it.calledBack}", "${percent(it.answered.size, it.incoming)}%")
        }), customersPart(now)).plus(peakParts(now)).filter { it.rows.isNotEmpty() })
}

private fun name(d: LocalDate) = DAYS[d.dayOfWeek.value - 1]

// Peaks

private fun hour(h: Int) = LocalDateTime.of(2000, 1, 1, h, 0).arabicClock().replace(":00", "")

/** [incoming] are only answered and unanswered calls. */
private fun peakParts(incoming: List<Call>): List<Part> {
    fun rows(groups: Map<Int, List<Call>>, label: (Int) -> String) = groups.map { (k, c) ->
        val missed = c.count { it.unanswered }
        listOf(label(k), "${c.size}", "$missed", "${percent(missed, c.size)}%")
    }
    val head = listOf("الواردة", "لم يُرد", "نسبة الفائت")
    return listOf(
        Part("الساعات", listOf("الساعة") + head, listOf(170, 115, 115, 115), rows(incoming.groupBy { it.at.hour }.toSortedMap()) { "${hour(it)} - ${hour((it + 1) % 24)}" }),
        Part("أيام الأسبوع", listOf("اليوم") + head, listOf(170, 115, 115, 115), rows(incoming.groupBy { it.at.minusHours(5).dayOfWeek.value }.toSortedMap()) { DAYS[it - 1] }))
}

fun peaksDocument(from: LocalDate, to: LocalDate, calls: Map<LocalDate, List<Call>>): Document {
    val incoming = calls.values.flatten().filter { it.kind != CallKind.OUTGOING }
    val hours = incoming.groupBy { it.at.hour }
    fun top(list: Map<Int, Int>) = list.entries.filter { it.value > 0 }.sortedByDescending { it.value }.take(3).joinToString("، ") { "${hour(it.key)} (${it.value})" }.ifEmpty { "لا يوجد" }
    return Document("📊 أوقات الذروة - من $from إلى $to\nالواردة: ${incoming.size}\nأكثر الساعات اتصالاً: ${top(hours.mapValues { it.value.size })}\n" +
        "❌ أكثر الساعات فائتة: ${top(hours.mapValues { (_, c) -> c.count { it.unanswered } })}", peakParts(incoming).filter { it.rows.isNotEmpty() })
}

// Customers

private fun customersLine(now: List<Call>, before: List<Call>): String {
    val old = before.map { it.key }.toSet()
    val all = now.map { it.key }.filter { it.isNotEmpty() }.toSet()
    return "👥 أرقام مختلفة: ${all.size}" + if (before.isEmpty()) "" else "، منها جديدة: ${all.count { it !in old }}"
}

private fun customersPart(incoming: List<Call>) = Part("أكثر العملاء اتصالاً", listOf("العميل", "الواردة", "لم يُرد", "آخر اتصال"), listOf(230, 75, 75, 135),
    incoming.filter { it.key.isNotEmpty() }.groupBy { it.key }.values.sortedWith(compareByDescending<List<Call>> { it.size }.thenByDescending { c -> c.maxOf { it.time } }).take(30).map { c ->
        val last = c.maxBy { it.time }
        listOf(last.who, "${c.size}", "${c.count { it.unanswered }}", "${last.at.toLocalDate()} ${last.at.arabicClock()}")
    })

/** [calls] from [from] on are what is shown; those before it only tell who is new. */
fun customersDocument(from: LocalDate, to: LocalDate, calls: Map<LocalDate, List<Call>>): Document {
    fun incoming(f: (LocalDate) -> Boolean) = calls.filterKeys(f).values.flatten().filter { it.kind != CallKind.OUTGOING }
    val now = incoming { it in from..to }
    return Document("👥 أكثر العملاء اتصالاً - من $from إلى $to\nالواردة: ${now.size}\n" + customersLine(now, incoming { it < from }), listOf(customersPart(now)).filter { it.rows.isNotEmpty() })
}

// Comparison

/** [last] is the last work day that is over. Equal numbers of days are compared, so a running month is not at a loss. */
fun comparison(last: LocalDate, calls: Map<LocalDate, List<Call>>): String {
    val kept = calls.filterValues { it.isNotEmpty() }.keys.minOrNull()
    fun block(title: String, now: Pair<LocalDate, LocalDate>, old: Pair<LocalDate, LocalDate>): String {
        val head = "*$title*\nمن ${now.first} إلى ${now.second}\nمقابل ${old.first} إلى ${old.second}\n"
        if (kept == null || kept > old.first) return head + "لا توجد مكالمات محفوظة كافية للمقارنة" + if (kept == null) "" else ". أول يوم محفوظ: $kept"
        fun days(p: Pair<LocalDate, LocalDate>) = calls.filterKeys { it in p.first..p.second }.map { (d, c) -> DayReport(d, c) }
        val a = days(now)
        val b = days(old)
        fun line(label: String, unit: String, f: (List<DayReport>) -> Int): String {
            val x = f(a)
            val y = f(b)
            val change = if (x == y) "بدون تغيير" else (if (x > y) "🔺 زادت " else "🔻 نقصت ") + if (unit == "%") "${Math.abs(x - y)} نقطة" else if (y == 0) "من صفر" else "${percent(Math.abs(x - y), y)}%"
            return "$label: $x$unit، وكانت $y$unit ($change)"
        }
        return head + listOf(line("الواردة", "") { d -> d.sumOf { it.incoming } }, line("لم يُرد", "") { d -> d.sumOf { it.unanswered.size } },
            line("نسبة الرد", "%") { d -> percent(d.sumOf { it.answered.size }, d.sumOf { it.incoming }) }, line("المعاودة", "") { d -> d.sumOf { it.calledBack } }).joinToString("\n")
    }
    val start = last.withDayOfMonth(1)
    val oldStart = start.minusMonths(1)
    val whole = last == YearMonth.from(last).atEndOfMonth()
    val oldEnd = if (whole) start.minusDays(1) else minOf(oldStart.plusDays(last.dayOfMonth - 1L), start.minusDays(1))
    return "📈 المقارنة\n\n" + block("آخر 7 أيام", last.minusDays(6) to last, last.minusDays(13) to last.minusDays(7)) + "\n\n" + block("الشهر", start to last, oldStart to oldEnd)
}

// Unanswered

/** The callers of [r] whom nobody called back and who did not get through later either, the latest first. */
fun pending(r: DayReport): List<List<Call>> = r.unanswered.filter { it.key.isNotEmpty() }.groupBy { it.key }.values
    .filter { c -> c.maxBy { it.time }.let { last -> r.callBack(last) == null && r.answered.none { it.time > last.time && it.sameNumber(last) } } }
    .sortedByDescending { c -> c.maxOf { it.time } }

fun pendingText(r: DayReport): String {
    val list = pending(r)
    val hidden = r.unanswered.count { it.key.isEmpty() }
    val tail = if (hidden > 0) "\n\nومنها $hidden من رقم مخفي" else ""
    if (list.isEmpty()) return "✅ لا توجد مكالمات تحتاج معاودة - ${r.date}$tail"
    return "📵 تحتاج معاودة اتصال (${list.size}) - ${r.date}\nاضغط الرقم للاتصال\n\n" + list.take(50).joinToString("\n\n") { c ->
        val last = c.maxBy { it.time }
        (if (last.name.isEmpty()) "" else "*${last.name}*\n") + (internationalNumber(last.number)?.let { "+$it" } ?: last.number) + "\nآخر اتصال ${last.at.arabicClock()}" + if (c.size > 1) "، اتصل ${c.size} مرات" else ""
    } + (if (list.size > 50) "\n\nو${list.size - 50} غيرهم في التقرير" else "") + tail
}

const val HELP = "اكتب واحدة من هذه:\n\n• تقرير، أو تقرير أمس، أو تقرير 20/12\n• تقرير الشهر، أو تقرير الشهر الماضي\n• فائتة: من يحتاج معاودة اتصال\n• الذروة: أكثر الأوقات اتصالاً\n• العملاء: أكثرهم اتصالاً\n• مقارنة: الأسبوع والشهر مع ما قبلهما\n" +
    "• مين 05xxxxxxxx: اسم الرقم ومكالماته\n• سم 05xxxxxxxx أبو محمد: حفظ اسم"

/** What an owner asked for by WhatsApp. */
sealed interface Wanted {
    data class Day(val date: LocalDate) : Wanted
    data class Month(val month: YearMonth) : Wanted
    data class Missed(val date: LocalDate) : Wanted
    data class Name(val number: String, val name: String) : Wanted
    data class Who(val number: String) : Wanted
    data object Peaks : Wanted
    data object Customers : Wanted
    data object Compare : Wanted
    data object Help : Wanted
}

private fun plain(s: String) = s.filter { it !in '\u064B'..'\u0652' && it != 'ـ' }.replace(Regex("[أإآ]"), "ا").replace('ة', 'ه').replace('ى', 'ي').replace('ئ', 'ي')

/**
 * Null for anything that is not a request, because the owners also chat with the shop.
 * [workDays] are the ones that have begun, the latest first.
 */
fun wanted(message: String, workDays: List<LocalDate>, today: LocalDate): Wanted? {
    val current = workDays.firstOrNull() ?: today
    val yesterday = workDays.getOrNull(1) ?: current.minusDays(1)
    Regex("""\s*(\S+)\s+(\+?[\d][\d ]{6,18}\d)\s*(.*)""").matchEntire(message.latinDigits().replace('\n', ' '))?.destructured?.let { (word, number, name) ->
        if (internationalNumber(number) != null) when (plain(word)) {
            "سم", "سمي", "سمه", "اسم" -> if (name.isNotBlank()) return Wanted.Name(number, name.trim().take(60))
            "مين", "من" -> if (name.isBlank() || name.trim() in setOf("؟", "?")) return Wanted.Who(number)
        }
    }
    val words = plain(message.latinDigits()).replace(Regex("[.!؟?،,\"]"), " ").trim().split(Regex("\\s+"))
    val rest = words.drop(1).joinToString(" ")
    when (words.joinToString(" ")) {
        "الذروه", "ذروه", "اوقات الذروه", "وقت الذروه" -> return Wanted.Peaks
        "العملاء", "اكثر العملاء", "اكثر العملاء اتصالا", "اكثر المتصلين" -> return Wanted.Customers
        "مقارنه", "المقارنه" -> return Wanted.Compare
        "الاوامر", "اوامر" -> return Wanted.Help
    }
    if (words[0] in setOf("فايته", "الفايته")) return when (rest) {
        "", "اليوم" -> Wanted.Missed(current)
        "امس", "البارح", "البارحه" -> Wanted.Missed(yesterday)
        else -> null
    }
    if (words[0] !in setOf("تقرير", "التقرير")) return null
    return when (val which = rest.removePrefix("مكالمات ").removePrefix("المكالمات ").removePrefix("يوم ")) {
        "", "اليوم", "المكالمات", "مكالمات", "يومي" -> Wanted.Day(current)
        "امس", "البارح", "البارحه" -> Wanted.Day(yesterday)
        "الشهر", "شهر", "شهري", "الشهري", "هذا الشهر", "الشهر الحالي" -> Wanted.Month(YearMonth.from(current))
        "الشهر الماضي", "الشهر السابق", "الشهر اللي فات", "الشهر الي فات" -> Wanted.Month(YearMonth.from(current).minusMonths(1))
        else -> date(which, today)?.let { Wanted.Day(it) }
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
