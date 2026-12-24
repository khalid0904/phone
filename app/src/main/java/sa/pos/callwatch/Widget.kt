package sa.pos.callwatch

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.widget.RemoteViews
import java.time.LocalDateTime

/** Today's counts on the home screen. The system calls it after a reboot and every half hour, which also starts the app. */
class CallsWidget : AppWidgetProvider() {
    override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) {
        KeepAlive.wake(context)
        val pending = goAsync()
        Monitor.onWork({ pending.finish() }) { draw(context) }
    }

    companion object {
        /** Reads the database, so never on the main thread. */
        fun draw(c: Context) {
            val manager = AppWidgetManager.getInstance(c)
            val ids = manager.getAppWidgetIds(ComponentName(c, CallsWidget::class.java))
            if (ids.isEmpty()) return
            val r = Monitor.day(Monitor.today())
            val views = RemoteViews(c.packageName, R.layout.widget_calls).apply {
                setTextViewText(R.id.answered, "${r.answered.size}")
                setTextViewText(R.id.unanswered, "${r.unanswered.size}")
                setTextViewText(R.id.status, when {
                    !Monitor.canRead() -> "إذن سجل المكالمات غير ممنوح"
                    Monitor.settings.hours == null -> "حدد دوام المحل"
                    !Monitor.settings.linked -> "واتساب غير مرتبط"
                    else -> "آخر تحديث " + LocalDateTime.now(RIYADH).arabicClock()
                })
                setOnClickPendingIntent(R.id.card, PendingIntent.getActivity(c, 2, Intent(c, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE))
            }
            manager.updateAppWidget(ids, views)
        }
    }
}
