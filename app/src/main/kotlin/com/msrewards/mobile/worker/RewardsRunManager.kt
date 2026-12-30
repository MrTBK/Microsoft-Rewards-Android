package com.msrewards.mobile.worker

import android.content.Context
import androidx.work.Data
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.WorkManager
import com.msrewards.mobile.data.engine.OAuthHelper
import com.msrewards.mobile.data.engine.RewardsApiEngine
import com.msrewards.mobile.data.engine.SessionExpiredException
import com.msrewards.mobile.data.model.AccountProfile
import com.msrewards.mobile.data.model.AccountSummary
import com.msrewards.mobile.data.model.AccountsVault
import com.msrewards.mobile.data.model.LogEntry
import com.msrewards.mobile.data.model.LogLevel
import com.msrewards.mobile.data.model.ProxyConfig
import com.msrewards.mobile.data.model.RunHistoryEntry
import com.msrewards.mobile.data.model.RunStatus
import com.msrewards.mobile.data.model.RunUiState
import com.msrewards.mobile.data.model.ScheduleConfig
import com.msrewards.mobile.data.model.SessionData
import com.msrewards.mobile.data.model.TaskConfig
import com.msrewards.mobile.data.model.WebhookConfig
import com.msrewards.mobile.data.network.DeviceIdentityProvider
import com.msrewards.mobile.data.network.RewardsHttpClient
import com.msrewards.mobile.data.storage.SecureSessionStore
import com.msrewards.mobile.data.storage.VaultBackupHelper
import com.msrewards.mobile.widget.RewardsWidgetProvider
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.text.SimpleDateFormat
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong

object RewardsRunManager {

    const val UNIQUE_WORK_NAME = "ms_rewards_run_now"
    const val KEY_ACCOUNT_ID = "account_id"
    const val KEY_RUN_ALL = "run_all"
    const val KEY_FORCE_RUN = "force_run"
    private const val MAX_LOGS = 250
    private const val MAX_HISTORY = 90

    private val timeFormat = SimpleDateFormat("HH:mm:ss", Locale.getDefault())
    private val nextLogId = AtomicLong(1L)

    private val _uiState = MutableStateFlow(RunUiState())
    val uiState: StateFlow<RunUiState> = _uiState.asStateFlow()

    @Volatile
    private var appContextRef: Context? = null

    @Volatile
    private var initialized = false

    fun ensureInitialized(context: Context) {
        appContextRef = context.applicationContext
        if (initialized) return
        synchronized(this) {
            if (initialized) return
            val vault = SecureSessionStore(context.applicationContext).loadVault()
            val cleanedAccounts = vault.accounts.map { resetAccountIfPreviousDay(it) }
            val maxId = vault.logs.maxOfOrNull { it.id } ?: 0L
            nextLogId.set(maxId + 1L)
            _uiState.update {
                it.copy(
                    accounts = cleanedAccounts,
                    activeAccountId = vault.activeAccountId,
                    schedule = vault.schedule,
                    webhooks = vault.webhooks,
                    history = vault.history,
                    logs = vault.logs
                )
            }
            if (cleanedAccounts != vault.accounts) {
                SecureSessionStore(context.applicationContext).saveVault(vault.copy(accounts = cleanedAccounts))
            }
            DailyScheduleHelper.applySchedule(context.applicationContext, vault.schedule)
            initialized = true
        }
    }

    fun isSummaryFromPreviousDay(lastUpdatedMs: Long): Boolean {
        if (lastUpdatedMs <= 0L) return false
        val updatedDate = Instant.ofEpochMilli(lastUpdatedMs).atZone(ZoneId.systemDefault()).toLocalDate()
        return updatedDate != LocalDate.now()
    }

