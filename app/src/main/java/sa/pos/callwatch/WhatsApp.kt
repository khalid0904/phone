package sa.pos.callwatch

import android.content.Context
import java.io.File
import kotlinx.coroutines.flow.MutableStateFlow
import sa.pos.wabridge.Listener
import sa.pos.wabridge.Wabridge

/** A direct message from an owner. An empty [text] was a voice message. */
class Incoming(val id: String, val from: String, val text: String, val at: Long)

/**
 * WhatsApp as a linked device. Messages from the numbers in [readers] are passed on; all others are dropped
 * unread inside the library. Nothing that arrives is kept.
 */
class WhatsApp(
    context: Context, private val readers: () -> List<String>, private val received: (Incoming) -> Unit,
    private val skipped: (String) -> Unit, private val changed: (String) -> Unit,
) : Listener {
    class State(val name: String, val detail: String = "") {
        val text get() = when (name) {
            "off", "unlinked" -> "غير مرتبط" + (if (detail.isEmpty()) "" else " ($detail)")
            "connecting" -> "جاري الاتصال"
            "connected" -> "متصل"
            "banned" -> "الرقم محظور مؤقتاً: $detail"
            "outdated" -> "إصدار المكتبة قديم ويحتاج تحديث التطبيق"
            else -> "غير متصل، وسيعاد الاتصال تلقائياً" + (if (detail.isEmpty()) "" else " ($detail)")
        }
    }

    val state = MutableStateFlow(State("off"))
    private val file = File(context.noBackupFilesDir, "whatsapp.db").path
    private var bridge: sa.pos.wabridge.Bridge? = null

    @Synchronized
    private fun open() = bridge ?: Wabridge.open(file, this).also { bridge = it }

    /** Called again and again: connects when there is a session and no connection. */
    fun keepConnected() {
        try {
            val b = open()
            b.setReaders(readers().joinToString(","))
            if (!b.isLinked) {
                if (state.value.name == "off") state.value = State("unlinked")
            } else if (state.value.name != "banned" && state.value.name != "outdated") b.connect()
        } catch (e: Exception) {
            state.value = State("disconnected", e.message.orEmpty())
        }
    }

    /** After a ban or an old version: start over by hand. */
    fun retry() {
        synchronized(this) { bridge?.close(); bridge = null }
        state.value = State("off")
        keepConnected()
    }

    val ready get() = bridge?.isReady == true
    val linked get() = open().isLinked

    fun send(to: String, key: String, text: String, pdf: File?) {
        val b = open()
        if (pdf != null && pdf.exists()) b.sendPDF(to, key, pdf.path, pdf.name, text) else b.sendText(to, key, text)
    }

    /** The code to type in WhatsApp on the phone that has [phone]. */
    fun pair(phone: String): String {
        val b = open()
        b.startPairing()
        return b.pairCode(phone)
    }
    fun cancelPairing() { bridge?.cancelPairing() }
    fun exists(phone: String) = open().exists(phone)
    fun unlink() = open().unlink()

    override fun onMessage(id: String, phone: String, text: String, at: Long) = received(Incoming(id, phone, text, at * 1000))
    override fun onSkip(reason: String) = skipped(reason)
    override fun onQR(code: String) {}
    override fun onState(name: String, detail: String) {
        state.value = State(name, detail)
        changed(name)
    }
}
