package io.rownd.rowndtestsandbox

import android.content.Intent
import android.net.Uri
import android.os.SystemClock
import android.webkit.CookieManager
import android.webkit.WebStorage
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.ComposeTimeoutException
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.web.sugar.Web.onWebView
import androidx.test.espresso.web.webdriver.DriverAtoms.findElement
import androidx.test.espresso.web.webdriver.DriverAtoms.webClick
import androidx.test.espresso.web.webdriver.DriverAtoms.webKeys
import androidx.test.espresso.web.webdriver.DriverAtoms.webScrollIntoView
import androidx.test.espresso.web.webdriver.Locator
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import com.supertokens.session.SuperTokensInterceptor
import io.rownd.android.Rownd
import io.rownd.android.util.SuperTokensSessionBridge
import io.rownd.android.views.RowndBottomSheetActivity
import io.rownd.android.views.RowndWebView
import io.rownd.android.views.RowndWebViewModel
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicBoolean

@RunWith(AndroidJUnit4::class)
class RealHubE2ETest {
    @get:Rule
    val composeRule = createEmptyComposeRule()

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val device = UiDevice.getInstance(instrumentation)
    private val harnessUrl = InstrumentationRegistry.getArguments().getString("harnessUrl")
        ?: "http://10.0.2.2:3138"
    private var scenario: ActivityScenario<MainActivity>? = null

    @Before
    fun resetAppAndHarness() {
        if (InstrumentationRegistry.getArguments().getString("preserveDraft") == "true") return
        postHarness("/reset", "{}")
        val cookiesRemoved = AtomicBoolean(false)
        instrumentation.runOnMainSync {
            Rownd.signOut()
            CookieManager.getInstance().removeAllCookies { removed ->
                if (removed) CookieManager.getInstance().flush()
                cookiesRemoved.set(true)
            }
            WebStorage.getInstance().deleteAllData()
        }
        waitUntil("WebView cookies to clear") { cookiesRemoved.get() }
        waitUntil("native session to clear") {
            !Rownd.state.value.auth.isAuthenticated &&
                !runBlocking { SuperTokensSessionBridge.doesSessionExist(context) }
        }
        SandboxObservability.reset()
    }

    @After
    fun closeActivity() {
        device.pressBack()
        device.waitForIdle()
        scenario?.close()
        scenario = null
    }

    @Test
    fun emailOtpCrossesRealHubBridgeAndCreatesOneUsableNativeSession() {
        launchApp()
        val email = uniqueEmail("otp")

        openEmailChallenge(email)
        waitUntil("Hub challenge to reach native state") {
            Rownd.state.value.auth.challengeId != null &&
                Rownd.state.value.auth.userIdentifier == email
        }

        submitOtp(waitForCapture(email).getString("userInputCode"))

        waitForSignedInApp()
        assertEquals("resolved challenge must be cleared", null, Rownd.state.value.auth.challengeId)
        assertEquals("sign-in completion must be emitted once", 1, SandboxObservability.events.value.signInCompletedCount)
        assertProtectedRequestSucceeds()
        assertCompletedConsumesRemain(1)
    }

    @Test
    fun draftEmailVerificationReplacesSessionThroughReleasedSdk() {
        qualifyDraftEmailChange(secureAged = false)
    }

    @Test
    fun verificationAdoptsSessionAfterSlowResponseAndSheetDismissal() {
        assumeVerificationInterruptionQualification()
        qualifyDraftEmailChange(secureAged = false, interruption = VerificationInterruption.DISMISS)
    }

    @Test
    fun signOutDuringVerificationRevokesTheUnadoptedCoreSession() {
        assumeVerificationInterruptionQualification()
        qualifyDraftEmailChange(secureAged = false, interruption = VerificationInterruption.SIGN_OUT)
    }

    @Test
    fun differentUserSignInDuringVerificationKeepsNewLoginAndRevokesReplacement() {
        qualifyDraftEmailChange(secureAged = false, interruption = VerificationInterruption.OTHER_USER)
    }

    private fun assumeVerificationInterruptionQualification() {
        assumeTrue("Interruption qualification requires a Hub with the Pylon 3947 flow",
            InstrumentationRegistry.getArguments().getString("qualifyVerificationInterruptions") == "true")
    }

    private enum class VerificationInterruption { DISMISS, SIGN_OUT, OTHER_USER }

    @Test
    fun secureAgedEmailChangeUsesExistingAccountSignInThenVerifies() {
        assertEquals("Secure qualification requires the newly frozen numeric-policy harness", 600,
            getHarness("/config").getInt("emailChangeSessionMaxAgeSeconds"))
        qualifyDraftEmailChange(secureAged = true)
    }

