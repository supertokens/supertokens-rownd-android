package io.rownd.android

import android.app.Application
import android.webkit.WebView
import android.webkit.WebViewClient
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import com.supertokens.session.SuperTokens
import com.supertokens.session.EventHandler
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockEngineConfig
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.HttpRequestRetry
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.rownd.android.di.module.FakeNetworkModule
import io.rownd.android.models.domain.AuthState
import io.rownd.android.models.domain.User
import io.rownd.android.models.domain.SuperTokensAppInfo
import io.rownd.android.models.domain.SuperTokensConfig
import io.rownd.android.models.repos.StateAction
import io.rownd.android.util.JwtGenerator
import io.rownd.android.util.NativeEmailVerificationApiClient
import io.rownd.android.util.NewIntentTestActivity
import io.rownd.android.util.SuperTokensSessionBridge
import io.rownd.android.views.HubPageSelector
import io.rownd.android.views.RowndWebView
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

@RunWith(AndroidJUnit4::class)
class VerificationProfileInstrumentedTest {
    private lateinit var rownd: RowndClient
    private val requested = CompletableDeferred<Unit>()
    private val release = CompletableDeferred<Unit>()
    private var status = HttpStatusCode.OK
    private var currentVerification = true
    private var verifications = 0

    @Before
    fun setUp() {
        val engine = MockEngineConfig().apply {
            addHandler {
                requested.complete(Unit)
                release.await()
                respond("""{"data":{"email":"verified@example.com"}}""", status,
                    headersOf("Content-Type", "application/json"))
            }
        }
        rownd = RowndClient(DaggerTestRowndGraph.builder().fakeNetworkModule(FakeNetworkModule(engine)).build())
        rownd.config.apiUrl = "https://api.example.com"
        rownd.authenticatedApiClient.client = rownd.authenticatedApiClient.client.config {
            install(HttpRequestRetry) { maxRetries = 0 }
        }
        rownd.stateRepo.getStore().dispatch(StateAction.SetAuth(AuthState(accessToken = "S1")))
        rownd.stateRepo.getStore().dispatch(StateAction.SetUser(User(data = mapOf("email" to "old@example.com"))))
    }

    @After
    fun tearDown() {
        release.complete(Unit)
        rownd.authenticatedApiClient.client.close()
        rownd.closeNativeEmailVerificationTransport()
    }

    @Test
    fun verificationRefreshReplacesCachedProfile() = runBlocking {
        val load = rownd.userRepo.loadUserAsync { currentVerification }
        withTimeout(5_000) { requested.await() }
        assertEquals("old@example.com", rownd.state.value.user.data["email"])
        release.complete(Unit)
        assertEquals("verified@example.com", withTimeout(5_000) { load.await() }?.data?.get("email"))
        assertEquals("verified@example.com", rownd.state.value.user.data["email"])
    }

    @Test
    fun supersedingLoginWinsOverDelayedVerificationProfile() = runBlocking {
        val load = rownd.userRepo.loadUserAsync { currentVerification }
        withTimeout(5_000) { requested.await() }
        val newer = User(data = mapOf("email" to "new-login@example.com"))
        rownd.stateRepo.getStore().dispatch(StateAction.SetAuth(AuthState(accessToken = "S2")))
        // The new session's profile arrives through its own profile write, which supersedes the load.
        rownd.userRepo.applyHubUpdate(newer, "S2")
        release.complete(Unit)
        assertNull(withTimeout(5_000) { load.await() })
        assertEquals(newer, rownd.state.value.user)
    }

    @Test
    fun signOutWinsOverDelayedVerificationProfile() = runBlocking {
        val load = rownd.userRepo.loadUserAsync { currentVerification }
        withTimeout(5_000) { requested.await() }
        currentVerification = false
        rownd.stateRepo.getStore().dispatch(StateAction.SetAuth(AuthState()))
        rownd.stateRepo.getStore().dispatch(StateAction.SetUser(User()))
        release.complete(Unit)
        assertNull(withTimeout(5_000) { load.await() })
        assertEquals(AuthState(), rownd.state.value.auth)
        assertEquals(User(), rownd.state.value.user)
    }

    @Test
    fun supersededVerificationCannotWriteEvenWithSameAccessToken() = runBlocking {
        val load = rownd.userRepo.loadUserAsync { currentVerification }
        withTimeout(5_000) { requested.await() }
        currentVerification = false
        release.complete(Unit)
        assertNull(withTimeout(5_000) { load.await() })
        assertEquals("old@example.com", rownd.state.value.user.data["email"])
    }

    @Test
    fun staleNotFoundCannotSignOutReplacementSession() = runBlocking {
        status = HttpStatusCode.NotFound
        val load = rownd.userRepo.loadUserAsync()
        withTimeout(5_000) { requested.await() }
        rownd.stateRepo.getStore().dispatch(StateAction.SetAuth(AuthState(accessToken = "S2")))
        rownd.userRepo.applyHubUpdate(User(data = mapOf("email" to "new@example.com")), "S2")
        release.complete(Unit)
        assertNull(withTimeout(5_000) { load.await() })
        assertEquals("S2", rownd.state.value.auth.accessToken)
        assertEquals("new@example.com", rownd.state.value.user.data["email"])
    }

