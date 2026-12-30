package com.msrewards.mobile

import com.msrewards.mobile.data.engine.BotWarningException
import com.msrewards.mobile.data.engine.RateLimitSafetyException
import com.msrewards.mobile.data.engine.RewardsApiEngine
import com.msrewards.mobile.data.engine.SessionExpiredException
import com.msrewards.mobile.data.model.LogLevel
import com.msrewards.mobile.data.model.SessionData
import com.msrewards.mobile.data.model.TaskConfig
import com.msrewards.mobile.data.model.WebhookConfig
import com.msrewards.mobile.data.network.RefreshedRewardsAuth
import com.msrewards.mobile.data.network.RewardsAuthRefresher
import com.msrewards.mobile.data.network.RewardsHttpClient
import com.msrewards.mobile.data.network.WebhookNotifier
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.net.InetSocketAddress
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class RewardsEngineEndToEndTest {

    private lateinit var server: HttpServer
    private lateinit var baseUrl: String

    // Mutable scenario state per test
    private var pcEarned = 0
    private var pcLimit = 10
    private var mobEarned = 0
    private var mobLimit = 10
    private var balance = 500
    private var dailyDone = false
    private var promoDone = false
    private var streakProtOn = false
    private var questDone = false
    private var checkInDone = false
    private var readProgress = 0
    private var initialBotWarning = false
    private var midRunBotWarning = false
    private var return429OnSearch = false
    private var returnCaptchaOnSearch = false
    private var return401OnFlyout = false
    private var failPromoWithErrorMinusOne = false
    private var cooldownZeroPointsUntilCall = 0
    private var redirectEarnToLogin = false
    private var includeYesterdayCompletedDailySet = false
    private var singularPromoDone = true
    private var claimableBonus = 15
    private var profileTierName = "Bronze"
    private var stallReadToEarn = false
    private val webhookPayloads = CopyOnWriteArrayList<String>()

    private val promoReportCalls = AtomicInteger(0)
    private val searchCalls = AtomicInteger(0)
    private val questReportCalls = AtomicInteger(0)
    private val streakProtCalls = AtomicInteger(0)
    private val checkInCalls = AtomicInteger(0)
    private val readCalls = AtomicInteger(0)
    private val claimAllCalls = AtomicInteger(0)
    private val badCardAttempts = AtomicInteger(0)
    private val zeroPointAttempts = AtomicInteger(0)

    @Before
    fun setUp() {
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        baseUrl = "http://127.0.0.1:${server.address.port}"

        server.createContext("/rewards/panelflyout") { ex ->
            if (ex.requestURI.path.endsWith("/getuserinfo")) {
                respondJson(ex, 200, """{"punchCards":[]}""")
                return@createContext
            }
            if (return401OnFlyout) {
                respondText(ex, 401, "Unauthorized")
                return@createContext
            }
            val warnActive = initialBotWarning || (midRunBotWarning && searchCalls.get() > 0)
            val warningsJson = if (warnActive) """[{"name":"Fraud_UserWarning_BotScore_UX"}]""" else "[]"
            val usFmt = DateTimeFormatter.ofPattern("MM/dd/yyyy", Locale.US)
            val todayKey = LocalDate.now().format(usFmt)
            val yesterdayKey = LocalDate.now().minusDays(1).format(usFmt)
            val dailySetMapJson = if (includeYesterdayCompletedDailySet) {
                """
                    "$yesterdayKey": [
                      { "offerId": "daily_old", "title": "Yesterday Quiz", "pointProgressMax": 30, "complete": true, "hash": "h_old", "activityType": "urlreward" }
                    ],
                    "$todayKey": [
                      { "offerId": "daily_1", "title": "Daily Quiz", "pointProgressMax": 10, "complete": $dailyDone, "hash": "h_daily", "activityType": "urlreward" }
                    ]
                """.trimIndent()
            } else {
                """
                    "$todayKey": [
                      { "offerId": "daily_1", "title": "Daily Quiz", "pointProgressMax": 10, "complete": $dailyDone, "hash": "h_daily", "activityType": "urlreward" }
                    ]
                """.trimIndent()
            }
            val singularPromoJson = if (!singularPromoDone) {
                """
                    ,"dailySurprisePromotion": { "offerId": "surprise_1", "title": "Daily Surprise", "pointProgressMax": 5, "complete": false, "hash": "h_surprise", "activityType": "urlreward" }
                """.trimIndent()
            } else ""
            val html = """
                <html><script>
                window.flyoutViewModel = {
                  "userId": "u-tbk",
                  "channel": "BingFlyout",
                  "partnerId": "BingRewards",
                  "userInfo": { "balance": $balance, "userName": "tbk@outlook.com", "profile": { "attributes": { "level": "$profileTierName" } } },
                  "flyoutResult": {
                    "userWarnings": $warningsJson,
                    "userStatus": {
                      "availablePoints": $balance,
                      "counters": {
                        "PCSearch": [{ "pointProgress": $pcEarned, "pointProgressMax": $pcLimit }],
                        "MobileSearch": [{ "pointProgress": $mobEarned, "pointProgressMax": $mobLimit }],
                        "DailyPoint": [{ "pointProgress": ${pcEarned + mobEarned + (if (dailyDone) 10 else 0)} }]
                      }
                    },
                    "dailySetPromotions": {
                      $dailySetMapJson
                    },
                    "morePromotions": [
                      { "offerId": "promo_1", "title": "Promo One", "pointProgressMax": 10, "complete": $promoDone, "hash": "h_promo", "activityType": "urlreward" },
                      { "offerId": "promo_zero", "title": "Zero Point Promo", "pointProgressMax": 0, "complete": false, "hash": "h_zero", "activityType": "urlreward" },
                      { "offerId": "pointclaim_internal", "title": "PointClaim Card", "pointProgressMax": 10, "complete": false, "hash": "h_bad", "activityType": "urlreward" }
                    ]
                    $singularPromoJson
                  }
                };
                </script></html>
            """.trimIndent()
            respondText(ex, 200, html)
        }

        server.createContext("/msrewards/api/v1/reportactivity") { ex ->
            val body = readBody(ex)
            when {
                body.contains("pointclaim_internal") -> badCardAttempts.incrementAndGet()
                body.contains("promo_zero") -> zeroPointAttempts.incrementAndGet()
                body.contains("daily_1") -> {
                    dailyDone = true
                    balance += 10
                }
                body.contains("surprise_1") -> {
                    singularPromoDone = true
                    balance += 5
                }
                body.contains("promo_1") -> {
                    promoReportCalls.incrementAndGet()
                    if (failPromoWithErrorMinusOne) {
                        respondJson(ex, 200, """{"ErrorDetail":{"ErrorCode":-1,"ErrorMessage":"Invalid state"},"EarnedCredits":0}""")
                        return@createContext
                    }
                    promoDone = true
                    balance += 10
                }
            }
            respondJson(ex, 200, """{"ErrorDetail":{"ErrorCode":0},"EarnedCredits":10}""")
        }

        server.createContext("/login.live.com/oauth20_authorize.srf") { ex ->
            respondText(ex, 200, "<html>Sign in to Microsoft</html>")
        }

        server.createContext("/earn") { ex ->
            if (redirectEarnToLogin) {
                ex.responseHeaders.add("Location", "$baseUrl/login.live.com/oauth20_authorize.srf")
                ex.sendResponseHeaders(302, -1)
                ex.close()
                return@createContext
            }
            if (ex.requestMethod.equals("POST", ignoreCase = true)) {
                val action = ex.requestHeaders.getFirst("Next-Action").orEmpty()
                if (action == "a".repeat(40)) {
                    streakProtCalls.incrementAndGet()
                    streakProtOn = true
                } else if (action == "b".repeat(40)) {
                    questReportCalls.incrementAndGet()
                    questDone = true
                    balance += 15
                }
                respondText(ex, 200, "0:{}")
                return@createContext
            }
            if (ex.requestURI.path.startsWith("/earn/quest/")) {
                val qHtml = """
                    <html><script>self.__next_f.push([1,"{\"offerId\":\"quest_child_1\",\"hash\":\"qh1\",\"activityType\":11,\"isCompleted\":$questDone,\"isLocked\":false}"])</script></html>
                """.trimIndent()
                respondText(ex, 200, qHtml)
                return@createContext
            }
            val earnHtml = """
                <html>
                  <a href="/earn/quest/Quest_1">Quest</a>
                  <script src="/_next/static/chunks/main-123.js"></script>
                  <script>
                    {"buildId":"build-tbk","isStreakProtectionEnabled":$streakProtOn,"remainingDays":5}
                  </script>
                </html>
            """.trimIndent()
            respondText(ex, 200, earnHtml)
        }

        server.createContext("/_next/static/chunks/main-123.js") { ex ->
            val js = """
                const c = {99:"deadbeef123456"};
                const a1 = createServerReference("${"a".repeat(40)}", callServer, "ignoreMe", "reportSetStreakProtection");
            """.trimIndent()
            respondText(ex, 200, js)
        }

        server.createContext("/_next/static/chunks/99-deadbeef123456.js") { ex ->
            val js = """
                const a2 = createServerReference("${"b".repeat(40)}", callServer, "helper", "reportActivity");
            """.trimIndent()
            respondText(ex, 200, js)
        }

        server.createContext("/dashboard") { ex ->
            if (ex.requestMethod.equals("POST", ignoreCase = true)) {
                claimAllCalls.incrementAndGet()
                balance += claimableBonus
                claimableBonus = 0
                respondText(ex, 200, "0:{}")
                return@createContext
            }
            val dashHtml = """
                <html><script>
                const c = createServerReference("${"c".repeat(40)}", callServer, "reportClaimAllPoints");
                self.__next_f.push([1,"{\"pointClaim\":{\"points\":$claimableBonus}}"]);
                </script></html>
            """.trimIndent()
            respondText(ex, 200, dashHtml)
        }

        server.createContext("/dapi/me") { ex ->
            val path = ex.requestURI.path
            val query = ex.requestURI.query.orEmpty()
            if (path.endsWith("/activities")) {
                val body = readBody(ex)
                if (body.contains("\"type\":103")) {
                    checkInCalls.incrementAndGet()
                    checkInDone = true
                    balance += 5
                } else if (body.contains("\"type\":101")) {
                    readCalls.incrementAndGet()
                    if (!stallReadToEarn) {
                        readProgress = (readProgress + 10).coerceAtMost(30)
                        balance += 10
                    }
                }
                respondJson(ex, 200, """{"response":{"balance":$balance}}""")
                return@createContext
            }
            if (query.contains("channel=SAIOS")) {
                respondJson(
                    ex,
                    200,
                    """{"response":{"balance":$balance,"promotions":[{"attributes":{"type":"checkin","complete":"$checkInDone"}}]}}"""
                )
            } else {
                val readDone = readProgress >= 30
                respondJson(
                    ex,
                    200,
                    """{"response":{"balance":$balance,"promotions":[{"attributes":{"type":"msnreadearn","offerid":"read_1","pointprogress":"$readProgress","pointmax":"30","complete":"$readDone"}}]}}"""
                )
            }
        }

        server.createContext("/search") { ex ->
            if (return429OnSearch) {
                respondText(ex, 429, "Too Many Requests")
                return@createContext
            }
            if (returnCaptchaOnSearch) {
                respondText(ex, 200, "<html>Please solve captcha to continue</html>")
                return@createContext
            }
            searchCalls.incrementAndGet()
            val ig = "0123456789ABCDEF0123456789ABCDEF"
            respondText(ex, 200, """<html><script>var _G={IG:"$ig"};</script></html>""")
        }

        server.createContext("/webhook/discord") { ex ->
            webhookPayloads.add(readBody(ex))
            respondText(ex, 204, "")
        }

        server.createContext("/rewardsapp/reportActivity") { ex ->
            val ua = ex.requestHeaders.getFirst("User-Agent").orEmpty()
            val prev = balance
            if (searchCalls.get() > cooldownZeroPointsUntilCall) {
                if (ua.contains("Android", ignoreCase = true) && mobEarned < mobLimit) {
                    mobEarned += 5
                    balance += 5
                } else if (!ua.contains("Android", ignoreCase = true) && pcEarned < pcLimit) {
                    pcEarned += 5
                    balance += 5
                }
            }
            respondText(
                ex,
                200,
                """ModernRewards.ReportActivity({"RewardsSessionData":{"Balance":$balance,"PreviousBalance":$prev}});"""
            )
        }

        server.start()
    }

    @After
    fun tearDown() {
        server.stop(0)
    }

    private fun buildEngine(
        logs: MutableList<Pair<LogLevel, String>> = CopyOnWriteArrayList(),
        rewardsAuthRefresher: RewardsAuthRefresher? = null,
        onLiveCookiesUpdated: (String) -> Unit = {},
        onRewardsAuthRequired: () -> Unit = {}
    ): RewardsApiEngine {
        return RewardsApiEngine(
            http = RewardsHttpClient(bingCookies = "_U=valid", rewardsCookies = "_U=valid"),
            log = { level, tag, msg -> logs.add(level to "[$tag] $msg") },
            onStatusUpdate = {},
            onSummaryUpdate = {},
            onSessionUpdated = { _, _, _, _, _ -> },
            rewardsAuthRefresher = rewardsAuthRefresher,
            onLiveCookiesUpdated = onLiveCookiesUpdated,
            onRewardsAuthRequired = onRewardsAuthRequired,
            bingOrigin = baseUrl,
            rewardsOrigin = baseUrl,
            platformOrigin = baseUrl,
            pacingScaleMs = 0.0
        )
    }

    @Test
    fun fullEndToEndRun_collectsAllTasksAndSkipsBadCards() = runTest {
        pcLimit = 30
        mobLimit = 20
        val logs = CopyOnWriteArrayList<Pair<LogLevel, String>>()
        val engine = buildEngine(logs)
        val config = TaskConfig(
            doDesktopSearch = true,
            doMobileSearch = true,
            doDailySet = true,
            doMorePromotions = true,
            doPunchCards = true,
            doStreakProtection = true,
            doDailyCheckIn = true,
            doReadToEarn = true,
            stopOnBotWarning = true,
            skipNonPointTasks = true
        )
        val session = SessionData(bingCookies = "_U=ok", mobileAccessToken = "tok-123")

        val summary = engine.runAll(session, config)

        assertEquals("tbk@outlook.com", summary.email)
        assertTrue("Expected streak protection enabled", streakProtOn)
        assertEquals(1, streakProtCalls.get())
        assertTrue("Expected Daily Set completed", dailyDone)
        assertTrue("Expected More Promotions completed", promoDone)
        assertTrue("Expected Quest completed via dynamic chunk BFS", questDone)
        assertEquals(1, questReportCalls.get())
        assertEquals(1, claimAllCalls.get())
        assertTrue("Expected Daily Check-In completed", checkInDone)
        assertEquals(1, checkInCalls.get())
        assertEquals(30, readProgress)
        assertEquals(3, readCalls.get())
        assertEquals(30, summary.desktopEarned)
        assertEquals(20, summary.mobileEarned)
        assertEquals(0, badCardAttempts.get())
        assertEquals(0, zeroPointAttempts.get())
        assertTrue(summary.points > 500)
        assertEquals("", summary.dailyTargetWarning)
        assertTrue(logs.any { it.second.contains("Double-check confirmed:") })
    }

    @Test
    fun botWarningOnInitialCheck_stopsImmediatelyBeforeAnyTasks() = runTest {
        initialBotWarning = true
        val engine = buildEngine()
        var threw = false
        try {
            engine.runAll(SessionData(bingCookies = "_U=ok"), TaskConfig())
        } catch (_: BotWarningException) {
            threw = true
        }
        assertTrue("Expected BotWarningException", threw)
        assertEquals(0, searchCalls.get())
        assertEquals(0, promoReportCalls.get())
    }

    @Test
    fun botWarningMidRun_stopsDuringSearchLoop() = runTest {
        midRunBotWarning = true
        pcLimit = 50
        val engine = buildEngine()
        var threw = false
        try {
            engine.runAll(
                SessionData(bingCookies = "_U=ok"),
                TaskConfig(
                    doDailySet = false,
                    doMorePromotions = false,
                    doPunchCards = false,
                    doStreakProtection = false,
                    doDailyCheckIn = false,
                    doReadToEarn = false,
                    doMobileSearch = false
                )
            )
        } catch (_: BotWarningException) {
            threw = true
        }
        assertTrue("Expected mid-run BotWarningException", threw)
        assertTrue("Should stop early instead of hitting all searches", searchCalls.get() <= 4)
    }

    @Test
    fun rateLimit429AndCaptcha_stopSearchesSafely() = runTest {
        return429OnSearch = true
        val engine = buildEngine()
        val searchOnlyConfig = TaskConfig(
            doDailySet = false,
            doMorePromotions = false,
            doPunchCards = false,
            doStreakProtection = false,
            doDailyCheckIn = false,
            doReadToEarn = false,
            doMobileSearch = false
        )

        var threw429 = false
        try {
            engine.runAll(SessionData(bingCookies = "_U=ok"), searchOnlyConfig)
        } catch (_: RateLimitSafetyException) {
            threw429 = true
        }
        assertTrue("Expected RateLimitSafetyException on HTTP 429", threw429)

        return429OnSearch = false
        returnCaptchaOnSearch = true
        var threwCaptcha = false
        try {
            engine.runAll(SessionData(bingCookies = "_U=ok"), searchOnlyConfig)
        } catch (_: RateLimitSafetyException) {
            threwCaptcha = true
        }
        assertTrue("Expected RateLimitSafetyException on CAPTCHA", threwCaptcha)
    }

    @Test
    fun failedCardErrorMinusOne_isNotRetriedOnVerificationPass() = runTest {
        failPromoWithErrorMinusOne = true
        val engine = buildEngine()
        engine.runAll(
            SessionData(bingCookies = "_U=ok"),
            TaskConfig(
                doDesktopSearch = false,
                doMobileSearch = false,
                doDailySet = false,
                doPunchCards = false,
                doStreakProtection = false,
                doDailyCheckIn = false,
                doReadToEarn = false,
                doMorePromotions = true
            )
        )
        assertEquals("Failing card should only be attempted once per run", 1, promoReportCalls.get())
    }

    @Test
    fun unauthorizedFlyout_throwsSessionExpired() = runTest {
        return401OnFlyout = true
        val engine = buildEngine()
        var threw = false
        try {
            engine.runAll(SessionData(bingCookies = "_U=expired"), TaskConfig())
        } catch (_: SessionExpiredException) {
            threw = true
        }
        assertTrue("Expected SessionExpiredException on 401", threw)
    }

    @Test
    fun cooldownAutoResume_pausesAndContinuesAfterStagnantSearches() = runTest {
        cooldownZeroPointsUntilCall = 4
        val logs = CopyOnWriteArrayList<Pair<LogLevel, String>>()
        val engine = buildEngine(logs)
        val summary = engine.runAll(
            SessionData(bingCookies = "_U=ok"),
            TaskConfig(
                doDailySet = false,
                doMorePromotions = false,
                doPunchCards = false,
                doStreakProtection = false,
                doDailyCheckIn = false,
                doReadToEarn = false,
                doMobileSearch = false,
                cooldownAutoResume = true
            )
        )
        assertEquals(10, summary.desktopEarned)
        assertTrue(logs.any { it.second.contains("cooldown", ignoreCase = true) })
    }

    @Test
    fun hasPendingWork_detectsLiveResetTasks_andSkipsOnlyWhenAllComplete() = runTest {
        pcEarned = 10
        pcLimit = 10
        mobEarned = 10
        mobLimit = 10
        dailyDone = true
        promoDone = true
        checkInDone = true
        readProgress = 0

        val engine = buildEngine()
        val session = SessionData(bingCookies = "_U=ok", mobileAccessToken = "tok-123")
        val config = TaskConfig(
            doDesktopSearch = true,
            doMobileSearch = true,
            doDailySet = true,
            doMorePromotions = true,
            doPunchCards = false,
            doDailyCheckIn = true,
            doReadToEarn = true
        )

        assertTrue("Expected pending work when Read to Earn is 0/30", engine.hasPendingWork(session, config))

        readProgress = 30
        assertFalse("Expected no pending work when all tasks are complete", engine.hasPendingWork(session, config))

        dailyDone = false
        assertTrue("Expected pending work when Daily Set resets", engine.hasPendingWork(session, config))
    }

    @Test
    fun earnLoginRedirect_triggersAuthRefresherAndRecovers() = runTest {
        pcEarned = 10
        mobEarned = 10
        dailyDone = true
        promoDone = true
        checkInDone = true
        readProgress = 30
        redirectEarnToLogin = true

        var refreshCalls = 0
        var savedLive = ""
        val refresher = object : RewardsAuthRefresher {
            override suspend fun refreshRewardsSession(
                targetUrl: String,
                bingCookies: String,
                rewardsCookies: String,
                liveCookies: String,
                userAgent: String,
                expectedEmail: String
            ): RefreshedRewardsAuth {
                refreshCalls++
                redirectEarnToLogin = false
                return RefreshedRewardsAuth(
                    bingCookies = "_U=ok",
                    rewardsCookies = "rw=fresh",
                    liveCookies = "MSPAuth=fresh",
                    html = "",
                    finalUrl = "$baseUrl/earn"
                )
            }
        }

        val engine = buildEngine(
            rewardsAuthRefresher = refresher,
            onLiveCookiesUpdated = { savedLive = it }
        )
        engine.runAll(
            SessionData(bingCookies = "_U=ok"),
            TaskConfig(
                doDesktopSearch = false,
                doMobileSearch = false,
                doDailySet = false,
                doMorePromotions = false,
                doDailyCheckIn = false,
                doReadToEarn = false,
                doPunchCards = true,
                doStreakProtection = true
            )
        )

        assertEquals(1, refreshCalls)
        assertTrue(savedLive.contains("MSPAuth=fresh"))
        assertTrue("Expected streak protection enabled after refresh", streakProtOn)
        assertTrue("Expected quest completed after refresh", questDone)
    }

    @Test
    fun earnLoginRedirect_withoutRefresher_logsAuthWarningInsteadOfScanningChunks() = runTest {
        redirectEarnToLogin = true
        val logs = CopyOnWriteArrayList<Pair<LogLevel, String>>()
        var authRequiredCalled = false
        val engine = buildEngine(
            logs = logs,
            rewardsAuthRefresher = null,
            onRewardsAuthRequired = { authRequiredCalled = true }
        )

        engine.runAll(
            SessionData(bingCookies = "_U=ok"),
            TaskConfig(
                doDesktopSearch = false,
                doMobileSearch = false,
                doDailySet = false,
                doMorePromotions = false,
                doDailyCheckIn = false,
                doReadToEarn = false,
                doPunchCards = true,
                doStreakProtection = true
            )
        )

        assertTrue(authRequiredCalled)
        assertTrue(logs.any { it.second.contains("Rewards /earn redirected to login") })
        assertFalse(logs.any { it.second.contains("Scanned 0 chunks") })
    }

    @Test
    fun newDayMultiDateDailySet_singularPromoAndDailyMinChecksWork() = runTest {
        includeYesterdayCompletedDailySet = true
        singularPromoDone = false
        dailyDone = false
        promoDone = true
        pcEarned = 15
        pcLimit = 15
        mobLimit = 0
        readProgress = 30
        checkInDone = true
        profileTierName = "Gold"

        val logs = CopyOnWriteArrayList<Pair<LogLevel, String>>()
        val engine = buildEngine(logs)
        val summary = engine.runAll(
            SessionData(bingCookies = "_U=ok", mobileAccessToken = "tok-123"),
            TaskConfig(
                doDesktopSearch = true,
                doMobileSearch = false,
                doDailySet = true,
                doMorePromotions = true,
                doPunchCards = true,
                doStreakProtection = false,
                doDailyCheckIn = false,
                doReadToEarn = true,
                profileTier = "AUTO"
            )
        )

        assertTrue("Expected today's Daily Set completed even when yesterday was in map", dailyDone)
        assertTrue("Expected singular dailySurprisePromotion completed", singularPromoDone)
        assertEquals("GOLD", summary.accountTier)
        assertEquals(55, summary.dailyMinTarget)
        assertEquals("", summary.dailyTargetWarning)

        // When user explicitly locks profileTier="GOLD", enforces 120 minimum and warns if below
        val strictSummary = engine.runAll(
            SessionData(bingCookies = "_U=ok", mobileAccessToken = "tok-123"),
            TaskConfig(
                doDesktopSearch = true,
                doMobileSearch = false,
                doDailySet = true,
                doMorePromotions = true,
                doPunchCards = true,
                doStreakProtection = false,
                doDailyCheckIn = false,
                doReadToEarn = true,
                profileTier = "GOLD"
            )
        )
        assertEquals(120, strictSummary.dailyMinTarget)
        assertTrue("Expected warning when explicit Gold 120 target not reached", strictSummary.dailyTargetWarning.contains("120"))
        assertTrue(logs.any { it.second.contains("below GOLD target") })
    }

    @Test
    fun newAccountWithStalledSearchAndRead_doesNotLoopOrHang() = runTest {
        cooldownZeroPointsUntilCall = 100
        stallReadToEarn = true
        pcEarned = 0
        pcLimit = 15
        dailyDone = true
        promoDone = true
        checkInDone = true
        readProgress = 0
        val engine = buildEngine()

        val summary = engine.runAll(
            SessionData(bingCookies = "_U=ok", mobileAccessToken = "tok-123"),
            TaskConfig(
                doDailySet = false,
                doMorePromotions = false,
                doPunchCards = false,
                doStreakProtection = false,
                doDailyCheckIn = false,
                doReadToEarn = true,
                doMobileSearch = false,
                doDesktopSearch = true,
                cooldownAutoResume = true
            )
        )

        assertEquals(0, summary.desktopEarned)
        assertEquals(0, summary.readToEarnEarned)
        // 4 before single cooldown + 6 stagnant = 10; verification passes must NOT re-run search
        assertEquals(10, searchCalls.get())
        // 3 stagnant reads; verification passes must NOT re-run stalled Read to Earn
        assertEquals(3, readCalls.get())
    }

    @Test
    fun webhookNotifier_deliversDiscordAlert() = runTest {
        val errors = WebhookNotifier().notify(
            WebhookConfig(discordEnabled = true, discordUrl = "$baseUrl/webhook/discord"),
            "Test Title",
            "Earned +50 pts"
        )
        assertTrue(errors.isEmpty())
        assertEquals(1, webhookPayloads.size)
        assertTrue(webhookPayloads[0].contains("Earned +50 pts"))
    }

    private fun respondText(ex: HttpExchange, code: Int, text: String) {
        val bytes = text.toByteArray(Charsets.UTF_8)
        ex.responseHeaders.add("Content-Type", "text/html; charset=utf-8")
        ex.sendResponseHeaders(code, bytes.size.toLong())
        ex.responseBody.use { it.write(bytes) }
    }

    private fun respondJson(ex: HttpExchange, code: Int, json: String) {
        val bytes = json.toByteArray(Charsets.UTF_8)
        ex.responseHeaders.add("Content-Type", "application/json; charset=utf-8")
        ex.sendResponseHeaders(code, bytes.size.toLong())
        ex.responseBody.use { it.write(bytes) }
    }

    private fun readBody(ex: HttpExchange): String =
        ex.requestBody.bufferedReader(Charsets.UTF_8).readText()
}