    private fun qualifyDraftEmailChange(secureAged: Boolean, interruption: VerificationInterruption? = null) {
        assertTrue("Run with ANDROID_REAL_EMAIL_CHANGES=1 to expose the editable email schema",
            getHarness("/config").getBoolean("realEmailChanges"))
        if (InstrumentationRegistry.getArguments().getString("expectedHubUrl") != null) {
            assertEquals(harnessUrl, BuildConfig.API_URL)
            assertEquals(InstrumentationRegistry.getArguments().getString("expectedHubUrl"), BuildConfig.HUB_URL)
            assertEquals("test_app_key", BuildConfig.APP_KEY)
        }
        launchApp()
        val email = uniqueEmail("draft-old")
        val destination = uniqueEmail("draft-new")
        openEmailChallenge(email)
        submitOtp(waitForCapture(email).getString("userInputCode"))
        waitForSignedInApp()
        val originalAccessToken = requireNotNull(runBlocking { Rownd.getAccessToken() })
        val originalHandle = requireNotNull(sessionHandle(originalAccessToken))
        val original = getHarness("/test/email-change-session?handle=$originalHandle")
        val minimumAge = InstrumentationRegistry.getArguments().getString("minimumSessionAgeSeconds")?.toLong() ?: if (secureAged) 605L else 0L
        if (secureAged) assertTrue("Actual aged qualification must exceed the numeric 600-second gate", minimumAge > 600)
        val remaining = minimumAge * 1000 - (System.currentTimeMillis() - original.getLong("timeCreated"))
        if (remaining > 0) SystemClock.sleep(remaining)
        assertTrue(System.currentTimeMillis() - original.getLong("timeCreated") >= minimumAge * 1000)
        println("DRAFT_EMAIL_INITIATION coreCreatedAt=${original.getLong("timeCreated")} ageMs=${System.currentTimeMillis() - original.getLong("timeCreated")}")
        clickResource("e2e.action.manage-account")
        actOnWebElement("[data-testid='rownd-ui-profile-field-email']", """
            element.value = ${JSONObject.quote(destination)};
            element.dispatchEvent(new Event('input', { bubbles: true }));
        """.trimIndent())
        clickHubButton("[data-testid='rownd-ui-profile-save']")
        waitForWebElement(
            "#rph-profile-email-confirmation-description",
            text = "You are about to change your email address to $destination. Please confirm this action.",
        )
        assertEquals(email, getBackendUserData().getString("email"))
        clickHubButton("[data-testid='rownd-ui-profile-email-confirmation'] button", text = "Continue")
        var verificationSessionHandle = originalHandle
        var verificationAccessToken = originalAccessToken
        if (secureAged) {
            waitForWebElement("[data-testid='rownd-ui-email-change-sign-in-explanation']")
            assertEquals(0, harnessCounters().getInt("verificationEmail"))
            val rejectedUpdates = getHarness("/test/email-updates").getJSONArray("updates")
            assertEquals(1, rejectedUpdates.length())
            assertEquals(403, rejectedUpdates.getJSONObject(0).getInt("statusCode"))
            waitUntil("S0 cleared before normal sign-in") { !Rownd.state.value.auth.isAuthenticated }
            assertEquals(0, harnessCounters().getInt("verificationEmail"))
            enterEmailChallenge(email)
            assertEquals(0, harnessCounters().getInt("verificationEmail"))
            submitOtp(waitForCapture(email, passwordlessEmailCount = 2).getString("userInputCode"))
            try {
                waitForWebElement("[data-testid='rownd-ui-profile-email-verification-pending']")
            } catch (failure: ComposeTimeoutException) {
                captureResumedEmailState(EmailResumePhase.REAUTH_TIMEOUT)
                throw failure
            }
            captureResumedEmailState(EmailResumePhase.REAUTH_OBSERVED)
            verificationAccessToken = requireNotNull(runBlocking { Rownd.getAccessToken() })
            verificationSessionHandle = requireNotNull(sessionHandle(verificationAccessToken))
            assertFalse(originalHandle == verificationSessionHandle)
            val resumed = getHarness("/test/email-change-session?handle=$verificationSessionHandle")
            assertEquals(original.getString("userId"), resumed.getString("userId"))
            assertEquals("public", resumed.getString("tenantId"))
            println("SECURE_EMAIL_SR_ADOPTED sameOwner=true newHandle=true destinationMailAfterExistingAccountSignIn=true")
        } else {
            waitForWebElement("[data-testid='rownd-ui-profile-email-verification-pending']")
        }
        val link = Uri.parse(waitForCapture(destination).getString("emailVerifyLink"))
        assertEquals(email, getBackendUserData().getString("email"))
        assertEquals(verificationSessionHandle, sessionHandle(runBlocking { Rownd.getAccessToken() }))
        assertEquals("public", original.getString("tenantId"))
        assertEquals(if (secureAged) 2 else 1, harnessCounters().getInt("passwordlessConsume"))
        val updates = getHarness("/test/email-updates").getJSONArray("updates")
        assertEquals("Initial PUT plus only the required same-owner retry", if (secureAged) 2 else 1, updates.length())
        if (secureAged) assertEquals(403, updates.getJSONObject(0).getInt("statusCode"))
        assertEquals(200, updates.getJSONObject(updates.length() - 1).getInt("statusCode"))
        val pending = getHarness("/test/email-change-session?handle=$verificationSessionHandle").getJSONArray("pending")
        assertEquals(1, pending.length())
        assertEquals(destination, pending.getJSONObject(0).getString("value"))
        assertEquals("PENDING", pending.getJSONObject(0).getString("status"))
        assertEquals(1, harnessCounters().getInt("verificationEmail"))
        assertEquals(if (secureAged) 2 else 1, harnessCounters().getInt("passwordlessEmail"))
        val callback = Uri.Builder().scheme(BuildConfig.DEEP_LINK_SCHEME).authority("account")
            .appendPath("verify-email").encodedQuery(link.encodedQuery).build()
        context.getSharedPreferences("draft-email-qualification", 0).edit()
            .putString("callback", callback.toString()).putString("destination", destination)
            .putString("oldEmail", email)
            .putString("originalHandle", verificationSessionHandle).putString("owner", original.getString("userId"))
            .putInt("checkpointPid", android.os.Process.myPid()).commit()
        if (InstrumentationRegistry.getArguments().getString("prepareDraftOnly") == "true") return
        if (interruption != null) {
            verifyWithHeldResponse(callback, original.getString("userId"), verificationSessionHandle, destination, interruption)
            return
        }
        dispatchVerificationThroughChrome(callback)
        try {
            waitForWebElement("[data-testid='rownd-ui-email-verification-success']")
        } catch (failure: ComposeTimeoutException) {
            reportVerificationFailure(failure)
        } catch (failure: AssertionError) {
            reportVerificationFailure(failure)
        }
        val replacementHandle = requireNotNull(sessionHandle(runBlocking { Rownd.getAccessToken() }))
        assertFalse(verificationSessionHandle == replacementHandle)
        val replacement = getHarness("/test/email-change-session?handle=$replacementHandle")
        assertEquals(original.getString("userId"), replacement.getString("userId"))
        assertEquals("public", replacement.getString("tenantId"))
        assertAccessTokenRejected(originalAccessToken)
        if (secureAged) assertAccessTokenRejected(verificationAccessToken)
        assertFalse(runBlocking { SuperTokensSessionBridge.getRefreshToken(context) }.isNullOrEmpty())
        assertFalse(SuperTokensSessionBridge.getFrontToken(context).isNullOrEmpty())
        assertEquals(0, replacement.getJSONArray("pending").length())
        assertEquals(destination, getBackendUserData().getString("email"))
        assertEquals(if (secureAged) 2 else 1, harnessCounters().getInt("passwordlessConsume"))
        println("DRAFT_EMAIL_REPLACED sameOwner=true pendingCleared=true canonicalPromoted=true cachedEmailMatches=${Rownd.state.value.user.data["email"] == destination}")
        if (InstrumentationRegistry.getArguments().getString("refreshProfileAfterVerification") == "true") {
            assertEquals(destination, runBlocking { Rownd.user.refresh().await() }?.data?.get("email"))
            println("DRAFT_EMAIL_EXPLICIT_PUBLIC_REFRESH profileMatches=true")
        }
        waitUntil("verified canonical email in native profile", 30_000) { Rownd.state.value.user.data["email"] == destination }
        clickHubButton("[data-testid='rownd-ui-email-verification-close']") {
            !hasActiveBottomSheetActivity()
        }
        val beforeReopen = getHarness("/test/http-statuses").getJSONArray("requests").length()
        openAccountEmail(expectedValue = destination)
        assertEquals(replacementHandle, sessionHandle(runBlocking { Rownd.getAccessToken() }))
        assertProtectedRequestSucceeds()
        assertEquals(destination, getBackendUserData().getString("email"))
        fun profileReads() =
            getHarness("/test/http-statuses").getJSONArray("requests").let { requests ->
                (beforeReopen until requests.length()).map(requests::getJSONObject)
                    .filter { it.getString("method") == "GET" && it.getString("path") == "/auth/plugin/rownd/user" }
            }
        waitUntil("reopened Hub to read the profile successfully") {
            profileReads().any { it.getBoolean("originPresent") && it.getInt("status") == 200 }
        }
        assertTrue("Reopening the profile must not produce any profile 401s", profileReads().none { it.getInt("status") == 401 })
    }

