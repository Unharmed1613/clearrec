package eu.clearrec.app.data

import android.content.Context
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.Transaction
import androidx.room.Upsert

/** What the app remembers about a recording; [key] is its uri. */
@Entity
data class RecordingMeta(@PrimaryKey val key: String, val playbackPositionMs: Long)

/**
 * Where a recording in the trash came from; [key] is its uri in the trash of [location].
 * [originalName]: in the trash it may have got a number.
 * [sizeBytes] and [modified] tell whether that uri still means the same file; both are
 * [UNKNOWN] if the store could not tell.
 */
@Entity
data class TrashMeta(
    @PrimaryKey val key: String,
    val location: String,
    val originalFolder: String,
    val originalName: String,
    val trashedAt: Long,
    val sizeBytes: Long,
    val modified: Long,
) {
    companion object {
        const val UNKNOWN = -1L
    }
}

/** The storage location used last; a single row. */
@Entity
data class LastLocation(@PrimaryKey val id: Int, val location: String)

@Dao
abstract class MetaDao {
    @Query("SELECT * FROM RecordingMeta WHERE `key` = :key")
    abstract suspend fun get(key: String): RecordingMeta?

    @Upsert
    abstract suspend fun put(meta: RecordingMeta)

    @Query("DELETE FROM RecordingMeta WHERE `key` = :key")
    abstract suspend fun delete(key: String)

    /** Also drops what was known about an earlier file at [to]. */
    @Transaction
    open suspend fun rekey(from: String, to: String) {
        if (from == to) return
        val meta = get(from)
        delete(from)
        if (meta == null) delete(to) else put(meta.copy(key = to))
    }
}

@Dao
abstract class TrashDao {
    @Query("SELECT * FROM TrashMeta WHERE location = :location")
    abstract suspend fun inLocation(location: String): List<TrashMeta>

    @Query("SELECT * FROM TrashMeta WHERE `key` = :key")
    abstract suspend fun get(key: String): TrashMeta?

    @Upsert
    abstract suspend fun put(meta: TrashMeta)

    @Query("DELETE FROM TrashMeta WHERE `key` = :key")
    abstract suspend fun delete(key: String)

    @Query("SELECT location FROM LastLocation")
    protected abstract suspend fun lastLocation(): String?

    @Query("INSERT OR REPLACE INTO LastLocation (id, location) VALUES (0, :location)")
    protected abstract suspend fun setLastLocation(location: String)

    @Query("UPDATE TrashMeta SET trashedAt = :now WHERE location = :location")
    protected abstract suspend fun restartAges(location: String, now: Long)

    /**
     * To be called before the trash of [location] is trusted. Two locations can be the same
     * folder (default and chosen), so while another one was in use, a recording may have been
     * restored and deleted again. Its age then starts anew. [changed] enforces that.
     */
    @Transaction
    open suspend fun enter(location: String, now: Long, changed: Boolean) {
        if (!changed && lastLocation() == location) return
        restartAges(location, now)
        setLastLocation(location)
    }
}

@Database(entities = [RecordingMeta::class, TrashMeta::class, LastLocation::class], version = 1, exportSchema = true)
abstract class AppDb : RoomDatabase() {
    abstract fun meta(): MetaDao
    abstract fun trash(): TrashDao

    companion object {
        fun open(context: Context): AppDb =
            Room.databaseBuilder(context.applicationContext, AppDb::class.java, "recordings.db").build()
    }
}
