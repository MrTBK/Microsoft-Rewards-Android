package com.msrewards.mobile.ui.login

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Check
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.msrewards.mobile.data.engine.OAuthHelper
import com.msrewards.mobile.data.model.LogLevel
import com.msrewards.mobile.data.model.SessionData
import com.msrewards.mobile.data.network.RewardsHttpClient
import com.msrewards.mobile.worker.RewardsRunManager
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@SuppressLint("SetJavaScriptEnabled")
@Composable
fun LoginWebViewScreen(
    targetAccountId: String?,
    onDone: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val isAddingNew = targetAccountId == null

    var statusText by remember {
        mutableStateOf(
            if (isAddingNew) "Sign in to add a Microsoft account"
            else "Sign in again to refresh this account"
        )
    }
    var isLoading by remember { mutableStateOf(true) }
    var isSaving by remember { mutableStateOf(false) }
    var rewardsWarmupStarted by remember { mutableStateOf(false) }
    var oauthStarted by remember { mutableStateOf(false) }
    var webViewRef by remember { mutableStateOf<WebView?>(null) }

    fun captureAndSave(accessToken: String = "", refreshToken: String = "") {
        val cookieManager = CookieManager.getInstance()
        cookieManager.flush()
        val bingCookies = cookieManager.getCookie("https://www.bing.com").orEmpty()
        val rewardsCookies = cookieManager.getCookie("https://rewards.bing.com").orEmpty()
        val liveCookies = cookieManager.getCookie("https://login.live.com").orEmpty()

        val existing = if (targetAccountId != null) {
            RewardsRunManager.uiState.value.accounts.firstOrNull { it.id == targetAccountId }?.session
        } else null

        val session = SessionData(
            bingCookies = bingCookies.ifBlank { existing?.bingCookies.orEmpty() },
            rewardsCookies = rewardsCookies.ifBlank { existing?.rewardsCookies.orEmpty() },
            mobileAccessToken = accessToken.ifBlank { existing?.mobileAccessToken.orEmpty() },
            mobileRefreshToken = refreshToken.ifBlank { existing?.mobileRefreshToken.orEmpty() },
            email = existing?.email.orEmpty(),
            updatedAtMs = System.currentTimeMillis(),
            liveCookies = liveCookies.ifBlank { existing?.liveCookies.orEmpty() }
        )
        val savedId = RewardsRunManager.saveAccountSession(context, targetAccountId, session)
        scope.launch {
            runCatching { RewardsRunManager.refreshSummary(context, savedId) }
            isSaving = false
            onDone()
        }
    }

    fun startOAuthStep(view: WebView) {
        if (oauthStarted) return
        oauthStarted = true
        statusText = "Authorizing mobile Rewards token..."
        val hint = targetAccountId?.let { id ->
            RewardsRunManager.uiState.value.accounts.firstOrNull { it.id == id }?.email
        }.orEmpty()
        view.loadUrl(OAuthHelper.buildAuthorizeUrl(loginHint = hint))
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(if (isAddingNew) "Add Microsoft Account" else "Re-login Account") },
                navigationIcon = {
                    IconButton(onClick = onDone) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                    }
                }
            )
        },
        bottomBar = {
            Surface(tonalElevation = 3.dp) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = statusText,
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.weight(1f)
                    )
                    Button(
                        enabled = !isSaving,
                        onClick = {
                            isSaving = true
                            val wv = webViewRef
                            if (wv != null && !oauthStarted) {
                                startOAuthStep(wv)
                                isSaving = false
                            } else {
                                captureAndSave()
                            }
                        }
                    ) {
                        if (isSaving) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(16.dp),
                                strokeWidth = 2.dp
                            )
                        } else {
                            Icon(
                                Icons.Default.Check,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp)
                            )
                            Text(
                                text = if (!oauthStarted) " Save" else " Finish",
                                maxLines = 1
                            )
                        }
                    }
                }
            }
        }
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
        ) {
            AndroidView(
                modifier = Modifier.fillMaxSize(),
                factory = { ctx ->
                    val cookieManager = CookieManager.getInstance()
                    cookieManager.setAcceptCookie(true)

                    WebView(ctx).apply {
                        webViewRef = this
                        settings.javaScriptEnabled = true
                        settings.domStorageEnabled = true
                        settings.userAgentString = RewardsHttpClient.MOBILE_USER_AGENT
                        cookieManager.setAcceptThirdPartyCookies(this, true)

                        webViewClient = object : WebViewClient() {
                            override fun shouldOverrideUrlLoading(
                                view: WebView?,
                                request: WebResourceRequest?
                            ): Boolean {
                                val url = request?.url?.toString().orEmpty()
                                val code = OAuthHelper.extractCodeFromRedirect(url)
                                if (code != null) {
                                    isSaving = true
                                    statusText = "Exchanging mobile OAuth token..."
                                    scope.launch {
                                        val tokens = OAuthHelper.exchangeCode(RewardsHttpClient(), code)
                                        if (tokens != null) {
                                            captureAndSave(tokens.accessToken, tokens.refreshToken)
                                        } else {
                                            RewardsRunManager.appendLog(
                                                LogLevel.WARN,
                                                "AUTH",
                                                "OAuth exchange failed; saved web cookies only"
                                            )
                                            captureAndSave()
                                        }
                                    }
                                    return true
                                }
                                return false
                            }

                            override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                                isLoading = true
                                val code = OAuthHelper.extractCodeFromRedirect(url.orEmpty())
                                if (code != null && !isSaving) {
                                    isSaving = true
                                    statusText = "Exchanging mobile OAuth token..."
                                    scope.launch {
                                        val tokens = OAuthHelper.exchangeCode(RewardsHttpClient(), code)
                                        captureAndSave(tokens?.accessToken.orEmpty(), tokens?.refreshToken.orEmpty())
                                    }
                                }
                            }

                            override fun onPageFinished(view: WebView?, url: String?) {
                                isLoading = false
                                val current = url.orEmpty()
                                val bingCookies = CookieManager.getInstance().getCookie("https://www.bing.com").orEmpty()
                                val hasAuthCookie = bingCookies.contains("_U=") || bingCookies.contains("MUIDB=")
                                val landedOnBingHome = current.startsWith("https://www.bing.com") &&
                                    !current.contains("/fd/auth/signin") &&
                                    hasAuthCookie

                                if (landedOnBingHome && !rewardsWarmupStarted && !oauthStarted && view != null) {
                                    rewardsWarmupStarted = true
                                    statusText = "Signing into Rewards /earn..."
                                    view.loadUrl("https://rewards.bing.com/earn")
                                    return
                                }

                                val landedOnRewards = current.startsWith("https://rewards.bing.com") &&
                                    !current.contains("/auth/", ignoreCase = true)
                                if (rewardsWarmupStarted && landedOnRewards && !oauthStarted && view != null) {
                                    statusText = "Rewards connected! Authorizing mobile app token..."
                                    scope.launch {
                                        kotlinx.coroutines.delay(600L)
                                        if (!oauthStarted && view.url.orEmpty().startsWith("https://rewards.bing.com")) {
                                            startOAuthStep(view)
                                        }
                                    }
                                }
                            }
                        }

                        // Clear only WebView cookies before adding a brand-new account
                        // so existing encrypted accounts stay completely untouched.
                        if (isAddingNew) {
                            cookieManager.removeAllCookies {
                                cookieManager.flush()
                                loadUrl(OAuthHelper.BING_SIGN_IN_URL)
                            }
                        } else {
                            loadUrl(OAuthHelper.BING_SIGN_IN_URL)
                        }
                    }
                }
            )

            if (isLoading) {
                Column(modifier = Modifier.fillMaxWidth()) {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                }
            }
        }
    }
}
