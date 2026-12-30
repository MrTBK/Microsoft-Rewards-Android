package com.msrewards.mobile.ui.main

import android.Manifest
import android.annotation.SuppressLint
import android.app.TimePickerDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Logout
import androidx.compose.material.icons.filled.AccountCircle
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.DeleteSweep
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.LocalFireDepartment
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Schedule
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Shield
import androidx.compose.material.icons.filled.Speed
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.VpnKey
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import com.msrewards.mobile.data.model.LogEntry
import com.msrewards.mobile.data.model.LogLevel
import com.msrewards.mobile.data.model.RunHistoryEntry
import com.msrewards.mobile.data.model.RunStatus
import com.msrewards.mobile.data.model.TaskConfig
import com.msrewards.mobile.ui.about.DONATION_URL
import com.msrewards.mobile.worker.DailyScheduleHelper
import com.msrewards.mobile.worker.RewardsRunManager
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Date
import java.util.Locale

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DashboardScreen(
    onAddAccount: () -> Unit,
    onReLogin: (String) -> Unit,
    onOpenAbout: () -> Unit,
    onOpenExtras: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val state by RewardsRunManager.uiState.collectAsState()
    val isRunning = state.status == RunStatus.RUNNING
    val active = state.activeAccount
    val farmingAccount = if (isRunning) {
        state.accounts.firstOrNull { it.id == state.runningAccountId } ?: active
    } else null

    val powerManager = remember(context) { context.getSystemService(Context.POWER_SERVICE) as PowerManager }
    var ignoringBattery by remember { mutableStateOf(powerManager.isIgnoringBatteryOptimizations(context.packageName)) }
    var selectedTab by remember { mutableIntStateOf(0) }
    var logSection by remember { mutableIntStateOf(0) } // 0 = System, 1 = Points, 2 = Failures

    val systemLogs = state.logs.filter { it.level == LogLevel.INFO }
    val pointsLogs = state.logs.filter { it.level == LogLevel.SUCCESS }
    val failureLogs = state.logs.filter { it.level == LogLevel.ERROR || it.level == LogLevel.WARN }
    val visibleLogs = when (logSection) {
        1 -> pointsLogs
        2 -> failureLogs
        else -> systemLogs
    }

    val notificationPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { /* optional */ }

    LaunchedEffect(Unit) {
        ignoringBattery = powerManager.isIgnoringBatteryOptimizations(context.packageName)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) ==
                PackageManager.PERMISSION_GRANTED
            if (!granted) {
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }

    LaunchedEffect(active?.id) {
        val current = state.activeAccount
        if (current != null && current.session.hasWebSession && !isRunning) {
            val isNewDay = RewardsRunManager.isSummaryFromPreviousDay(current.summary.lastUpdatedMs)
            val staleMs = System.currentTimeMillis() - current.summary.lastUpdatedMs
            if (isNewDay || staleMs > 5 * 60 * 1000L) {
                RewardsRunManager.refreshSummary(context, current.id)
            }
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    val topAccountName = farmingAccount?.displayName ?: active?.displayName
                    Column {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text("Rewards", fontWeight = FontWeight.Bold)
                            if (!topAccountName.isNullOrBlank()) {
                                Spacer(modifier = Modifier.width(6.dp))
                                Box(
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(10.dp))
                                        .background(
                                            if (farmingAccount != null) Color(0xFF2E7D32).copy(alpha = 0.2f)
                                            else MaterialTheme.colorScheme.secondaryContainer
                                        )
                                        .padding(horizontal = 7.dp, vertical = 2.dp)
                                ) {
                                    Text(
                                        text = if (farmingAccount != null) "▶ $topAccountName" else topAccountName,
                                        style = MaterialTheme.typography.labelSmall,
                                        fontWeight = FontWeight.SemiBold,
                                        color = if (farmingAccount != null) Color(0xFF2E7D32) else MaterialTheme.colorScheme.onSecondaryContainer,
                                        maxLines = 1
                                    )
                                }
                            }
                        }
                        Text(
                            text = state.currentTask,
                            style = MaterialTheme.typography.labelSmall,
                            color = if (isRunning) Color(0xFF00838F) else MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1
                        )
                    }
                },
                actions = {
                    IconButton(
                        onClick = {
                            runCatching {
                                context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(DONATION_URL)))
                            }
                        }
                    ) {
                        Icon(Icons.Default.Favorite, contentDescription = "Donate", tint = Color(0xFFE53935))
                    }
                    IconButton(onClick = onOpenExtras) {
                        Icon(Icons.Default.Settings, contentDescription = "Webhooks & Backup")
                    }
                    if (active != null && active.session.hasWebSession) {
                        IconButton(
                            enabled = !isRunning,
                            onClick = { scope.launch { RewardsRunManager.refreshSummary(context, active.id) } }
                        ) {
                            Icon(Icons.Default.Refresh, contentDescription = "Sync Balance")
                        }
                        IconButton(
                            enabled = !isRunning,
                            onClick = { RewardsRunManager.deleteAccount(context, active.id) }
                        ) {
                            Icon(Icons.AutoMirrored.Filled.Logout, contentDescription = "Remove Account")
                        }
                    }
                    IconButton(onClick = onOpenAbout) {
                        Icon(Icons.Default.Info, contentDescription = "About")
                    }
                }
            )
        }
    ) { innerPadding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            // Multi-Account Switcher
            if (state.accounts.isNotEmpty()) {
                item {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        state.accounts.forEach { account ->
                            val isFarmingThis = isRunning && account.id == state.runningAccountId
                            FilterChip(
                                selected = account.id == active?.id,
                                enabled = !isRunning,
                                onClick = { RewardsRunManager.switchAccount(context, account.id) },
                                leadingIcon = if (isFarmingThis) {
                                    {
                                        Box(
                                            modifier = Modifier
                                                .size(8.dp)
                                                .clip(CircleShape)
                                                .background(Color(0xFF4CAF50))
                                        )
                                    }
                                } else null,
                                label = {
                                    Text(
                                        text = when {
                                            isFarmingThis -> "${account.displayName} • Farming"
                                            account.needsReLogin -> "${account.displayName} (!)"
                                            else -> account.displayName
                                        },
                                        maxLines = 1
                                    )
                                }
                            )
                        }
                        AssistChip(
                            enabled = !isRunning,
                            onClick = onAddAccount,
                            leadingIcon = {
                                Icon(Icons.Default.Add, contentDescription = null, modifier = Modifier.size(16.dp))
                            },
                            label = { Text("Add") }
                        )
                    }
                }
            }

            // Sleek Gradient Hero Card
            item {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(22.dp),
                    colors = CardDefaults.cardColors(containerColor = Color.Transparent)
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(
                                Brush.linearGradient(
                                    colors = listOf(Color(0xFF0F4C81), Color(0xFF00838F), Color(0xFF00A896))
                                )
                            )
                            .padding(18.dp)
                    ) {
                        Column {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.Top
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    if (farmingAccount != null) {
                                        Row(
                                            verticalAlignment = Alignment.CenterVertically,
                                            modifier = Modifier
                                                .padding(bottom = 4.dp)
                                                .clip(RoundedCornerShape(12.dp))
                                                .background(Color(0xFF2E7D32).copy(alpha = 0.85f))
                                                .padding(horizontal = 8.dp, vertical = 3.dp)
                                        ) {
                                            Box(
                                                modifier = Modifier
                                                    .size(6.dp)
                                                    .clip(CircleShape)
                                                    .background(Color(0xFFB9F6CA))
                                            )
                                            Spacer(modifier = Modifier.width(5.dp))
                                            Text(
                                                text = "FARMING: ${farmingAccount.displayName}",
                                                style = MaterialTheme.typography.labelSmall,
                                                color = Color.White,
                                                fontWeight = FontWeight.Bold,
                                                maxLines = 1
                                            )
                                        }
                                    }
                                    Text(
                                        text = active?.email?.ifBlank { active.label } ?: "No account signed in",
                                        style = MaterialTheme.typography.labelMedium,
                                        color = Color.White.copy(alpha = 0.92f),
                                        maxLines = 1
                                    )
                                    Text(
                                        text = "%,d".format(state.summary.points),
                                        style = MaterialTheme.typography.displaySmall,
                                        fontWeight = FontWeight.ExtraBold,
                                        color = Color.White
                                    )
                                    Text(
                                        text = "Available Points",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = Color.White.copy(alpha = 0.78f)
                                    )
                                }
                                Column(horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                    HeroPill(
                                        icon = Icons.Default.LocalFireDepartment,
                                        iconTint = Color(0xFFFFB74D),
                                        text = "${state.summary.streakCount}d streak"
                                    )
                                    state.summary.streakProtectionOn?.let { isOn ->
                                        HeroPill(
                                            icon = Icons.Default.Shield,
                                            iconTint = if (isOn) Color(0xFFA5D6A7) else Color(0xFFB0BEC5),
                                            text = if (isOn) {
                                                state.summary.streakProtectionDaysLeft?.let { "Shield ${it}d" } ?: "Shield ON"
                                            } else "Shield OFF"
                                        )
                                    }
                                }
                            }

                            Spacer(modifier = Modifier.height(16.dp))
                            HeroQuotaBar("PC Search", state.summary.desktopEarned, state.summary.desktopLimit)
                            Spacer(modifier = Modifier.height(10.dp))
                            HeroQuotaBar("Mobile Search", state.summary.mobileEarned, state.summary.mobileLimit)
                            Spacer(modifier = Modifier.height(14.dp))

                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(14.dp))
                                    .background(Color.White.copy(alpha = 0.14f))
                                    .padding(vertical = 10.dp, horizontal = 12.dp),
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                val todayDisplay = if (state.summary.todayPoints > 0) {
                                    state.summary.todayPoints
                                } else {
                                    state.summary.desktopEarned + state.summary.mobileEarned
                                }
                                val minTarget = state.summary.dailyMinTarget
                                HeroStat("Today", if (minTarget > 0) "$todayDisplay/$minTarget" else "$todayDisplay pts")
                                HeroStat("Daily", "${state.summary.dailySetDone}/${state.summary.dailySetTotal}")
                                HeroStat("Promos", "${state.summary.morePromosDone}/${state.summary.morePromosTotal}")
                                val readLimitDisplay = state.summary.readToEarnLimit.takeIf { it > 0 } ?: 30
                                HeroStat("Read", "${state.summary.readToEarnEarned}/$readLimitDisplay")
                            }

                            Spacer(modifier = Modifier.height(8.dp))
                            val sessionLabel = when {
                                active == null || !active.session.hasWebSession -> "Not Signed In"
                                active.needsReLogin -> "Needs Re-login"
                                active.session.hasMobileToken -> "Connected (Web + App)"
                                else -> "Web Only"
                            }
                            val tierNote = state.summary.accountTier.takeIf { it.isNotBlank() }?.let { " • $it" } ?: ""
                            val proxyNote = if (active?.proxy?.enabled == true) " • Proxy ON" else ""
                            Text(
                                text = sessionLabel + tierNote + proxyNote +
                                    if (state.pointsGainedThisRun > 0) "  •  This run: +${state.pointsGainedThisRun} pts" else "",
                                style = MaterialTheme.typography.labelSmall,
                                color = Color.White.copy(alpha = 0.85f)
                            )
                            if (state.summary.dailyTargetWarning.isNotBlank()) {
                                Spacer(modifier = Modifier.height(4.dp))
                                Text(
                                    text = "⚠ ${state.summary.dailyTargetWarning}",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = Color(0xFFFFE082),
                                    fontWeight = FontWeight.SemiBold
                                )
                            }
                        }
                    }
                }
            }

            // Primary Action Buttons
            item {
                if (active == null || !active.session.hasWebSession) {
                    Button(
                        onClick = onAddAccount,
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(52.dp),
                        shape = RoundedCornerShape(14.dp)
                    ) {
                        Icon(Icons.Default.AccountCircle, contentDescription = null)
                        Spacer(modifier = Modifier.width(8.dp))
                        Text("Sign In with Microsoft", fontWeight = FontWeight.SemiBold)
                    }
                } else {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        if (isRunning) {
                            Button(
                                onClick = { RewardsRunManager.cancelRun(context) },
                                modifier = Modifier
                                    .weight(1f)
                                    .height(50.dp),
                                colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
                                shape = RoundedCornerShape(14.dp)
                            ) {
                                Icon(Icons.Default.Stop, contentDescription = null)
                                Spacer(modifier = Modifier.width(6.dp))
                                Text("Stop Run", fontWeight = FontWeight.SemiBold)
                            }
                        } else {
                            Button(
                                onClick = { RewardsRunManager.startRun(context, active.id) },
                                modifier = Modifier
                                    .weight(1f)
                                    .height(50.dp),
                                shape = RoundedCornerShape(14.dp)
                            ) {
                                Icon(Icons.Default.PlayArrow, contentDescription = null)
                                Spacer(modifier = Modifier.width(4.dp))
                                Text("Run Now", fontWeight = FontWeight.SemiBold)
                            }
                            if (state.accounts.size > 1) {
                                OutlinedButton(
                                    onClick = { RewardsRunManager.startRunAll(context) },
                                    modifier = Modifier.height(50.dp),
                                    shape = RoundedCornerShape(14.dp)
                                ) {
                                    Text("Run All")
                                }
                            }
                        }
                        if (active.needsReLogin || !active.session.hasMobileToken || active.session.rewardsCookies.isBlank()) {
                            OutlinedButton(
                                enabled = !isRunning,
                                onClick = { onReLogin(active.id) },
                                modifier = Modifier.height(50.dp),
                                shape = RoundedCornerShape(14.dp)
                            ) {
                                Text("Re-login")
                            }
                        }
                    }
                }
                state.errorMessage?.let { err ->
                    Spacer(modifier = Modifier.height(6.dp))
                    Text(err, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                }
            }

            // Battery Exemption Banner
            if (!ignoringBattery) {
                item {
                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer),
                        shape = RoundedCornerShape(14.dp)
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 14.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text("Keep running in background", style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold)
                                Text(
                                    "Allow unrestricted battery so runs finish when you leave.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSecondaryContainer.copy(alpha = 0.85f)
                                )
                            }
                            Spacer(modifier = Modifier.width(8.dp))
                            OutlinedButton(
                                onClick = {
                                    @SuppressLint("BatteryLife")
                                    val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                                        data = Uri.parse("package:${context.packageName}")
                                    }
                                    runCatching { context.startActivity(intent) }
                                    ignoringBattery = powerManager.isIgnoringBatteryOptimizations(context.packageName)
                                }
                            ) {
                                Text("Allow")
                            }
                        }
                    }
                }
            }

            // Clean 4-Tab Bar: Tasks | Timing | History | Logs
            item {
                val tabs = listOf(
                    "Tasks",
                    "Timing",
                    "History",
                    if (failureLogs.isNotEmpty()) "Logs (${failureLogs.size}!)" else "Logs"
                )
                SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                    tabs.forEachIndexed { index, label ->
                        SegmentedButton(
                            selected = selectedTab == index,
                            onClick = { selectedTab = index },
                            shape = SegmentedButtonDefaults.itemShape(index = index, count = tabs.size),
                            label = { Text(label, maxLines = 1, fontSize = 12.sp) }
                        )
                    }
                }
            }

            when (selectedTab) {
                0 -> {
                    item {
                        Card(modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(18.dp)) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 16.dp, vertical = 12.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.weight(1f)) {
                                    Icon(Icons.Default.Schedule, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                                    Spacer(modifier = Modifier.width(10.dp))
                                    Column {
                                        Text("Daily Auto-Start", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                                        Text(
                                            text = if (state.schedule.enabled) {
                                                "Exact alarm daily at ${DailyScheduleHelper.formatTime(state.schedule.hour, state.schedule.minute)}"
                                            } else "Disabled",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                }
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    OutlinedButton(
                                        onClick = {
                                            TimePickerDialog(
                                                context,
                                                { _, hour, minute ->
                                                    RewardsRunManager.updateSchedule(context) {
                                                        it.copy(enabled = true, hour = hour, minute = minute)
                                                    }
                                                },
                                                state.schedule.hour,
                                                state.schedule.minute,
                                                false
                                            ).show()
                                        },
                                        modifier = Modifier.padding(end = 8.dp)
                                    ) {
                                        Text(DailyScheduleHelper.formatTime(state.schedule.hour, state.schedule.minute))
                                    }
                                    Switch(
                                        checked = state.schedule.enabled,
                                        onCheckedChange = { enabled ->
                                            RewardsRunManager.updateSchedule(context) { it.copy(enabled = enabled) }
                                        }
                                    )
                                }
                            }
                        }
                    }

                    if (active != null) {
                        item {
                            Card(modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(18.dp)) {
                                Column(modifier = Modifier.padding(16.dp)) {
                                    Text("Searches & Activities", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                                    Spacer(modifier = Modifier.height(4.dp))
                                    TaskToggleRow("Desktop Searches", state.config.doDesktopSearch, !isRunning) { c ->
                                        RewardsRunManager.updateConfig(context) { it.copy(doDesktopSearch = c) }
                                    }
                                    TaskToggleRow("Mobile Searches", state.config.doMobileSearch, !isRunning) { c ->
                                        RewardsRunManager.updateConfig(context) { it.copy(doMobileSearch = c) }
                                    }
                                    TaskToggleRow("WebView Search Mode (Chromium)", state.config.useWebViewSearch, !isRunning) { c ->
                                        RewardsRunManager.updateConfig(context) { it.copy(useWebViewSearch = c) }
                                    }
                                    TaskToggleRow("Daily Set", state.config.doDailySet, !isRunning) { c ->
                                        RewardsRunManager.updateConfig(context) { it.copy(doDailySet = c) }
                                    }
                                    TaskToggleRow("More Promotions", state.config.doMorePromotions, !isRunning) { c ->
                                        RewardsRunManager.updateConfig(context) { it.copy(doMorePromotions = c) }
                                    }
                                    TaskToggleRow("Punchcards & Quests", state.config.doPunchCards, !isRunning) { c ->
                                        RewardsRunManager.updateConfig(context) { it.copy(doPunchCards = c) }
                                    }
                                    TaskToggleRow("Daily Check-In (App)", state.config.doDailyCheckIn, !isRunning) { c ->
                                        RewardsRunManager.updateConfig(context) { it.copy(doDailyCheckIn = c) }
                                    }
                                    TaskToggleRow("Read to Earn (App)", state.config.doReadToEarn, !isRunning) { c ->
                                        RewardsRunManager.updateConfig(context) { it.copy(doReadToEarn = c) }
                                    }
                                }
                            }
                        }

                        item {
                            Card(modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(18.dp)) {
                                Column(modifier = Modifier.padding(16.dp)) {
                                    Text("Safety & Anti-Ban", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                                    Spacer(modifier = Modifier.height(4.dp))
                                    TaskToggleRow("Streak Protection", state.config.doStreakProtection, !isRunning) { c ->
                                        RewardsRunManager.updateConfig(context) { it.copy(doStreakProtection = c) }
                                    }
                                    TaskToggleRow("Ban Protection (Stop on Warning)", state.config.stopOnBotWarning, !isRunning) { c ->
                                        RewardsRunManager.updateConfig(context) { it.copy(stopOnBotWarning = c) }
                                    }
                                    TaskToggleRow("15m Cooldown Auto-Resume", state.config.cooldownAutoResume, !isRunning) { c ->
                                        RewardsRunManager.updateConfig(context) { it.copy(cooldownAutoResume = c) }
                                    }
                                    TaskToggleRow("Skip Completed in Run All", state.config.skipCompletedInRunAll, !isRunning) { c ->
                                        RewardsRunManager.updateConfig(context) { it.copy(skipCompletedInRunAll = c) }
                                    }
                                    TaskToggleRow("Skip 0-Point Tasks", state.config.skipNonPointTasks, !isRunning) { c ->
                                        RewardsRunManager.updateConfig(context) { it.copy(skipNonPointTasks = c) }
                                    }
                                    HorizontalDivider(modifier = Modifier.padding(vertical = 6.dp))
                                    Text("Daily Minimum Check", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
                                    Text(
                                        text = "Re-checks dashboard & warns if daily points stay below minimum (Bronze 75 / Gold 120).",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                    Spacer(modifier = Modifier.height(6.dp))
                                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        listOf("AUTO" to "Auto", "BRONZE" to "Bronze (75)", "GOLD" to "Gold (120)").forEach { (key, label) ->
                                            FilterChip(
                                                selected = state.config.profileTier.equals(key, ignoreCase = true),
                                                enabled = !isRunning,
                                                onClick = {
                                                    RewardsRunManager.updateConfig(context) { it.copy(profileTier = key) }
                                                },
                                                label = { Text(label, maxLines = 1) }
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }

                1 -> {
                    item {
                        Card(modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(18.dp)) {
                            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        Icon(Icons.Default.Speed, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                                        Spacer(modifier = Modifier.width(8.dp))
                                        Text("PC-Safe Pacing", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                                    }
                                    if (active != null) {
                                        OutlinedButton(
                                            enabled = !isRunning,
                                            onClick = {
                                                RewardsRunManager.updateConfig(context) { TaskConfig.pcSafePreset(it) }
                                                Toast.makeText(context, "Applied PC config.json timings", Toast.LENGTH_SHORT).show()
                                            }
                                        ) {
                                            Text("PC Preset")
                                        }
                                    }
                                }
                                Text(
                                    text = if (state.config.minSearchDelaySec < 30) {
                                        "Warning: Search delay under 30s increases ban risk. Recommended: 45s–90s (PC Preset)."
                                    } else {
                                        "PC-safe pacing active (~20–35 min per account) to stay under Microsoft's radar."
                                    },
                                    style = MaterialTheme.typography.bodySmall,
                                    color = if (state.config.minSearchDelaySec < 30) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant
                                )

                                if (active != null) {
                                    HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))
                                    DelaySlider(
                                        label = "Search Delay",
                                        rangeText = "${state.config.minSearchDelaySec}s – ${state.config.maxSearchDelaySec}s",
                                        value = state.config.minSearchDelaySec.coerceIn(15, 90).toFloat(),
                                        valueRange = 15f..90f,
                                        enabled = !isRunning
                                    ) { minSec ->
                                        RewardsRunManager.updateConfig(context) {
                                            it.copy(minSearchDelaySec = minSec, maxSearchDelaySec = (minSec + 45).coerceAtMost(135))
                                        }
                                    }

                                    DelaySlider(
                                        label = "Read to Earn Delay",
                                        rangeText = "${state.config.minReadDelaySec}s – ${state.config.maxReadDelaySec}s",
                                        value = state.config.minReadDelaySec.coerceIn(15, 75).toFloat(),
                                        valueRange = 15f..75f,
                                        enabled = !isRunning
                                    ) { minSec ->
                                        RewardsRunManager.updateConfig(context) {
                                            it.copy(minReadDelaySec = minSec, maxReadDelaySec = (minSec + 40).coerceAtMost(115))
                                        }
                                    }

                                    DelaySlider(
                                        label = "Task / Offer Delay",
                                        rangeText = "${state.config.minTaskDelaySec}s – ${state.config.maxTaskDelaySec}s",
                                        value = state.config.minTaskDelaySec.coerceIn(10, 60).toFloat(),
                                        valueRange = 10f..60f,
                                        enabled = !isRunning
                                    ) { minSec ->
                                        RewardsRunManager.updateConfig(context) {
                                            it.copy(minTaskDelaySec = minSec, maxTaskDelaySec = (minSec + 15).coerceAtMost(75))
                                        }
                                    }

                                    DelaySlider(
                                        label = "Account Delay (Run All)",
                                        rangeText = "${state.config.minAccountDelaySec / 60}m – ${state.config.maxAccountDelaySec / 60}m",
                                        value = (state.config.minAccountDelaySec / 60).coerceIn(1, 5).toFloat(),
                                        valueRange = 1f..5f,
                                        enabled = !isRunning
                                    ) { minM ->
                                        RewardsRunManager.updateConfig(context) {
                                            it.copy(minAccountDelaySec = minM * 60, maxAccountDelaySec = (minM + 3) * 60)
                                        }
                                    }
                                }
                            }
                        }
                    }

                    if (active != null) {
                        item {
                            ProxyCard(
                                accountId = active.id,
                                proxy = active.proxy,
                                enabledUi = !isRunning,
                                onSave = { updatedProxy ->
                                    RewardsRunManager.updateProxy(context) { updatedProxy }
                                    Toast.makeText(context, "Proxy saved for ${active.displayName}", Toast.LENGTH_SHORT).show()
                                }
                            )
                        }
                    }
                }

                2 -> {
                    item {
                        HistorySummaryCard(
                            history = state.history,
                            onClear = { RewardsRunManager.clearHistory(context) }
                        )
                    }
                    if (state.history.isEmpty()) {
                        item {
                            Card(modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(14.dp)) {
                                Text(
                                    text = "No completed runs yet. Points earned across runs will chart here.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.padding(16.dp)
                                )
                            }
                        }
                    } else {
                        items(state.history, key = { it.id }) { item ->
                            HistoryRowCard(item)
                        }
                    }
                }

                else -> {
                    item {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .horizontalScroll(rememberScrollState()),
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                FilterChip(
                                    selected = logSection == 0,
                                    onClick = { logSection = 0 },
                                    label = { Text("System (${systemLogs.size})") }
                                )
                                FilterChip(
                                    selected = logSection == 1,
                                    onClick = { logSection = 1 },
                                    label = { Text("Points (${pointsLogs.size})") }
                                )
                                FilterChip(
                                    selected = logSection == 2,
                                    onClick = { logSection = 2 },
                                    label = { Text("Failures (${failureLogs.size})") }
                                )
                            }
                            if (state.logs.isNotEmpty()) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.End
                                ) {
                                    OutlinedButton(
                                        onClick = {
                                            val text = visibleLogs.joinToString("\n") {
                                                "${it.timestamp} [${it.level}] [${it.tag}] ${it.message}"
                                            }
                                            val cb = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                            cb.setPrimaryClip(ClipData.newPlainText("Rewards Logs", text))
                                            Toast.makeText(context, "Copied ${visibleLogs.size} line(s)", Toast.LENGTH_SHORT).show()
                                        },
                                        modifier = Modifier.padding(end = 8.dp)
                                    ) {
                                        Icon(Icons.Default.ContentCopy, contentDescription = null, modifier = Modifier.size(16.dp))
                                        Spacer(modifier = Modifier.width(4.dp))
                                        Text("Copy")
                                    }
                                    OutlinedButton(onClick = { RewardsRunManager.clearLogs() }) {
                                        Icon(Icons.Default.DeleteSweep, contentDescription = null, modifier = Modifier.size(16.dp))
                                        Spacer(modifier = Modifier.width(4.dp))
                                        Text("Clear")
                                    }
                                }
                            }
                        }
                    }

                    if (visibleLogs.isEmpty()) {
                        item {
                            Card(modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(14.dp)) {
                                Text(
                                    text = when (logSection) {
                                        1 -> "No points gained logs yet."
                                        2 -> "No failures or warnings recorded."
                                        else -> "No login or system logs yet."
                                    },
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.padding(16.dp)
                                )
                            }
                        }
                    } else {
                        items(visibleLogs, key = { it.id }) { entry ->
                            LogRow(entry)
                        }
                    }
                }
            }

            item { Spacer(modifier = Modifier.height(24.dp)) }
        }
    }
}

