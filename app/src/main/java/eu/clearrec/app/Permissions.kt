package eu.clearrec.app

import android.Manifest.permission.POST_NOTIFICATIONS
import android.Manifest.permission.READ_EXTERNAL_STORAGE
import android.Manifest.permission.READ_MEDIA_AUDIO
import android.Manifest.permission.RECORD_AUDIO
import android.Manifest.permission.WRITE_EXTERNAL_STORAGE

/** Without them no recording can be made on Android [sdk]. */
fun requiredToRecord(sdk: Int): List<String> =
    if (sdk <= 29) listOf(RECORD_AUDIO) + storagePermissions(sdk) else listOf(RECORD_AUDIO)

/**
 * What to ask for when Record is pressed; empty if it can start at once. Notifications are only
 * asked for together with the rest, so whoever refuses them is not asked with every recording.
 */
fun toAskBeforeRecording(sdk: Int, isGranted: (String) -> Boolean): List<String> {
    val missing = requiredToRecord(sdk).filterNot(isGranted)
    val notifications = listOf(POST_NOTIFICATIONS).filter { sdk >= 33 && !isGranted(it) }
    return if (missing.isEmpty()) missing else missing + notifications
}

/**
 * For the default location: up to Android 10 everything there needs them, later only recordings
 * that this installation of the app did not make.
 */
fun storagePermissions(sdk: Int): List<String> = when {
    sdk >= 33 -> listOf(READ_MEDIA_AUDIO)
    sdk >= 30 -> listOf(READ_EXTERNAL_STORAGE)
    else -> listOf(READ_EXTERNAL_STORAGE, WRITE_EXTERNAL_STORAGE)
}
