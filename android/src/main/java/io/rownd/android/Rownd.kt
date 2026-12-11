@file:OptIn(ExperimentalMaterialApi::class)

package io.rownd.android

import android.app.Application
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.DisplayMetrics
import android.util.Log
import android.view.WindowManager
import android.webkit.WebView
import androidx.compose.material.ExperimentalMaterialApi
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStoreOwner
import com.lyft.kronos.AndroidClockFactory
import com.supertokens.session.EventHandler
import io.rownd.android.di.component.DaggerRowndGraph
import io.rownd.android.di.component.RowndGraph
import io.rownd.android.models.Store
import io.rownd.android.models.domain.AuthState
import io.rownd.android.models.domain.SuperTokensAppInfo
import io.rownd.android.models.domain.SuperTokensConfig
import io.rownd.android.models.domain.User
import io.rownd.android.models.network.SignInLinkApi
import io.rownd.android.models.repos.AuthRepo
import io.rownd.android.models.repos.GlobalState
import io.rownd.android.models.repos.SignInRepo
import io.rownd.android.models.repos.StateAction
import io.rownd.android.models.repos.StateRepo
import io.rownd.android.models.repos.UserRepo
import io.rownd.android.util.AppLifecycleListener
import io.rownd.android.util.AuthenticatedApiClient
import io.rownd.android.util.HubSessionStorage
import io.rownd.android.util.InvalidRefreshTokenException
import io.rownd.android.util.NativeEmailVerifier
import io.rownd.android.util.NativeEmailVerificationApiClient
import io.rownd.android.util.SuperTokensSessionBridge
import io.rownd.android.util.WebViewSupport
import io.rownd.android.util.NoAccessTokenPresentException
import io.rownd.android.util.NoRefreshTokenPresentException
import io.rownd.android.util.RowndEvent
import io.rownd.android.util.RowndException
import io.rownd.android.views.HubPageSelector
import io.rownd.android.views.RowndBottomSheetActivity
import io.rownd.android.views.RowndWebViewModel
import kotlinx.collections.immutable.persistentListOf
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient
import kotlinx.serialization.json.Json
import java.util.concurrent.atomic.AtomicLong

// The default Rownd instance
val Rownd = RowndClient(DaggerRowndGraph.create())

data class RowndConfigureOptions(
    val appKey: String,
    val appVariantId: String? = null,
    val apiDomain: String,
    val apiBasePath: String = "/auth",
    val hubUrl: String? = null,
    val deepLinkScheme: String = "rowndsupertokens",
)

