package io.rownd.android.models.network

import android.app.Activity
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.Intent.ACTION_VIEW
import android.net.Uri
import android.util.Log
import android.view.View
import androidx.core.net.toUri
import androidx.core.view.doOnLayout
import io.ktor.client.call.body
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.rownd.android.Rownd
import io.rownd.android.RowndSignInType
import io.rownd.android.RowndSignInUserType
import io.rownd.android.models.EmailChangeDescriptor
import io.rownd.android.models.RowndConfig
import io.rownd.android.models.domain.AuthState
import io.rownd.android.models.repos.UserRepo
import io.rownd.android.util.AuthenticatedApiClient
import io.rownd.android.util.EmailChangeContinuation
import io.rownd.android.util.KtorApiClient
import io.rownd.android.util.RowndContext
import io.rownd.android.util.RowndEvent
import io.rownd.android.util.RowndEventType
import io.rownd.android.util.SuperTokensSessionBridge
import io.rownd.android.util.signInCompletedEventData
import io.rownd.android.views.HubPageSelector
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.Base64
import javax.inject.Inject

@Serializable
data class SignInLink(
    val link: String,
    @SerialName("app_user_id")
    val appUserId: String
)

@Serializable
data class SignInAuthenticationResponse(
    @SerialName("access_token")
    val accessToken: String,
    @SerialName("refresh_token")
    val refreshToken: String,
    @SerialName("app_id")
    val appId: String,
    @SerialName("app_user_id")
    val appUserId: String
)

class SignInLinkApi @Inject constructor() {

    @Inject
    lateinit var userRepo: UserRepo

    @Inject
    lateinit var rowndContext: RowndContext

    @Inject
    lateinit var authenticatedApiClient: AuthenticatedApiClient

    @Inject
    lateinit var apiClient: KtorApiClient

    @Inject
    lateinit var config: RowndConfig

    suspend fun createSignInLink() : SignInLink {
        return authenticatedApiClient.client.post("me/auth/magic").body()
    }

    suspend fun authenticateWithSignInLink(url: String) : SignInAuthenticationResponse {
        return apiClient.client.get(url).body()
    }

    internal suspend fun signInWithLink(url: String) {
        var signInUrl = url
        val urlObj = url.toUri()

        if (urlObj.fragment != null) {
            signInUrl = signInUrl.replace("#${urlObj.fragment}", "")
        }

        // Rewrite links to https, since we sometimes send links via SMS
        // without a protocol attached
        signInUrl = signInUrl.replace("http://", "https://")

        try {
            val authBody = authenticateWithSignInLink(signInUrl)

            SuperTokensSessionBridge.commitLegacySignIn(
                Rownd.store,
                AuthState(accessToken = authBody.accessToken, refreshToken = authBody.refreshToken),
            )

            rowndContext.eventEmitter?.emit(
                RowndEvent(
                    event = RowndEventType.SignInCompleted,
                    data = signInCompletedEventData(
                        method = RowndSignInType.SignInLink,
                        userType = RowndSignInUserType.ExistingUser,
                        appVariantUserType = RowndSignInUserType.ExistingUser,
                    )
                )
            )

            userRepo.loadUserAsync().await()
        } catch (err: Exception) {
            Log.e("Rownd.SignInLink", "Exception thrown during auto sign-in attempt (url: ${urlObj.path}):", err)
        }
    }

    internal fun signInWithLinkIfPresentOnIntentOrClipboard(ctx: Activity) {
        if (Rownd.store.currentState.auth.isAuthenticated) {
            return
        }

        if (openDeepLinkIfPresentOnIntent(ctx)) {
            return
        } else if (config.enableSmartLinkPasteBehavior) {
            if (ctx.hasWindowFocus()) {
                // Look on the clipboard
                signInWithLinkFromClipboardIfPresent(ctx)
            } else {
                val rootView = ctx.findViewById<View>(android.R.id.content)
                rootView.doOnLayout {
                    signInWithLinkFromClipboardIfPresent(ctx)
                }
            }
        }
    }

