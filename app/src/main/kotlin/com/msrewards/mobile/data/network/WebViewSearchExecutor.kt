package com.msrewards.mobile.data.network

import android.annotation.SuppressLint
import android.content.Context
import android.webkit.CookieManager
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

interface SearchPageFetcher {
    suspend fun fetchSearchHtml(url: String, userAgent: String, cookies: String): HttpResult?
}

class HttpSearchPageFetcher(private val http: RewardsHttpClient) : SearchPageFetcher {
    override suspend fun fetchSearchHtml(url: String, userAgent: String, cookies: String): HttpResult? {
        return runCatching {
            http.get(
                url = url,
                headers = mapOf(
                    "User-Agent" to userAgent,
                    "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8"
                )
            )
        }.getOrNull()
    }
}

class WebViewSearchExecutor(
    private val context: Context,
    private val fallbackHttp: RewardsHttpClient
) : SearchPageFetcher {

    private val fallback = HttpSearchPageFetcher(fallbackHttp)

    @SuppressLint("SetJavaScriptEnabled")
    override suspend fun fetchSearchHtml(url: String, userAgent: String, cookies: String): HttpResult? {
        // If a proxy is enabled on OkHttp, use OkHttp directly so proxy routing stays consistent
        val webViewHtml = withContext(Dispatchers.Main) {
            runCatching { loadInHiddenWebView(url, userAgent, cookies) }.getOrNull()
        }
        return webViewHtml ?: fallback.fetchSearchHtml(url, userAgent, cookies)
    }

    @SuppressLint("SetJavaScriptEnabled")
    private suspend fun loadInHiddenWebView(url: String, userAgent: String, cookies: String): HttpResult? {
        val cookieManager = CookieManager.getInstance()
        cookieManager.setAcceptCookie(true)
        if (cookies.isNotBlank()) {
            cookies.split(';').forEach { pair ->
                val trimmed = pair.trim()
                if (trimmed.contains('=')) {
                    cookieManager.setCookie("https://www.bing.com", "$trimmed; Path=/")
                }
            }
            cookieManager.flush()
        }

        val pageFinished = CompletableDeferred<String>()
        var webView: WebView? = null

        try {
            webView = WebView(context.applicationContext).apply {
                settings.javaScriptEnabled = true
                settings.domStorageEnabled = true
                settings.userAgentString = userAgent
                settings.loadsImagesAutomatically = false
                cookieManager.setAcceptThirdPartyCookies(this, true)

                webViewClient = object : WebViewClient() {
                    override fun onPageFinished(view: WebView?, loadedUrl: String?) {
                        if (!pageFinished.isCompleted) {
                            pageFinished.complete(loadedUrl.orEmpty())
                        }
                    }

                    override fun onReceivedError(
                        view: WebView?,
                        request: WebResourceRequest?,
                        error: WebResourceError?
                    ) {
                        if (request?.isForMainFrame == true && !pageFinished.isCompleted) {
                            pageFinished.complete("")
                        }
                    }
                }
                loadUrl(url)
            }

            val loadedUrl = withTimeoutOrNull(18_000L) { pageFinished.await() }.orEmpty()
            if (loadedUrl.isBlank()) return null

            // Small human-like scroll inside the rendered Bing SERP
            webView.evaluateJavascript("window.scrollBy({top: 320, behavior: 'smooth'});", null)
            delay(1_200L)
            webView.evaluateJavascript("window.scrollBy({top: 280, behavior: 'smooth'});", null)
            delay(600L)

            val htmlDeferred = CompletableDeferred<String>()
            webView.evaluateJavascript(
                "(function(){ return document.documentElement ? document.documentElement.outerHTML : ''; })()"
            ) { raw ->
                val unescaped = unquoteJsString(raw.orEmpty())
                if (!htmlDeferred.isCompleted) htmlDeferred.complete(unescaped)
            }
            val html = withTimeoutOrNull(4_000L) { htmlDeferred.await() }.orEmpty()
            if (html.isBlank()) return null

            return HttpResult(code = 200, body = html, isSuccessful = true, finalUrl = loadedUrl)
        } finally {
            webView?.stopLoading()
            webView?.destroy()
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
