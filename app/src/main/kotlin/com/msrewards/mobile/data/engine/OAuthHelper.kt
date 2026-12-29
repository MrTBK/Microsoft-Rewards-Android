package com.msrewards.mobile.data.engine

import android.net.Uri
import com.msrewards.mobile.data.engine.RewardsParsers.asObj
import com.msrewards.mobile.data.engine.RewardsParsers.strOrEmpty
import com.msrewards.mobile.data.network.RewardsHttpClient
import kotlinx.serialization.json.Json
import java.security.SecureRandom

data class OAuthTokens(
    val accessToken: String,
    val refreshToken: String
)

object OAuthHelper {

    const val CLIENT_ID = "0000000040170455"
    const val REDIRECT_URI = "https://login.live.com/oauth20_desktop.srf"
    const val AUTHORIZE_URL = "https://login.live.com/oauth20_authorize.srf"
    const val TOKEN_URL = "https://login.microsoftonline.com/consumers/oauth2/v2.0/token"
    const val SCOPE = "service::prod.rewardsplatform.microsoft.com::MBI_SSL"

    const val BING_SIGN_IN_URL =
        "https://www.bing.com/fd/auth/signin?action=interactive&provider=windows_live_id&return_url=https%3A%2F%2Fwww.bing.com%2F"

    private val json = Json { ignoreUnknownKeys = true }
    private val random = SecureRandom()

    fun buildAuthorizeUrl(loginHint: String = ""): String {
        val stateBytes = ByteArray(16).also { random.nextBytes(it) }
        val state = stateBytes.joinToString("") { "%02x".format(it) }
        return Uri.parse(AUTHORIZE_URL).buildUpon()
            .appendQueryParameter("response_type", "code")
            .appendQueryParameter("client_id", CLIENT_ID)
            .appendQueryParameter("redirect_uri", REDIRECT_URI)
            .appendQueryParameter("scope", SCOPE)
            .appendQueryParameter("state", state)
            .appendQueryParameter("access_type", "offline_access")
            .apply {
                if (loginHint.isNotBlank()) appendQueryParameter("login_hint", loginHint)
            }
            .build()
            .toString()
    }

    fun extractCodeFromRedirect(rawUrl: String): String? {
        val uri = runCatching { Uri.parse(rawUrl) }.getOrNull() ?: return null
        if (!uri.path.equals("/oauth20_desktop.srf", ignoreCase = true)) return null
        return uri.getQueryParameter("code")?.takeIf { it.isNotBlank() }
    }

    suspend fun exchangeCode(http: RewardsHttpClient, code: String): OAuthTokens? {
        val fields = mapOf(
            "grant_type" to "authorization_code",
            "client_id" to CLIENT_ID,
            "code" to code,
            "redirect_uri" to REDIRECT_URI,
            "scope" to SCOPE
        )
        return requestTokens(http, fields)
    }

    suspend fun refreshAccessToken(http: RewardsHttpClient, refreshToken: String): OAuthTokens? {
        if (refreshToken.isBlank()) return null
        val fields = mapOf(
            "grant_type" to "refresh_token",
            "client_id" to CLIENT_ID,
            "refresh_token" to refreshToken,
            "scope" to SCOPE
        )
        return requestTokens(http, fields)
    }

    private suspend fun requestTokens(http: RewardsHttpClient, fields: Map<String, String>): OAuthTokens? {
        return runCatching {
            val res = http.postForm(TOKEN_URL, fields)
            if (!res.isSuccessful) return null
            val obj = json.parseToJsonElement(res.body).asObj() ?: return null
            val accessToken = obj.strOrEmpty("access_token")
            val refreshToken = obj.strOrEmpty("refresh_token")
            if (accessToken.isBlank()) null else OAuthTokens(accessToken, refreshToken)
        }.getOrNull()
    }
}
