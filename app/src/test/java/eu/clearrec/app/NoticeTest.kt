package eu.clearrec.app

import eu.clearrec.app.play.PlaybackProblem
import eu.clearrec.app.record.FailReason
import eu.clearrec.app.storage.LocationProblem
import eu.clearrec.app.storage.StorageError
import org.junit.Assert.assertEquals
import org.junit.Test

class NoticeTest {
    private fun assertAllDifferent(notices: List<Notice>) =
        assertEquals(notices.size, notices.map { it.text().text }.toSet().size)

    @Test
    fun everyReasonHasItsOwnText() {
        assertAllDifferent(StorageError.entries.map { Notice.StorageFailed(it) } + FailReason.entries.map { Notice.RecordingFailed(it) })
        assertAllDifferent(PlaybackProblem.entries.map { Notice.NotPlayable("a", it) })
        assertAllDifferent(LocationProblem.entries.map { Notice.Location(it) })
        assertAllDifferent(Access.entries.map { Notice.PermissionMissing(it) })
    }

    @Test
    fun whereChoosingTheFolderHelpsItIsOffered() {
        val offered = StorageError.entries.filter { it.text().action == NoticeAction.CHOOSE_FOLDER }
        assertEquals(listOf(StorageError.NO_ACCESS, StorageError.LOCATION_GONE), offered)
        for (problem in LocationProblem.entries) {
            assertEquals(NoticeAction.CHOOSE_FOLDER, Notice.Location(problem).text().action)
        }
    }

    @Test
    fun missingPermissionsLeadToTheSettings() {
        for (access in Access.entries) {
            assertEquals(NoticeAction.APP_SETTINGS, Notice.PermissionMissing(access).text().action)
        }
        assertEquals(NoticeAction.APP_SETTINGS, Notice.RecordingFailed(FailReason.PERMISSION).text().action)
    }

    @Test
    fun afterAFailedNamingTheTitleSaysThatTheNameStays() {
        for (error in StorageError.entries - StorageError.NOT_FOUND) {
            val text = Notice.StorageFailed(error, keptName = "a").text()
            assertEquals(error.text().copy(title = R.string.not_renamed), text)
        }
    }

    @Test
    fun whatIsGoneDoesNotKeepItsName() {
        assertEquals(StorageError.NOT_FOUND.text(), Notice.StorageFailed(StorageError.NOT_FOUND, keptName = "a").text())
    }

    @Test
    fun recordingsThatWereNotTrimmedAreNamed() {
        assertEquals("a", Notice.NotTrimmed(listOf("a")).text().arg)
        assertEquals("a\nb", Notice.NotTrimmed(listOf("a", "b")).text().arg)
    }

    @Test
    fun rescuedRecordingsAreNamed() {
        assertEquals("a", Notice.Rescued(listOf("a")).text().arg)
        assertEquals("a\nb", Notice.Rescued(listOf("a", "b")).text().arg)
    }
}