    private fun verifyWithHeldResponse(
        callback: Uri,
        ownerId: String,
        originalHandle: String,
        destination: String,
        interruption: VerificationInterruption,
    ) {
        lateinit var competingHandle: String
        lateinit var competingOwner: String
        val competingEmail = uniqueEmail("draft-other")
        postHarness("/test/response-gate", """{"method":"POST","path":"/auth/user/email/verify"}""")
        val issuedHandle = try {
            // The fresh-flow test already covers Chrome handoff. Deliver the same link directly
            // so browser prompts cannot interfere with the fault-injection timing.
            dispatchActionView(callback)
            waitUntil("Core issued a replacement before delivering the verification response") {
                getHarness("/test/response-gate").getBoolean("reached")
            }
            val handle = coreSessionHandles(ownerId).single()
            assertFalse("Core must have already replaced the initiating session", handle == originalHandle)
            assertEquals(ownerId, getHarness("/test/email-change-session?handle=$handle").getString("userId"))
            val heldAt = SystemClock.elapsedRealtime()
            when (interruption) {
                VerificationInterruption.DISMISS -> {
                    clickHubButton("[data-testid='rownd-ui-email-verification-close']", timeoutMs = 20_000) {
                        !hasActiveBottomSheetActivity()
                    }
                    val remainingHold = 12_000 - (SystemClock.elapsedRealtime() - heldAt)
                    if (remainingHold > 0) SystemClock.sleep(remainingHold)
                }
                VerificationInterruption.SIGN_OUT -> {
                    instrumentation.runOnMainSync { Rownd.signOut() }
                    waitUntil("local Rownd sign-out while verification response is held") {
                        !Rownd.state.value.auth.isAuthenticated
                    }
                }
                VerificationInterruption.OTHER_USER -> {
                    competingHandle = signInAnotherUser(competingEmail)
                    waitForCompletedConsumes(2)
                    waitUntil("other user's native profile before verification response delivery") {
                        Rownd.state.value.auth.isAuthenticated && Rownd.state.value.user.data["email"] == competingEmail
                    }
                    competingOwner = getHarness("/test/email-change-session?handle=$competingHandle").getString("userId")
                    assertFalse("the competing login must belong to a different user", ownerId == competingOwner)
                    assertEquals(competingHandle, sessionHandle(runBlocking { SuperTokensSessionBridge.getAccessToken(context) }))
                    assertEquals(listOf(competingHandle), coreSessionHandles(competingOwner))
                    assertProtectedRequestSucceeds()
                    println("VERIFICATION_OTHER_USER signedInBeforeRelease=true authorizedBeforeRelease=true")
                }
            }
            assertEquals(listOf(handle), coreSessionHandles(ownerId))
            handle
        } finally {
            postHarness("/test/response-gate/release", "{}")
        }

        when (interruption) {
            VerificationInterruption.DISMISS -> {
                waitUntil("verified profile to hydrate after sheet dismissal", 30_000) {
                    Rownd.state.value.auth.isAuthenticated && Rownd.state.value.user.data["email"] == destination
                }
                assertEquals(issuedHandle, sessionHandle(runBlocking { Rownd.getAccessToken() }))
                assertProtectedRequestSucceeds()
                assertEquals(destination, getBackendUserData().getString("email"))
                println("DELAYED_VERIFICATION sheetClosedBeforeResponse=true holdMsAtLeast=12000 replacementAdopted=true")
            }
            VerificationInterruption.SIGN_OUT -> {
                waitUntil("unadopted verification session to be revoked in Core", 30_000) {
                    coreSessionHandles(ownerId).isEmpty()
                }
                assertFalse(Rownd.state.value.auth.isAuthenticated)
                assertFalse(runBlocking { SuperTokensSessionBridge.doesSessionExist(context) })
                assertEquals(null, runBlocking { Rownd.getAccessToken() })
                println("VERIFICATION_SIGN_OUT replacementPresentInCoreBeforeRelease=true replacementRevoked=true locallySignedOut=true")
            }
            VerificationInterruption.OTHER_USER -> {
                waitUntil("superseded verification session to be revoked in Core", 30_000) {
                    coreSessionHandles(ownerId).isEmpty()
                }
                assertEquals("the other user's Core session survives", listOf(competingHandle), coreSessionHandles(competingOwner))
                assertTrue(Rownd.state.value.auth.isAuthenticated)
                assertEquals(competingEmail, Rownd.state.value.user.data["email"])
                assertEquals(competingHandle, sessionHandle(runBlocking { SuperTokensSessionBridge.getAccessToken(context) }))
                assertEquals(competingHandle, sessionHandle(runBlocking { Rownd.getAccessToken() }))
                assertProtectedRequestSucceeds()
                println("VERIFICATION_OTHER_USER replacementRevoked=true competingLoginPreserved=true")
            }
        }
    }

    private fun signInAnotherUser(email: String): String {
        val client = OkHttpClient()
        fun passwordlessRequest(path: String, body: JSONObject) = Request.Builder()
            .url("$harnessUrl/auth/signinup/code$path")
            .header("rid", "passwordless")
            .header("st-auth-mode", "header")
            .post(body.toString().toRequestBody("application/json".toMediaType()))
            .build()
        val challenge = client.newCall(passwordlessRequest("", JSONObject().put("email", email))).execute().use {
            assertEquals(200, it.code)
            JSONObject(requireNotNull(it.body).string()).also { result -> assertEquals("OK", result.getString("status")) }
        }
        val consume = JSONObject()
            .put("preAuthSessionId", challenge.getString("preAuthSessionId"))
            .put("deviceId", challenge.getString("deviceId"))
            .put("userInputCode", waitForCapture(email).getString("userInputCode"))
        val handle = client.newCall(passwordlessRequest("/consume", consume)).execute().use {
            assertEquals(200, it.code)
            assertEquals("OK", JSONObject(requireNotNull(it.body).string()).getString("status"))
            val accessToken = requireNotNull(it.header("st-access-token"))
            // Use the real OTP response headers and native bootstrap used by the Hub handoff.
            // Opening another sign-in sheet with existing credentials can skip consuming the OTP.
            SuperTokensSessionBridge.bootstrapSession(
                context, accessToken, requireNotNull(it.header("st-refresh-token")),
                frontToken = requireNotNull(it.header("front-token")), antiCSRF = it.header("anti-csrf"),
                replaceExisting = true,
            )
            requireNotNull(sessionHandle(accessToken))
        }
        assertEquals(handle, sessionHandle(runBlocking { Rownd.getAccessToken() }))
        assertEquals(email, runBlocking { Rownd.user.refresh().await() }?.data?.get("email"))
        return handle
    }

