package io.rownd.android

import io.rownd.android.util.SuperTokensSessionBridge
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import java.util.Base64
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SuperTokensSessionBridgeTest {

    private val b64 = Base64.getUrlEncoder().withoutPadding()

    private fun buildJwt(sub: String, exp: Long): String {
        val header = b64.encodeToString("""{"alg":"HS256"}""".toByteArray())
        val payload = b64.encodeToString("""{"sub":"$sub","exp":$exp}""".toByteArray())
        return "$header.$payload.fakesig"
    }

    @Test
    fun `buildFrontToken extracts uid and ate from a valid JWT`() {
        val exp = 9999999999L
        val jwt = buildJwt("user-123", exp)

        val frontToken = SuperTokensSessionBridge.buildFrontToken(jwt)

        val decoded = String(Base64.getDecoder().decode(frontToken))
        val json = Json.parseToJsonElement(decoded).jsonObject

        assertEquals("user-123", json["uid"]!!.jsonPrimitive.content)
        assertEquals(exp * 1000, json["ate"]!!.jsonPrimitive.long)
        assertTrue(json.containsKey("up"))
    }

    @Test
    fun `buildFrontToken returns safe defaults for a malformed JWT`() {
        val frontToken = SuperTokensSessionBridge.buildFrontToken("not.a.jwt")

        val decoded = String(Base64.getDecoder().decode(frontToken))
        val json = Json.parseToJsonElement(decoded).jsonObject

        assertEquals("", json["uid"]!!.jsonPrimitive.content)
        assertEquals(0L, json["ate"]!!.jsonPrimitive.long)
        assertTrue(json.containsKey("up"))
    }

    @Test
    fun `buildFrontToken returns safe defaults for an empty string`() {
        val frontToken = SuperTokensSessionBridge.buildFrontToken("")

        val decoded = String(Base64.getDecoder().decode(frontToken))
        val json = Json.parseToJsonElement(decoded).jsonObject

        assertEquals("", json["uid"]!!.jsonPrimitive.content)
        assertEquals(0L, json["ate"]!!.jsonPrimitive.long)
    }

    @Test
    fun `buildFrontToken uses userId field when sub is absent`() {
        val header = b64.encodeToString("""{"alg":"HS256"}""".toByteArray())
        val payload = b64.encodeToString("""{"userId":"fallback-id","exp":1000}""".toByteArray())
        val jwt = "$header.$payload.sig"

        val frontToken = SuperTokensSessionBridge.buildFrontToken(jwt)
        val decoded = String(Base64.getDecoder().decode(frontToken))
        val json = Json.parseToJsonElement(decoded).jsonObject

        assertEquals("fallback-id", json["uid"]!!.jsonPrimitive.content)
    }

    private fun sessionJwt(sub: String, handle: String?, tenant: String = "public"): String {
        val header = b64.encodeToString("""{"alg":"HS256"}""".toByteArray())
        val handleClaim = handle?.let { ""","sessionHandle":"$it"""" } ?: ""
        val payload = b64.encodeToString("""{"sub":"$sub","tId":"$tenant"$handleClaim}""".toByteArray())
        return "$header.$payload.sig"
    }

    @Test
    fun `a replacement session of the same user is recognized only across distinct sessions`() {
        val original = sessionJwt("user-a", "s0")

        assertTrue(SuperTokensSessionBridge.isOtherSessionOfSameUser(original, sessionJwt("user-a", "s1")))
        assertFalse(SuperTokensSessionBridge.isOtherSessionOfSameUser(original, sessionJwt("user-a", "s0")))
        assertFalse(SuperTokensSessionBridge.isOtherSessionOfSameUser(original, sessionJwt("user-b", "s1")))
        assertFalse(SuperTokensSessionBridge.isOtherSessionOfSameUser(original, sessionJwt("user-a", "s1", tenant = "other")))
        assertFalse(SuperTokensSessionBridge.isOtherSessionOfSameUser(sessionJwt("user-a", null), sessionJwt("user-a", "s1")))
        assertFalse(SuperTokensSessionBridge.isOtherSessionOfSameUser(original, "legacy-token"))
    }

    @Test
    fun `isValidFrontToken accepts well-formed tokens and rejects malformed or mismatched ones`() {
        fun encodeFront(json: String) = Base64.getEncoder().withoutPadding().encodeToString(json.toByteArray())
        fun encodePaddedFront(json: String) = Base64.getEncoder().encodeToString(json.toByteArray())

        val valid = encodeFront("""{"uid":"user-a","up":{"role":"member"},"ate":9999999999000}""")
        val validPadded = encodePaddedFront("""{"uid":"user-a","up":{},"ate":1700000000000.0}""")
        assertTrue(SuperTokensSessionBridge.isValidFrontToken(valid))
        assertTrue(SuperTokensSessionBridge.isValidFrontToken(valid, expectedUserId = "user-a"))
        assertTrue(SuperTokensSessionBridge.isValidFrontToken(valid, expectedUserId = "user-a", minExpiryMillis = 1000L))
        assertTrue(SuperTokensSessionBridge.isValidFrontToken(validPadded, expectedUserId = "user-a"))
        assertFalse(SuperTokensSessionBridge.isValidFrontToken(valid, expectedUserId = "user-b"))
        assertFalse(SuperTokensSessionBridge.isValidFrontToken(valid, minExpiryMillis = 9999999999000L))

        val malformed = listOf(
            null,
            "",
            "   ",
            "remove",
            "not-base64!!!",
            encodeFront("not json"),
            encodeFront("[]"),
            encodeFront("null"),
            encodeFront("""{"up":{},"ate":9999999999000}"""),
            encodeFront("""{"uid":"","up":{},"ate":9999999999000}"""),
            encodeFront("""{"uid":"   ","up":{},"ate":9999999999000}"""),
            encodeFront("""{"uid":123,"up":{},"ate":9999999999000}"""),
            encodeFront("""{"uid":"user-a","ate":9999999999000}"""),
            encodeFront("""{"uid":"user-a","up":null,"ate":9999999999000}"""),
            encodeFront("""{"uid":"user-a","up":[],"ate":9999999999000}"""),
            encodeFront("""{"uid":"user-a","up":"bad","ate":9999999999000}"""),
            encodeFront("""{"uid":"user-a","up":{}}"""),
            encodeFront("""{"uid":"user-a","up":{},"ate":null}"""),
            encodeFront("""{"uid":"user-a","up":{},"ate":"9999999999000"}"""),
            encodeFront("""{"uid":"user-a","up":{},"ate":true}"""),
            encodeFront("""{"uid":"user-a","up":{},"ate":{}}"""),
            encodeFront("""{"uid":"user-a","up":{},"ate":1e400}"""),
        )
        malformed.forEach { candidate ->
            assertFalse("Expected front-token to be rejected: $candidate", SuperTokensSessionBridge.isValidFrontToken(candidate, "user-a"))
        }
    }
}
