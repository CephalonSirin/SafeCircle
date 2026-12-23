package app.safecircle

import android.content.Context
import androidx.room.AutoMigration
import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Index
import androidx.room.Insert
import kotlinx.coroutines.flow.Flow
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.sqlite.db.SupportSQLiteDatabase

/** One saved location. Stays on this phone only (app-private, excluded from backups) and is deleted after 30 days. */
@Entity(tableName = "fixes", indices = [Index("time")])
data class Fix(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val time: Long, // when the fix was taken, unix ms
    val lat: Double,
    val lon: Double,
    val accuracy: Float, // metres, -1 if unknown
)

@Dao
interface FixDao {
    @Insert suspend fun insert(fix: Fix)

    @Query("DELETE FROM fixes WHERE time < :before")
    suspend fun deleteBefore(before: Long): Int

    /** Newest first; none later than [until] (see [Retention.ahead]). */
    @Query("SELECT * FROM fixes WHERE time <= :until ORDER BY time DESC LIMIT :n")
    suspend fun latest(n: Int, until: Long = Long.MAX_VALUE): List<Fix>

    /** Oldest first, [from] to [until] (unix ms). */
    @Query("SELECT * FROM fixes WHERE time >= :from AND time < :until ORDER BY time")
    suspend fun between(from: Long, until: Long = Long.MAX_VALUE): List<Fix>

    @Query("DELETE FROM fixes")
    suspend fun clear()

    /** This phone's newest saved spot, again whenever one is saved. */
    @Query("SELECT * FROM fixes ORDER BY time DESC LIMIT 1")
    fun observeLatest(): Flow<Fix?>
}

/** A text waiting to be sent. Deleted only once Android confirms it went out; until then it is retried. */
@Entity(tableName = "outbox")
data class Outgoing(
    @PrimaryKey val id: String, // the message id inside the encrypted text
    val to: String,
    val text: String,
    val created: Long, // unix ms
    val lastTry: Long = 0, // unix ms, 0 = never tried
    @ColumnInfo(defaultValue = "0") val tries: Int = 0,
    @ColumnInfo(defaultValue = "C") val type: String = "C", // message type letter, so a newer check-in can replace older ones
    @ColumnInfo(defaultValue = "0") val via: Int = Outbox.DATA, // DATA: hidden data SMS first; TEXT: a normal text
    @ColumnInfo(defaultValue = "0") val sentAt: Long = 0, // DATA only: handed to the network (unix ms), waiting for its receipt
    @ColumnInfo(defaultValue = "") val person: String = "", // who it's for (People id; "" = the first person)
    @ColumnInfo(defaultValue = "0") val relayFirst: Boolean = false, // an SOS repeat: may wait for the internet first
)

@Dao
interface OutboxDao {
    @Insert(onConflict = OnConflictStrategy.IGNORE) suspend fun add(o: Outgoing)

    @Query("SELECT * FROM outbox ORDER BY created")
    suspend fun all(): List<Outgoing>

    @Query("UPDATE outbox SET lastTry = :time, tries = tries + 1 WHERE id = :id")
    suspend fun tried(id: String, time: Long)

    /** Signal is back: rows last tried before [before] skip the rest of their back-off. Rows still in flight are left alone. */
    @Query("UPDATE outbox SET lastTry = 0, tries = 0 WHERE lastTry < :before")
    suspend fun retryWaiting(before: Long)

    /** Only the newest check-in is worth sending after a long time offline. */
    @Query("DELETE FROM outbox WHERE type = :type")
    suspend fun dropType(type: String)

    @Query("DELETE FROM outbox WHERE id = :id")
    suspend fun sent(id: String)

    /** A hidden text handed to the network; its delivery receipt decides the rest. */
    @Query("UPDATE outbox SET sentAt = :time WHERE id = :id")
    suspend fun handedOver(id: String, time: Long)

    /** The hidden text wasn't confirmed: send it again, now, as a normal text. */
    @Query("UPDATE outbox SET via = 1, sentAt = 0, tries = 0, lastTry = 0 WHERE id = :id")
    suspend fun toText(id: String)

    @Query("DELETE FROM outbox WHERE created < :before")
    suspend fun expire(before: Long)

    /** A person was removed: nothing more goes to them. */
    @Query("DELETE FROM outbox WHERE person = :person")
    suspend fun dropPerson(person: String)

    /** The waiting rows, again whenever the outbox changes (Home's "waiting for signal"). */
    @Query("SELECT * FROM outbox")
    fun observe(): Flow<List<Outgoing>>
}

/** Ids of partner messages already handled, so a text delivered twice (or replayed) is only applied once. */
@Entity(tableName = "seen")
data class Seen(@PrimaryKey val id: String, val time: Long /* unix s, the message's own time */)

@Dao
interface SeenDao {
    @Query("SELECT EXISTS(SELECT 1 FROM seen WHERE id = :id)")
    suspend fun has(id: String): Boolean

    @Insert(onConflict = OnConflictStrategy.IGNORE) suspend fun add(s: Seen)

    @Query("DELETE FROM seen WHERE time < :before")
    suspend fun prune(before: Long)
}