    private fun coreSessionHandles(ownerId: String): List<String> {
        val handles = getHarness("/test/email-change-session-handles?userId=${Uri.encode(ownerId)}").getJSONArray("handles")
        return List(handles.length(), handles::getString)
    }

    @Test
    fun coldVerifiedEmailPersistsAndRefreshesAfterProcessRestart() {
        assumeTrue("Controller checkpoint requires preserved scenario data", InstrumentationRegistry.getArguments().getString("preserveDraft") == "true")
        val saved = context.getSharedPreferences("draft-email-qualification", 0)
        val destination = requireNotNull(saved.getString("destination", null)?.takeIf { it.isNotBlank() })
        launchApp()
        val handle = requireNotNull(sessionHandle(runBlocking { Rownd.getAccessToken() }))
        assertFalse(saved.getString("originalHandle", null) == handle)
        val state = getHarness("/test/email-change-session?handle=$handle")
        assertEquals(saved.getString("owner", null), state.getString("userId"))
        assertEquals("public", state.getString("tenantId"))
        assertEquals(0, state.getJSONArray("pending").length())
        val before = harnessCounters().getInt("stRefresh")
        postHarness("/test/refresh/reset", "{}")
        OkHttpClient.Builder().addInterceptor(SuperTokensInterceptor()).build()
            .newCall(Request.Builder().url("${BuildConfig.API_URL}/test/refresh").build()).execute().use {
                assertEquals(200, it.code)
        }
        assertTrue(harnessCounters().getInt("stRefresh") > before)
        assertEquals(handle, sessionHandle(runBlocking { Rownd.getAccessToken() }))
        assertEquals(destination, getBackendUserData().getString("email"))
        println("DRAFT_EMAIL_COLD_RESTART sameOwner=true publicTenant=true replacementHandle=true refreshSucceeded=true cachedEmailMatches=${Rownd.state.value.user.data["email"] == destination}")
        if (InstrumentationRegistry.getArguments().getString("refreshProfileAfterRestart") == "true") {
            assertEquals(destination, runBlocking { Rownd.user.refresh().await() }?.data?.get("email"))
            println("DRAFT_EMAIL_COLD_EXPLICIT_PUBLIC_REFRESH profileMatches=true")
        }
        waitUntil("persisted verified profile", 30_000) { Rownd.state.value.user.data["email"] == destination }
    }

    @Test
    fun verifiedEmailIsVisibleInHostAndRenderedHubAfterProcessRestart() {
        assumeTrue("Controller checkpoint requires preserved scenario data", InstrumentationRegistry.getArguments().getString("preserveDraft") == "true")
        val saved = context.getSharedPreferences("draft-email-qualification", 0)
        val destination = requireNotNull(saved.getString("destination", null)?.takeIf { it.isNotBlank() })
        val oldEmail = requireNotNull(saved.getString("oldEmail", null)?.takeIf { it.isNotBlank() })
        val previousPid = saved.getInt("checkpointPid", 0)
        val currentPid = android.os.Process.myPid()
        assertTrue("Process must change before the UI checkpoint", previousPid > 0 && previousPid != currentPid)
        assertTrue(saved.edit().putInt("checkpointPid", currentPid).commit())
        reportCheckpoint(JSONObject().put("phase", "entry").put("previousPid", previousPid).put("currentPid", currentPid))
        assertEquals(harnessUrl, BuildConfig.API_URL)
        assertEquals(InstrumentationRegistry.getArguments().getString("expectedHubUrl"), BuildConfig.HUB_URL)
        assertEquals("test_app_key", BuildConfig.APP_KEY)
        launchApp()
        waitUntil("replacement session and canonical profile after restart", 30_000) {
            Rownd.state.value.auth.isAuthenticated && Rownd.state.value.user.data["email"] == destination
        }
        val handle = requireNotNull(sessionHandle(runBlocking { Rownd.getAccessToken() }))
        val server = getHarness("/test/email-change-session?handle=$handle")
        assertEquals(saved.getString("owner", null), server.getString("userId"))
        assertEquals("public", server.getString("tenantId"))
        assertEquals(0, server.getJSONArray("pending").length())
        val methods = server.getJSONArray("loginMethods")
        assertEquals(1, methods.length())
        assertEquals("passwordless", methods.getJSONObject(0).getString("recipeId"))
        assertEquals(destination, methods.getJSONObject(0).getString("email"))
        assertTrue(methods.getJSONObject(0).getBoolean("verified"))
        assertEquals(destination, getBackendUserData().getString("email"))
        reportCheckpoint(JSONObject().put("phase", "native").put("currentPid", currentPid)
            .put("apiOrigin", BuildConfig.API_URL)
            .put("authenticated", Rownd.state.value.auth.isAuthenticated)
            .put("nativeEmailMatchesCanonical", Rownd.state.value.user.data["email"] == destination)
            .put("serverSessionStatus", 200).put("serverProfileStatus", 200))
        waitForResource("e2e.status.email")
        waitForText(destination)
        openAccountEmail()
        val observation = java.util.concurrent.atomic.AtomicReference<JSONObject>()
        val history = java.util.concurrent.CopyOnWriteArrayList<JSONObject>()
        val pending = AtomicBoolean(false)
        val script = """
                (() => {
                    const elements = [...document.querySelectorAll('[data-testid="rownd-ui-profile-field-email"]')];
                    const isVisible = e => {
                        const style = getComputedStyle(e);
                        return e.getClientRects().length > 0 && style.display !== 'none' && style.visibility === 'visible';
                    };
                    const visible = elements.filter(isVisible);
                    const element = visible.length === 1 ? visible[0] : null;
                    const value = element?.value;
                    const url = new URL(location.href);
                    return JSON.stringify({
                        readyState: document.readyState,
                        origin: url.origin === ${JSONObject.quote(BuildConfig.HUB_URL)} ? url.origin : 'other',
                        path: ['/mobile_app', '/account/verify-email'].includes(url.pathname) ? url.pathname : 'other',
                        count: elements.length, visibleCount: visible.length,
                        tag: element?.tagName ?? 'missing',
                        type: element?.type ?? 'missing',
                        visible: !!element && isVisible(element),
                        disabled: !!element?.disabled,
                        value: value === ${JSONObject.quote(destination)} ? 'canonical' :
                            value === ${JSONObject.quote(oldEmail)} ? 'old' :
                            value == null ? 'missing' : value === '' ? 'empty' : 'other'
                    });
                })()
                """.trimIndent()
        try {
            waitUntil("canonical rendered Hub email", 30_000) {
                val current = observation.get()
                if (current?.optString("value") == "canonical" && current.optString("tag") == "INPUT" && current.optInt("visibleCount") == 1 && current.optString("origin") == BuildConfig.HUB_URL) return@waitUntil true
                val webView = activeHubWebView()
                if (webView != null && pending.compareAndSet(false, true)) {
                    instrumentation.runOnMainSync {
                        webView.evaluateJavascript(script) { result ->
                            val sample = runCatching { JSONObject(JSONTokener(result).nextValue() as String).put("callback", "parsed") }
                                .getOrElse { JSONObject().put("callback", "unparseable") }
                            observation.set(sample)
                            if (history.lastOrNull()?.toString() != sample.toString()) {
                                if (history.size >= 8) history.removeAt(0)
                                history.add(sample)
                            }
                            pending.set(false)
                        }
                    }
                }
                false
            }
        } catch (_: AssertionError) {
            // The bounded wait reports its last redacted DOM observation below.
        }
        val dom = observation.get() ?: JSONObject().put("result", "unparseable")
        val diagnostic = JSONObject().put("phase", "rendered").put("dom", dom).put("history", org.json.JSONArray(history)).put("previousPid", previousPid).put("currentPid", currentPid)
            .put("authenticated", Rownd.state.value.auth.isAuthenticated)
            .put("nativeEmailMatchesCanonical", Rownd.state.value.user.data["email"] == destination)
            .put("serverSessionStatus", 200).put("serverOwnerMatches", server.getString("userId") == saved.getString("owner", null))
            .put("serverProfileStatus", 200).put("serverEmailMatchesCanonical", true)
            .put("accessTokenValidLocally", Rownd.state.value.auth.isAccessTokenValid)
        reportCheckpoint(diagnostic)
        assertTrue("EMAIL_E2E_DIAGNOSTIC $diagnostic", dom.optString("value") == "canonical" && dom.optString("tag") == "INPUT" && dom.optInt("visibleCount") == 1 && dom.optString("origin") == BuildConfig.HUB_URL)
        assertTrue(saved.edit().putInt("completedPid", currentPid).commit())
        reportCheckpoint(JSONObject().put("phase", "complete").put("currentPid", currentPid))
    }

