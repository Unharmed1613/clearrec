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
        assertEquals(listOf("a"), Notice.NotTrimmed(listOf("a")).text().args)
        assertEquals(listOf("a\nb"), Notice.NotTrimmed(listOf("a", "b")).text().args)
    }

    @Test
    fun rescuedRecordingsAreNamed() {
        assertEquals(listOf("a"), Notice.Rescued(listOf("a"), bySystem = false).text().args)
        assertEquals(listOf("a\nb"), Notice.Rescued(listOf("a", "b"), bySystem = false).text().args)
    }

    @Test
    fun ifAndroidEndedARecordingTheSettingsAreOffered() {
        for (names in listOf(listOf("a"), listOf("a", "b"))) {
            val plain = Notice.Rescued(names, bySystem = false).text()
            assertEquals(null, plain.action)
            assertEquals(null, plain.reason)
            assertEquals(
                plain.copy(action = NoticeAction.APP_SETTINGS, reason = R.string.rescued_by_system),
                Notice.Rescued(names, bySystem = true).text(),
            )
        }
    }

    @Test
    fun ifSomeOfSeveralFailedItIsSaidHowManyAndWhy() {
        val text = Notice.SomeFailed(1, 5, StorageError.NOT_FOUND).text()
        assertEquals(R.string.some_failed, text.text)
        assertEquals(listOf<Any>(1, 5), text.args)
        assertEquals(R.string.storage_not_found, text.reason)
        assertEquals(null, text.action)
        assertEquals(NoticeAction.CHOOSE_FOLDER, Notice.SomeFailed(4, 5, StorageError.LOCATION_GONE).text().action)
    }

    @Test
    fun onlyIfAllFailedTheTitleSaysSo() {
        assertEquals(R.string.some_failed_title, Notice.SomeFailed(4, 5, StorageError.FAILED).text().title)
        assertEquals(R.string.failed, Notice.SomeFailed(5, 5, StorageError.FAILED).text().title)
    }

    @Test
    fun whatCannotBeMadeSmallerIsNamed() {
        assertEquals(listOf<Any>("a"), Notice.NotShrunk("a").text().args)
    }

    @Test
    fun theMostThatCanBeSharedIsNamed() {
        assertEquals(listOf<Any>(200), Notice.TooManyToShare(200).text().args)
    }
}
