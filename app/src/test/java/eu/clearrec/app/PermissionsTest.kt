package eu.clearrec.app

import android.Manifest.permission.POST_NOTIFICATIONS
import android.Manifest.permission.READ_EXTERNAL_STORAGE
import android.Manifest.permission.READ_MEDIA_AUDIO
import android.Manifest.permission.RECORD_AUDIO
import android.Manifest.permission.WRITE_EXTERNAL_STORAGE
import org.junit.Assert.assertEquals
import org.junit.Test

class PermissionsTest {
    private fun ask(sdk: Int, vararg granted: String) = toAskBeforeRecording(sdk) { it in granted }

    @Test
    fun theFirstRecordingAsksForWhatThisAndroidNeeds() {
        assertEquals(listOf(RECORD_AUDIO, READ_EXTERNAL_STORAGE, WRITE_EXTERNAL_STORAGE), ask(29))
        assertEquals(listOf(RECORD_AUDIO), ask(30))
        assertEquals(listOf(RECORD_AUDIO, POST_NOTIFICATIONS), ask(33))
    }

    @Test
    fun withTheMicrophoneItStartsAtOnceEvenWithoutNotifications() {
        assertEquals(emptyList<String>(), ask(36, RECORD_AUDIO))
        assertEquals(listOf(READ_EXTERNAL_STORAGE, WRITE_EXTERNAL_STORAGE), ask(29, RECORD_AUDIO))
    }

    @Test
    fun whatIsGrantedIsNotAskedForAgain() {
        assertEquals(listOf(RECORD_AUDIO), ask(36, POST_NOTIFICATIONS))
    }

    @Test
    fun olderRecordingsNeedThePermissionOfTheirAndroid() {
        assertEquals(listOf(READ_EXTERNAL_STORAGE), storagePermissions(32))
        assertEquals(listOf(READ_MEDIA_AUDIO), storagePermissions(33))
    }
}
