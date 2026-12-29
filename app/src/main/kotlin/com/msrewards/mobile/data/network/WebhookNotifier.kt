package com.msrewards.mobile.data.network

import com.msrewards.mobile.data.model.WebhookConfig
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

class WebhookNotifier(private val http: RewardsHttpClient = RewardsHttpClient()) {

    suspend fun notify(
        config: WebhookConfig,
        title: String,
        message: String
    ): List<String> {
        if (!config.anyEnabled) return emptyList()
        val errors = mutableListOf<String>()

        if (config.discordEnabled && config.discordUrl.isNotBlank()) {
            val payload = buildJsonObject {
                put("username", "Microsoft Rewards TBK")
                put("content", "**$title**\n$message")
            }.toString()
            val res = runCatching { http.postJson(config.discordUrl.trim(), payload) }.getOrNull()
            if (res == null || !res.isSuccessful) {
                errors += "Discord HTTP ${res?.code ?: "err"}"
            }
        }

        if (config.telegramEnabled && config.telegramBotToken.isNotBlank() && config.telegramChatId.isNotBlank()) {
            val url = "https://api.telegram.org/bot${config.telegramBotToken.trim()}/sendMessage"
            val payload = buildJsonObject {
                put("chat_id", config.telegramChatId.trim())
                put("text", "$title\n$message")
            }.toString()
            val res = runCatching { http.postJson(url, payload) }.getOrNull()
            if (res == null || !res.isSuccessful) {
                errors += "Telegram HTTP ${res?.code ?: "err"}"
            }
        }

        if (config.ntfyEnabled && config.ntfyTopic.isNotBlank()) {
            val base = config.ntfyUrl.trim().trimEnd('/').ifBlank { "https://ntfy.sh" }
            val url = "$base/${config.ntfyTopic.trim()}"
            val headers = buildMap {
                put("Title", title)
                put("Tags", "trophy")
                if (config.ntfyToken.isNotBlank()) {
                    put("Authorization", "Bearer ${config.ntfyToken.trim()}")
                }
            }
            val res = runCatching { http.postRaw(url, message, "text/plain; charset=utf-8", headers) }.getOrNull()
            if (res == null || !res.isSuccessful) {
                errors += "ntfy HTTP ${res?.code ?: "err"}"
            }
        }

        return errors
    }
}