    internal fun openDeepLinkIfPresentOnIntent(ctx: Activity): Boolean {
        return openDeepLinkIfPresentOnIntent(ctx.intent)
    }

    internal fun openDeepLinkIfPresentOnIntent(intent: Intent?): Boolean {
        val action = intent?.action
        val uri = intent?.data

        if (action != ACTION_VIEW || !isConfiguredDeepLink(uri)) {
            return false
        }

        return openDeepLink(uri).also { handled ->
            if (handled) intent.data = null
        }
    }

    private fun signInWithLinkFromClipboardIfPresent(ctx: Activity) {
        val clipboard = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        if (clipboard.primaryClipDescription?.hasMimeType(ClipDescription.MIMETYPE_TEXT_PLAIN) != true) {
            return
        }

        val clipboardText = clipboard.primaryClip?.getItemAt(0)?.text.toString() ?: return
        val potentialSignInLink = clipboardText.toUri() ?: return

        if (!isSupportedDeepLink(potentialSignInLink)) {
            return
        }

        openDeepLink(potentialSignInLink)
        clipboard.setPrimaryClip(ClipData.newPlainText("", ""))
    }

    private fun openDeepLink(uri: Uri?): Boolean {
        val route = routeDeepLink(uri, Rownd.emailChangeContinuation) ?: return false
        Log.d("Rownd.SignInLink", "Opening deep link in hub: ${uri?.path}")
        Rownd.displayHub(HubPageSelector.DeepLink, emailChangeRequestId = route.emailChange?.requestId)
        return true
    }

    internal data class DeepLinkRoute(val hubUrl: String, val emailChange: EmailChangeDescriptor?)

    /** The Hub loads and the email-change continuation claims the same, final URL. */
    internal fun routeDeepLink(uri: Uri?, emailChangeContinuation: EmailChangeContinuation): DeepLinkRoute? {
        val hubUrl = toHubUrl(uri) ?: return null
        config.pendingHubDeepLinkUrl = hubUrl
        return DeepLinkRoute(hubUrl, emailChangeContinuation.claimCallback(hubUrl))
    }

    private fun toHubUrl(uri: Uri?): String? {
        val hubUrl = toHubUrl(
            rawUrl = uri?.toString(),
            deepLinkScheme = config.deepLinkScheme,
            hubBaseUrl = config.baseUrl,
        ) ?: return null
        val apiInfo = config.effectiveHubApiInfo()
        return withCompactLinkConfig(
            hubUrl = hubUrl,
            appKey = config.appKey,
            apiDomain = apiInfo?.apiDomain,
            apiBasePath = apiInfo?.apiBasePath,
        )
    }

    private fun isConfiguredDeepLink(uri: Uri?) : Boolean {
        return isSupportedDeepLink(uri)
    }

    private fun isSupportedDeepLink(uri: Uri?): Boolean {
        return isSupportedDeepLink(
            rawUrl = uri?.toString(),
            deepLinkScheme = config.deepLinkScheme,
            hubBaseUrl = config.baseUrl,
        )
    }

