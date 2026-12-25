package eu.clearrec.app.data

import android.content.Context
import android.net.Uri
import androidx.datastore.core.DataStore
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import eu.clearrec.app.core.SortOrder
import java.io.IOException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

private val Context.settings: DataStore<Preferences> by preferencesDataStore(
    name = "settings",
    // A damaged file would otherwise fail every action from then on.
    corruptionHandler = ReplaceFileCorruptionHandler { emptyPreferences() },
)
private val STORAGE_TREE_URI = stringPreferencesKey("storage_tree_uri")
private val STORAGE_LOST = booleanPreferencesKey("storage_lost")
private val OLD_RECORDINGS_CHECKED = longPreferencesKey("old_recordings_checked")
private val SORT_ORDER = stringPreferencesKey("sort_order")

class Settings(private val context: Context) {
    /** The storage location the user chose; null for the default one. */
    val storageTreeUri: Flow<Uri?> = context.settings.data.map { it[STORAGE_TREE_URI]?.let(Uri::parse) }

    /** The chosen location can no longer be accessed, and the user does not know yet. */
    val isStorageLost: Flow<Boolean> = context.settings.data.map { it[STORAGE_LOST] == true }

    suspend fun forgetLostStorage() {
        context.settings.edit { it.remove(STORAGE_LOST) }
    }

    suspend fun setStorageTreeUri(uri: Uri?, isLost: Boolean = false) {
        context.settings.edit {
            if (isLost) it[STORAGE_LOST] = true else it.remove(STORAGE_LOST)
            if (uri == null) it.remove(STORAGE_TREE_URI) else it[STORAGE_TREE_URI] = uri.toString()
        }
    }

    /** How the list of recordings is sorted. */
    val sortOrder: Flow<SortOrder> = context.settings.data.sortOrder()

    suspend fun setSortOrder(order: SortOrder) {
        context.settings.edit { it[SORT_ORDER] = order.name }
    }

    /**
     * True only for the first call in this installation. That is told by its time, because the
     * settings may come from an old phone.
     */
    suspend fun firstCheckForOldRecordings(installedAt: Long): Boolean {
        if (context.settings.data.first()[OLD_RECORDINGS_CHECKED] == installedAt) return false
        context.settings.edit { it[OLD_RECORDINGS_CHECKED] = installedAt }
        return true
    }
}

/** The list is shown even if the settings cannot be read. */
internal fun Flow<Preferences>.sortOrder(): Flow<SortOrder> =
    catch { if (it is IOException) emit(emptyPreferences()) else throw it }
        .map { data -> SortOrder.entries.firstOrNull { it.name == data[SORT_ORDER] } ?: SortOrder.DATE }
