package io.rownd.android.util

import android.accounts.Account
import android.accounts.AccountManager
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.activity.result.ActivityResult
import androidx.activity.result.ActivityResultCaller
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.credentials.ClearCredentialStateRequest
import androidx.credentials.Credential
import androidx.credentials.CredentialManager
import androidx.credentials.CredentialOption
import androidx.credentials.CustomCredential
import androidx.credentials.GetCredentialRequest
import androidx.credentials.GetCredentialResponse
import androidx.credentials.exceptions.GetCredentialCancellationException
import androidx.credentials.exceptions.GetCredentialException
import androidx.credentials.exceptions.GetCredentialProviderConfigurationException
import com.google.android.gms.auth.api.signin.GoogleSignIn
import com.google.android.gms.auth.api.signin.GoogleSignInAccount
import com.google.android.gms.auth.api.signin.GoogleSignInOptions
import com.google.android.gms.common.ConnectionResult
import com.google.android.gms.common.GoogleApiAvailability
import com.google.android.gms.common.api.ApiException
import com.google.android.libraries.identity.googleid.GetGoogleIdOption
import com.google.android.libraries.identity.googleid.GetSignInWithGoogleOption
import com.google.android.libraries.identity.googleid.GoogleIdTokenCredential
import com.google.android.libraries.identity.googleid.GoogleIdTokenParsingException
import io.opentelemetry.api.common.AttributeKey
import io.opentelemetry.api.common.Attributes
import io.opentelemetry.api.trace.Span
import io.opentelemetry.api.trace.StatusCode
import io.rownd.android.Rownd
import io.rownd.android.RowndSignInIntent
import io.rownd.android.RowndSignInJsOptions
import io.rownd.android.RowndSignInLoginStep
import io.rownd.android.RowndSignInType
import io.rownd.android.RowndSignInUserType
import io.rownd.android.models.domain.GoogleSignInMethod
import io.rownd.android.models.network.SignInUpResponse
import io.rownd.android.models.repos.AuthRepo
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import java.util.UUID
import javax.inject.Inject

class SignInWithGoogle @Inject constructor(internal val rowndContext: RowndContext) {
    private var intentLaunchers: MutableMap<String, ActivityResultLauncher<Intent>> = mutableMapOf()
    private var hasDisplayedOneTap = false
    private var isDisplayingOneTap = false
    private var userRequestedGoogleSignIn = false
    private var googleSignInIntent: RowndSignInIntent? = null
    private var legacyRequest: GoogleSignInRequest? = null

    private data class GoogleSignInRequest(
        val intent: RowndSignInIntent?,
        val purpose: String?,
        val isCurrent: () -> Boolean,
    )

    private val SIGN_IN_WITH_GOOGLE_NOT_ENABLED = "Sign-in with Google is not enabled."

    private var currentSpan: Span? = null

    internal var rememberedRequestSignIn: (() -> Unit)? = null
    internal var showSignIn: (RowndSignInJsOptions) -> Unit = { Rownd.requestSignIn(it) }

    internal var requestReconnectCredential: suspend (Activity, GetCredentialRequest) -> Credential = { activity, request ->
        CredentialManager.create(activity).getCredential(activity, request).credential
    }

    internal var getReconnectIdToken: suspend () -> String = {
        val clientId = getGoogleConfig()?.takeIf { it.enabled }?.clientId?.takeUnless(String::isBlank)
            ?: throw SignInUpRefusedException("SIGN_IN_UP_NOT_ALLOWED", RECONNECT_PROVIDER_UNAVAILABLE)
        val activity = rowndContext.client?.appHandleWrapper?.activity?.get()
            ?: throw RowndException("No activity available for Google reconnect")
        suspend fun request(option: CredentialOption) = requestReconnectCredential(
            activity, GetCredentialRequest.Builder().addCredentialOption(option).build(),
        )
        val credential = try {
            request(GetGoogleIdOption.Builder().setServerClientId(clientId)
                .setFilterByAuthorizedAccounts(false)
                .setAutoSelectEnabled(false)
                .setNonce(UUID.randomUUID().toString())
                .build())
        } catch (error: GetCredentialException) {
            if (error.type != android.credentials.GetCredentialException.TYPE_NO_CREDENTIAL) throw error
            request(GetSignInWithGoogleOption.Builder(clientId).setNonce(UUID.randomUUID().toString()).build())
        } as? CustomCredential
        check(credential?.type == GoogleIdTokenCredential.TYPE_GOOGLE_ID_TOKEN_CREDENTIAL)
        GoogleIdTokenCredential.createFrom(credential.data).idToken
    }

