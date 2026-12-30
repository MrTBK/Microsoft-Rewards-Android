package com.msrewards.mobile.data.engine

import com.msrewards.mobile.data.engine.RewardsParsers.asArr
import com.msrewards.mobile.data.engine.RewardsParsers.asObj
import com.msrewards.mobile.data.engine.RewardsParsers.boolOrFalse
import com.msrewards.mobile.data.engine.RewardsParsers.intOrNull
import com.msrewards.mobile.data.engine.RewardsParsers.strOrEmpty
import com.msrewards.mobile.data.model.AccountSummary
import com.msrewards.mobile.data.model.FlyoutCard
import com.msrewards.mobile.data.model.LogLevel
import com.msrewards.mobile.data.model.PunchCardInfo
import com.msrewards.mobile.data.model.SessionData
import com.msrewards.mobile.data.model.TaskConfig
import com.msrewards.mobile.data.network.HttpResult
import com.msrewards.mobile.data.network.HttpSearchPageFetcher
import com.msrewards.mobile.data.network.QueryProvider
import com.msrewards.mobile.data.network.RewardsAuthRefresher
import com.msrewards.mobile.data.network.RewardsHttpClient
import com.msrewards.mobile.data.network.SearchPageFetcher
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.net.URLEncoder
import java.security.SecureRandom
import java.time.LocalDate
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.UUID
import kotlin.random.Random

class SessionExpiredException(message: String) : IllegalStateException(message)
class BotWarningException(val warning: String) : IllegalStateException("Safety stop: Microsoft bot warning detected ($warning)")
class RateLimitSafetyException(message: String) : IllegalStateException(message)

