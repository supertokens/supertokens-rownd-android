package io.rownd.android.util

import android.content.Context
import android.os.Looper
import android.util.Log
import java.util.Base64
import com.supertokens.session.EventHandler
import com.supertokens.session.FrontToken
import com.supertokens.session.SuperTokens
import io.rownd.android.models.domain.AuthState
import io.rownd.android.models.Store
import io.rownd.android.models.repos.GlobalState
import io.rownd.android.models.repos.StateAction
import io.rownd.android.models.repos.StateRepo
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.io.IOException

private const val TAG = "Rownd.SuperTokens"
private const val SUPER_TOKENS_PREFS = "supertokens-android-shared-preferences"
private const val ACCESS_TOKEN_STORAGE_KEY = "st-storage-item-st-access-token"
private const val REFRESH_TOKEN_STORAGE_KEY = "st-storage-item-st-refresh-token"
private const val FRONT_TOKEN_STORAGE_KEY = "supertokens-android-fronttoken-key"
private const val LAST_ACCESS_TOKEN_UPDATE_STORAGE_KEY = "st-storage-item-st-last-access-token-update"
private const val ANTI_CSRF_STORAGE_KEY = "supertokens-android-anticsrf-key"

object SuperTokensSessionBridge {
    internal val sessionMutationMutex = Mutex()
    internal var writeSession: (() -> Unit) -> Unit = { write -> write() }
    private val sessionCommitLock = Any()
    private val signOutGeneration = AtomicLong()
    private var signInGeneration = 0L

    internal fun currentSignOutGeneration(): Long = signOutGeneration.get()

    // Reactive refresh on 401 needs only these header credentials, not the SDK's front-token state.
    internal class SignedOutSession(val accessToken: String, val refreshToken: String?, val antiCSRF: String?)

    // Invalidation, local cleanup, and compatibility state reset are synchronous with native
    // writes. Network revocation uses the captured session and must never clear current storage.
    internal fun beginSignOut(context: Context?, isCurrent: () -> Boolean = { true }, resetAuthState: () -> Unit): SignedOutSession? =
        synchronized(sessionCommitLock) {
            if (!isCurrent()) return@synchronized null
            signOutGeneration.incrementAndGet()
            val session = context?.let {
                storedAccessToken(it)?.let { token ->
                    SignedOutSession(token, getRefreshToken(it), getAntiCSRF(it))
                }
            }
            context?.let { clearLocalSession(it) }
            resetAuthState()
            session
        }

    val isInitialized = AtomicBoolean(false)
    private val sessionEventListeners = CopyOnWriteArrayList<(EventHandler.EventType) -> Unit>()

    // The SDK fires events synchronously on the request thread, some while it holds the refresh
    // lock, so listeners must hand off work instead of calling back into the SDK.
    internal fun addSessionEventListener(listener: (EventHandler.EventType) -> Unit) {
        sessionEventListeners.addIfAbsent(listener)
    }

    internal fun removeSessionEventListener(listener: (EventHandler.EventType) -> Unit) {
        sessionEventListeners.remove(listener)
    }

    internal val sessionEventHandler = object : EventHandler {
        override fun handleEvent(eventType: EventHandler.EventType) {
            debugLog("SuperTokens event: $eventType")
            sessionEventListeners.forEach { it(eventType) }
        }
    }

    private var enableDebugMode = false

    internal var buildSuperTokens: (Context, String, String, Boolean) -> Unit = { context, apiDomain, apiBasePath, _ ->
        SuperTokens.Builder(context, apiDomain)
            .apiBasePath(apiBasePath)
            .tokenTransferMethod("header")
            .eventHandler(sessionEventHandler)
            .build()
    }

    fun initializeIfNeeded(context: Context, apiDomain: String, apiBasePath: String = "/auth", enableDebugMode: Boolean = false) {
        if (apiDomain.isBlank()) {
            Log.e(TAG, "config.supertokens.appInfo.apiDomain is missing — SuperTokens cannot initialize")
            return
        }

        if (!isInitialized.compareAndSet(false, true)) return

        this.enableDebugMode = enableDebugMode
        try {
            buildSuperTokens(context, apiDomain, apiBasePath, enableDebugMode)
            Log.d(TAG, "SuperTokens initialized with apiDomain=$apiDomain")
        } catch (e: Exception) {
            isInitialized.set(false)
            Log.e(TAG, "SuperTokens initialization failed: ${e.message}")
        }
    }