    private fun resetAccountIfPreviousDay(account: AccountProfile): AccountProfile {
        if (!isSummaryFromPreviousDay(account.summary.lastUpdatedMs)) return account
        return account.copy(
            summary = account.summary.copy(
                todayPoints = 0,
                desktopEarned = 0,
                mobileEarned = 0,
                dailySetDone = 0,
                morePromosDone = 0,
                punchCardsDone = 0,
                readToEarnEarned = 0,
                dailyTargetWarning = ""
            )
        )
    }

    fun resetStaleDailyCountersIfNeeded(context: Context, accountId: String? = null) {
        ensureInitialized(context)
        val updated = _uiState.value.accounts.map { account ->
            if (accountId == null || account.id == accountId) resetAccountIfPreviousDay(account) else account
        }
        if (updated != _uiState.value.accounts) {
            persistVault(context, accounts = updated)
        }
    }

    private fun persistVault(
        context: Context,
        accounts: List<AccountProfile> = _uiState.value.accounts,
        activeId: String? = _uiState.value.activeAccountId,
        schedule: ScheduleConfig = _uiState.value.schedule,
        webhooks: WebhookConfig = _uiState.value.webhooks,
        history: List<RunHistoryEntry> = _uiState.value.history,
        logs: List<LogEntry> = _uiState.value.logs
    ) {
        val validActive = activeId?.takeIf { id -> accounts.any { it.id == id } } ?: accounts.firstOrNull()?.id
        SecureSessionStore(context.applicationContext).saveVault(
            AccountsVault(
                accounts = accounts,
                activeAccountId = validActive,
                schedule = schedule,
                webhooks = webhooks,
                history = history,
                logs = logs
            )
        )
        _uiState.update {
            it.copy(
                accounts = accounts,
                activeAccountId = validActive,
                schedule = schedule,
                webhooks = webhooks,
                history = history,
                logs = logs
            )
        }
        RewardsWidgetProvider.requestUpdate(context.applicationContext)
    }

    fun switchAccount(context: Context, accountId: String) {
        ensureInitialized(context)
        if (_uiState.value.accounts.none { it.id == accountId }) return
        persistVault(context, activeId = accountId)
        val name = _uiState.value.activeAccount?.displayName ?: "Account"
        appendLog(LogLevel.INFO, "ACCOUNT", "Switched to $name")
    }

    fun updateSchedule(context: Context, transform: (ScheduleConfig) -> ScheduleConfig) {
        ensureInitialized(context)
        val updated = transform(_uiState.value.schedule)
        persistVault(context, schedule = updated)
        DailyScheduleHelper.applySchedule(context.applicationContext, updated)
        val label = DailyScheduleHelper.formatTime(updated.hour, updated.minute)
        appendLog(
            LogLevel.INFO,
            "SCHEDULE",
            if (updated.enabled) "Daily auto-run set for $label" else "Daily auto-run disabled"
        )
    }

    fun updateWebhooks(context: Context, transform: (WebhookConfig) -> WebhookConfig) {
        ensureInitialized(context)
        val updated = transform(_uiState.value.webhooks)
        persistVault(context, webhooks = updated)
        appendLog(LogLevel.INFO, "WEBHOOK", "Webhook settings updated")
    }

    fun updateProxy(context: Context, transform: (ProxyConfig) -> ProxyConfig) {
        ensureInitialized(context)
        val activeId = _uiState.value.activeAccountId ?: return
        val updatedList = _uiState.value.accounts.map { account ->
            if (account.id == activeId) account.copy(proxy = transform(account.proxy)) else account
        }
        persistVault(context, accounts = updatedList)
        appendLog(LogLevel.INFO, "PROXY", "Updated proxy settings")
    }

