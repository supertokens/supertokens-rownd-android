package io.rownd.android

import android.app.Application
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.supertokens.session.SuperTokens
import io.ktor.client.engine.mock.MockEngineConfig
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.http.headersOf
import io.rownd.android.di.module.FakeNetworkModule
import io.rownd.android.models.domain.AppConfigConfig
import io.rownd.android.models.domain.AppConfigState
import io.rownd.android.models.domain.SuperTokensAppInfo
import io.rownd.android.models.domain.SuperTokensConfig
import io.rownd.android.models.domain.User
import io.rownd.android.models.repos.StateAction
import io.rownd.android.util.AppLifecycleListener
import io.rownd.android.util.AuthLevel
import io.rownd.android.util.JwtGenerator
import io.rownd.android.util.RowndEvent
import io.rownd.android.util.RowndEventType
import io.rownd.android.util.SignInUpRefusedException
import io.rownd.android.util.SuperTokensSessionBridge
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class NativeGoogleSignInResultInstrumentedTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val previousStore = runCatching { Rownd.store }.getOrNull()
    private var token = JwtGenerator().generateTestJwt(sessionHandle = "native-google")
    private lateinit var rownd: RowndClient
    private val events = mutableListOf<RowndEvent>()
    private val presentations = mutableListOf<RowndSignInJsOptions>()
    private lateinit var body: JSONObject
    private var fdiVersion: String? = null
    private var response = """{"status":"OK","createdNewRecipeUser":true}"""
    private var issueSession = false
    private var returningIdentity: String? = null

    @Before fun setUp() {
        SuperTokens.resetForTests()
        SuperTokensSessionBridge.clearLocalSession(context)
        SuperTokens.Builder(context, "https://api.example").apiBasePath("/auth").tokenTransferMethod("header").build()
        SuperTokensSessionBridge.isInitialized.set(true)
        val engine = MockEngineConfig().apply {
            addHandler { request ->
                assertEquals("/auth/signinup", request.url.encodedPath)
                body = JSONObject(request.body.toByteArray().decodeToString())
                fdiVersion = request.headers["fdi-version"]
                val link = body.getBoolean("shouldTryLinkingWithSessionUser")
                val result = when {
                    returningIdentity == "primary" && link ->
                        """{"status":"SIGN_IN_UP_NOT_ALLOWED","reason":"ERR_CODE_021"}"""
                    returningIdentity != null -> {
                        if (!link) SuperTokensSessionBridge.bootstrapSession(context, token, "google-refresh", replaceExisting = true)
                        """{"status":"OK","createdNewRecipeUser":false}"""
                    }
                    else -> {
                        if (issueSession) SuperTokensSessionBridge.bootstrapSession(context, token, "google-refresh", replaceExisting = true)
                        response
                    }
                }
                respond(result, headers = headersOf("Content-Type", "application/json"))
            }
        }
        rownd = RowndClient(DaggerTestRowndGraph.builder().fakeNetworkModule(FakeNetworkModule(engine)).build())
        // Completion deduplication reads the singleton store even for this test client.
        Rownd.store = rownd.stateRepo.getStore()
        rownd.appHandleWrapper = AppLifecycleListener(context.applicationContext as Application)
        rownd.stateRepo.getStore().dispatch(StateAction.SetAppConfig(AppConfigState(config = AppConfigConfig(
            supertokens = SuperTokensConfig(SuperTokensAppInfo("https://api.example", "/auth")),
        ))))
        rownd.eventEmitter.addListener { events.add(it) }
        rownd.signInWithGoogle.showSignIn = { presentations.add(it) }
    }

    @After fun tearDown() {
        Rownd.store = previousStore ?: Rownd.stateRepo.getStore()
        rownd.appHandleWrapper?.unregister()
        rownd.authenticatedApiClient.client.close()
        SuperTokensSessionBridge.clearLocalSession(context)
        SuperTokens.resetForTests()
        SuperTokensSessionBridge.isInitialized.set(false)
    }

    @Test fun nonOkResponseReopensHubErrorAndDoesNotComplete() = runBlocking {
        installSession(AuthLevel.Verified)
        for ((reason, kind) in listOf(
            "SIGN_IN_METHOD_DISCONNECTED" to "disconnected-method",
            "DISCONNECT_OWNER_CHANGED" to "account-review",
            "DISCONNECT_POLICY_INVALID" to "account-review",
            "ERR_CODE_023" to null,
        )) {
            val status = "SIGN_IN_UP_NOT_ALLOWED"
            response = """{"status":"$status","reason":"$reason"}"""
            val refusal = runCatching { rownd.authRepo.exchangeGoogleIdToken("provider-id-token", purpose = "connect_account") }
                .exceptionOrNull() as SignInUpRefusedException
            assertEquals(status, refusal.status)
            assertEquals(reason, refusal.reason)
            completeGoogleSignIn(purpose = "connect_account")
            val options = JSONObject(presentations.single().toJsonString())
            assertEquals("error", options.getString("login_step"))
            assertEquals(kind, options.optString("error_kind").takeUnless { options.isNull("error_kind") })
            assertFalse("Refusal must omit method", options.has("method"))
            assertEquals("google", options.getString("sign_in_type"))
            assertEquals(reason, options.getString("error_message"))
            val event = events.single()
            assertEquals(RowndEventType.SignInFailed, event.event)
            assertEquals(status, event.data["reason"])
            assertEquals(reason, event.data["message"])
            assertNull(rownd.state.value.signIn.lastSignIn)
            assertEquals(token, SuperTokensSessionBridge.getAccessToken(context))
            presentations.clear()
            events.clear()
        }
    }

    @Test fun okWithoutAdoptedSessionReopensHubErrorAndDoesNotComplete() = runBlocking {
        completeGoogleSignIn()

        assertEquals(RowndSignInLoginStep.Error, presentations.single().loginStep)
        assertEquals(RowndEventType.SignInFailed, events.single().event)
        assertEquals("Native session was not adopted", events.single().data["error"])
        assertNull(rownd.state.value.signIn.lastSignIn)
        assertFalse(body.getBoolean("shouldTryLinkingWithSessionUser"))
        assertEquals("3.1", fdiVersion)
    }

    @Test fun refusalWithoutAReasonReportsTheStatusAsTheError() = runBlocking {
        response = """{"status":"NO_EMAIL_GIVEN_BY_PROVIDER"}"""

        completeGoogleSignIn()

        val event = events.single()
        assertEquals(RowndEventType.SignInFailed, event.event)
        assertEquals("NO_EMAIL_GIVEN_BY_PROVIDER", event.data["reason"])
        assertEquals("NO_EMAIL_GIVEN_BY_PROVIDER", event.data["error"])
    }

    @Test fun failureWithoutAReasonOrStatusReportsAGeneralError() {
        rownd.signInWithGoogle.emitSignInFailed(null)

        assertEquals("GENERAL_ERROR", events.single().data["error"])
    }

    @Test fun okCannotReuseThePreviousSessionWhenNotLinking() = runBlocking {
        installSession(AuthLevel.Verified)

        completeGoogleSignIn()

        assertEquals(RowndSignInLoginStep.Error, presentations.single().loginStep)
        assertEquals(RowndEventType.SignInFailed, events.single().event)
        assertEquals(token, rownd.state.value.auth.accessToken)
    }

    @Test fun derivedNewUserTypeShowsSuccessInsteadOfNoAccount() = runBlocking {
        issueSession = true

        completeGoogleSignIn()

        assertEquals(RowndSignInLoginStep.Success, presentations.single().loginStep)
        assertEquals(RowndSignInUserType.NewUser, presentations.single().userType)
        assertEquals(RowndEventType.SignInCompleted, events.single().event)
        assertEquals("new_user", events.single().data["user_type"])
        assertEquals(token, rownd.state.value.auth.accessToken)
    }

    @Test fun guestAndInstantSignIntoExistingStandaloneAccountWithoutLinking() = runBlocking {
        returningIdentity = "standalone"
        for (authLevel in listOf(AuthLevel.Guest, AuthLevel.Instant)) {
            token = JwtGenerator().generateTestJwt(sessionHandle = "returning-${authLevel.name.lowercase()}")
            val anonymousToken = JwtGenerator().generateTestJwt(sessionHandle = "native-${authLevel.name.lowercase()}")
            installSession(authLevel, anonymousToken)
            completeGoogleSignIn()
            assertReturningAccountAdopted()
            presentations.clear()
            events.clear()
        }
    }

    @Test fun explicitConnectAccountRequestsLinkingForVerifiedUser() = runBlocking {
        installSession(AuthLevel.Verified)

        completeGoogleSignIn(purpose = "connect_account")

        assertLinked()
    }

    @Test fun guestSignsIntoExistingPrimaryAccountBeforeTheProfileHasLoaded() = runBlocking {
        returningIdentity = "primary"
        val guestToken = JwtGenerator().generateTestJwt(sessionHandle = "native-guest", authLevel = "guest")
        SuperTokensSessionBridge.bootstrapSession(context, guestToken, "guest-refresh", replaceExisting = true)

        assertNull(rownd.state.value.auth.accessToken)
        completeGoogleSignIn()

        assertReturningAccountAdopted()
    }

    private fun assertReturningAccountAdopted() {
        assertEquals(RowndSignInLoginStep.Success, presentations.single().loginStep)
        assertEquals(token, SuperTokensSessionBridge.storedAccessToken(context))
        assertEquals(token, rownd.state.value.auth.accessToken)
        assertFalse(body.getBoolean("shouldTryLinkingWithSessionUser"))
        assertEquals("3.1", fdiVersion)
        assertEquals(listOf(RowndEventType.SignInCompleted), events.map { it.event })
    }

    private fun assertLinked() {
        assertTrue(body.getBoolean("shouldTryLinkingWithSessionUser"))
        assertEquals("3.1", fdiVersion)
        assertEquals(token, rownd.state.value.auth.accessToken)
        assertEquals(token, SuperTokensSessionBridge.storedAccessToken(context))
        assertEquals(RowndSignInLoginStep.Success, presentations.single().loginStep)
        assertEquals(listOf(RowndEventType.SignInCompleted), events.map { it.event })
    }

    private suspend fun installSession(authLevel: AuthLevel, accessToken: String = token) {
        SuperTokensSessionBridge.bootstrapSession(context, accessToken, "google-refresh", replaceExisting = true)
        assertTrue(SuperTokensSessionBridge.syncRowndAuthStateFromSuperTokens(context, rownd.stateRepo.getStore()))
        rownd.stateRepo.getStore().dispatch(StateAction.SetUser(User(authLevel = authLevel)))
    }

    private suspend fun completeGoogleSignIn(purpose: String? = null) {
        rownd.signInWithGoogle.completeGoogleSignIn("provider-id-token", RowndSignInIntent.SignIn, purpose) { true }
    }
}