    private fun reportCheckpoint(details: JSONObject) {
        instrumentation.sendStatus(0, android.os.Bundle().apply { putString("rownd_e2e", "EMAIL_E2E_DIAGNOSTIC $details") })
    }

    private fun reportVerificationFailure(failure: Throwable): Nothing {
        val labels = listOf("Email verified", "Verification link is invalid", "Verification failed", "Update required", "Open", "Just once", "Verify your new email")
        val details = JSONObject()
        labels.forEachIndexed { index, label -> details.put("label$index", device.hasObject(By.text(label))) }
        val observed = java.util.concurrent.CountDownLatch(1)
        val webView = activeHubWebView()
        if (webView != null) {
            instrumentation.runOnMainSync {
                webView.evaluateJavascript("""
                    JSON.stringify(Object.fromEntries(['success', 'invalid', 'error', 'loading', 'update-required'].map(
                        state => [state, !!document.querySelector('[data-testid="rownd-ui-email-verification-' + state + '"]')]
                    )))
                """.trimIndent()) { value ->
                    runCatching { details.put("dom", JSONObject(JSONTokener(value).nextValue() as String)) }
                    observed.countDown()
                }
            }
            observed.await(5, java.util.concurrent.TimeUnit.SECONDS)
        }
        details.put("webViewAvailable", webView != null)
        reportCheckpoint(JSONObject().put("phase", "verification-failure").put("observations", details))
        throw AssertionError("EMAIL_E2E_VERIFICATION_FAILURE $details", failure)
    }

    @Test
    fun signedOutManageAccountHandsOffToNewWebViewAndCompletesNativeSignIn() {
        launchApp()
        instrumentation.runOnMainSync { Rownd.manageAccount() }
        clickHubButton("form.rph-account-fields-form button", text = "Sign in or sign up") { source ->
            activeHubWebView()?.let { it !== source } == true
        }
        val email = uniqueEmail("manage-recovery")
        enterEmailChallenge(email)
        submitOtp(waitForCapture(email).getString("userInputCode"))

        waitForSignedInApp()
        assertEquals(1, SandboxObservability.events.value.signInCompletedCount)
        assertProtectedRequestSucceeds()
        assertCompletedConsumesRemain(1)
    }

    @Test
    fun nativeV2ResumeThroughRealHubWithoutAgeWait() {
        launchApp()
        val email = uniqueEmail("resume-diagnostic")
        val destination = uniqueEmail("resume-destination")
        openEmailChallenge(email)
        submitOtp(waitForCapture(email).getString("userInputCode"))
        waitForSignedInApp()
        val originalHandle = requireNotNull(sessionHandle(runBlocking { Rownd.getAccessToken() }))
        val original = getHarness("/test/email-change-session?handle=$originalHandle")
        clickResource("e2e.action.manage-account")
        val envelope = JSONObject().put("version", 2).put("request_id", "diagnostic-request-123456")
            .put("expires_at", System.currentTimeMillis() + 60_000)
            .put("local_draft", JSONObject().put("owner_id", original.getString("userId")).put("tenant_id", "public")
                .put("configuration", "").put("changes", JSONObject().put("email", destination)))
        val message = JSONObject().put("type", "sign_in").put("payload", JSONObject().put("was_user_initiated", true).put("email_change", envelope))
        actOnWebElement("[data-testid='rownd-ui-profile-field-email']", """
            const message = $message;
            message.payload.email_change.local_draft.configuration = JSON.stringify([${JSONObject.quote(BuildConfig.API_URL)}, '/auth', 'public', '', ${JSONObject.quote(BuildConfig.APP_KEY)}]);
            window.rowndAndroidSDK.postMessage(JSON.stringify(message));
        """.trimIndent()) { source ->
            !Rownd.state.value.auth.isAuthenticated && activeHubWebView()?.let { it !== source } == true
        }
        waitForWebElement("[data-testid='rownd-ui-email-change-sign-in-explanation']")
        enterEmailChallenge(email)
        submitOtp(waitForCapture(email, passwordlessEmailCount = 2).getString("userInputCode"))
        waitForWebElement("[data-testid='rownd-ui-profile-email-verification-pending']")
        assertTrue(waitForCapture(destination).has("emailVerifyLink"))
        waitUntil("native adoption of the reauthenticated session") {
            Rownd.state.value.auth.isAuthenticated &&
                runBlocking { SuperTokensSessionBridge.doesSessionExist(context) }
        }
        val resumedHandle = requireNotNull(sessionHandle(runBlocking { Rownd.getAccessToken() }))
        assertFalse("reauthentication must create a new session", originalHandle == resumedHandle)
        val resumed = getHarness("/test/email-change-session?handle=$resumedHandle")
        assertEquals(original.getString("userId"), resumed.getString("userId"))
        assertEquals(original.getString("tenantId"), resumed.getString("tenantId"))
        assertProtectedRequestSucceeds()
    }