    fun saveAccountSession(
        context: Context,
        targetAccountId: String?,
        session: SessionData
    ): String {
        ensureInitialized(context)
        val current = _uiState.value.accounts.toMutableList()
        val existingIdx = if (targetAccountId != null) {
            current.indexOfFirst { it.id == targetAccountId }
        } else {
            -1
        }

        val savedId: String
        if (existingIdx >= 0) {
            val prev = current[existingIdx]
            current[existingIdx] = prev.copy(
                email = session.email.ifBlank { prev.email },
                session = session.copy(email = session.email.ifBlank { prev.email }),
                needsReLogin = false
            )
            savedId = prev.id
        } else {
            val nextNum = current.size + 1
            val created = AccountProfile(
                id = UUID.randomUUID().toString(),
                label = "Account $nextNum",
                email = session.email,
                session = session,
                needsReLogin = false
            )
            current.add(created)
            savedId = created.id
        }

        persistVault(context, accounts = current, activeId = savedId)
        _uiState.update { it.copy(errorMessage = null) }
        appendLog(
            LogLevel.SUCCESS,
            "AUTH",
            "Session saved${if (session.hasMobileToken) " (Web + App token)" else " (Web cookies)"}"
        )
        return savedId
    }

    fun updateAccountSession(
        context: Context,
        accountId: String,
        bingCookies: String,
        rewardsCookies: String,
        accessToken: String,
        refreshToken: String,
        email: String,
        liveCookies: String = ""
    ) {
        ensureInitialized(context)
        val current = _uiState.value.accounts.map { account ->
            if (account.id != accountId) account
            else {
                val resolvedEmail = email.ifBlank { account.email }
                account.copy(
                    email = resolvedEmail,
                    needsReLogin = false,
                    session = account.session.copy(
                        bingCookies = bingCookies.ifBlank { account.session.bingCookies },
                        rewardsCookies = rewardsCookies.ifBlank { account.session.rewardsCookies },
                        mobileAccessToken = accessToken.ifBlank { account.session.mobileAccessToken },
                        mobileRefreshToken = refreshToken.ifBlank { account.session.mobileRefreshToken },
                        email = resolvedEmail,
                        updatedAtMs = System.currentTimeMillis(),
                        liveCookies = liveCookies.ifBlank { account.session.liveCookies }
                    )
                )
            }
        }
        persistVault(context, accounts = current)
    }

    fun updateLiveCookies(context: Context, accountId: String, liveCookies: String) {
        if (liveCookies.isBlank()) return
        ensureInitialized(context)
        val current = _uiState.value.accounts.map { account ->
            if (account.id != accountId) account
            else account.copy(
                session = account.session.copy(
                    liveCookies = liveCookies,
                    updatedAtMs = System.currentTimeMillis()
                )
            )
        }
        persistVault(context, accounts = current)
    }

    fun clearRewardsCookies(context: Context, accountId: String) {
        ensureInitialized(context)
        val current = _uiState.value.accounts.map { account ->
            if (account.id != accountId) account
            else account.copy(
                session = account.session.copy(rewardsCookies = "")
            )
        }
        persistVault(context, accounts = current)
    }

    fun markNeedsReLogin(context: Context, accountId: String, needsReLogin: Boolean) {
        ensureInitialized(context)
        val current = _uiState.value.accounts.map {
            if (it.id == accountId) it.copy(needsReLogin = needsReLogin) else it
        }
        persistVault(context, accounts = current)
    }

    fun deleteAccount(context: Context, accountId: String) {
        ensureInitialized(context)
        val remaining = _uiState.value.accounts.filterNot { it.id == accountId }
        val nextActive = if (_uiState.value.activeAccountId == accountId) {
            remaining.firstOrNull()?.id
        } else {
            _uiState.value.activeAccountId
        }
        persistVault(context, accounts = remaining, activeId = nextActive)
        appendLog(LogLevel.INFO, "ACCOUNT", "Account removed")
    }

    fun updateConfig(context: Context, transform: (TaskConfig) -> TaskConfig) {
        ensureInitialized(context)
        val activeId = _uiState.value.activeAccountId ?: return
        val updatedList = _uiState.value.accounts.map { account ->
            if (account.id == activeId) account.copy(config = transform(account.config)) else account
        }
        persistVault(context, accounts = updatedList)
    }

