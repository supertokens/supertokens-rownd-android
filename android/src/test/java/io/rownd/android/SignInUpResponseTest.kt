package io.rownd.android

import io.rownd.android.models.network.SignInUpResponse
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

private val json = Json { ignoreUnknownKeys = true }

class SignInUpResponseTest {

    @Test
    fun `SignInUpResponse deserializes with rownd user_type new_user`() {
        val payload = """
            {
              "status": "OK",
              "rownd": {
                "user_type": "new_user",
                "app_variant_user_type": "existing_user",
                "app_id": "app_123",
                "app_user_id": "user_456"
              }
            }
        """.trimIndent()

        val response = json.decodeFromString(SignInUpResponse.serializer(), payload)

        assertEquals("OK", response.status)
        assertEquals(RowndSignInUserType.NewUser, response.rownd?.userType)
        assertEquals(RowndSignInUserType.NewUser, response.userType)
        assertEquals(RowndSignInUserType.ExistingUser, response.rownd?.appVariantUserType)
        assertEquals("app_123", response.rownd?.appId)
        assertEquals("user_456", response.rownd?.appUserId)
    }

    @Test
    fun `SignInUpResponse deserializes when rownd field is absent`() {
        val payload = """{"status": "OK"}"""

        val response = json.decodeFromString(SignInUpResponse.serializer(), payload)

        assertEquals("OK", response.status)
        assertNull(response.rownd)
        assertEquals(RowndSignInUserType.ExistingUser, response.userType)
    }

    @Test
    fun `denial may omit user and retain the server reason`() {
        val response = json.decodeFromString(
            SignInUpResponse.serializer(),
            """{"status":"SIGN_IN_UP_NOT_ALLOWED","reason":"SIGN_IN_METHOD_DISCONNECTED"}""",
        )

        assertEquals("SIGN_IN_UP_NOT_ALLOWED", response.status)
        assertEquals("SIGN_IN_METHOD_DISCONNECTED", response.reason)
        assertNull(response.user)
    }

    @Test
    fun `createdNewRecipeUser is only a fallback for absent Rownd user type`() {
        val payload = """{"status":"OK","createdNewRecipeUser":true,"user":{"id":"session-user"}}"""
        val response = json.decodeFromString(SignInUpResponse.serializer(), payload)
        assertEquals(true, response.createdNewRecipeUser)
        assertEquals(RowndSignInUserType.NewUser, response.userType)
        val existing = json.decodeFromString(SignInUpResponse.serializer(), payload.replace("true", "false"))
        assertEquals(RowndSignInUserType.ExistingUser, existing.userType)
        val explicit = json.decodeFromString(
            SignInUpResponse.serializer(),
            payload.dropLast(1) + ""","rownd":{"user_type":"existing_user"}}""",
        )
        assertEquals(RowndSignInUserType.ExistingUser, explicit.userType)
    }
}
