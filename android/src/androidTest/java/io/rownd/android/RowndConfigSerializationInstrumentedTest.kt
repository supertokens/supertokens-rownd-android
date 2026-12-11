package io.rownd.android

import android.app.Application
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.rownd.android.models.RowndConfig
import io.rownd.android.models.domain.SuperTokensAppInfo
import io.rownd.android.models.domain.SuperTokensConfig
import io.rownd.android.models.json
import io.rownd.android.models.network.SignInLinkApi
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class RowndConfigSerializationInstrumentedTest {
    @Before
    fun setUp() {
        Rownd._registerActivityLifecycle(
            InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as Application
        )
    }

    @Test
    fun hubConfigOmitsDefaultAppleCallbackButPreservesExplicitOverride() {
        val defaultConfig = Json.parseToJsonElement(
            json.encodeToString(RowndConfig.serializer(), RowndConfig())
        ).jsonObject
        assertFalse(defaultConfig.containsKey("appleIdCallbackUrl"))

        val callbackUrl = "https://api.example.com/auth/callback/apple"
        val overriddenConfig = Json.parseToJsonElement(
            json.encodeToString(RowndConfig.serializer(), RowndConfig(appleIdCallbackUrl = callbackUrl))
        ).jsonObject
        assertEquals(callbackUrl, overriddenConfig["appleIdCallbackUrl"]?.jsonPrimitive?.content)
    }

    @Test
    fun hubConfigAdvertisesCapabilitiesWithoutChangingTheSerializedConfig() {
        val rowndConfig = RowndConfig(apiUrl = "https://api.example.com", appleIdCallbackUrl = "https://api.example.com/apple")
        val serialized = Json.parseToJsonElement(json.encodeToString(RowndConfig.serializer(), rowndConfig)).jsonObject
        val hubConfig = Json.parseToJsonElement(rowndConfig.hubConfigJson()).jsonObject

        assertEquals(JsonArray(listOf(JsonPrimitive("compact"))), hubConfig["linkCapabilities"])
        assertEquals(JsonArray(listOf(JsonPrimitive("google_reconnect"))), hubConfig["native_capabilities"])
        assertFalse(serialized.containsKey("linkCapabilities"))
        assertFalse(serialized.containsKey("native_capabilities"))
        assertEquals(serialized, hubConfig - setOf("linkCapabilities", "native_capabilities"))
    }

    @Test
    fun hubConfigAdvertisesCompactLinksExactlyWhenTheSdkCanInjectConfig() {
        val link = "https://rownd-hub.supertokens.com/account/login?preAuthSessionId=abc#code"
        val cases = listOf(
            RowndConfig(supertokens = SuperTokensConfig(SuperTokensAppInfo(apiDomain = "https://api.example.com"))) to true,
            RowndConfig(appKey = " ", apiUrl = "https://fallback.example.com") to true,
            RowndConfig(appKey = "app-key") to false,
            RowndConfig(apiUrl = " \t", supertokens = SuperTokensConfig(SuperTokensAppInfo(apiDomain = " "))) to false,
        )

        for ((config, expected) in cases) {
            val apiInfo = config.effectiveHubApiInfo()
            val rebuilt = SignInLinkApi.withCompactLinkConfig(link, config.appKey, apiInfo?.apiDomain, apiInfo?.apiBasePath)
            val capabilities = Json.parseToJsonElement(config.hubConfigJson()).jsonObject["linkCapabilities"]

            assertEquals(expected, rebuilt != link)
            assertEquals(if (expected) JsonArray(listOf(JsonPrimitive("compact"))) else null, capabilities)
        }
    }

    @Test
    fun injectedApiInfoIsTheOneSentToTheMobileAppBootstrap() {
        val fromSuperTokens = RowndConfig(
            apiUrl = "https://fallback.example.com",
            apiBasePath = "/fallback",
            supertokens = SuperTokensConfig(SuperTokensAppInfo(apiDomain = "https://api.example.com", apiBasePath = "/custom")),
        )
        assertEquals(RowndConfig.HubApiInfo("https://api.example.com", "/custom"), fromSuperTokens.effectiveHubApiInfo())
        assertEquals(
            listOf("apiDomain" to "https://api.example.com", "apiBasePath" to "/custom"),
            fromSuperTokens.hubScriptQueryParams(),
        )

        val fromFallback = RowndConfig(apiUrl = "https://fallback.example.com", apiBasePath = "/fallback")
        assertEquals(RowndConfig.HubApiInfo("https://fallback.example.com", "/fallback"), fromFallback.effectiveHubApiInfo())

        assertNull(RowndConfig().effectiveHubApiInfo())
    }
}
