package io.rownd.android

import android.app.Instrumentation
import android.app.Application
import android.graphics.Bitmap
import android.net.Uri
import android.os.SystemClock
import android.view.ViewGroup
import android.webkit.JavascriptInterface
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.webkit.WebResourceErrorCompat
import io.rownd.android.util.NewIntentTestActivity
import io.rownd.android.views.HubPageSelector
import io.rownd.android.views.RowndWebView
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

@RunWith(AndroidJUnit4::class)
class RowndWebViewInstrumentedTest {
    private lateinit var instrumentation: Instrumentation
    private lateinit var webView: RowndWebView
    private lateinit var javascriptProbe: JavascriptProbe
    private lateinit var originalBaseUrl: String
    private val completedLoads = Semaphore(0)

    @Before
    fun setUp() {
        instrumentation = InstrumentationRegistry.getInstrumentation()
        originalBaseUrl = Rownd.config.baseUrl
        Rownd.config.baseUrl = HUB_ORIGIN
        Rownd.store = Rownd.stateRepo.getStore()
        javascriptProbe = JavascriptProbe()

        instrumentation.runOnMainSync {
            webView = RowndWebView(instrumentation.targetContext, null).apply {
                addJavascriptInterface(javascriptProbe, JAVASCRIPT_PROBE_NAME)
                setIsLoading = { isLoading ->
                    if (!isLoading) {
                        completedLoads.release()
                    }
                }
            }
        }
    }

    @After
    fun tearDown() {
        Rownd.config.baseUrl = originalBaseUrl
        if (::webView.isInitialized) {
            instrumentation.runOnMainSync {
                (webView.parent as? ViewGroup)?.removeView(webView)
                webView.destroy()
            }
        }
    }

    @Test
    fun opaqueUrlDoesNotMatchOrClearPendingTargetPageRequest() {
        instrumentation.runOnMainSync {
            webView.prepareTargetPageRequest(
                HubPageSelector.SignIn,
                null,
                requestUrl(requestId = 1, config = "pending"),
            )
        }

        assertNull(webView.pendingTargetPageRequest("about:blank"))
        assertTrue(webView.hasPendingTargetPageRequest())
    }

    @Test
    fun appleCallbackDoesNotRequestSignInAgain() {
        prepareAndLoadTarget(
            marker = "apple",
            targetUrl = requestUrl(requestId = 1, config = "initial"),
        )

        loadDocument("$HUB_ORIGIN/mobile_app?code=authorization-code&state=opaque-state")
        awaitCompletedLoad("The Apple callback document did not finish loading")
        awaitJavascriptQueue()

        assertEquals(
            "Apple callback completion must not restart sign-in",
            listOf("apple"),
            javascriptProbe.targetMarkers,
        )
    }

    @Test
    fun explicitRearmAfterPriorRequestInvokesTargetExactlyOnce() {
        prepareAndLoadTarget(
            marker = "initial",
            targetUrl = requestUrl(requestId = 1, config = "initial"),
        )
        assertEquals(listOf("initial"), javascriptProbe.targetMarkers)

        prepareAndLoadTarget(
            marker = "retry",
            targetUrl = requestUrl(requestId = 2, config = "retry"),
        )

        assertEquals(
            "An explicitly re-armed request must invoke only its own target once",
            listOf("initial", "retry"),
            javascriptProbe.targetMarkers,
        )
        assertEquals(2, javascriptProbe.targetInvocationCount.get())
    }