class RowndClient(
    graph: RowndGraph,
) {
    var config = graph.config()

    internal var appHandleWrapper: AppLifecycleListener? = null

    internal lateinit var store: Store<GlobalState, StateAction>

    internal var stateRepo: StateRepo = graph.stateRepo()
    internal var userRepo: UserRepo = graph.userRepo()
    internal var authRepo: AuthRepo = graph.authRepo()
    internal var signInRepo: SignInRepo = graph.signInRepo()
    internal var signInLinkApi: SignInLinkApi = graph.signInLinkApi()
    internal var rowndContext = graph.rowndContext()
    internal var eventEmitter = graph.rowndEventEmitter()
    internal var signInWithGoogle = graph.signInWithGoogle()
    internal var telemetry = graph.telemetry()
    internal var authenticatedApiClient: AuthenticatedApiClient = graph.authenticatedApiClient()
    private var verificationTransport: NativeEmailVerificationApiClient? = null
    private var verificationTransportClosed = false
    internal val nativeEmailVerificationApiClient: NativeEmailVerificationApiClient
        @Synchronized get() {
            check(!verificationTransportClosed) { "The native email verification transport is closed" }
            return verificationTransport ?: NativeEmailVerificationApiClient(rowndContext).also {
                verificationTransport = it
            }
        }

    @Synchronized
    internal fun closeNativeEmailVerificationTransport() {
        verificationTransportClosed = true
        verificationTransport?.close()
        verificationTransport = null
    }

    internal val nativeEmailVerifier = NativeEmailVerifier()

    private var pendingHubDisplayRequest: HubDisplayRequest? = null
    private var isWaitingForAppConfig = false
    private var isWaitingForResumedActivity = false
    internal val signInHandoffRevision = AtomicLong()

    var state = stateRepo.state
    var user = userRepo

    init {
        graph.inject(config)
        rowndContext.config = config
        rowndContext.client = this
        rowndContext.authRepo = authRepo
        rowndContext.store = stateRepo.getStore()
        rowndContext.eventEmitter = eventEmitter
        rowndContext.telemetry = telemetry

        stateRepo.userRepo = userRepo
        stateRepo.authRepo = authRepo
    }

    private fun configure(options: RowndConfigureOptions) {
        telemetry.init()

        val appContext = appHandleWrapper?.app?.get()!!.applicationContext

        // Init NTP sync ASAP
        rowndContext.kronosClock = AndroidClockFactory.createKronosClock(
            appContext,
            ntpHosts = listOf("time.cloudflare.com")
        )
        rowndContext.kronosClock?.syncInBackground()

        val apiDomain = options.apiDomain.trimEnd('/')
        val apiBasePath = options.apiBasePath.let { if (it.startsWith('/')) it else "/$it" }.trimEnd('/')

        require(apiDomain.isNotBlank()) { "apiDomain is required" }

        config.appKey = options.appKey
        config.appVariantId = options.appVariantId
        config.apiUrl = apiDomain
        config.apiBasePath = apiBasePath
        config.deepLinkScheme = options.deepLinkScheme.trimEnd(':')
        config.applicationContext = appContext
        config.supertokens = SuperTokensConfig(
            appInfo = SuperTokensAppInfo(
                apiDomain = apiDomain,
                apiBasePath = apiBasePath,
            )
        )
        options.hubUrl?.trimEnd('/')?.let { config.baseUrl = it }

        store = stateRepo.setup(StateRepo.defaultDataStore(appContext))

        SuperTokensSessionBridge.addSessionEventListener(nativeSessionEventListener)
        SuperTokensSessionBridge.initializeIfNeeded(appContext, apiDomain, apiBasePath, config.enableDebugMode)
        SuperTokensSessionBridge.observeAndInitialize(appContext, stateRepo, config.enableDebugMode)

        // Clear webview cache on startup
        Handler(Looper.getMainLooper()).post {
            WebViewSupport.runGuarded("clear WebView cache") { WebView(appContext).clearCache(true) }
        }

        // Webview holder in case of activity restarts during auth
        val hubViewModelFactory = RowndWebViewModel.Factory(appHandleWrapper?.app?.get()!!, this)
        appHandleWrapper?.registerActivityListener(
            persistentListOf(
                Lifecycle.State.CREATED
            ), true
        ) {
            if (it !is ViewModelStoreOwner) {
                return@registerActivityListener
            }
            rowndContext.hubViewModel = ViewModelProvider(
                it as ViewModelStoreOwner,
                hubViewModelFactory
            )[RowndWebViewModel::class.java]

            // Re-triggers the sign-in sheet in the event that the activity restarted during sign-in
            if ((rowndContext.hubViewModel)?.webView()?.value != null) {
                displayHub(HubPageSelector.Unknown)
            }
        }

        appHandleWrapper?.registerActivityListener(
            states = persistentListOf(
                Lifecycle.State.RESUMED
            ),
            immediate = true,
            once = true
        ) {
            signInLinkApi.signInWithLinkIfPresentOnIntentOrClipboard(it)
        }

        appHandleWrapper?.registerActivityListener(
            states = persistentListOf(
                Lifecycle.State.RESUMED
            ),
            immediate = true,
        ) {
            signInLinkApi.openDeepLinkIfPresentOnIntent(it)
        }

        appHandleWrapper?.registerNewIntentListener {
            signInLinkApi.openDeepLinkIfPresentOnIntent(it)
        }

        // Show the Google One Tap UI if applicable
        signInWithGoogle.showOneTapIfApplicable()
    }

    // Requests the SDK makes for the host app can refresh or lose the session without Rownd seeing
    // the response, so the store follows the SDK whenever it reports a change.
    internal val nativeSessionEventListener: (EventHandler.EventType) -> Unit = { event ->
        when (event) {
            EventHandler.EventType.UNAUTHORISED,
            EventHandler.EventType.SIGN_OUT,
            EventHandler.EventType.REFRESH_SESSION -> CoroutineScope(Dispatchers.IO).launch {
                try {
                    authRepo.getLatestAuthState()
                } catch (ex: Exception) {
                    Log.d("Rownd", "Failed to follow SuperTokens session event $event", ex)
                }
            }
            else -> Unit
        }
    }

    fun configure(app: Application, options: RowndConfigureOptions) {
        _registerActivityLifecycle(app)
        configure(options)
    }

    // Used by Flutter and React Native SDKs Don't make it private!
    fun configure(activity: FragmentActivity, options: RowndConfigureOptions) {
        _registerActivityLifecycle(activity)
        configure(options)
    }

    /** Handles an intent delivered to a host that does not extend ComponentActivity. */
    fun handleIntent(intent: Intent): Boolean {
        return signInLinkApi.openDeepLinkIfPresentOnIntent(intent)
    }

    // Mainly for use by other Rownd SDKs (like Flutter)
    fun _registerActivityLifecycle(app: Application) {
        if (appHandleWrapper == null) {
            appHandleWrapper = AppLifecycleListener(app)
            _registerActivityLifecycle(null)
        }
    }

    fun _registerActivityLifecycle(activity: FragmentActivity?) {
        if (activity != null && appHandleWrapper == null) {
            appHandleWrapper = AppLifecycleListener(activity)
        }
    }

    private fun isAppConfigLoadingWithCallback(callback: () -> Unit): Boolean {
        val isLoading = state.value.appConfig.isLoading && state.value.appConfig.id == ""
        if (!isLoading) return false

        val scope = CoroutineScope(Dispatchers.IO)
        scope.launch {
            store.stateAsStateFlow().collect {
                if (!it.appConfig.isLoading) {
                    callback()
                    scope.cancel()
                    return@collect
                }
            }
        }
        return true
    }

    fun requestSignIn(
        signInOptions: RowndSignInOptions
    ) {
        determineSignInOptions(signInOptions).apply {
            displayHub(HubPageSelector.SignIn, jsFnOptions = this)
        }
    }

    internal fun requestSignIn(signInJsOptions: RowndSignInJsOptions) {
        displayHub(HubPageSelector.SignIn, jsFnOptions = signInJsOptions)
    }

    fun requestSignIn(
        with: RowndSignInHint
    ) {
        requestSignIn(with, signInOptions = RowndSignInOptions())
    }

    fun requestSignIn(with: RowndSignInHint, signInOptions: RowndSignInOptions) {
        signInHandoffRevision.incrementAndGet()
        val isAppConfigLoading = isAppConfigLoadingWithCallback {
            requestSignIn(with, signInOptions)
        }

        if (isAppConfigLoading) {
            return
        }

        // Prevent Sign-in when Google One Tap is requested
        if (signInWithGoogle.isOneTapRequestedAndNotDisplayedYet()) {
            signInWithGoogle.rememberedRequestSignIn = { requestSignIn(with, signInOptions) }
            return
        }

        val signInOptions = determineSignInOptions(signInOptions)
        when (with) {
            RowndSignInHint.Google -> signInWithGoogle.signIn(intent = signInOptions.intent)
            RowndSignInHint.OneTap -> signInWithGoogle.showGoogleOneTap()
            RowndSignInHint.Guest -> {
                displayHub(
                    HubPageSelector.SignIn,
                    jsFnOptions = RowndSignInJsOptions(method = RowndSignInType.Anonymous)
                )
            }
            RowndSignInHint.Apple -> {
                displayHub(
                    HubPageSelector.SignIn,
                    jsFnOptions = RowndSignInJsOptions(method = RowndSignInType.Apple)
                )
            }
        }
    }

    @Suppress("unused")
    fun requestSignIn() {
        displayHub(HubPageSelector.SignIn, RowndSignInOptions())
    }

    fun signOut(scope: RowndSignOutScope) {
        emailChangeContinuation.clear()
        signInHandoffRevision.incrementAndGet()
        when (scope) {
            RowndSignOutScope.Local -> signOut()
            RowndSignOutScope.All -> authRepo.signOutUser()
        }
    }

    fun signOut() {
        emailChangeContinuation.clear()
        signInHandoffRevision.incrementAndGet()
        val revocationUrl = authRepo.sessionRevocationUrl()
        val context = config.applicationContext ?: appHandleWrapper?.app?.get()?.applicationContext
        val session = SuperTokensSessionBridge.beginSignOut(context) { resetSessionState() }
        finishSignOut(session, revocationUrl)
    }

    // Signs out only if [isCurrent] still holds where the sign-out commits, and the SDK still
    // holds the session of [accessToken]. A rejected sign-out changes nothing, not even pending
    // sign-ins: they may belong to the session that replaced the one this was decided for.
    internal fun signOutIfCurrent(accessToken: String?, revokeRemote: Boolean = true, isCurrent: () -> Boolean): Boolean {
        val revocationUrl = authRepo.sessionRevocationUrl()
        val context = config.applicationContext ?: appHandleWrapper?.app?.get()?.applicationContext
        var accepted = false
        val session = SuperTokensSessionBridge.beginSignOut(
            context,
            isCurrent = { isCurrent() && (context == null || !SuperTokensSessionBridge.storesAnotherSession(context, accessToken)) },
        ) {
            accepted = true
            resetSessionState()
        }
        if (!accepted) return false
        emailChangeContinuation.clear()
        signInHandoffRevision.incrementAndGet()
        finishSignOut(session.takeIf { revokeRemote }, revocationUrl)
        return true
    }

    private fun resetSessionState() {
        store.dispatch(StateAction.SetAuth(AuthState()))
        store.dispatch(StateAction.SetUser(User()))
    }

    private fun finishSignOut(session: SuperTokensSessionBridge.SignedOutSession?, revocationUrl: String?) {
        val existingHubWebView = rowndContext.hubViewModel?.webView()?.value
        HubSessionStorage.clear(config, existingHubWebView)
        rowndContext.hubViewModel?.webView()?.postValue(null)
        if (session != null) {
            if (Looper.myLooper() == Looper.getMainLooper()) {
                CoroutineScope(Dispatchers.IO).launch {
                    try {
                        authRepo.revokeSignedOutSession(session, revocationUrl)
                    } catch (ex: Exception) {
                        Log.e("Rownd", "Remote SuperTokens session revocation unconfirmed", ex)
                    }
                }
            } else {
                runBlocking {
                    try {
                        authRepo.revokeSignedOutSession(session, revocationUrl)
                    } catch (ex: Exception) {
                        Log.e("Rownd", "Remote SuperTokens session revocation unconfirmed", ex)
                    }
                }
            }
        }

        val googleSignInMethodConfig =
            state.value.appConfig.config.hub.auth.signInMethods.google
        if (googleSignInMethodConfig.enabled) {
            signInWithGoogle.signOut()
        }
    }

    fun manageAccount() {
        displayHub(HubPageSelector.ManageAccount, emailChangeRequestId =
            emailChangeContinuation.read()?.takeIf { it.phase == "resume" }?.descriptor?.requestId)
    }

    internal val emailChangeContinuation = io.rownd.android.util.EmailChangeContinuation { config }

    internal fun beginSignOutForEmailChange(context: Context, isCurrent: () -> Boolean): Boolean {
        val revocationUrl = authRepo.sessionRevocationUrl()
        var accepted = false
        val session = SuperTokensSessionBridge.beginSignOut(context, isCurrent) {
            accepted = true
            store.dispatch(StateAction.SetAuth(AuthState()))
            store.dispatch(StateAction.SetUser(User()))
        }
        if (session != null) CoroutineScope(Dispatchers.IO).launch {
            runCatching { authRepo.revokeSignedOutSession(session, revocationUrl) }
                .onFailure { Log.w("Rownd", "Remote session revocation unconfirmed", it) }
        }
        return accepted
    }

    @Suppress("unused")
    fun addEventListener(observer: (RowndEvent) -> Unit) {
        eventEmitter.addListener(observer)
    }

    @Suppress("unused")
    fun removeEventListener(observer: (RowndEvent) -> Unit) {
        eventEmitter.removeListener(observer)
    }

    private fun determineSignInOptions(signInOptions: RowndSignInOptions): RowndSignInOptions {
        if (signInOptions.intent == RowndSignInIntent.SignUp || signInOptions.intent == RowndSignInIntent.SignIn) {
            if (state.value.appConfig.config.hub.auth.useExplicitSignUpFlow != true) {
                signInOptions.intent = null
                Log.w(
                    "Rownd",
                    "Explicit sign-in/sign-up intent is not enabled in the backend app config. Expected config.hub.auth.use_explicit_sign_up_flow=true."
                )
            }
        }

        return signInOptions
    }

    @Throws(RowndException::class)
    suspend fun getAccessToken(throwIfMissing: Boolean = false): String? {
        try {
            return authRepo.getAccessToken()
                ?: throw NoAccessTokenPresentException("No access token was available. The user is likely not signed in.")
        } catch (ex: RowndException) {
            when (ex) {
                is InvalidRefreshTokenException,
                is NoRefreshTokenPresentException,
                is NoAccessTokenPresentException -> {
                    if (throwIfMissing) {
                        throw ex
                    } else {
                        return null
                    }
                }
            }

            throw ex
        }
    }

    @Throws(RowndException::class)
    suspend fun getAccessTokenAndThrowIfMissing(): String {
        return authRepo.getAccessToken()
            ?: throw NoAccessTokenPresentException("No access token was available. The user is likely not signed in.")
    }

    suspend fun _refreshToken(): String? = authRepo.refreshAccessToken()

    // Internal stuff
    internal fun displayHub(
        targetPage: HubPageSelector,
        jsFnOptions: RowndSignInOptionsBase? = null,
        emailChangeRequestId: String? = null,
    ) {
        if (emailChangeRequestId == null) emailChangeContinuation.clear()
        val presentationRevision = signInHandoffRevision.incrementAndGet()
        if (Looper.myLooper() != Looper.getMainLooper()) {
            Handler(Looper.getMainLooper()).post {
                if (presentationRevision == signInHandoffRevision.get()) displayHub(targetPage, jsFnOptions, emailChangeRequestId)
            }
            return
        }

        pendingHubDisplayRequest = HubDisplayRequest(targetPage, jsFnOptions, emailChangeRequestId)
        displayPendingHubRequest()
    }

    private fun displayPendingHubRequest() {
        val request = pendingHubDisplayRequest ?: return
        if (state.value.appConfig.isLoading && state.value.appConfig.id == "") {
            Log.w("Rownd", "App config is not ready yet.")
            waitForAppConfig()
            return
        }

        // Prevent Hub from displaying when Google One Tap is requested
        if (signInWithGoogle.isOneTapRequestedAndNotDisplayedYet()) {
            pendingHubDisplayRequest = null
            if (request.targetPage === HubPageSelector.SignIn) {
                signInWithGoogle.rememberedRequestSignIn = {
                    displayHub(request.targetPage, request.jsFnOptions)
                }
            }
            return
        }

        try {
            val activity = appHandleWrapper?.activity?.get()
            val isActivityResumed = AppLifecycleListener.isAppInForeground ||
                (activity as? LifecycleOwner)
                    ?.lifecycle
                    ?.currentState
                    ?.isAtLeast(Lifecycle.State.RESUMED) == true

            if (
                activity == null ||
                activity.isFinishing ||
                activity.isDestroyed ||
                !isActivityResumed
            ) {
                if (!isWaitingForResumedActivity) {
                    val lifecycle = appHandleWrapper ?: return
                    isWaitingForResumedActivity = true
                    lifecycle.registerActivityListener(
                        persistentListOf(Lifecycle.State.RESUMED),
                        immediate = false,
                        once = true
                    ) {
                        isWaitingForResumedActivity = false
                        displayPendingHubRequest()
                    }
                }
                return
            }

            if (!WebViewSupport.isAvailable()) {
                pendingHubDisplayRequest = null
                return
            }

            val jsFnOptionsStr = request.jsFnOptions?.toJsonString()
            val context = appHandleWrapper?.app?.get()?.applicationContext ?: return
            RowndBottomSheetActivity.launch(context, request.targetPage, jsFnOptionsStr, request.emailChangeRequestId)
            pendingHubDisplayRequest = null
        } catch (ex: Exception) {
            Log.w("Rownd", "Failed to trigger Rownd bottom sheet for target: ${request.targetPage}", ex)
        }
    }

    private fun waitForAppConfig() {
        if (isWaitingForAppConfig) return
        isWaitingForAppConfig = true
        val scope = CoroutineScope(Dispatchers.IO)
        scope.launch {
            store.stateAsStateFlow().collect {
                if (!it.appConfig.isLoading) {
                    scope.cancel()
                    Handler(Looper.getMainLooper()).post {
                        isWaitingForAppConfig = false
                        displayPendingHubRequest()
                    }
                    return@collect
                }
            }
        }
    }

    private data class HubDisplayRequest(
        val targetPage: HubPageSelector,
        val jsFnOptions: RowndSignInOptionsBase?,
        val emailChangeRequestId: String?,
    )

    internal fun getDeviceSize(context: Context): DisplayMetrics {
        val metrics = DisplayMetrics()
        val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val windowBounds = wm.currentWindowMetrics.bounds
            metrics.widthPixels = windowBounds.width()
            metrics.heightPixels = windowBounds.height()
            metrics.densityDpi = context.resources.configuration.densityDpi
            metrics.density = metrics.densityDpi / 160f
            metrics.scaledDensity = context.resources.configuration.fontScale * metrics.density
        } else {
            wm.defaultDisplay.getMetrics(metrics)
        }

        return metrics
    }
}