    @Test
    fun magicLinkActionViewCompletesOnceAndReplayDoesNotReplaceSession() {
        launchApp()
        val email = uniqueEmail("magic")

        openEmailChallenge(email)
        val customSchemeLink = toCustomScheme(waitForCapture(email).getString("urlWithLinkCode"))
        dispatchActionView(customSchemeLink)

        waitForCompletedConsumes(1)
        waitForSignedInApp()
        waitUntil("RowndBottomSheetActivity to close after magic-link authentication") {
            !hasActiveBottomSheetActivity()
        }
        assertFalse("RowndBottomSheetActivity must close after authentication", hasActiveBottomSheetActivity())
        assertEquals(1, SandboxObservability.events.value.signInCompletedCount)
        assertProtectedRequestSucceeds()
        val originalAccessToken = runBlocking { Rownd.getAccessToken() }
        val originalSessionHandle = sessionHandle(originalAccessToken)

        dispatchActionView(customSchemeLink)
        waitUntil("replay Hub to open") {
            device.findObject(By.res("e2e.action.manage-account")) == null
        }
        waitForResource("e2e.action.manage-account")
        assertCompletedConsumesRemain(1)
        assertTrue("existing session must survive replay", Rownd.state.value.auth.isAuthenticated)
        assertTrue(runBlocking { SuperTokensSessionBridge.doesSessionExist(context) })
        assertEquals(originalSessionHandle, sessionHandle(runBlocking { Rownd.getAccessToken() }))
        assertEquals("replay must not emit another completion", 1, SandboxObservability.events.value.signInCompletedCount)
    }

    @Test
    fun restoredSessionCanSignOutInRealManageAccountHubAndStaysSignedOut() {
        launchApp()
        val email = uniqueEmail("manage")
        openEmailChallenge(email)
        submitOtp(waitForCapture(email).getString("userInputCode"))
        waitForSignedInApp()
        val accessTokenBeforeSignOut = requireNotNull(runBlocking { Rownd.getAccessToken() })

        recreateAppAfterHubCloses()
        waitUntil("session to restore after activity recreation") { Rownd.state.value.auth.isAuthenticated }
        assertProtectedRequestSucceeds()

        clickResource("e2e.action.manage-account")
        clickHubButton("[data-testid='rownd-ui-profile-sign-out']") {
            !Rownd.state.value.auth.isAuthenticated &&
                !runBlocking { SuperTokensSessionBridge.doesSessionExist(context) }
        }
        assertAccessTokenRejected(accessTokenBeforeSignOut)
        recreateAppAfterHubCloses()
        waitForResource("e2e.action.open-auth")
        assertFalse(Rownd.state.value.auth.isAuthenticated)
        assertFalse(runBlocking { SuperTokensSessionBridge.doesSessionExist(context) })

        scenario!!.close()
        scenario = ActivityScenario.launch(MainActivity::class.java)
        waitForResource("e2e.action.open-auth")
        assertFalse("signed-out state must survive relaunch", Rownd.state.value.auth.isAuthenticated)
        assertFalse(runBlocking { SuperTokensSessionBridge.doesSessionExist(context) })
    }

    @Test
    fun manageAccountProfileUpdatePersistsAndCrossesRealHubBridgeIntoNativeState() {
        launchApp()
        val email = uniqueEmail("profile")
        val nickname = "Hub nickname ${System.nanoTime()}"
        openEmailChallenge(email)
        submitOtp(waitForCapture(email).getString("userInputCode"))
        waitForSignedInApp()
        waitUntil("initial native profile load to complete") {
            !Rownd.state.value.user.isLoading &&
                Rownd.state.value.user.data["email"] == email &&
                !(Rownd.state.value.user.data["user_id"] as? String).isNullOrBlank()
        }
        assertFalse("test must observe a new nickname", Rownd.state.value.user.data["nickname"] == nickname)

        clickResource("e2e.action.manage-account")
        waitForWebElement("[data-testid='rownd-ui-profile-mobile-tab-personal']")
        onWebView()
            .withElement(findElement(Locator.CSS_SELECTOR, "[data-testid='rownd-ui-profile-mobile-tab-personal']"))
            .perform(webClick())
        waitForWebElement("[data-testid='rownd-ui-profile-field-nickname']")
        onWebView()
            .withElement(findElement(Locator.CSS_SELECTOR, "[data-testid='rownd-ui-profile-field-nickname']"))
            .perform(webKeys(nickname))
        onWebView()
            .withElement(findElement(Locator.CSS_SELECTOR, "[data-testid='rownd-ui-profile-save']"))
            .perform(webClick())

        waitUntil("nickname to persist in the backend") {
            runCatching { getBackendUserData().optString("nickname") == nickname }.getOrDefault(false)
        }
        waitUntil("real Hub user_data_update to update native state") {
            Rownd.state.value.user.data["nickname"] == nickname
        }
        assertEquals(nickname, getBackendUserData().getString("nickname"))
        assertEquals(nickname, Rownd.state.value.user.data["nickname"])
    }

    private fun recreateAppAfterHubCloses() {
        // ActivityScenario restores the pre-recreation lifecycle state. Recreating while
        // the Hub still covers the app can restore PAUSED behind EmptyFloatingActivity.
        waitUntil("Hub to close and app to resume before recreation") {
            !hasActiveBottomSheetActivity() && scenario!!.state == Lifecycle.State.RESUMED
        }
        scenario!!.recreate()
        scenario!!.moveToState(Lifecycle.State.RESUMED)
    }

    private fun launchApp() {
        scenario = ActivityScenario.launch(MainActivity::class.java)
        scenario!!.moveToState(Lifecycle.State.RESUMED)
        val preservingSession = InstrumentationRegistry.getArguments().getString("preserveDraft") == "true"
        waitForResource(if (preservingSession) "e2e.action.manage-account" else "e2e.action.open-auth")
    }

    private fun openEmailChallenge(email: String) {
        clickResource("e2e.action.open-auth")
        waitForWebElement("#rph-sign-in-identifier-input")
        val secure = AtomicBoolean(false)
        val evaluated = AtomicBoolean(false)
        val webView = requireNotNull(activeHubWebView())
        instrumentation.runOnMainSync {
            webView.evaluateJavascript(
                "window.isSecureContext && !!window.crypto && !!window.crypto.subtle && typeof window.crypto.subtle.importKey === 'function'"
            ) { result -> secure.set(result == "true"); evaluated.set(true) }
        }
        waitUntil("Hub secure-context capability") { evaluated.get() }
        assertTrue("Real Hub requires a secure context and WebCrypto importKey", secure.get())
        enterEmailChallenge(email)
    }

    private fun enterEmailChallenge(email: String) {
        waitForWebElement("#rph-sign-in-identifier-input")
        onWebView()
            .withElement(findElement(Locator.ID, "rph-sign-in-identifier-input"))
            .perform(webKeys(email))
        waitForWebElement("[data-testid='rownd-ui-login-continue-button']")
        onWebView()
            .withElement(findElement(Locator.CSS_SELECTOR, "[data-testid='rownd-ui-login-continue-button']"))
            .perform(webClick())
        waitUntil("email challenge to start") {
            Rownd.state.value.auth.challengeId != null &&
                Rownd.state.value.auth.userIdentifier == email
        }
    }

