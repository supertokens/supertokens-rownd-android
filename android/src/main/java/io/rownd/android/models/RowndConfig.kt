package io.rownd.android.models

import android.content.Context
import android.util.Base64
import android.util.Log
import androidx.core.net.toUri
import io.rownd.android.models.domain.AuthState
import io.rownd.android.models.domain.SuperTokensConfig
import io.rownd.android.models.repos.AuthRepo
import io.rownd.android.models.repos.SignInRepo
import io.rownd.android.models.repos.StateRepo
import io.rownd.android.models.repos.UserRepo
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import javax.inject.Inject

val json = Json { encodeDefaults = true }

@OptIn(ExperimentalSerializationApi::class)
@Serializable
data class RowndConfig(
    var appKey: String? = null,
    var appVariantId: String? = null,
    var baseUrl: String = "https://rownd-hub.supertokens.com",
    var apiUrl: String = "",
    var apiBasePath: String = DEFAULT_API_BASE_PATH,
    var deepLinkScheme: String = "rowndsupertokens",
    var supertokens: SuperTokensConfig = SuperTokensConfig(),
    var postSignInRedirect: String? = "NATIVE_APP",
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    var appleIdCallbackUrl: String? = null,
    var customizations: RowndCustomizations = RowndCustomizations(),
    var defaultRequestTimeout: Long = 15000L,
    var defaultNumApiRetries: Int = 5,
    @Transient
    var subdomainExtension: String = ".rownd-hub.supertokens.com",
    @Transient
    var forceInstantUserConversion: Boolean = false,
    @Transient
    var enableDebugMode: Boolean = false,
    @Transient
    var enableSmartLinkPasteBehavior: Boolean = true,

    // Internals
    @Transient
    internal var stateFileName: String = "rownd_state.json",
    @Transient
    internal var pendingHubDeepLinkUrl: String? = null,
    @Transient
    internal var applicationContext: Context? = null
) {
    @Inject
    @Transient
    lateinit var userRepo: UserRepo

    @Inject
    @Transient
    lateinit var stateRepo: StateRepo

    @Inject
    @Transient
    lateinit var authRepo: AuthRepo

    @Inject
    @Transient
    lateinit var signInRepo: SignInRepo

    suspend fun hubLoaderUrl(restoreSession: Boolean = true): String = hubLoaderRequest(restoreSession).url

    internal data class HubLoaderRequest(val url: String, val accessToken: String?)

    internal suspend fun hubLoaderRequest(restoreSession: Boolean = true): HubLoaderRequest {
        consumePendingHubDeepLinkUrl()?.let { return HubLoaderRequest(it, null) }

        val base64Config = Base64.encodeToString(hubConfigJson().encodeToByteArray(), Base64.NO_WRAP)

        val uriBuilder = "$baseUrl/mobile_app".toUri().buildUpon()
        uriBuilder.appendQueryParameter("config", base64Config)
        hubScriptQueryParams().forEach { (key, value) ->
            uriBuilder.appendQueryParameter(key, value)
        }

        val signInState = signInRepo.get()
        val signInInitStr = signInState.toSignInInitHash()
        uriBuilder.appendQueryParameter("sign_in", signInInitStr)

        val rphInit = try {
            val authState = if (restoreSession) authRepo.getLatestAuthState() ?: AuthState() else AuthState()
            authState.toRphInit(userRepo, applicationContext)
        } catch (error: Exception) {
            Log.d("Rownd.config", "Couldn't compute requested init hash: ${error.message}")
            null
        }
        rphInit?.let { uriBuilder.encodedFragment("rph_init=${it.hash}") }

        return HubLoaderRequest(uriBuilder.build().toString(), rphInit?.accessToken)
    }

    internal fun consumePendingHubDeepLinkUrl(): String? {
        val url = pendingHubDeepLinkUrl
        pendingHubDeepLinkUrl = null
        return url
    }

    /**
     * The `config` JSON the Hub's `/mobile_app` bootstrap reads. `linkCapabilities` lives only here,
     * not on [RowndConfig] itself, so it can't be overridden by apps and other serializer uses stay unchanged.
     */
    internal fun hubConfigJson(): String {
        val config = json.encodeToJsonElement(serializer(), this).jsonObject
        val launchOptions = config.toMutableMap()
        launchOptions["native_capabilities"] = JsonArray(listOf(JsonPrimitive("google_reconnect")))
        if (effectiveHubApiInfo() != null) {
            launchOptions["linkCapabilities"] = JsonArray(SUPPORTED_LINK_CAPABILITIES.map(::JsonPrimitive))
        }
        return JsonObject(launchOptions).toString()
    }

    internal fun hubScriptQueryParams(): List<Pair<String, String>> {
        return buildHubScriptQueryParams(
            supertokens = supertokens,
            fallbackApiDomain = apiUrl,
            fallbackApiBasePath = apiBasePath
        )
    }

    /** The SuperTokens API the Hub is pointed at, or null when no API domain is configured. */
    internal fun effectiveHubApiInfo(): HubApiInfo? {
        return resolveHubApiInfo(
            supertokens = supertokens,
            fallbackApiDomain = apiUrl,
            fallbackApiBasePath = apiBasePath
        )
    }

    internal data class HubApiInfo(val apiDomain: String, val apiBasePath: String)

    internal companion object {
        const val DEFAULT_API_BASE_PATH = "/auth"

        /** Opts into compact magic links: the SDK adds the config they omit when it opens them in the Hub. */
        const val COMPACT_LINK_CAPABILITY = "compact"
        val SUPPORTED_LINK_CAPABILITIES = listOf(COMPACT_LINK_CAPABILITY)

        fun canInjectCompactLinkConfig(apiDomain: String?): Boolean = !apiDomain.isNullOrBlank()

        fun buildHubScriptQueryParams(
            supertokens: SuperTokensConfig,
            fallbackApiDomain: String = "",
            fallbackApiBasePath: String = DEFAULT_API_BASE_PATH,
        ): List<Pair<String, String>> {
            val apiInfo = resolveHubApiInfo(supertokens, fallbackApiDomain, fallbackApiBasePath) ?: return emptyList()
            return listOf(
                "apiDomain" to apiInfo.apiDomain,
                "apiBasePath" to apiInfo.apiBasePath
            )
        }

        private fun resolveHubApiInfo(
            supertokens: SuperTokensConfig,
            fallbackApiDomain: String,
            fallbackApiBasePath: String,
        ): HubApiInfo? {
            val appInfo = supertokens.appInfo
            val apiDomain = appInfo.apiDomain.ifBlank { fallbackApiDomain }
            if (!canInjectCompactLinkConfig(apiDomain)) return null

            val apiBasePath = appInfo.apiBasePath?.takeIf { it.isNotBlank() }
                ?: fallbackApiBasePath.ifBlank { DEFAULT_API_BASE_PATH }
            return HubApiInfo(apiDomain, apiBasePath)
        }
    }
}