    fun addHistoryEntry(context: Context, entry: RunHistoryEntry) {
        ensureInitialized(context)
        val updated = (listOf(entry) + _uiState.value.history).take(MAX_HISTORY)
        persistVault(context, history = updated)
    }

    fun clearHistory(context: Context) {
        ensureInitialized(context)
        persistVault(context, history = emptyList())
    }

    fun exportBackup(passphrase: String): String {
        val state = _uiState.value
        val vault = AccountsVault(
            accounts = state.accounts,
            activeAccountId = state.activeAccountId,
            schedule = state.schedule,
            webhooks = state.webhooks,
            history = state.history,
            logs = emptyList()
        )
        return VaultBackupHelper.exportEncrypted(vault, passphrase)
    }

    fun importBackup(context: Context, encoded: String, passphrase: String) {
        ensureInitialized(context)
        val imported = VaultBackupHelper.importEncrypted(encoded, passphrase)
        persistVault(
            context,
            accounts = imported.accounts,
            activeId = imported.activeAccountId,
            schedule = imported.schedule,
            webhooks = imported.webhooks,
            history = imported.history
        )
        DailyScheduleHelper.applySchedule(context.applicationContext, imported.schedule)
        appendLog(LogLevel.SUCCESS, "BACKUP", "Restored ${imported.accounts.size} account(s) from encrypted backup")
    }

    fun startRun(context: Context, accountId: String? = _uiState.value.activeAccountId) {
        ensureInitialized(context)
        val target = _uiState.value.accounts.firstOrNull { it.id == accountId } ?: _uiState.value.activeAccount
        if (target == null || !target.session.hasWebSession) {
            _uiState.update { it.copy(errorMessage = "Please sign in first.") }
            return
        }
        val input = Data.Builder()
            .putString(KEY_ACCOUNT_ID, target.id)
            .putBoolean(KEY_RUN_ALL, false)
            .build()
        val request = OneTimeWorkRequestBuilder<RewardsRunWorker>()
            .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
            .setInputData(input)
            .build()
        WorkManager.getInstance(context.applicationContext)
            .enqueueUniqueWork(UNIQUE_WORK_NAME, ExistingWorkPolicy.REPLACE, request)
        _uiState.update {
            it.copy(
                status = RunStatus.RUNNING,
                runningAccountId = target.id,
                runningAll = false,
                currentTask = "Starting ${target.displayName}...",
                errorMessage = null,
                pointsGainedThisRun = 0
            )
        }
    }

    fun startRunAll(context: Context, forceRun: Boolean = false) {
        ensureInitialized(context)
        val runnable = _uiState.value.accounts.filter { it.session.hasWebSession }
        if (runnable.isEmpty()) {
            _uiState.update { it.copy(errorMessage = "Please sign in to at least one account.") }
            return
        }
        val input = Data.Builder()
            .putBoolean(KEY_RUN_ALL, true)
            .putBoolean(KEY_FORCE_RUN, forceRun)
            .build()
        val request = OneTimeWorkRequestBuilder<RewardsRunWorker>()
            .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
            .setInputData(input)
            .build()
        WorkManager.getInstance(context.applicationContext)
            .enqueueUniqueWork(UNIQUE_WORK_NAME, ExistingWorkPolicy.REPLACE, request)
        _uiState.update {
            it.copy(
                status = RunStatus.RUNNING,
                runningAll = true,
                runningAccountId = runnable.first().id,
                currentTask = "Running all (${runnable.size} accounts)...",
                errorMessage = null,
                pointsGainedThisRun = 0
            )
        }
    }

    fun cancelRun(context: Context) {
        WorkManager.getInstance(context.applicationContext).cancelUniqueWork(UNIQUE_WORK_NAME)
        _uiState.update {
            it.copy(
                status = RunStatus.CANCELLED,
                runningAccountId = null,
                runningAll = false,
                currentTask = "Cancelled"
            )
        }
        appendLog(LogLevel.WARN, "FLOW", "Run cancelled by user")
    }

