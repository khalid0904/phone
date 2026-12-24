package sa.pos.callwatch

import android.Manifest
import android.annotation.SuppressLint
import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.PowerManager
import android.provider.CallLog
import android.util.Log
import androidx.room.Room
import java.io.File
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.YearMonth
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.flow.MutableStateFlow

/** Reads the calls, decides what to tell the owners, and answers them. */
@SuppressLint("StaticFieldLeak") // application context only
object Monitor {
    private const val MINUTE = 60_000L
    private const val DAY = 24 * 60 * MINUTE
    private const val KEEP = 90 * DAY

    private lateinit var context: Context
    lateinit var settings: Settings
        private set
    lateinit var dao: CallsDao
        private set
    lateinit var whatsapp: WhatsApp
        private set
    /** Goes up after every round, so the screen can read the settings again. */
    val rounds = MutableStateFlow(0)
    /** The last request of an owner and what came of it, and the last message that was left alone. */
    val heard = MutableStateFlow("")
    val skipped = MutableStateFlow("")
    private val work = Executors.newSingleThreadExecutor()
    private val sender = Executors.newSingleThreadExecutor()
    private val queued = AtomicBoolean()
    private val sending = AtomicBoolean()

    fun init(app: Context) {
        context = app.applicationContext
        settings = Settings(context)
        dao = Room.databaseBuilder(context, CallsDb::class.java, "calls.db").addMigrations(CallsDb.FROM_1).build().dao()
        settings.readAgainOnce()
        whatsapp = WhatsApp(context, { settings.owners }, { m -> onWork { answer(m) } }, { reason ->
            skipped.value = clock() + when (reason) {
                "stranger" -> "، من رقم غير موجود في أرقام الملاك"
                "unknown" -> "، وواتساب أخفى رقم المرسل"
                else -> "، وتعذر فك تشفيرها. أعد إرسالها"
            }
        }) { state ->
            if (state == "connected") {
                settings.linked = true
                onWork { dao.tryAgain(); send() }
            }
        }
    }

    private fun clock() = LocalDateTime.now(RIYADH).arabicClock()
    fun canRead() = context.checkSelfPermission(Manifest.permission.READ_CALL_LOG) == PackageManager.PERMISSION_GRANTED

