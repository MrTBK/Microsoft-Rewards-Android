package com.msrewards.mobile

import com.msrewards.mobile.data.engine.RewardsParsers
import com.msrewards.mobile.data.model.AccountProfile
import com.msrewards.mobile.data.model.AccountsVault
import com.msrewards.mobile.data.model.SessionData
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RewardsParsingTest {

    @Test
    fun extractFlyoutViewModel_parsesBalancedJsonAndEmail() {
        val html = """
            <script>
            window.flyoutViewModel = {
              "userId": "u123",
              "userName": "player@outlook.com",
              "flyoutResult": {
                "userInfo": { "balance": 12345 }
              }
            };
            </script>
        """.trimIndent()

        val vm = RewardsParsers.extractFlyoutViewModel(html)
        assertNotNull(vm)
        assertEquals("player@outlook.com", RewardsParsers.extractEmail(vm))
    }

    @Test
    fun extractIg_matchesScriptAndQueryFormats() {
        val ig = "0123456789ABCDEF0123456789ABCDEF"
        assertEquals(ig, RewardsParsers.extractIg("""var _G={IG:"$ig"};"""))
        assertEquals(ig, RewardsParsers.extractIg("""https://www.bing.com/search?q=test&IG=$ig&FORM=ANNTA1"""))
    }

    @Test
    fun parseSearchReport_readsBalances() {
        val body = """
            ModernRewards.ReportActivity({"RewardsSessionData":{"Balance":503,"PreviousBalance":500}});
        """.trimIndent()
        val parsed = RewardsParsers.parseSearchReport(body)
        assertNotNull(parsed)
        assertEquals(503, parsed?.balance)
        assertEquals(500, parsed?.previousBalance)
    }

    @Test
    fun extractActionIds_findsStreakProtectionReference() {
        val id = "a".repeat(40)
        val js = """const ref = (0, r.createServerReference)("$id", r.callServer, void 0, r.findSourceMapURL, "reportSetStreakProtection");"""
        val actions = RewardsParsers.extractActionIds(js)
        assertEquals(id, actions["reportSetStreakProtection"])
    }

    @Test
    fun parseStreakProtectionState_readsEnabledAndDays() {
        val html = """{"isStreakProtectionEnabled":true,"remainingDays":12}"""
        val state = RewardsParsers.parseStreakProtectionState(html)
        assertNotNull(state)
        assertTrue(state!!.isProtectionOn)
        assertEquals(12, state.remainingDays)
    }

    @Test
    fun accountsVault_roundTripsSerialization() {
        val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
        val vault = AccountsVault(
            accounts = listOf(
                AccountProfile(
                    id = "acc-1",
                    label = "Account 1",
                    email = "one@outlook.com",
                    session = SessionData(bingCookies = "_U=abc; MUID=xyz")
                ),
                AccountProfile(
                    id = "acc-2",
                    label = "Account 2",
                    email = "two@outlook.com",
                    session = SessionData(bingCookies = "_U=def")
                )
            ),
            activeAccountId = "acc-2"
        )
        val encoded = json.encodeToString(vault)
        val decoded = json.decodeFromString<AccountsVault>(encoded)
        assertEquals(2, decoded.accounts.size)
        assertEquals("acc-2", decoded.activeAccountId)
        assertTrue(decoded.accounts[0].config.doMorePromotions)
        assertTrue(decoded.accounts[0].config.doPunchCards)
        assertTrue(decoded.accounts[0].config.doStreakProtection)
    }

    @Test
    fun extractBalance_readsUserStatusAndRootUserInfo() {
        val htmlRoot = """
            <script>
            window.flyoutViewModel = {
              "userInfo": { "balance": 9876 },
              "flyoutResult": {
                "userStatus": {
                  "counters": {
                    "PCSearch": [{ "pointProgress": 30, "pointProgressMax": 90 }],
                    "MobileSearch": [{ "pointProgress": 15, "pointProgressMax": 60 }]
                  }
                }
              }
            };
            </script>
        """.trimIndent()
        val vmRoot = RewardsParsers.extractFlyoutViewModel(htmlRoot)
        assertEquals(9876, RewardsParsers.extractBalance(vmRoot))
        assertNotNull(RewardsParsers.extractCounters(vmRoot)?.get("PCSearch"))

        val htmlStatus = """
            <script>
            window.flyoutViewModel = {
              "flyoutResult": {
                "userStatus": { "availablePoints": 5432 }
              }
            };
            </script>
        """.trimIndent()
        val vmStatus = RewardsParsers.extractFlyoutViewModel(htmlStatus)
        assertEquals(5432, RewardsParsers.extractBalance(vmStatus))
    }

    @Test
    fun dailyScheduleHelper_computesNext2pmDelay() {
        val before2pm = java.time.LocalDateTime.of(2026, 12, 27, 13, 0, 0)
        val after2pm = java.time.LocalDateTime.of(2026, 12, 27, 15, 0, 0)
        assertEquals(60 * 60 * 1000L, com.msrewards.mobile.worker.DailyScheduleHelper.computeInitialDelayMs(14, 0, before2pm))
        assertEquals(23 * 60 * 60 * 1000L, com.msrewards.mobile.worker.DailyScheduleHelper.computeInitialDelayMs(14, 0, after2pm))
        assertEquals("2:00 PM", com.msrewards.mobile.worker.DailyScheduleHelper.formatTime(14, 0))
    }

    @Test
    fun extractBalance_handlesExplicitJsonNullFieldsSafely() {
        val html = """
            <script>
            window.flyoutViewModel = {
              "userInfo": null,
              "flyoutResult": {
                "userInfo": null,
                "userStatus": { "availablePoints": 777, "counters": null },
                "streakPromotion": null,
                "morePromotions": null,
                "dailySetPromotions": null
              }
            };
            </script>
        """.trimIndent()
        val vm = RewardsParsers.extractFlyoutViewModel(html)
        assertNotNull(vm)
        assertEquals(777, RewardsParsers.extractBalance(vm))
        assertEquals(null, RewardsParsers.extractCounters(vm))
        assertEquals("", RewardsParsers.extractEmail(vm))
    }

    @Test
    fun extractQuestParentIds_andRscOffers_parsesRewardsEarnHtml() {
        val html = """
            <a href="/earn/quest/ENStar_Quest_1">Quest</a>
            <script>self.__next_f.push([1,"{\"offerId\":\"Offer_A\",\"hash\":\"hashA123\",\"activityType\":11,\"isCompleted\":false,\"isLocked\":false}"])</script>
        """.trimIndent()
        assertEquals(listOf("ENStar_Quest_1"), RewardsParsers.extractQuestParentIds(html))
        val offers = RewardsParsers.extractRscOffers(html)
        assertEquals(1, offers.size)
        assertEquals("Offer_A", offers[0].offerId)
        assertEquals("hashA123", offers[0].hash)
        assertEquals(11, offers[0].activityType)
    }

    @Test
    fun detectBotWarning_andDynamicChunks_work() {
        val html = """<script>window.flyoutViewModel={"flyoutResult":{"userWarnings":[{"name":"Fraud_UserWarning_BotScore_UX"}]}};</script>"""
        val vm = RewardsParsers.extractFlyoutViewModel(html)
        assertEquals("Fraud_UserWarning_BotScore_UX", RewardsParsers.detectBotWarning(vm, html))

        val js = """const chunks = {1234:"abcdef0123456789"};"""
        val paths = RewardsParsers.extractDynamicChunkPaths(js)
        assertTrue(paths.contains("/_next/static/chunks/1234-abcdef0123456789.js"))
        assertTrue(paths.contains("/_next/static/chunks/1234.abcdef0123456789.js"))
    }

    @Test
    fun extractActionIds_picksLastIdentifierLikePcParser() {
        val id = "b".repeat(40)
        val js = """const x = createServerReference("$id", callServer, "helperModule", findSourceMapURL, "reportSetStreakProtection");"""
        val actions = RewardsParsers.extractActionIds(js)
        assertEquals(id, actions["reportSetStreakProtection"])
    }

    @Test
    fun extractAccountLocale_andDeviceIdentity_work() {
        val html = """
            <script>
            window.flyoutViewModel = {
              "mkt": "fr-TN",
              "userInfo": { "rewardsCountry": "TN", "balance": 100 }
            };
            </script>
        """.trimIndent()
        val vm = RewardsParsers.extractFlyoutViewModel(html)
        val (country, lang) = RewardsParsers.extractAccountLocale(vm)
        assertEquals("TN", country)
        assertEquals("fr-TN", lang)

        val d1 = com.msrewards.mobile.data.network.DeviceIdentityProvider.forAccount(1)
        val d2 = com.msrewards.mobile.data.network.DeviceIdentityProvider.forAccount(2)
        assertTrue(d1.desktopUserAgent.isNotBlank())
        assertTrue(d1.mobileUserAgent != d2.mobileUserAgent || d1.desktopUserAgent != d2.desktopUserAgent)
    }

    @Test
    fun extractClaimablePoints_andProfileTier_work() {
        val rsc = """self.__next_f.push([1,"{\"pointClaim\":{\"points\":25},\"activeLevelName\":\"Gold\"}"]);"""
        assertEquals(25, RewardsParsers.extractClaimablePoints(rsc))
        assertEquals("GOLD", RewardsParsers.extractProfileTier(null, rsc))

        val vmHtml = """<script>window.flyoutViewModel={"userInfo":{"profile":{"attributes":{"level":"Bronze"}}}};</script>"""
        val vm = RewardsParsers.extractFlyoutViewModel(vmHtml)
        assertEquals("BRONZE", RewardsParsers.extractProfileTier(vm, vmHtml))
    }
}