    @Inject
    lateinit var authRepo: AuthRepo

    private fun runRememberedRequestSignIn() {
        rememberedRequestSignIn?.let {
            it()
            rememberedRequestSignIn = null
        }
    }

    internal fun signOut() {
        val activity = rowndContext.client?.appHandleWrapper?.activity?.get() ?: return

        CoroutineScope(Dispatchers.Main).launch {
            try {
                val credentialManager = CredentialManager.create(activity)
                val request = ClearCredentialStateRequest()
                credentialManager.clearCredentialState(request)
            } catch (e: Exception) {
                Log.v("Rownd", "Google sign-out failed", e)
            }
        }
    }

    internal fun signIn(intent: RowndSignInIntent?) {
        signIn(intent, true)
    }

    internal fun signIn(intent: RowndSignInIntent?, wasUserInitiated: Boolean?) {
        signIn(intent, hint = null, wasUserInitiated)
    }

    internal fun getActiveGmailAccounts(): Array<Account> {
        val applicationContext =
            rowndContext.client?.appHandleWrapper?.activity?.get()?.applicationContext
                ?: return emptyArray()
        val accountManager = AccountManager.get(applicationContext);
        return accountManager.getAccountsByType("com.google")
    }

    internal fun signIn(
        intent: RowndSignInIntent?,
        hint: String?,
        wasUserInitiated: Boolean? = true,
        purpose: String? = null,
    ) {
        val client = rowndContext.client
        client?.emailChangeContinuation?.clear()
        val revision = client?.signInHandoffRevision?.incrementAndGet()
        val signOutGeneration = SuperTokensSessionBridge.currentSignOutGeneration()
        val signInRequest = GoogleSignInRequest(intent, purpose) {
            revision == client?.signInHandoffRevision?.get() &&
                signOutGeneration == SuperTokensSessionBridge.currentSignOutGeneration()
        }
        val span = rowndContext.telemetry?.startSpan("signInWithGoogle")
        currentSpan = span
        span?.setAttribute("wasUserInitiated", wasUserInitiated.toString())

        googleSignInIntent = intent
        val googleSignInMethodConfig = getGoogleConfig()

        // We can't attempt this unless the app config is loaded
        if (googleSignInMethodConfig?.enabled != true) {
            Log.e(
                "Rownd",
                "Google sign-in is not enabled in the backend app config. Expected /plugin/rownd/app-config to include config.hub.auth.sign_in_methods.google.enabled=true for app " + rowndContext.store?.currentState?.appConfig?.id
            )

            if (wasUserInitiated == true) {
                showErrorToUser(SIGN_IN_WITH_GOOGLE_NOT_ENABLED)
            }
            span?.setAttribute("error", "not_enabled")
            endSpan()
            return
        }

        val googleClientId = googleSignInMethodConfig.clientId.takeIf {
            it.isNotEmpty()
        } ?: run {
            Log.e(
                "Rownd",
                "Cannot sign in with Google. Missing config.hub.auth.sign_in_methods.google.client_id in the backend app config."
            )
            showErrorToUser(SIGN_IN_WITH_GOOGLE_NOT_ENABLED)
            span?.setAttribute("error", "missing_client_id")
            endSpan()
            return
        }

        var nonce = UUID.randomUUID().toString()

        // First try to sign in with pre-authorized accounts
        val googleIdOption: GetGoogleIdOption = GetGoogleIdOption.Builder()
            .setFilterByAuthorizedAccounts(true)
            .setServerClientId(googleClientId)
            .setAutoSelectEnabled(true)
            .setNonce(nonce)
            .build()

        var request: GetCredentialRequest = GetCredentialRequest.Builder()
            .addCredentialOption(googleIdOption)
            .build()

        val activity = rowndContext.client?.appHandleWrapper?.activity?.get() ?: return

        val credentialManager = CredentialManager.create(activity)

        CoroutineScope(Dispatchers.Main).launch {
            try {
                val result = credentialManager.getCredential(
                    request = request,
                    context = activity,
                )
                handleSignInWithGoogle(result, signInRequest)
            } catch (e: GetCredentialException) {
                // Bail out if the user canceled the request
                if (e.type == android.credentials.GetCredentialException.TYPE_USER_CANCELED) {
                    return@launch
                }

                // Retry with any Google account if the previous request failed
                try {
                    nonce = UUID.randomUUID().toString()

                    var credentialOption: CredentialOption = GetGoogleIdOption.Builder()
                        .setFilterByAuthorizedAccounts(false)
                        .setServerClientId(googleClientId)
                        .setAutoSelectEnabled(false)
                        .setNonce(nonce)
                        .build()

                    // This indicates that the user has disabled Google auto sign-in prompts,
                    // so we need to fall back to an explicit chooser dialog
                    if (e.type == android.credentials.GetCredentialException.TYPE_NO_CREDENTIAL) {
                        credentialOption = GetSignInWithGoogleOption.Builder(googleClientId)
                            .setNonce(nonce)
                            .build()
                    }

                    request = GetCredentialRequest.Builder()
                        .addCredentialOption(credentialOption)
                        .build()

                    val result = credentialManager.getCredential(
                        request = request,
                        context = activity,
                    )
                    handleSignInWithGoogle(result, signInRequest)
                } catch (e: GetCredentialException) {
                    handleSignInWithGoogleFailure(e, signInRequest, wasUserInitiated)
                } catch (e: GetCredentialProviderConfigurationException) {
                    handleSignInWithGoogleFailure(e, signInRequest, wasUserInitiated)
                }
            }
        }
    }