@Composable
private fun ProxyCard(
    accountId: String,
    proxy: com.msrewards.mobile.data.model.ProxyConfig,
    enabledUi: Boolean,
    onSave: (com.msrewards.mobile.data.model.ProxyConfig) -> Unit
) {
    var enabled by remember(accountId, proxy.enabled) { mutableStateOf(proxy.enabled) }
    var type by remember(accountId, proxy.type) { mutableStateOf(proxy.type) }
    var host by remember(accountId, proxy.host) { mutableStateOf(proxy.host) }
    var port by remember(accountId, proxy.port) { mutableStateOf(proxy.port.toString()) }
    var username by remember(accountId, proxy.username) { mutableStateOf(proxy.username) }
    var password by remember(accountId, proxy.password) { mutableStateOf(proxy.password) }

    Card(modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(18.dp)) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Default.VpnKey, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                    Spacer(modifier = Modifier.width(8.dp))
                    Text("Account Proxy", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                }
                Switch(checked = enabled, enabled = enabledUi, onCheckedChange = { enabled = it })
            }
            if (enabled) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(selected = type == "HTTP", onClick = { type = "HTTP" }, label = { Text("HTTP") })
                    FilterChip(selected = type == "SOCKS", onClick = { type = "SOCKS" }, label = { Text("SOCKS5") })
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = host,
                        onValueChange = { host = it },
                        label = { Text("Host / IP") },
                        singleLine = true,
                        enabled = enabledUi,
                        modifier = Modifier.weight(2f)
                    )
                    OutlinedTextField(
                        value = port,
                        onValueChange = { port = it.filter(Char::isDigit) },
                        label = { Text("Port") },
                        singleLine = true,
                        enabled = enabledUi,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        modifier = Modifier.weight(1f)
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = username,
                        onValueChange = { username = it },
                        label = { Text("User (opt)") },
                        singleLine = true,
                        enabled = enabledUi,
                        modifier = Modifier.weight(1f)
                    )
                    OutlinedTextField(
                        value = password,
                        onValueChange = { password = it },
                        label = { Text("Pass (opt)") },
                        visualTransformation = PasswordVisualTransformation(),
                        singleLine = true,
                        enabled = enabledUi,
                        modifier = Modifier.weight(1f)
                    )
                }
            }
            Button(
                enabled = enabledUi,
                onClick = {
                    onSave(
                        com.msrewards.mobile.data.model.ProxyConfig(
                            enabled = enabled,
                            type = type,
                            host = host.trim(),
                            port = port.toIntOrNull() ?: 8080,
                            username = username.trim(),
                            password = password
                        )
                    )
                },
                modifier = Modifier.fillMaxWidth()
            ) {
                Text("Save Proxy")
            }
        }
    }
}