@Serializable
abstract class RowndSignInOptionsBase() {
    @Transient
    protected val json = Json { encodeDefaults = true }
    abstract fun toJsonString(): String
}

@Serializable
data class RowndSignInOptions(
    @SerialName("post_login_redirect")
    var postSignInRedirect: String? = Rownd.config.postSignInRedirect,
    var intent: RowndSignInIntent? = null,
    var title: String? = null,
    var subtitle: String? = null,
) : RowndSignInOptionsBase() {
    override fun toJsonString(): String {
        return json.encodeToString(serializer(), this)
    }
}

@OptIn(ExperimentalSerializationApi::class)
@Serializable
internal data class RowndSignInJsOptions(
    @SerialName("post_login_redirect")
    var postSignInRedirect: String? = Rownd.config.postSignInRedirect,
    var token: String? = null,
    @SerialName("login_step")
    var loginStep: RowndSignInLoginStep? = null,
    var intent: RowndSignInIntent? = null,
    @SerialName("user_type")
    var userType: RowndSignInUserType? = null,
    @SerialName("app_variant_user_type")
    var appVariantUserType: RowndSignInUserType? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    @SerialName("method")
    var method: RowndSignInType? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    @SerialName("sign_in_type")
    var signInType: RowndSignInType? = null,
    @SerialName("request_id")
    var challengeId: String? = null,
    @SerialName("identifier")
    var userIdentifier: String? = null,
    @SerialName("error_message")
    var errorMessage: String? = null,
    @SerialName("error_kind")
    var errorKind: String? = null,
) : RowndSignInOptionsBase() {
    override fun toJsonString(): String {
        val errorProvider = signInType.takeIf {
            loginStep == RowndSignInLoginStep.Error && (it == RowndSignInType.Google || it == RowndSignInType.Apple)
        }
        return json.encodeToString(serializer(), copy(
            method = method.takeIf { loginStep == null },
            signInType = errorProvider,
        ))
    }
}

