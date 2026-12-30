package com.msrewards.mobile.data.model

import kotlinx.serialization.Serializable
import java.util.UUID

@Serializable
data class ProxyConfig(
    val enabled: Boolean = false,
    val type: String = "HTTP",
    val host: String = "",
    val port: Int = 8080,
    val username: String = "",
    val password: String = ""
)

@Serializable
data class WebhookConfig(
    val discordEnabled: Boolean = false,
    val discordUrl: String = "",
    val telegramEnabled: Boolean = false,
    val telegramBotToken: String = "",
    val telegramChatId: String = "",
    val ntfyEnabled: Boolean = false,
    val ntfyUrl: String = "https://ntfy.sh",
    val ntfyTopic: String = "",
    val ntfyToken: String = ""
) {
    val anyEnabled: Boolean
        get() = (discordEnabled && discordUrl.isNotBlank()) ||
            (telegramEnabled && telegramBotToken.isNotBlank() && telegramChatId.isNotBlank()) ||
            (ntfyEnabled && ntfyTopic.isNotBlank())
}

@Serializable
data class TaskConfig(
    val doDesktopSearch: Boolean = true,
    val doMobileSearch: Boolean = true,
    val doDailySet: Boolean = true,
    val doMorePromotions: Boolean = true,
    val doPunchCards: Boolean = true,
    val doStreakProtection: Boolean = true,
    val doDailyCheckIn: Boolean = true,
    val doReadToEarn: Boolean = true,
    val stopOnBotWarning: Boolean = true,
    val skipNonPointTasks: Boolean = true,
    val useWebViewSearch: Boolean = true,
    val cooldownAutoResume: Boolean = true,
    val skipCompletedInRunAll: Boolean = true,
    val minSearchDelaySec: Int = 45,
    val maxSearchDelaySec: Int = 90,
    val minReadDelaySec: Int = 35,
    val maxReadDelaySec: Int = 75,
    val minTaskDelaySec: Int = 15,
    val maxTaskDelaySec: Int = 30,
    val minAccountDelaySec: Int = 120,
    val maxAccountDelaySec: Int = 300,
    val profileTier: String = "AUTO"
) {
    companion object {
        fun pcSafePreset(existing: TaskConfig = TaskConfig()): TaskConfig = existing.copy(
            stopOnBotWarning = true,
            skipNonPointTasks = true,
            cooldownAutoResume = true,
            minSearchDelaySec = 45,
            maxSearchDelaySec = 90,
            minReadDelaySec = 35,
            maxReadDelaySec = 75,
            minTaskDelaySec = 15,
            maxTaskDelaySec = 30,
            minAccountDelaySec = 120,
            maxAccountDelaySec = 300
        )
    }
}

@Serializable
data class AccountSummary(
    val email: String = "",
    val country: String = "",
    val language: String = "",
    val points: Int = 0,
    val todayPoints: Int = 0,
    val desktopEarned: Int = 0,
    val desktopLimit: Int = 0,
    val mobileEarned: Int = 0,
    val mobileLimit: Int = 0,
    val streakCount: Int = 0,
    val dailySetDone: Int = 0,
    val dailySetTotal: Int = 0,
    val morePromosDone: Int = 0,
    val morePromosTotal: Int = 0,
    val punchCardsDone: Int = 0,
    val punchCardsTotal: Int = 0,
    val streakProtectionOn: Boolean? = null,
    val streakProtectionDaysLeft: Int? = null,
    val lastUpdatedMs: Long = 0L,
    val readToEarnEarned: Int = 0,
    val readToEarnLimit: Int = 0,
    val accountTier: String = "",
    val dailyMinTarget: Int = 75,
    val dailyTargetWarning: String = ""
)