    suspend fun refreshSummary(context: Context, accountId: String? = _uiState.value.activeAccountId) {
        ensureInitialized(context)
        resetStaleDailyCountersIfNeeded(context, accountId)
        val account = _uiState.value.accounts.firstOrNull { it.id == accountId } ?: return
        if (!account.session.hasWebSession) return
        val http = RewardsHttpClient(
            bingCookies = account.session.bingCookies,
            rewardsCookies = account.session.rewardsCookies,
            proxyConfig = account.proxy,
            deviceIdentity = DeviceIdentityProvider.forAccount(account.deviceSeed),
            liveCookies = account.session.liveCookies
        )
        val engine = RewardsApiEngine(
            http = http,
            log = ::appendLog,
            onStatusUpdate = {},
            onSummaryUpdate = {},
            onSessionUpdated = { bing, rewards, access, refresh, email ->
                updateAccountSession(context, account.id, bing, rewards, access, refresh, email)
            }
        )
        try {
            val snapshot = engine.fetchFlyoutSnapshot(account.email, throwOnAuthError = true)
            if (snapshot != null) {
                var activeToken = account.session.mobileAccessToken
                var activeRefresh = account.session.mobileRefreshToken
                if (activeRefresh.isNotBlank()) {
                    OAuthHelper.refreshAccessToken(http, activeRefresh)?.let { tok ->
                        activeToken = tok.accessToken
                        if (tok.refreshToken.isNotBlank()) activeRefresh = tok.refreshToken
                    }
                }
                val readPair = if (activeToken.isNotBlank()) engine.fetchMobileReadProgress(activeToken) else null
                val rEarned = readPair?.first ?: 0
                val rLimit = readPair?.second ?: account.summary.readToEarnLimit
                val dailyEarnedPts = snapshot.dailySetCards.filter { it.complete }.sumOf { it.points }
                val dailyTotalPts = snapshot.dailySetCards.sumOf { it.points }
                val effectiveTier = when (account.config.profileTier.uppercase()) {
                    "GOLD" -> "GOLD"
                    "BRONZE" -> "BRONZE"
                    else -> snapshot.summary.accountTier.ifBlank { account.summary.accountTier }
                }
                val quotaTarget = maxOf(
                    snapshot.dailyPointMax,
                    (if (account.config.doDesktopSearch) snapshot.summary.desktopLimit else 0) +
                        (if (account.config.doMobileSearch) snapshot.summary.mobileLimit else 0) +
                        (if (account.config.doDailySet) dailyTotalPts else 0) +
                        (if (account.config.doReadToEarn) rLimit else 0)
                )
                val minTarget = when (account.config.profileTier.uppercase()) {
                    "GOLD" -> maxOf(120, quotaTarget)
                    "BRONZE" -> maxOf(75, quotaTarget)
                    else -> when {
                        quotaTarget > 0 -> quotaTarget
                        effectiveTier == "GOLD" || snapshot.dailyPointMax >= 120 -> maxOf(120, snapshot.dailyPointMax)
                        else -> maxOf(75, snapshot.dailyPointMax)
                    }
                }
                val effectiveToday = maxOf(
                    snapshot.summary.todayPoints,
                    snapshot.summary.desktopEarned + snapshot.summary.mobileEarned + dailyEarnedPts + rEarned
                )

                val merged = snapshot.summary.copy(
                    todayPoints = effectiveToday,
                    readToEarnEarned = rEarned,
                    readToEarnLimit = rLimit,
                    accountTier = effectiveTier,
                    dailyMinTarget = minTarget,
                    streakProtectionOn = snapshot.summary.streakProtectionOn ?: account.summary.streakProtectionOn,
                    streakProtectionDaysLeft = snapshot.summary.streakProtectionDaysLeft ?: account.summary.streakProtectionDaysLeft,
                    email = snapshot.summary.email.ifBlank { account.email },
                    dailyTargetWarning = if (effectiveToday >= minTarget) "" else account.summary.dailyTargetWarning
                )
                updateSummary(context, account.id, merged)
                updateAccountSession(
                    context,
                    account.id,
                    http.exportCookies("bing.com"),
                    http.exportCookies("rewards.bing.com"),
                    activeToken,
                    activeRefresh,
                    merged.email
                )
                appendLog(LogLevel.INFO, "SYNC", "${account.displayName}: ${merged.points} pts | Today: $effectiveToday/$minTarget")
            }
        } catch (_: SessionExpiredException) {
            markNeedsReLogin(context, account.id, true)
            appendLog(LogLevel.WARN, "AUTH", "${account.displayName}: session expired, tap Re-login")
        } catch (_: Throwable) {
            // Transient network error: NEVER mark session expired
        }
    }

