package eu.clearrec.app.storage

import android.accessibilityservice.AccessibilityServiceInfo
import android.app.UiAutomation
import android.content.Intent
import android.net.Uri
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.provider.DocumentsContract
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.result.contract.ActivityResultContracts
import androidx.test.platform.app.InstrumentationRegistry
import eu.clearrec.app.ClearRecApp
import eu.clearrec.app.MainActivity
import eu.clearrec.app.core.AudioFormat
import eu.clearrec.app.core.wavHeader
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.ByteBuffer

val context get() = InstrumentationRegistry.getInstrumentation().targetContext!!
val automation: UiAutomation get() = InstrumentationRegistry.getInstrumentation().uiAutomation

/** Beside the real default location, under the same rules of Android. */
val testRoot = File(
    Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_RECORDINGS), "clearrec-test",
)

/** Runs as another user, so files it creates belong to someone else, as after a reinstallation. */
fun shell(command: String): String =
    ParcelFileDescriptor.AutoCloseInputStream(automation.executeShellCommand(command))
        .use { it.readBytes().decodeToString() }

fun clearTestRoot() {
    shell("rm -rf ${testRoot.path}")
}

/** Without the question for older recordings, which would cover it. */
fun openMainActivity(): MainActivity {
    runBlocking {
        val installedAt = context.packageManager.getPackageInfo(context.packageName, 0).firstInstallTime
        (context.applicationContext as ClearRecApp).settings.firstCheckForOldRecordings(installedAt)
    }
    val intent = Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    return InstrumentationRegistry.getInstrumentation().startActivitySync(intent) as MainActivity
}

/** Lasting access to [testRoot], which has to exist. The first call confirms the system's picker. */
fun grantedTree(): Uri {
    val authority = "com.android.externalstorage.documents"
    val folder = "primary:${testRoot.parentFile!!.name}/${testRoot.name}"
    val tree = DocumentsContract.buildTreeDocumentUri(authority, folder)
    if (context.contentResolver.persistedUriPermissions.any { it.uri == tree && it.isWritePermission }) return tree

    automation.serviceInfo = automation.serviceInfo.apply {
        flags = flags or AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS
    }
    val instrumentation = InstrumentationRegistry.getInstrumentation()
    val activity = openMainActivity()
    var answer: Uri? = null
    instrumentation.runOnMainSync {
        activity.activityResultRegistry.register("tree", ActivityResultContracts.OpenDocumentTree()) { answer = it }
            .launch(DocumentsContract.buildDocumentUri(authority, folder))
    }
    // "Use this folder", then "Allow"; both are the dialog's first button.
    val deadline = SystemClock.uptimeMillis() + 20_000
    while (answer == null && SystemClock.uptimeMillis() < deadline) {
        SystemClock.sleep(500)
        val window = automation.rootInActiveWindow ?: continue
        if (window.packageName?.contains("documentsui") != true) continue
        window.findAccessibilityNodeInfosByViewId("android:id/button1").firstOrNull()
            ?.performAction(AccessibilityNodeInfo.ACTION_CLICK)
    }
    instrumentation.runOnMainSync { activity.finish() }
    assertEquals(tree, answer)
    val readWrite = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
    context.contentResolver.takePersistableUriPermission(tree, readWrite)
    return tree
}

/** Writes a placeholder header first and the real one last, like a recording. */
suspend fun RecordingStore.record(folder: FolderPath, name: String, ms: Long = 1000): RecordingRef {
    val ref = createRecording(folder, name)
    val data = AudioFormat().msToBytes(ms)
    openWrite(ref).use { descriptor ->
        val channel = FileOutputStream(descriptor.fileDescriptor).channel
        channel.write(ByteBuffer.wrap(wavHeader(AudioFormat(), 0)))
        channel.write(ByteBuffer.wrap(ByteArray(data.toInt()) { (it % 100).toByte() }))
        channel.position(0)
        channel.write(ByteBuffer.wrap(wavHeader(AudioFormat(), data)))
    }
    return ref
}

suspend fun RecordingStore.bytes(ref: RecordingRef): ByteArray =
    openRead(ref).use { FileInputStream(it.fileDescriptor).readBytes() }

suspend fun RecordingStore.names(folder: FolderPath = FolderPath.ROOT) =
    listRecordings(folder).map { it.ref.name }.toSet()

suspend fun assertFails(error: StorageError, block: suspend () -> Unit) {
    val thrown = try {
        block()
        null
    } catch (e: StorageException) {
        e.error
    }
    assertEquals(error, thrown)
}
