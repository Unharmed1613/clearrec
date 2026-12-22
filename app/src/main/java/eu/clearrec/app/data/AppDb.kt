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
 * [sizeBytes] and [modified] tell whether that uri still means the same file.
 */
@Entity
data class TrashMeta(
    @PrimaryKey val key: String,
    val location: String,
    val originalFolder: String,
    val trashedAt: Long,
    val sizeBytes: Long,
    val modified: Long,
)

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
interface TrashDao {
    @Query("SELECT * FROM TrashMeta WHERE location = :location")
    suspend fun inLocation(location: String): List<TrashMeta>

    @Query("SELECT * FROM TrashMeta WHERE `key` = :key")
    suspend fun get(key: String): TrashMeta?

    @Upsert
    suspend fun put(meta: TrashMeta)

    @Query("DELETE FROM TrashMeta WHERE `key` = :key")
    suspend fun delete(key: String)
}

@Database(entities = [RecordingMeta::class, TrashMeta::class], version = 1, exportSchema = false)
abstract class AppDb : RoomDatabase() {
    abstract fun meta(): MetaDao
    abstract fun trash(): TrashDao

    companion object {
        fun open(context: Context): AppDb =
            Room.databaseBuilder(context.applicationContext, AppDb::class.java, "clearrec.db").build()
    }
}
