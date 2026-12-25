package eu.clearrec.app.cloud

import android.content.Context
import android.content.Intent
import android.content.IntentSender
import android.content.SharedPreferences
import android.net.Uri
import android.util.Log
import androidx.core.content.edit
import eu.clearrec.app.storage.StorageError
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * [account] is empty if the service did not tell. [lastBackup] is when all recordings were last in the
 * cloud, 0 if never. The last run failed with [error] or [storageError], or left out [missing] recordings;
 * [isSeen]: the user knows.
 */
data class CloudStatus(
    val provider: CloudProvider,
    val account: String = "",
    val isAutomatic: Boolean = false,
    val wifiOnly: Boolean = true,
    val lastBackup: Long = 0,
    val error: CloudError? = null,
    val storageError: StorageError? = null,
    val missing: Int = 0,
    val isSeen: Boolean = true,
)

/** The cloud the user is connected to, at most one. It belongs to this phone, so it is in no backup. */
class CloudLink(private val context: Context) {
    private val preferences: SharedPreferences = context.getSharedPreferences("cloud", Context.MODE_PRIVATE)
    private val secrets: Secrets = SecretStore(context.getSharedPreferences("cloud_secrets", Context.MODE_PRIVATE))
    private val google by lazy { GoogleAccess(context) }
    private val redirectBase = "${context.packageName}://oauth/"

    private val _status = MutableStateFlow(read())
    val status: StateFlow<CloudStatus?> = _status.asStateFlow()

    val offered: List<CloudProvider> by lazy { CloudConfig.offered(GoogleAccess.isAvailable(context)) }

    private val koofr by lazy {
        OAuth(
            CloudProvider.KOOFR, secrets, redirectBase + "koofr", CloudConfig.KOOFR_ID, CloudConfig.KOOFR_SECRET,
            "https://app.koofr.net/oauth2/auth", "https://app.koofr.net/oauth2/token",
            listOf("scope" to "user.read mounts.read files.read files.edit"),
        )
    }
    private val dropbox by lazy {
        OAuth(
            CloudProvider.DROPBOX, secrets, redirectBase + "dropbox", CloudConfig.DROPBOX_KEY, null,
            "https://www.dropbox.com/oauth2/authorize", "https://api.dropboxapi.com/oauth2/token",
            listOf("token_access_type" to "offline"),
        )
    }

    /** The page for signing in; not for Google. */
    fun signInPage(provider: CloudProvider): Uri = Uri.parse(
        when (provider) {
            CloudProvider.KOOFR -> koofr.start()
            CloudProvider.DROPBOX -> dropbox.start()
            CloudProvider.GOOGLE_DRIVE -> error("Signs in through Play services")
        },
    )

    /** [answer] is what the browser called the app with, and may be from anyone. False if it does not count. */
    suspend fun finishSignIn(answer: Uri): Boolean {
        val provider = OAuth.startedFor(secrets) ?: return false
        val auth = when (provider) {
            CloudProvider.KOOFR -> koofr
            CloudProvider.DROPBOX -> dropbox
            CloudProvider.GOOGLE_DRIVE -> return false
        }
        if (!answer.toString().startsWith(redirectBase + if (provider == CloudProvider.KOOFR) "koofr?" else "dropbox?")) return false
        if (!auth.finish(answer.getQueryParameter("state"), answer.getQueryParameter("code"))) return false
        connected(provider)
        return true
    }

    /** Null if it is connected now, without a question. */
    suspend fun askGoogle(): IntentSender? = google.ask().also { if (it == null) connected(CloudProvider.GOOGLE_DRIVE) }

    suspend fun finishGoogle(answer: Intent?): Boolean {
        if (!google.isGranted(answer)) return false
        connected(CloudProvider.GOOGLE_DRIVE)
        return true
    }

    private suspend fun connected(provider: CloudProvider) {
        val account = try {
            cloud(provider).account()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w("CloudLink", "Account not known", e)
            ""
        }
        synchronized(this) {
            // Not knowing the account does not make it another one.
            val before = _status.value
                ?.takeIf { it.provider == provider && (it.account == account || account.isEmpty() || it.account.isEmpty()) }
            save((before ?: CloudStatus(provider)).let { it.copy(account = account.ifEmpty { it.account }, error = null) })
        }
    }

    /** What is in the cloud stays there. */
    @Synchronized
    fun disconnect() {
        OAuth.forget(secrets)
        save(null)
    }

    /** Does nothing if it was disconnected meanwhile. */
    @Synchronized
    fun update(change: (CloudStatus) -> CloudStatus) {
        save(change(_status.value ?: return))
    }

    fun cloud(provider: CloudProvider): Cloud = when (provider) {
        CloudProvider.KOOFR -> Koofr(koofr)
        CloudProvider.DROPBOX -> Dropbox(dropbox)
        CloudProvider.GOOGLE_DRIVE -> GoogleDrive(google)
    }

    private fun read(): CloudStatus? {
        val provider = CloudProvider.entries.firstOrNull { it.name == preferences.getString("provider", null) } ?: return null
        return CloudStatus(
            provider, preferences.getString("account", "").orEmpty(), preferences.getBoolean("automatic", false),
            preferences.getBoolean("wifi_only", true), preferences.getLong("last_backup", 0),
            CloudError.entries.firstOrNull { it.name == preferences.getString("error", null) },
            StorageError.entries.firstOrNull { it.name == preferences.getString("storage_error", null) },
            preferences.getInt("missing", 0), preferences.getBoolean("seen", true),
        )
    }

    private fun save(status: CloudStatus?) {
        preferences.edit {
            clear()
            if (status != null) {
                putString("provider", status.provider.name)
                putString("account", status.account)
                putBoolean("automatic", status.isAutomatic)
                putBoolean("wifi_only", status.wifiOnly)
                putLong("last_backup", status.lastBackup)
                putString("error", status.error?.name)
                putString("storage_error", status.storageError?.name)
                putInt("missing", status.missing)
                putBoolean("seen", status.isSeen)
            }
        }
        _status.value = status
    }
}