    // Called from configure(...) as a fallback — observes state until app config is ready, then inits SuperTokens once.
    fun observeAndInitialize(context: Context, stateRepo: StateRepo, enableDebugMode: Boolean = false) {
        this.enableDebugMode = enableDebugMode

        CoroutineScope(Dispatchers.IO).launch {
            stateRepo.state
                .filter { it.appConfig.id.isNotEmpty() && !it.appConfig.isLoading }
                .take(1)
                .collect { state ->
                    val st = state.appConfig.config.supertokens
                    initializeIfNeeded(context, st.appInfo.apiDomain, st.appInfo.apiBasePath ?: "/auth", enableDebugMode)
                    if (!isInitialized.get()) return@collect

                    try {
                        stateRepo.authRepo.migrateLegacySessionIfNeeded(context)
                    } catch (e: Exception) {
                        Log.e(TAG, "Legacy session migration failed: ${e.message}")
                    }
                }
        }
    }

    // MARK: - Session queries (must run on Dispatchers.IO)

    suspend fun doesSessionExist(context: Context): Boolean =
        withContext(Dispatchers.IO) {
            SuperTokens.doesSessionExist(context)
        }

    suspend fun getAccessToken(context: Context): String? =
        withContext(Dispatchers.IO) {
            SuperTokens.getAccessToken(context)
        }

    private fun getAccessTokenForAuthentication(context: Context): String? {
        val token = SuperTokens.getAccessToken(context)
        // The native getter suppresses refresh API/transport errors. Retained
        // credentials mean absence has not been established and callers can retry.
        if (token == null && !getRefreshToken(context).isNullOrBlank()) {
            throw ServerException("Session refresh failed temporarily; retry when the service is available")
        }
        return token
    }

    internal suspend fun resolveAuthState(
        context: Context,
        store: Store<GlobalState, StateAction>,
        forceRefresh: Boolean = false,
        afterTokenRead: suspend () -> Unit = {},
    ): AuthState? = withContext(Dispatchers.IO) {
        if (!isInitialized.get()) throw ServerException("Session SDK is not initialized; retry after configuration")
        sessionMutationMutex.withLock {
            val generation = currentSignOutGeneration()
            val previousToken = store.currentState.auth.accessToken
            val nativeTokenBefore = storedAccessToken(context)
            if (forceRefresh) attemptRefresh(context)
            val token = getAccessTokenForAuthentication(context)
            afterTokenRead()
            currentCoroutineContext().ensureActive()

            synchronized(sessionCommitLock) {
                if (generation != currentSignOutGeneration()) {
                    // Native refresh can finish after synchronous local sign-out.
                    // Remove only credentials belonging to that signed-out session.
                    if (sameSession(nativeTokenBefore, storedAccessToken(context))) {
                        clearLocalSession(context)
                    }
                    if (!getRefreshToken(context).isNullOrBlank()) {
                        throw ServerException("Session changed during token retrieval; retry")
                    }
                    return@synchronized null
                }
                if (storedAccessToken(context) != token || store.currentState.auth.accessToken != previousToken ||
                    (token == null && !getRefreshToken(context).isNullOrBlank())) {
                    throw ServerException("Session changed during token retrieval; retry")
                }
                // A missing native session must not discard legacy credentials still
                // awaiting migration. Only reconcile native compatibility state here.
                if (token == null && sessionHandle(previousToken) == null) return@synchronized null

                store.dispatch(StateAction.ReconcileNativeSession(
                    expectedAccessToken = previousToken,
                    accessToken = token,
                    preserveProfile = sameSession(previousToken, token),
                    isCurrent = {
                        generation == currentSignOutGeneration() && storedAccessToken(context) == token &&
                            (token != null || getRefreshToken(context).isNullOrBlank())
                    },
                ))
                val auth = store.currentState.auth
                if (auth.accessToken != token) {
                    throw ServerException("Session changed during token retrieval; retry")
                }
                auth.takeIf { token != null }
            }
        }
    }

