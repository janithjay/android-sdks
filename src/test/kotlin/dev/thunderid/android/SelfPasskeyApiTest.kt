// Copyright 2026 The ThunderID Authors
// SPDX-License-Identifier: Apache-2.0

package dev.thunderid.android

import com.google.gson.JsonParser
import dev.thunderid.android.token.TokenStore
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

private class PasskeyRecorder : ThunderIDFetcher {
    val requests = mutableListOf<ThunderIDHttpRequest>()
    var response = ThunderIDHttpResponse(200, "{}")

    override suspend fun fetch(request: ThunderIDHttpRequest): ThunderIDHttpResponse {
        requests += request
        return response
    }
}

class SelfPasskeyApiTest {
    private val baseUrl = "https://localhost:8090"
    private val credential =
        mapOf("credentialId" to "cred-1", "clientDataJSON" to "client-data", "attestationObject" to "attestation")

    private suspend fun client(
        fetcher: ThunderIDFetcher,
        endpoints: ThunderIDEndpoints = ThunderIDEndpoints(),
    ): ThunderIDClient {
        val storage = InMemoryStorageAdapter()
        TokenStore(storage).save(TokenResponse(accessToken = "user-token", tokenType = "Bearer", expiresIn = 3600))
        val config = ThunderIDConfig(baseUrl = baseUrl, clientId = "client", endpoints = endpoints, http = ThunderIDHttpConfig(fetcher))
        return ThunderIDClient().apply { initialize(config, storage) }
    }

    @Test
    fun `passkey operations require initialization`() =
        runTest {
            val calls: List<suspend () -> Unit> =
                listOf(
                    { ThunderIDClient().getUserPasskeys() },
                    { ThunderIDClient().startUserPasskeyRegistration() },
                    { ThunderIDClient().finishUserPasskeyRegistration(credential, "token") },
                    { ThunderIDClient().deleteUserPasskey("cred-1") },
                )
            calls.forEach { call ->
                try {
                    call()
                    fail("Expected IAMException")
                } catch (e: IAMException) {
                    assertEquals(ThunderIDErrorCode.SDK_NOT_INITIALIZED, e.code)
                }
            }
        }

    @Test
    fun `list reads the collection with the access token and returns the relying party`() =
        runTest {
            val recorder = PasskeyRecorder()
            recorder.response =
                ThunderIDHttpResponse(
                    200,
                    """{"passkeys":[{"id":"cred-1","name":"Phone"},{"id":"cred-2"}],"relyingPartyId":"example.com"}""",
                )

            val list = client(recorder).getUserPasskeys()

            assertEquals(listOf(Passkey("cred-1", "Phone"), Passkey("cred-2")), list.passkeys)
            assertEquals("example.com", list.relyingPartyId)
            val request = recorder.requests.single()
            assertEquals("GET", request.method)
            assertEquals("$baseUrl/users/me/passkeys", request.url)
            assertEquals("Bearer user-token", request.headers["Authorization"])
        }

    @Test
    fun `start sends no user or relying party and keeps the creation options as sent`() =
        runTest {
            val recorder = PasskeyRecorder()
            val options = """{"challenge":"abc","rp":{"id":"example.com","name":"Example"},"timeout":60000}"""
            recorder.response = ThunderIDHttpResponse(200, """{"publicKeyCredentialCreationOptions":$options,"sessionToken":"session"}""")

            val start = client(recorder).startUserPasskeyRegistration()

            assertEquals(JsonParser.parseString(options), JsonParser.parseString(start.publicKeyCredentialCreationOptions.toString()))
            assertTrue(start.publicKeyCredentialCreationOptions.toString().contains("\"timeout\":60000"))
            assertEquals("session", start.sessionToken)
            val request = recorder.requests.single()
            assertEquals("POST", request.method)
            assertEquals("$baseUrl/users/me/passkeys/register/start", request.url)
            assertEquals("{}", request.body)
        }