    /** Runs [block] on the one thread that touches the calls, with the phone awake. */
    fun onWork(done: () -> Unit = {}, block: () -> Unit) {
        val lock = context.getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "callwatch:work")
        lock.acquire(2 * MINUTE)
        work.execute {
            try { block() } catch (e: Exception) { Log.e("CallWatch", "work failed", e) } finally {
                rounds.value++
                if (lock.isHeld) lock.release()
                done()
            }
        }
    }

    fun now(done: () -> Unit = {}) {
        if (!queued.compareAndSet(false, true)) return done()
        onWork(done) {
            queued.set(false)
            try {
                collect()
                check()
                scheduleEnd()
            } finally {
                try { CallsWidget.draw(context) } catch (e: Exception) { Log.e("CallWatch", "widget failed", e) }
                send()
            }
        }
    }

    // Calls

    /** [all]: also for the days before today, for a correction. Otherwise older days keep what they had. */
    fun setHours(h: Hours, all: Boolean) = onWork {
        val first = settings.hours == null
        val now = LocalDateTime.now(RIYADH)
        val since = if (first || all) 0 else now.minusHours(5).toLocalDate().atTime(5, 0).millis()
        settings.hours = h
        settings.hoursSince = since
        settings.collected = 0
        settings.tellSince = System.currentTimeMillis()
        dao.remove(dao.between(since, Long.MAX_VALUE).filter { h.shiftAt(riyadh(it.time)) == null })
        now()
    }

    private fun collect() {
        val hours = settings.hours ?: return
        if (!canRead()) return
        val now = System.currentTimeMillis()
        val from = maxOf(now - KEEP, settings.hoursSince, settings.collected - 2 * DAY)
        val rows = mutableListOf<CallRow>()
        val names = mutableMapOf<String, String>()
        val columns = arrayOf(CallLog.Calls.NUMBER, CallLog.Calls.DATE, CallLog.Calls.DURATION, CallLog.Calls.TYPE, CallLog.Calls.CACHED_NAME)
        val cursor = context.contentResolver.query(CallLog.Calls.CONTENT_URI, columns, "${CallLog.Calls.DATE} >= ?", arrayOf("$from"), "${CallLog.Calls.DATE} ASC") ?: return
        cursor.use { c ->
            while (c.moveToNext()) {
                val kind = Call.classify(c.getInt(3), c.getLong(2)) ?: continue
                if (hours.shiftAt(riyadh(c.getLong(1))) == null) continue
                val number = c.getString(0).orEmpty().filter { it.isDigit() || it in "+*#" }
                rows += CallRow(number, c.getLong(1), kind.name, c.getLong(2))
                // Oldest first, so the newest name of a number is the one that stays
                val name = c.getString(4)?.trim().orEmpty()
                if (name.isNotEmpty() && numberKey(number).isNotEmpty()) names[numberKey(number)] = name.take(60)
            }
        }
        dao.put(rows)
        dao.phoneNames(names)
        settings.collected = now
    }

    private fun callsOf(from: LocalDate, to: LocalDate): Map<LocalDate, List<Call>> {
        val hours = settings.hours ?: Hours()
        return named(dao.between(from.atStartOfDay().millis(), to.plusDays(2).atStartOfDay().millis()))
            .groupBy { hours.dayOf(it.at) }.filterKeys { it in from..to }
    }

    private fun named(rows: List<CallRow>): List<Call> {
        val names = dao.names().associate { it.number to it.name }
        return rows.map { r -> r.call().let { it.copy(name = names[it.key].orEmpty()) } }
    }

    fun rename(number: String, name: String) = onWork { dao.rename(numberKey(number), name) }

    /** The last work day that is over. */
    private fun lastWhole(): LocalDate {
        val now = LocalDateTime.now(RIYADH)
        val day = today()
        val end = settings.hours?.shifts(day, day)?.maxOfOrNull { it.end }
        return if (end != null && end <= now) day else day.minusDays(1)
    }

    /** The work day that is running, or the last one. */
    fun today(): LocalDate = LocalDateTime.now(RIYADH).let { settings.hours?.workDays(it)?.firstOrNull() ?: it.minusHours(5).toLocalDate() }
    fun day(date: LocalDate) = DayReport(date, callsOf(date, date)[date].orEmpty())

    // Telling

    private fun check() {
        val hours = settings.hours ?: return
        if (!settings.linked || !canRead()) return
        val now = LocalDateTime.now(RIYADH)
        val shifts = hours.shifts(now.toLocalDate().minusDays(3), now.toLocalDate()).filter { it.start <= now }
        if (settings.alerts) for (s in shifts) {
            val calls = named(dao.between(s.start.millis(), s.end.millis()))
            for (run in streaks(calls, settings.streak)) {
                val last = run.last().time
                val age = System.currentTimeMillis() - last
                if (last < settings.tellSince || age > DAY) continue
                dao.queue("STREAK|${s.start}|$last", settings.owners, streakText(run, age > 10 * MINUTE), null, System.currentTimeMillis())
            }
        }
        if (settings.report) for ((date, day) in shifts.groupBy { it.date }) {
            // All shifts of the day, also one that has not begun yet
            val end = hours.shifts(date, date).maxOf { it.end }
            val due = reportTime(end, settings.reportAt, settings.reportDelay)
            if (day.isEmpty() || now < due || now > due.plusHours(20) || end.millis() < settings.tellSince) continue
            if (dao.known("REPORT|$date") == 0) queue("REPORT|$date", settings.owners, day(date).document(), "calls-$date")
        }
        cleanUp()
    }

    private fun queue(key: String, to: List<String>, d: Document, name: String) {
        // A folder of its own keeps the name that the owner sees clean.
        val file = File(File(context.filesDir, "reports/${System.currentTimeMillis()}"), "$name.pdf")
        Pdf.write(file, d)
        dao.queue(key, to, d.summary, file.path, System.currentTimeMillis())
    }

    private fun answer(m: Incoming) {
        if (m.from !in settings.owners || System.currentTimeMillis() - m.at > DAY / 2) return
        val hours = settings.hours
        val now = LocalDateTime.now(RIYADH)
        val w = wanted(m.text, hours?.workDays(now).orEmpty(), now.toLocalDate()) ?: return
        val key = "ASKED|${m.id}"
        if (dao.known(key) > 0) return
        heard.value = clock() + "، وجاري تجهيز الرد"
        fun say(text: String) = dao.queue(key, listOf(m.from), text, null, System.currentTimeMillis())
        try {
            when {
                hours == null -> say("حدد دوام المحل في تطبيق مراقب الاتصالات أولاً")
                !canRead() -> say("لا أستطيع قراءة سجل المكالمات. افتح تطبيق مراقب الاتصالات واسمح به")
                else -> {
                    collect()
                    val to = listOf(m.from)
                    val today = today()
                    // As far back as calls are kept, to know who is new
                    fun all() = callsOf(today.minusDays(90), today)
                    when (w) {
                        is Wanted.Day -> queue(key, to, day(w.date).document(), "calls-${w.date}")
                        is Wanted.Month -> queue(key, to, month(w.month), "calls-${w.month}")
                        is Wanted.Missed -> say(pendingText(day(w.date)))
                        is Wanted.Name -> { dao.rename(numberKey(w.number), w.name); say("✅ حُفظ الاسم: ${w.name} - ${w.number}") }
                        is Wanted.Who -> say(who(w.number, all()))
                        Wanted.Peaks -> queue(key, to, peaksDocument(today.minusDays(29), today, callsOf(today.minusDays(29), today)), "peaks-$today")
                        Wanted.Customers -> queue(key, to, customersDocument(today.minusDays(29), today, all()), "customers-$today")
                        Wanted.Compare -> say(comparison(lastWhole(), all()))
                        Wanted.Help -> say(HELP)
                    }
                }
            }
            heard.value = clock() + "، وتم تجهيز الرد"
        } catch (e: Exception) {
            Log.e("CallWatch", "report failed", e)
            heard.value = clock() + "، وتعذر تجهيز التقرير: ${e.message}"
            say("تعذر تجهيز التقرير. حاول مرة ثانية")
        }
        send()
    }

    private fun month(m: YearMonth) = monthDocument(m, callsOf(m.atDay(1).minusDays(90), m.atEndOfMonth()))

    private fun who(number: String, all: Map<LocalDate, List<Call>>): String {
        val calls = all.values.flatten().filter { it.key == numberKey(number) }.sortedBy { it.time }
        val name = dao.name(numberKey(number))?.name
        val last = calls.lastOrNull()
        return "🔎 $number\nالاسم: ${name ?: "غير محفوظ"}\n" + (if (last == null) "لا توجد له مكالمات محفوظة"
        else "الواردة منه: ${calls.count { it.kind != CallKind.OUTGOING }}، ولم يُرد: ${calls.count { it.unanswered }}\nآخر مكالمة: ${last.at.toLocalDate()} ${last.at.arabicClock()}") +
            (if (name == null) truecallerPage(number)?.let { "\n\nابحث عنه في تروكولر:\n$it\nثم احفظه: سم $number الاسم" }.orEmpty() else "")
    }

    fun sendToday() = onWork { collect(); queue("NOW|${System.currentTimeMillis()}", settings.owners, day(today()).document(), "calls-${today()}"); send() }
    fun sendTest() = onWork { dao.queue("TEST|${System.currentTimeMillis()}", settings.owners, "✅ رسالة تجريبية من مراقب الاتصالات. اكتب «تقرير» ويصلك تقرير اليوم.", null, System.currentTimeMillis()); send() }

    // WhatsApp, on a thread of its own because it waits for the network

    fun send() {
        if (!settings.linked || !sending.compareAndSet(false, true)) return
        val lock = context.getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "callwatch:send")
        lock.acquire(5 * MINUTE)
        sender.execute {
            sending.set(false)
            try {
                whatsapp.keepConnected()
                while (whatsapp.ready) {
                    val m = dao.next(System.currentTimeMillis()) ?: break
                    if (m.recipient !in settings.owners) { dao.drop(m.recipient); continue }
                    try {
                        whatsapp.send(m.recipient, m.key, m.text, m.file?.let(::File))
                        dao.sent(m.id, System.currentTimeMillis())
                    } catch (e: Exception) {
                        dao.failed(m.id, System.currentTimeMillis() + minOf(30L, 1L shl minOf(m.attempts, 5)) * MINUTE, e.message ?: "error")
                    }
                    Thread.sleep(2000)
                }
            } catch (e: Exception) {
                Log.e("CallWatch", "sending failed", e)
            } finally {
                if (lock.isHeld) lock.release()
            }
        }
    }

    fun unlink() {
        whatsapp.unlink()
        settings.linked = false
        rounds.value++
    }

    private fun cleanUp() {
        val before = System.currentTimeMillis() - KEEP
        dao.trim(before)
        dao.trimMessages(before)
        // A report is made again whenever it is asked for.
        File(context.filesDir, "reports").listFiles()?.filter { it.lastModified() < System.currentTimeMillis() - 7 * DAY }?.forEach { it.deleteRecursively() }
    }

    /** Wake up for the daily report. */
    private fun scheduleEnd() {
        val now = LocalDateTime.now(RIYADH)
        val at = settings.hours?.shifts(now.toLocalDate().minusDays(3), now.toLocalDate().plusDays(1))
            ?.map { reportTime(it.end, settings.reportAt, settings.reportDelay).plusSeconds(20) }?.filter { it > now }?.minOrNull()?.millis() ?: return
        val alarms = context.getSystemService(AlarmManager::class.java)
        val intent = PendingIntent.getBroadcast(context, 1, Intent(context, WakeReceiver::class.java), PendingIntent.FLAG_IMMUTABLE)
        if (Build.VERSION.SDK_INT < 31 || alarms.canScheduleExactAlarms()) try {
            return alarms.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, intent)
        } catch (e: SecurityException) { }
        alarms.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, intent)
    }
}