    internal fun storedAccessToken(context: Context): String? =
        sharedPrefs(context).getString(ACCESS_TOKEN_STORAGE_KEY, null)?.takeIf { it.isNotBlank() }

    internal data class SessionIdentity(val handle: String, val userId: String?, val tenantId: String?)

    private fun sessionIdentity(token: String?): SessionIdentity? {
        val payload = token?.let(::claims) ?: return null
        val handle = payload.claim("sessionHandle")?.takeIf { it.isNotBlank() } ?: return null
        return SessionIdentity(handle, payload.claim("sub", "userId"), payload.claim("tId", "tenantId"))
    }

    private fun sessionHandle(token: String?) = sessionIdentity(token)?.handle

    internal fun sameSession(first: String?, second: String?): Boolean =
        sessionIdentity(first)?.let { it == sessionIdentity(second) } ?: false

    // A sign-out clears whatever the SDK holds, so one decided for a session must not run once
    // the SDK holds another.
    internal fun storesAnotherSession(context: Context, accessToken: String?): Boolean =
        storedAccessToken(context)?.let { !isSameSession(accessToken, it) } ?: false

    // Legacy credentials carry no session handle, so only the identical token belongs to their session.
    internal fun isSameSession(first: String?, second: String?): Boolean = first == second || sameSession(first, second)

    private fun claims(token: String): JsonObject? = runCatching {
        lenientJson.parseToJsonElement(String(Base64.getUrlDecoder().decode(padBase64(token.split(".")[1])))).jsonObject
    }.getOrNull()

    private fun JsonObject.claim(vararg names: String) =
        names.firstNotNullOfOrNull { (this[it] as? JsonPrimitive)?.takeIf { value -> value.isString }?.content }

    internal fun rowndAuthLevel(token: String?): AuthLevel? =
        when (token?.let(::claims)?.claim("https://auth.rownd.io/auth_level", "auth_level")) {
            "guest" -> AuthLevel.Guest
            "instant" -> AuthLevel.Instant
            "unverified" -> AuthLevel.Unverified
            "verified" -> AuthLevel.Verified
            else -> null
        }

    internal fun isLikelySuperTokensToken(token: String): Boolean {
        val payload = claims(token) ?: return false
        return listOf("sessionHandle", "tId", "refreshTokenHash1", "parentRefreshTokenHash1").any {
            (payload[it] as? JsonPrimitive)?.isString == true
        }
    }

    // A session the server issued to replace another for the same user, such as after an email
    // verification. Legacy tokens carry no session handle and never qualify.
    internal fun isOtherSessionOfSameUser(first: String?, second: String?): Boolean {
        val old = sessionIdentity(first) ?: return false
        val current = sessionIdentity(second) ?: return false
        return old.handle != current.handle && !old.userId.isNullOrBlank() &&
            old.userId == current.userId && old.tenantId == current.tenantId
    }

    // When the SDK cannot reach the server to verify a stored session, keep the user signed in
    // on its stored tokens rather than signing them out while offline.
    internal fun adoptUnverifiedSession(context: Context, store: Store<GlobalState, StateAction>): String? =
        synchronized(sessionCommitLock) {
            val token = storedAccessToken(context)
            if (token == null || getRefreshToken(context).isNullOrBlank() || store.currentState.auth.accessToken != null) {
                return@synchronized null
            }
            store.dispatch(StateAction.ReconcileNativeSession(
                expectedAccessToken = null,
                accessToken = token,
                preserveProfile = false,
                isCurrent = { storedAccessToken(context) == token },
            ))
            token.takeIf { store.currentState.auth.accessToken == it }
        }

    internal data class SessionTokens(
        val accessToken: String,
        val refreshToken: String,
        val frontToken: String?,
        val antiCSRF: String?,
    ) {
        override fun toString() = "SessionTokens([redacted])"
    }

