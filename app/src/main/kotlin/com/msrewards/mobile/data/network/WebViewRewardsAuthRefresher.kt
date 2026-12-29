package com.msrewards.mobile.data.network

import android.annotation.SuppressLint
import android.content.Context
import android.webkit.CookieManager
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import com.msrewards.mobile.data.engine.RewardsParsers
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

data class RefreshedRewardsAuth(
    val bingCookies: String,
    val rewardsCookies: String,
    val liveCookies: String,
    val html: String,
    val finalUrl: String
)

interface RewardsAuthRefresher {
    suspend fun refreshRewardsSession(
        targetUrl: String,
        bingCookies: String,
        rewardsCookies: String,
        liveCookies: String,
        userAgent: String,
        expectedEmail: String
    ): RefreshedRewardsAuth?
}

/**
 * Uses an off-screen WebView to complete Microsoft's OAuth/SSO redirect for
 * rewards.bing.com when OkHttp hits login.live.com/oauth20_authorize.srf.
 */
class WebViewRewardsAuthRefresher(
    private val context: Context
) : RewardsAuthRefresher {

    override suspend fun refreshRewardsSession(
        targetUrl: String,
        bingCookies: String,
        rewardsCookies: String,
        liveCookies: String,
        userAgent: String,
        expectedEmail: String
    ): RefreshedRewardsAuth? = withContext(Dispatchers.Main) {
        runCatching {
            refreshInHiddenWebView(
                targetUrl = targetUrl,
                bingCookies = bingCookies,
                rewardsCookies = rewardsCookies,
                liveCookies = liveCookies,
                userAgent = userAgent,
                expectedEmail = expectedEmail
            )
        }.getOrNull()
    }

    @SuppressLint("SetJavaScriptEnabled")
    private suspend fun refreshInHiddenWebView(
        targetUrl: String,
        bingCookies: String,
        rewardsCookies: String,
        liveCookies: String,
        userAgent: String,
        expectedEmail: String
    ): RefreshedRewardsAuth? {
        val cookieManager = CookieManager.getInstance()
        cookieManager.setAcceptCookie(true)
        seedDomainCookies(cookieManager, "https://www.bing.com", bingCookies)
        seedDomainCookies(cookieManager, "https://rewards.bing.com", rewardsCookies)
        seedDomainCookies(cookieManager, "https://login.live.com", liveCookies)
        cookieManager.flush()

        val landedDeferred = CompletableDeferred<String>()
        var lastUrl = ""
        var webView: WebView? = null

        try {
            webView = WebView(context.applicationContext).apply {
                settings.javaScriptEnabled = true
                settings.domStorageEnabled = true
                settings.userAgentString = userAgent
                settings.loadsImagesAutomatically = false
                cookieManager.setAcceptThirdPartyCookies(this, true)

                webViewClient = object : WebViewClient() {
                    override fun onPageFinished(view: WebView?, url: String?) {
                        val current = url.orEmpty()
                        lastUrl = current
                        val onRewards = current.startsWith("https://rewards.bing.com") &&
                            !current.contains("/auth/", ignoreCase = true)
                        if (onRewards && !landedDeferred.isCompleted) {
                            landedDeferred.complete(current)
                        }
                    }

                    override fun onReceivedError(
                        view: WebView?,
                        request: WebResourceRequest?,
                        error: WebResourceError?
                    ) {
                        if (request?.isForMainFrame == true && !landedDeferred.isCompleted) {
                            landedDeferred.complete("")
                        }
                    }
                }
                loadUrl(targetUrl)
            }

            // Wait up to 20s for SSO redirects + form_post callbacks to settle on rewards.bing.com.
            // If it stalls on a login page for >6s after load, abort early instead of hanging.
            var loadedUrl: String? = null
            for (step in 1..20) {
                val completed = withTimeoutOrNull(1_000L) { landedDeferred.await() }
                if (completed != null) {
                    loadedUrl = completed
                    break
                }
                val stalledOnLogin = step >= 8 && (
                    lastUrl.contains("login.live.com", ignoreCase = true) ||
                        lastUrl.contains("login.microsoftonline.com", ignoreCase = true)
                    )
                if (stalledOnLogin) break
            }

            val finalUrl = loadedUrl?.takeIf { it.isNotBlank() } ?: return null
            delay(800L)

            val htmlDeferred = CompletableDeferred<String>()
            webView.evaluateJavascript(
                "(function(){ return document.documentElement ? document.documentElement.outerHTML : ''; })()"
            ) { raw ->
                val unescaped = unquoteJsString(raw.orEmpty())
                if (!htmlDeferred.isCompleted) htmlDeferred.complete(unescaped)
            }
            val html = withTimeoutOrNull(4_000L) { htmlDeferred.await() }.orEmpty()
            if (html.isBlank()) return null

            if (expectedEmail.isNotBlank()) {
                val pageEmail = RewardsParsers.extractEmail(null, html)
                if (pageEmail.isNotBlank() && !pageEmail.equals(expectedEmail, ignoreCase = true)) {
                    return null
                }
            }

            cookieManager.flush()
            return RefreshedRewardsAuth(
                bingCookies = cookieManager.getCookie("https://www.bing.com").orEmpty(),
                rewardsCookies = cookieManager.getCookie("https://rewards.bing.com").orEmpty(),
                liveCookies = cookieManager.getCookie("https://login.live.com").orEmpty(),
                html = html,
                finalUrl = finalUrl
            )
        } finally {
            webView?.stopLoading()
            webView?.destroy()
        }
    }

    private fun seedDomainCookies(cookieManager: CookieManager, origin: String, cookies: String) {
        if (cookies.isBlank()) return
        cookies.split(';').forEach { pair ->
            val trimmed = pair.trim()
            if (trimmed.contains('=')) {
                cookieManager.setCookie(origin, "$trimmed; Path=/")
            }
        }
    }

    private fun unquoteJsString(raw: String): String {
        if (raw.length < 2 || raw == "null") return ""
        val inner = if (raw.startsWith("\"") && raw.endsWith("\"")) raw.substring(1, raw.length - 1) else raw
        return inner
            .replace("\\u003C", "<")
            .replace("\\u003c", "<")
            .replace("\\u003E", ">")
            .replace("\\u003e", ">")
            .replace("\\u0026", "&")
            .replace("\\\"", "\"")
            .replace("\\n", "\n")
            .replace("\\r", "\r")
            .replace("\\t", "\t")
            .replace("\\\\", "\\")
    }
}