    private fun submitOtp(code: String) {
        waitForWebElement("[data-testid='rownd-ui-passwordless-waiting-use-code']")
        onWebView()
            .withElement(findElement(Locator.CSS_SELECTOR, "[data-testid='rownd-ui-passwordless-waiting-use-code']"))
            .perform(webScrollIntoView())
            .perform(webClick())
        waitForWebElement("#rph-passwordless-code-input")
        onWebView()
            .withElement(findElement(Locator.ID, "rph-passwordless-code-input"))
            .perform(webScrollIntoView())
            .perform(webKeys(code))
            .withElement(findElement(Locator.CSS_SELECTOR, "[data-testid='rownd-ui-passwordless-code-submit']"))
            .perform(webScrollIntoView())
            .perform(webClick())
    }

    private fun waitForSignedInApp() {
        waitUntil("native authentication") {
            Rownd.state.value.auth.isAuthenticated &&
                runBlocking { SuperTokensSessionBridge.doesSessionExist(context) }
        }
        waitForResource("e2e.action.manage-account")
        waitUntil("single settled sign-in event") {
            SandboxObservability.events.value.signInCompletedCount == 1
        }
    }

    private fun assertProtectedRequestSucceeds() {
        val response = OkHttpClient.Builder()
            .addInterceptor(SuperTokensInterceptor())
            .build()
            .newCall(Request.Builder().url("${BuildConfig.API_URL}/test/protected").build())
            .execute()
        response.use {
            assertEquals("native SuperTokens session must authorize API requests", 200, it.code)
            assertTrue(it.body?.string()?.contains("userId") == true)
        }
    }

    private fun assertAccessTokenRejected(accessToken: String) {
        val response = OkHttpClient().newCall(
            Request.Builder()
                .url("${BuildConfig.API_URL}/test/protected")
                .header("Authorization", "Bearer $accessToken")
                .header("rid", "session")
                .header("st-auth-mode", "header")
                .build()
        ).execute()
        response.use {
            assertEquals("Hub sign-out must revoke the server session", 401, it.code)
        }
    }

    private fun getBackendUserData(): JSONObject {
        val response = OkHttpClient.Builder()
            .addInterceptor(SuperTokensInterceptor())
            .build()
            .newCall(
                Request.Builder()
                    .url("${BuildConfig.API_URL}/auth/plugin/rownd/user")
                    .build()
            )
            .execute()
        return response.use {
            val body = it.body?.string().orEmpty()
            check(it.code == 200) { "Backend user request returned ${it.code}: $body" }
            JSONObject(body).getJSONObject("data")
        }
    }

    private fun dispatchActionView(uri: Uri) {
        context.startActivity(Intent(Intent.ACTION_VIEW, uri).apply {
            setPackage(context.packageName)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        })
    }

    private fun dispatchVerificationThroughChrome(callback: Uri) {
        val launcher = Uri.parse("$harnessUrl/test/email-verification-launcher")
            .buildUpon().encodedQuery(callback.encodedQuery).build()
        context.startActivity(Intent(Intent.ACTION_VIEW, launcher).apply {
            setPackage("com.android.chrome")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        })
        waitUntil("Chrome verification launcher", 30_000) {
            val link = device.findObject(By.desc("Open email verification"))
                ?: device.findObject(By.text("Open email verification"))
            if (link != null) {
                link.click()
                true
            } else {
                listOf("Accept & continue", "Use without an account", "No thanks")
                    .firstNotNullOfOrNull { device.findObject(By.text(it)) }?.click()
                false
            }
        }
        waitUntil("Chrome dispatch to app", 15_000) {
            device.findObject(By.text("Open"))?.click()
            device.findObject(By.text("Just once"))?.click()
            device.hasObject(By.pkg(context.packageName))
        }
    }

    private fun hasActiveBottomSheetActivity(): Boolean {
        var hasActiveActivity = false
        instrumentation.runOnMainSync {
            val monitor = ActivityLifecycleMonitorRegistry.getInstance()
            hasActiveActivity = Stage.entries
                .filter { it != Stage.DESTROYED }
                .any { stage ->
                    monitor.getActivitiesInStage(stage).any { it is RowndBottomSheetActivity }
                }
        }
        return hasActiveActivity
    }

    private fun activeHubWebView(): RowndWebView? {
        var webView: RowndWebView? = null
        instrumentation.runOnMainSync {
            val activity = ActivityLifecycleMonitorRegistry.getInstance()
                .getActivitiesInStage(Stage.RESUMED)
                .filterIsInstance<RowndBottomSheetActivity>()
                .singleOrNull()
            if (activity != null) {
                webView = ViewModelProvider(activity)[RowndWebViewModel::class.java].webView().value
            }
        }
        return webView
    }

    private fun toCustomScheme(link: String): Uri {
        val source = Uri.parse(link)
        return Uri.Builder()
            .scheme(BuildConfig.DEEP_LINK_SCHEME)
            .authority("account")
            .appendPath("login")
            .encodedQuery(source.encodedQuery)
            .encodedFragment(source.encodedFragment)
            .build()
    }

    private fun uniqueEmail(prefix: String) = "$prefix-${System.nanoTime()}@example.com"

    private fun waitForCapture(email: String, passwordlessEmailCount: Int? = null): JSONObject {
        lateinit var capture: JSONObject
        waitUntil("passwordless capture for $email") {
            runCatching {
                if (passwordlessEmailCount != null &&
                    harnessCounters().getInt("passwordlessEmail") < passwordlessEmailCount
                ) return@runCatching false
                capture = getHarness("/captures/latest?email=${Uri.encode(email)}")
                true
            }.getOrDefault(false)
        }
        return capture
    }

    private fun harnessCounters() = getHarness("/counters")

    private fun waitForCompletedConsumes(count: Int): JSONObject {
        lateinit var result: JSONObject
        waitUntil("$count completed passwordless consumes") {
            result = getHarness("/test/passwordless/consumes")
            result.getInt("count") >= count && result.getJSONArray("statuses").length() >= count
        }
        return result
    }

    private fun assertCompletedConsumesRemain(expectedCount: Int, settleMs: Long = 1_000) {
        waitForCompletedConsumes(expectedCount)
        val deadline = System.currentTimeMillis() + settleMs
        do {
            val result = getHarness("/test/passwordless/consumes")
            assertEquals("passwordless consume count must remain stable", expectedCount, result.getInt("count"))
            val statuses = result.getJSONArray("statuses")
            assertEquals(expectedCount, statuses.length())
            for (index in 0 until statuses.length()) {
                assertEquals("passwordless consume must succeed", 200, statuses.getInt(index))
            }
            SystemClock.sleep(100)
        } while (System.currentTimeMillis() < deadline)
    }

