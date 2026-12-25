package eu.clearrec.app.cloud

import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64

private const val FLOW = "flow"
private const val TOKENS = "tokens"

/** A browser is not opened twice for the same thing, so an answer after this is a stray one. */
private const val FLOW_MS = 60 * 60 * 1000L
private const val EARLIER_MS = 60_000L

/** Signing in to Koofr or Dropbox in the browser, and the tokens that come from it. */
internal class OAuth(
    private val provider: CloudProvider,
    private val secrets: Secrets,
    private val redirect: String,
    private val clientId: String,
    /** Null: the service supports PKCE instead. */
    private val clientSecret: String?,
    private val authorizeUrl: String,
    private val tokenUrl: String,
    private val extra: List<Pair<String, String>>,
    private val now: () -> Long = System::currentTimeMillis,
) : CloudTokens {
    private val lock = Mutex()

    /** The page to open. An earlier attempt no longer counts. */
    fun start(): String {
        val state = random()
        val verifier = random() + random()
        secrets.set(
            FLOW,
            JSONObject().put("provider", provider.name).put("state", state).put("verifier", verifier).put("at", now()).toString(),
        )
        val challenge = if (clientSecret != null) emptyArray() else arrayOf(
            "code_challenge_method" to "S256",
            "code_challenge" to base64(MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray())),
        )
        return authorizeUrl + "?" + query(
            "client_id" to clientId, "response_type" to "code", "redirect_uri" to redirect, "state" to state,
            *extra.toTypedArray(), *challenge,
        )
    }

    /** False if it is not the answer to what was started last, or the person declined. */
    suspend fun finish(state: String?, code: String?): Boolean {
        val flow = secrets.get(FLOW)?.let(::JSONObject) ?: return false
        val isAnswer = state != null && flow.getString("provider") == provider.name &&
            MessageDigest.isEqual(flow.getString("state").toByteArray(), state.toByteArray())
        if (!isAnswer || now() - flow.getLong("at") !in 0..FLOW_MS) return false
        secrets.set(FLOW, null)
        if (code.isNullOrEmpty()) return false
        val proof = if (clientSecret != null) emptyArray() else arrayOf("code_verifier" to flow.getString("verifier"))
        val answer = request("grant_type" to "authorization_code", "code" to code, "redirect_uri" to redirect, *proof)
        if (answer.optString("refresh_token").isEmpty()) throw CloudException(CloudError.FAILED, "no refresh token")
        lock.withLock { save(answer, "") }
        return true
    }

    override suspend fun access(): String = lock.withLock {
        val saved = saved()
        if (saved.getLong("until") > now()) saved.getString("access_token") else refresh(saved)
    }

    override suspend fun renewed(old: String): String = lock.withLock {
        val saved = saved()
        // Somebody else may have been faster.
        if (saved.getString("access_token") != old) saved.getString("access_token") else refresh(saved)
    }

    private fun saved() = secrets.get(TOKENS)?.let(::JSONObject) ?: throw CloudException(CloudError.SIGNED_OUT, "no tokens")

    /** Not cancelled in the middle: the service may no longer accept the old refresh token. */
    private suspend fun refresh(saved: JSONObject): String = withContext(NonCancellable) {
        val token = saved.getString("refresh_token")
        val answer = request("grant_type" to "refresh_token", "refresh_token" to token)
        synchronized(secrets) {
            // Otherwise they would come back after disconnecting.
            if (saved().getString("refresh_token") != token) throw CloudException(CloudError.SIGNED_OUT, "other tokens")
            save(answer, token)
        }
    }

    /** Services may keep the [refreshToken] or send another one. */
    private fun save(answer: JSONObject, refreshToken: String): String {
        val access = answer.optString("access_token").ifEmpty { throw CloudException(CloudError.FAILED, "no token") }
        val until = now() + answer.optLong("expires_in", 3600) * 1000 - EARLIER_MS
        secrets.set(
            TOKENS,
            JSONObject().put("access_token", access).put("until", until)
                .put("refresh_token", answer.optString("refresh_token").ifEmpty { refreshToken }).toString(),
        )
        return access
    }

    private suspend fun request(vararg fields: Pair<String, String>): JSONObject {
        val secret = if (clientSecret == null) emptyArray() else arrayOf("client_secret" to clientSecret)
        return try {
            send("POST", tokenUrl, body = HttpBody.form("client_id" to clientId, *secret, *fields)) {
                if (it.isOk) return@send it.json()
                val failure = it.failure()
                val isOver = failure.json.optString("error") == "invalid_grant"
                throw CloudException(if (isOver) CloudError.SIGNED_OUT else CloudError.FAILED, "sign-in ${failure.status}")
            }
        } catch (e: CloudException) {
            throw e
        } catch (e: IOException) {
            throw CloudException(CloudError.OFFLINE, cause = e)
        }
    }

    companion object {
        fun forget(secrets: Secrets) = synchronized(secrets) {
            secrets.set(FLOW, null)
            secrets.set(TOKENS, null)
        }

        /** Which service the sign-in was started for. */
        fun startedFor(secrets: Secrets): CloudProvider? = try {
            secrets.get(FLOW)?.let { CloudProvider.valueOf(JSONObject(it).getString("provider")) }
        } catch (_: JSONException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        }

        private fun random() = base64(ByteArray(32).also(SecureRandom()::nextBytes))
        private fun base64(bytes: ByteArray) = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    }
}