@Serializable
data class SessionData(
    val bingCookies: String = "",
    val rewardsCookies: String = "",
    val mobileAccessToken: String = "",
    val mobileRefreshToken: String = "",
    val email: String = "",
    val updatedAtMs: Long = 0L,
    val liveCookies: String = ""
) {
    val hasWebSession: Boolean
        get() = bingCookies.isNotBlank() || rewardsCookies.isNotBlank()

    val hasMobileToken: Boolean
        get() = mobileAccessToken.isNotBlank() || mobileRefreshToken.isNotBlank()
}

@Serializable
data class AccountProfile(
    val id: String = UUID.randomUUID().toString(),
    val label: String = "Account 1",
    val email: String = "",
    val deviceSeed: Int = (0..100000).random(),
    val session: SessionData = SessionData(),
    val summary: AccountSummary = AccountSummary(),
    val config: TaskConfig = TaskConfig(),
    val proxy: ProxyConfig = ProxyConfig(),
    val needsReLogin: Boolean = false,
    val lastRunAtMs: Long = 0L
) {
    val displayName: String
        get() = email.ifBlank { label }
}

@Serializable
data class ScheduleConfig(
    val enabled: Boolean = true,
    val hour: Int = 14,
    val minute: Int = 0
)

@Serializable
data class RunHistoryEntry(
    val id: String = UUID.randomUUID().toString(),
    val accountId: String = "",
    val accountName: String = "",
    val timestampMs: Long = 0L,
    val startPoints: Int = 0,
    val endPoints: Int = 0,
    val gained: Int = 0,
    val status: String = "COMPLETED",
    val note: String = ""
)

@Serializable
enum class LogLevel {
    INFO,
    SUCCESS,
    WARN,
    ERROR
}

@Serializable
data class LogEntry(
    val id: Long,
    val timestamp: String,
    val level: LogLevel,
    val tag: String,
    val message: String
)

@Serializable
data class AccountsVault(
    val accounts: List<AccountProfile> = emptyList(),
    val activeAccountId: String? = null,
    val schedule: ScheduleConfig = ScheduleConfig(),
    val webhooks: WebhookConfig = WebhookConfig(),
    val history: List<RunHistoryEntry> = emptyList(),
    val logs: List<LogEntry> = emptyList()
)

data class FlyoutCard(
    val offerId: String,
    val title: String,
    val points: Int,
    val complete: Boolean,
    val hash: String,
    val activityType: String,
    val promotionSubtype: String,
    val destinationUrl: String,
    val locked: Boolean = false,
    val pointProgress: Int = 0,
    val isSearchOnBing: Boolean = false
)

data class PunchCardInfo(
    val offerId: String,
    val title: String,
    val complete: Boolean,
    val pointsMax: Int,
    val children: List<FlyoutCard>
)

data class StreakProtectionState(
    val isProtectionOn: Boolean,
    val remainingDays: Int?
)

enum class RunStatus {
    IDLE,
    RUNNING,
    COMPLETED,
    FAILED,
    CANCELLED
}

data class RunUiState(
    val status: RunStatus = RunStatus.IDLE,
    val currentTask: String = "Ready",
    val accounts: List<AccountProfile> = emptyList(),
    val activeAccountId: String? = null,
    val runningAccountId: String? = null,
    val runningAll: Boolean = false,
    val schedule: ScheduleConfig = ScheduleConfig(),
    val webhooks: WebhookConfig = WebhookConfig(),
    val history: List<RunHistoryEntry> = emptyList(),
    val logs: List<LogEntry> = emptyList(),
    val pointsGainedThisRun: Int = 0,
    val errorMessage: String? = null
) {
    val activeAccount: AccountProfile?
        get() = accounts.firstOrNull { it.id == activeAccountId } ?: accounts.firstOrNull()

    val summary: AccountSummary
        get() = activeAccount?.summary ?: AccountSummary()

    val session: SessionData
        get() = activeAccount?.session ?: SessionData()

    val config: TaskConfig
        get() = activeAccount?.config ?: TaskConfig()
}