    @Test
    fun supersededSaveStillReturnsTheSavedProfileWithoutWritingIt() = runBlocking {
        val save = rownd.userRepo.set("nickname", "saved")
        withTimeout(5_000) { requested.await() }
        val newer = User(data = mapOf("email" to "hub@example.com"))
        rownd.userRepo.applyHubUpdate(newer, "S1")
        release.complete(Unit)
        assertEquals("verified@example.com", withTimeout(5_000) { save.await() }?.data?.get("email"))
        assertEquals(newer, rownd.state.value.user)
    }

    @Test
    fun droppedResponseForReplacedSessionLoadsTheCurrentProfile() = runBlocking {
        val load = rownd.userRepo.loadUserAsync()
        withTimeout(5_000) { requested.await() }
        rownd.stateRepo.getStore().dispatch(StateAction.SetAuth(AuthState(accessToken = "S2")))
        release.complete(Unit)
        assertNull(withTimeout(5_000) { load.await() })
        withTimeout(5_000) {
            while (rownd.state.value.user.data["email"] != "verified@example.com" || rownd.state.value.user.isLoading) delay(10)
        }
    }

    @Test
    fun profileFailurePreservesAdoptedSession() = runBlocking {
        status = HttpStatusCode.ServiceUnavailable
        val load = rownd.userRepo.loadUserAsync { currentVerification }
        withTimeout(5_000) { requested.await() }
        release.complete(Unit)
        assertNull(withTimeout(5_000) { load.await() })
        assertEquals("S1", rownd.state.value.auth.accessToken)
        assertEquals("old@example.com", rownd.state.value.user.data["email"])
    }

    @Test
    fun verificationAckDoesNotWaitForProfileAndClosingHubDoesNotCancelLoad() {
        assertVerificationAckWithDelayedProfile(HttpStatusCode.OK)
    }

    @Test
    fun profileFailureDoesNotFailAckOrReplayConsumedVerification() {
        assertVerificationAckWithDelayedProfile(HttpStatusCode.ServiceUnavailable)
    }

    @Test
    fun nativeRefreshDuringVerificationProfileLoadKeepsHydration() {
        assertVerificationAckWithDelayedProfile(HttpStatusCode.OK, refreshDuringLoad = true)
    }

    @Test
    fun replacementSessionDuringVerificationProfileLoadRejectsOldHydration() {
        assertVerificationAckWithDelayedProfile(HttpStatusCode.OK, refreshDuringLoad = true, differentSession = true)
    }

    @Test
    fun coldStartVerificationAdoptsReplacementDespiteLegacyStoreRestore() {
        assertVerificationAckWithDelayedProfile(HttpStatusCode.OK, restoreLegacyDuringVerify = true)
    }