    private fun sessionHandle(accessToken: String?): String? {
        if (accessToken == null) return null
        val payload = accessToken.split('.').getOrNull(1) ?: return null
        val decoded = android.util.Base64.decode(payload, android.util.Base64.URL_SAFE)
        return JSONObject(String(decoded)).optString("sessionHandle").ifEmpty { null }
    }

    private fun getHarness(path: String): JSONObject {
        val connection = URL("$harnessUrl$path").openConnection() as HttpURLConnection
        connection.connectTimeout = 2_000
        connection.readTimeout = 2_000
        val status = connection.responseCode
        val body = (if (status in 200..299) connection.inputStream else connection.errorStream)
            .bufferedReader().use { it.readText() }
        check(status in 200..299) { "Harness GET $path returned $status: $body" }
        return JSONObject(body)
    }

    private fun postHarness(path: String, body: String): JSONObject {
        val connection = URL("$harnessUrl$path").openConnection() as HttpURLConnection
        connection.requestMethod = "POST"
        connection.doOutput = true
        connection.setRequestProperty("Content-Type", "application/json")
        connection.connectTimeout = 2_000
        connection.readTimeout = 2_000
        connection.outputStream.bufferedWriter().use { it.write(body) }
        val status = connection.responseCode
        val responseBody = (if (status in 200..299) connection.inputStream else connection.errorStream)
            .bufferedReader().use { it.readText() }
        check(status in 200..299) { "Harness POST $path returned $status: $responseBody" }
        return JSONObject(responseBody)
    }

    private fun waitForText(text: String, timeoutMs: Long = 15_000) {
        waitUntil("text '$text'", timeoutMs) { device.findObject(By.text(text)) != null }
    }

    private fun captureResumedEmailState(phase: EmailResumePhase) {
        captureEmailResumeDiagnostics(instrumentation, phase) {
            val backend = JSONObject()
            try {
                val counters = harnessCounters()
                for (name in listOf("passwordlessConsume", "passwordlessEmail", "verificationEmail")) {
                    backend.put(name, counters.getInt(name))
                }
                val updates = getHarness("/test/email-updates").getJSONArray("updates")
                backend.put("updateStatuses", JSONArray((0 until updates.length()).map {
                    updates.getJSONObject(it).getInt("statusCode")
                }))
            } catch (failure: Exception) {
                backend.put("diagnosticError", failure.javaClass.simpleName)
            }
            backend
        }
    }

    private fun openAccountEmail(expectedValue: String? = null) {
        clickResource("e2e.action.manage-account")
        // Verification fields are on Account information, the initial mobile profile tab.
        waitForWebElement("[data-testid='rownd-ui-profile-field-email']", expectedValue = expectedValue)
    }

    private fun hubElement(selector: String, text: String? = null, expectedValue: String? = null): String {
        val textMatch = text?.let { " && element.textContent.trim() === ${JSONObject.quote(it)}" }.orEmpty()
        val valueMatch = expectedValue?.let { " && element.value === ${JSONObject.quote(it)}" }.orEmpty()
        return """
            Array.from(document.querySelectorAll(${JSONObject.quote(selector)})).find(element =>
                !element.disabled && element.getClientRects().length > 0 &&
                getComputedStyle(element).visibility === 'visible'$textMatch$valueMatch)
        """.trimIndent()
    }

    private fun clickHubButton(
        selector: String,
        text: String? = null,
        timeoutMs: Long = 15_000,
        transition: ((RowndWebView) -> Boolean)? = null,
    ) {
        actOnWebElement(selector, "element.click();", text, timeoutMs, transition)
    }

    private fun actOnWebElement(
        selector: String,
        action: String,
        text: String? = null,
        timeoutMs: Long = 15_000,
        transition: ((RowndWebView) -> Boolean)? = null,
    ) {
        val script = """
            (() => {
                const element = ${hubElement(selector, text)};
                if (!element) return false;
                $action
                return true;
            })()
        """.trimIndent()
        val description = "act on Hub element '$selector'${text?.let { " with text '$it'" }.orEmpty()}"
        probeHubElement(description, script, timeoutMs, isAction = true, transition = transition)
    }

    private fun waitForWebElement(
        selector: String,
        timeoutMs: Long = 15_000,
        text: String? = null,
        expectedValue: String? = null,
    ) {
        val script = "Boolean(${hubElement(selector, text, expectedValue)})"
        val description = buildString {
            append("Hub element '$selector'")
            if (text != null) append(" with text '$text'")
            if (expectedValue != null) append(" with value '$expectedValue'")
        }
        probeHubElement(description, script, timeoutMs)
    }

    private fun probeHubElement(
        description: String,
        script: String,
        timeoutMs: Long,
        isAction: Boolean = false,
        transition: ((RowndWebView) -> Boolean)? = null,
    ) {
        data class Probe(val view: RowndWebView, @Volatile var result: String? = null)
        var probe: Probe? = null
        waitUntil(description, timeoutMs) {
            val webView = activeHubWebView()
            val current = probe
            val result = current?.result
            if (transition != null && current != null && result != "false") {
                // A click that retires its WebView may lose its JS callback; require the intended effect.
                return@waitUntil (result == "true" || (result == null && current.view !== webView)) &&
                    transition(current.view)
            }
            if (result == "true" && (isAction || current?.view === webView)) return@waitUntil true
            if (webView != null && (current?.view !== webView || result != null)) {
                val next = Probe(webView)
                probe = next
                instrumentation.runOnMainSync {
                    webView.evaluateJavascript(script) { result ->
                        next.result = result
                    }
                }
            }
            false
        }
    }

    private fun clickResource(resourceName: String, timeoutMs: Long = 15_000) {
        device.findObject(By.res(resourceName))?.let {
            it.click()
            return
        }

        waitForResource(resourceName, timeoutMs)
        composeRule
            .onNodeWithTag(resourceName, useUnmergedTree = true)
            .performClick()
    }

    private fun waitForResource(resourceName: String, timeoutMs: Long = 15_000) {
        val targetSelector = By.res(resourceName)
        waitUntil("resource '$resourceName'", timeoutMs) {
            if (device.findObject(targetSelector) != null) return@waitUntil true

            // The Hub-to-app transition can temporarily leave no Compose roots.
            val nodes = composeRule
                .onAllNodesWithTag(resourceName, useUnmergedTree = true)
                .fetchSemanticsNodes(atLeastOneRootRequired = false)
            if (nodes.isNotEmpty()) {
                composeRule
                    .onNodeWithTag(resourceName, useUnmergedTree = true)
                    .performScrollTo()
            }
            nodes.isNotEmpty()
        }
    }

    private fun waitUntil(description: String, timeoutMs: Long = 15_000, condition: () -> Boolean) {
        // UIAutomator and idle/sleep loops do not advance the Compose clock driving the Hub sheet.
        composeRule.waitUntil(
            conditionDescription = description,
            timeoutMillis = timeoutMs,
            condition = condition,
        )
    }
}
