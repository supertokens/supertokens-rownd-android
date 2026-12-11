package io.rownd.android.models.repos

import android.content.Context
import android.util.Log
import com.auth0.android.jwt.JWT
import io.ktor.client.call.body
import io.ktor.client.plugins.expectSuccess
import io.ktor.client.plugins.retry
import io.ktor.client.request.post
import io.ktor.client.request.preparePost
import io.ktor.client.request.headers
import io.ktor.client.request.setBody
import io.ktor.http.encodeURLPathPart
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.HttpStatement
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.rownd.android.Rownd
import io.rownd.android.RowndSignInUserType
import io.rownd.android.models.domain.AuthState
import io.rownd.android.models.network.SignInUpResponse
import io.rownd.android.models.network.SignOutRequestBody
import io.rownd.android.models.network.SignOutResponse
import io.rownd.android.util.AuthenticatedApiClient
import io.rownd.android.util.GoogleSignInUpBody
import io.rownd.android.util.LegacyMigrationApiClient
import io.rownd.android.util.RECONNECT_ACCOUNT_CHANGED
import io.rownd.android.util.RECONNECT_UNAUTHORISED
import io.rownd.android.util.ReconnectMarker
import io.rownd.android.util.RowndContext
import io.rownd.android.util.RowndException
import io.rownd.android.util.SignInUpRefusedException
import io.rownd.android.util.SuperTokensSessionBridge
import io.rownd.android.util.exchangeGoogleCredential
import io.rownd.android.util.shouldLinkThirdPartyToSession
import io.rownd.android.util.verifyGoogleReconnect
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrl
import kotlinx.serialization.SerialName
import java.util.Date
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class AuthRepo @Inject constructor() {
    @Inject
    lateinit var rowndContext: RowndContext

    @Inject
    lateinit var stateRepo: StateRepo

    @Inject
    lateinit var userRepo: UserRepo

    @Inject
    lateinit var signInRepo: SignInRepo

    @Inject
    lateinit var authenticatedApiClient: AuthenticatedApiClient

    @Inject
    lateinit var legacyMigrationApiClient: LegacyMigrationApiClient

    private val legacyMigrationMutex = Mutex()
    private var legacyMigrationJob: Deferred<Unit>? = null
    private val migrationGeneration = AtomicLong()
    private data class LegacyAttempt(
        val generation: Long,
        val auth: AuthState,
        val signOutGeneration: Long = SuperTokensSessionBridge.currentSignOutGeneration(),
    )

    internal suspend fun getLatestAuthState(forceRefresh: Boolean = false): AuthState? {
        val context = rowndContext.client?.appHandleWrapper?.app?.get()?.applicationContext
            ?: return null
        return SuperTokensSessionBridge.resolveAuthState(context, stateRepo.getStore(), forceRefresh)
    }

    internal suspend fun getAccessToken(): String? = getLatestAuthState()?.accessToken

    internal fun adoptUnverifiedSession(): String? {
        val context = rowndContext.client?.appHandleWrapper?.app?.get()?.applicationContext
            ?: return null
        return SuperTokensSessionBridge.adoptUnverifiedSession(context, stateRepo.getStore())
    }

    internal suspend fun refreshAccessToken(): String? = getLatestAuthState(forceRefresh = true)?.accessToken

    internal suspend fun migrateLegacySessionIfNeeded(context: Context) {
        val job = legacyMigrationMutex.withLock {
            legacyMigrationJob?.takeIf { it.isActive }
                ?: CoroutineScope(Dispatchers.IO).async { runLegacyMigration(context) }
                    .also { legacyMigrationJob = it }
        }

        job.await()
    }

    private fun isCurrent(attempt: LegacyAttempt): Boolean {
        val auth = stateRepo.state.value.auth
        return migrationGeneration.get() == attempt.generation &&
            SuperTokensSessionBridge.currentSignOutGeneration() == attempt.signOutGeneration &&
            auth.accessToken == attempt.auth.accessToken && auth.refreshToken == attempt.auth.refreshToken
    }

    private suspend fun getUsableSuperTokensAccessToken(context: Context): String? {
        val accessToken = SuperTokensSessionBridge.getAccessToken(context) ?: return null
        return accessToken.takeIf {
            !SuperTokensSessionBridge.getRefreshToken(context).isNullOrBlank() &&
                !SuperTokensSessionBridge.getFrontToken(context).isNullOrBlank()
        }
    }

    private fun updateAttempt(attempt: LegacyAttempt, auth: AuthState, clearUser: Boolean = false) {
        stateRepo.getStore().dispatch(StateAction.CompleteLegacyMigration(
            expected = attempt.auth, value = auth, clearUser = clearUser,
            isCurrent = { migrationGeneration.get() == attempt.generation &&
                SuperTokensSessionBridge.currentSignOutGeneration() == attempt.signOutGeneration },
        ))
    }

    // All native Hub authentication commits use this lock too. A session established while the
    // request was in flight takes precedence over any migration failure or returned credentials.
    private suspend fun finishMigration(
        context: Context, attempt: LegacyAttempt, clearLegacy: Boolean = false,
    ) = SuperTokensSessionBridge.sessionMutationMutex.withLock {
        if (!isCurrent(attempt)) return@withLock
        val accessToken = try {
            getUsableSuperTokensAccessToken(context)
        } catch (ex: CancellationException) {
            throw ex
        } catch (ex: Exception) {
            Log.w("Rownd.Auth", "Could not read a usable SuperTokens session during migration completion")
            null
        }
        if (!isCurrent(attempt)) return@withLock
        if (accessToken != null) {
            updateAttempt(attempt, AuthState(accessToken = accessToken))
        } else {
            updateAttempt(attempt, if (clearLegacy) AuthState() else attempt.auth.copy(isLoading = false),
                clearUser = clearLegacy)
        }
    }

    private suspend fun runLegacyMigration(context: Context) {
        val auth = stateRepo.state.value.auth
        if (auth.accessToken?.let(SuperTokensSessionBridge::isLikelySuperTokensToken) == true) return
        val credential = auth.refreshToken?.takeIf { it.isNotBlank() }
            ?: auth.accessToken?.takeIf { it.isNotBlank() }
            ?: return
        if (SuperTokensSessionBridge.isLikelySuperTokensToken(credential)) return
        val attempt = LegacyAttempt(migrationGeneration.incrementAndGet(), auth)
        try {
            if (getUsableSuperTokensAccessToken(context) != null) {
                finishMigration(context, attempt)
                return
            }
            if (!isCurrent(attempt)) return
            updateAttempt(attempt, attempt.auth.copy(isLoading = true))
        } catch (ex: CancellationException) {
            throw ex
        } catch (ex: Exception) {
            Log.e("Rownd.Auth", "Legacy session migration preflight failed", ex)
            finishMigration(context, attempt)
            return
        }
        migrateLegacyCredential(context, attempt, credential)
    }

    private suspend fun migrateLegacyCredential(context: Context, attempt: LegacyAttempt, credential: String) {
        if (!isCurrent(attempt)) return
        val request = try {
            prepareLegacyMigration(credential)
        } catch (ex: CancellationException) {
            throw ex
        } catch (ex: Exception) {
            Log.e("Rownd.Auth", "Legacy migration request preparation failed", ex)
            finishMigration(context, attempt)
            return
        }
        var requestStarted = false
        repeat(2) { retry ->
            try {
                if (!isCurrent(attempt)) return
                if (getUsableSuperTokensAccessToken(context) != null) {
                    finishMigration(context, attempt)
                    return
                }
                requestStarted = true
                val response = request.execute()
                when {
                    response.status.value in 200..299 -> {
                        val accessToken = response.headers["st-access-token"]
                        val refreshToken = response.headers["st-refresh-token"]
                        val frontToken = response.headers["front-token"]
                        if (accessToken.isNullOrBlank() || refreshToken.isNullOrBlank() || frontToken.isNullOrBlank()) {
                            throw RowndException("Migration response missing SuperTokens session headers")
                        }
                        validateMigrationSessionHeaders(accessToken, frontToken)
                        val adoptedToken = SuperTokensSessionBridge.sessionMutationMutex.withLock {
                            if (!isCurrent(attempt)) return
                            val existingAccessToken = getUsableSuperTokensAccessToken(context)
                            if (!isCurrent(attempt)) return
                            if (existingAccessToken == null) {
                                SuperTokensSessionBridge.bootstrapSessionIfCurrent(context, accessToken, refreshToken, frontToken,
                                    response.headers["anti-csrf"], replaceExisting = false,
                                    expectedSignOutGeneration = attempt.signOutGeneration, isCurrent = { isCurrent(attempt) })
                            }
                            val adoptedAccessToken = existingAccessToken ?: getUsableSuperTokensAccessToken(context)
                            if (!isCurrent(attempt)) return
                            if (adoptedAccessToken != null) {
                                updateAttempt(attempt, AuthState(accessToken = adoptedAccessToken))
                                adoptedAccessToken
                            } else {
                                throw RowndException("Migration response did not establish a usable SuperTokens session")
                            }
                        }
                        stateRepo.hydrateProfileOnFirstResume(adoptedToken)
                        return
                    }
                    else -> throw RowndException("Legacy session migration failed with HTTP ${response.status.value}")
                }
            } catch (ex: CancellationException) {
                throw ex
            } catch (ex: Exception) {
                if (retry == 1) {
                    Log.e("Rownd.Auth", "Legacy session migration failed", ex)
                    // Pre-request SDK/preflight failures retain credentials. Once migration was
                    // attempted, exhausted failures abandon only the still-owned legacy session.
                    finishMigration(context, attempt, clearLegacy = requestStarted)
                }
            }
        }
    }

    private fun validateMigrationSessionHeaders(accessToken: String, frontToken: String) {
        val now = System.currentTimeMillis()
        val valid = runCatching {
            SuperTokensSessionBridge.isLikelySuperTokensToken(accessToken) &&
                (JWT(accessToken).expiresAt?.time ?: 0) > now &&
                SuperTokensSessionBridge.isValidFrontToken(frontToken, minExpiryMillis = now)
        }.getOrDefault(false)
        if (!valid) throw RowndException("Migration response contains malformed or expired session headers")
    }

    private suspend fun prepareLegacyMigration(legacyCredential: String): HttpStatement {
        val st = stateRepo.state.value.appConfig.config.supertokens
        val apiDomain = st.appInfo.apiDomain.ifBlank { rowndContext.config.apiUrl }
        val apiBasePath = st.appInfo.apiBasePath ?: "/auth"

        val endpoint = "$apiDomain$apiBasePath/plugin/rownd/migrate"
        val request = legacyMigrationApiClient.client.preparePost(endpoint) {
            expectSuccess = false
            headers {
                remove("x-rownd-app-key")
                append(HttpHeaders.Authorization, "Bearer $legacyCredential")
                append("rid", "session")
                append("fdi-version", "1.18")
                append("st-auth-mode", "header")
            }
        }
        // Ktor accepts some URLs (e.g. non-HTTP schemes) that OkHttp rejects before dispatch.
        endpoint.toHttpUrl()
        return request
    }

    internal fun sessionRevocationUrl(): String? {
        val appInfo = stateRepo.state.value.appConfig.config.supertokens.appInfo
        val apiDomain = appInfo.apiDomain.ifBlank {
            rowndContext.config.supertokens.appInfo.apiDomain.ifBlank { rowndContext.config.apiUrl }
        }
        if (apiDomain.isBlank()) return null
        val apiBasePath = appInfo.apiBasePath ?: rowndContext.config.supertokens.appInfo.apiBasePath ?: rowndContext.config.apiBasePath
        return "$apiDomain$apiBasePath/signout"
    }

    internal suspend fun revokeSignedOutSession(session: SuperTokensSessionBridge.SignedOutSession, url: String?) {
        if (url == null) throw RowndException("Cannot revoke session without an API domain")
        var response = postSignedOutSession(url, session.accessToken, session.antiCSRF)
        if (response.status == HttpStatusCode.Unauthorized) {
            val refreshToken = session.refreshToken?.takeIf { it.isNotBlank() }
                ?: throw RowndException("Session revocation requires refresh but no captured refresh credential is available")
            // Refresh only the captured session. SDK refresh would install A's rotated tokens over B.
            val refreshed = postSignedOutSession("${url.removeSuffix("/signout")}/session/refresh", refreshToken, session.antiCSRF)
            if (refreshed.status == HttpStatusCode.Unauthorized) return
            if (refreshed.status.value !in 200..299) {
                throw RowndException("Signed-out session refresh failed with HTTP ${refreshed.status.value}; remote revocation unconfirmed")
            }
            val accessToken = refreshed.headers["st-access-token"]?.takeIf { it.isNotBlank() }
                ?: throw RowndException("Signed-out session refresh missing access token; remote revocation unconfirmed")
            val antiCSRF = refreshed.headers["anti-csrf"] ?: session.antiCSRF
            response = postSignedOutSession(url, accessToken, antiCSRF)
        }
        if (response.status.value !in 200..299) {
            throw RowndException("Session revocation failed with HTTP ${response.status.value}; remote revocation unconfirmed")
        }
    }

    private suspend fun postSignedOutSession(url: String, token: String, antiCSRF: String?): HttpResponse =
        legacyMigrationApiClient.client.post(url) {
            expectSuccess = false
            retry { maxRetries = 0 }
            headers {
                remove("x-rownd-app-key")
                append(HttpHeaders.Authorization, "Bearer $token")
                append("rid", "session")
                append("fdi-version", "1.18")
                append("st-auth-mode", "header")
                antiCSRF?.takeIf { it.isNotBlank() }?.let { append("anti-csrf", it) }
            }
        }

    internal suspend fun exchangeGoogleIdToken(
        idToken: String,
        context: Context = rowndContext.client?.appHandleWrapper?.app?.get()?.applicationContext
            ?: throw RowndException("No application context available"),
        emailChangeSignIn: Boolean = false,
        purpose: String? = null,
        reconnect: ReconnectMarker? = null,
        isCurrent: () -> Boolean = { true },
    ): SignInUpResponse {
        val state = stateRepo.state.value
        val previousToken = SuperTokensSessionBridge.storedAccessToken(context)
        val reconnectSession = reconnect?.let {
            check(!emailChangeSignIn)
            val session = SuperTokensSessionBridge.sessionIdentity(previousToken)
                ?: throw SignInUpRefusedException(RECONNECT_UNAUTHORISED, null)
            if (session.userId != reconnect.expectedUserId) {
                throw SignInUpRefusedException("SIGN_IN_UP_NOT_ALLOWED", RECONNECT_ACCOUNT_CHANGED)
            }
            if (session.tenantId.isNullOrBlank()) throw SignInUpRefusedException(RECONNECT_UNAUTHORISED, null)
            session
        }
        val reconnectTenant = reconnectSession?.tenantId
        val shouldLink = shouldLinkThirdPartyToSession(purpose, emailChangeSignIn)
        val st = state.appConfig.config.supertokens
        val apiDomain = st.appInfo.apiDomain
        val apiBasePath = st.appInfo.apiBasePath ?: "/auth"

        val signinUpUrl = buildString {
            append(apiDomain)
            append(apiBasePath)
            // The SDK resolves the provider in the URL tenant before it reads the session.
            reconnectTenant?.takeUnless { it == "public" }?.let {
                append("/")
                append(it.encodeURLPathPart())
            }
            append("/signinup")
            rowndContext.config.appVariantId?.takeIf { it.isNotEmpty() }?.let {
                append("?app_variant_id=")
                append(java.net.URLEncoder.encode(it, Charsets.UTF_8.name()))
            }
        }
        if (emailChangeSignIn) {
            return exchangeEmailChangeGoogleIdToken(idToken, context, signinUpUrl, "$apiDomain$apiBasePath/signout", isCurrent)
        }
        if (!isCurrent()) throw CancellationException("Sign-in presentation was superseded")
        val response = authenticatedApiClient.client.exchangeGoogleCredential(
            signinUpUrl, idToken, shouldLink, reconnect, reconnectSession?.handle,
        )

        if (reconnect != null && reconnectTenant != null) {
            response.verifyGoogleReconnect(reconnect, reconnectTenant)
            if (!SuperTokensSessionBridge.sameSession(previousToken, SuperTokensSessionBridge.storedAccessToken(context))) {
                throw SignInUpRefusedException("SIGN_IN_UP_NOT_ALLOWED", RECONNECT_ACCOUNT_CHANGED)
            }
            if (!isCurrent()) throw CancellationException("Reconnect presentation was superseded")
            return response
        }

        if (response.status != "OK") throw SignInUpRefusedException(response.status, response.reason)
        if (!isCurrent()) throw CancellationException("Sign-in presentation was superseded")
        val adopted = SuperTokensSessionBridge.syncRowndAuthStateFromSuperTokens(
            context, stateRepo.getStore(), isCurrent, commitsSignIn = true,
        ) { token ->
            // First-factor sign-in must not report success using the unrelated session it started
            // with. Linking, on the other hand, keeps its session (possibly with refreshed claims).
            SuperTokensSessionBridge.isSameSession(previousToken, token) == shouldLink
        }
        if (!isCurrent()) throw CancellationException("Sign-in presentation was superseded")
        check(adopted) { "Native session was not adopted" }
        signInRepo.setLastSignInMethod("google")

        return response
    }

    private suspend fun exchangeEmailChangeGoogleIdToken(
        idToken: String,
        context: Context,
        signinUpUrl: String,
        revocationUrl: String,
        isCurrent: () -> Boolean,
    ): SignInUpResponse {
        val previousToken = SuperTokensSessionBridge.storedAccessToken(context)
        val generation = SuperTokensSessionBridge.currentSignOutGeneration()
        if (!isCurrent()) throw CancellationException("Email-change sign-in was superseded")
        // The interceptor would install response headers before we can reject a newly created user.
        val http = legacyMigrationApiClient.client.post(signinUpUrl) {
            expectSuccess = false
            retry { maxRetries = 0 }
            headers {
                append("rid", "thirdparty")
                append("fdi-version", "3.1")
                append("st-auth-mode", "header")
            }
            setBody(GoogleSignInUpBody(
                thirdPartyId = "google",
                oAuthTokens = mapOf("id_token" to idToken),
                intent = "sign_in",
                shouldTryLinkingWithSessionUser = false,
            ))
        }
        val issued = http.headers["st-access-token"]?.takeIf { it.isNotBlank() }?.let {
            SuperTokensSessionBridge.SignedOutSession(it, http.headers["st-refresh-token"], http.headers["anti-csrf"])
        }
        var adopted = false
        try {
            check(http.status == HttpStatusCode.OK) { "Email-change sign-in failed with HTTP ${http.status.value}" }
            val response = http.body<SignInUpResponse>()
            if (response.status != "OK") throw SignInUpRefusedException(response.status, response.reason)
            if (response.userType == RowndSignInUserType.NewUser) return response

            fun ownsSession() = SuperTokensSessionBridge.storedAccessToken(context) == previousToken && isCurrent()
            val refreshToken = issued?.refreshToken
            check(issued != null && !refreshToken.isNullOrBlank() &&
                !SuperTokensSessionBridge.isSameSession(previousToken, issued.accessToken)) { "Native session was not issued" }
            withContext(Dispatchers.IO) {
                SuperTokensSessionBridge.sessionMutationMutex.withLock {
                    SuperTokensSessionBridge.bootstrapSessionIfCurrent(
                        context, issued.accessToken, refreshToken, http.headers["front-token"], issued.antiCSRF,
                        replaceExisting = true, expectedSignOutGeneration = generation, commitsSignIn = true,
                        isCurrent = ::ownsSession,
                        onCommitted = {
                            adopted = true
                            stateRepo.getStore().dispatch(StateAction.AdoptNativeSession(issued.accessToken))
                        },
                    )
                }
            }
            if (!isCurrent() || generation != SuperTokensSessionBridge.currentSignOutGeneration()) {
                throw CancellationException("Email-change sign-in was superseded")
            }
            check(adopted) { "Native session was not adopted" }
            signInRepo.setLastSignInMethod("google")
            return response
        } finally {
            if (!adopted && issued != null && !SuperTokensSessionBridge.isSameSession(previousToken, issued.accessToken)) {
                withContext(NonCancellable) {
                    if (!SuperTokensSessionBridge.isSameSession(SuperTokensSessionBridge.storedAccessToken(context), issued.accessToken)) {
                        try {
                            revokeSignedOutSession(issued, revocationUrl)
                        } catch (error: Exception) {
                            Log.w("Rownd.Auth", "Could not revoke unadopted Google session (${error.javaClass.simpleName})")
                        }
                    }
                }
            }
        }
    }

    fun signOutUser() {
        val signOutRequest = SignOutRequestBody(
            signOutAll = true
        )
        signOutUserAsync(signOutRequest)
    }

    @Synchronized
    @Throws(RowndException::class)
    internal fun signOutUserAsync(signOutRequest: SignOutRequestBody): Deferred<SignOutResponse?>{
        return CoroutineScope(Dispatchers.IO).async {
            try {
                signOutUser(signOutRequest)
                Rownd.signOut()
                return@async null
            } catch(ex: Exception) {
                Log.e("Rownd.Auth", "Failed to sign out user from all sessions:", ex)
                throw RowndException("Failed to sign out user from all sessions: ${ex.message}")
            }
        }
    }

    internal fun isJwtExpiredWithMargin(jwt: JWT): Boolean {
        if (jwt.expiresAt == null) {
            return false
        }

        val currentTime = rowndContext.kronosClock?.getCurrentTimeMs() ?: System.currentTimeMillis()
        val currentDateWithMargin = Date(currentTime + (60 * 1000)) // Add 60 sec margin to current Date

        return currentDateWithMargin.after(jwt.expiresAt)
    }

    suspend fun signOutUser(requestBody: SignOutRequestBody) : SignOutResponse {
        val st = stateRepo.state.value.appConfig.config.supertokens
        val apiDomain = st.appInfo.apiDomain
        val apiBasePath = st.appInfo.apiBasePath ?: "/auth"

        return authenticatedApiClient.client.post("$apiDomain$apiBasePath/plugin/rownd/signout") {
            headers { remove("x-rownd-app-key") }
            setBody(requestBody)
        }.body()
    }

}
