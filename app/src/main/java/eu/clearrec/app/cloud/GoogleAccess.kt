package eu.clearrec.app.cloud

import android.content.Context
import android.content.Intent
import android.content.IntentSender
import com.google.android.gms.auth.api.identity.AuthorizationRequest
import com.google.android.gms.auth.api.identity.AuthorizationResult
import com.google.android.gms.auth.api.identity.ClearTokenRequest
import com.google.android.gms.auth.api.identity.Identity
import com.google.android.gms.common.ConnectionResult
import com.google.android.gms.common.GoogleApiAvailability
import com.google.android.gms.common.api.ApiException
import com.google.android.gms.common.api.CommonStatusCodes
import com.google.android.gms.common.api.Scope
import com.google.android.gms.tasks.Task
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** Only files the app made itself. */
private const val SCOPE = "https://www.googleapis.com/auth/drive.file"

/** Access to Google Drive through Play services, which keep the account and the tokens. */
internal class GoogleAccess(private val context: Context) : CloudTokens {
    private val client by lazy { Identity.getAuthorizationClient(context) }

    /** Null if access was given before; otherwise Google's dialog, whose answer goes to [isGranted]. */
    suspend fun ask(): IntentSender? {
        val first = authorize()
        // Play services may still know a token although the access was removed in the Google account.
        first.accessToken?.let { clear(it) } ?: return first.question()
        return authorize().question()
    }

    private fun AuthorizationResult.question(): IntentSender? =
        if (hasResolution()) pendingIntent?.intentSender ?: throw CloudException(CloudError.FAILED, "no dialog") else null

    fun isGranted(answer: Intent?): Boolean = try {
        client.getAuthorizationResultFromIntent(answer).accessToken != null
    } catch (e: ApiException) {
        // Declined is no error, but a missing registration of the app is.
        if (e.statusCode != CommonStatusCodes.CANCELED) throw e.asCloud()
        false
    }

    override suspend fun access(): String {
        val result = authorize()
        return result.accessToken?.takeUnless { result.hasResolution() } ?: throw CloudException(CloudError.SIGNED_OUT, "Google asks")
    }

    override suspend fun renewed(old: String): String {
        clear(old)
        return access()
    }

    private suspend fun authorize(): AuthorizationResult =
        client.authorize(AuthorizationRequest.builder().setRequestedScopes(listOf(Scope(SCOPE))).build()).result()

    private suspend fun clear(token: String) {
        client.clearToken(ClearTokenRequest.builder().setToken(token).build()).result()
    }

    private suspend fun <T> Task<T>.result(): T = suspendCancellableCoroutine { waiting ->
        addOnSuccessListener { waiting.resume(it) }
        addOnFailureListener { waiting.resumeWithException((it as? ApiException)?.asCloud() ?: CloudException(CloudError.FAILED, cause = it)) }
        addOnCanceledListener { waiting.cancel() }
    }

    private fun ApiException.asCloud() = CloudException(
        if (statusCode == CommonStatusCodes.NETWORK_ERROR) CloudError.OFFLINE else CloudError.FAILED, "Google $statusCode", this,
    )

    companion object {
        fun isAvailable(context: Context): Boolean =
            GoogleApiAvailability.getInstance().isGooglePlayServicesAvailable(context) == ConnectionResult.SUCCESS
    }
}