    @Test
    fun `finish sends the credential, the session token and the trimmed name`() =
        runTest {
            val recorder = PasskeyRecorder()
            recorder.response = ThunderIDHttpResponse(201, """{"id":"cred-1","name":"Work phone"}""")

            val passkey = client(recorder).finishUserPasskeyRegistration(credential, "session", "  Work phone  ")

            assertEquals(Passkey("cred-1", "Work phone"), passkey)
            val request = recorder.requests.single()
            assertEquals("$baseUrl/users/me/passkeys/register/finish", request.url)
            val body = JsonParser.parseString(request.body).asJsonObject
            assertEquals("Work phone", body.get("name").asString)
            assertEquals("session", body.get("sessionToken").asString)
            val publicKeyCredential = body.getAsJsonObject("publicKeyCredential")
            assertEquals("cred-1", publicKeyCredential.get("id").asString)
            assertEquals("public-key", publicKeyCredential.get("type").asString)
            assertEquals("client-data", publicKeyCredential.getAsJsonObject("response").get("clientDataJSON").asString)
            assertEquals("attestation", publicKeyCredential.getAsJsonObject("response").get("attestationObject").asString)
        }

    @Test
    fun `finish leaves out an empty name and never shortens a long one`() =
        runTest {
            val recorder = PasskeyRecorder()
            recorder.response = ThunderIDHttpResponse(201, """{"id":"cred-1"}""")
            val api = client(recorder)

            api.finishUserPasskeyRegistration(credential, "session", "   ")
            api.finishUserPasskeyRegistration(credential, "session")
            val long = "x".repeat(80)
            api.finishUserPasskeyRegistration(credential, "session", long)

            assertFalse(JsonParser.parseString(recorder.requests[0].body).asJsonObject.has("name"))
            assertFalse(JsonParser.parseString(recorder.requests[1].body).asJsonObject.has("name"))
            assertEquals(
                long,
                JsonParser
                    .parseString(recorder.requests[2].body)
                    .asJsonObject
                    .get("name")
                    .asString,
            )
        }

    @Test
    fun `delete encodes the identifier as one path segment`() =
        runTest {
            val recorder = PasskeyRecorder()
            recorder.response = ThunderIDHttpResponse(204, "")

            client(recorder).deleteUserPasskey("a/b c")

            val request = recorder.requests.single()
            assertEquals("DELETE", request.method)
            assertEquals("$baseUrl/users/me/passkeys/a%2Fb%20c", request.url)
            assertNull(request.body)
        }

    @Test
    fun `delete refuses a blank identifier without a request`() =
        runTest {
            val recorder = PasskeyRecorder()
            try {
                client(recorder).deleteUserPasskey(" ")
                fail("Expected IAMException")
            } catch (e: IAMException) {
                assertEquals(ThunderIDErrorCode.INVALID_INPUT, e.code)
            }
            assertTrue(recorder.requests.isEmpty())
        }

    @Test
    fun `the usersMePasskeys endpoint replaces the default collection`() =
        runTest {
            val recorder = PasskeyRecorder()
            recorder.response = ThunderIDHttpResponse(200, """{"passkeys":[]}""")
            val api = client(recorder, ThunderIDEndpoints(usersMePasskeys = "https://api.example.com/me/passkeys/"))

            api.getUserPasskeys()
            api.startUserPasskeyRegistration()

            assertEquals("https://api.example.com/me/passkeys", recorder.requests[0].url)
            assertEquals("https://api.example.com/me/passkeys/register/start", recorder.requests[1].url)
        }

    @Test
    fun `a refusal and a missing passkey surface as distinct codes`() =
        runTest {
            val recorder = PasskeyRecorder()
            val api = client(recorder)
            recorder.response = ThunderIDHttpResponse(403, """{"code":"SPK-1002"}""")
            try {
                api.startUserPasskeyRegistration()
                fail("Expected IAMException")
            } catch (e: IAMException) {
                assertEquals(ThunderIDErrorCode.FORBIDDEN, e.code)
            }
            recorder.response = ThunderIDHttpResponse(404, """{"code":"PSK-1010"}""")
            try {
                api.deleteUserPasskey("cred-1")
                fail("Expected IAMException")
            } catch (e: IAMException) {
                assertEquals(ThunderIDErrorCode.NOT_FOUND, e.code)
            }
        }
}
