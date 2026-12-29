package com.msrewards.mobile.data.network

import com.msrewards.mobile.data.model.ProxyConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Credentials
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.FormBody
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.net.InetSocketAddress
import java.net.Proxy
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

data class HttpResult(
    val code: Int,
    val body: String,
    val isSuccessful: Boolean,
    val finalUrl: String = ""
)

class RewardsHttpClient(
    bingCookies: String = "",
    rewardsCookies: String = "",
    proxyConfig: ProxyConfig = ProxyConfig(),
    val deviceIdentity: DeviceIdentity = DeviceIdentity(DESKTOP_USER_AGENT, MOBILE_USER_AGENT),
    liveCookies: String = ""
) {

    private val cookieStore = ConcurrentHashMap<String, MutableMap<String, String>>()

    init {
        seedCookies("bing.com", bingCookies)
        seedCookies("rewards.bing.com", rewardsCookies)
        seedCookies("login.live.com", liveCookies)
    }

    private val client: OkHttpClient = OkHttpClient.Builder().apply {
        connectTimeout(25, TimeUnit.SECONDS)
        readTimeout(30, TimeUnit.SECONDS)
        writeTimeout(25, TimeUnit.SECONDS)
        followRedirects(true)
        followSslRedirects(true)
        if (proxyConfig.enabled && proxyConfig.host.isNotBlank() && proxyConfig.port in 1..65535) {
            val proxyType = if (proxyConfig.type.equals("SOCKS", ignoreCase = true)) {
                Proxy.Type.SOCKS
            } else {
                Proxy.Type.HTTP
            }
            proxy(Proxy(proxyType, InetSocketAddress(proxyConfig.host.trim(), proxyConfig.port)))
            if (proxyConfig.username.isNotBlank()) {
                proxyAuthenticator { _, response ->
                    val credential = Credentials.basic(proxyConfig.username, proxyConfig.password)
                    response.request.newBuilder()
                        .header("Proxy-Authorization", credential)
                        .build()
                }
            }
        }
        cookieJar(object : CookieJar {
            override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
                val domainKey = normalizeDomain(url.host)
                val map = cookieStore.getOrPut(domainKey) { ConcurrentHashMap() }
                for (cookie in cookies) {
                    if (cookie.value.isNotEmpty()) {
                        map[cookie.name] = cookie.value
                    }
                }
            }

            override fun loadForRequest(url: HttpUrl): List<Cookie> {
                val host = url.host.lowercase()
                val merged = LinkedHashMap<String, String>()
                for ((domain, map) in cookieStore) {
                    if (host == domain || host.endsWith(".$domain")) {
                        merged.putAll(map)
                    }
                }
                return merged.mapNotNull { (name, value) ->
                    Cookie.Builder()
                        .name(name)
                        .value(value)
                        .domain(host)
                        .path("/")
                        .build()
                }
            }
        })
    }.build()

    fun updateCookies(domain: String, header: String) {
        seedCookies(domain, header)
    }

    private fun seedCookies(domain: String, header: String) {
        if (header.isBlank()) return
        val map = cookieStore.getOrPut(normalizeDomain(domain)) { ConcurrentHashMap() }
        header.split(';').forEach { pair ->
            val idx = pair.indexOf('=')
            if (idx > 0) {
                val name = pair.substring(0, idx).trim()
                val value = pair.substring(idx + 1).trim()
                if (name.isNotEmpty()) {
                    map[name] = value
                }
            }
        }
    }

    private fun normalizeDomain(host: String): String {
        val h = host.lowercase()
        return when {
            h.endsWith("rewards.bing.com") -> "rewards.bing.com"
            h.endsWith("bing.com") -> "bing.com"
            h.endsWith("login.live.com") -> "login.live.com"
            else -> h
        }
    }

    fun exportCookies(domain: String): String {
        val key = normalizeDomain(domain)
        val merged = LinkedHashMap<String, String>()
        for ((d, map) in cookieStore) {
            if (key == d || key.endsWith(".$d")) {
                merged.putAll(map)
            }
        }
        return merged.entries.joinToString("; ") { "${it.key}=${it.value}" }
    }

    suspend fun get(
        url: String,
        headers: Map<String, String> = emptyMap()
    ): HttpResult = withContext(Dispatchers.IO) {
        val reqBuilder = Request.Builder().url(url).get()
        headers.forEach { (k, v) -> reqBuilder.header(k, v) }
        client.newCall(reqBuilder.build()).execute().use { resp ->
            HttpResult(
                code = resp.code,
                body = resp.body?.string().orEmpty(),
                isSuccessful = resp.isSuccessful,
                finalUrl = resp.request.url.toString()
            )
        }
    }

    suspend fun postForm(
        url: String,
        fields: Map<String, String>,
        headers: Map<String, String> = emptyMap()
    ): HttpResult = withContext(Dispatchers.IO) {
        val formBody = FormBody.Builder().apply {
            fields.forEach { (k, v) -> add(k, v) }
        }.build()
        val reqBuilder = Request.Builder().url(url).post(formBody)
        headers.forEach { (k, v) -> reqBuilder.header(k, v) }
        client.newCall(reqBuilder.build()).execute().use { resp ->
            HttpResult(
                code = resp.code,
                body = resp.body?.string().orEmpty(),
                isSuccessful = resp.isSuccessful,
                finalUrl = resp.request.url.toString()
            )
        }
    }

    suspend fun postJson(
        url: String,
        jsonBody: String,
        headers: Map<String, String> = emptyMap()
    ): HttpResult = withContext(Dispatchers.IO) {
        val body = jsonBody.toRequestBody(JSON_MEDIA_TYPE)
        val reqBuilder = Request.Builder().url(url).post(body)
        headers.forEach { (k, v) -> reqBuilder.header(k, v) }
        client.newCall(reqBuilder.build()).execute().use { resp ->
            HttpResult(
                code = resp.code,
                body = resp.body?.string().orEmpty(),
                isSuccessful = resp.isSuccessful,
                finalUrl = resp.request.url.toString()
            )
        }
    }

    suspend fun postRaw(
        url: String,
        content: String,
        contentType: String,
        headers: Map<String, String> = emptyMap()
    ): HttpResult = withContext(Dispatchers.IO) {
        val body = content.toRequestBody(contentType.toMediaType())
        val reqBuilder = Request.Builder().url(url).post(body)
        headers.forEach { (k, v) -> reqBuilder.header(k, v) }
        client.newCall(reqBuilder.build()).execute().use { resp ->
            HttpResult(
                code = resp.code,
                body = resp.body?.string().orEmpty(),
                isSuccessful = resp.isSuccessful,
                finalUrl = resp.request.url.toString()
            )
        }
    }

    companion object {
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

        const val DESKTOP_USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/135.0.0.0 Safari/537.36 Edg/135.0.0.0"

        const val MOBILE_USER_AGENT =
            "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/135.0.0.0 Mobile Safari/537.36"

        const val APP_ANDROID_USER_AGENT =
            "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/135.0.0.0 Mobile Safari/537.36 BingWeb/31.2.421006001"

        const val APP_IOS_USER_AGENT =
            "Mozilla/5.0 (iPad; CPU iPad OS 26_5 like Mac OS X) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/26.5 Mobile/15E148 Safari/605.1.15 BingSapphire/33.4.440603001"
    }
}
