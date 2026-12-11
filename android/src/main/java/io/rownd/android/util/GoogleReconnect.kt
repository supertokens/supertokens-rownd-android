package io.rownd.android.util

import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.plugins.expectSuccess
import io.ktor.client.plugins.retry
import io.ktor.client.request.headers
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.http.HttpStatusCode
import io.rownd.android.models.TriggerSignInWithGooglePayload
import io.rownd.android.models.network.SignInUpResponse
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.Interceptor
import okhttp3.Response
import java.io.IOException

@Serializable
internal data class ReconnectMarker(
    @SerialName("method_id") val methodId: String,
    @SerialName("expected_user_id") val expectedUserId: String,
) {
    companion object {
        fun from(payload: TriggerSignInWithGooglePayload): ReconnectMarker? {
            val methodId = payload.methodId?.takeUnless(String::isBlank) ?: return null
            val userId = payload.expectedUserId?.takeUnless(String::isBlank) ?: return null
            return ReconnectMarker(methodId, userId)
        }
    }
}

@Serializable
@ConsistentCopyVisibility
internal data class ReconnectNotice private constructor(
    @SerialName("sign_in_method_notice") val notice: String,
    val provider: String,
    val reason: String? = null,
) {
    companion object {
        fun from(reason: String?): ReconnectNotice = if (reason == null) {
            ReconnectNotice("reconnected", provider = "google")
        } else {
            ReconnectNotice("reconnect-failed", provider = "google", reason = reason)
        }
    }
}

internal const val RECONNECT_INVALID_REQUEST = "SIGN_IN_METHOD_RECONNECT_INVALID_REQUEST"
internal const val RECONNECT_ACCOUNT_CHANGED = "SIGN_IN_METHOD_ACCOUNT_CHANGED"
internal const val RECONNECT_UNAUTHORISED = "UNAUTHORISED"
internal const val RECONNECT_PROVIDER_UNAVAILABLE = "SIGN_IN_METHOD_PROVIDER_UNAVAILABLE"
private const val RECONNECT_UNVERIFIED = "SIGN_IN_METHOD_OPERATION_INCOMPLETE"
internal const val RECONNECT_SESSION_HEADER = "X-Rownd-Internal-Reconnect-Session"

internal suspend fun HttpClient.exchangeGoogleCredential(
    url: String,
    idToken: String,
    shouldLink: Boolean,
    reconnect: ReconnectMarker?,
    reconnectSessionHandle: String? = null,
): SignInUpResponse {
    val response = post(url) {
        if (reconnect != null) {
            // Only SuperTokens may recover an early 401. Don't replay an ambiguous network/server failure.
            retry { maxRetries = 0 }
            expectSuccess = false
        }
        headers {
            append("rid", "thirdparty")
            append("fdi-version", "3.1")
            reconnectSessionHandle?.let { append(RECONNECT_SESSION_HEADER, it) }
        }
        setBody(GoogleSignInUpBody(
            thirdPartyId = "google",
            oAuthTokens = mapOf("id_token" to idToken),
            shouldTryLinkingWithSessionUser = reconnect != null || shouldLink,
            reconnect = reconnect,
        ))
    }
    if (reconnect != null && response.status != HttpStatusCode.OK) {
        val status = when (response.status) {
            HttpStatusCode.Unauthorized -> RECONNECT_UNAUTHORISED
            HttpStatusCode.BadRequest -> "BAD_INPUT_ERROR"
            HttpStatusCode.Forbidden -> "INVALID_CLAIMS"
            else -> "GENERAL_ERROR"
        }
        throw SignInUpRefusedException(status, null)
    }
    return response.body()
}

// Runs inside SuperTokensInterceptor, after it supplies the bearer and before it stores token headers.
internal class ReconnectSessionGuard(private val storedAccessToken: () -> String?) : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val expectedHandle = request.header(RECONNECT_SESSION_HEADER) ?: return chain.proceed(request)
        val token = request.header("Authorization")?.substringAfter(' ', missingDelimiterValue = "")
        val sentSession = SuperTokensSessionBridge.sessionIdentity(token)
        fun ownsSession() = sentSession?.handle == expectedHandle &&
            sentSession == SuperTokensSessionBridge.sessionIdentity(storedAccessToken())
        if (!ownsSession()) {
            throw IOException("The session changed before sending Google reconnect")
        }
        val response = chain.proceed(request.newBuilder().removeHeader(RECONNECT_SESSION_HEADER).build())
        val headers = response.newBuilder().removeHeader("st-refresh-token")
        if (!ownsSession() || !response.isSuccessful || response.header("front-token").equals("remove", ignoreCase = true) ||
            sentSession != SuperTokensSessionBridge.sessionIdentity(response.header("st-access-token"))
        ) {
            headers.removeHeader("st-access-token")
                .removeHeader("front-token")
                .removeHeader("anti-csrf")
        }
        return headers.build()
    }
}

internal fun SignInUpResponse.verifyGoogleReconnect(marker: ReconnectMarker, tenantId: String) {
    if (status != "OK") throw SignInUpRefusedException(status, reason)
    val user = user ?: throw SignInUpRefusedException(status, RECONNECT_UNVERIFIED)
    if (user.string("id") != marker.expectedUserId) {
        throw SignInUpRefusedException(status, RECONNECT_ACCOUNT_CHANGED)
    }
    val hasMethod = (user["loginMethods"] as? JsonArray)?.any { item ->
        val method = item as? JsonObject ?: return@any false
        val provider = method["thirdParty"] as? JsonObject
        method.string("recipeId") == "thirdparty" && provider?.string("id") == "google" &&
            (method["tenantIds"] as? JsonArray)?.contains(JsonPrimitive(tenantId)) == true
    } == true
    if (!hasMethod) throw SignInUpRefusedException(status, RECONNECT_UNVERIFIED)
}

private fun JsonObject.string(key: String) = (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content

@Serializable
internal data class GoogleSignInUpBody(
    val thirdPartyId: String,
    val oAuthTokens: Map<String, String>,
    val intent: String? = null,
    val shouldTryLinkingWithSessionUser: Boolean,
    val reconnect: ReconnectMarker? = null,
)