    internal suspend fun reconnect(
        marker: ReconnectMarker?,
        documentToken: String,
        context: Context,
        isCurrent: () -> Boolean,
    ): ReconnectNotice? {
        if (marker == null) return ReconnectNotice.from(RECONNECT_INVALID_REQUEST)

        fun sessionProblem(): String? {
            val token = SuperTokensSessionBridge.storedAccessToken(context)
            val session = SuperTokensSessionBridge.sessionIdentity(token)
                ?: return RECONNECT_UNAUTHORISED
            if (SuperTokensSessionBridge.getRefreshToken(context).isNullOrBlank()) return RECONNECT_UNAUTHORISED
            return RECONNECT_ACCOUNT_CHANGED.takeUnless {
                session.userId == marker.expectedUserId && SuperTokensSessionBridge.sameSession(documentToken, token)
            }
        }
        return try {
            sessionProblem()?.let { return ReconnectNotice.from(it) }
            val token = getReconnectIdToken()
            if (!isCurrent()) throw CancellationException("Reconnect presentation was superseded")
            sessionProblem()?.let { return ReconnectNotice.from(it) }
            authRepo.exchangeGoogleIdToken(token, context, reconnect = marker, isCurrent = {
                isCurrent() && sessionProblem() == null
            })
            rowndContext.client?.userRepo?.loadUserAsync {
                SuperTokensSessionBridge.sameSession(documentToken, SuperTokensSessionBridge.storedAccessToken(context))
            }
            ReconnectNotice.from(null)
        } catch (_: GetCredentialCancellationException) {
            null
        } catch (error: SignInUpRefusedException) {
            ReconnectNotice.from(sessionProblem() ?: error.reason ?: error.status)
        } catch (error: CancellationException) {
            currentCoroutineContext().ensureActive()
            val reason = sessionProblem()
            if (!isCurrent() || reason == null) throw error
            ReconnectNotice.from(reason)
        } catch (error: Exception) {
            Log.w("Rownd.Google", "Google reconnect failed: ${error.javaClass.simpleName}")
            ReconnectNotice.from(sessionProblem() ?: "GENERAL_ERROR")
        }
    }