    @Test
    fun detachingAndReattachingSameWebViewPreservesStateWithoutReplayingTarget() {
        ActivityScenario.launch(NewIntentTestActivity::class.java).use { scenario ->
            val container = AtomicReference<FrameLayout>()
            scenario.onActivity { activity ->
                container.set(FrameLayout(activity).also { root ->
                    activity.setContentView(root)
                    root.addView(webView)
                })
            }

            prepareAndLoadTarget(
                marker = "attached",
                targetUrl = requestUrl(requestId = 1, config = "attached"),
            )
            assertEquals(
                "\"state-before-detach\"",
                evaluateJavascript("window.testState = 'state-before-detach'; window.testState"),
            )

            scenario.onActivity {
                container.get().removeView(webView)
                container.get().addView(webView)
            }
            instrumentation.waitForIdleSync()
            awaitJavascriptQueue()

            assertEquals(
                "Reattaching the same WebView must preserve its JavaScript page state",
                "\"state-before-detach\"",
                evaluateJavascript("window.testState"),
            )
            assertEquals(
                "Reattaching the same WebView must not replay its target",
                listOf("attached"),
                javascriptProbe.targetMarkers,
            )
        }
    }

    @Test
    fun customHubCanonicalRedirectPreservingSdkRequestIdInvokesTargetExactlyOnce() {
        val requestedUrl = requestUrl(requestId = 1, config = "custom")
        val canonicalUrl = "$HUB_ORIGIN/mobile_app/?rph_sdk_request_id=1&config=custom"

        prepareAndLoadTarget(
            marker = "redirected",
            targetUrl = requestedUrl,
            loadedUrl = canonicalUrl,
        )

        assertEquals(
            "A canonical redirect preserving the SDK request ID must invoke the target once",
            listOf("redirected"),
            javascriptProbe.targetMarkers,
        )
        assertEquals(1, javascriptProbe.targetInvocationCount.get())
    }

    @Test
    fun hubLoadedBeforePageFinishedInvokesTargetExactlyOnce() {
        val targetUrl = requestUrl(requestId = 1, config = "early-hub-loaded")
        instrumentation.runOnMainSync {
            // Inline fixture JS can beat onPageStarted on fast providers. Control the readiness
            // order here; loadDocument tests independently exercise the real message bridge.
            webView.webViewClient = object : WebViewClient() {
                override fun onRenderProcessGone(webView: WebView, detail: RenderProcessGoneDetail) =
                    (webView as RowndWebView).rowndWebViewClient.onRenderProcessGone(webView, detail)

                override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                    webView.rowndWebViewClient.onPageStarted(view, url, favicon)
                }

                override fun onPageFinished(view: WebView, url: String) {
                    webView.rowndWebViewClient.onHubLoaded()
                    assertEquals("Hub readiness alone must not invoke the target", 0, javascriptProbe.targetInvocationCount.get())
                    webView.rowndWebViewClient.onPageFinished(view, url)
                }
            }
            webView.prepareTargetPageRequest(
                HubPageSelector.SignIn,
                """{"marker":"early-hub-loaded"}""",
                targetUrl,
            )
            webView.loadDataWithBaseURL(
                targetUrl,
                HUB_DOCUMENT,
                "text/html",
                "UTF-8",
                null,
            )
        }

        javascriptProbe.awaitDocumentLoad("The early Hub document did not load")
        javascriptProbe.awaitPageFinished("The early Hub document did not finish loading")
        javascriptProbe.awaitTargetInvocation("The target was not invoked after both Hub readiness signals")
        awaitCompletedLoad("The early Hub target request did not finish loading")
        awaitJavascriptQueue()

