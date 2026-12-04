package io.rownd.android

import io.rownd.android.models.network.SignInLinkApi
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.URI
import java.net.URLDecoder
import java.util.Base64

class CompactLinkConfigTest {

    private val compactLink = "https://rownd-hub.supertokens.com/account/login?preAuthSessionId=pre%2Bauth&d=m&f=l#link-code"

    @Test
    fun `compact sign-in link gets the app config injected before the fragment`() {
        val hubUrl = inject(compactLink)

        assertEquals(
            "https://rownd-hub.supertokens.com/account/login?preAuthSessionId=pre%2Bauth&d=m&f=l" +
                "&config=eyJhcHBLZXkiOiJhcHAta2V5Iiwic3VwZXJ0b2tlbnMiOnsiYXBwSW5mbyI6eyJhcGlEb21haW4iOiJodHRwczovL2FwaS5leGFtcGxlLmNvbSIsImFwaUJhc2VQYXRoIjoiL2F1dGgifX0sImRpc3BsYXlDb250ZXh0IjoibW9iaWxlX2FwcCIsImxpbmtDYXBhYmlsaXRpZXMiOlsiY29tcGFjdCJdfQ%3D%3D" +
                "#link-code",
            hubUrl,
        )
        assertEquals(expectedConfigJson("app-key"), decodeConfig(hubUrl))
    }

    @Test
    fun `injected config percent-encodes base64 plus slash and padding`() {
        val withPlus = inject(compactLink, appKey = "key~")
        assertTrue(withPlus.contains("%2B") && withPlus.contains("%3D"))
        assertEquals(expectedConfigJson("key~"), decodeConfig(withPlus))

        val withSlash = inject(compactLink, appKey = "key?")
        assertTrue(withSlash.contains("%2F") && withSlash.contains("%3D"))
        assertEquals(expectedConfigJson("key?"), decodeConfig(withSlash))

        for (hubUrl in listOf(withPlus, withSlash)) {
            val configParam = URI(hubUrl).rawQuery.split('&').single { it.startsWith("config=") }
            assertFalse(configParam.removePrefix("config=").any { it in "+/=" })
        }
    }

    @Test
    fun `injected config escapes JSON special characters`() {
        val hubUrl = inject(compactLink, appKey = "a\"b\\c")

        assertEquals("""{"appKey":"a\"b\\c","supertokens":{"appInfo":{"apiDomain":"https://api.example.com","apiBasePath":"/auth"}},"displayContext":"mobile_app","linkCapabilities":["compact"]}""", decodeConfig(hubUrl))
    }

    @Test
    fun `compact link rebuilt from an app link gets config on the configured hub`() {
        val rebuilt = SignInLinkApi.toHubUrl(
            rawUrl = "https://stardust.rownd-hub.supertokens.com/account/login?preAuthSessionId=abc&d=m#code",
            deepLinkScheme = "rowndsupertokens",
            hubBaseUrl = "https://rownd-hub.supertokens.com",
        )!!
        val hubUrl = inject(rebuilt)

        assertTrue(hubUrl.startsWith("https://rownd-hub.supertokens.com/account/login?preAuthSessionId=abc&d=m&config="))
        assertTrue(hubUrl.endsWith("#code"))
        assertEquals(expectedConfigJson("app-key"), decodeConfig(hubUrl))
    }

    @Test
    fun `HTTPS and custom scheme short links rebuild to account login with config`() {
        val query = "preAuthSessionId=pre%2Bauth&r=%2Fprofile%3Ftab%3Dsecurity%26x%2B1"
        val fragment = "link%2dcode%2B1"
        val hubBaseUrl = "https://rownd-hub.supertokens.com"
        val deepLinkScheme = "rowndsupertokens"
        val expectedUrl = "$hubBaseUrl/account/login?$query#$fragment"

        for (origin in listOf("https://stardust.rownd-hub.supertokens.com/l", "$deepLinkScheme://l")) {
            val rawUrl = "$origin?$query#$fragment"
            assertTrue(SignInLinkApi.isSupportedDeepLink(rawUrl, deepLinkScheme, hubBaseUrl))
            val rebuilt = requireNotNull(SignInLinkApi.toHubUrl(rawUrl, deepLinkScheme, hubBaseUrl))
            assertEquals(expectedUrl, rebuilt)

            val hubUrl = inject(rebuilt, appKey = null)
            assertTrue(hubUrl.startsWith("$hubBaseUrl/account/login?$query&config="))
            assertEquals(fragment, URI(hubUrl).rawFragment)
            val expectedConfig = Json.parseToJsonElement(expectedConfigJson("app-key")).jsonObject - "appKey"
            assertEquals(expectedConfig, Json.parseToJsonElement(decodeConfig(hubUrl)).jsonObject)
        }
    }

