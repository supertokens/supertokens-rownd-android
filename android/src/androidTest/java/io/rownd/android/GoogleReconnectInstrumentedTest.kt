package io.rownd.android

import android.app.Application
import android.content.Context
import android.graphics.Bitmap
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.credentials.exceptions.GetCredentialCancellationException
import androidx.credentials.exceptions.NoCredentialException
import com.google.android.libraries.identity.googleid.GetGoogleIdOption
import com.google.android.libraries.identity.googleid.GetSignInWithGoogleOption
import com.google.android.libraries.identity.googleid.GoogleIdTokenCredential
import com.supertokens.session.SuperTokens
import com.supertokens.session.SuperTokensInterceptor
import io.ktor.client.engine.mock.MockEngineConfig
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.http.headersOf
import io.rownd.android.di.module.FakeNetworkModule
import io.rownd.android.models.EmailChangeDescriptor
import io.rownd.android.models.domain.AppConfigConfig
import io.rownd.android.models.domain.AppConfigState
import io.rownd.android.models.domain.AuthState
import io.rownd.android.models.domain.GoogleSignInMethod
import io.rownd.android.models.domain.SuperTokensAppInfo
import io.rownd.android.models.domain.SuperTokensConfig
import io.rownd.android.models.repos.StateAction
import io.rownd.android.util.AppLifecycleListener
import io.rownd.android.util.AuthenticatedApiClient
import io.rownd.android.util.JwtGenerator
import io.rownd.android.util.NewIntentTestActivity
import io.rownd.android.util.RECONNECT_SESSION_HEADER
import io.rownd.android.util.ReconnectSessionGuard
import io.rownd.android.util.RowndEvent
import io.rownd.android.util.RowndEventType
import io.rownd.android.util.SuperTokensSessionBridge
import io.rownd.android.views.HubPageSelector
import io.rownd.android.views.RowndWebView
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