    internal fun signInForEmailChange(
        isCurrent: () -> Boolean,
        completed: () -> Boolean,
        failed: (message: String?, errorKind: String?) -> Unit,
    ) {
        val clientId = getGoogleConfig()?.takeIf { it.enabled }?.clientId?.takeIf { it.isNotBlank() } ?: return
        val activity = rowndContext.client?.appHandleWrapper?.activity?.get() ?: return
        val signOutGeneration = SuperTokensSessionBridge.currentSignOutGeneration()
        fun ownsRequest() = isCurrent() && signOutGeneration == SuperTokensSessionBridge.currentSignOutGeneration()
        // Explicit chooser only: no auto-select, One Tap or incoming-session linking.
        val request = GetCredentialRequest.Builder().addCredentialOption(
            GetSignInWithGoogleOption.Builder(clientId).setNonce(UUID.randomUUID().toString()).build(),
        ).build()
        CoroutineScope(Dispatchers.Main).launch {
            try {
                if (!ownsRequest()) return@launch
                val result = CredentialManager.create(activity).getCredential(activity, request)
                if (!ownsRequest()) return@launch
                val credential = result.credential as? CustomCredential ?: return@launch
                if (credential.type != GoogleIdTokenCredential.TYPE_GOOGLE_ID_TOKEN_CREDENTIAL) return@launch
                val token = GoogleIdTokenCredential.createFrom(credential.data).idToken
                if (!completeEmailChangeGoogleSignIn(token, ::ownsRequest, completed) && ownsRequest()) {
                    failed("Sign in to an existing account to continue this email change", null)
                }
            } catch (error: SignInUpRefusedException) {
                if (ownsRequest()) {
                    emitSignInFailed(error.reason, status = error.status)
                    failed(error.reason ?: error.status, thirdPartySignInErrorKind(error.reason))
                }
            } catch (error: Exception) {
                if (ownsRequest()) {
                    emitSignInFailed(error.message)
                    failed(if (error is GetCredentialCancellationException) null else "Unable to sign in. Please try again.", null)
                }
            }
        }
    }

    internal suspend fun completeEmailChangeGoogleSignIn(idToken: String, isCurrent: () -> Boolean, completed: () -> Boolean): Boolean {
        if (!isCurrent()) return false
        val signOutGeneration = SuperTokensSessionBridge.currentSignOutGeneration()
        val response = authRepo.exchangeGoogleIdToken(idToken, emailChangeSignIn = true, isCurrent = isCurrent)
        if (!isCurrent() || signOutGeneration != SuperTokensSessionBridge.currentSignOutGeneration()) return false
        val userType = response.userType
        if (userType == RowndSignInUserType.NewUser) {
            emitSignInFailed("Sign in to an existing account to continue this email change")
            return false
        }
        val client = rowndContext.client ?: return false
        val adoptedToken = client.state.value.auth.accessToken
        // Successful adoption owns hydration even after the sign-in presentation is retired.
        client.userRepo.loadUserAsync {
            adoptedToken != null && signOutGeneration == SuperTokensSessionBridge.currentSignOutGeneration() &&
                SuperTokensSessionBridge.isSameSession(adoptedToken, client.state.value.auth.accessToken)
        }
        val accepted = completed()
        if (accepted) rowndContext.eventEmitter?.emit(RowndEvent(
            event = RowndEventType.SignInCompleted,
            data = signInCompletedEventData(method = RowndSignInType.Google,
                userType = userType, appVariantUserType = response.rownd?.appVariantUserType),
        ))
        return accepted
    }