    private fun assertVerificationAckWithDelayedProfile(
        profileStatus: HttpStatusCode,
        refreshDuringLoad: Boolean = false,
        differentSession: Boolean = false,
        restoreLegacyDuringVerify: Boolean = false,
    ) = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val previousConfig = Rownd.config.supertokens
        val previousBaseUrl = Rownd.config.baseUrl
        val view = AtomicReference<RowndWebView>()
        val loaded = CountDownLatch(1)
        val jwt = JwtGenerator()
        val originalToken = jwt.generateTestJwt(sessionHandle = "verification-original")
        val replacementToken = jwt.generateTestJwt(sessionHandle = "verification-replacement")
        val refreshedToken = jwt.generateTestJwt(sessionHandle = if (differentSession) "new-session" else "verification-replacement")
        status = profileStatus
        SuperTokens.resetForTests()
        SuperTokens.Builder(context, "https://api.example.com").apiBasePath("/auth").tokenTransferMethod("header")
            .eventHandler(SuperTokensSessionBridge.sessionEventHandler).build()
        SuperTokensSessionBridge.addSessionEventListener(rownd.nativeSessionEventListener)
        SuperTokensSessionBridge.isInitialized.set(true)
        Rownd._registerActivityLifecycle(context.applicationContext as Application)
        rownd._registerActivityLifecycle(context.applicationContext as Application)
        Rownd.config.baseUrl = "https://hub.example.com"
        Rownd.config.supertokens = SuperTokensConfig(appInfo = SuperTokensAppInfo(apiDomain = "https://api.example.com", apiBasePath = "/auth"))
        SuperTokensSessionBridge.bootstrapSession(context, originalToken, "original-refresh", replaceExisting = true)
        val store = rownd.stateRepo.getStore()
        store.dispatch(StateAction.SetAuth(if (restoreLegacyDuringVerify) AuthState() else AuthState(accessToken = originalToken)))
        val beforeRestore = store.currentState
        val mockTransport = NativeEmailVerificationApiClient(rownd.rowndContext, MockEngine { request ->
            verifications++
            assertEquals("/auth/user/email/verify", request.url.encodedPath)
            assertEquals("Bearer $originalToken", request.headers[HttpHeaders.Authorization])
            if (restoreLegacyDuringVerify) {
                store.dispatch(StateAction.RestorePersistedState(
                    beforeRestore, beforeRestore.copy(auth = AuthState(accessToken = "legacy-token")),
                ))
                assertEquals("legacy-token", store.currentState.auth.accessToken)
            }
            respond("""{"status":"OK"}""", HttpStatusCode.OK, headersOf(
                HttpHeaders.ContentType to listOf("application/json"),
                "st-access-token" to listOf(replacementToken),
                "st-refresh-token" to listOf("replacement-refresh"),
                "front-token" to listOf(SuperTokensSessionBridge.buildFrontToken(replacementToken)),
            ))
        })
        rownd.nativeEmailVerificationApiClient.client = mockTransport.client
        val url = "https://hub.example.com/account/verify-email?token=test-token&rowndPendingVerificationId=test-pending&apiDomain=https%3A%2F%2Fapi.example.com&apiBasePath=%2Fauth"
        val scenario = ActivityScenario.launch(NewIntentTestActivity::class.java)
        try {
            instrumentation.runOnMainSync {
                view.set(RowndWebView(context, null).apply {
                    rowndClient = rownd
                    targetPage = HubPageSelector.DeepLink
                    webViewClient = object : WebViewClient() {
                        override fun onRenderProcessGone(webView: WebView, detail: RenderProcessGoneDetail) =
                            (webView as RowndWebView).rowndWebViewClient.onRenderProcessGone(webView, detail)

                        override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest) = WebResourceResponse(
                            "text/html", "UTF-8", """<script>window.addEventListener('rownd:native-email-verification', e => window.verificationResult = e.detail);</script>""".byteInputStream())
                        override fun onPageFinished(view: WebView, url: String) { loaded.countDown() }
                    }
                    loadUrl(url)
                })
            }
            scenario.onActivity { it.setContentView(view.get()) }
            assertTrue(loaded.await(5, TimeUnit.SECONDS))
            instrumentation.runOnMainSync {
                view.get().rowndJavascriptInterface.postSecureMessage("""{"type":"verify_email","payload":{"request_id":"profile-test"}}""")
            }
            withTimeout(5_000) { requested.await() }
            withTimeout(5_000) {
                while (evaluateJavascript(view.get(), "window.verificationResult?.status") != "\"OK\"") delay(25)
            }
            assertEquals(1, verifications)
            assertTrue(replacementToken == rownd.state.value.auth.accessToken)
            if (refreshDuringLoad) {
                SuperTokensSessionBridge.bootstrapSessionIfCurrent(
                    context, refreshedToken, "refreshed-refresh", frontToken = null, antiCSRF = null,
                    replaceExisting = true,
                    expectedSignOutGeneration = SuperTokensSessionBridge.currentSignOutGeneration(),
                    commitsSignIn = differentSession,
                )
                SuperTokensSessionBridge.sessionEventHandler.handleEvent(EventHandler.EventType.REFRESH_SESSION)
                assertTrue("refresh event must update the store", withTimeoutOrNull(5_000) {
                    while (rownd.state.value.auth.accessToken != refreshedToken) delay(10)
                    true
                } ?: false)
                if (differentSession) {
                    rownd.userRepo.applyHubUpdate(User(data = mapOf("email" to "new-login@example.com")), refreshedToken)
                }
            }
            instrumentation.runOnMainSync { view.get().destroy() }
            view.set(null)
            release.complete(Unit)
            withTimeout(5_000) { while (rownd.state.value.user.isLoading) delay(25) }
            if (differentSession) {
                assertEquals("new-login@example.com", rownd.state.value.user.data["email"])
            } else if (profileStatus == HttpStatusCode.OK) {
                assertTrue("verification profile must hydrate", withTimeoutOrNull(5_000) {
                    while (rownd.state.value.user.data["email"] != "verified@example.com") delay(25)
                    true
                } ?: false)
                assertEquals("verified@example.com", rownd.state.value.user.data["email"])
            }
            assertTrue((if (refreshDuringLoad) refreshedToken else replacementToken) == rownd.state.value.auth.accessToken)
            assertEquals(1, verifications)
        } finally {
            release.complete(Unit)
            instrumentation.runOnMainSync { view.get()?.destroy() }
            scenario.close()
            mockTransport.close()
            Rownd.config.supertokens = previousConfig
            Rownd.config.baseUrl = previousBaseUrl
            SuperTokensSessionBridge.removeSessionEventListener(rownd.nativeSessionEventListener)
            SuperTokensSessionBridge.clearLocalSession(context)
            SuperTokens.resetForTests()
            SuperTokensSessionBridge.isInitialized.set(false)
        }
    }

    private fun evaluateJavascript(view: RowndWebView, script: String): String {
        val result = AtomicReference<String>()
        val completed = CountDownLatch(1)
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            view.evaluateJavascript(script) { result.set(it); completed.countDown() }
        }
        assertTrue(completed.await(5, TimeUnit.SECONDS))
        return result.get()
    }
}
