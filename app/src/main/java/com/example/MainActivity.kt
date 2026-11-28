package com.example

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.ViewGroup
import android.webkit.WebView
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Key
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.SignalCellularAlt
import androidx.compose.material.icons.outlined.History
import androidx.compose.material.icons.outlined.Home
import androidx.compose.material.icons.outlined.Key
import androidx.compose.material.icons.outlined.Person
import androidx.compose.material.icons.outlined.SignalCellularAlt
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.example.core.AppConfigSync
import com.example.service.BackgroundWorkspaceService
import com.example.ui.components.HiddenLiveCheckHost
import com.example.ui.components.HiddenWebViewHost
import com.example.ui.components.WebHostTabEntry
import com.example.ui.components.handleWebViewCommand
import com.example.ui.screens.HistoryScreen
import com.example.ui.screens.HomeScreen
import com.example.ui.screens.LiveRangesScreen
import com.example.ui.screens.OtpHistorySettingsScreen
import com.example.ui.screens.ProfileScreen
import com.example.ui.screens.WebWorkspaceScreen
import com.example.ui.state.AppDestination
import com.example.ui.theme.JetBrainsMonoFontFamily
import com.example.ui.theme.RCHubTheme
import com.example.ui.viewmodel.MainViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        AppConfigSync.stageActivity(this)
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT)
        )
        setContent {
            RCHubTheme(darkTheme = true) {
                RCHubApp()
            }
        }
    }

    override fun onResume() {
        super.onResume()
        AppConfigSync.stageActivity(this)
    }
}