    internal fun sessionUserId(token: String?): String? {
        val payload = token?.let(::claims) ?: return null
        return listOf("sub", "userId").firstNotNullOfOrNull { name ->
            (payload[name] as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf { it.isNotBlank() }
        }
    }

    internal fun isValidFrontToken(
        frontToken: String?,
        expectedUserId: String? = null,
        minExpiryMillis: Long? = null,
    ): Boolean {
        if (frontToken.isNullOrBlank()) return false
        return runCatching {
            val decoded = Base64.getDecoder().decode(frontToken)
            val front = Json.parseToJsonElement(String(decoded, Charsets.UTF_8)).jsonObject
            val uid = front["uid"]?.jsonPrimitive
            val ate = front["ate"]?.jsonPrimitive
            val validAte = ate != null && !ate.isString && (
                ate.longOrNull?.let { minExpiryMillis == null || it > minExpiryMillis }
                    ?: ate.doubleOrNull?.let { it.isFinite() && (minExpiryMillis == null || it > minExpiryMillis.toDouble()) }
                    ?: false
            )
            uid?.isString == true &&
                uid.content.isNotBlank() &&
                (expectedUserId.isNullOrBlank() || uid.content == expectedUserId) &&
                front["up"] is JsonObject &&
                validAte
        }.getOrDefault(false)
    }

    internal class VerificationOwner(
        val tokens: SessionTokens,
        val identity: SessionIdentity,
        val signOutGeneration: Long,
        val signInGeneration: Long,
    )

    internal fun captureVerificationOwner(context: Context): VerificationOwner? =
        synchronized(sessionCommitLock) {
            val tokens = readSessionTokens(context) ?: return@synchronized null
            val identity = sessionIdentity(tokens.accessToken) ?: return@synchronized null
            VerificationOwner(tokens, identity, currentSignOutGeneration(), signInGeneration)
        }

    private fun authGenerationsMatch(owner: VerificationOwner) =
        owner.signOutGeneration == currentSignOutGeneration() && owner.signInGeneration == signInGeneration

    // Startup reconciliation may populate a previously empty store. Only an actual sign-in
    // commit invalidates a captured owner, including when the SDK has already cleared S0.
    internal fun ownsVerification(context: Context, owner: VerificationOwner): Boolean =
        synchronized(sessionCommitLock) {
            authGenerationsMatch(owner) && (storedAccessToken(context)?.let { sessionIdentity(it) == owner.identity } ?: true)
        }

    internal fun verificationRecoveryTokens(context: Context, owner: VerificationOwner): SessionTokens? =
        synchronized(sessionCommitLock) {
            if (!ownsVerification(context, owner)) return@synchronized null
            readSessionTokens(context)?.takeIf { sessionIdentity(it.accessToken) == owner.identity }
        }

    internal fun isVerificationSessionRevoked(context: Context, owner: VerificationOwner): Boolean =
        synchronized(sessionCommitLock) {
            ownsVerification(context, owner) && storedAccessToken(context) == null && getRefreshToken(context).isNullOrBlank()
        }

    internal fun installVerificationSession(
        context: Context,
        store: Store<GlobalState, StateAction>,
        owner: VerificationOwner,
        tokens: SessionTokens,
        refreshedFrom: SessionTokens? = null,
    ): Boolean {
        val expectedUserId = sessionUserId(tokens.accessToken) ?: owner.identity.userId?.takeIf { it.isNotBlank() }
        if (!isValidFrontToken(tokens.frontToken, expectedUserId)) return false
        return bootstrapSessionIfCurrent(
            context, tokens.accessToken, tokens.refreshToken, tokens.frontToken, tokens.antiCSRF,
            replaceExisting = true, expectedSignOutGeneration = owner.signOutGeneration,
            isCurrent = {
                ownsVerification(context, owner) && (refreshedFrom == null || readSessionTokens(context) == refreshedFrom)
            },
            onCommitted = { store.dispatch(StateAction.AdoptNativeSession(tokens.accessToken)) },
        )
    }

    internal fun ownsVerificationProfile(context: Context, owner: VerificationOwner, accessToken: String): Boolean =
        synchronized(sessionCommitLock) {
            authGenerationsMatch(owner) && sameSession(accessToken, storedAccessToken(context))
        }

    internal fun commitLegacySignIn(store: Store<GlobalState, StateAction>, auth: AuthState) {
        synchronized(sessionCommitLock) {
            signInGeneration++
            store.dispatch(StateAction.SetAuth(auth))
        }
    }

    // The SDK writes each token separately, so a read racing a refresh or a session replacement can
    // mix two sessions. Only a read that a second read confirms is returned.
    internal fun readSessionTokens(context: Context): SessionTokens? {
        fun read(): SessionTokens? {
            val accessToken = storedAccessToken(context)?.takeIf { it.isNotBlank() } ?: return null
            val refreshToken = getRefreshToken(context)?.takeIf { it.isNotBlank() } ?: return null
            return SessionTokens(accessToken, refreshToken, getFrontToken(context), getAntiCSRF(context))
        }
        var previous = read() ?: return null
        repeat(2) {
            val current = read() ?: return null
            if (current == previous) return current
            previous = current
        }
        return null
    }

    fun getRefreshToken(context: Context): String? =
        sharedPrefs(context).getString(REFRESH_TOKEN_STORAGE_KEY, null)

    fun getFrontToken(context: Context): String? =
        sharedPrefs(context).getString(FRONT_TOKEN_STORAGE_KEY, null)

    fun getAntiCSRF(context: Context): String? =
        sharedPrefs(context).getString(ANTI_CSRF_STORAGE_KEY, null)

    suspend fun attemptRefresh(context: Context): Boolean =
        withContext(Dispatchers.IO) {
            debugLog("Attempting SuperTokens session refresh")
            try {
                SuperTokens.attemptRefreshingSession(context) && getAccessTokenForAuthentication(context) != null
            } catch (error: IOException) {
                throw ServerException("Session refresh failed temporarily; retry when the service is available")
                    .also { it.initCause(error) }
            }
        }

    suspend fun signOut(context: Context) =
        withContext(Dispatchers.IO) {
            try {
                debugLog("Signing out of SuperTokens session")
                SuperTokens.signOut(context)
            } finally {
                clearLocalSession(context)
            }
        }

    suspend fun awaitInitialized(timeoutMs: Long = 5_000): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!isInitialized.get() && System.currentTimeMillis() < deadline) {
            delay(50)
        }
        return isInitialized.get()
    }

    fun clearLocalSession(context: Context) {
        FrontToken.removeToken(context)
        sharedPrefs(context).edit()
            .remove(ACCESS_TOKEN_STORAGE_KEY)
            .remove(REFRESH_TOKEN_STORAGE_KEY)
            .remove(FRONT_TOKEN_STORAGE_KEY)
            .remove(LAST_ACCESS_TOKEN_UPDATE_STORAGE_KEY)
            .remove(ANTI_CSRF_STORAGE_KEY)
            .apply()
    }

    // MARK: - Bootstrap (Hub-complete auth)
    //
    // Android WebView requests do not pass through SuperTokensInterceptor, so response-header
    // capture does not occur for Hub-complete flows. Write the four SharedPreferences values
    // directly so doesSessionExist() returns true immediately.
    // Must only be called off the main thread. Guards against double-injection.

    fun bootstrapSession(
        context: Context,
        accessToken: String,
        refreshToken: String,
        frontToken: String? = null,
        antiCSRF: String? = null,
        replaceExisting: Boolean = false,
    ) {
        bootstrapSessionIfCurrent(context, accessToken, refreshToken, frontToken, antiCSRF,
            replaceExisting, currentSignOutGeneration(), commitsSignIn = true)
    }

    internal fun bootstrapSessionIfCurrent(
        context: Context,
        accessToken: String,
        refreshToken: String,
        frontToken: String?,
        antiCSRF: String?,
        replaceExisting: Boolean,
        expectedSignOutGeneration: Long,
        commitsSignIn: Boolean = false,
        onCommitted: () -> Unit = {},
        isCurrent: () -> Boolean = { true },
    ): Boolean {
        check(Looper.myLooper() != Looper.getMainLooper()) {
            "bootstrapSession must be called off the main thread"
        }
        if (expectedSignOutGeneration != currentSignOutGeneration() || !isCurrent()) return false
        if (frontToken != null && !isValidFrontToken(frontToken)) return false
        if (!replaceExisting && SuperTokens.doesSessionExist(context)) return false
        debugLog("Bootstrapping SuperTokens session from Rownd Hub auth result")

        val resolvedFrontToken = frontToken ?: buildFrontToken(accessToken)
        var committed = false
        writeSession {
            synchronized(sessionCommitLock) {
                if (expectedSignOutGeneration != currentSignOutGeneration() || !isCurrent()) return@synchronized
                if (!replaceExisting && !getFrontToken(context).isNullOrBlank() &&
                    !getRefreshToken(context).isNullOrBlank() &&
                    !sharedPrefs(context).getString(ACCESS_TOKEN_STORAGE_KEY, null).isNullOrBlank()) return@synchronized
                if (replaceExisting) clearLocalSession(context)
                val editor = sharedPrefs(context).edit()
                    .putString(ACCESS_TOKEN_STORAGE_KEY, accessToken)
                    .putString(REFRESH_TOKEN_STORAGE_KEY, refreshToken)
                    .putString(LAST_ACCESS_TOKEN_UPDATE_STORAGE_KEY, "${System.currentTimeMillis()}")

                if (!antiCSRF.isNullOrEmpty()) {
                    editor.putString(ANTI_CSRF_STORAGE_KEY, antiCSRF)
                }

                editor.apply()
                FrontToken.setToken(context, resolvedFrontToken)
                if (commitsSignIn) signInGeneration++
                onCommitted()
                committed = true
            }
        }
        return committed
    }

    // MARK: - Rownd compatibility state sync

    suspend fun syncRowndAuthStateFromSuperTokens(
        context: Context,
        store: Store<GlobalState, StateAction>,
        isCurrent: () -> Boolean = { true },
    ): Boolean = syncRowndAuthStateFromSuperTokens(context, store, isCurrent, commitsSignIn = false)

    internal suspend fun syncRowndAuthStateFromSuperTokens(
        context: Context,
        store: Store<GlobalState, StateAction>,
        isCurrent: () -> Boolean,
        commitsSignIn: Boolean,
        acceptsAccessToken: (String) -> Boolean = { true },
    ): Boolean {
        val generation = currentSignOutGeneration()
        val accessToken = getAccessToken(context) ?: return false
        return synchronized(sessionCommitLock) {
            if (!isCurrent() || generation != currentSignOutGeneration() ||
                storedAccessToken(context) != accessToken || !acceptsAccessToken(accessToken)) return@synchronized false
            if (commitsSignIn) signInGeneration++
            store.dispatch(StateAction.AdoptNativeSession(accessToken))
            true
        }
    }

    // MARK: - Helpers

    @Serializable
    private data class JwtPayload(
        val sub: String? = null,
        val userId: String? = null,
        val exp: Long? = null,
    )

    private val lenientJson = Json { ignoreUnknownKeys = true; isLenient = true }

    private fun padBase64(s: String): String {
        val pad = (4 - s.length % 4) % 4
        return s + "=".repeat(pad)
    }

    internal fun buildFrontToken(accessToken: String): String {
        var uid = ""
        var ate = 0L
        runCatching {
            val parts = accessToken.split(".")
            if (parts.size >= 2) {
                val payloadJson = String(Base64.getUrlDecoder().decode(padBase64(parts[1])))
                val payload = lenientJson.decodeFromString(JwtPayload.serializer(), payloadJson)
                uid = payload.sub?.ifEmpty { null } ?: payload.userId ?: ""
                ate = (payload.exp ?: 0L) * 1000
            }
        }
        val frontTokenJson = """{"uid":"$uid","ate":$ate,"up":{}}"""
        return Base64.getEncoder().withoutPadding().encodeToString(frontTokenJson.toByteArray())
    }

    private fun sharedPrefs(context: Context) =
        context.getSharedPreferences(SUPER_TOKENS_PREFS, Context.MODE_PRIVATE)

    private fun debugLog(message: String) {
        if (enableDebugMode) {
            Log.d(TAG, message)
        }
    }
}
