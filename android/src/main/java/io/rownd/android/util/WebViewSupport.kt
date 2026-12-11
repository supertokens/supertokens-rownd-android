package io.rownd.android.util

import android.util.Log
import android.webkit.CookieManager

private const val TAG = "Rownd.WebView"

internal object WebViewSupport {
    /**
     * Loading the system WebView provider fails when it is missing, disabled or mid-update.
     * CookieManager triggers that load without creating a view, so it is a cheap probe.
     */
    fun isAvailable(): Boolean = runGuarded("load WebView provider") { CookieManager.getInstance() } != null

    /**
     * WebViewFactory surfaces provider failures as AndroidRuntimeException on most builds, but
     * some OEM builds throw Errors (e.g. UnsatisfiedLinkError), so Throwable is caught here.
     */
    fun <T> runGuarded(action: String, block: () -> T): T? = try {
        block()
    } catch (error: Throwable) {
        Log.w(TAG, "Failed to $action; system WebView is unavailable", error)
        null
    }
}