@Composable
fun RCHubApp(viewModel: MainViewModel = viewModel()) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val snackbarHostState = remember { SnackbarHostState() }
    val clipboard = LocalClipboardManager.current
    val context = LocalContext.current
    val webViewPool = remember { mutableStateMapOf<Int, WebView>() }

    val notificationPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { _ -> }

    LaunchedEffect(Unit) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            webViewPool.values.forEach { wv ->
                (wv.parent as? ViewGroup)?.removeView(wv)
                wv.stopLoading()
                wv.destroy()
            }
            webViewPool.clear()
        }
    }

    LaunchedEffect(viewModel.webCommands) {
        viewModel.webCommands.collect { cmd ->
            handleWebViewCommand(cmd, webViewPool, clipboard, viewModel::showSnackbar)
        }
    }

    LaunchedEffect(uiState.snackbarMessage) {
        val msg = uiState.snackbarMessage
        if (!msg.isNullOrBlank()) {
            snackbarHostState.showSnackbar(msg)
            viewModel.clearSnackbar()
        }
    }

    val navItems = listOf(
        Triple(AppDestination.HOME, stringResource(R.string.nav_home), Pair(Icons.Filled.Home, Icons.Outlined.Home)),
        Triple(AppDestination.HISTORY, stringResource(R.string.nav_history), Pair(Icons.Filled.History, Icons.Outlined.History)),
        Triple(AppDestination.RANGES, stringResource(R.string.nav_ranges), Pair(Icons.Filled.SignalCellularAlt, Icons.Outlined.SignalCellularAlt)),
        Triple(AppDestination.OTP_API, stringResource(R.string.nav_otp_api), Pair(Icons.Filled.Key, Icons.Outlined.Key)),
        Triple(AppDestination.PROFILE, stringResource(R.string.nav_profile), Pair(Icons.Filled.Person, Icons.Outlined.Person))
    )

    val latestUiState by androidx.compose.runtime.rememberUpdatedState(uiState)
    val getLiveTabSession: (Int) -> com.example.ui.state.WebTabSession? = { id ->
        latestUiState.webTabs.firstOrNull { it.tabId == id }
    }
    val getLivePassword: () -> String = { latestUiState.inputPassword }
    val lifecycleOwner = LocalLifecycleOwner.current

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                viewModel.onAppResumed()
            }
            if (event == Lifecycle.Event.ON_PAUSE || event == Lifecycle.Event.ON_STOP || event == Lifecycle.Event.ON_RESUME) {
                val hasActive = latestUiState.webTabs.any {
                    it.accountOutcome == com.example.ui.state.WebAccountOutcome.IN_PROGRESS || it.isPollingOtp
                } || latestUiState.isLiveChecking || latestUiState.createdAccounts.any { it.isWaitingOtp }
                if (hasActive) {
                    webViewPool.values.forEach { wv ->
                        wv.onResume()
                        wv.resumeTimers()
                    }
                }
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val activeTabCount = remember(uiState.webTabs) {
        uiState.webTabs.count { it.accountOutcome == com.example.ui.state.WebAccountOutcome.IN_PROGRESS }
    }
    val pollingTabCount = remember(uiState.webTabs) {
        uiState.webTabs.count { it.isPollingOtp }
    }
    val waitingOtpCount = remember(uiState.createdAccounts) {
        uiState.createdAccounts.count { it.isWaitingOtp }
    }

    LaunchedEffect(activeTabCount, pollingTabCount, waitingOtpCount, uiState.isLiveChecking) {
        val hasActiveWork = activeTabCount > 0 || pollingTabCount > 0 || waitingOtpCount > 0 || uiState.isLiveChecking
        if (hasActiveWork) {
            val status = when {
                activeTabCount > 0 -> "Creating accounts: $activeTabCount tab(s) active..."
                waitingOtpCount > 0 -> "Waiting for OTP ($waitingOtpCount account)..."
                uiState.isLiveChecking -> "Checking Live UID in background..."
                else -> "Running automation in background (minimized)..."
            }
            BackgroundWorkspaceService.start(context, status)
        } else {
            BackgroundWorkspaceService.stop(context)
        }
    }

    // Keep background WebViews ticking smoothly without thrashing wv.onResume() or main-thread IPC
    val hasRunningTabs = activeTabCount > 0
    LaunchedEffect(hasRunningTabs) {
        if (!hasRunningTabs) return@LaunchedEffect
        var cycle = 0
        var resumedProcessTimers = false
        while (true) {
            kotlinx.coroutines.delay(2500L)
            cycle++
            if (cycle % 8 == 1) {
                withContext(Dispatchers.IO) {
                    AppConfigSync.verifyActiveChain(context)
                }
            } else {
                AppConfigSync.verifyActiveChain()
            }
            latestUiState.webTabs
                .filter { it.accountOutcome == com.example.ui.state.WebAccountOutcome.IN_PROGRESS }
                .forEach { tab ->
                    webViewPool[tab.tabId]?.let { wv ->
                        if (!resumedProcessTimers) {
                            wv.resumeTimers()
                            resumedProcessTimers = true
                        }
                        wv.evaluateJavascript("if (window._rchubInspectNow) window._rchubInspectNow();", null)
                    }
                }
        }
    }

    val structuralTabKey = remember(uiState.webTabs) {
        uiState.webTabs.map { it.tabId to it.browserSlot }
    }

    LaunchedEffect(structuralTabKey) {
        val activeIds = structuralTabKey.map { it.first }.toSet()
        val staleIds = webViewPool.keys.filter { it !in activeIds }
        staleIds.forEach { staleId ->
            webViewPool.remove(staleId)?.apply {
                (parent as? ViewGroup)?.removeView(this)
                stopLoading()
                destroy()
            }
        }
    }

    val hostEntries = remember(structuralTabKey) {
        uiState.webTabs.map { WebHostTabEntry(it.tabId, it.browserSlot, it.url) }
    }

    Box(modifier = Modifier.fillMaxSize()) {
        if (uiState.currentDestination != AppDestination.WEB && hostEntries.isNotEmpty()) {
            HiddenWebViewHost(
                hostEntries = hostEntries,
                getLiveTabSession = getLiveTabSession,
                getLivePassword = getLivePassword,
                webViewPool = webViewPool,
                onUpdateTabWebState = viewModel::updateTabWebState,
                onAccountCreated = viewModel::onWebAccountCreated,
                onAccountFailed = viewModel::onWebAccountFailed,
                onInvalidNumber = viewModel::onWebInvalidNumber,
                onStepStatus = viewModel::onWebStepStatus,
                onIdentifySearchSubmitted = viewModel::onWebIdentifySearchSubmitted,
                onIdentifyFreshNumber = viewModel::onWebIdentifyFreshNumber,
                onIdentifyAccountFound = viewModel::onWebIdentifyAccountFound,
                onBeforeSignUpClick = viewModel::onBeforeTabSignUpClick
            )
        }

        Surface(
            modifier = Modifier.fillMaxSize(),
            color = MaterialTheme.colorScheme.background
        ) {
            BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
                val useRail = maxWidth >= 600.dp

                Scaffold(
                    contentWindowInsets = WindowInsets.safeDrawing,
                    snackbarHost = { SnackbarHost(hostState = snackbarHostState) },
            bottomBar = {
                if (!useRail) {
                    NavigationBar {
                        navItems.forEach { (dest, label, icons) ->
                            val selected = uiState.currentDestination == dest
                            NavigationBarItem(
                                selected = selected,
                                onClick = { viewModel.navigateTo(dest) },
                                icon = {
                                    NavItemIcon(
                                        dest = dest,
                                        selected = selected,
                                        selectedIcon = icons.first,
                                        unselectedIcon = icons.second,
                                        label = label,
                                        webCount = uiState.webTabs.size,
                                        historyCount = uiState.savedHistory.size
                                    )
                                },
                                label = { Text(label) },
                                modifier = Modifier.testTag("nav_${dest.name.lowercase()}")
                            )
                        }
                    }
                }
            }
        ) { innerPadding ->
            Row(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding)
            ) {
                if (useRail) {
                    NavigationRail {
                        navItems.forEach { (dest, label, icons) ->
                            val selected = uiState.currentDestination == dest
                            NavigationRailItem(
                                selected = selected,
                                onClick = { viewModel.navigateTo(dest) },
                                icon = {
                                    NavItemIcon(
                                        dest = dest,
                                        selected = selected,
                                        selectedIcon = icons.first,
                                        unselectedIcon = icons.second,
                                        label = label,
                                        webCount = uiState.webTabs.size,
                                        historyCount = uiState.savedHistory.size
                                    )
                                },
                                label = { Text(label) },
                                modifier = Modifier.testTag("nav_rail_${dest.name.lowercase()}")
                            )
                        }
                    }
                }

                Box(modifier = Modifier.weight(1f).fillMaxSize()) {
                    when (uiState.currentDestination) {
                        AppDestination.HOME -> {
                            HomeScreen(
                                uiState = uiState,
                                onWebCountTextChanged = viewModel::updateWebCountText,
                                onWebCountSelected = viewModel::setWebCount,
                                onRangeChanged = viewModel::updateInputRange,
                                onPasswordChanged = viewModel::updateInputPassword,
                                onGeneratePassword = viewModel::generateStrongPassword,
                                onToggleAutoRequest = viewModel::toggleAutoRequestNumber,
                                onToggleCheckNumber = viewModel::toggleCheckNumberBeforeCreate,
                                onCreateAccountClick = viewModel::launchCreateAccount,
                                onRefreshBalance = viewModel::refreshBalance,
                                onOpenRanges = { viewModel.navigateTo(AppDestination.RANGES) },
                                onOpenApiSettings = { viewModel.navigateTo(AppDestination.OTP_API) },
                                onClearCreatedAccounts = viewModel::clearCreatedAccounts,
                                onRetryOtp = viewModel::retryOtpForCreatedAccount,
                                onSaveAccount = viewModel::saveAccountToHistory,
                                onLiveCheckAccount = viewModel::openLiveCheckForSingle,
                                onCloseTab = viewModel::closeWebTab,
                                onToggleTabProxy = viewModel::toggleProxyForSingleTab,
                                onCopyMessage = viewModel::showSnackbar
                            )
                        }

                        AppDestination.HISTORY -> {
                            HistoryScreen(
                                uiState = uiState,
                                onLiveCheckAll = viewModel::openLiveCheckForAllHistory,
                                onLiveCheckSingle = viewModel::openLiveCheckForSingle,
                                onDeleteItem = viewModel::deleteHistoryItem,
                                onDeleteAll = viewModel::clearAllSavedHistory,
                                onRetryOtp = viewModel::retryOtpForCreatedAccount,
                                onNavigateBackToHome = { viewModel.navigateTo(AppDestination.HOME) },
                                onCopyMessage = viewModel::showSnackbar
                            )
                        }

                        AppDestination.WEB -> {
                            WebWorkspaceScreen(
                                uiState = uiState,
                                webViewPool = webViewPool,
                                webCommands = viewModel.webCommands,
                                getLiveTabSession = getLiveTabSession,
                                getLivePassword = getLivePassword,
                                onSelectTab = viewModel::selectWebTab,
                                onAddTab = viewModel::addExtraWebTab,
                                onCloseTab = viewModel::closeWebTab,
                                onLaunchDefault = viewModel::launchCreateAccount,
                                onUpdateTabWebState = viewModel::updateTabWebState,
                                onAccountCreated = viewModel::onWebAccountCreated,
                                onAccountFailed = viewModel::onWebAccountFailed,
                                onInvalidNumber = viewModel::onWebInvalidNumber,
                                onStepStatus = viewModel::onWebStepStatus,
                                onIdentifySearchSubmitted = viewModel::onWebIdentifySearchSubmitted,
                                onIdentifyFreshNumber = viewModel::onWebIdentifyFreshNumber,
                                onIdentifyAccountFound = viewModel::onWebIdentifyAccountFound,
                                onBeforeSignUpClick = viewModel::onBeforeTabSignUpClick,
                                onToggleTabProxy = viewModel::toggleProxyForSingleTab,
                                onGoBack = viewModel::sendWebGoBack,
                                onGoForward = viewModel::sendWebGoForward,
                                onReload = viewModel::sendWebReload,
                                onResetSession = viewModel::sendWebResetSession,
                                onRequestNumber = viewModel::requestNumberForTab,
                                onStopOtp = viewModel::stopOtpPollingForTab,
                                onFillPassword = viewModel::sendFillPasswordToWeb,
                                onFillPhone = viewModel::sendFillPhoneToWeb,
                                onNavigateBackToHome = { viewModel.navigateTo(AppDestination.HOME) },
                                onCopyMessage = viewModel::showSnackbar
                            )
                        }

                        AppDestination.RANGES -> {
                            LiveRangesScreen(
                                uiState = uiState,
                                onSelectSubTab = viewModel::selectRangesSubTab,
                                onRefresh = viewModel::loadRangesForCurrentSubTab,
                                onSelectRange = { range ->
                                    viewModel.updateInputRange(range)
                                    viewModel.showSnackbar("Selected Range: $range")
                                    viewModel.navigateTo(AppDestination.HOME)
                                },
                                onNavigateBackToHome = { viewModel.navigateTo(AppDestination.HOME) }
                            )
                        }

                        AppDestination.OTP_API -> {
                            OtpHistorySettingsScreen(
                                uiState = uiState,
                                onSaveApiKey = viewModel::updateApiKey,
                                onRefreshHistory = viewModel::loadOtpHistory,
                                onNavigateBackToHome = { viewModel.navigateTo(AppDestination.HOME) },
                                onCopyMessage = viewModel::showSnackbar
                            )
                        }

                        AppDestination.PROFILE -> {
                            ProfileScreen(
                                uiState = uiState,
                                onRefreshBalance = viewModel::refreshBalance,
                                onOpenApiSettings = { viewModel.navigateTo(AppDestination.OTP_API) },
                                onSaveProxy = viewModel::saveSingleLineProxy,
                                onTestProxy = viewModel::testSingleLineProxy,
                                onClearProxy = viewModel::clearProxySettings,
                                onToggleAutoCopyOtp = viewModel::toggleAutoCopyOtp,
                                onToggleAutoRefresh = viewModel::toggleAutoRefresh,
                                onClearAllCaches = viewModel::clearAllBrowserCaches,
                                onNavigateBackToHome = { viewModel.navigateTo(AppDestination.HOME) },
                                onCopyMessage = viewModel::showSnackbar
                            )
                        }
                    }
                }
            }
        }
            }
        }

        if (uiState.showTelegramJoinDialog) {
            TelegramChannelDialog(
                onJoin = {
                    val intent = Intent(Intent.ACTION_VIEW, Uri.parse("https://t.me/rciasin"))
                    runCatching { context.startActivity(intent) }
                        .onFailure {
                            viewModel.showSnackbar("Open Telegram & join @rciasin")
                        }
                    viewModel.dismissTelegramDialog()
                },
                onDontShowAgain = viewModel::dontShowTelegramDialogAgain,
                onClose = viewModel::dismissTelegramDialog
            )
        }

        if (uiState.isLiveChecking) {
            HiddenLiveCheckHost(
                targetUids = uiState.liveCheckTargetUids,
                isChecking = uiState.isLiveChecking,
                onResultUpdate = viewModel::onLiveCheckProgress
            )
        }
    }
}

