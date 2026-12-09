package io.rownd.android.util

internal class SignInUpRefusedException(val status: String, val reason: String?) :
    RowndException("signinup returned $status${reason?.let { " ($it)" } ?: ""}")

internal fun thirdPartySignInErrorKind(reason: String?): String? = when {
    reason == "SIGN_IN_METHOD_DISCONNECTED" -> "disconnected-method"
    reason?.startsWith("DISCONNECT_") == true -> "account-review"
    else -> null
}

internal fun shouldLinkThirdPartyToSession(
    purpose: String?,
    emailChangeSignIn: Boolean,
    authLevel: AuthLevel?,
    hasSession: Boolean,
): Boolean = !emailChangeSignIn && (
    purpose == "connect_account" ||
        (hasSession && (authLevel == AuthLevel.Guest || authLevel == AuthLevel.Instant))
)
