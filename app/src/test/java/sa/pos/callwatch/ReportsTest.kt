package sa.pos.callwatch

import java.time.LocalDate
import java.time.LocalDateTime
import java.time.YearMonth
import org.junit.Assert.*
import org.junit.Test

class ReportsTest {
    private val day = LocalDate.of(2026, 12, 24)
    private val shop = Hours(listOf(Period(16 * 60, 120)))
    private fun at(h: Int, m: Int = 0, d: LocalDate = day) = d.atTime(h, m).millis()
    private fun call(time: Long, kind: CallKind, number: String = "0500000001", seconds: Long = if (kind == CallKind.ANSWERED) 65 else 0) = Call(number, time, seconds, kind)

    @Test fun hours() {
        assertEquals(day, shop.dayOf(LocalDateTime.of(2026, 12, 25, 1, 59))); assertNull(shop.shiftAt(LocalDateTime.of(2026, 12, 25, 2, 0)))
        assertEquals(listOf(day, day.minusDays(1)), shop.workDays(LocalDateTime.of(2026, 12, 25, 1, 0)).take(2))
        assertEquals(day.minusDays(1), shop.workDays(day.atTime(15, 0)).first())
        assertEquals(day.minusDays(1), shop.copy(restDays = setOf(4)).workDays(day.atTime(20, 0)).first())
        val two = Hours(listOf(Period(660, 900), Period(1080, 120)), setOf(5)); assertEquals(two, Hours.decode(two.encode())); assertEquals(Hours(), Hours.decode(Hours().encode()))
        assertTrue(two.isValid()); assertFalse(Hours().isValid()); assertFalse(Hours(listOf(Period(600, 900), Period(800, 1000)))  .isValid()); assertFalse(Hours(listOf(Period(1200, 300), Period(240, 600))).isValid())
    }

    @Test fun requests() {
        val days = shop.workDays(day.plusDays(1).atTime(1, 0))
        fun w(s: String) = wanted(s, days, day.plusDays(1))
        for (s in listOf("تقرير", " التقرير. ", "تقرير اليوم", "تَقرير", "تقرير المكالمات")) assertEquals(s, Wanted(day), w(s))
        for (s in listOf("تقرير أمس", "تقرير امس", "تقرير البارح")) assertEquals(s, Wanted(day.minusDays(1)), w(s))
        for (s in listOf("تقرير الشهر", "تقرير شهري")) assertEquals(s, Wanted(month = YearMonth.of(2026, 12)), w(s))
        assertEquals(Wanted(month = YearMonth.of(2026, 11)), w("تقرير الشهر الماضي"))
        for (s in listOf("تقرير 2026-12-20", "تقرير ٢٠/١٢", "تقرير يوم 20/12/2026")) assertEquals(s, Wanted(LocalDate.of(2026, 12, 20)), w(s))
        assertEquals(Wanted(LocalDate.of(2025, 12, 31)), w("تقرير 31/12"))
        for (s in listOf("", "السلام عليكم", "وين تقرير", "تقرير المبيعات وين", "تقرير 32/13", "تقرير 2027-01-01", "تقريري")) assertEquals(s, null, w(s))
        assertEquals(Wanted(day), wanted("تقرير", emptyList(), day))
    }

    @Test fun dayReport() {
        val r = DayReport(day, listOf(call(at(17), CallKind.MISSED), call(at(17, 5), CallKind.REJECTED, "0500000002"), call(at(17, 6), CallKind.MISSED, ""),
            call(at(18), CallKind.OUTGOING, "+966500000001", 30), call(at(19), CallKind.ANSWERED), call(at(16), CallKind.OUTGOING, "0500000002")))
        assertEquals(listOf(4, 1, 3, 1), listOf(r.incoming, r.answered.size, r.unanswered.size, r.calledBack))
        val d = r.document(); assertTrue(d.summary, "✅ تم الرد: 1 (25%)" in d.summary)
        assertEquals(listOf("5:00 م", "0500000001", "فائتة", "تمت 6:00 م"), d.parts[0].rows[0]); assertEquals(listOf("5:06 م", "رقم مخفي", "فائتة", "لم تتم"), d.parts[0].rows[2])
        assertEquals("1:05", d.parts[1].rows[0][2]); assertTrue(DayReport(day, emptyList()).document().parts.isEmpty())
        assertTrue((d.parts + monthDocument(YearMonth.from(day), mapOf(day to listOf(call(at(17), CallKind.MISSED)))).parts).all { it.widths.sum() == 515 && it.widths.size == it.header.size && it.rows.all { r -> r.size == it.header.size } })
    }

    @Test fun monthReport() {
        val d = monthDocument(YearMonth.of(2026, 12), mapOf(day to listOf(call(at(17), CallKind.MISSED), call(at(18), CallKind.ANSWERED)), day.minusDays(1) to listOf(call(at(17, 0, day.minusDays(1)), CallKind.ANSWERED)), day.minusMonths(1) to listOf(call(1, CallKind.ANSWERED))))
        assertTrue(d.summary, "الواردة: 3" in d.summary && "67%" in d.summary && "أول يوم محفوظ: 2026-12-23" in d.summary); assertEquals(listOf("الخميس 2026-12-24", "2", "1", "1", "0", "50%"), d.parts[0].rows[1])
    }

    @Test fun unansweredInARow() {
        val m = CallKind.MISSED
        assertEquals(1, streaks(listOf(call(1, m), call(2, CallKind.OUTGOING), call(3, m), call(4, m)), 2).size); assertEquals(0, streaks(listOf(call(1, m), call(2, CallKind.ANSWERED), call(3, m)), 2).size)
        assertTrue("مكالمتان متتاليتان بدون رد" in streakText(listOf(call(at(17), m), call(at(18), m)), false))
    }

    @Test fun numbers() {
        assertEquals("966500000001", internationalNumber("٠٥٠ 000 0001")); assertEquals("966500000001", internationalNumber("+966 50 000 0001")); assertEquals("201000000000", internationalNumber("00201000000000")); assertNull(internationalNumber("0110000"))
        assertNull(Call.classify(6, 0)); assertEquals(CallKind.MISSED, Call.classify(1, 0))
    }
}