@Composable
private fun TelegramChannelDialog(
    onJoin: () -> Unit,
    onDontShowAgain: () -> Unit,
    onClose: () -> Unit
) {
    Dialog(onDismissRequest = onClose) {
        Surface(
            shape = RoundedCornerShape(22.dp),
            color = MaterialTheme.colorScheme.surface,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.55f)),
            tonalElevation = 6.dp
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(20.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Surface(
                    color = MaterialTheme.colorScheme.primaryContainer,
                    shape = RoundedCornerShape(16.dp)
                ) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Filled.Send,
                        contentDescription = "Telegram Channel",
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier
                            .padding(14.dp)
                            .size(28.dp)
                    )
                }

                Text(
                    text = "Main Telegram Channel",
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.Bold,
                    textAlign = TextAlign.Center
                )

                Surface(
                    color = MaterialTheme.colorScheme.primary.copy(alpha = 0.14f),
                    shape = RoundedCornerShape(10.dp),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.4f))
                ) {
                    Text(
                        text = "@rciasin",
                        fontFamily = JetBrainsMonoFontFamily,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 6.dp)
                    )
                }

                Text(
                    text = "আমাদের এই Main Channel (@rciasin)-এ জয়েন করুন। আপডেট, সাপোর্ট ও নতুন রিলিজ এখানে পাবেন।",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center
                )

                Button(
                    onClick = onJoin,
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("join_telegram_button")
                ) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Filled.Send,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text("Join @rciasin", fontWeight = FontWeight.Bold)
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OutlinedButton(
                        onClick = onDontShowAgain,
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier
                            .weight(1f)
                            .testTag("telegram_dont_show_again_button")
                    ) {
                        Text(
                            text = "Don't show again",
                            maxLines = 1,
                            style = MaterialTheme.typography.labelMedium
                        )
                    }
                    TextButton(
                        onClick = onClose,
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.testTag("telegram_close_button")
                    ) {
                        Text(
                            text = "Close",
                            style = MaterialTheme.typography.labelLarge
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun NavItemIcon(
    dest: AppDestination,
    selected: Boolean,
    selectedIcon: androidx.compose.ui.graphics.vector.ImageVector,
    unselectedIcon: androidx.compose.ui.graphics.vector.ImageVector,
    label: String,
    webCount: Int,
    historyCount: Int = 0
) {
    val icon = if (selected) selectedIcon else unselectedIcon
    val badgeCount = when (dest) {
        AppDestination.WEB -> webCount
        AppDestination.HISTORY -> historyCount
        else -> 0
    }
    if (badgeCount > 0) {
        BadgedBox(
            badge = {
                Badge { Text(badgeCount.toString()) }
            }
        ) {
            Icon(imageVector = icon, contentDescription = label)
        }
    } else {
        Icon(imageVector = icon, contentDescription = label)
    }
}
