package eu.clearrec.app.backup

import android.content.pm.PackageManager
import android.net.Uri
import eu.clearrec.app.ClearRecApp
import eu.clearrec.app.storage.context
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File

/** Through WorkManager, as the user starts it. */
class BackupWorkerTest {
    private val backups = (context.applicationContext as ClearRecApp).backups
    private val file = File(context.cacheDir, "backup-test.zip")

    @Before
    fun setUp() {
        backups.result.value?.let(backups::acknowledge)
        file.delete()
        file.createNewFile()
    }

    @After
    fun tearDown() {
        backups.result.value?.let(backups::acknowledge)
        file.delete()
    }

    @Test
    fun aFileThatIsNoBackupIsReported() {
        file.writeText("no backup")

        val result = run(BackupTask.IMPORT)

        assertEquals(BackupResult(BackupTask.IMPORT, problem = BackupProblem.Unreadable), result)
        assertTrue(file.exists())
    }

    @Test
    fun aFileWithContentIsNotOverwritten() {
        file.writeText("earlier backup")

        val result = run(BackupTask.EXPORT)

        assertEquals(BackupResult(BackupTask.EXPORT, problem = BackupProblem.NotEmpty), result)
        assertEquals("earlier backup", file.readText())
    }

    @Test
    fun givingUpIsReported() = runBlocking {
        backups.giveUp(BackupTask.EXPORT, Uri.fromFile(file))

        assertEquals(BackupResult(BackupTask.EXPORT, problem = BackupProblem.File), backups.result.value)
        assertNull(backups.running.value)
    }

    @Test
    fun theAppCannotGoOnline() {
        val wanted = context.packageManager.getPackageInfo(context.packageName, PackageManager.GET_PERMISSIONS).requestedPermissions.orEmpty()

        assertFalse("android.permission.INTERNET" in wanted)
        assertFalse("android.permission.FOREGROUND_SERVICE_DATA_SYNC" in wanted)
    }

    private fun run(task: BackupTask): BackupResult = runBlocking {
        backups.start(task, Uri.fromFile(file))
        withTimeout(30_000) { backups.result.first { it != null }!! }
    }
}