@Composable
private fun HistorySummaryCard(
    history: List<RunHistoryEntry>,
    onClear: () -> Unit
) {
    val totalGained = history.sumOf { it.gained }
    val zone = ZoneId.systemDefault()
    val today = LocalDate.now(zone)
    val days = (6 downTo 0).map { today.minusDays(it.toLong()) }
    val dailyTotals = days.map { day ->
        history.filter {
            Instant.ofEpochMilli(it.timestampMs).atZone(zone).toLocalDate() == day
        }.sumOf { it.gained }
    }
    val maxVal = (dailyTotals.maxOrNull() ?: 0).coerceAtLeast(1)
    val barColor = MaterialTheme.colorScheme.primary
    val dayFmt = remember { DateTimeFormatter.ofPattern("E") }

    Card(modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(18.dp)) {
        Column(modifier = Modifier.padding(16.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column {
                    Text("7-Day Earnings", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                    Text(
                        "Total recorded: +%,d pts (${history.size} runs)".format(totalGained),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                if (history.isNotEmpty()) {
                    IconButton(onClick = onClear) {
                        Icon(Icons.Default.DeleteSweep, contentDescription = "Clear history")
                    }
                }
            }
            Spacer(modifier = Modifier.height(14.dp))
            Canvas(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(92.dp)
            ) {
                val barCount = dailyTotals.size
                val slotWidth = size.width / barCount
                val barWidth = slotWidth * 0.48f
                dailyTotals.forEachIndexed { idx, value ->
                    val ratio = value.toFloat() / maxVal.toFloat()
                    val h = (size.height - 8f) * ratio
                    val x = idx * slotWidth + (slotWidth - barWidth) / 2f
                    val y = size.height - h
                    drawRoundRect(
                        color = barColor.copy(alpha = if (value > 0) 0.9f else 0.18f),
                        topLeft = Offset(x, if (value > 0) y else size.height - 6f),
                        size = Size(barWidth, if (value > 0) h.coerceAtLeast(8f) else 6f),
                        cornerRadius = CornerRadius(10f, 10f)
                    )
                }
            }
            Spacer(modifier = Modifier.height(6.dp))
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceAround) {
                days.forEachIndexed { idx, d ->
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Text("${dailyTotals[idx]}", style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.SemiBold)
                        Text(d.format(dayFmt), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
        }
    }
}

@Composable
private fun HistoryRowCard(entry: RunHistoryEntry) {
    val dateFmt = remember { SimpleDateFormat("MMM d, HH:mm", Locale.getDefault()) }
    val statusColor = when (entry.status) {
        "COMPLETED" -> Color(0xFF2E7D32)
        "WARNING" -> Color(0xFFF57C00)
        else -> Color(0xFFC62828)
    }
    Card(modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(14.dp)) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 10.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(entry.accountName, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold, maxLines = 1)
                Text(
                    "${dateFmt.format(Date(entry.timestampMs))} • ${entry.startPoints} → ${entry.endPoints} pts",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                if (entry.note.isNotBlank()) {
                    Text(entry.note, style = MaterialTheme.typography.labelSmall, color = statusColor)
                }
            }
            Column(horizontalAlignment = Alignment.End) {
                Text(
                    text = "+${entry.gained} pts",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Bold,
                    color = statusColor
                )
                Text(entry.status, style = MaterialTheme.typography.labelSmall, color = statusColor)
            }
        }
    }
}

@Composable
private fun HeroPill(icon: androidx.compose.ui.graphics.vector.ImageVector, iconTint: Color, text: String) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .clip(RoundedCornerShape(20.dp))
            .background(Color.Black.copy(alpha = 0.22f))
            .padding(horizontal = 9.dp, vertical = 4.dp)
    ) {
        Icon(icon, contentDescription = null, tint = iconTint, modifier = Modifier.size(14.dp))
        Spacer(modifier = Modifier.width(4.dp))
        Text(text, style = MaterialTheme.typography.labelSmall, color = Color.White, fontWeight = FontWeight.SemiBold)
    }
}

@Composable
private fun HeroStat(label: String, value: String) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text(value, style = MaterialTheme.typography.labelLarge, color = Color.White, fontWeight = FontWeight.Bold)
        Text(label, style = MaterialTheme.typography.labelSmall, color = Color.White.copy(alpha = 0.78f))
    }
}

