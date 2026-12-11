package io.rownd.android.models.network

import io.rownd.android.RowndSignInUserType
import io.rownd.android.models.domain.AuthState
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject

@Serializable
data class Auth(
    @SerialName("access_token")
    val accessToken: String,
    @SerialName("refresh_token")
    val refreshToken: String,
    @SerialName("is_verified_user")
    val isVerifiedUser: Boolean = false
) {
    fun asDomainModel(): AuthState {
        return AuthState(
            accessToken = accessToken,
            refreshToken = refreshToken,
            isVerifiedUser = isVerifiedUser
        )
    }
}

@Serializable
data class SignInUpResponse(
    val status: String,
    val rownd: RowndSignInUpMeta? = null,
    val reason: String? = null,
    val createdNewRecipeUser: Boolean? = null,
    val user: JsonObject? = null,
) {
    internal val userType: RowndSignInUserType
        get() = rownd?.userType ?: if (createdNewRecipeUser == true) {
            RowndSignInUserType.NewUser
        } else {
            RowndSignInUserType.ExistingUser
        }
}

@Serializable
data class RowndSignInUpMeta(
    @SerialName("user_type") val userType: RowndSignInUserType? = null,
    @SerialName("app_variant_user_type") val appVariantUserType: RowndSignInUserType? = null,
    @SerialName("app_id") val appId: String? = null,
    @SerialName("app_user_id") val appUserId: String? = null,
)

@Serializable
data class SignOutRequestBody internal constructor(
    @SerialName("sign_out_all")
    val signOutAll: Boolean
)

@Serializable
data class SignOutResponse internal constructor(
    @SerialName("sign_out_all")
    val signOutAll: Boolean
)