        assertEquals(listOf("early-hub-loaded"), javascriptProbe.targetMarkers)
        assertEquals(1, javascriptProbe.targetInvocationCount.get())
    }

    @Test
    fun authenticatedTargetWaitsForHubAuthentication() {
        val targetUrl = requestUrl(requestId = 1, config = "authenticated-target")
        instrumentation.runOnMainSync {
            webView.prepareTargetPageRequest(
                HubPageSelector.ManageAccount,
                null,
                targetUrl,
                accessToken = "fixture-access-token",
            )
        }

        loadDocument(targetUrl)
        awaitJavascriptQueue()
        assertEquals("Manage Account must wait for Hub authentication", 0, javascriptProbe.targetInvocationCount.get())

        instrumentation.runOnMainSync {
            webView.rowndWebViewClient.onHubAuthentication()
        }
        javascriptProbe.awaitTargetInvocation("Manage Account was not invoked after Hub authentication")
        awaitCompletedLoad("The authenticated target request did not finish loading")
        awaitJavascriptQueue()

        assertEquals(listOf("manage-account"), javascriptProbe.targetMarkers)
        assertEquals(1, javascriptProbe.targetInvocationCount.get())
    }

    @Test
    fun authenticatedTargetFallsBackOnceWhenAuthenticationReadinessTimesOut() {
        val targetUrl = requestUrl(requestId = 1, config = "authentication-timeout")
        instrumentation.runOnMainSync {
            webView.rowndWebViewClient.authenticatedTargetReadyTimeoutMilliseconds = 50
            webView.prepareTargetPageRequest(
                HubPageSelector.ManageAccount,
                null,
                targetUrl,
                accessToken = "fixture-access-token",
            )
        }

        loadDocument(targetUrl)
        javascriptProbe.awaitTargetInvocation("Manage Account was not invoked after authentication readiness timed out")
        awaitCompletedLoad("The timed-out authenticated target did not finish loading")

        instrumentation.runOnMainSync {
            webView.rowndWebViewClient.onHubAuthentication()
        }
        awaitJavascriptQueue()

        assertEquals(listOf("manage-account"), javascriptProbe.targetMarkers)
        assertEquals("Late authentication must not replay the target", 1, javascriptProbe.targetInvocationCount.get())
    }

    @Test
    fun readinessFromPreviousNavigationDoesNotReadyCurrentNavigation() {
        val firstUrl = requestUrl(requestId = 1, config = "first-navigation")
        instrumentation.runOnMainSync {
            webView.prepareTargetPageRequest(
                HubPageSelector.SignIn,
                """{"marker":"first-navigation"}""",
                firstUrl,
            )
        }
        loadDocument(firstUrl, signalHubLoaded = false)
        val firstPageLoadId = webView.rowndWebViewClient.currentPageLoadId()

        val secondUrl = requestUrl(requestId = 2, config = "second-navigation")
        instrumentation.runOnMainSync {
            webView.prepareTargetPageRequest(
                HubPageSelector.SignIn,
                """{"marker":"second-navigation"}""",
                secondUrl,
            )
        }
        loadDocument(secondUrl, signalHubLoaded = false)

        instrumentation.runOnMainSync {
            webView.rowndWebViewClient.onHubLoaded(firstPageLoadId)
        }
        awaitJavascriptQueue()
        assertEquals("Stale readiness must not invoke the current target", 0, javascriptProbe.targetInvocationCount.get())

        instrumentation.runOnMainSync {
            webView.rowndWebViewClient.onHubLoaded()
        }
        javascriptProbe.awaitTargetInvocation("Current navigation readiness did not invoke its target")

        assertEquals(listOf("second-navigation"), javascriptProbe.targetMarkers)
        assertEquals(1, javascriptProbe.targetInvocationCount.get())
    }

    @Test
    fun missingHubReadinessShowsRetryableErrorInsteadOfSpinning() {
        val targetUrl = requestUrl(requestId = 1, config = "missing-readiness")
        instrumentation.runOnMainSync {
            webView.rowndWebViewClient.loadTimeoutMilliseconds = 1500
            webView.prepareTargetPageRequest(HubPageSelector.SignIn, null, targetUrl)
        }
        loadDocument(targetUrl, signalHubLoaded = false)
        val failedPageLoadId = webView.rowndWebViewClient.currentPageLoadId()

        awaitCompletedLoad("Missing hub_loaded must stop the native loader")
        awaitErrorPage()
        assertErrorCode("HUB_INIT_TIMEOUT")
        assertEquals("\"Try again\"", evaluateJavascript("document.querySelector('button').textContent"))
        assertEquals("\"object\"", evaluateJavascript("typeof window.rowndAndroidSDKRetry"))

        instrumentation.runOnMainSync {
            webView.rowndWebViewClient.onHubLoaded(failedPageLoadId)
        }
        assertEquals(0, javascriptProbe.targetInvocationCount.get())
        assertEquals("\"Unable to load this page\"", evaluateJavascript("document.querySelector('h1').textContent"))

        completedLoads.drainPermits()
        prepareAndLoadTarget("retry", requestUrl(requestId = 2, config = "recovered"))
        assertEquals(listOf("retry"), javascriptProbe.targetMarkers)
        assertTrue(
            "Successful retry must cancel its loading deadline",
            !completedLoads.tryAcquire(2, TimeUnit.SECONDS),
        )
    }

    @Test
    fun redirectWithoutRequestIdShowsErrorEvenWhenHubIsReady() {
        instrumentation.runOnMainSync {
            webView.rowndWebViewClient.loadTimeoutMilliseconds = 1500
            webView.prepareTargetPageRequest(
                HubPageSelector.SignIn, null, requestUrl(requestId = 1, config = "redirect"),
            )
        }
        loadDocument("$HUB_ORIGIN/mobile_app?config=redirect")

        awaitCompletedLoad("A lost request ID must not leave the loader active")
        awaitErrorPage()
        assertErrorCode("HUB_REQUEST_MISMATCH")
        assertEquals(0, javascriptProbe.targetInvocationCount.get())
    }

    @Test
    fun mainFrameHttpFailureShowsErrorButSubresourceFailureDoesNot() {
        val targetUrl = requestUrl(requestId = 1, config = "http-error")
        instrumentation.runOnMainSync {
            webView.prepareTargetPageRequest(HubPageSelector.SignIn, null, targetUrl)
        }
        loadDocument(targetUrl, signalHubLoaded = false)
        val response = WebResourceResponse("text/html", "UTF-8", 503, "Service Unavailable", emptyMap(), null)
        instrumentation.runOnMainSync {
            webView.rowndWebViewClient.onReceivedHttpError(webView, resourceRequest(false), response)
        }
        assertEquals("null", evaluateJavascript("document.querySelector('h1')"))

        instrumentation.runOnMainSync {
            webView.rowndWebViewClient.onReceivedHttpError(webView, resourceRequest(true), response)
        }
        awaitCompletedLoad("HTTP failure must stop the native loader")
        awaitErrorPage()
        assertErrorCode("HUB_HTTP_ERROR (503)")
    }

    @Test
    fun mainFrameNetworkFailureDoesNotDependOnErrorDescription() {
        val targetUrl = requestUrl(requestId = 1, config = "network-error")
        instrumentation.runOnMainSync {
            webView.prepareTargetPageRequest(HubPageSelector.SignIn, null, targetUrl)
        }
        loadDocument(targetUrl, signalHubLoaded = false)
        instrumentation.runOnMainSync {
            webView.rowndWebViewClient.onReceivedError(webView, resourceRequest(true), object : WebResourceErrorCompat() {
                override fun getErrorCode() = -2
                override fun getDescription(): CharSequence = "Host lookup failed"
            })
        }
        awaitCompletedLoad("Network failure must stop the native loader")
        awaitErrorPage()
        assertErrorCode("HUB_NETWORK_ERROR")
    }

    private fun resourceRequest(mainFrame: Boolean) = object : WebResourceRequest {
        override fun getUrl(): Uri = Uri.parse(HUB_ORIGIN)
        override fun isForMainFrame() = mainFrame
        override fun isRedirect() = false
        override fun hasGesture() = false
        override fun getMethod() = "GET"
        override fun getRequestHeaders(): Map<String, String> = emptyMap()
    }

    @Test
    fun javascriptFailureOpeningSignInShowsError() {
        val targetUrl = requestUrl(requestId = 1, config = "broken-sign-in")
        instrumentation.runOnMainSync {
            webView.prepareTargetPageRequest(HubPageSelector.SignIn, null, targetUrl)
        }
        loadDocument(targetUrl, signalHubLoaded = false)
        evaluateJavascript("window.rownd.requestSignIn = function() { throw new Error('Unable to initialize'); }")
        evaluateJavascript("window.rowndAndroidSDK.postMessage(JSON.stringify({type: 'hub_loaded'}))")

        awaitCompletedLoad("A JavaScript initialization failure must stop the native loader")
        awaitErrorPage()
        assertErrorCode("HUB_SCRIPT_ERROR")
    }

    @Test
    fun deadlineAlsoCoversPreparationBeforeNavigationStarts() {
        instrumentation.runOnMainSync {
            webView.rowndWebViewClient.loadTimeoutMilliseconds = 100
            webView.prepareTargetPageRequest(
                HubPageSelector.SignIn, null, requestUrl(requestId = 1, config = "never-navigates"),
            )
        }
        awaitCompletedLoad("A page that never starts navigating must stop the native loader")
        awaitErrorPage()
        assertErrorCode("HUB_LOAD_TIMEOUT")
    }

    @Test
    fun retryButtonStartsFreshLoadAndCanFailAgainWithoutSpinning() {
        Rownd._registerActivityLifecycle(instrumentation.targetContext.applicationContext as Application)
        instrumentation.runOnMainSync {
            webView.rowndClient = Rownd
            webView.rowndWebViewClient.loadTimeoutMilliseconds = 1500
            webView.prepareTargetPageRequest(
                HubPageSelector.SignIn, """{"intent":"sign_in"}""", requestUrl(requestId = 1, config = "retry-button"),
            )
        }
        awaitCompletedLoad("Initial load must time out")
        awaitErrorPage()
        completedLoads.drainPermits()

        evaluateJavascript("document.querySelector('button').click()")
        awaitCompletedLoad("Retry against the unavailable Hub must stop loading again")
        awaitErrorPage()
        instrumentation.runOnMainSync {
            assertEquals(HubPageSelector.SignIn, webView.targetPage)
            assertEquals("""{"intent":"sign_in"}""", webView.jsFunctionArgsAsJson)
        }
    }

    private fun awaitErrorPage() {
        val deadline = SystemClock.elapsedRealtime() + TimeUnit.SECONDS.toMillis(WEBVIEW_TIMEOUT_SECONDS)
        val rendered = CountDownLatch(1)
        while (SystemClock.elapsedRealtime() < deadline) {
            // Retry if WebView drops a JavaScript callback while replacing the Hub document.
            instrumentation.runOnMainSync {
                webView.evaluateJavascript("document.querySelector('h1')?.textContent") {
                    if (it == "\"Unable to load this page\"") rendered.countDown()
                }
            }
            if (rendered.await(50, TimeUnit.MILLISECONDS)) return
        }
        throw AssertionError("The local load-error page was not rendered")
    }

    private fun assertErrorCode(code: String) {
        assertEquals("\"$code\"", evaluateJavascript("document.querySelector('.error-code code').textContent"))
    }

    private fun prepareAndLoadTarget(
        marker: String,
        targetUrl: String,
        loadedUrl: String = targetUrl,
    ) {
        instrumentation.runOnMainSync {
            webView.prepareTargetPageRequest(
                HubPageSelector.SignIn,
                """{"marker":"$marker"}""",
                targetUrl,
            )
        }
        loadDocument(loadedUrl)
        javascriptProbe.awaitTargetInvocation(
            "The target for '$marker' was not invoked after loading $loadedUrl",
        )
        awaitCompletedLoad("The target request for '$marker' did not finish loading")
        awaitJavascriptQueue()
    }

    private fun loadDocument(url: String, signalHubLoaded: Boolean = true) {
        instrumentation.runOnMainSync {
            webView.loadDataWithBaseURL(
                url,
                HUB_DOCUMENT,
                "text/html",
                "UTF-8",
                null,
            )
        }
        javascriptProbe.awaitDocumentLoad("The Hub document did not load for $url")
        javascriptProbe.awaitPageFinished("The Hub document did not finish loading for $url")
        if (signalHubLoaded) {
            evaluateJavascript(
                """window.rowndAndroidSDK.postMessage(JSON.stringify({type: "hub_loaded"}))""",
            )
        }
    }

    private fun requestUrl(requestId: Int, config: String): String =
        "$HUB_ORIGIN/mobile_app?config=$config&rph_sdk_request_id=$requestId"

    private fun awaitCompletedLoad(message: String) {
        assertTrue(
            message,
            completedLoads.tryAcquire(WEBVIEW_TIMEOUT_SECONDS, TimeUnit.SECONDS),
        )
    }

    private fun awaitJavascriptQueue() {
        evaluateJavascript("true")
    }

    private fun evaluateJavascript(script: String): String {
        val result = AtomicReference<String>()
        val javascriptQueueDrained = CountDownLatch(1)
        instrumentation.runOnMainSync {
            webView.evaluateJavascript(script) {
                result.set(it)
                javascriptQueueDrained.countDown()
            }
        }
        assertTrue(
            "The WebView JavaScript queue did not drain",
            javascriptQueueDrained.await(WEBVIEW_TIMEOUT_SECONDS, TimeUnit.SECONDS),
        )
        return result.get()
    }

    private class JavascriptProbe {
        val targetInvocationCount = AtomicInteger()
        val targetMarkers = CopyOnWriteArrayList<String>()
        private val documentLoads = Semaphore(0)
        private val finishedPageLoads = Semaphore(0)
        private val targetInvocations = Semaphore(0)

        @JavascriptInterface
        fun documentLoaded() {
            documentLoads.release()
        }

        @JavascriptInterface
        fun recordTarget(marker: String) {
            targetMarkers.add(marker)
            targetInvocationCount.incrementAndGet()
            targetInvocations.release()
        }

        @JavascriptInterface
        fun pageFinished() {
            finishedPageLoads.release()
        }

        fun awaitDocumentLoad(message: String) {
            assertTrue(
                message,
                documentLoads.tryAcquire(WEBVIEW_TIMEOUT_SECONDS, TimeUnit.SECONDS),
            )
        }

        fun awaitPageFinished(message: String) {
            assertTrue(
                message,
                finishedPageLoads.tryAcquire(WEBVIEW_TIMEOUT_SECONDS, TimeUnit.SECONDS),
            )
        }

        fun awaitTargetInvocation(message: String) {
            assertTrue(
                message,
                targetInvocations.tryAcquire(WEBVIEW_TIMEOUT_SECONDS, TimeUnit.SECONDS),
            )
        }
    }

    private companion object {
        const val HUB_ORIGIN = "https://rownd-hub.test"
        const val JAVASCRIPT_PROBE_NAME = "testJavascriptProbe"
        const val WEBVIEW_TIMEOUT_SECONDS = 5L
        val HUB_DOCUMENT = """
            <!doctype html>
            <html>
              <body>
                <script>
                  window.rownd = {
                    setSessionStorage: function() {
                      $JAVASCRIPT_PROBE_NAME.pageFinished();
                    },
                    requestSignIn: function(options) {
                      $JAVASCRIPT_PROBE_NAME.recordTarget(options && options.marker);
                    },
                    user: {
                      manageAccount: function() {
                        $JAVASCRIPT_PROBE_NAME.recordTarget("manage-account");
                      }
                    }
                  };
                  $JAVASCRIPT_PROBE_NAME.documentLoaded();
                </script>
              </body>
            </html>
        """.trimIndent()
    }
}
