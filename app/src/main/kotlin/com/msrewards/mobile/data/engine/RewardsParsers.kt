package com.msrewards.mobile.data.engine

import com.msrewards.mobile.data.model.StreakProtectionState
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull
import java.net.URLEncoder

data class SearchReportResult(
    val balance: Int?,
    val previousBalance: Int?
)

object RewardsParsers {

    private val json = Json { ignoreUnknownKeys = true }

    private val igRegex1 = Regex("""\b["']?IG["']?\s*:\s*["']([A-F0-9]{32})["']""", RegexOption.IGNORE_CASE)
    private val igRegex2 = Regex("""[?&]IG=([A-F0-9]{32})\b""", RegexOption.IGNORE_CASE)
    private val reportActivityRegex = Regex("""ModernRewards\.ReportActivity\((\{[\s\S]*?\})\)\s*;""")
    private val flyoutViewModelRegex = Regex("""window\.flyoutViewModel\s*=\s*""")
    private val chunkPathRegex = Regex("""(?:/_next/)?(static/(?:chunks|immutable|media)/[\w\-./()]+?\.js)""")
    private val buildIdRegex = Regex(""""buildId"\s*:\s*"([^"]+)"""")
    private val createServerRefRegex = Regex(
        """createServerReference\s*\)?\s*\(\s*"([a-f0-9]{40,64})"([\s\S]{0,800}?)\)"""
    )
    private val registerServerRefRegex = Regex(
        """registerServerReference\s*\)?\s*\([^,]+,\s*"([a-f0-9]{40,64})"([\s\S]{0,800}?)\)"""
    )
    private val stringLiteralRegex = Regex(""""([A-Za-z_$][\w$]*)"""")
    private val emailRegex = Regex("""[A-Za-z0-9._%+\-]+@[A-Za-z0-9.\-]+\.[A-Za-z]{2,}""")

    private val knownNonActionNames = setOf("callServer", "findSourceMapURL", "encodeFormAction", "default")

    private val streakProtectionOnRegex = Regex(
        """\\?"isStreakProtectionEnabled\\?"\s*:\s*(true|false)|\\?"isProtectionOn\\?"\s*:\s*(true|false)|\\?"streakProtection\\?"\s*:\s*\{[^{}]{0,220}?\\?"(?:isEnabled|enabled|isOn|isProtectionOn)\\?"\s*:\s*(true|false)""",
        RegexOption.IGNORE_CASE
    )
    private val streakProtectionDaysRegex = Regex(
        """\\?"remainingDays\\?"\s*:\s*(\d+)|\\?"streakProtectionRemainingDays\\?"\s*:\s*(\d+)""",
        RegexOption.IGNORE_CASE
    )

    fun extractFlyoutViewModel(html: String): JsonObject? {
        val match = flyoutViewModelRegex.find(html) ?: return null
        val start = html.indexOf('{', match.range.last + 1)
        if (start < 0) return null
        var depth = 0
        var inString = false
        var escaped = false
        for (i in start until html.length) {
            val ch = html[i]
            if (escaped) {
                escaped = false
                continue
            }
            if (inString && ch == '\\') {
                escaped = true
                continue
            }
            if (ch == '"') {
                inString = !inString
                continue
            }
            if (inString) continue
            if (ch == '{') depth++
            if (ch == '}' && --depth == 0) {
                return runCatching {
                    json.parseToJsonElement(html.substring(start, i + 1)).asObj()
                }.getOrNull()
            }
        }
        return null
    }

    fun extractIg(html: String): String? =
        igRegex1.find(html)?.groupValues?.get(1) ?: igRegex2.find(html)?.groupValues?.get(1)

    fun parseSearchReport(body: String): SearchReportResult? {
        val match = reportActivityRegex.find(body) ?: return null
        return runCatching {
            val session = json.parseToJsonElement(match.groupValues[1]).asObj()?.get("RewardsSessionData").asObj()
            SearchReportResult(
                balance = session?.intOrNull("Balance"),
                previousBalance = session?.intOrNull("PreviousBalance")
            )
        }.getOrNull()
    }

    private val dynamicChunkPairRegex = Regex("""\b(\d{2,6}):"([a-f0-9]{12,})"""")
    private val chunkBuilderRegex = Regex("""static/chunks/"\s*\+\s*\w+\s*\+\s*"([-.])"\s*\+\s*\{([\s\S]*?)\}\s*\[""")
    private val chunkBuilderEntryRegex = Regex("""(\d+)\s*:\s*"([a-f0-9]+)"""")
    private val botWarningRegex = Regex("""Fraud_UserWarning_BotScore_UX|botScoreWarning|BotScore""", RegexOption.IGNORE_CASE)

    fun extractChunkPaths(html: String): List<String> =
        chunkPathRegex.findAll(html).map { "/_next/${it.groupValues[1]}" }.distinct().toList()

    fun extractDynamicChunkPaths(jsText: String): List<String> {
        val paths = LinkedHashSet<String>()
        for (m in chunkBuilderRegex.findAll(jsText)) {
            val sep = m.groupValues[1]
            for (entry in chunkBuilderEntryRegex.findAll(m.groupValues[2])) {
                paths.add("/_next/static/chunks/${entry.groupValues[1]}$sep${entry.groupValues[2]}.js")
            }
        }
        for (m in chunkPathRegex.findAll(jsText)) {
            paths.add("/_next/${m.groupValues[1]}")
        }
        for (m in dynamicChunkPairRegex.findAll(jsText)) {
            val id = m.groupValues[1]
            val hash = m.groupValues[2]
            paths.add("/_next/static/chunks/$id-$hash.js")
            paths.add("/_next/static/chunks/$id.$hash.js")
        }
        return paths.toList()
    }

    fun detectBotWarning(viewModel: JsonObject?, rawText: String = ""): String? {
        if (viewModel != null) {
            val flyout = viewModel["flyoutResult"].asObj()
            val sources = listOfNotNull(
                flyout?.get("userWarnings").asArr(),
                flyout?.get("userStatus").asObj()?.get("userWarnings").asArr(),
                viewModel["userInfo"].asObj()?.get("userWarnings").asArr(),
                viewModel["userWarnings"].asArr()
            )
            for (arr in sources) {
                for (el in arr) {
                    val obj = el.asObj() ?: continue
                    val name = obj.strOrEmpty("name").ifBlank { obj.strOrEmpty("type") }
                    if (name.contains("BotScore", ignoreCase = true) ||
                        name.contains("Fraud", ignoreCase = true) ||
                        name.contains("UserWarning", ignoreCase = true)
                    ) {
                        return name.ifBlank { "Fraud_UserWarning_BotScore_UX" }
                    }
                }
            }
        }
        val match = botWarningRegex.find(rawText)
        return match?.value
    }

    fun parseBuildId(html: String): String? =
        buildIdRegex.find(html)?.groupValues?.get(1)

    fun extractActionIds(jsText: String): Map<String, String> {
        val byName = LinkedHashMap<String, String>()
        val process = { matches: Sequence<MatchResult> ->
            for (m in matches) {
                val id = m.groupValues[1]
                val tail = m.groupValues[2]
                // Match PC ActionMetadata.ts: take the LAST valid identifier string literal
                val candidate = stringLiteralRegex.findAll(tail)
                    .map { it.groupValues[1] }
                    .filter { it !in knownNonActionNames && it.length > 3 }
                    .lastOrNull()
                if (candidate != null) {
                    byName[candidate] = id
                }
            }
        }
        process(createServerRefRegex.findAll(jsText))
        process(registerServerRefRegex.findAll(jsText))
        return byName
    }

    fun parseStreakProtectionState(html: String): StreakProtectionState? {
        val onMatch = streakProtectionOnRegex.find(html)
        val daysMatch = streakProtectionDaysRegex.find(html)
        if (onMatch == null && daysMatch == null) return null

        val isOnRaw = onMatch?.groupValues?.drop(1)?.firstOrNull { it.isNotBlank() }
        val isOn = isOnRaw?.equals("true", ignoreCase = true) ?: false
        val daysRaw = daysMatch?.groupValues?.drop(1)?.firstOrNull { it.isNotBlank() }
        val days = daysRaw?.toIntOrNull()
        return StreakProtectionState(isProtectionOn = isOn, remainingDays = days)
    }

    private val questIdRegex = Regex("""/earn/quest/([A-Za-z0-9_\-]+)""")
    private val questOfferIdRegex = Regex("""\\?"offerId\\?"\s*:\s*\\?"([^"\\]+)\\?"[\s\S]{0,600}?\\?"hash\\?"\s*:\s*\\?"([^"\\]+)\\?"""")
    private val rscUnescapeRegex = Regex("""\\"""")

    data class RscOffer(
        val offerId: String,
        val hash: String,
        val activityType: Int,
        val isCompleted: Boolean,
        val isLocked: Boolean
    )

    fun extractQuestParentIds(html: String): List<String> =
        questIdRegex.findAll(html).map { it.groupValues[1] }.distinct().toList()

    fun extractRscOffers(html: String): List<RscOffer> {
        val unescaped = html.replace(rscUnescapeRegex, "\"")
        val seen = LinkedHashMap<String, RscOffer>()
        val offerBlockRegex = Regex(
            """"offerId"\s*:\s*"([^"]+)"([^{}]{0,700}?)"""
        )
        val hashRegex = Regex(""""hash"\s*:\s*"([^"]+)"""")
        val actTypeRegex = Regex(""""activityType"\s*:\s*(\d+)""")
        val completeRegex = Regex(""""isCompleted"\s*:\s*(true|false)|"complete"\s*:\s*(true|false)""")
        val lockedRegex = Regex(""""isLocked"\s*:\s*(true|false)|"exclusiveLockedFeatureStatus"\s*:\s*"locked"""")

        for (match in offerBlockRegex.findAll(unescaped)) {
            val offerId = match.groupValues[1]
            if (offerId.isBlank() || seen.containsKey(offerId)) continue
            val windowEnd = (match.range.first + 900).coerceAtMost(unescaped.length)
            val window = unescaped.substring(match.range.first, windowEnd)
            val hash = hashRegex.find(window)?.groupValues?.get(1).orEmpty()
            if (hash.isBlank()) continue
            val activityType = actTypeRegex.find(window)?.groupValues?.get(1)?.toIntOrNull() ?: 11
            val compMatch = completeRegex.find(window)
            val isCompleted = compMatch?.groupValues?.drop(1)?.firstOrNull { it.isNotBlank() }?.equals("true", true) == true
            val isLocked = lockedRegex.find(window)?.let { m ->
                val v = m.groupValues.getOrNull(1).orEmpty()
                v.isBlank() || v.equals("true", true)
            } == true
            seen[offerId] = RscOffer(offerId, hash, activityType, isCompleted, isLocked)
        }
        // Fallback minimal scan if hash came before/after tightly
        if (seen.isEmpty()) {
            for (m in questOfferIdRegex.findAll(html)) {
                val id = m.groupValues[1]
                val hash = m.groupValues[2]
                if (id.isNotBlank() && hash.isNotBlank() && !seen.containsKey(id)) {
                    seen[id] = RscOffer(id, hash, 11, false, false)
                }
            }
        }
        return seen.values.toList()
    }

    private val pointClaimRegex = Regex(""""pointClaim"\s*:\s*\{[^{}]{0,350}?"points"\s*:\s*(?:"(\d+)"|(\d+))""")
    private val activeLevelNameRegex = Regex(""""activeLevelName"\s*:\s*"([^"]+)"""", RegexOption.IGNORE_CASE)
    private val activeLevelRegex = Regex(""""activeLevel"\s*:\s*"([^"]+)"""", RegexOption.IGNORE_CASE)

    fun extractClaimablePoints(html: String): Int? {
        val unescaped = html.replace(rscUnescapeRegex, "\"")
        val match = pointClaimRegex.findAll(unescaped).lastOrNull() ?: return null
        val raw = match.groupValues.drop(1).firstOrNull { it.isNotBlank() } ?: return null
        return raw.toIntOrNull()
    }

    fun extractProfileTier(viewModel: JsonObject?, rawText: String = ""): String {
        val candidates = mutableListOf<String>()
        if (viewModel != null) {
            val flyout = viewModel["flyoutResult"].asObj()
            val userInfo = viewModel["userInfo"].asObj() ?: flyout?.get("userInfo").asObj()
            val attrs = userInfo?.get("profile").asObj()?.get("attributes").asObj()
            val levelPromo = flyout?.get("levelInfoPromotion").asObj()
            val benefitsPromo = flyout?.get("levelBenefitsPromotion").asObj()
            candidates += listOfNotNull(
                attrs?.strOrEmpty("level"),
                attrs?.strOrEmpty("activeLevelName"),
                attrs?.strOrEmpty("activeLevel"),
                userInfo?.strOrEmpty("level"),
                levelPromo?.strOrEmpty("title"),
                levelPromo?.get("attributes").asObj()?.strOrEmpty("activeLevelName"),
                benefitsPromo?.strOrEmpty("title"),
                benefitsPromo?.get("attributes").asObj()?.strOrEmpty("activeLevelName")
            )
        }
        val unescaped = rawText.replace(rscUnescapeRegex, "\"")
        activeLevelNameRegex.find(unescaped)?.groupValues?.get(1)?.let { candidates += it }
        activeLevelRegex.find(unescaped)?.groupValues?.get(1)?.let { candidates += it }

        for (raw in candidates) {
            val lower = raw.trim().lowercase()
            if (lower.isBlank()) continue
            if (lower.contains("gold") || lower == "level2" || lower == "newlevel2" || lower == "2") {
                return "GOLD"
            }
            if (lower.contains("silver")) return "SILVER"
            if (lower.contains("bronze") || lower == "level1" || lower == "newlevel1" || lower == "1") {
                return "BRONZE"
            }
        }
        return ""
    }

    fun routerStateTree(segment: String): String {
        val tree = """["",{"children":["(nav)",{"children":["$segment",{"children":["__PAGE__",{},null,null,0]},null,null,0]},null,null,0]},null,null,16]"""
        return URLEncoder.encode(tree, "UTF-8")
    }

    fun extractBalance(viewModel: JsonObject?): Int? {
        if (viewModel == null) return null
        val flyout = viewModel["flyoutResult"].asObj()
        val userStatus = flyout?.get("userStatus").asObj()
        val rootUserInfo = viewModel["userInfo"].asObj()
        val flyoutUserInfo = flyout?.get("userInfo").asObj()
        return userStatus?.intOrNull("availablePoints")
            ?: rootUserInfo?.intOrNull("balance")
            ?: flyoutUserInfo?.intOrNull("balance")
            ?: flyoutUserInfo?.intOrNull("availablePoints")
            ?: viewModel.intOrNull("availablePoints")
            ?: viewModel.intOrNull("balance")
    }

    fun extractCounters(viewModel: JsonObject?): JsonObject? {
        if (viewModel == null) return null
        val flyout = viewModel["flyoutResult"].asObj()
        return flyout?.get("userStatus").asObj()?.get("counters").asObj()
            ?: flyout?.get("userInfo").asObj()?.get("counters").asObj()
            ?: viewModel["userInfo"].asObj()?.get("counters").asObj()
            ?: viewModel["userStatus"].asObj()?.get("counters").asObj()
    }

    private val rawEmailFieldRegex = Regex(
        """\\?"(?:email|userEmail|userName|preferred_username|loginHint)\\?"\s*:\s*\\?"([A-Za-z0-9._%+\-]+@[A-Za-z0-9.\-]+\.[A-Za-z]{2,})\\?"""",
        RegexOption.IGNORE_CASE
    )

    fun extractEmail(viewModel: JsonObject?, rawHtml: String = ""): String {
        if (viewModel != null) {
            val flyout = viewModel["flyoutResult"].asObj()
            val userInfo = viewModel["userInfo"].asObj() ?: flyout?.get("userInfo").asObj()
            val profile = userInfo?.get("profile").asObj()
            val candidates = listOf(
                viewModel.strOrEmpty("userName"),
                viewModel.strOrEmpty("email"),
                viewModel.strOrEmpty("userEmail"),
                userInfo?.strOrEmpty("email").orEmpty(),
                userInfo?.strOrEmpty("userName").orEmpty(),
                userInfo?.strOrEmpty("userEmail").orEmpty(),
                profile?.strOrEmpty("email").orEmpty(),
                profile?.strOrEmpty("ru").orEmpty()
            )
            candidates.firstOrNull { emailRegex.matches(it.trim()) }?.trim()?.let { return it }
        }
        return rawEmailFieldRegex.find(rawHtml)?.groupValues?.get(1)?.trim().orEmpty()
    }

    fun extractAccountLocale(viewModel: JsonObject?): Pair<String, String> {
        if (viewModel == null) return "" to ""
        val flyout = viewModel["flyoutResult"].asObj()
        val userInfo = viewModel["userInfo"].asObj() ?: flyout?.get("userInfo").asObj()
        val country = userInfo?.strOrEmpty("rewardsCountry")
            ?.ifBlank { viewModel.strOrEmpty("country") }
            .orEmpty()
            .uppercase()
        val lang = viewModel.strOrEmpty("mkt")
            .ifBlank { viewModel.strOrEmpty("language") }
            .ifBlank { userInfo?.strOrEmpty("language").orEmpty() }
        return country to lang
    }

    fun JsonElement?.asObj(): JsonObject? = this as? JsonObject

    fun JsonElement?.asArr(): JsonArray? = this as? JsonArray

    fun JsonElement?.asPrim(): JsonPrimitive? = this as? JsonPrimitive

    fun JsonObject.strOrEmpty(key: String): String =
        runCatching { this[key].asPrim()?.takeIf { !it.isString || it.content.isNotEmpty() }?.content.orEmpty() }
            .getOrDefault("")

    fun JsonObject.intOrNull(key: String): Int? =
        runCatching { this[key].asPrim()?.let { it.intOrNull ?: it.content.toIntOrNull() } }.getOrNull()

    fun JsonObject.boolOrFalse(key: String): Boolean =
        runCatching { this[key].asPrim()?.booleanOrNull == true }.getOrDefault(false)
}
