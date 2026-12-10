package io.rownd.android

import io.rownd.android.models.RowndHubInteropMessage
import io.rownd.android.models.TriggerSignInWithGoogleMessage
import io.rownd.android.util.shouldLinkThirdPartyToSession
import io.rownd.android.util.thirdPartySignInErrorKind
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NativeThirdPartySignInTest {
    @Test
    fun `Hub connect_account purpose opts into linking`() {
        val message = Json.decodeFromString(
            RowndHubInteropMessage.serializer(),
            """{"type":"trigger_sign_in_with_google","payload":{"intent":"sign_in","purpose":"connect_account"}}""",
        ) as TriggerSignInWithGoogleMessage

        assertEquals("connect_account", message.payload?.purpose)
        assertTrue(shouldLinkThirdPartyToSession(message.payload?.purpose, false))
        assertFalse(shouldLinkThirdPartyToSession("connect-account", false))
    }

    @Test
    fun `ordinary sign-in does not link even with a guest or instant session`() {
        assertFalse(shouldLinkThirdPartyToSession(null, false))
    }

    @Test
    fun `email change never links`() {
        assertFalse(shouldLinkThirdPartyToSession("connect_account", true))
    }

    @Test
    fun `policy reasons select the Hub error copy`() {
        assertEquals("disconnected-method", thirdPartySignInErrorKind("SIGN_IN_METHOD_DISCONNECTED"))
        for (reason in listOf("DISCONNECT_OWNER_CHANGED", "DISCONNECT_POLICY_INVALID")) {
            assertEquals("account-review", thirdPartySignInErrorKind(reason))
        }
        assertNull(thirdPartySignInErrorKind("ERR_CODE_020"))
        assertNull(thirdPartySignInErrorKind(null))
    }
}