    @Test
    fun `compact link without a fragment gets config appended`() {
        val hubUrl = inject("https://rownd-hub.supertokens.com/account/login?preAuthSessionId=abc")

        assertTrue(hubUrl.startsWith("https://rownd-hub.supertokens.com/account/login?preAuthSessionId=abc&config="))
        assertEquals(expectedConfigJson("app-key"), decodeConfig(hubUrl))
    }

    @Test
    fun `links that already carry config or are not compact sign-in links stay unchanged`() {
        val unchanged = listOf(
            "https://rownd-hub.supertokens.com/account/login?preAuthSessionId=abc&appKey=other#code",
            "https://rownd-hub.supertokens.com/account/login?preAuthSessionId=abc&apiDomain=https%3A%2F%2Fapi.other.com&apiBasePath=%2Fauth#code",
            "https://rownd-hub.supertokens.com/account/login?preAuthSessionId=abc&config=e30%3D#code",
            "https://rownd-hub.supertokens.com/account/login?preAuthSessionId=abc&config#code",
            "https://rownd-hub.supertokens.com/account/login?preAuthSessionId=abc&app%4Bey=other#code",
            "https://rownd-hub.supertokens.com/account/login?token=abc#code",
            "https://rownd-hub.supertokens.com/account/login#code",
            "https://rownd-hub.supertokens.com/account/verify-email?preAuthSessionId=abc&token=t#code",
            "https://rownd-hub.supertokens.com/account/verify-email?token=t&tenantId=public",
        )

        for (url in unchanged) {
            assertEquals(url, inject(url))
        }
    }

    @Test
    fun `compact link gets config without an app key when the SDK has no app key`() {
        val expected = Json.parseToJsonElement(expectedConfigJson("app-key")).jsonObject - "appKey"
        val config = Json.parseToJsonElement(decodeConfig(inject(compactLink, appKey = null))).jsonObject

        assertEquals(expected, config)
    }

    @Test
    fun `empty and whitespace app keys are omitted from injected config`() {
        val expected = Json.parseToJsonElement(expectedConfigJson("app-key")).jsonObject - "appKey"
        for (appKey in listOf("", " \t")) {
            val config = Json.parseToJsonElement(decodeConfig(inject(compactLink, appKey = appKey))).jsonObject
            assertEquals(expected, config)
        }
    }

    @Test
    fun `compact link stays unchanged when the SDK has no API domain`() {
        for (apiDomain in listOf(null, "", " \t")) {
            assertEquals(compactLink, inject(compactLink, apiDomain = apiDomain))
        }
    }

    @Test
    fun `compact link gets the default API base path when none is set`() {
        for (apiBasePath in listOf(null, "", " \t")) {
            assertEquals(expectedConfigJson("app-key"), decodeConfig(inject(compactLink, apiBasePath = apiBasePath)))
        }
    }

    @Test
    fun `untrusted hosts are still rejected before any config is injected`() {
        val rebuilt = SignInLinkApi.toHubUrl(
            rawUrl = "https://evil.example.com/account/login?preAuthSessionId=abc#code",
            deepLinkScheme = "rowndsupertokens",
            hubBaseUrl = "https://rownd-hub.supertokens.com",
        )

        assertEquals(null, rebuilt)
    }

    private fun inject(
        hubUrl: String,
        appKey: String? = "app-key",
        apiDomain: String? = "https://api.example.com",
        apiBasePath: String? = "/auth",
    ) = SignInLinkApi.withCompactLinkConfig(hubUrl, appKey, apiDomain, apiBasePath)

    private fun expectedConfigJson(appKey: String) =
        """{"appKey":"$appKey","supertokens":{"appInfo":{"apiDomain":"https://api.example.com","apiBasePath":"/auth"}},"displayContext":"mobile_app","linkCapabilities":["compact"]}"""

    // Mirrors the Hub: `searchParams.get('config')` then `atob`.
    private fun decodeConfig(hubUrl: String): String {
        val values = URI(hubUrl).rawQuery.split('&')
            .filter { it.substringBefore('=') == "config" }
            .map { URLDecoder.decode(it.substringAfter('='), Charsets.UTF_8.name()) }
        return String(Base64.getDecoder().decode(values.single()), Charsets.UTF_8)
    }
}