    private suspend fun handleSignInWithGoogle(result: GetCredentialResponse, request: GoogleSignInRequest) {
        when (val credential = result.credential) {
            is CustomCredential -> {
                if (credential.type == GoogleIdTokenCredential.TYPE_GOOGLE_ID_TOKEN_CREDENTIAL) {
                    try {
                        val googleIdTokenCredential =
                            GoogleIdTokenCredential.createFrom(credential.data)

                        completeGoogleSignIn(googleIdTokenCredential.idToken, request.intent, request.purpose, request.isCurrent)
                    } catch (e: GoogleIdTokenParsingException) {
                        Log.e("Rownd", "Received an invalid google id token response", e)
                        currentSpan?.setStatus(StatusCode.ERROR, e.message ?: "Unknown error")
                        endSpan()
                    }
                } else {
                    Log.e("Rownd", "Unexpected type of credential: '${credential.type}'")
                    currentSpan?.setStatus(StatusCode.ERROR, "Unexpected type of credential '${credential.type}'")
                    currentSpan?.setAttribute("was_error_presented_to_user", "false")
                    endSpan()
                }
            }
            else -> {
                Log.e("Rownd", "Unexpected type of credential")
                currentSpan?.setStatus(StatusCode.ERROR, "Unexpected type of credential")
                currentSpan?.setAttribute("was_error_presented_to_user", "false")
                endSpan()
            }
        }
    }

    internal suspend fun completeGoogleSignIn(
        idToken: String,
        intent: RowndSignInIntent?,
        purpose: String?,
        isCurrent: () -> Boolean,
    ) {
        val response = try {
            authRepo.exchangeGoogleIdToken(idToken, purpose = purpose, isCurrent = isCurrent)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (!isCurrent()) return
            finishOneTap()
            val refusal = e as? SignInUpRefusedException
            Log.w("Rownd", "Google sign-in exchange failed", e)
            emitSignInFailed(if (refusal == null) e.message else refusal.reason, status = refusal?.status)
            showSignIn(RowndSignInJsOptions(
                intent = intent,
                loginStep = RowndSignInLoginStep.Error,
                signInType = RowndSignInType.Google,
                errorMessage = if (refusal == null) "Unable to sign in. Please try again." else refusal.reason ?: refusal.status,
                errorKind = thirdPartySignInErrorKind(refusal?.reason),
            ))
            currentSpan?.setStatus(StatusCode.ERROR, "Google sign-in exchange failed")
            endSpan()
            return
        }
        if (!isCurrent()) return
        finishOneTap()
        emitSignInResult(response, intent)
    }

    private fun finishOneTap() {
        if (isDisplayingOneTap) {
            hasDisplayedOneTap = true
            isDisplayingOneTap = false
            rememberedRequestSignIn = null
        }
    }

    private fun emitSignInResult(resp: SignInUpResponse, intent: RowndSignInIntent?) {
        if (resp.rownd?.userType === RowndSignInUserType.NewUser && intent === RowndSignInIntent.SignIn) {
            showSignIn(
                RowndSignInJsOptions(
                    intent = intent,
                    loginStep = RowndSignInLoginStep.NoAccount,
                )
            )
        } else {
            showSignIn(
                RowndSignInJsOptions(
                    intent = intent,
                    loginStep = RowndSignInLoginStep.Success,
                    userType = resp.userType,
                    appVariantUserType = resp.rownd?.appVariantUserType,
                )
            )
            rowndContext.eventEmitter?.emit(RowndEvent(
                event = RowndEventType.SignInCompleted,
                data = signInCompletedEventData(
                    method = RowndSignInType.Google,
                    userType = resp.userType,
                    appVariantUserType = resp.rownd?.appVariantUserType,
                )
            ))
        }
        currentSpan?.setStatus(StatusCode.OK)
        endSpan()
    }

