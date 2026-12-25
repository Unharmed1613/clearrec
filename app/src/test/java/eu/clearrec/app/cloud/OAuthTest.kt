package eu.clearrec.app.cloud

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.MessageDigest
import java.util.Base64

class OAuthTest {
    private class Memory : Secrets {
        val values = mutableMapOf<String, String>()
        override fun get(name: String) = values[name]
        override fun set(name: String, value: String?) {
            if (value == null) values.remove(name) else values[name] = value
        }
    }

    private val secrets = Memory()
    private var time = 0L
    private fun auth(server: FakeServer, provider: CloudProvider = CloudProvider.DROPBOX, secret: String? = null) = OAuth(
        provider, secrets, "app://oauth/x", "id", secret, "https://service/authorize", "${server.url}/token", emptyList(), { time },
    )

    private fun fields(url: String) = Request.fieldsOf(url.substringAfter('?'))
    private fun tokens(n: Int, refresh: String = "") = Answer(200, """{"access_token":"a$n","expires_in":3600$refresh}""")

    @Test
    fun signingInProvesThatItWasStartedHere() = FakeServer { tokens(1, ""","refresh_token":"r"""") }.use { server ->
        val auth = auth(server)
        val page = fields(auth.start())
        runBlocking { assertTrue(auth.finish(page["state"], "code")) }
        val sent = Request.fieldsOf(server.requests.single().text)
        val hash = MessageDigest.getInstance("SHA-256").digest(sent.getValue("code_verifier").toByteArray())
        assertEquals(page["code_challenge"], Base64.getUrlEncoder().withoutPadding().encodeToString(hash))
        assertEquals("code", sent["code"])
        assertEquals("a1", runBlocking { auth.access() })
    }

    @Test
    fun withASecretThatIsSentInstead() = FakeServer { tokens(1, ""","refresh_token":"r"""") }.use { server ->
        val auth = auth(server, CloudProvider.KOOFR, "s")
        val page = fields(auth.start())
        assertFalse("code_challenge" in page || "client_secret" in page)
        runBlocking { assertTrue(auth.finish(page["state"], "code")) }
        assertEquals("s", Request.fieldsOf(server.requests.single().text)["client_secret"])
    }

    @Test
    fun answersNobodyAskedForDoNotCount() = FakeServer { tokens(1, ""","refresh_token":"r"""") }.use { server ->
        val auth = auth(server)
        runBlocking {
            assertFalse(auth.finish("x", "code"))
            val state = fields(auth.start())["state"]
            assertFalse(auth.finish(null, "code"))
            assertFalse(auth.finish("x", "code"))
            assertFalse("another service", auth(server, CloudProvider.KOOFR, "s").finish(state, "code"))
            assertFalse("an earlier attempt", fields(auth.start())["state"].let { auth.finish(state, "code") })
            val last = fields(auth.start())["state"]
            time += 61 * 60 * 1000
            assertFalse("too late", auth.finish(last, "code"))
        }
        assertEquals(0, server.requests.size)
    }

    @Test
    fun eachAnswerCountsOnceAndDecliningIsNoError() = FakeServer { tokens(1, ""","refresh_token":"r"""") }.use { server ->
        val auth = auth(server)
        runBlocking {
            val declined = fields(auth.start())["state"]
            assertFalse(auth.finish(declined, null))
            assertFalse(auth.finish(declined, "code"))
            val state = fields(auth.start())["state"]
            assertNotEquals(declined, state)
            assertTrue(auth.finish(state, "code"))
            assertFalse(auth.finish(state, "code"))
        }
    }

    @Test
    fun tokensAreRenewedWhenTheyExpireAndTheRefreshTokenIsKept() {
        var count = 0
        FakeServer { count++; if (count == 1) tokens(1, ""","refresh_token":"r"""") else tokens(count) }.use { server ->
            val auth = auth(server)
            runBlocking {
                auth.finish(fields(auth.start())["state"], "code")
                time += 3500_000
                assertEquals("a1", auth.access())
                time += 100_000
                assertEquals("a2", auth.access())
                assertEquals("a3", auth.renewed("a2"))
                assertEquals("already renewed", "a3", auth.renewed("a2"))
            }
            assertEquals("r", Request.fieldsOf(server.requests.last().text)["refresh_token"])
        }
    }

    @Test
    fun tokensDoNotComeBackAfterDisconnecting() {
        var count = 0
        FakeServer {
            if (count++ > 0) OAuth.forget(secrets)
            tokens(count, ""","refresh_token":"r"""")
        }.use { server ->
            val auth = auth(server)
            runBlocking { auth.finish(fields(auth.start())["state"], "code") }
            assertThrows(CloudException::class.java) { runBlocking { auth.renewed("a1") } }
            assertEquals(emptyMap<String, String>(), secrets.values)
        }
    }

    @Test
    fun aWithdrawnAccessMeansSignedOut() {
        var count = 0
        FakeServer { if (count++ == 0) tokens(1, ""","refresh_token":"r"""") else Answer(400, """{"error":"invalid_grant"}""") }.use { server ->
            val auth = auth(server)
            runBlocking { auth.finish(fields(auth.start())["state"], "code") }
            val e = assertThrows(CloudException::class.java) { runBlocking { auth.renewed("a1") } }
            assertEquals(CloudError.SIGNED_OUT, e.error)
        }
        OAuth.forget(secrets)
        FakeServer { Answer() }.use { server ->
            val e = assertThrows(CloudException::class.java) { runBlocking { auth(server).access() } }
            assertEquals(CloudError.SIGNED_OUT, e.error)
        }
    }
}
