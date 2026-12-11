package io.rownd.android

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.client.plugins.HttpRequestRetry
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.plugins.defaultRequest
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.http.headersOf
import io.ktor.serialization.kotlinx.json.json
import io.rownd.android.models.RowndHubInteropMessage
import io.rownd.android.models.TriggerSignInWithGoogleMessage
import io.rownd.android.models.network.SignInUpResponse
import io.rownd.android.util.ReconnectMarker
import io.rownd.android.util.ReconnectNotice
import io.rownd.android.util.SignInUpRefusedException
import io.rownd.android.util.exchangeGoogleCredential
import io.rownd.android.util.verifyGoogleReconnect
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class GoogleReconnectTest {
    private val marker = ReconnectMarker("method-1", "owner-1")

    @Test
    fun `Hub reconnect message uses snake case marker keys`() {
        fun markerFor(fields: String): ReconnectMarker? {
            val msg = Json.decodeFromString(
                RowndHubInteropMessage.serializer(),
                """{"type":"trigger_sign_in_with_google","payload":{"purpose":"reconnect",$fields}}""",
            ) as TriggerSignInWithGoogleMessage
            return ReconnectMarker.from(requireNotNull(msg.payload))
        }

        assertEquals(marker, markerFor(""""method_id":"method-1","expected_user_id":"owner-1""""))
        assertNull(markerFor(""""method_id":" ","expected_user_id":"owner-1""""))
        assertNull(markerFor(""""method_id":"method-1""""))
    }

    @Test
    fun `reconnect uses FDI 3_1 and explicit linking while ordinary sign-in does not link`() = runBlocking {
        val bodies = mutableListOf<String>()
        val engine = MockEngine { request ->
            assertEquals("/auth/signinup", request.url.encodedPath)
            assertEquals("thirdparty", request.headers["rid"])
            assertEquals("3.1", request.headers["fdi-version"])
            bodies += request.body.toByteArray().decodeToString()
            respond("""{"status":"OK"}""", headers = headersOf(HttpHeaders.ContentType, "application/json"))
        }
        client(engine).use {
            it.exchangeGoogleCredential(url, "proof", false, marker)
            it.exchangeGoogleCredential(url, "proof", false, null)
        }
        assertEquals(Json.parseToJsonElement("""
            {"thirdPartyId":"google","oAuthTokens":{"id_token":"proof"},
             "shouldTryLinkingWithSessionUser":true,"reconnect":{"method_id":"method-1","expected_user_id":"owner-1"}}
        """.trimIndent()), Json.parseToJsonElement(bodies[0]))
        assertEquals(Json.parseToJsonElement("""
            {"thirdPartyId":"google","oAuthTokens":{"id_token":"proof"},
             "shouldTryLinkingWithSessionUser":false}
        """.trimIndent()), Json.parseToJsonElement(bodies[1]))
    }

    @Test
    fun `all backend denial reasons are forwarded unchanged to ManageAccount`() {
        for (reason in listOf(
            "SIGN_IN_METHOD_RECONNECT_UNAVAILABLE",
            "SIGN_IN_METHOD_RECONNECT_INVALID_REQUEST",
            "SIGN_IN_METHOD_ACCOUNT_CHANGED",
            "SIGN_IN_METHOD_RECONNECT_NOT_FOUND",
            "SIGN_IN_METHOD_DISCONNECT_PENDING",
            "SIGN_IN_METHOD_REAUTHENTICATION_REQUIRED",
            "SIGN_IN_METHOD_EMAIL_CHANGE_PENDING",
            "SIGN_IN_METHOD_RETAINED_EMAIL_REQUIRED",
            "SIGN_IN_METHOD_RECONNECT_IDENTITY_MISMATCH",
            "SIGN_IN_METHOD_RECONNECT_CONFLICT",
            "SIGN_IN_METHOD_OPERATION_INCOMPLETE",
            "DISCONNECT_OWNER_CHANGED",
            "DISCONNECT_POLICY_INVALID",
            "SIGN_IN_METHOD_DISCONNECTED",
        )) {
            val error = assertThrows(SignInUpRefusedException::class.java) {
                SignInUpResponse("SIGN_IN_UP_NOT_ALLOWED", reason = reason).verifyGoogleReconnect(marker, "tenant-1")
            }
            val notice = ReconnectNotice.from(error.reason)
            assertEquals(Json.parseToJsonElement("""{"sign_in_method_notice":"reconnect-failed","reason":"$reason","provider":"google"}"""),
                Json.parseToJsonElement(Json.encodeToString(ReconnectNotice.serializer(), notice)))
        }
    }

    @Test
    fun `only an OK response for the owner with a Google thirdparty method in the same tenant succeeds`() {
        fun result(id: String, recipe: String, provider: String, tenant: String, created: Boolean) =
            Json.decodeFromString<SignInUpResponse>("""
                {"status":"OK","createdNewRecipeUser":$created,"user":{"id":"$id","loginMethods":[
                 {"recipeId":"$recipe","thirdParty":{"id":"$provider"},"tenantIds":["$tenant"]}]}}
            """.trimIndent())

        for (created in listOf(false, true)) {
            result("owner-1", "thirdparty", "google", "tenant-1", created).verifyGoogleReconnect(marker, "tenant-1")
        }
        val wrongOwner = assertThrows(SignInUpRefusedException::class.java) {
            result("other", "thirdparty", "google", "tenant-1", false).verifyGoogleReconnect(marker, "tenant-1")
        }
        assertEquals("SIGN_IN_METHOD_ACCOUNT_CHANGED", wrongOwner.reason)

        for (response in listOf(
            result("owner-1", "thirdparty", "google", "public", false),
            result("owner-1", "thirdparty", "apple", "tenant-1", false),
            result("owner-1", "passwordless", "google", "tenant-1", false),
            result("owner-1", "thirdparty", "google", "", false),
        )) {
            val missingMethod = assertThrows(SignInUpRefusedException::class.java) {
                response.verifyGoogleReconnect(marker, "tenant-1")
            }
            assertEquals("SIGN_IN_METHOD_OPERATION_INCOMPLETE", missingMethod.reason)
        }
    }

    @Test
    fun `missing user in an OK reconnect response is incomplete`() {
        val missingUser = assertThrows(SignInUpRefusedException::class.java) {
            SignInUpResponse("OK").verifyGoogleReconnect(marker, "tenant-1")
        }
        assertEquals("SIGN_IN_METHOD_OPERATION_INCOMPLETE", missingUser.reason)
    }

    @Test
    fun `successful ManageAccount notice identifies Google without sign-in hints`() {
        assertEquals(Json.parseToJsonElement("""{"sign_in_method_notice":"reconnected","provider":"google"}"""),
            Json.parseToJsonElement(Json.encodeToString(ReconnectNotice.serializer(), ReconnectNotice.from(null))))
    }

    @Test
    fun `a terminal 401 and an ambiguous server failure never replay the proof at the Ktor layer`() {
        for ((status, reason) in listOf(
            HttpStatusCode.Unauthorized to "UNAUTHORISED",
            HttpStatusCode.BadRequest to "BAD_INPUT_ERROR",
            HttpStatusCode.Forbidden to "INVALID_CLAIMS",
            HttpStatusCode.InternalServerError to "GENERAL_ERROR",
        )) {
            var requests = 0
            client(MockEngine {
                requests++
                respond("", status)
            }).use { http ->
                val error = assertThrows(SignInUpRefusedException::class.java) {
                    runBlocking { http.exchangeGoogleCredential(url, "proof", false, marker) }
                }
                assertEquals(reason, error.status)
                assertEquals(1, requests)
            }
        }
    }

    private fun client(engine: MockEngine) = HttpClient(engine) {
        expectSuccess = true
        install(ContentNegotiation) { json(Json) }
        install(HttpRequestRetry) { retryOnExceptionOrServerErrors(maxRetries = 1) }
        defaultRequest { contentType(ContentType.Application.Json) }
    }

    private companion object {
        const val url = "https://api.example/auth/signinup"
    }
}
