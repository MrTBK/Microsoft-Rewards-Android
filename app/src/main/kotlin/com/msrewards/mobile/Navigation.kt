package com.msrewards.mobile

import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalContext
import androidx.navigation3.runtime.entryProvider
import androidx.navigation3.runtime.rememberNavBackStack
import androidx.navigation3.ui.NavDisplay
import com.msrewards.mobile.ui.about.AboutScreen
import com.msrewards.mobile.ui.login.LoginWebViewScreen
import com.msrewards.mobile.ui.main.DashboardScreen
import com.msrewards.mobile.ui.settings.SettingsExtrasScreen
import com.msrewards.mobile.worker.RewardsRunManager

@Composable
fun MainNavigation() {
    val context = LocalContext.current
    RewardsRunManager.ensureInitialized(context)
    val backStack = rememberNavBackStack(DashboardKey)

    NavDisplay(
        backStack = backStack,
        onBack = { backStack.removeLastOrNull() },
        entryProvider = entryProvider {
            entry<DashboardKey> {
                DashboardScreen(
                    onAddAccount = { backStack.add(LoginKey(accountId = null)) },
                    onReLogin = { accountId -> backStack.add(LoginKey(accountId = accountId)) },
                    onOpenAbout = { backStack.add(AboutKey) },
                    onOpenExtras = { backStack.add(ExtrasKey) }
                )
            }
            entry<LoginKey> { key ->
                LoginWebViewScreen(
                    targetAccountId = key.accountId,
                    onDone = { backStack.removeLastOrNull() }
                )
            }
            entry<AboutKey> {
                AboutScreen(
                    onBack = { backStack.removeLastOrNull() }
                )
            }
            entry<ExtrasKey> {
                SettingsExtrasScreen(
                    onBack = { backStack.removeLastOrNull() }
                )
            }
        }
    )
}