@Composable
private fun HeroQuotaBar(label: String, earned: Int, limit: Int) {
    val progress = if (limit > 0) (earned.toFloat() / limit.toFloat()).coerceIn(0f, 1f) else 0f
    val pct = (progress * 100).toInt()
    Column {
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(label, style = MaterialTheme.typography.labelSmall, color = Color.White.copy(alpha = 0.9f))
            Text(
                text = if (limit > 0) "$earned / $limit ($pct%)" else "$earned",
                style = MaterialTheme.typography.labelSmall,
                color = Color.White,
                fontWeight = FontWeight.SemiBold
            )
        }
        Spacer(modifier = Modifier.height(4.dp))
        LinearProgressIndicator(
            progress = { progress },
            color = Color(0xFFFFD54F),
            trackColor = Color.White.copy(alpha = 0.25f),
            modifier = Modifier
                .fillMaxWidth()
                .height(7.dp)
                .clip(RoundedCornerShape(4.dp))
        )
    }
}

@Composable
private fun DelaySlider(
    label: String,
    rangeText: String,
    value: Float,
    valueRange: ClosedFloatingPointRange<Float>,
    enabled: Boolean,
    onValue: (Int) -> Unit
) {
    Column {
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(label, style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.Medium)
            Text(rangeText, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.SemiBold)
        }
        Slider(
            enabled = enabled,
            value = value,
            onValueChange = { onValue(it.toInt()) },
            valueRange = valueRange
        )
    }
}

@Composable
private fun TaskToggleRow(
    title: String,
    checked: Boolean,
    enabled: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 44.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(text = title, style = MaterialTheme.typography.bodyMedium)
        Switch(checked = checked, enabled = enabled, onCheckedChange = onCheckedChange)
    }
}

@Composable
private fun LogRow(entry: LogEntry) {
    val dotColor = when (entry.level) {
        LogLevel.SUCCESS -> Color(0xFF2E7D32)
        LogLevel.WARN -> Color(0xFFF57C00)
        LogLevel.ERROR -> Color(0xFFC62828)
        LogLevel.INFO -> MaterialTheme.colorScheme.primary
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 3.dp),
        verticalAlignment = Alignment.Top
    ) {
        Box(
            modifier = Modifier
                .padding(top = 5.dp)
                .size(7.dp)
                .clip(CircleShape)
                .background(dotColor)
        )
        Spacer(modifier = Modifier.width(8.dp))
        Text(
            text = "${entry.timestamp} [${entry.tag}] ${entry.message}",
            fontFamily = FontFamily.Monospace,
            fontSize = 11.sp,
            lineHeight = 15.sp,
            color = MaterialTheme.colorScheme.onSurface
        )
    }
}
