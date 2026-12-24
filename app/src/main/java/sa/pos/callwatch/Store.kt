package sa.pos.callwatch

import android.content.Context
import androidx.room.*
import kotlinx.coroutines.flow.Flow

@Entity(primaryKeys = ["number", "time"], indices = [Index("time")])
data class CallRow(val number: String, val time: Long, val kind: String, val duration: Long) {
    fun call() = Call(number, time, duration, CallKind.valueOf(kind))
}

/** One WhatsApp message to one number. An empty [recipient] means nobody was set up at the time. */
@Entity(indices = [Index("key", "recipient", unique = true)])
data class Message(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val key: String, val recipient: String, val createdAt: Long, val text: String, val file: String? = null,
    val sentAt: Long? = null, val attempts: Int = 0, val nextTry: Long = 0, val error: String? = null,
)

@Dao
abstract class CallsDao {
    // An entry can change after it was first read.
    @Insert(onConflict = OnConflictStrategy.REPLACE) abstract fun put(rows: List<CallRow>)
    @Query("SELECT * FROM CallRow WHERE time >= :from AND time < :to ORDER BY time") abstract fun between(from: Long, to: Long): List<CallRow>
    @Query("SELECT * FROM CallRow WHERE time >= :from ORDER BY time DESC") abstract fun since(from: Long): Flow<List<CallRow>>
    @Query("DELETE FROM CallRow WHERE time < :before") abstract fun trim(before: Long)
    @Delete abstract fun remove(rows: List<CallRow>)

    @Insert(onConflict = OnConflictStrategy.IGNORE) abstract fun add(m: Message): Long
    @Query("SELECT COUNT(*) FROM Message WHERE `key` = :key") abstract fun known(key: String): Int
    /** Keys are stored once, so nothing is told twice. */
    @Transaction
    open fun queue(key: String, recipients: List<String>, text: String, file: String?, at: Long) {
        if (known(key) == 0) for (to in recipients.ifEmpty { listOf("") }) add(Message(0, key, to, at, text, file))
    }
    @Query("SELECT * FROM Message WHERE sentAt IS NULL AND recipient != '' AND nextTry <= :now ORDER BY id LIMIT 1") abstract fun next(now: Long): Message?
    @Query("UPDATE Message SET sentAt = :at, error = NULL WHERE id = :id") abstract fun sent(id: Long, at: Long)
    @Query("UPDATE Message SET attempts = attempts + 1, nextTry = :next, error = :error WHERE id = :id") abstract fun failed(id: Long, next: Long, error: String)
    @Query("UPDATE Message SET nextTry = 0 WHERE sentAt IS NULL") abstract fun tryAgain()
    @Query("DELETE FROM Message WHERE sentAt IS NULL AND recipient = :to") abstract fun drop(to: String)
    @Query("DELETE FROM Message WHERE createdAt < :before") abstract fun trimMessages(before: Long)
    @Query("SELECT * FROM Message WHERE recipient != '' ORDER BY id DESC LIMIT 5") abstract fun messages(): Flow<List<Message>>
}

@Database(entities = [CallRow::class, Message::class], version = 1, exportSchema = false)
abstract class CallsDb : RoomDatabase() {
    abstract fun dao(): CallsDao
}

class Settings(context: Context) {
    private val prefs = context.getSharedPreferences("settings", Context.MODE_PRIVATE)
    private fun set(name: String, v: Long) = prefs.edit().putLong(name, v).apply()
    private fun set(name: String, v: Int) = prefs.edit().putInt(name, v).apply()
    private fun set(name: String, v: Boolean) = prefs.edit().putBoolean(name, v).apply()
    private fun set(name: String, v: String) = prefs.edit().putString(name, v).apply()

    /** The shop's hours; null until they are set. Calls outside them are never kept. */
    var hours: Hours?
        get() = prefs.getString("hours", null)?.let(Hours::decode)
        set(v) = set("hours", v!!.encode())
    /** Calls before this were kept under older hours and are not looked at again. */
    var hoursSince get() = prefs.getLong("hoursSince", 0); set(v) = set("hoursSince", v)
    /** Up to when the call log was read, or 0 to read all of it. */
    var collected get() = prefs.getLong("collected", 0); set(v) = set("collected", v)
    /** Nothing that ended before this is told about. */
    var tellSince get() = prefs.getLong("tellSince", 0); set(v) = set("tellSince", v)

    var linked get() = prefs.getBoolean("linked", false); set(v) = set("linked", v)
    var owners: List<String>
        get() = prefs.getString("owners", "")!!.split(',').filter { it.isNotEmpty() }
        set(v) = set("owners", v.take(3).joinToString(","))

    var report get() = prefs.getBoolean("report", true); set(v) { if (v) tellSince = System.currentTimeMillis(); set("report", v) }
    var reportDelay get() = prefs.getInt("reportDelay", 5); set(v) = set("reportDelay", v)
    var alerts get() = prefs.getBoolean("alerts", true); set(v) { if (v) tellSince = System.currentTimeMillis(); set("alerts", v) }
    var streak get() = prefs.getInt("streak", 2); set(v) { tellSince = System.currentTimeMillis(); set("streak", v) }
    /** Keep the phone's processor on, so that a request is answered at once. */
    var instant get() = prefs.getBoolean("instant", true); set(v) = set("instant", v)

    val active get() = hours != null || linked
}