    private fun handleSignInWithGoogleFailure(e: Exception, request: GoogleSignInRequest, wasUserInitiated: Boolean?) {
        if (!request.isCurrent()) return
        Log.w("Rownd", "Google sign-in failed or was canceled", e)

        // If the user explicitly cancels, don't show any errors
        if (e is GetCredentialCancellationException && e.type == android.credentials.GetCredentialException.TYPE_USER_CANCELED) {
            endSpan()
            return
        }

        if (
            e is GetCredentialException &&
            e.type == android.credentials.GetCredentialException.TYPE_NO_CREDENTIAL &&
            e.errorMessage?.toString()?.lowercase()?.contains("28434") == true &&
            wasUserInitiated == true
        ) {
            rowndContext.client?.appHandleWrapper?.activity?.get()?.let { activity ->
                getGoogleConfig()?.let { googleSignInMethodConfig ->
                    val intent = reattemptSignInUsingLegacyGoogleSignIn(
                        activity,
                        googleSignInMethodConfig.clientId
                    )
                    intentLaunchers[activity.toString()]?.let {
                        legacyRequest = request
                        it.launch(intent)
                    }
                }
            }
            currentSpan?.addEvent("Fallback to legacy sign-in", Attributes.of(
                AttributeKey.stringKey("reason"), e.errorMessage.toString()
            ))
            endSpan()
            return
        }

        currentSpan?.setStatus(StatusCode.ERROR, e.message ?: "Unknown error")
        currentSpan?.recordException(e)

        var errMessage = e.localizedMessage

        when (e) {
            is GetCredentialProviderConfigurationException -> errMessage =
                "Google Play Services is missing or out of date."
        }

        if (errMessage?.contains("failure response from one tap") == true) {
            errMessage = errMessage.substringAfterLast(':')
        }

        emitSignInFailed(errMessage)

        // Google Play services may need an update, so let's check that prior to showing an error
        rowndContext.client?.appHandleWrapper?.activity?.get()?.let { activity ->
            val googleApiAvailability = GoogleApiAvailability.getInstance()
            val status = googleApiAvailability.isGooglePlayServicesAvailable(activity)

            if (status != ConnectionResult.SUCCESS) {
                if (googleApiAvailability.isUserResolvableError(status)) {
                    // Directly show the dialog and let it handle the result
                    currentSpan?.addEvent("Requested that user update or enable Google Play Services")
                    googleApiAvailability.getErrorDialog(activity, status, 0)?.show()
                    endSpan()
                    return
                } else {
                    // Google Play Services is not supported on this device
                    errMessage = "Google Play Services is not supported on this device."
                }
            }
        }

        if (rowndContext.isDisplayingHub() || wasUserInitiated == true) {
            currentSpan?.addEvent("Displayed error to user")
            Rownd.requestSignIn(
                RowndSignInJsOptions(
                    intent = googleSignInIntent,
                    loginStep = RowndSignInLoginStep.Error,
                    errorMessage = errMessage
                )
            )
        }
        endSpan()
    }

    internal fun showGoogleOneTap() {
        if (rowndContext.client?.emailChangeContinuation?.read() != null) {
            isDisplayingOneTap = false
            return
        }
        isDisplayingOneTap = true
        val googleSignInMethodConfig = getGoogleConfig()

        fun cancel() {
            hasDisplayedOneTap = true
            isDisplayingOneTap = false
            userRequestedGoogleSignIn = false
            runRememberedRequestSignIn()
        }

        // Don't show Google one tap when the hub is displayed
        val composableBottomSheet = rowndContext.hubView?.get()
        if (composableBottomSheet != null) {
            cancel()
            return
        }

        if (googleSignInMethodConfig?.enabled != true) {
            throw RowndException("Google sign-in is not enabled in the backend app config. Expected /plugin/rownd/app-config to include config.hub.auth.sign_in_methods.google.enabled=true for app " + rowndContext.store?.currentState?.appConfig?.id)
        }
        if (googleSignInMethodConfig.clientId == "") {
            throw RowndException("Cannot sign in with Google. Missing client configuration.")
        }

        signIn(RowndSignInIntent.SignIn, wasUserInitiated = false)
    }

