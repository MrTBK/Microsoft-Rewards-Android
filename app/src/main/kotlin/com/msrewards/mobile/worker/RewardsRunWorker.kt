package com.msrewards.mobile.worker

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.work.CoroutineWorker
import androidx.work.ForegroundInfo
import androidx.work.WorkerParameters
import com.msrewards.mobile.MainActivity
import com.msrewards.mobile.R
import com.msrewards.mobile.data.engine.BotWarningException
import com.msrewards.mobile.data.engine.RateLimitSafetyException
import com.msrewards.mobile.data.engine.RewardsApiEngine
import com.msrewards.mobile.data.engine.SessionExpiredException
import com.msrewards.mobile.data.model.AccountProfile
import com.msrewards.mobile.data.model.LogLevel
import com.msrewards.mobile.data.model.RunHistoryEntry
import com.msrewards.mobile.data.network.DeviceIdentityProvider
import com.msrewards.mobile.data.network.HttpSearchPageFetcher
import com.msrewards.mobile.data.network.RewardsHttpClient
import com.msrewards.mobile.data.network.WebViewRewardsAuthRefresher
import com.msrewards.mobile.data.network.WebViewSearchExecutor
import com.msrewards.mobile.data.network.WebhookNotifier
import com.msrewards.mobile.data.storage.SecureSessionStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

class RewardsRunWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun getForegroundInfo(): ForegroundInfo {
        ensureNotificationChannel()
        return createForegroundInfo("Running Microsoft Rewards...")
    }

    override suspend fun doWork(): Result {
        RewardsRunManager.ensureInitialized(applicationContext)
        val vault = SecureSessionStore(applicationContext).loadVault()
        val runAll = inputData.getBoolean(RewardsRunManager.KEY_RUN_ALL, false)
        val forceRun = inputData.getBoolean(RewardsRunManager.KEY_FORCE_RUN, false)
        val targetId = inputData.getString(RewardsRunManager.KEY_ACCOUNT_ID)

        val targets: List<AccountProfile> = if (runAll) {
            val signedIn = vault.accounts.filter { it.session.hasWebSession }
            val filtered = if (forceRun) {
                signedIn
            } else {
                signedIn.filterNot { shouldSkipCompletedTodayLive(it) }
            }
            filtered.shuffled()
        } else {
            val chosen = vault.accounts.firstOrNull { it.id == targetId } ?: vault.accounts.firstOrNull()
            listOfNotNull(chosen?.takeIf { it.session.hasWebSession })
        }

        if (targets.isEmpty()) {
            if (runAll && vault.accounts.any { it.session.hasWebSession }) {
                RewardsRunManager.appendLog(LogLevel.INFO, "FLOW", "All signed-in accounts already completed today (verified live)")
                RewardsRunManager.markCompleted(0)
                return Result.success()
            }
            RewardsRunManager.markFailed("No signed-in accounts found. Please sign in first.")
            return Result.failure()
        }

        ensureNotificationChannel()
        runCatching { setForeground(createForegroundInfo("Starting Microsoft Rewards...")) }

        val powerManager = applicationContext.getSystemService(Context.POWER_SERVICE) as PowerManager
        val wakeLock = powerManager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "msrewards:runner_wakelock")
        wakeLock.setReferenceCounted(false)
        runCatching { wakeLock.acquire(45 * 60 * 1000L) }

        val wifiManager = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        val wifiLockMode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            WifiManager.WIFI_MODE_FULL_LOW_LATENCY
        } else {
            @Suppress("DEPRECATION")
            WifiManager.WIFI_MODE_FULL_HIGH_PERF
        }
        val wifiLock = runCatching { wifiManager?.createWifiLock(wifiLockMode, "msrewards:wifi_lock") }.getOrNull()
        wifiLock?.setReferenceCounted(false)
        runCatching { wifiLock?.acquire() }

        val webhookNotifier = WebhookNotifier()
        var totalGained = 0
        var succeeded = 0
        var lastError: String? = null
        var finalized = false
        val summaryLines = mutableListOf<String>()

        try {
            for ((index, account) in targets.withIndex()) {
                val prefix = if (targets.size > 1) "[${index + 1}/${targets.size} ${account.displayName}] " else ""
                RewardsRunManager.appendLog(LogLevel.INFO, "ACCOUNT", "${prefix}Starting run")
                RewardsRunManager.markRunning(account.id, "${prefix}Connecting...", runAll)

                val http = RewardsHttpClient(
                    bingCookies = account.session.bingCookies,
                    rewardsCookies = account.session.rewardsCookies,
                    proxyConfig = account.proxy,
                    deviceIdentity = DeviceIdentityProvider.forAccount(account.deviceSeed),
                    liveCookies = account.session.liveCookies
                )
                val searchFetcher = if (account.config.useWebViewSearch && !account.proxy.enabled) {
                    WebViewSearchExecutor(applicationContext, http)
                } else {
                    HttpSearchPageFetcher(http)
                }
                val rewardsAuthRefresher = if (!account.proxy.enabled) {
                    WebViewRewardsAuthRefresher(applicationContext)
                } else null
                var startPoints: Int? = null

                val engine = RewardsApiEngine(
                    http = http,
                    log = { level, tag, msg -> RewardsRunManager.appendLog(level, tag, "$prefix$msg") },
                    onStatusUpdate = { status ->
                        val display = "$prefix$status"
                        RewardsRunManager.markRunning(account.id, display, runAll)
                        runCatching { setForegroundAsync(createForegroundInfo(display, account.displayName)) }
                    },
                    onSummaryUpdate = { summary ->
                        val baseline = startPoints ?: summary.points.also { startPoints = it }
                        val currentGained = totalGained + (summary.points - baseline).coerceAtLeast(0)
                        RewardsRunManager.updateSummary(applicationContext, account.id, summary, currentGained)
                    },
                    onSessionUpdated = { bing, rewards, access, refresh, email ->
                        RewardsRunManager.updateAccountSession(applicationContext, account.id, bing, rewards, access, refresh, email)
                    },
                    searchFetcher = searchFetcher,
                    rewardsAuthRefresher = rewardsAuthRefresher,
                    onLiveCookiesUpdated = { live ->
                        RewardsRunManager.updateLiveCookies(applicationContext, account.id, live)
                    },
                    onRewardsAuthRequired = {
                        RewardsRunManager.clearRewardsCookies(applicationContext, account.id)
                    }
                )

                try {
                    val finalSummary = engine.runAll(account.session, account.config)
                    val baseline = startPoints ?: finalSummary.points
                    val gained = (finalSummary.points - baseline).coerceAtLeast(0)
                    totalGained += gained
                    succeeded++
                    RewardsRunManager.markAccountFinished(applicationContext, account.id, finalSummary)
                    RewardsRunManager.addHistoryEntry(
                        applicationContext,
                        RunHistoryEntry(
                            accountId = account.id,
                            accountName = finalSummary.email.ifBlank { account.displayName },
                            timestampMs = System.currentTimeMillis(),
                            startPoints = baseline,
                            endPoints = finalSummary.points,
                            gained = gained,
                            status = if (finalSummary.dailyTargetWarning.isNotBlank()) "PARTIAL" else "COMPLETED",
                            note = finalSummary.dailyTargetWarning
                        )
                    )
                    val warnSuffix = if (finalSummary.dailyTargetWarning.isNotBlank()) {
                        " (${finalSummary.dailyTargetWarning})"
                    } else ""
                    summaryLines += "${finalSummary.email.ifBlank { account.displayName }}: ${finalSummary.points} pts (+$gained)$warnSuffix"
                } catch (ce: CancellationException) {
                    RewardsRunManager.appendLog(LogLevel.WARN, "FLOW", "Run cancelled")
                    throw ce
                } catch (botWarning: BotWarningException) {
                    lastError = "${account.displayName}: ${botWarning.message}"
                    RewardsRunManager.appendLog(LogLevel.WARN, "SAFETY", "$prefix${botWarning.message}")
                    RewardsRunManager.addHistoryEntry(
                        applicationContext,
                        RunHistoryEntry(
                            accountId = account.id,
                            accountName = account.displayName,
                            timestampMs = System.currentTimeMillis(),
                            startPoints = startPoints ?: account.summary.points,
                            endPoints = account.summary.points,
                            gained = 0,
                            status = "WARNING",
                            note = botWarning.warning
                        )
                    )
                    summaryLines += "${account.displayName}: SAFETY STOP (${botWarning.warning})"
                    break
                } catch (rateLimit: RateLimitSafetyException) {
                    lastError = "${account.displayName}: ${rateLimit.message}"
                    RewardsRunManager.appendLog(LogLevel.WARN, "SAFETY", "$prefix${rateLimit.message}")
                    summaryLines += "${account.displayName}: PAUSED (${rateLimit.message})"
                    break
                } catch (expired: SessionExpiredException) {
                    lastError = "${account.displayName}: ${expired.message}"
                    RewardsRunManager.markNeedsReLogin(applicationContext, account.id, true)
                    RewardsRunManager.appendLog(LogLevel.ERROR, "AUTH", "$prefix${expired.message}")
                    RewardsRunManager.addHistoryEntry(
                        applicationContext,
                        RunHistoryEntry(
                            accountId = account.id,
                            accountName = account.displayName,
                            timestampMs = System.currentTimeMillis(),
                            startPoints = account.summary.points,
                            endPoints = account.summary.points,
                            gained = 0,
                            status = "EXPIRED"
                        )
                    )
                    summaryLines += "${account.displayName}: Needs Re-login"
                } catch (t: Throwable) {
                    lastError = t.message ?: "Unexpected error"
                    RewardsRunManager.appendLog(LogLevel.ERROR, "ERROR", "$prefix$lastError")
                    summaryLines += "${account.displayName}: ERROR ($lastError)"
                }

                if (index < targets.lastIndex) {
                    val minWait = account.config.minAccountDelaySec.coerceAtLeast(60)
                    val maxWait = account.config.maxAccountDelaySec.coerceAtLeast(minWait + 30)
                    val waitSec = kotlin.random.Random.nextInt(minWait, maxWait + 1)
                    RewardsRunManager.markRunning(account.id, "PC-safe wait (${waitSec}s) before next account...", runAll)
                    RewardsRunManager.appendLog(LogLevel.INFO, "SAFETY", "Waiting ${waitSec}s before next account")
                    delay(waitSec * 1000L)
                }
            }
        } finally {
            runCatching { if (wifiLock?.isHeld == true) wifiLock.release() }
            runCatching { if (wakeLock.isHeld) wakeLock.release() }
            if (!finalized && RewardsRunManager.uiState.value.status == com.msrewards.mobile.data.model.RunStatus.RUNNING) {
                RewardsRunManager.markFailed(lastError ?: "Run interrupted")
            }
        }

        val notifTitle = if (succeeded > 0) "Rewards Complete (+$totalGained pts)" else "Rewards Run Attention"
        val notifBody = summaryLines.joinToString(" • ").ifBlank { lastError ?: "Finished" }
        showCompletionNotification(notifTitle, notifBody)

        val webhooks = SecureSessionStore(applicationContext).loadVault().webhooks
        if (webhooks.anyEnabled) {
            val errs = webhookNotifier.notify(webhooks, notifTitle, summaryLines.joinToString("\n").ifBlank { notifBody })
            if (errs.isNotEmpty()) {
                RewardsRunManager.appendLog(LogLevel.WARN, "WEBHOOK", "Delivery issue: ${errs.joinToString(", ")}")
            }
        }

        finalized = true
        return if (succeeded > 0) {
            RewardsRunManager.markCompleted(totalGained)
            Result.success()
        } else {
            RewardsRunManager.markFailed(lastError ?: "Run failed")
            Result.failure()
        }
    }

    private suspend fun shouldSkipCompletedTodayLive(account: AccountProfile): Boolean {
        if (!account.config.skipCompletedInRunAll || account.lastRunAtMs <= 0L) return false
        val ranDate = Instant.ofEpochMilli(account.lastRunAtMs).atZone(ZoneId.systemDefault()).toLocalDate()
        if (ranDate != LocalDate.now()) return false

        val http = RewardsHttpClient(
            bingCookies = account.session.bingCookies,
            rewardsCookies = account.session.rewardsCookies,
            proxyConfig = account.proxy,
            deviceIdentity = DeviceIdentityProvider.forAccount(account.deviceSeed),
            liveCookies = account.session.liveCookies
        )
        val engine = RewardsApiEngine(
            http = http,
            log = { _, _, _ -> },
            onStatusUpdate = {},
            onSummaryUpdate = { summary ->
                RewardsRunManager.updateSummary(applicationContext, account.id, summary)
            },
            onSessionUpdated = { bing, rewards, access, refresh, email ->
                RewardsRunManager.updateAccountSession(applicationContext, account.id, bing, rewards, access, refresh, email)
            }
        )
        return runCatching {
            withTimeoutOrNull(15_000L) {
                !engine.hasPendingWork(account.session, account.config)
            } ?: false
        }.getOrDefault(false)
    }

    private fun ensureNotificationChannel() {
        val manager = applicationContext.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val runnerChannel = NotificationChannel(
            CHANNEL_ID,
            "Microsoft Rewards Runner",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Shows progress while running Microsoft Rewards tasks"
        }
        val summaryChannel = NotificationChannel(
            SUMMARY_CHANNEL_ID,
            "Run Summaries & Alerts",
            NotificationManager.IMPORTANCE_DEFAULT
        ).apply {
            description = "Summary of points earned and account alerts"
        }
        manager.createNotificationChannel(runnerChannel)
        manager.createNotificationChannel(summaryChannel)
    }

    private fun showCompletionNotification(title: String, body: String) {
        val manager = applicationContext.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val openAppIntent = Intent(applicationContext, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pendingIntent = PendingIntent.getActivity(
            applicationContext,
            1,
            openAppIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notif = NotificationCompat.Builder(applicationContext, SUMMARY_CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setContentIntent(pendingIntent)
            .setAutoCancel(true)
            .build()
        runCatching { manager.notify(SUMMARY_NOTIFICATION_ID, notif) }
    }

    private fun createForegroundInfo(contentText: String, accountName: String? = null): ForegroundInfo {
        val openAppIntent = Intent(applicationContext, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pendingIntent = PendingIntent.getActivity(
            applicationContext,
            0,
            openAppIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val title = if (!accountName.isNullOrBlank()) "Rewards • $accountName" else "Microsoft Rewards"
        val notification = NotificationCompat.Builder(applicationContext, CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle(title)
            .setContentText(contentText)
            .setContentIntent(pendingIntent)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .build()

        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ForegroundInfo(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            ForegroundInfo(NOTIFICATION_ID, notification)
        }
    }

    companion object {
        private const val CHANNEL_ID = "ms_rewards_runner"
        private const val SUMMARY_CHANNEL_ID = "ms_rewards_summary"
        private const val NOTIFICATION_ID = 4201
        private const val SUMMARY_NOTIFICATION_ID = 4202
    }
}
