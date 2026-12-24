package eu.clearrec.app.data

import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.preferencesOf
import androidx.datastore.preferences.core.stringPreferencesKey
import eu.clearrec.app.core.SortOrder
import java.io.IOException
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class SettingsTest {
    private fun saved(order: String) = preferencesOf(stringPreferencesKey("sort_order") to order)

    @Test
    fun anUnknownOrderIsTheDefault() = runBlocking {
        assertEquals(listOf(SortOrder.NAME, SortOrder.DATE), flowOf(saved("NAME"), saved("?")).sortOrder().toList())
    }

    @Test
    fun settingsThatCannotBeReadGiveTheDefaultOrder() = runBlocking {
        assertEquals(listOf(SortOrder.DATE), flow<Preferences> { throw IOException("test") }.sortOrder().toList())
    }

    @Test
    fun otherErrorsAreNotHidden() {
        assertThrows(IllegalStateException::class.java) {
            runBlocking { flow<Preferences> { error("test") }.sortOrder().toList() }
        }
    }
}