    internal fun registerIntentLauncher(arc: ActivityResultCaller) {
        intentLaunchers[arc.toString()] =
            arc.registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
                CoroutineScope(Dispatchers.Main).launch {
                    handleSignInResultFromIntent(result)
                }
            }
    }

    internal fun deRegisterIntentLauncher(name: String) {
        intentLaunchers.remove(name)
    }

    @Deprecated("This function will be removed once androix.credentialmanager reaches feature parity.")
    private fun reattemptSignInUsingLegacyGoogleSignIn(
        context: Activity,
        googleClientId: String
    ): Intent {
        val gso = GoogleSignInOptions.Builder(GoogleSignInOptions.DEFAULT_SIGN_IN)
            .requestIdToken(googleClientId)
            .requestEmail()
            .build();

        val mGoogleSignInClient = GoogleSignIn.getClient(context, gso);
        val signInIntent = mGoogleSignInClient.signInIntent

        return signInIntent
    }

    private suspend fun handleSignInResultFromIntent(result: ActivityResult) {
        val request = legacyRequest ?: return
        legacyRequest = null
        if (!request.isCurrent()) return
        val task = GoogleSignIn.getSignedInAccountFromIntent(result.data)

        try {
            val account: GoogleSignInAccount = task.getResult(ApiException::class.java)

            account.idToken?.let { idToken ->
                completeGoogleSignIn(idToken, request.intent, request.purpose, request.isCurrent)
                return
            }

            Log.w("Rownd", "Google sign-in failed: missing idToken")
            showErrorToUser("The Google ID token was missing.")
            currentSpan?.setStatus(StatusCode.ERROR, "The Google ID token was missing.")
            endSpan()
        } catch (e: ApiException) {
            Log.w("Rownd", "Google sign-in failed: code=" + e.statusCode)
            emitSignInFailed(e.message)
            currentSpan?.setStatus(StatusCode.ERROR, e.message ?: "Unknown error")
            endSpan()
        }
    }

    internal fun emitSignInFailed(error: String?, status: String? = null) {
        rowndContext.eventEmitter?.emit(RowndEvent(
            event = RowndEventType.SignInFailed,
            data = mapOf(
                "method" to RowndSignInType.Google.value,
                "error" to (error ?: status ?: "GENERAL_ERROR"),
            ) + if (status == null) emptyMap() else mapOf("reason" to status, "message" to error),
        ))
    }

    private fun showErrorToUser(message: String) {
        Rownd.requestSignIn(
            RowndSignInJsOptions(
                intent = googleSignInIntent,
                loginStep = RowndSignInLoginStep.Error,
                errorMessage = message
            )
        )
        currentSpan?.setAttribute("was_error_presented_to_user", "true")
    }

    private fun getGoogleConfig(): GoogleSignInMethod? {
        return rowndContext.store?.currentState?.appConfig?.config?.hub?.auth?.signInMethods?.google
    }

    internal fun showOneTapIfApplicable() {
        CoroutineScope(Dispatchers.IO).launch {
            rowndContext.store?.stateAsStateFlow()?.collect {
                if (
                    !isDisplayingOneTap &&
                    !hasDisplayedOneTap &&
                    rowndContext.client?.emailChangeContinuation?.read() == null &&
                    !it.auth.isLoading &&
                    !it.auth.isAuthenticated &&
                    it.appConfig.config.hub.auth.signInMethods.google.clientId != "" &&
                    it.appConfig.config.hub.auth.signInMethods.google.oneTap.mobileApp.autoPrompt
                ) {
                    isDisplayingOneTap = true
                    Handler(Looper.getMainLooper()).postDelayed(
                        {
                            showGoogleOneTap()
                        },
                        it.appConfig.config.hub.auth.signInMethods.google.oneTap.mobileApp.delay.toLong()
                    )
                }
            }
        }
    }

    internal fun isOneTapRequestedAndNotDisplayedYet(): Boolean {
        if (rowndContext.client?.emailChangeContinuation?.read() != null) return false
        val google = getGoogleConfig() ?: return false

        return google.enabled && google.oneTap.mobileApp.autoPrompt && google.oneTap.mobileApp.delay == 0 && !hasDisplayedOneTap
    }

    private fun endSpan() {
        currentSpan?.end()
        currentSpan = null
    }
}