@RunWith(AndroidJUnit4::class)
class GoogleReconnectInstrumentedTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val jwt = JwtGenerator()
    private val originalToken = jwt.generateTestJwt(sessionHandle = "session-1", tenantId = "tenant-1")
    private val claimUpdate = jwt.generateTestJwt(sessionHandle = "session-1", tenantId = "tenant-1")
    private val otherSession = jwt.generateTestJwt(sessionHandle = "session-2", tenantId = "tenant-1")
    private val requests = CopyOnWriteArrayList<Request>()
    private val profileRequests = AtomicInteger()
    private val proofRequests = AtomicInteger()
    private val events = CopyOnWriteArrayList<RowndEvent>()
    private val noticeReady = CountDownLatch(1)
    private val previousApp = Rownd.appHandleWrapper
    private val previousStore = runCatching { Rownd.store }.getOrNull()
    private var scenario: ActivityScenario<NewIntentTestActivity>? = null
    private lateinit var rownd: RowndClient
    private lateinit var transport: AuthenticatedApiClient
    private lateinit var view: RowndWebView
    private lateinit var defaultProof: suspend () -> String
    private val readyWithoutAuthentication = AtomicReference<Boolean>()
    private val internalSessionHeader = AtomicReference<String>()
    private var beforeReconnectGuard: () -> Unit = {}
    private var signInResponse: (Request) -> Response = { response(it, 200, OK) }
    private var refreshResponse: (Request) -> Response = {
        response(it, 401, "{}").newBuilder().header("front-token", "remove").build()
    }

    @Before
    fun setUp() {
        SuperTokens.resetForTests()
        SuperTokensSessionBridge.clearLocalSession(context)
        SuperTokens.Builder(context, API_DOMAIN).apiBasePath("/auth").tokenTransferMethod("header").build()
        SuperTokensSessionBridge.isInitialized.set(true)
        SuperTokensSessionBridge.bootstrapSession(context, originalToken, "original-refresh")

        val profile = MockEngineConfig().apply {
            addHandler {
                profileRequests.incrementAndGet()
                respond("""{"data":{"user_id":"1234567890","email":"retained@example.com"}}""",
                    headers = headersOf("Content-Type", "application/json"))
            }
        }
        rownd = RowndClient(DaggerTestRowndGraph.builder().fakeNetworkModule(FakeNetworkModule(profile)).build())
        rownd.appHandleWrapper = AppLifecycleListener(context.applicationContext as Application)
        Rownd.appHandleWrapper = rownd.appHandleWrapper
        Rownd.store = rownd.stateRepo.getStore()
        rownd.config.applicationContext = context
        rownd.config.baseUrl = Rownd.config.baseUrl
        rownd.stateRepo.getStore().dispatch(StateAction.SetAppConfig(AppConfigState(config = AppConfigConfig(
            supertokens = SuperTokensConfig(SuperTokensAppInfo(API_DOMAIN, "/auth")),
        ))))
        rownd.stateRepo.getStore().dispatch(StateAction.SetAuth(AuthState(accessToken = originalToken, refreshToken = "original-refresh")))
        rownd.signInRepo.setLastSignInMethod("email")
        rownd.eventEmitter.addListener {
            events += it
            if (it.event in setOf(RowndEventType.SignInMethodReconnected, RowndEventType.SignInMethodReconnectFailed)) {
                noticeReady.countDown()
            }
        }
        defaultProof = rownd.signInWithGoogle.getReconnectIdToken
        rownd.signInWithGoogle.getReconnectIdToken = {
            proofRequests.incrementAndGet()
            "google-proof"
        }
        transport = AuthenticatedApiClient(OkHttp.create {
            addInterceptor(SuperTokensInterceptor())
            addInterceptor { chain ->
                val request = chain.request()
                request.header(RECONNECT_SESSION_HEADER)?.let {
                    internalSessionHeader.set(it)
                    beforeReconnectGuard()
                }
                chain.proceed(request)
            }
            addInterceptor(ReconnectSessionGuard { SuperTokensSessionBridge.storedAccessToken(context) })
            addInterceptor { chain ->
                val request = chain.request()
                requests += request
                if (request.url.encodedPath.endsWith("/session/refresh")) refreshResponse(request) else signInResponse(request)
            }
        }, rownd.rowndContext)
        rownd.signInWithGoogle.authRepo.authenticatedApiClient = transport
    }

    @After
    fun tearDown() {
        Rownd.emailChangeContinuation.clear()
        if (::view.isInitialized) instrumentation.runOnMainSync { view.destroy() }
        scenario?.close()
        rownd.appHandleWrapper?.unregister()
        Rownd.appHandleWrapper = previousApp
        Rownd.store = previousStore ?: Rownd.stateRepo.getStore()
        rownd.closeNativeEmailVerificationTransport()
        rownd.authenticatedApiClient.client.close()
        transport.client.close()
        SuperTokensSessionBridge.clearLocalSession(context)
        SuperTokens.resetForTests()
        SuperTokensSessionBridge.isInitialized.set(false)
    }

    @Test
    fun reconnectReopensManageAccountAndPreservesSessionAndLastSignInMethod() {
        openManageAccountAndReconnect()

        assertNotice("reconnected", null)
        val capabilities = JSONObject(rownd.config.hubConfigJson()).getJSONArray("native_capabilities")
        assertEquals("""["google_reconnect"]""", capabilities.toString())
        assertReconnectRequest(requests.single(), originalToken)
        assertEquals(originalToken, SuperTokensSessionBridge.storedAccessToken(context))
        assertEquals("original-refresh", SuperTokensSessionBridge.getRefreshToken(context))
        assertEquals(originalToken, rownd.state.value.auth.accessToken)
        assertEquals("email", rownd.signInRepo.get().lastSignIn)
        assertEquals(1, proofRequests.get())
        assertTrue(waitUntil { profileRequests.get() == 1 })
        assertEquals(listOf(RowndEventType.SignInMethodReconnected), reconnectEvents())
    }

    @Test
    fun backendDenialReopensManageAccountAndCannotClearOrReplaceSession() {
        val reason = "SIGN_IN_METHOD_REAUTHENTICATION_REQUIRED"
        signInResponse = {
            response(it, 200, """{"status":"SIGN_IN_UP_NOT_ALLOWED","reason":"$reason"}""").newBuilder()
                .header("st-access-token", otherSession)
                .header("st-refresh-token", "unexpected-refresh")
                .header("front-token", "remove")
                .build()
        }
        openManageAccountAndReconnect()

        assertNotice("reconnect-failed", reason)
        assertReconnectRequest(requests.single(), originalToken)
        assertEquals(originalToken, SuperTokensSessionBridge.storedAccessToken(context))
        assertEquals("original-refresh", SuperTokensSessionBridge.getRefreshToken(context))
        assertEquals(originalToken, rownd.state.value.auth.accessToken)
        assertEquals("email", rownd.signInRepo.get().lastSignIn)
        assertEquals(0, profileRequests.get())
        assertEquals(listOf(RowndEventType.SignInMethodReconnectFailed), reconnectEvents())
    }

    @Test
    fun sameSessionAccessTokenClaimUpdatesAreAcceptedWithoutAdoptingAnotherSession() {
        signInResponse = {
            response(it, 200, OK).newBuilder().header("st-access-token", claimUpdate).build()
        }
        openManageAccountAndReconnect()

        assertNotice("reconnected", null)
        assertEquals(claimUpdate, SuperTokensSessionBridge.storedAccessToken(context))
        assertEquals("original-refresh", SuperTokensSessionBridge.getRefreshToken(context))
        assertTrue(SuperTokensSessionBridge.sameSession(originalToken, rownd.state.value.auth.accessToken))
        assertEquals(listOf(RowndEventType.SignInMethodReconnected), reconnectEvents())
    }

    @Test
    fun early401FollowsSdkRefreshAndRetriesOnlyTheMarkedRequestWithTheSameSession() {
        signInResponse = {
            if (it.header("Authorization") == "Bearer $originalToken") response(it, 401, "{}")
            else response(it, 200, OK)
        }
        refreshResponse = {
            response(it, 200, "{}").newBuilder()
                .header("st-access-token", claimUpdate)
                .header("st-refresh-token", "refreshed-session-token")
                .build()
        }
        openManageAccountAndReconnect()

        assertNotice("reconnected", null)
        assertEquals(listOf("/auth/tenant-1/signinup", "/auth/session/refresh", "/auth/tenant-1/signinup"),
            requests.map { it.url.encodedPath })
        assertReconnectRequest(requests.first(), originalToken)
        assertReconnectRequest(requests.last(), claimUpdate)
        assertEquals("Bearer original-refresh", requests[1].header("Authorization"))
        assertEquals(claimUpdate, SuperTokensSessionBridge.storedAccessToken(context))
        assertEquals("refreshed-session-token", SuperTokensSessionBridge.getRefreshToken(context))
    }

    @Test
    fun terminal401ReopensManageAccountAfterNormalSessionExpiryWithoutUnmarkedSignIn() {
        signInResponse = { response(it, 401, "{}") }
        openManageAccountAndReconnect()

        assertNotice("reconnect-failed", "UNAUTHORISED")
        assertEquals(listOf("/auth/tenant-1/signinup", "/auth/session/refresh"), requests.map { it.url.encodedPath })
        assertReconnectRequest(requests.first(), originalToken)
        assertNull(SuperTokensSessionBridge.storedAccessToken(context))
        assertEquals(listOf(RowndEventType.SignInMethodReconnectFailed), reconnectEvents())
        assertEquals("Without an access token, hub_loaded must dispatch ManageAccount immediately",
            true, readyWithoutAuthentication.get())
    }

    @Test
    fun reconnectWorksAfterManageAccountDeliversTheResumedEmailChange() {
        val draft = EmailChangeDescriptor(2, "resume-reconnect-123", EmailChangeDescriptor.LocalDraft(
            "1234567890", "tenant-1", "config", EmailChangeDescriptor.Changes("changed@example.com")),
            System.currentTimeMillis() + 60_000)
        openManageAccount {
            assertTrue(Rownd.emailChangeContinuation.begin(draft))
            assertTrue(Rownd.emailChangeContinuation.readyForSignIn(draft.requestId))
            assertTrue(Rownd.emailChangeContinuation.authenticated(draft.requestId))
            view.emailChangeIsCurrent = { true }
            view.configureEmailChange(draft, resume = true)
            view.loadNewPage(HubPageSelector.ManageAccount, "{}")
        }
        assertTrue("ManageAccount must deliver the draft first", waitUntil {
            var delivered = false
            instrumentation.runOnMainSync {
                delivered = view.emailChangeRequestId == null && !view.hasPendingTargetPageRequest()
            }
            delivered
        })

        triggerReconnect()

        assertNotice("reconnected", null)
        assertEquals(1, proofRequests.get())
    }

    @Test
    fun cancelledGooglePickerLeavesManageAccountQuietAndAllowsRetry() {
        rownd.signInWithGoogle.getReconnectIdToken = {
            proofRequests.incrementAndGet()
            throw GetCredentialCancellationException()
        }
        openManageAccountAndReconnect()
        instrumentation.waitForIdleSync()
        assertEquals(1, proofRequests.get())
        assertEquals(emptyList<RowndEventType>(), reconnectEvents())
        assertEquals(HubPageSelector.ManageAccount, view.targetPage)
        assertFalse(view.hasPendingTargetPageRequest())
        assertFalse(JSONObject(view.jsFunctionArgsAsJson).has("sign_in_method_notice"))
        assertTrue(requests.isEmpty())
        rownd.signInWithGoogle.getReconnectIdToken = {
            proofRequests.incrementAndGet()
            "google-proof"
        }

        triggerReconnect()

        assertNotice("reconnected", null)
        assertEquals(2, proofRequests.get())
        assertEquals(listOf(RowndEventType.SignInMethodReconnected), reconnectEvents())
    }

    @Test
    fun noCredentialFallsBackToTheExplicitGoogleChooser() {
        useGoogleConfig(GoogleSignInMethod(enabled = true, clientId = "test-google-client"))
        val options = CopyOnWriteArrayList<String>()
        rownd.signInWithGoogle.requestReconnectCredential = { _, request ->
            val option = request.credentialOptions.single()
            options += option.javaClass.simpleName
            if (option is GetGoogleIdOption) throw NoCredentialException()
            assertTrue(option is GetSignInWithGoogleOption)
            GoogleIdTokenCredential.Builder().setId("google@example.test").setIdToken("google-proof").build()
        }

        openManageAccountAndReconnect()

        assertNotice("reconnected", null)
        assertEquals(listOf("GetGoogleIdOption", "GetSignInWithGoogleOption"), options.toList())
        assertReconnectRequest(requests.single(), originalToken)
    }

    @Test
    fun disabledGoogleReconnectReportsProviderUnavailable() {
        useGoogleConfig(GoogleSignInMethod(enabled = false, clientId = "test-google-client"))
        assertProviderUnavailable()
    }

    @Test
    fun blankGoogleClientIdReportsProviderUnavailable() {
        useGoogleConfig(GoogleSignInMethod(enabled = true, clientId = " "))
        assertProviderUnavailable()
    }

    @Test
    fun missingRefreshTokenRejectsReconnectBeforeOpeningThePicker() {
        context.getSharedPreferences("supertokens-android-shared-preferences", Context.MODE_PRIVATE)
            .edit().remove("st-storage-item-st-refresh-token").apply()

        openManageAccountAndReconnect()

        assertNotice("reconnect-failed", "UNAUTHORISED")
        assertEquals(0, proofRequests.get())
        assertTrue(requests.isEmpty())
    }

    @Test
    fun reconnectCarriesOnlyTheSessionHandleInItsInternalHeader() {
        openManageAccountAndReconnect()

        assertNotice("reconnected", null)
        assertTrue("The internal session header must contain only the stable session handle",
            internalSessionHeader.get() == "session-1")
        assertReconnectRequest(requests.single(), originalToken)
    }

    @Test
    fun sessionExpiryWhileSendingReconnectReportsUnauthorised() {
        beforeReconnectGuard = { SuperTokensSessionBridge.clearLocalSession(context) }

        openManageAccountAndReconnect()

        assertNotice("reconnect-failed", "UNAUTHORISED")
        assertTrue(requests.isEmpty())
        assertEquals(listOf(RowndEventType.SignInMethodReconnectFailed), reconnectEvents())
    }

    private fun useGoogleConfig(google: GoogleSignInMethod) {
        val config = rownd.state.value.appConfig.config
        rownd.stateRepo.getStore().dispatch(StateAction.SetAppConfig(AppConfigState(config = config.copy(
            hub = config.hub.copy(auth = config.hub.auth.copy(signInMethods = config.hub.auth.signInMethods.copy(google = google))),
        ))))
        rownd.signInWithGoogle.getReconnectIdToken = defaultProof
    }

    private fun assertProviderUnavailable() {
        val credentialRequests = AtomicInteger()
        rownd.signInWithGoogle.requestReconnectCredential = { _, _ ->
            credentialRequests.incrementAndGet()
            error("Must not open a picker without Google config")
        }
        openManageAccountAndReconnect()

        assertNotice("reconnect-failed", "SIGN_IN_METHOD_PROVIDER_UNAVAILABLE")
        assertEquals(0, credentialRequests.get())
        assertTrue(requests.isEmpty())
    }

    private fun openManageAccountAndReconnect() = openManageAccount {
        view.rowndJavascriptInterface.postSecureMessage(RECONNECT)
    }

    private fun triggerReconnect() = instrumentation.runOnMainSync {
        view.rowndJavascriptInterface.postSecureMessage(RECONNECT)
    }

    private fun openManageAccount(onViewReady: () -> Unit) {
        scenario = ActivityScenario.launch(NewIntentTestActivity::class.java).also {
            it.onActivity { activity ->
                view = RowndWebView(activity, null).apply {
                    rowndClient = rownd
                    targetPage = HubPageSelector.ManageAccount
                    webViewClient = object : WebViewClient() {
                        override fun onPageStarted(webView: WebView, url: String, favicon: Bitmap?) =
                            rowndWebViewClient.onPageStarted(webView, url, favicon)

                        override fun onPageFinished(webView: WebView, url: String) {
                            rowndWebViewClient.onPageFinished(webView, url)
                            rowndWebViewClient.onHubLoaded()
                            if (documentAccessToken != null) {
                                rowndWebViewClient.onHubAuthentication()
                            } else {
                                readyWithoutAuthentication.compareAndSet(null, !hasPendingTargetPageRequest())
                            }
                        }

                        override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest) =
                            WebResourceResponse("text/html", "UTF-8", """
                                <script>
                                window.rownd = {user:{manageAccount: options => window.reconnectNotice = options}};
                                </script>
                            """.trimIndent().byteInputStream())
                    }
                }
                activity.setContentView(view)
                onViewReady()
            }
        }
    }

    private fun assertNotice(expected: String, reason: String?) {
        assertTrue("No reconnect event; requests: ${requests.map { it.url.encodedPath }}", noticeReady.await(10, TimeUnit.SECONDS))
        val result = AtomicReference<String>()
        assertTrue("ManageAccount was not called with the notice", waitUntil {
            instrumentation.runOnMainSync {
                view.evaluateJavascript("window.reconnectNotice || null") { result.set(it) }
            }
            result.get()?.contains("\"sign_in_method_notice\"") == true
        })
        val notice = JSONObject(result.get())
        val outcome = "ManageAccount notice $notice after ${requests.map { it.url.encodedPath }}"
        assertEquals(outcome, expected, notice.getString("sign_in_method_notice"))
        assertEquals(outcome, reason, if (notice.has("reason")) notice.getString("reason") else null)
        assertEquals(HubPageSelector.ManageAccount, view.targetPage)
    }

    private fun assertReconnectRequest(request: Request, token: String) {
        assertEquals("/auth/tenant-1/signinup", request.url.encodedPath)
        assertEquals("Bearer $token", request.header("Authorization"))
        assertEquals("header", request.header("st-auth-mode"))
        assertEquals("3.1", request.header("fdi-version"))
        assertEquals("thirdparty", request.header("rid"))
        assertNull(request.header(RECONNECT_SESSION_HEADER))
        val buf = Buffer().also { request.body!!.writeTo(it) }
        val body = JSONObject(buf.readUtf8())
        assertEquals("google", body.getString("thirdPartyId"))
        assertFalse(body.has("clientType"))
        assertEquals("google-proof", body.getJSONObject("oAuthTokens").getString("id_token"))
        assertTrue(body.getBoolean("shouldTryLinkingWithSessionUser"))
        assertEquals("method-1", body.getJSONObject("reconnect").getString("method_id"))
        assertEquals("1234567890", body.getJSONObject("reconnect").getString("expected_user_id"))
        assertFalse(body.has("intent"))
    }

    private fun reconnectEvents() = events.map { it.event }.filter {
        it in setOf(RowndEventType.SignInStarted, RowndEventType.SignInCompleted, RowndEventType.SignInFailed,
            RowndEventType.SignInMethodReconnected, RowndEventType.SignInMethodReconnectFailed)
    }

    private fun response(request: Request, status: Int, json: String) = Response.Builder()
        .request(request).protocol(Protocol.HTTP_1_1).code(status).message("Stub")
        .header("Content-Type", "application/json")
        .body(json.toResponseBody("application/json".toMediaType())).build()

    private fun waitUntil(predicate: () -> Boolean): Boolean {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        do {
            if (predicate()) return true
            Thread.sleep(25)
        } while (System.nanoTime() < deadline)
        return false
    }

    private companion object {
        const val API_DOMAIN = "https://api.example"
        const val OK = """{"status":"OK","createdNewRecipeUser":false,"user":{"id":"1234567890","loginMethods":[{"recipeId":"thirdparty","thirdParty":{"id":"google","userId":"subject"},"tenantIds":["tenant-1"]}]}}"""
        const val RECONNECT = """{"type":"trigger_sign_in_with_google","payload":{"purpose":"reconnect","method_id":"method-1","expected_user_id":"1234567890"}}"""
    }
}
