package io.rownd.android

import io.rownd.android.models.RowndHubInteropMessage
import io.rownd.android.models.TriggerSignInWithGoogleMessage
import io.rownd.android.util.AuthLevel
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
        assertTrue(shouldLinkThirdPartyToSession(message.payload?.purpose, false, AuthLevel.Verified, true))
        assertTrue(shouldLinkThirdPartyToSession(message.payload?.purpose, false, null, false))
        assertFalse(shouldLinkThirdPartyToSession("connect-account", false, AuthLevel.Verified, true))
    }

    @Test
    fun `guest and instant upgrades link only with a session`() {
        for (authLevel in listOf(AuthLevel.Guest, AuthLevel.Instant)) {
            assertTrue(shouldLinkThirdPartyToSession(null, false, authLevel, true))
            assertFalse(shouldLinkThirdPartyToSession(null, false, authLevel, false))
        }
        for (authLevel in listOf(null, AuthLevel.Unverified, AuthLevel.Verified)) {
            assertFalse(shouldLinkThirdPartyToSession(null, false, authLevel, true))
        }
    }

    @Test
    fun `email change never links`() {
        assertFalse(shouldLinkThirdPartyToSession("connect_account", true, AuthLevel.Guest, true))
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