    fun markRunning(accountId: String, task: String, runningAll: Boolean) {
        _uiState.update {
            it.copy(
                status = RunStatus.RUNNING,
                runningAccountId = accountId,
                runningAll = runningAll,
                currentTask = task,
                errorMessage = null
            )
        }
    }

    fun updateSummary(
        context: Context,
        accountId: String,
        summary: AccountSummary,
        gainedTotal: Int? = null
    ) {
        val current = _uiState.value.accounts.map { account ->
            if (account.id == accountId) {
                val merged = summary.copy(
                    streakProtectionOn = summary.streakProtectionOn ?: account.summary.streakProtectionOn,
                    streakProtectionDaysLeft = summary.streakProtectionDaysLeft ?: account.summary.streakProtectionDaysLeft
                )
                account.copy(
                    email = merged.email.ifBlank { account.email },
                    summary = merged,
                    needsReLogin = false
                )
            } else account
        }
        persistVault(context, accounts = current)
        if (gainedTotal != null) {
            _uiState.update { it.copy(pointsGainedThisRun = gainedTotal) }
        }
    }

    fun markAccountFinished(context: Context, accountId: String, summary: AccountSummary) {
        val current = _uiState.value.accounts.map { account ->
            if (account.id == accountId) {
                account.copy(
                    email = summary.email.ifBlank { account.email },
                    summary = summary,
                    needsReLogin = false,
                    lastRunAtMs = System.currentTimeMillis()
                )
            } else account
        }
        persistVault(context, accounts = current)
    }

    fun markCompleted(gained: Int) {
        _uiState.update {
            it.copy(
                status = RunStatus.COMPLETED,
                runningAccountId = null,
                runningAll = false,
                currentTask = "Completed (+$gained pts)",
                pointsGainedThisRun = gained,
                errorMessage = null
            )
        }
        appContextRef?.let { RewardsWidgetProvider.requestUpdate(it) }
    }

    fun markFailed(message: String) {
        _uiState.update {
            it.copy(
                status = RunStatus.FAILED,
                runningAccountId = null,
                runningAll = false,
                currentTask = "Failed",
                errorMessage = message
            )
        }
        appendLog(LogLevel.ERROR, "ERROR", message)
    }

    fun clearLogs() {
        _uiState.update { it.copy(logs = emptyList()) }
        appContextRef?.let { ctx -> persistVault(ctx, logs = emptyList()) }
    }

    fun appendLog(level: LogLevel, tag: String, message: String) {
        val entry = LogEntry(
            id = nextLogId.getAndIncrement(),
            timestamp = timeFormat.format(Date()),
            level = level,
            tag = tag,
            message = message
        )
        val updated = (listOf(entry) + _uiState.value.logs).take(MAX_LOGS)
        _uiState.update { it.copy(logs = updated) }
        appContextRef?.let { ctx ->
            runCatching {
                val store = SecureSessionStore(ctx)
                val vault = store.loadVault()
                store.saveVault(vault.copy(logs = updated))
            }
        }
    }
}