/** One line of the History screen (see [History]). Keyed by message id; [time] is when it happened, unix ms. No coordinates. */
@Entity(tableName = "events")
data class Entry(
    @PrimaryKey val id: String,
    val time: Long,
    val outgoing: Boolean,
    val type: String,
    @ColumnInfo(defaultValue = "") val detail: String = "",
    @ColumnInfo(defaultValue = "") val who: String = "", // the person's name then ("" = from before circles: the first person)
)

@Dao
interface EntryDao {
    @Insert(onConflict = OnConflictStrategy.IGNORE) suspend fun add(e: Entry)

    @Query("SELECT * FROM events ORDER BY time DESC")
    fun observe(): Flow<List<Entry>>

    @Query("DELETE FROM events WHERE time < :before")
    suspend fun prune(before: Long)

    /** DEV ONLY: removes the Testing page's sample History (ids "dev-h-..."). */
    @Query("DELETE FROM events WHERE id LIKE 'dev-h-%'")
    suspend fun dropSample()
}

/**
 * One point of someone else's route, received over the internet (their trail, or their live view). On this phone
 * only, deleted after a week ([Trail.KEEP_S]), with that person, and with the location history. [time] unix s.
 */
@Entity(tableName = "trail", primaryKeys = ["person", "time"])
data class TrailPoint(val person: String, val time: Long, val lat: Double, val lon: Double)

@Dao
interface TrailDao {
    @Insert(onConflict = OnConflictStrategy.IGNORE) suspend fun add(points: List<TrailPoint>)

    @Query("DELETE FROM trail WHERE time < :before")
    suspend fun prune(before: Long)

    /** The last [seconds] of [person]'s route up to their newest point (however old that is: the last thing known of them must show). */
    @Query("SELECT * FROM trail WHERE person = :person AND time >= (SELECT MAX(time) FROM trail WHERE person = :person) - :seconds ORDER BY time")
    fun observeRecent(person: String, seconds: Long = 24 * 3600L): Flow<List<TrailPoint>>

    /** Oldest first, [from] to [until] (unix s). */
    @Query("SELECT * FROM trail WHERE person = :person AND time >= :from AND time < :until ORDER BY time")
    suspend fun between(person: String, from: Long, until: Long): List<TrailPoint>

    /** Everyone's newest point, again the moment a point arrives (Home's pins). */
    @Query("SELECT t.* FROM trail t JOIN (SELECT person, MAX(time) AS newest FROM trail GROUP BY person) n ON t.person = n.person AND t.time = n.newest")
    fun observeNewest(): Flow<List<TrailPoint>>

    @Query("DELETE FROM trail WHERE person = :person")
    suspend fun forget(person: String)

    @Query("DELETE FROM trail")
    suspend fun clear()
}

@Database(
    entities = [Fix::class, Outgoing::class, Seen::class, Entry::class, TrailPoint::class],
    version = 8,
    autoMigrations = [
        AutoMigration(from = 1, to = 2), AutoMigration(from = 2, to = 3), AutoMigration(from = 3, to = 4), AutoMigration(from = 4, to = 5),
        AutoMigration(from = 5, to = 6), AutoMigration(from = 6, to = 7), AutoMigration(from = 7, to = 8),
    ],
)
abstract class Db : RoomDatabase() {
    abstract fun fixes(): FixDao
    abstract fun outbox(): OutboxDao
    abstract fun seen(): SeenDao
    abstract fun events(): EntryDao
    abstract fun trail(): TrailDao

    companion object {
        @Volatile private var instance: Db? = null

        fun get(context: Context): Db = instance ?: synchronized(this) {
            instance ?: Room.databaseBuilder(context.applicationContext, Db::class.java, "safecircle.db")
                .addCallback(object : RoomDatabase.Callback() {
                    // Retention also on days nothing new is saved or received (a long pause, someone who stopped sharing their route).
                    override fun onOpen(db: SupportSQLiteDatabase) = Retention.sweep(System.currentTimeMillis()).forEach { (sql, before) -> db.execSQL(sql, arrayOf(before)) }
                })
                .build()
                .also { instance = it }
        }
    }
}

object Retention {
    const val KEEP_MS = 30L * 24 * 3600 * 1000

    fun cutoff(now: Long) = now - KEEP_MS

    /**
     * A saved fix later than this was made while the phone's clock was ahead, and doesn't count: nothing would be newer
     * until the clock caught up, so no location would be saved and an SOS would carry the old spot. (Never deleted: with
     * the clock set back by mistake, that would be the real history.) Ten minutes of slack, as satellite time and the
     * phone's clock may differ a little.
     */
    fun ahead(now: Long, fix: Long = 0) = maxOf(now, fix) + 10 * 60_000L

    /** What every database open deletes: own fixes and History lines after 30 days, received routes after [Trail.KEEP_S]. */
    fun sweep(now: Long) = listOf(
        "DELETE FROM fixes WHERE time < ?" to cutoff(now), // lang-ok: SQL
        "DELETE FROM events WHERE time < ?" to cutoff(now), // lang-ok: SQL
        "DELETE FROM trail WHERE time < ?" to now / 1000 - Trail.KEEP_S, // lang-ok: SQL
    )

    /** The location provider can hand back the same cached fix twice; only store fixes newer than the last one. */
    fun isNew(fixTime: Long, lastSaved: Long) = fixTime > lastSaved
}
