package eu.clearrec.app.data

import android.content.Context
import android.net.Uri
import androidx.datastore.core.DataStore
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

private val Context.settings: DataStore<Preferences> by preferencesDataStore(
    name = "settings",
    // A damaged file would otherwise fail every action from then on.
    corruptionHandler = ReplaceFileCorruptionHandler { emptyPreferences() },
)
private val STORAGE_TREE_URI = stringPreferencesKey("storage_tree_uri")
private val OLD_RECORDINGS_CHECKED = longPreferencesKey("old_recordings_checked")

class Settings(private val context: Context) {
    /** The storage location the user chose; null for the default one. */
    val storageTreeUri: Flow<Uri?> = context.settings.data.map { it[STORAGE_TREE_URI]?.let(Uri::parse) }

    suspend fun setStorageTreeUri(uri: Uri?) {
        context.settings.edit {
            if (uri == null) it.remove(STORAGE_TREE_URI) else it[STORAGE_TREE_URI] = uri.toString()
        }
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