enum class RowndSignInHint {
    Google,
    OneTap,
    Guest,
    Apple,
}

@Serializable
enum class RowndSignInIntent {
    @SerialName("sign_in")
    SignIn,

    @SerialName("sign_up")
    SignUp,
}

@Serializable
enum class RowndSignInUserType(var value: String) {
    @SerialName("new_user")
    NewUser("new_user"),

    @SerialName("existing_user")
    ExistingUser("existing_user"),

    @SerialName("unknown")
    Unknown("unknown"),
}

@Serializable
enum class RowndSignInType(var value: String) {
    @SerialName("anonymous")
    Anonymous("anonymous"),

    @SerialName("google")
    Google("google"),

    @SerialName("apple")
    Apple("apple"),

    @SerialName("sign_in_link")
    SignInLink("sign_in_link"),

    @SerialName("email")
    Email("email"),

    @SerialName("phone")
    Phone("phone"),
}

@Serializable
enum class RowndSignInLoginStep {
    @SerialName("init")
    Init,

    @SerialName("completing")
    Completing,

    @SerialName("success")
    Success,

    @SerialName("no_account")
    NoAccount,

    @SerialName("error")
    Error,
}

enum class RowndSignOutScope {
    @SerialName("local")
    Local,

    @SerialName("all")
    All;

    companion object {
        @Deprecated("Use RowndSignOutScope.All instead.")
        val all = All
    }
}