class RewardsApiEngine(
    private val http: RewardsHttpClient,
    private val log: (LogLevel, String, String) -> Unit,
    private val onStatusUpdate: (String) -> Unit,
    private val onSummaryUpdate: (AccountSummary) -> Unit,
    private val onSessionUpdated: (bingCookies: String, rewardsCookies: String, accessToken: String, refreshToken: String, email: String) -> Unit,
    private val searchFetcher: SearchPageFetcher = HttpSearchPageFetcher(http),
    private val rewardsAuthRefresher: RewardsAuthRefresher? = null,
    private val onLiveCookiesUpdated: (String) -> Unit = {},
    private val onRewardsAuthRequired: () -> Unit = {},
    private val bingOrigin: String = BING_ORIGIN,
    private val rewardsOrigin: String = REWARDS_ORIGIN,
    private val platformOrigin: String = PLATFORM_ORIGIN,
    private val pacingScaleMs: Double = 1.0
) {

    private val json = Json { ignoreUnknownKeys = true }
    private val queryProvider = QueryProvider(http)
    private val secureRandom = SecureRandom()
    private val failedOfferIds = mutableSetOf<String>()
    private val actionCache = mutableMapOf<String, MutableMap<String, String>>()
    private var rewardsAuthRefreshAttempted = false
    private var rewardsAuthWarningLogged = false
    private var activeEmailHint = ""
    private var activeMobileAccess = ""
    private var activeMobileRefresh = ""
    private var lastDailyPointMax = 0
    private var lastReadEarned = 0
    private var lastReadLimit = 0
    private var readToEarnStalled = false
    private var pcSearchStagnantStopped = false
    private var mobSearchStagnantStopped = false
    private var pcCooldownUsed = false
    private var mobCooldownUsed = false

    data class FlyoutSnapshot(
        val summary: AccountSummary,
        val userId: String,
        val channel: String,
        val partnerId: String,
        val dailySetCards: List<FlyoutCard>,
        val morePromoCards: List<FlyoutCard>,
        val punchCards: List<PunchCardInfo>,
        val botWarning: String? = null,
        val dailyPointMax: Int = 0
    )

    private fun scaledDelayMs(rawMs: Long): Long =
        (rawMs * pacingScaleMs).toLong().coerceAtLeast(0L)

    private fun checkSafetySnapshot(snapshot: FlyoutSnapshot, config: TaskConfig) {
        val warning = snapshot.botWarning ?: return
        log(LogLevel.WARN, "SAFETY", "Microsoft account warning detected: $warning")
        if (config.stopOnBotWarning) {
            throw BotWarningException(warning)
        }
    }

    suspend fun runAll(session: SessionData, config: TaskConfig): AccountSummary {
        failedOfferIds.clear()
        rewardsAuthRefreshAttempted = false
        rewardsAuthWarningLogged = false
        activeEmailHint = session.email
        activeMobileAccess = session.mobileAccessToken
        activeMobileRefresh = session.mobileRefreshToken
        lastDailyPointMax = 0
        lastReadEarned = 0
        lastReadLimit = 0
        readToEarnStalled = false
        pcSearchStagnantStopped = false
        mobSearchStagnantStopped = false
        pcCooldownUsed = false
        mobCooldownUsed = false
        var currentSnapshot = fetchFlyoutSnapshot(session.email, throwOnAuthError = true)
            ?: throw IllegalStateException("Could not reach Microsoft Rewards. Check your internet connection and retry.")

        checkSafetySnapshot(currentSnapshot, config)

        lastDailyPointMax = currentSnapshot.dailyPointMax
        var currentSummary = applyDailyTargetMeta(currentSnapshot.summary, currentSnapshot, config)
        activeEmailHint = currentSummary.email.ifBlank { session.email }
        val startPoints = currentSummary.points
        onSummaryUpdate(currentSummary)

        log(
            LogLevel.INFO,
            "FLOW",
            "Balance: $startPoints pts | PC: ${currentSummary.desktopEarned}/${currentSummary.desktopLimit} | " +
                "Mobile: ${currentSummary.mobileEarned}/${currentSummary.mobileLimit} | " +
                "Daily: ${currentSummary.dailySetDone}/${currentSummary.dailySetTotal} | " +
                "Promos: ${currentSummary.morePromosDone}/${currentSummary.morePromosTotal} | " +
                "MinTarget: ${currentSummary.dailyMinTarget} (${currentSummary.accountTier.ifBlank { "BRONZE" }}) | " +
                "Streak: ${currentSummary.streakCount}d"
        )

        var activeToken = session.mobileAccessToken
        var activeRefresh = session.mobileRefreshToken
        if (activeRefresh.isNotBlank()) {
            val refreshed = OAuthHelper.refreshAccessToken(http, activeRefresh)
            if (refreshed != null) {
                activeToken = refreshed.accessToken
                if (refreshed.refreshToken.isNotBlank()) {
                    activeRefresh = refreshed.refreshToken
                }
                log(LogLevel.INFO, "AUTH", "Silently refreshed mobile OAuth token")
            }
        }
        activeMobileAccess = activeToken
        activeMobileRefresh = activeRefresh

        // Persist updated cookies & detected email so the session stays fresh
        onSessionUpdated(
            http.exportCookies("bing.com").ifBlank { session.bingCookies },
            http.exportCookies("rewards.bing.com").ifBlank { session.rewardsCookies },
            activeToken,
            activeRefresh,
            currentSummary.email.ifBlank { session.email }
        )

        // 1. Streak Protection
        if (config.doStreakProtection) {
            currentCoroutineContext().ensureActive()
            onStatusUpdate("Checking Streak Protection...")
            val sp = ensureStreakProtection()
            if (sp != null) {
                currentSummary = currentSummary.copy(
                    streakProtectionOn = sp.isProtectionOn,
                    streakProtectionDaysLeft = sp.remainingDays
                )
                onSummaryUpdate(currentSummary)
            }
        }

        // 2. Daily Set
        if (config.doDailySet) {
            currentCoroutineContext().ensureActive()
            onStatusUpdate("Running Daily Set...")
            runFlyoutCards(
                tag = "DAILY-SET",
                cards = currentSnapshot.dailySetCards,
                snapshot = currentSnapshot,
                config = config
            )
            fetchFlyoutSnapshot(currentSummary.email)?.let {
                checkSafetySnapshot(it, config)
                currentSnapshot = it
                currentSummary = mergeMeta(it.summary, currentSummary, it, config)
                onSummaryUpdate(currentSummary)
            }
        }

        // 3. More Promotions
        if (config.doMorePromotions) {
            currentCoroutineContext().ensureActive()
            onStatusUpdate("Running More Promotions...")
            runFlyoutCards(
                tag = "MORE-PROMOS",
                cards = currentSnapshot.morePromoCards,
                snapshot = currentSnapshot,
                config = config
            )
            fetchFlyoutSnapshot(currentSummary.email)?.let {
                checkSafetySnapshot(it, config)
                currentSnapshot = it
                currentSummary = mergeMeta(it.summary, currentSummary, it, config)
                onSummaryUpdate(currentSummary)
            }
        }

        // 4. Punchcards
        if (config.doPunchCards) {
            currentCoroutineContext().ensureActive()
            onStatusUpdate("Running Punchcards...")
            runPunchCards(currentSnapshot, config)
            fetchFlyoutSnapshot(currentSummary.email)?.let {
                checkSafetySnapshot(it, config)
                currentSnapshot = it
                currentSummary = mergeMeta(it.summary, currentSummary, it, config)
                onSummaryUpdate(currentSummary)
            }
        }

        // 5. Daily Check-In (mobile app API)
        if (config.doDailyCheckIn) {
            currentCoroutineContext().ensureActive()
            onStatusUpdate("Running Daily Check-In...")
            if (activeToken.isBlank()) {
                log(LogLevel.WARN, "CHECK-IN", "Skipped: mobile OAuth token missing. Use Re-login to enable.")
            } else {
                runDailyCheckIn(activeToken)
            }
        }

        // 6. Read to Earn (mobile app API)
        if (config.doReadToEarn) {
            currentCoroutineContext().ensureActive()
            onStatusUpdate("Running Read to Earn...")
            if (activeToken.isBlank()) {
                log(LogLevel.WARN, "READ", "Skipped: mobile OAuth token missing. Use Re-login to enable.")
            } else {
                val (rEarned, rLimit) = runReadToEarn(activeToken, config)
                lastReadEarned = rEarned
                lastReadLimit = rLimit
                currentSummary = applyDailyTargetMeta(
                    currentSummary.copy(readToEarnEarned = rEarned, readToEarnLimit = rLimit),
                    currentSnapshot,
                    config
                )
                onSummaryUpdate(currentSummary)
            }
        }

        // Prepare query pool once if either search worker is enabled
        val needSearches = config.doDesktopSearch || config.doMobileSearch
        val queries = if (needSearches) {
            onStatusUpdate("Loading trending queries...")
            val loaded = queryProvider.loadQueries(currentSummary.country, currentSummary.language)
            val locLabel = currentSummary.country.ifBlank { "auto" }
            log(LogLevel.INFO, "QUERY", "Loaded ${loaded.size} search queries (locale=$locLabel)")
            loaded
        } else {
            emptyList()
        }

        // 7. Desktop Searches
        if (config.doDesktopSearch && queries.isNotEmpty()) {
            currentCoroutineContext().ensureActive()
            onStatusUpdate("Running desktop searches...")
            pcSearchStagnantStopped = runSearches(
                isMobile = false,
                queries = queries,
                config = config,
                currentSummary = currentSummary
            ) { updated ->
                currentSummary = mergeMeta(updated, currentSummary, currentSnapshot, config)
                onSummaryUpdate(currentSummary)
            }
        }

        // 8. Mobile Searches
        if (config.doMobileSearch && queries.isNotEmpty()) {
            currentCoroutineContext().ensureActive()
            onStatusUpdate("Running mobile searches...")
            mobSearchStagnantStopped = runSearches(
                isMobile = true,
                queries = queries,
                config = config,
                currentSummary = currentSummary
            ) { updated ->
                currentSummary = mergeMeta(updated, currentSummary, currentSnapshot, config)
                onSummaryUpdate(currentSummary)
            }
        }

        // 9. Claim any bonus points unlocked by searches/activities
        if (config.doPunchCards) {
            currentCoroutineContext().ensureActive()
            onStatusUpdate("Checking bonus points...")
            tryClaimBonusPoints()?.let { bonusPts ->
                currentSummary = currentSummary.copy(points = currentSummary.points + bonusPts)
                onSummaryUpdate(currentSummary)
            }
        }

        // Final double-verification & minimum daily target recovery pass
        var verificationPass = 1
        var retriedBelowMinOnce = false
        while (verificationPass <= MAX_VERIFICATION_PASSES) {
            currentCoroutineContext().ensureActive()
            onStatusUpdate("Double-checking remaining points...")
            delay(scaledDelayMs(3000L))
            val verified = fetchFlyoutSnapshot(currentSummary.email) ?: break
            checkSafetySnapshot(verified, config)
            currentSnapshot = verified

            if (config.doReadToEarn && activeToken.isNotBlank()) {
                val readAttrs = fetchPlatformPromo("SAAndroid", "msnreadearn", readEarnHeaders(activeToken))
                    ?.get("attributes").asObj()
                if (readAttrs != null) {
                    lastReadEarned = readAttrs.intOrNull("pointprogress") ?: lastReadEarned
                    lastReadLimit = readAttrs.intOrNull("pointmax") ?: lastReadLimit
                }
            }

            currentSummary = mergeMeta(verified.summary, currentSummary, verified, config)
            onSummaryUpdate(currentSummary)

            val pendingDaily = if (config.doDailySet) {
                verified.dailySetCards.filter { isActionableCard(it, config) }
            } else emptyList()
            val pendingPromos = if (config.doMorePromotions) {
                verified.morePromoCards.filter { isActionableCard(it, config) }
            } else emptyList()
            val pcRemaining = if (config.doDesktopSearch && !pcSearchStagnantStopped) {
                (currentSummary.desktopLimit - currentSummary.desktopEarned).coerceAtLeast(0)
            } else 0
            val mobRemaining = if (config.doMobileSearch && !mobSearchStagnantStopped) {
                (currentSummary.mobileLimit - currentSummary.mobileEarned).coerceAtLeast(0)
            } else 0
            val readPending = config.doReadToEarn && !readToEarnStalled && activeToken.isNotBlank() && lastReadLimit > 0 && lastReadEarned < lastReadLimit
            val checkInPending = if (config.doDailyCheckIn && activeToken.isNotBlank()) {
                val checkInAttrs = fetchPlatformPromo("SAIOS", "checkin", checkInHeaders(activeToken))
                    ?.get("attributes").asObj()
                checkInAttrs != null && !isCheckInCompleteToday(checkInAttrs)
            } else false

            val minTarget = currentSummary.dailyMinTarget
            val belowMinTarget = minTarget > 0 && currentSummary.todayPoints < minTarget
            val anythingLeft = pendingDaily.isNotEmpty() || pendingPromos.isNotEmpty() ||
                pcRemaining > 0 || mobRemaining > 0 || readPending || checkInPending

            if (!anythingLeft && !belowMinTarget) {
                currentSummary = currentSummary.copy(dailyTargetWarning = "")
                onSummaryUpdate(currentSummary)
                log(
                    LogLevel.SUCCESS,
                    "VERIFY",
                    "Double-check confirmed: ${currentSummary.todayPoints}/${minTarget.coerceAtLeast(currentSummary.todayPoints)} pts today (all tasks & bonus checked)"
                )
                break
            }

            if (!anythingLeft && belowMinTarget) {
                if (!retriedBelowMinOnce && verificationPass < MAX_VERIFICATION_PASSES) {
                    retriedBelowMinOnce = true
                    log(
                        LogLevel.WARN,
                        "VERIFY",
                        "Today's points (${currentSummary.todayPoints}/$minTarget) below ${currentSummary.accountTier.ifBlank { "account" }} target; re-checking dashboard, /earn & bonus..."
                    )
                    if (config.doPunchCards) {
                        runPunchCards(verified, config)
                    }
                    verificationPass++
                    continue
                }
                val missingHints = buildList {
                    if (verified.dailySetCards.any { !it.complete }) add("DailySet")
                    if (verified.morePromoCards.any { !it.complete && it.points > 0 }) add("MorePromos")
                    if (config.doDesktopSearch && currentSummary.desktopLimit > currentSummary.desktopEarned) add("PC")
                    if (config.doMobileSearch && currentSummary.mobileLimit > currentSummary.mobileEarned) add("Mobile")
                    if (config.doReadToEarn && lastReadLimit > 0 && lastReadEarned < lastReadLimit) add("Read(${lastReadEarned}/${lastReadLimit})")
                }.joinToString(", ").ifBlank { "check account/region/session" }
                val warnMsg = "Today's points ${currentSummary.todayPoints}/$minTarget pts (${currentSummary.accountTier.ifBlank { "target" }}) | $missingHints"
                currentSummary = currentSummary.copy(dailyTargetWarning = warnMsg)
                onSummaryUpdate(currentSummary)
                log(LogLevel.WARN, "VERIFY", warnMsg)
                break
            }

            if (verificationPass == MAX_VERIFICATION_PASSES) {
                val warnMsg = "Still remaining after verification | Today=${currentSummary.todayPoints}/$minTarget | PC=$pcRemaining | Mob=$mobRemaining | Daily=${pendingDaily.size} | Promos=${pendingPromos.size}"
                currentSummary = currentSummary.copy(dailyTargetWarning = if (belowMinTarget) warnMsg else "")
                onSummaryUpdate(currentSummary)
                log(LogLevel.WARN, "VERIFY", warnMsg)
                break
            }

            log(
                LogLevel.INFO,
                "VERIFY",
                "Found more points (PC=$pcRemaining, Mob=$mobRemaining, Daily=${pendingDaily.size}, Promos=${pendingPromos.size}, Read=$readPending, CheckIn=$checkInPending) — running verification pass"
            )

            if (pendingDaily.isNotEmpty()) {
                onStatusUpdate("Verifying Daily Set...")
                runFlyoutCards("DAILY-SET", pendingDaily, verified, config)
            }
            if (pendingPromos.isNotEmpty()) {
                onStatusUpdate("Verifying More Promotions...")
                runFlyoutCards("MORE-PROMOS", pendingPromos, verified, config)
            }
            if (config.doPunchCards && verificationPass == 1) {
                onStatusUpdate("Verifying Quests & Bonus...")
                runPunchCards(verified, config)
            }
            if (checkInPending) {
                onStatusUpdate("Verifying Daily Check-In...")
                runDailyCheckIn(activeToken)
            }
            if (readPending) {
                onStatusUpdate("Verifying Read to Earn...")
                val (rEarned, rLimit) = runReadToEarn(activeToken, config)
                lastReadEarned = rEarned
                lastReadLimit = rLimit
            }
            if (pcRemaining > 0 && queries.isNotEmpty()) {
                onStatusUpdate("Verifying desktop searches ($pcRemaining left)...")
                pcSearchStagnantStopped = runSearches(
                    isMobile = false,
                    queries = queries.shuffled(),
                    config = config,
                    currentSummary = currentSummary
                ) { updated ->
                    currentSummary = mergeMeta(updated, currentSummary, currentSnapshot, config)
                    onSummaryUpdate(currentSummary)
                }
            }
            if (mobRemaining > 0 && queries.isNotEmpty()) {
                onStatusUpdate("Verifying mobile searches ($mobRemaining left)...")
                mobSearchStagnantStopped = runSearches(
                    isMobile = true,
                    queries = queries.shuffled(),
                    config = config,
                    currentSummary = currentSummary
                ) { updated ->
                    currentSummary = mergeMeta(updated, currentSummary, currentSnapshot, config)
                    onSummaryUpdate(currentSummary)
                }
            }
            verificationPass++
        }

        // Persist updated cookies after all passes
        onSessionUpdated(
            http.exportCookies("bing.com").ifBlank { session.bingCookies },
            if (rewardsAuthWarningLogged) "" else http.exportCookies("rewards.bing.com").ifBlank { session.rewardsCookies },
            activeToken,
            activeRefresh,
            currentSummary.email.ifBlank { session.email }
        )
        if (rewardsAuthWarningLogged) {
            onRewardsAuthRequired()
        }
        val gained = currentSummary.points - startPoints
        log(LogLevel.SUCCESS, "DONE", "Run finished! Balance: ${currentSummary.points} pts (+$gained)")
        return currentSummary
    }

    /**
     * Checks Microsoft's live endpoints (flyout + mobile app API) instead of relying on
     * cached local summaries, so early-morning runs before Daily Set / Read to Earn reset
     * do not cause later scheduled or Run All invocations to skip newly available tasks.
     */
    suspend fun hasPendingWork(session: SessionData, config: TaskConfig): Boolean {
        val snapshot = fetchFlyoutSnapshot(session.email, throwOnAuthError = true) ?: return true
        var summary = applyDailyTargetMeta(snapshot.summary, snapshot, config)

        val pcRemaining = if (config.doDesktopSearch) {
            (summary.desktopLimit - summary.desktopEarned).coerceAtLeast(0)
        } else 0
        val mobRemaining = if (config.doMobileSearch) {
            (summary.mobileLimit - summary.mobileEarned).coerceAtLeast(0)
        } else 0
        val dailyPending = config.doDailySet && snapshot.dailySetCards.any { isActionableCard(it, config) }
        val promosPending = config.doMorePromotions && snapshot.morePromoCards.any { isActionableCard(it, config) }
        val punchPending = config.doPunchCards && snapshot.punchCards.any { card ->
            !card.complete && card.children.any { !it.complete && !it.locked && it.hash.isNotBlank() }
        }
        if (pcRemaining > 0 || mobRemaining > 0 || dailyPending || promosPending || punchPending) {
            onSummaryUpdate(summary)
            return true
        }

        if ((config.doDailyCheckIn || config.doReadToEarn) && session.hasMobileToken) {
            var activeToken = session.mobileAccessToken
            var activeRefresh = session.mobileRefreshToken
            if (activeRefresh.isNotBlank()) {
                val refreshed = OAuthHelper.refreshAccessToken(http, activeRefresh)
                if (refreshed != null) {
                    activeToken = refreshed.accessToken
                    if (refreshed.refreshToken.isNotBlank()) activeRefresh = refreshed.refreshToken
                }
            }
            onSessionUpdated(
                http.exportCookies("bing.com").ifBlank { session.bingCookies },
                http.exportCookies("rewards.bing.com").ifBlank { session.rewardsCookies },
                activeToken,
                activeRefresh,
                summary.email.ifBlank { session.email }
            )
            if (activeToken.isNotBlank()) {
                if (config.doReadToEarn) {
                    val readAttrs = fetchPlatformPromo("SAAndroid", "msnreadearn", readEarnHeaders(activeToken))
                        ?.get("attributes").asObj()
                    if (readAttrs != null) {
                        val rProg = readAttrs.intOrNull("pointprogress") ?: 0
                        val rMax = readAttrs.intOrNull("pointmax") ?: 30
                        summary = summary.copy(
                            readToEarnEarned = rProg,
                            readToEarnLimit = rMax,
                            todayPoints = maxOf(summary.todayPoints, summary.desktopEarned + summary.mobileEarned + snapshot.dailySetCards.filter { it.complete }.sumOf { it.points } + rProg)
                        )
                        if (!isReadToEarnComplete(readAttrs)) {
                            onSummaryUpdate(summary)
                            return true
                        }
                    }
                }
                if (config.doDailyCheckIn) {
                    val checkInAttrs = fetchPlatformPromo("SAIOS", "checkin", checkInHeaders(activeToken))
                        ?.get("attributes").asObj()
                    if (checkInAttrs != null && !isCheckInCompleteToday(checkInAttrs)) {
                        onSummaryUpdate(summary)
                        return true
                    }
                }
            }
        }
        onSummaryUpdate(summary)
        return false
    }

    suspend fun fetchMobileReadProgress(accessToken: String): Pair<Int, Int>? {
        if (accessToken.isBlank()) return null
        val readAttrs = fetchPlatformPromo("SAAndroid", "msnreadearn", readEarnHeaders(accessToken))
            ?.get("attributes").asObj() ?: return null
        val prog = readAttrs.intOrNull("pointprogress") ?: 0
        val max = readAttrs.intOrNull("pointmax") ?: 30
        return prog to max
    }

    suspend fun fetchFlyoutSnapshot(
        emailHint: String = "",
        throwOnAuthError: Boolean = false
    ): FlyoutSnapshot? {
        val cacheBust = System.currentTimeMillis()
        val pageRes = runCatching {
            http.get(
                url = "$bingOrigin$FLYOUT_PAGE_PATH&_t=$cacheBust",
                headers = mapOf(
                    "User-Agent" to RewardsHttpClient.DESKTOP_USER_AGENT,
                    "Referer" to "$bingOrigin/",
                    "Cache-Control" to "no-cache",
                    "Pragma" to "no-cache",
                    "Accept" to "text/html,application/xhtml+xml"
                )
            )
        }.getOrNull() ?: return null

        val redirectedToLogin = pageRes.finalUrl.contains("login.live.com", ignoreCase = true) ||
            pageRes.finalUrl.contains("login.microsoftonline.com", ignoreCase = true)
        if (pageRes.code == 401 || pageRes.code == 403 || redirectedToLogin) {
            if (throwOnAuthError) {
                throw SessionExpiredException("Microsoft session expired. Please re-login for this account.")
            }
            return null
        }

        if (!pageRes.isSuccessful) {
            log(LogLevel.WARN, "DASHBOARD", "Flyout returned HTTP ${pageRes.code}")
            return null
        }

        val viewModel = RewardsParsers.extractFlyoutViewModel(pageRes.body) ?: run {
            val looksSignedOut = pageRes.body.contains("login.live.com", ignoreCase = true) &&
                !pageRes.body.contains("flyoutResult", ignoreCase = true)
            if (looksSignedOut && throwOnAuthError) {
                throw SessionExpiredException("Microsoft session expired. Please re-login for this account.")
            }
            log(LogLevel.WARN, "DASHBOARD", "Could not parse flyoutViewModel")
            return null
        }

        val userId = viewModel.strOrEmpty("userId")
        val channel = viewModel.strOrEmpty("channel").ifBlank { "BingFlyout" }
        val partnerId = viewModel.strOrEmpty("partnerId").ifBlank { "BingRewards" }
        val flyoutResult = viewModel["flyoutResult"].asObj() ?: return null

        val userInfo = viewModel["userInfo"].asObj() ?: flyoutResult["userInfo"].asObj()
        val balance = RewardsParsers.extractBalance(viewModel) ?: 0
        val counters = RewardsParsers.extractCounters(viewModel)

        val pcCounter = firstCounter(counters?.get("pcSearch") ?: counters?.get("PCSearch"))
        var mobileCounter = firstCounter(counters?.get("mobileSearch") ?: counters?.get("MobileSearch"))
        val dailyPointCounter = firstCounter(counters?.get("dailyPoint") ?: counters?.get("DailyPoint"))
        val activityCounter = firstCounter(counters?.get("activityAndQuiz") ?: counters?.get("ActivityAndQuiz"))

        // If desktop flyout omitted MobileSearch, try reading it with a Mobile User-Agent
        if (mobileCounter.second == 0) {
            fetchMobileCounterFallback()?.let { mobileCounter = it }
        }

        val streakCount = userInfo?.get("streak").asObj()?.intOrNull("streakCount")
            ?: flyoutResult["streakBonusPromotions"].asArr()?.firstOrNull().asObj()?.intOrNull("activityProgress")
            ?: flyoutResult["streakPromotion"].asObj()?.intOrNull("activityProgress")
            ?: 0

        val dailyCards = parseDailySetCards(flyoutResult["dailySetPromotions"].asObj())
        val extraArrayKeys = listOf(
            "morePromotions",
            "morePromotionsWithoutPromotionalItems",
            "promotionalItems",
            "highValueActionPromotions",
            "edgeHighValueActionPromotions",
            "exploreOnBingPromotions",
            "exploreOnOutlookPromotions",
            "dailySurpriseL2Promotions",
            "onboardingChecklistPromotions",
            "browseStreakPromotions",
            "impressionPromotions"
        )
        val singularKeys = listOf(
            "promotionalItem",
            "acquisitionPromotion",
            "bingOnboardingPromotion",
            "bingTrialStreakPromotion",
            "dailySurprisePromotion",
            "edgeAcquisitionPromotion",
            "exploreOnBingAnyCardCompletionPromotion",
            "onboardingChecklistBonusPromotion",
            "onboardingPromotion",
            "oneTimeStreakPromotion",
            "partnerGreetingPromotion",
            "searchStreakPromotion"
        )
        val collectedPromos = mutableListOf<FlyoutCard>()
        for (key in extraArrayKeys) {
            collectedPromos += parseCardArray(flyoutResult[key].asArr())
        }
        for (key in singularKeys) {
            flyoutResult[key].asObj()?.let { obj ->
                parseCardObject(obj)?.let { collectedPromos.add(it) }
            }
        }
        val dailyIds = dailyCards.map { it.offerId }.toSet()
        val dedupedMorePromos = collectedPromos
            .filter { it.offerId !in dailyIds && !isNonReportableCard(it) }
            .distinctBy { it.offerId }

        val dailySetEarnedPts = dailyCards.filter { it.complete }.sumOf { it.points }
        val totalTodayPoints = maxOf(
            dailyPointCounter.first,
            pcCounter.first + mobileCounter.first + maxOf(activityCounter.first, dailySetEarnedPts)
        )

        val punchCards = fetchPunchCardsFromUserInfo(flyoutResult)
        val detectedEmail = RewardsParsers.extractEmail(viewModel, pageRes.body).ifBlank { emailHint }
        val (detectedCountry, detectedLang) = RewardsParsers.extractAccountLocale(viewModel)
        val botWarning = RewardsParsers.detectBotWarning(viewModel, pageRes.body)
        val detectedTier = RewardsParsers.extractProfileTier(viewModel, pageRes.body)
        val quotaMin = maxOf(
            dailyPointCounter.second,
            pcCounter.second + mobileCounter.second + dailyCards.sumOf { it.points }
        )
        val defaultMinTarget = resolveDailyMinTarget(detectedTier, dailyPointCounter.second, quotaMin, null)

        return FlyoutSnapshot(
            summary = AccountSummary(
                email = detectedEmail,
                country = detectedCountry,
                language = detectedLang,
                points = balance,
                todayPoints = totalTodayPoints,
                desktopEarned = pcCounter.first,
                desktopLimit = pcCounter.second,
                mobileEarned = mobileCounter.first,
                mobileLimit = mobileCounter.second,
                streakCount = streakCount,
                dailySetDone = dailyCards.count { it.complete },
                dailySetTotal = dailyCards.size,
                morePromosDone = dedupedMorePromos.count { it.complete },
                morePromosTotal = dedupedMorePromos.size,
                punchCardsDone = punchCards.count { it.complete },
                punchCardsTotal = punchCards.size,
                lastUpdatedMs = System.currentTimeMillis(),
                accountTier = detectedTier,
                dailyMinTarget = defaultMinTarget
            ),
            userId = userId,
            channel = channel,
            partnerId = partnerId,
            dailySetCards = dailyCards,
            morePromoCards = dedupedMorePromos,
            punchCards = punchCards,
            botWarning = botWarning,
            dailyPointMax = dailyPointCounter.second
        )
    }

    private fun isNonReportableCard(card: FlyoutCard): Boolean {
        val title = card.title.lowercase()
        val id = card.offerId.lowercase()
        return title == "pointclaim card" ||
            title.contains("se_earning_title") ||
            id.contains("pointclaim") ||
            id.contains("searchandearn") ||
            id.contains("streakprotection") ||
            (id.contains("onboarding") && card.points <= 0)
    }

    private fun isActionableCard(card: FlyoutCard, config: TaskConfig): Boolean =
        !card.complete &&
            !card.locked &&
            card.hash.isNotBlank() &&
            card.offerId !in failedOfferIds &&
            !isNonReportableCard(card) &&
            (!config.skipNonPointTasks || card.points > 0)

    private suspend fun taskDelay(config: TaskConfig) {
        val minMs = config.minTaskDelaySec.coerceAtLeast(10) * 1000L
        val maxMs = config.maxTaskDelaySec.coerceAtLeast(config.minTaskDelaySec) * 1000L
        delay(scaledDelayMs(Random.nextLong(minMs, maxMs + 1)))
    }

    private suspend fun runFlyoutCards(
        tag: String,
        cards: List<FlyoutCard>,
        snapshot: FlyoutSnapshot,
        config: TaskConfig
    ) {
        val pending = cards.filter { isActionableCard(it, config) }
        if (pending.isEmpty()) {
            val done = cards.count { it.complete }
            log(LogLevel.INFO, tag, "No pending offers ($done/${cards.size} complete)")
            return
        }
        log(LogLevel.INFO, tag, "Found ${pending.size} incomplete offer(s)")
        for ((idx, card) in pending.withIndex()) {
            currentCoroutineContext().ensureActive()
            val ok = reportFlyoutCard(card, snapshot, tag)
            if (!ok) failedOfferIds.add(card.offerId)
            if (idx < pending.lastIndex) taskDelay(config)
        }
    }

    private suspend fun runPunchCards(snapshot: FlyoutSnapshot, config: TaskConfig) {
        var reportedAny = 0

        // 1. Legacy flyout punchcards (if returned by Bing flyout/getuserinfo)
        val pendingCards = snapshot.punchCards.filter { !it.complete }
        if (pendingCards.isNotEmpty()) {
            log(LogLevel.INFO, "PUNCHCARD", "Found ${pendingCards.size} flyout punchcard(s)")
            for (punchCard in pendingCards) {
                currentCoroutineContext().ensureActive()
                val pendingChildren = punchCard.children.filter {
                    !it.complete && !it.locked && it.hash.isNotBlank() && it.offerId !in failedOfferIds
                }
                if (pendingChildren.isEmpty()) continue
                log(LogLevel.INFO, "PUNCHCARD", "Solving \"${punchCard.title}\" (${pendingChildren.size} step(s))")
                for (child in pendingChildren) {
                    currentCoroutineContext().ensureActive()
                    if (reportFlyoutCard(child, snapshot, "PUNCHCARD")) {
                        reportedAny++
                    } else {
                        failedOfferIds.add(child.offerId)
                    }
                    taskDelay(config)
                }
            }
        }

        // 2. Modern rewards.bing.com/earn quests & reportable RSC offers
        val earnRes = fetchRewardsPage("$rewardsOrigin/earn")

        if (earnRes != null && earnRes.isSuccessful && !isLoginRedirect(earnRes)) {
            val reportActionId = discoverServerAction(earnRes.body, listOf("reportActivity"))
            val buildId = RewardsParsers.parseBuildId(earnRes.body)

            if (reportActionId != null) {
                val questIds = RewardsParsers.extractQuestParentIds(earnRes.body)
                if (questIds.isNotEmpty()) {
                    log(LogLevel.INFO, "QUEST", "Found ${questIds.size} quest(s) on /earn")
                    for (questId in questIds) {
                        currentCoroutineContext().ensureActive()
                        val questUrl = "$rewardsOrigin/earn/quest/$questId"
                        val qRes = fetchRewardsPage(questUrl, referer = "$rewardsOrigin/earn") ?: continue
                        if (!qRes.isSuccessful || isLoginRedirect(qRes)) continue

                        val children = RewardsParsers.extractRscOffers(qRes.body)
                            .filter { !it.isCompleted && !it.isLocked && it.hash.isNotBlank() && it.offerId !in failedOfferIds }
                        for (child in children) {
                            currentCoroutineContext().ensureActive()
                            if (reportRscOffer(reportActionId, buildId, child, questUrl, "QUEST")) {
                                reportedAny++
                            } else {
                                failedOfferIds.add(child.offerId)
                            }
                            taskDelay(config)
                        }
                    }
                }

                // Also report any other unlocked offers listed directly on /earn
                val earnOffers = RewardsParsers.extractRscOffers(earnRes.body)
                    .filter { !it.isCompleted && !it.isLocked && it.hash.isNotBlank() && it.offerId !in failedOfferIds }
                if (earnOffers.isNotEmpty()) {
                    log(LogLevel.INFO, "OFFERS", "Found ${earnOffers.size} reportable offer(s) on /earn")
                    for (offer in earnOffers) {
                        currentCoroutineContext().ensureActive()
                        if (reportRscOffer(reportActionId, buildId, offer, "$rewardsOrigin/earn", "OFFERS")) {
                            reportedAny++
                        } else {
                            failedOfferIds.add(offer.offerId)
                        }
                        taskDelay(config)
                    }
                }
            } else {
                log(LogLevel.INFO, "QUEST", "No reportActivity action found on /earn (build=${buildId ?: "unknown"})")
            }

            // 3. Try claiming any ready bonus points on /dashboard
            tryClaimBonusPoints()
        }

        if (reportedAny > 0) {
            log(LogLevel.SUCCESS, "PUNCHCARD", "Completed $reportedAny quest/offer step(s)")
        } else if (pendingCards.isEmpty()) {
            log(LogLevel.INFO, "PUNCHCARD", "No reportable punchcards or quests left")
        }
    }

    private suspend fun reportRscOffer(
        actionId: String,
        buildId: String?,
        offer: RewardsParsers.RscOffer,
        url: String,
        tag: String
    ): Boolean {
        val body = """["${offer.hash}",${offer.activityType},{"offerid":"${offer.offerId}","isPromotional":"${'$'}undefined","timezoneOffset":0}]"""
        val headers = buildMap {
            put("User-Agent", RewardsHttpClient.DESKTOP_USER_AGENT)
            put("Accept", "text/x-component")
            put("Cache-Control", "no-cache")
            put("Pragma", "no-cache")
            put("Origin", rewardsOrigin)
            put("Referer", url)
            put("Next-Action", actionId)
            put("Next-Router-State-Tree", RewardsParsers.routerStateTree("earn"))
            if (!buildId.isNullOrBlank()) put("X-Deployment-Id", buildId)
        }
        val res = runCatching {
            http.postRaw(
                url = url,
                content = body,
                contentType = "text/plain;charset=UTF-8",
                headers = headers
            )
        }.getOrNull()

        return if (res != null && res.isSuccessful) {
            log(LogLevel.SUCCESS, tag, "Reported offer ${offer.offerId}")
            true
        } else {
            val reason = res?.let { "HTTP ${it.code} | ${shortSnippet(it.body)}" } ?: "network error"
            log(LogLevel.ERROR, tag, "Offer ${offer.offerId} failed: $reason")
            false
        }
    }

    private suspend fun tryClaimBonusPoints(): Int? {
        val dashRes = fetchRewardsPage("$rewardsOrigin/dashboard", referer = "$rewardsOrigin/earn") ?: return null
        if (!dashRes.isSuccessful || isLoginRedirect(dashRes)) return null
        val claimableBefore = RewardsParsers.extractClaimablePoints(dashRes.body)
        if (claimableBefore == 0) {
            log(LogLevel.INFO, "BONUS", "No claimable bonus points right now (0 pts)")
            return null
        }
        val actionId = discoverServerAction(dashRes.body, listOf("reportClaimAllPoints")) ?: return null
        val buildId = RewardsParsers.parseBuildId(dashRes.body)
        val headers = buildMap {
            put("User-Agent", RewardsHttpClient.DESKTOP_USER_AGENT)
            put("Accept", "text/x-component")
            put("Cache-Control", "no-cache")
            put("Origin", rewardsOrigin)
            put("Referer", "$rewardsOrigin/dashboard")
            put("Next-Action", actionId)
            put("Next-Router-State-Tree", RewardsParsers.routerStateTree("dashboard"))
            if (!buildId.isNullOrBlank()) put("X-Deployment-Id", buildId)
        }
        val res = runCatching {
            http.postRaw(
                url = "$rewardsOrigin/dashboard",
                content = "[]",
                contentType = "text/plain;charset=UTF-8",
                headers = headers
            )
        }.getOrNull()
        if (res != null && res.isSuccessful) {
            val delta = claimableBefore ?: 0
            if (delta > 0) {
                log(LogLevel.SUCCESS, "BONUS", "Claimed bonus points (+$delta pts) on /dashboard")
                return delta
            }
            log(LogLevel.SUCCESS, "BONUS", "Checked/claimed bonus points on /dashboard")
        }
        return null
    }

    private suspend fun reportFlyoutCard(
        card: FlyoutCard,
        snapshot: FlyoutSnapshot,
        tag: String
    ): Boolean {
        if (card.isSearchOnBing && card.destinationUrl.startsWith("http", ignoreCase = true)) {
            runCatching {
                searchFetcher.fetchSearchHtml(
                    card.destinationUrl,
                    http.deviceIdentity.desktopUserAgent,
                    http.exportCookies("bing.com")
                )
            }
        }
        val payload = buildJsonObject {
            put("ActivityType", card.activityType.ifBlank { "bingredirect" })
            put("ActivitySubType", card.promotionSubtype)
            put("OfferId", card.offerId)
            put("Channel", snapshot.channel)
            put("PartnerId", snapshot.partnerId)
            put("UserId", snapshot.userId)
            put("AuthKey", card.hash)
            put("ActivityCount", 1)
        }.toString()

        val res = runCatching {
            http.postJson(
                url = "$bingOrigin/msrewards/api/v1/reportactivity",
                jsonBody = payload,
                headers = mapOf(
                    "User-Agent" to RewardsHttpClient.DESKTOP_USER_AGENT,
                    "Accept" to "*/*",
                    "Origin" to bingOrigin,
                    "Referer" to "$bingOrigin$FLYOUT_PAGE_PATH"
                )
            )
        }.getOrNull()

        return if (res != null && res.isSuccessful) {
            val obj = runCatching { json.parseToJsonElement(res.body).asObj() }.getOrNull()
            val errorDetail = obj?.get("ErrorDetail").asObj()
            val errCode = errorDetail?.intOrNull("ErrorCode") ?: -1
            val errMsg = errorDetail?.strOrEmpty("ErrorMessage").orEmpty()
            val credits = obj?.intOrNull("EarnedCredits") ?: 0
            if (errCode == 0) {
                log(LogLevel.SUCCESS, tag, "Completed \"${card.title}\" (+$credits pts)")
                true
            } else {
                val reason = if (errMsg.isNotBlank()) "msg=$errMsg" else "body=${shortSnippet(res.body)}"
                log(LogLevel.WARN, tag, "\"${card.title}\" (${card.offerId}) failed: errorCode=$errCode | $reason")
                false
            }
        } else {
            val reason = res?.let { "HTTP ${it.code} | ${shortSnippet(it.body)}" } ?: "network error"
            log(LogLevel.ERROR, tag, "Failed \"${card.title}\" (${card.offerId}): $reason")
            false
        }
    }

    private fun isLoginRedirect(res: HttpResult): Boolean =
        res.code == 401 ||
            res.code == 403 ||
            res.finalUrl.contains("login.live.com", ignoreCase = true) ||
            res.finalUrl.contains("login.microsoftonline.com", ignoreCase = true)

    private suspend fun fetchRewardsPage(url: String, referer: String? = null): HttpResult? {
        val headers = buildMap {
            put("User-Agent", http.deviceIdentity.desktopUserAgent)
            put("Accept", "text/html,application/xhtml+xml")
            if (!referer.isNullOrBlank()) put("Referer", referer)
        }
        val res = runCatching { http.get(url = url, headers = headers) }.getOrNull()
        if (res == null || isLoginRedirect(res)) {
            if (!rewardsAuthRefreshAttempted && rewardsAuthRefresher != null) {
                rewardsAuthRefreshAttempted = true
                log(LogLevel.INFO, "AUTH", "Rewards web page redirected to login; refreshing session...")
                val refreshed = rewardsAuthRefresher.refreshRewardsSession(
                    targetUrl = "$rewardsOrigin/earn",
                    bingCookies = http.exportCookies("bing.com"),
                    rewardsCookies = http.exportCookies("rewards.bing.com"),
                    liveCookies = http.exportCookies("login.live.com"),
                    userAgent = http.deviceIdentity.desktopUserAgent,
                    expectedEmail = activeEmailHint
                )
                if (refreshed != null) {
                    http.updateCookies("bing.com", refreshed.bingCookies)
                    http.updateCookies("rewards.bing.com", refreshed.rewardsCookies)
                    http.updateCookies("login.live.com", refreshed.liveCookies)
                    onSessionUpdated(
                        http.exportCookies("bing.com"),
                        http.exportCookies("rewards.bing.com"),
                        activeMobileAccess,
                        activeMobileRefresh,
                        activeEmailHint
                    )
                    onLiveCookiesUpdated(http.exportCookies("login.live.com"))
                    val retry = runCatching { http.get(url = url, headers = headers) }.getOrNull()
                    if (retry != null && retry.isSuccessful && !isLoginRedirect(retry)) {
                        log(LogLevel.SUCCESS, "AUTH", "Refreshed rewards.bing.com web session")
                        return retry
                    }
                    if (url == "$rewardsOrigin/earn" && refreshed.html.isNotBlank() && refreshed.finalUrl.startsWith(rewardsOrigin)) {
                        log(LogLevel.SUCCESS, "AUTH", "Refreshed rewards.bing.com web session")
                        return HttpResult(code = 200, body = refreshed.html, isSuccessful = true, finalUrl = refreshed.finalUrl)
                    }
                }
            }
            if (res != null && isLoginRedirect(res) && !rewardsAuthWarningLogged) {
                rewardsAuthWarningLogged = true
                log(
                    LogLevel.WARN,
                    "AUTH",
                    "Rewards /earn redirected to login (${res.finalUrl.substringBefore('?')}); tap Re-login to re-enable /earn quests & streak shield"
                )
                onRewardsAuthRequired()
            }
        }
        return res
    }

    private suspend fun ensureStreakProtection(): com.msrewards.mobile.data.model.StreakProtectionState? {
        val earnRes = fetchRewardsPage("$rewardsOrigin/earn")

        if (earnRes == null || !earnRes.isSuccessful || isLoginRedirect(earnRes)) {
            if (earnRes == null || !isLoginRedirect(earnRes)) {
                log(LogLevel.WARN, "STREAK-PROT", "Could not load /earn (HTTP ${earnRes?.code ?: "err"})")
            }
            return null
        }

        val state = RewardsParsers.parseStreakProtectionState(earnRes.body)
        if (state?.isProtectionOn == true) {
            val daysText = state.remainingDays?.let { " ($it days left)" }.orEmpty()
            log(LogLevel.SUCCESS, "STREAK-PROT", "Already enabled$daysText")
            return state
        }
        if (state?.remainingDays == 0) {
            log(LogLevel.INFO, "STREAK-PROT", "No protection days remaining; skipping")
            return state
        }

        val actionId = discoverServerAction(earnRes.body, STREAK_ACTION_NAMES, fuzzyContains = listOf("streak", "protect"))
            ?: run {
                val dashRes = fetchRewardsPage("$rewardsOrigin/dashboard", referer = "$rewardsOrigin/earn")
                if (dashRes != null && dashRes.isSuccessful && !isLoginRedirect(dashRes)) {
                    discoverServerAction(dashRes.body, STREAK_ACTION_NAMES, fuzzyContains = listOf("streak", "protect"))
                } else null
            }

        if (actionId == null) {
            log(
                LogLevel.INFO,
                "STREAK-PROT",
                "Streak protection toggle not exposed for this account/layout (finalUrl=${earnRes.finalUrl.substringBefore('?')})"
            )
            return state
        }

        val buildId = RewardsParsers.parseBuildId(earnRes.body)
        val headers = buildMap {
            put("User-Agent", RewardsHttpClient.DESKTOP_USER_AGENT)
            put("Accept", "text/x-component")
            put("Cache-Control", "no-cache")
            put("Pragma", "no-cache")
            put("Origin", rewardsOrigin)
            put("Referer", "$rewardsOrigin/earn")
            put("Next-Action", actionId)
            put("Next-Router-State-Tree", RewardsParsers.routerStateTree("earn"))
            if (!buildId.isNullOrBlank()) put("X-Deployment-Id", buildId)
        }

        val postRes = runCatching {
            http.postRaw(
                url = "$rewardsOrigin/earn",
                content = "[true]",
                contentType = "text/plain;charset=UTF-8",
                headers = headers
            )
        }.getOrNull()

        if (postRes == null || !postRes.isSuccessful) {
            log(LogLevel.WARN, "STREAK-PROT", "Enable request failed (HTTP ${postRes?.code ?: "err"})")
            return state
        }

        // Verify once after a short delay
        delay(scaledDelayMs(1500L))
        val verifyRes = runCatching {
            http.get(
                url = "$rewardsOrigin/earn",
                headers = mapOf("User-Agent" to RewardsHttpClient.DESKTOP_USER_AGENT)
            )
        }.getOrNull()
        val after = verifyRes?.body?.let { RewardsParsers.parseStreakProtectionState(it) }
        if (after?.isProtectionOn == true) {
            log(LogLevel.SUCCESS, "STREAK-PROT", "Streak Protection enabled (${after.remainingDays ?: "?"} days left)")
            return after
        }
        log(LogLevel.INFO, "STREAK-PROT", "Streak Protection enable sent (verification pending)")
        return after ?: state
    }

    private suspend fun discoverServerAction(
        html: String,
        targetNames: List<String>,
        fuzzyContains: List<String> = emptyList()
    ): String? {
        val buildId = RewardsParsers.parseBuildId(html).orEmpty()
        val cached = if (buildId.isNotBlank()) actionCache.getOrPut(buildId) { mutableMapOf() } else mutableMapOf()

        fun matchIn(map: Map<String, String>): String? {
            targetNames.firstOrNull { map.containsKey(it) }?.let { return map[it] }
            if (fuzzyContains.isNotEmpty()) {
                val hit = map.entries.firstOrNull { (k, _) ->
                    val lower = k.lowercase()
                    fuzzyContains.all { token -> lower.contains(token) }
                }
                if (hit != null) return hit.value
            }
            return null
        }

        val inline = RewardsParsers.extractActionIds(html)
        cached.putAll(inline)
        matchIn(cached)?.let { return it }

        val queue = ArrayDeque<String>()
        val visited = mutableSetOf<String>()
        for (path in RewardsParsers.extractChunkPaths(html)) {
            if (visited.add(path)) queue.add(path)
        }

        var scanned = 0
        while (queue.isNotEmpty() && scanned < 96) {
            currentCoroutineContext().ensureActive()
            val path = queue.removeFirst()
            val jsRes = runCatching {
                http.get(
                    url = "$rewardsOrigin$path",
                    headers = mapOf("User-Agent" to RewardsHttpClient.DESKTOP_USER_AGENT)
                )
            }.getOrNull() ?: continue
            scanned++
            if (!jsRes.isSuccessful) continue

            val actions = RewardsParsers.extractActionIds(jsRes.body)
            cached.putAll(actions)
            matchIn(cached)?.let { return it }

            for (child in RewardsParsers.extractDynamicChunkPaths(jsRes.body)) {
                if (visited.size < 160 && visited.add(child)) {
                    queue.add(child)
                }
            }
        }
        log(LogLevel.INFO, "DISCOVERY", "Scanned $scanned chunks (build=${buildId.ifBlank { "?" }}), found ${cached.size} named actions, missing=${targetNames.firstOrNull()}")
        return null
    }

    private suspend fun fetchMobileCounterFallback(): Pair<Int, Int>? {
        val mobRes = runCatching {
            http.get(
                url = "$bingOrigin$FLYOUT_USER_INFO_PATH&_t=${System.currentTimeMillis()}",
                headers = mapOf(
                    "User-Agent" to RewardsHttpClient.MOBILE_USER_AGENT,
                    "Referer" to "$bingOrigin/",
                    "Cache-Control" to "no-cache",
                    "Pragma" to "no-cache",
                    "Accept" to "application/json"
                )
            )
        }.getOrNull() ?: return null
        if (!mobRes.isSuccessful) return null
        val root = runCatching { json.parseToJsonElement(mobRes.body).asObj() }.getOrNull() ?: return null
        val counters = RewardsParsers.extractCounters(root)
            ?: root["dashboard"].asObj()?.get("userStatus").asObj()?.get("counters").asObj()
            ?: return null
        val pair = firstCounter(counters["mobileSearch"] ?: counters["MobileSearch"])
        return if (pair.second > 0 || pair.first > 0) pair else null
    }

    private suspend fun fetchPunchCardsFromUserInfo(flyoutResult: JsonObject): List<PunchCardInfo> {
        val fromFlyout = parsePunchCardArray(flyoutResult["punchCards"].asArr())
        if (fromFlyout.isNotEmpty()) return fromFlyout

        val infoRes = runCatching {
            http.get(
                url = "$bingOrigin$FLYOUT_USER_INFO_PATH&_t=${System.currentTimeMillis()}",
                headers = mapOf(
                    "User-Agent" to RewardsHttpClient.DESKTOP_USER_AGENT,
                    "Referer" to "$bingOrigin$FLYOUT_PAGE_PATH",
                    "Cache-Control" to "no-cache",
                    "Pragma" to "no-cache",
                    "Accept" to "application/json"
                )
            )
        }.getOrNull() ?: return emptyList()

        if (!infoRes.isSuccessful) return emptyList()
        val root = runCatching { json.parseToJsonElement(infoRes.body).asObj() }.getOrNull() ?: return emptyList()
        val arr = root["punchCards"].asArr()
            ?: root["dashboard"].asObj()?.get("punchCards").asArr()
        return parsePunchCardArray(arr)
    }

    private fun parsePunchCardArray(arr: JsonArray?): List<PunchCardInfo> {
        if (arr == null) return emptyList()
        val list = mutableListOf<PunchCardInfo>()
        for (el in arr) {
            val obj = el.asObj() ?: continue
            val parent = obj["parentPromotion"].asObj() ?: continue
            val offerId = parent.strOrEmpty("offerId")
            if (offerId.isBlank()) continue
            val children = parseCardArray(obj["childPromotions"].asArr())
            list.add(
                PunchCardInfo(
                    offerId = offerId,
                    title = parent.strOrEmpty("title").ifBlank { offerId },
                    complete = parent.boolOrFalse("complete") || (children.isNotEmpty() && children.all { it.complete }),
                    pointsMax = parent.intOrNull("pointProgressMax") ?: parent.intOrNull("max") ?: 0,
                    children = children
                )
            )
        }
        return list
    }

    private suspend fun runSearches(
        isMobile: Boolean,
        queries: List<String>,
        config: TaskConfig,
        currentSummary: AccountSummary,
        onProgress: (AccountSummary) -> Unit
    ): Boolean {
        val tag = if (isMobile) "SEARCH-MOB" else "SEARCH-PC"
        val userAgent = if (isMobile) http.deviceIdentity.mobileUserAgent else http.deviceIdentity.desktopUserAgent
        val activeFetcher = if (config.useWebViewSearch) searchFetcher else HttpSearchPageFetcher(http)
        val activeCookies = http.exportCookies("bing.com")

        var summary = fetchFlyoutSnapshot(currentSummary.email)?.summary?.let { mergeMeta(it, currentSummary) }
            ?: currentSummary
        onProgress(summary)

        var remaining = if (isMobile) {
            (summary.mobileLimit - summary.mobileEarned).coerceAtLeast(0)
        } else {
            (summary.desktopLimit - summary.desktopEarned).coerceAtLeast(0)
        }

        if (remaining <= 0) {
            log(LogLevel.INFO, tag, "Quota already complete!")
            return false
        }

        log(LogLevel.INFO, tag, "Remaining quota: $remaining pts (${if (config.useWebViewSearch) "WebView" else "HTTP"})")
        var stagnant = 0
        var performed = 0
        var verifiedEmptyOnce = false
        var verifiedStagnantOnce = false
        var cooldownPausedOnce = if (isMobile) mobCooldownUsed else pcCooldownUsed
        val startIndex = if (isMobile) queries.size / 2 else 0
        val pool = queries.drop(startIndex) + queries.take(startIndex)

        for (query in pool) {
            if (performed >= MAX_SEARCHES) break
            if (remaining <= 0) {
                if (verifiedEmptyOnce) break
                delay(scaledDelayMs(3500L))
                val checkSnap = fetchFlyoutSnapshot(summary.email)
                if (checkSnap != null) {
                    checkSafetySnapshot(checkSnap, config)
                    val check = checkSnap.summary
                    summary = mergeMeta(check, summary)
                    onProgress(summary)
                    val actualRemaining = if (isMobile) {
                        (check.mobileLimit - check.mobileEarned).coerceAtLeast(0)
                    } else {
                        (check.desktopLimit - check.desktopEarned).coerceAtLeast(0)
                    }
                    if (actualRemaining > 0) {
                        log(LogLevel.INFO, tag, "Double-check: still $actualRemaining pts remaining, continuing")
                        remaining = actualRemaining
                        stagnant = 0
                        verifiedEmptyOnce = false
                    } else {
                        verifiedEmptyOnce = true
                        break
                    }
                } else {
                    break
                }
            }
            if (stagnant >= 4 && config.cooldownAutoResume && !cooldownPausedOnce && remaining > 0) {
                cooldownPausedOnce = true
                if (isMobile) mobCooldownUsed = true else pcCooldownUsed = true
                log(LogLevel.INFO, "COOLDOWN", "Bing 15-min search cooldown suspected ($remaining pts left); pausing 15m before resuming...")
                onStatusUpdate("Cooldown pause (15m)...")
                delay(scaledDelayMs(910_000L))
                val afterCooldown = fetchFlyoutSnapshot(summary.email)
                if (afterCooldown != null) {
                    checkSafetySnapshot(afterCooldown, config)
                    summary = mergeMeta(afterCooldown.summary, summary)
                    onProgress(summary)
                    remaining = if (isMobile) {
                        (summary.mobileLimit - summary.mobileEarned).coerceAtLeast(0)
                    } else {
                        (summary.desktopLimit - summary.desktopEarned).coerceAtLeast(0)
                    }
                }
                stagnant = 0
                if (remaining <= 0) break
            }
            if (stagnant >= STAGNANT_LIMIT) {
                if (verifiedStagnantOnce) break
                delay(scaledDelayMs(3500L))
                val checkSnap = fetchFlyoutSnapshot(summary.email)
                if (checkSnap != null) {
                    checkSafetySnapshot(checkSnap, config)
                    val check = checkSnap.summary
                    val actualRemaining = if (isMobile) {
                        (check.mobileLimit - check.mobileEarned).coerceAtLeast(0)
                    } else {
                        (check.desktopLimit - check.desktopEarned).coerceAtLeast(0)
                    }
                    summary = mergeMeta(check, summary)
                    onProgress(summary)
                    if (actualRemaining < remaining && actualRemaining > 0) {
                        log(LogLevel.INFO, tag, "Double-check: progress detected ($actualRemaining left), continuing")
                        remaining = actualRemaining
                        stagnant = 0
                        verifiedStagnantOnce = false
                    } else {
                        verifiedStagnantOnce = true
                        break
                    }
                } else {
                    break
                }
            }
            currentCoroutineContext().ensureActive()

            val cvid = randomHex(16)
            val encodedQ = URLEncoder.encode(query, "UTF-8")
            val searchUrl = "$bingOrigin/search?q=$encodedQ&PC=U531&FORM=ANNTA1&cvid=$cvid"

            onStatusUpdate("${if (isMobile) "Mobile" else "Desktop"} search ${performed + 1}: $query")

            val searchRes = activeFetcher.fetchSearchHtml(searchUrl, userAgent, activeCookies)

            if (searchRes != null && (searchRes.code == 429 || searchRes.code == 403)) {
                log(LogLevel.WARN, "SAFETY", "Bing rate-limit / block detected (HTTP ${searchRes.code}); stopping searches safely")
                if (config.stopOnBotWarning) {
                    throw RateLimitSafetyException("Bing returned HTTP ${searchRes.code} — paused to protect account")
                }
                break
            }

            if (searchRes != null && isChallengePage(searchRes.body)) {
                log(LogLevel.WARN, "SAFETY", "CAPTCHA / verification challenge detected on Bing; stopping searches safely")
                if (config.stopOnBotWarning) {
                    throw RateLimitSafetyException("CAPTCHA / verification challenge detected — paused to protect account")
                }
                break
            }

            val ig = searchRes?.body?.let { RewardsParsers.extractIg(it) }
            if (ig == null) {
                log(LogLevel.WARN, tag, "No IG returned for \"$query\"")
                stagnant++
                delay(scaledDelayMs(4000L))
                continue
            }

            // Simulate natural PC searchResultVisitTime before reporting
            delay(scaledDelayMs(Random.nextLong(5_000L, 12_000L)))

            val reportUrl = "$bingOrigin/rewardsapp/reportActivity?IG=$ig&IID=SERP.5064&q=$encodedQ&FORM=ANNTA1&ajaxreq=1&cvid=$cvid"
            val reportRes = runCatching {
                http.postForm(
                    url = reportUrl,
                    fields = mapOf("url" to searchUrl, "V" to "web"),
                    headers = mapOf(
                        "User-Agent" to userAgent,
                        "Accept" to "*/*",
                        "Origin" to bingOrigin,
                        "Referer" to searchUrl,
                        "X-Requested-With" to "XMLHttpRequest"
                    )
                )
            }.getOrNull()

            if (reportRes != null && (reportRes.code == 429 || reportRes.code == 403)) {
                log(LogLevel.WARN, "SAFETY", "reportActivity rate-limited (HTTP ${reportRes.code}); stopping searches safely")
                if (config.stopOnBotWarning) {
                    throw RateLimitSafetyException("Bing reportActivity returned HTTP ${reportRes.code}")
                }
                break
            }

            performed++

            val prevBalance = summary.points
            val parsed = reportRes?.body?.let { RewardsParsers.parseSearchReport(it) }
            if (parsed?.balance != null) {
                summary = summary.copy(points = parsed.balance)
            }

            val gained = if (parsed?.balance != null && parsed.previousBalance != null) {
                parsed.balance - parsed.previousBalance
            } else {
                summary.points - prevBalance
            }

            if (gained > 0) {
                stagnant = 0
                remaining = (remaining - gained).coerceAtLeast(0)
                if (isMobile) {
                    summary = summary.copy(
                        mobileEarned = (summary.mobileEarned + gained)
                            .coerceAtMost(summary.mobileLimit.coerceAtLeast(summary.mobileEarned + gained))
                    )
                } else {
                    summary = summary.copy(
                        desktopEarned = (summary.desktopEarned + gained)
                            .coerceAtMost(summary.desktopLimit.coerceAtLeast(summary.desktopEarned + gained))
                    )
                }
                onProgress(summary)
                log(LogLevel.SUCCESS, tag, "[$performed] \"$query\" (+$gained pts) | balance=${summary.points}")

                // Periodic mid-run safety check even while earning points
                if (performed % 4 == 0) {
                    fetchFlyoutSnapshot(summary.email)?.let { safetySnap ->
                        checkSafetySnapshot(safetySnap, config)
                        summary = mergeMeta(safetySnap.summary, summary)
                        remaining = if (isMobile) {
                            (summary.mobileLimit - summary.mobileEarned).coerceAtLeast(0)
                        } else {
                            (summary.desktopLimit - summary.desktopEarned).coerceAtLeast(0)
                        }
                        onProgress(summary)
                    }
                }
            } else if (performed % 4 == 0 || performed == 1) {
                fetchFlyoutSnapshot(summary.email)?.let { refreshedSnap ->
                    checkSafetySnapshot(refreshedSnap, config)
                    val refreshed = refreshedSnap.summary
                    val actualRemaining = if (isMobile) {
                        (refreshed.mobileLimit - refreshed.mobileEarned).coerceAtLeast(0)
                    } else {
                        (refreshed.desktopLimit - refreshed.desktopEarned).coerceAtLeast(0)
                    }
                    if (actualRemaining < remaining) stagnant = 0 else stagnant++
                    remaining = actualRemaining
                    summary = mergeMeta(refreshed, summary)
                    onProgress(summary)
                }
                log(LogLevel.INFO, tag, "[$performed] \"$query\" | remaining=$remaining pts")
            } else {
                stagnant++
                log(LogLevel.INFO, tag, "[$performed] \"$query\" (pending, $stagnant/$STAGNANT_LIMIT)")
            }

            if (remaining > 0 && stagnant < STAGNANT_LIMIT) {
                val minMs = config.minSearchDelaySec.coerceAtLeast(15) * 1000L
                val maxMs = config.maxSearchDelaySec.coerceAtLeast(config.minSearchDelaySec + 5) * 1000L
                var waitMs = Random.nextLong(minMs, maxMs + 1)
                // Add an occasional natural breather pause every 8 searches
                if (performed % 8 == 0) {
                    waitMs += Random.nextLong(15_000L, 35_000L)
                }
                delay(scaledDelayMs(waitMs))
            }
        }

        if (stagnant >= STAGNANT_LIMIT) {
            log(LogLevel.WARN, tag, "Stopped after $STAGNANT_LIMIT searches without new points")
            return true
        } else {
            log(LogLevel.SUCCESS, tag, "Finished after $performed searches (remaining=$remaining pts)")
            return false
        }
    }

    private fun checkInHeaders(accessToken: String): Map<String, String> = mapOf(
        "Authorization" to "Bearer $accessToken",
        "Accept" to "*/*",
        "User-Agent" to RewardsHttpClient.APP_IOS_USER_AGENT,
        "X-Rewards-AppId" to "SAIOS/33.4.440603001",
        "X-Rewards-PartnerId" to "startapp",
        "X-Rewards-Flights" to "rwgobig",
        "X-Rewards-Country" to Locale.getDefault().country.ifBlank { "US" },
        "X-Rewards-Language" to Locale.getDefault().language.ifBlank { "en" },
        "X-Rewards-IsMobile" to "true"
    )

    private fun readEarnHeaders(accessToken: String): Map<String, String> = mapOf(
        "Authorization" to "Bearer $accessToken",
        "Accept" to "*/*",
        "User-Agent" to RewardsHttpClient.APP_ANDROID_USER_AGENT,
        "X-Rewards-AppId" to "SAAndroid/31.2.421006001",
        "X-Rewards-PartnerId" to "startapp",
        "X-Rewards-Country" to Locale.getDefault().country.ifBlank { "US" },
        "X-Rewards-Language" to Locale.getDefault().language.ifBlank { "en" },
        "X-Rewards-IsMobile" to "true"
    )

    private suspend fun fetchPlatformPromo(
        channel: String,
        typeSubstr: String,
        headers: Map<String, String>
    ): JsonObject? {
        val dashRes = runCatching {
            http.get("$platformOrigin/dapi/me?channel=$channel&options=613", headers)
        }.getOrNull() ?: return null
        if (!dashRes.isSuccessful) return null
        val promos = runCatching {
            json.parseToJsonElement(dashRes.body).asObj()?.get("response").asObj()?.get("promotions").asArr()
        }.getOrNull() ?: return null
        return promos.firstOrNull { promo ->
            promo.asObj()?.get("attributes").asObj()?.strOrEmpty("type")?.contains(typeSubstr, ignoreCase = true) == true
        }.asObj()
    }

    private fun isCheckInCompleteToday(attrs: JsonObject?): Boolean {
        val alreadyComplete = attrs?.strOrEmpty("complete").equals("true", ignoreCase = true)
        val lastUpdated = attrs?.strOrEmpty("last_updated").orEmpty()
        return alreadyComplete || lastUpdated.startsWith(LocalDate.now().toString())
    }

    private fun isReadToEarnComplete(attrs: JsonObject?): Boolean {
        val prog = attrs?.intOrNull("pointprogress") ?: 0
        val max = attrs?.intOrNull("pointmax") ?: 30
        return attrs?.strOrEmpty("complete").equals("true", ignoreCase = true) || prog >= max
    }

    private suspend fun runDailyCheckIn(accessToken: String) {
        val headers = checkInHeaders(accessToken)
        val dashRes = runCatching {
            http.get("$platformOrigin/dapi/me?channel=SAIOS&options=613", headers)
        }.getOrNull()

        if (dashRes == null || !dashRes.isSuccessful) {
            log(LogLevel.WARN, "CHECK-IN", "Platform dashboard unavailable (HTTP ${dashRes?.code ?: "err"})")
            return
        }

        val promos = runCatching {
            json.parseToJsonElement(dashRes.body).asObj()?.get("response").asObj()?.get("promotions").asArr()
        }.getOrNull() ?: return

        val checkInPromo = promos.firstOrNull { promo ->
            promo.asObj()?.get("attributes").asObj()?.strOrEmpty("type")?.contains("checkin", ignoreCase = true) == true
        }.asObj()

        if (checkInPromo == null) {
            log(LogLevel.INFO, "CHECK-IN", "No Daily Check-In offer available for this account")
            return
        }

        val attrs = checkInPromo["attributes"].asObj()
        if (isCheckInCompleteToday(attrs)) {
            log(LogLevel.INFO, "CHECK-IN", "Daily Check-In already completed today")
            return
        }

        val payload = buildJsonObject {
            put("risk_context", buildJsonObject {})
            put("type", 103)
            put("channel", "SAIOS")
            put("attributes", buildJsonObject {})
            put("id", UUID.randomUUID().toString())
            put("amount", 1)
            put("country", Locale.getDefault().country.ifBlank { "US" })
        }.toString()

        val submitRes = runCatching {
            http.postJson("$platformOrigin/dapi/me/activities", payload, headers)
        }.getOrNull()

        if (submitRes != null && submitRes.isSuccessful) {
            log(LogLevel.SUCCESS, "CHECK-IN", "Daily Check-In submitted!")
        } else {
            val reason = submitRes?.let { "HTTP ${it.code} | ${shortSnippet(it.body)}" } ?: "network error"
            log(LogLevel.ERROR, "CHECK-IN", "Daily Check-In failed: $reason")
        }
    }

    private suspend fun runReadToEarn(accessToken: String, config: TaskConfig): Pair<Int, Int> {
        val headers = readEarnHeaders(accessToken)
        val dashRes = runCatching {
            http.get("$platformOrigin/dapi/me?channel=SAAndroid&options=613", headers)
        }.getOrNull()

        if (dashRes == null || !dashRes.isSuccessful) {
            log(LogLevel.WARN, "READ", "Platform dashboard unavailable (HTTP ${dashRes?.code ?: "err"})")
            return lastReadEarned to lastReadLimit
        }

        val promos = runCatching {
            json.parseToJsonElement(dashRes.body).asObj()?.get("response").asObj()?.get("promotions").asArr()
        }.getOrNull() ?: return lastReadEarned to lastReadLimit

        val readPromo = promos.firstOrNull { promo ->
            promo.asObj()?.get("attributes").asObj()?.strOrEmpty("type")?.contains("msnreadearn", ignoreCase = true) == true
        }.asObj()

        if (readPromo == null) {
            log(LogLevel.INFO, "READ", "No Read to Earn offer available for this account")
            return 0 to 0
        }

        val attrs = readPromo["attributes"].asObj() ?: return lastReadEarned to lastReadLimit
        val offerId = attrs.strOrEmpty("offerid")
        val startProgress = attrs.intOrNull("pointprogress") ?: 0
        val maxPoints = attrs.intOrNull("pointmax") ?: 30
        if (isReadToEarnComplete(attrs)) {
            log(LogLevel.INFO, "READ", "Read to Earn already complete ($startProgress/$maxPoints)")
            return startProgress to maxPoints
        }

        log(LogLevel.INFO, "READ", "Starting Read to Earn ($startProgress/$maxPoints)")
        var completed = 0
        var latestProgress = startProgress
        var stagnantReads = 0
        for (i in 1..12) {
            currentCoroutineContext().ensureActive()
            val payload = buildJsonObject {
                put("id", randomHex(64))
                put("amount", 1)
                put("type", 101)
                put("attributes", buildJsonObject { put("offerid", offerId) })
                put("country", Locale.getDefault().country.ifBlank { "US" })
            }.toString()

            val res = runCatching {
                http.postJson("$platformOrigin/dapi/me/activities", payload, headers)
            }.getOrNull()

            if (res == null || !res.isSuccessful) {
                val reason = res?.let { "HTTP ${it.code} | ${shortSnippet(it.body)}" } ?: "network error"
                log(LogLevel.ERROR, "READ", "Read report $i failed: $reason")
                break
            }
            completed++
            log(LogLevel.SUCCESS, "READ", "Read article $i submitted")

            val checkRes = runCatching {
                http.get("$platformOrigin/dapi/me?channel=SAAndroid&options=613", headers)
            }.getOrNull()
            val updatedPromo = checkRes?.body?.let { body ->
                runCatching {
                    json.parseToJsonElement(body).asObj()?.get("response").asObj()?.get("promotions").asArr()
                        ?.firstOrNull {
                            it.asObj()?.get("attributes").asObj()?.strOrEmpty("offerid") == offerId
                        }.asObj()?.get("attributes").asObj()
                }.getOrNull()
            }
            if (updatedPromo != null) {
                val prog = updatedPromo.intOrNull("pointprogress") ?: 0
                val max = updatedPromo.intOrNull("pointmax") ?: maxPoints
                if (prog > latestProgress) {
                    latestProgress = prog
                    stagnantReads = 0
                } else {
                    stagnantReads++
                }
                if (updatedPromo.strOrEmpty("complete").equals("true", ignoreCase = true) || prog >= max) {
                    log(LogLevel.SUCCESS, "READ", "Read to Earn complete ($prog/$max)!")
                    return prog to max
                }
                if (stagnantReads >= 3) {
                    readToEarnStalled = true
                    log(LogLevel.WARN, "READ", "Read to Earn progress stalled at $latestProgress/$max; stopping early")
                    return latestProgress to max
                }
            }

            val delayMs = Random.nextLong(
                config.minReadDelaySec.coerceAtLeast(15) * 1000L,
                config.maxReadDelaySec.coerceAtLeast(config.minReadDelaySec + 10) * 1000L
            )
            delay(scaledDelayMs(delayMs))
        }
        log(LogLevel.INFO, "READ", "Finished $completed read reports ($latestProgress/$maxPoints)")
        return latestProgress to maxPoints
    }

    private fun parseDailySetCards(dailySetObj: JsonObject?): List<FlyoutCard> {
        if (dailySetObj == null || dailySetObj.isEmpty()) return emptyList()
        val localToday = LocalDate.now()
        val utcToday = LocalDate.now(ZoneOffset.UTC)
        val formats = listOf(
            DateTimeFormatter.ofPattern("MM/dd/yyyy", Locale.US),
            DateTimeFormatter.ofPattern("M/d/yyyy", Locale.US),
            DateTimeFormatter.ISO_LOCAL_DATE
        )
        val parsed = dailySetObj.entries.map { (key, value) ->
            val date = formats.firstNotNullOfOrNull { fmt ->
                runCatching { LocalDate.parse(key.trim(), fmt) }.getOrNull()
            }
            Triple(key, date, value)
        }
        val todayEntry = parsed.firstOrNull { it.second == localToday }
            ?: parsed.firstOrNull { it.second == utcToday }
            ?: parsed.filter { it.second != null }.maxByOrNull { it.second!! }
            ?: parsed.lastOrNull()
            ?: return emptyList()
        val arr = todayEntry.third.asArr() ?: return emptyList()
        return parseCardArray(arr)
    }

    private fun parseCardArray(arr: JsonArray?): List<FlyoutCard> {
        if (arr == null) return emptyList()
        val cards = mutableListOf<FlyoutCard>()
        for (el in arr) {
            val obj = el.asObj() ?: continue
            parseCardObject(obj)?.let { cards.add(it) }
        }
        return cards
    }

    private fun parseCardObject(obj: JsonObject): FlyoutCard? {
        val offerId = obj.strOrEmpty("offerId")
        if (offerId.isBlank()) return null
        if (obj.boolOrFalse("isHidden")) return null
        val lockedStatus = obj.strOrEmpty("exclusiveLockedFeatureStatus")
        val priority = obj.intOrNull("priority") ?: 0
        if (priority < 0 && !lockedStatus.equals("unlocked", ignoreCase = true)) return null
        val attrs = obj["attributes"].asObj()
        if (attrs?.strOrEmpty("promotional").equals("true", ignoreCase = true)) return null

        val points = obj.intOrNull("pointProgressMax") ?: obj.intOrNull("max") ?: 0
        val progress = obj.intOrNull("pointProgress") ?: attrs?.intOrNull("pointprogress") ?: 0
        val complete = obj.boolOrFalse("complete") || (points > 0 && progress >= points)
        val destUrl = obj.strOrEmpty("destinationUrl")
        val subtype = obj.strOrEmpty("promotionSubtype")
        val isSearchOnBing = offerId.contains("exploreonbing", ignoreCase = true) ||
            subtype.contains("exploreonbing", ignoreCase = true) ||
            destUrl.contains("rwAutoFlyout=exb", ignoreCase = true) ||
            attrs?.strOrEmpty("isExploreOnBingTask").equals("true", ignoreCase = true)

        return FlyoutCard(
            offerId = offerId,
            title = obj.strOrEmpty("title").ifBlank { offerId },
            points = points,
            complete = complete,
            hash = obj.strOrEmpty("hash"),
            activityType = obj.strOrEmpty("activityType"),
            promotionSubtype = subtype,
            destinationUrl = destUrl,
            locked = lockedStatus.equals("locked", ignoreCase = true),
            pointProgress = progress,
            isSearchOnBing = isSearchOnBing
        )
    }

    private fun firstCounter(element: JsonElement?): Pair<Int, Int> {
        val obj = when (element) {
            is JsonArray -> element.firstOrNull().asObj()
            is JsonObject -> element
            else -> null
        } ?: return 0 to 0
        return (obj.intOrNull("pointProgress") ?: 0) to (obj.intOrNull("pointProgressMax") ?: 0)
    }

    private fun resolveDailyMinTarget(
        detectedTier: String,
        dailyPointMax: Int,
        quotaTarget: Int,
        config: TaskConfig?
    ): Int {
        return when (config?.profileTier?.uppercase()) {
            "GOLD" -> maxOf(120, quotaTarget)
            "BRONZE" -> maxOf(75, quotaTarget)
            else -> when {
                quotaTarget > 0 -> quotaTarget
                detectedTier.equals("GOLD", ignoreCase = true) || dailyPointMax >= 120 -> maxOf(120, dailyPointMax)
                else -> maxOf(75, dailyPointMax)
            }
        }
    }

    private fun applyDailyTargetMeta(
        summary: AccountSummary,
        snapshot: FlyoutSnapshot?,
        config: TaskConfig
    ): AccountSummary {
        val tier = when (config.profileTier.uppercase()) {
            "GOLD" -> "GOLD"
            "BRONZE" -> "BRONZE"
            else -> summary.accountTier.ifBlank { snapshot?.summary?.accountTier.orEmpty() }
        }
        val dMax = snapshot?.dailyPointMax ?: lastDailyPointMax
        val dailyCards = snapshot?.dailySetCards.orEmpty()
        val dailyEarnedPts = dailyCards.filter { it.complete }.sumOf { it.points }
        val dailyTotalPts = dailyCards.sumOf { it.points }
        val effectiveRead = maxOf(summary.readToEarnEarned, lastReadEarned)
        val effectiveReadLimit = maxOf(summary.readToEarnLimit, lastReadLimit)
        val quotaTarget = maxOf(
            dMax,
            (if (config.doDesktopSearch) summary.desktopLimit else 0) +
                (if (config.doMobileSearch) summary.mobileLimit else 0) +
                (if (config.doDailySet) dailyTotalPts else 0) +
                (if (config.doReadToEarn) effectiveReadLimit else 0)
        )
        val target = resolveDailyMinTarget(tier, dMax, quotaTarget, config)
        val effectiveToday = maxOf(
            summary.todayPoints,
            summary.desktopEarned + summary.mobileEarned + dailyEarnedPts + effectiveRead
        )
        return summary.copy(
            todayPoints = effectiveToday,
            readToEarnEarned = effectiveRead,
            readToEarnLimit = effectiveReadLimit,
            accountTier = tier,
            dailyMinTarget = target
        )
    }

    private fun mergeMeta(
        fresh: AccountSummary,
        previous: AccountSummary,
        snapshot: FlyoutSnapshot? = null,
        config: TaskConfig? = null
    ): AccountSummary {
        val merged = fresh.copy(
            streakProtectionOn = fresh.streakProtectionOn ?: previous.streakProtectionOn,
            streakProtectionDaysLeft = fresh.streakProtectionDaysLeft ?: previous.streakProtectionDaysLeft,
            email = fresh.email.ifBlank { previous.email },
            readToEarnEarned = maxOf(fresh.readToEarnEarned, previous.readToEarnEarned, lastReadEarned),
            readToEarnLimit = maxOf(fresh.readToEarnLimit, previous.readToEarnLimit, lastReadLimit),
            accountTier = fresh.accountTier.ifBlank { previous.accountTier },
            dailyTargetWarning = previous.dailyTargetWarning
        )
        return if (config != null) applyDailyTargetMeta(merged, snapshot, config) else merged
    }

    private fun isChallengePage(html: String): Boolean {
        val lower = html.lowercase()
        return (lower.contains("captcha") || lower.contains("cf-challenge") || lower.contains("are you a robot")) &&
            !lower.contains("\"ig\"")
    }

    private fun shortSnippet(text: String, maxLen: Int = 120): String =
        text.replace(Regex("\\s+"), " ").trim().take(maxLen)

    private fun randomHex(byteCount: Int): String {
        val bytes = ByteArray(byteCount)
        secureRandom.nextBytes(bytes)
        return bytes.joinToString("") { "%02x".format(it) }
    }

    companion object {
        private const val BING_ORIGIN = "https://www.bing.com"
        private const val REWARDS_ORIGIN = "https://rewards.bing.com"
        private const val FLYOUT_PAGE_PATH =
            "/rewards/panelflyout?channel=bingflyout&partnerId=BingRewards&isDarkMode=0&ru=https%3A%2F%2Fwww.bing.com%2F"
        private const val FLYOUT_USER_INFO_PATH =
            "/rewards/panelflyout/getuserinfo?channel=BingFlyout&partnerId=BingRewards"
        private const val PLATFORM_ORIGIN = "https://prod.rewardsplatform.microsoft.com"
        private const val STAGNANT_LIMIT = 6
        private const val MAX_SEARCHES = 60
        private const val MAX_VERIFICATION_PASSES = 3
        private val STREAK_ACTION_NAMES = listOf(
            "reportSetStreakProtection",
            "setStreakProtection",
            "updateStreakProtection",
            "reportEnableStreakProtection",
            "reportToggleStreakProtection",
            "reportStreakProtection"
        )
    }
}
