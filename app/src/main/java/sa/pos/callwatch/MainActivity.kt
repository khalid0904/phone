package sa.pos.callwatch

import android.Manifest
import android.annotation.SuppressLint
import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS
import android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : ComponentActivity() {
    private var refresh by mutableIntStateOf(0)
    private val ask = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { refresh++; wake() }

    private fun wake() { if (Monitor.settings.active) { KeepAlive.schedule(this); WatchService.start(this) } }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
                MaterialTheme(lightColorScheme(primary = Color(0xFFB3261E), secondaryContainer = Color(0xFFFFDAD6), surfaceContainerHighest = Color(0xFFF6EFEE))) {
                    Surface(Modifier.fillMaxSize()) { Box(Modifier.safeDrawingPadding()) { Screen() } }
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        refresh++
        wake()
    }

    private fun open(action: String, address: String) = try { startActivity(Intent(action, Uri.parse(address))) } catch (e: android.content.ActivityNotFoundException) { }

    @Composable
    private fun Part(title: String, content: @Composable ColumnScope.() -> Unit) = Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), Arrangement.spacedBy(8.dp)) { Text(title, fontWeight = FontWeight.Bold); content() }
    }

    @Composable
    private fun Toggle(label: String, value: Boolean, onChange: (Boolean) -> Unit) = Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.weight(1f))
        Switch(value, onChange)
    }

    @Composable
    private fun Field(label: String, value: String, modifier: Modifier = Modifier, wrong: Boolean = false, onChange: (String) -> Unit) = OutlinedTextField(value, onChange, modifier,
        label = { Text(label) }, isError = wrong, singleLine = true, textStyle = LocalTextStyle.current.copy(textDirection = TextDirection.Ltr))

    @Composable
    private fun Number(label: String, value: Int, range: IntRange, onSave: (Int) -> Unit) {
        var text by remember(value) { mutableStateOf("$value") }
        val n = text.latinDigits().trim().toIntOrNull()?.takeIf { it in range }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(text, { text = it }, Modifier.weight(1f), label = { Text(label) }, isError = n == null, singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
            Button({ onSave(n!!) }, enabled = n != null && n != value) { Text("حفظ") }
        }
    }

    @Composable
    private fun Count(label: String, n: Int, color: Color) = Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text("$n", style = MaterialTheme.typography.headlineMedium, color = color, fontWeight = FontWeight.Bold)
        Text(label)
    }

    @Composable
    private fun Screen() {
        val round by Monitor.rounds.collectAsState()
        val readable = remember(refresh, round) { Monitor.canRead() }
        val hours = remember(round) { Monitor.settings.hours }
        val linked = remember(round) { Monitor.settings.linked }
        Column(Modifier.imePadding().verticalScroll(rememberScrollState()).padding(16.dp), Arrangement.spacedBy(12.dp)) {
            Text("مراقب الاتصالات", style = MaterialTheme.typography.headlineSmall)
            val ready = readable && hours != null
            if (ready) Today()
            Permissions(readable)
            key(hours) { ShopHours(hours) }
            Link(linked)
            Telling()
            val widgets = remember { AppWidgetManager.getInstance(this@MainActivity) }
            if (widgets.isRequestPinAppWidgetSupported) Part("5. الويدجت") {
                Text("يعرض عدد المكالمات على الشاشة الرئيسية، ويساعد التطبيق يبقى شغّالاً بعد إعادة التشغيل.")
                Button({ widgets.requestPinAppWidget(ComponentName(this@MainActivity, CallsWidget::class.java), null, null) }) { Text("إضافة الويدجت للشاشة") }
            }
            Text("يُقرأ رقم المكالمة ووقتها ومدتها ونوعها فقط، في دوام المحل. ومعها الاسم إذا كان محفوظاً في الجوال. لا يُسجل الصوت. ومن واتساب تُقرأ رسائل أرقام الملاك فقط، ولا تُحفظ.",
                style = MaterialTheme.typography.bodySmall)
        }
    }

    @Composable
    private fun Today() {
        val round by Monitor.rounds.collectAsState()
        val report by produceState<DayReport?>(null, round) { value = withContext(Dispatchers.IO) { Monitor.day(Monitor.today()) } }
        val r = report ?: return
        var all by remember { mutableStateOf(false) }
        var naming by remember { mutableStateOf<Call?>(null) }
        Part("مكالمات ${r.date}") {
            Row(Modifier.fillMaxWidth(), Arrangement.SpaceEvenly) {
                Count("تم الرد", r.answered.size, Color(0xFF1B7F3B))
                Count("لم يُرد", r.unanswered.size, Color(0xFFC62828))
                Count("تمت المعاودة", r.calledBack, Color(0xFF1565C0))
            }
            val missed = remember(r) { pending(r) }
            Text(if (missed.isEmpty()) "لا توجد مكالمات تحتاج معاودة" else "تحتاج معاودة اتصال (${missed.size})", fontWeight = FontWeight.Bold)
            (if (all) missed else missed.take(5)).forEach { calls ->
                val c = calls.maxBy { it.time }
                HorizontalDivider()
                Text("❌ ${c.at.arabicClock()}  ${c.who}" + if (calls.size > 1) "  (${calls.size} مرات)" else "")
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton({ open(Intent.ACTION_DIAL, "tel:${c.number}") }) { Text("اتصال") }
                    TextButton({ naming = c }) { Text(if (c.name.isEmpty()) "حفظ اسم" else "تغيير الاسم") }
                    truecallerPage(c.number)?.let { page -> TextButton({ open(Intent.ACTION_VIEW, page) }) { Text("تروكولر") } }
                }
            }
            if (missed.size > 5) TextButton({ all = !all }) { Text(if (all) "عرض أقل" else "عرض الكل (${missed.size})") }
        }
        naming?.let { c ->
            var name by remember(c) { mutableStateOf(c.name) }
            AlertDialog({ naming = null }, { TextButton({ Monitor.rename(c.number, name.trim()); naming = null }, enabled = name.isNotBlank()) { Text("حفظ") } },
                dismissButton = { TextButton({ naming = null }) { Text("إلغاء") } }, title = { Text(c.shownNumber) },
                text = { OutlinedTextField(name, { name = it.take(60) }, label = { Text("الاسم") }, singleLine = true) })
        }
    }

    @SuppressLint("BatteryLife") // calls and requests would be missed otherwise
    @Composable
    private fun Permissions(readable: Boolean) = Part("1. الأذونات") {
        val exempt = remember(refresh) { getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(packageName) }
        Text(if (readable) "سجل المكالمات: مسموح" else "سجل المكالمات: غير مسموح")
        if (!readable) {
            Button({ ask.launch(listOfNotNull(Manifest.permission.READ_CALL_LOG,
                if (Build.VERSION.SDK_INT >= 33) Manifest.permission.POST_NOTIFICATIONS else null).toTypedArray()) }) { Text("السماح") }
            Text("إذا رفض الجوال بسبب «إعداد محظور»: افتح معلومات التطبيق، ثم القائمة ⋮، ثم السماح بالإعدادات المحظورة، وارجع هنا.")
            OutlinedButton({ startActivity(Intent(ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName"))) }) { Text("معلومات التطبيق") }
        }
        if (exempt) Text("البطارية: مستثنى")
        else Button({ startActivity(Intent(ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName"))) }) { Text("استثناء من توفير البطارية") }
    }

    @OptIn(ExperimentalLayoutApi::class)
    @Composable
    private fun ShopHours(saved: Hours?) = Part("2. دوام المحل") {
        val periods = remember { (saved?.periods ?: listOf(Period(16 * 60, 2 * 60))).map { formatClock(it.start) to formatClock(it.end) }.toMutableStateList() }
        var rest by remember { mutableStateOf(saved?.restDays.orEmpty()) }
        var allDay by remember { mutableStateOf(saved?.allDay == true) }
        var begin by remember { mutableStateOf(if (saved?.allDay == true) formatClock(saved.periods[0].start) else "6:00") }
        Toggle("المحل يعمل 24 ساعة", allDay) { allDay = it }
        if (allDay) {
            Field("يبدأ يوم العمل الساعة", begin, Modifier.fillMaxWidth(), parseClock(begin) == null) { begin = it }
            Text("تقرير كل يوم يشمل 24 ساعة من هذا الوقت.")
        } else {
        Text("اكتب الوقت بنظام 24 ساعة. مثلاً من 16:00 إلى 2:00")
        periods.forEachIndexed { i, (a, b) ->
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Field("من", a, Modifier.weight(1f), parseClock(a) == null) { periods[i] = it to b }
                Field("إلى", b, Modifier.weight(1f), parseClock(b) == null) { periods[i] = a to it }
                if (periods.size > 1) TextButton({ periods.removeAt(i) }) { Text("حذف") }
            }
        }
        TextButton({ periods.add("10:00" to "14:00") }) { Text("إضافة فترة ثانية") }
        }
        Text("أيام الإغلاق")
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            for ((n, name) in listOf(6 to "السبت", 7 to "الأحد", 1 to "الإثنين", 2 to "الثلاثاء", 3 to "الأربعاء", 4 to "الخميس", 5 to "الجمعة"))
                FilterChip(n in rest, { rest = if (n in rest) rest - n else rest + n }, { Text(name) })
        }
        val typed = if (allDay) listOf(parseClock(begin)?.let { Period(it, it) })
        else periods.map { (a, b) -> parseClock(a)?.let { s -> parseClock(b)?.let { e -> Period(s, e).takeIf { s != e } } } }
        val new = if (null in typed) null else Hours(typed.filterNotNull(), rest).takeIf { it.isValid() }
        fun save(all: Boolean) { Monitor.setHours(new!!, all); refresh++; KeepAlive.schedule(this@MainActivity); WatchService.start(this@MainActivity) }
        if (new == null) Text("تأكد من الأوقات، ومن عدم تداخل الفترات", color = MaterialTheme.colorScheme.error)
        else if (saved == null) Button({ save(true) }) { Text("حفظ") }
        else if (new != saved) {
            Text("دوام جديد من اليوم، أو تصحيح لكل الأيام السابقة؟")
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button({ save(false) }) { Text("من اليوم") }
                OutlinedButton({ save(true) }) { Text("لكل الأيام") }
            }
        }
    }

    @Composable
    private fun Link(linked: Boolean) {
        val state by Monitor.whatsapp.state.collectAsState()
        val heard by Monitor.heard.collectAsState()
        val skipped by Monitor.skipped.collectAsState()
        val messages by remember { Monitor.dao.messages() }.collectAsState(emptyList())
        var owners by remember { mutableStateOf(Monitor.settings.owners) }
        var phone by remember { mutableStateOf("") }
        var code by remember { mutableStateOf("") }
        var number by remember { mutableStateOf("") }
        var note by remember { mutableStateOf("") }
        var busy by remember { mutableStateOf(false) }
        var warning by remember { mutableStateOf(false) }
        var unlinking by remember { mutableStateOf(false) }
        val scope = rememberCoroutineScope()
        fun task(block: suspend () -> Unit) = scope.launch {
            busy = true
            note = ""
            try { block() } catch (e: Exception) { note = e.message ?: "تعذر التنفيذ" } finally { busy = false }
        }
        LaunchedEffect(state.name) { if (state.name == "connected") { code = ""; phone = ""; WatchService.start(this@MainActivity) } }
        val out = state.name == "unlinked" || state.name == "off" && !linked || code.isNotEmpty()

        Part("3. واتساب: ${state.text}") {
            if (note.isNotEmpty()) Text(note, color = MaterialTheme.colorScheme.error)
            if (out && code.isEmpty()) {
                Text("اكتب رقم واتساب الذي سيرسل التقارير، وهو الرقم الذي ستكتب له كلمة «تقرير».")
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Field("رقم الجوال", phone, Modifier.weight(1f)) { phone = it }
                    Button({ warning = true }, enabled = !busy && internationalNumber(phone) != null) { Text("طلب الكود") }
                }
            }
            if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            if (code.isNotEmpty()) {
                Text(code, style = MaterialTheme.typography.displaySmall.copy(textDirection = TextDirection.Ltr))
                Text("في واتساب: الأجهزة المرتبطة، ثم ربط جهاز، ثم «الربط برقم الهاتف بدلاً من ذلك»، واكتب الكود. أو اضغط إشعار واتساب إذا ظهر.")
                TextButton({ code = ""; Monitor.whatsapp.cancelPairing() }) { Text("إلغاء") }
            }
            if (!out) Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton({ unlinking = true }) { Text("إلغاء الربط") }
                if (state.name in listOf("banned", "outdated")) OutlinedButton({ task { withContext(Dispatchers.IO) { Monitor.whatsapp.retry() } } }) { Text("إعادة المحاولة") }
            }
            HorizontalDivider()
            Text("أرقام الملاك (3 كحد أقصى). يرد عليهم فقط ويتجاهل غيرهم")
            owners.forEach { o ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("+$o", Modifier.weight(1f), style = LocalTextStyle.current.copy(textDirection = TextDirection.Ltr))
                    TextButton({ owners = owners - o; Monitor.settings.owners = owners; Monitor.send() }) { Text("حذف") }
                }
            }
            if (owners.size < 3) Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Field("رقم المالك", number, Modifier.weight(1f)) { number = it }
                val n = internationalNumber(number)
                Button({
                    task {
                        if (Monitor.whatsapp.ready && !withContext(Dispatchers.IO) { Monitor.whatsapp.exists(n!!) }) note = "الرقم $n ليس عليه واتساب"
                        else { owners = owners + n!!; Monitor.settings.owners = owners; number = ""; Monitor.send() }
                    }
                }, enabled = !busy && n != null && n !in owners) { Text("إضافة") }
            }
            if (linked && owners.isNotEmpty()) {
                Button({ Monitor.sendTest() }) { Text("إرسال رسالة تجريبية") }
                Text("آخر طلب تقرير: " + heard.ifEmpty { "لم يصل أي طلب منذ تشغيل التطبيق" })
                if (skipped.isNotEmpty()) Text("آخر رسالة لم تُقرأ: $skipped", style = MaterialTheme.typography.bodySmall)
            }
            messages.filter { it.sentAt == null }.forEach { m ->
                Text("بانتظار الإرسال إلى +${m.recipient}: ${m.text.lineSequence().first()}" + (m.error?.let { " ($it)" } ?: ""), style = MaterialTheme.typography.bodySmall)
            }
        }
        if (warning) Ask("هذه الطريقة غير رسمية وغير معتمدة من واتساب، وقد يُحظر الرقم المرتبط. الأفضل ربط رقم ثانوي.", "فهمت، تابع", { warning = false }) {
            // Started from the screen, so that it stays while the code is typed in WhatsApp
            task {
                WatchService.start(this@MainActivity)
                code = withContext(Dispatchers.IO) { Monitor.whatsapp.pair(internationalNumber(phone)!!) }
            }
        }
        if (unlinking) Ask("إلغاء ربط واتساب؟ تتوقف التقارير والردود.", "إلغاء الربط", { unlinking = false }) { task { withContext(Dispatchers.IO) { Monitor.unlink() } } }
    }

    @Composable
    private fun Telling() = Part("4. التقارير والتنبيهات") {
        val s = Monitor.settings
        var version by remember { mutableIntStateOf(0) }
        key(version) {
            Text("اكتب للرقم المرتبط «الأوامر» لترى كل ما يمكن طلبه، مثل: تقرير، فائتة، الذروة، العملاء، مقارنة.")
            Toggle("تقرير يومي تلقائي", s.report) { s.report = it; version++ }
            if (s.report) Toggle("في وقت محدد", s.reportAt != null) { s.reportAt = if (it) 9 * 60 else null; version++; Monitor.now() }
            s.reportAt?.takeIf { s.report }?.let { at ->
                var text by remember { mutableStateOf(formatClock(at)) }
                val time = parseClock(text)
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Field("وقت التقرير، مثل 9:00 أو 21:00", text, Modifier.weight(1f), time == null) { text = it }
                    Button({ s.reportAt = time; version++; Monitor.now() }, enabled = time != null && time != at) { Text("حفظ") }
                }
                Text("يصل تقرير آخر يوم عمل انتهى قبل هذا الوقت.")
            }
            if (s.report && s.reportAt == null) Number("بعد نهاية الدوام بكم دقيقة", s.reportDelay, 1..600) { s.reportDelay = it; version++; Monitor.now() }
            Toggle("تنبيه عند مكالمات متتالية بدون رد", s.alerts) { s.alerts = it; version++ }
            if (s.alerts) Number("عدد المكالمات المتتالية", s.streak, 2..20) { s.streak = it; version++ }
            Toggle("رد فوري. يستهلك بطارية أكثر، وبدونه قد يتأخر الرد والجوال مقفل", s.instant) { s.instant = it; version++; if (s.active) WatchService.start(this@MainActivity) }
            Button({ Monitor.sendToday() }, enabled = s.linked && s.owners.isNotEmpty() && s.hours != null) { Text("إرسال تقرير اليوم الآن") }
        }
    }

    @Composable
    private fun Ask(text: String, action: String, onDismiss: () -> Unit, onConfirm: () -> Unit) = AlertDialog(onDismiss,
        { TextButton({ onDismiss(); onConfirm() }) { Text(action) } }, text = { Text(text) }, dismissButton = { TextButton(onDismiss) { Text("إلغاء") } })
}
