package io.rownd.android

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class RowndSignInHintTest {
    @Test
    fun `Apple hint serializes the apple Hub method`() {
        assertEquals(RowndSignInHint.Apple, enumValueOf<RowndSignInHint>("Apple"))

        val options = RowndSignInJsOptions(
            postSignInRedirect = null,
            method = RowndSignInType.Apple,
        )
        val payload = Json.parseToJsonElement(options.toJsonString()).jsonObject

        assertEquals("apple", payload["method"]?.jsonPrimitive?.content)
        assertFalse(payload.containsKey("sign_in_type"))
    }

    @Test
    fun `Google and Apple error providers are display metadata not launch hints`() {
        for ((provider, expected) in listOf(RowndSignInType.Google to "google", RowndSignInType.Apple to "apple")) {
            val options = serialized(RowndSignInLoginStep.Error, provider)
            assertFalse("An error must omit method", options.containsKey("method"))
            assertEquals(expected, options["sign_in_type"]?.jsonPrimitive?.content)
        }
    }

    @Test
    fun `a non-error step omits the error provider`() {
        val options = serialized(RowndSignInLoginStep.Init, RowndSignInType.Google)
        assertFalse("Init must omit method", options.containsKey("method"))
        assertFalse(options.containsKey("sign_in_type"))
    }

    @Test
    fun `an unsupported error provider is omitted`() {
        val options = serialized(RowndSignInLoginStep.Error, RowndSignInType.Anonymous)
        assertFalse("An unsupported error provider must not launch sign-in", options.containsKey("method"))
        assertFalse(options.containsKey("sign_in_type"))
    }

    private fun serialized(step: RowndSignInLoginStep, provider: RowndSignInType) = Json.parseToJsonElement(
        RowndSignInJsOptions(postSignInRedirect = null, loginStep = step, signInType = provider).toJsonString(),
    ).jsonObject
}