    internal companion object {
        private val allowedHubDeepLinkPaths = setOf(
            COMPACT_LINK_PATH,
            "/account/verify-email",
        )

        private val stagingHubHosts = setOf(
            "staging.supertokens-rownd-hub.pages.dev",
            "supertokens-rownd-hub.pages.dev",
        )

        fun isSupportedDeepLink(
            rawUrl: String?,
            deepLinkScheme: String,
            hubBaseUrl: String,
        ): Boolean {
            val uri = parseUri(rawUrl) ?: return false
            return isConfiguredSchemeDeepLink(uri, deepLinkScheme) || isAllowedHubHttpsDeepLink(uri, hubBaseUrl)
        }

        fun toHubUrl(
            rawUrl: String?,
            deepLinkScheme: String,
            hubBaseUrl: String,
        ): String? {
            val uri = parseUri(rawUrl) ?: return null
            if (!isSupportedDeepLink(rawUrl, deepLinkScheme, hubBaseUrl)) {
                return null
            }

            val incomingPath = when {
                isConfiguredSchemeDeepLink(uri, deepLinkScheme) -> {
                    val host = uri.host?.trim('/') ?: return null
                    val path = uri.rawPath?.trim('/')
                    if (path.isNullOrBlank()) "/$host" else "/$host/$path"
                }
                isAllowedHubHttpsDeepLink(uri, hubBaseUrl) -> uri.rawPath ?: return null
                else -> return null
            }

            val hubPath = if (incomingPath == "/l") COMPACT_LINK_PATH else incomingPath
            if (hubPath !in allowedHubDeepLinkPaths) {
                return null
            }

            val baseUri = parseUri(hubBaseUrl) ?: return null
            val query = uri.rawQuery?.let { "?$it" } ?: ""
            val fragment = uri.rawFragment?.let { "#$it" } ?: ""
            return "${baseUri.scheme}://${baseUri.rawAuthority}$hubPath$query$fragment"
        }

        /**
         * Compact magic links omit the app's config, which the Hub can only resolve for app-specific hosts.
         * Links rebuilt on [hubUrl] get it back as one `config` param, so they also work on the shared Hub host.
         * Full-length links and every other page stay byte-for-byte unchanged.
         */
        fun withCompactLinkConfig(
            hubUrl: String,
            appKey: String?,
            apiDomain: String?,
            apiBasePath: String?,
        ): String {
            if (!RowndConfig.canInjectCompactLinkConfig(apiDomain)) return hubUrl

            val uri = parseUri(hubUrl) ?: return hubUrl
            if (uri.rawPath != COMPACT_LINK_PATH) return hubUrl

            val queryNames = uri.rawQuery?.split('&')?.map { decodeQueryComponent(it.substringBefore('=')) }.orEmpty()
            if (COMPACT_LINK_MARKER !in queryNames || queryNames.any { it in configQueryParams }) return hubUrl

            val config = buildJsonObject {
                if (!appKey.isNullOrBlank()) {
                    put("appKey", appKey)
                }
                putJsonObject("supertokens") {
                    putJsonObject("appInfo") {
                        put("apiDomain", apiDomain)
                        put("apiBasePath", apiBasePath?.takeIf { it.isNotBlank() } ?: RowndConfig.DEFAULT_API_BASE_PATH)
                    }
                }
                put("displayContext", "mobile_app")
                putJsonArray("linkCapabilities") {
                    RowndConfig.SUPPORTED_LINK_CAPABILITIES.forEach { add(it) }
                }
            }
            val encodedConfig = Base64.getEncoder().encodeToString(config.toString().toByteArray(Charsets.UTF_8))
            val configParam = "config=${URLEncoder.encode(encodedConfig, Charsets.UTF_8.name())}"

            val fragmentStart = hubUrl.indexOf('#').takeIf { it >= 0 } ?: hubUrl.length
            return "${hubUrl.substring(0, fragmentStart)}&$configParam${hubUrl.substring(fragmentStart)}"
        }

        private const val COMPACT_LINK_PATH = "/account/login"
        private const val COMPACT_LINK_MARKER = "preAuthSessionId"
        private val configQueryParams = setOf("appKey", "apiDomain", "config")

        private fun decodeQueryComponent(value: String): String =
            runCatching { URLDecoder.decode(value, Charsets.UTF_8.name()) }.getOrDefault(value)

        private fun isConfiguredSchemeDeepLink(uri: URI, deepLinkScheme: String): Boolean {
            return uri.scheme == deepLinkScheme
        }

        private fun isAllowedHubHttpsDeepLink(uri: URI, hubBaseUrl: String): Boolean {
            if (uri.scheme != "https") return false

            val host = uri.host ?: return false
            val configuredHubHost = parseUri(hubBaseUrl)?.host

            return host == configuredHubHost ||
                host == "rownd-hub.supertokens.com" ||
                host.endsWith(".rownd-hub.supertokens.com") ||
                host in stagingHubHosts
        }

        private fun parseUri(rawUrl: String?): URI? {
            if (rawUrl.isNullOrBlank()) return null
            return runCatching { URI(rawUrl) }.getOrNull()
        }
    }
}
