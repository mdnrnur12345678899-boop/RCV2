package com.example.ui.state

import com.example.data.local.UserPrefs
import com.example.data.model.ApiHealthInfo
import com.example.data.model.BalanceData
import com.example.data.model.LiveFeedItem
import com.example.data.model.LiveServiceInfo
import com.example.data.model.NumberRequestData
import com.example.data.model.OtpData
import com.example.data.model.OtpHistoryItem
import com.example.data.model.RangeInfo

enum class AppDestination {
    HOME,
    HISTORY,
    WEB,
    RANGES,
    OTP_API,
    PROFILE
}

enum class RangesSubTab {
    LIVE_FB,
    ALL_RANGES,
    SERVICES,
    LIVE_FEED
}

enum class WebAccountOutcome {
    IN_PROGRESS,
    SUCCESS,
    FAILED
}

enum class LiveCheckStatus {
    UNCHECKED,
    CHECKING,
    LIVE,
    DIE
}

data class CreatedAccountRecord(
    val tabId: Int,
    val number: String,
    val cUser: String,
    val cookie: String,
    val password: String,
    val otp: String = "",
    val isWaitingOtp: Boolean = true,
    val liveStatus: LiveCheckStatus = LiveCheckStatus.UNCHECKED
)

data class WebTabSession(
    val tabId: Int,
    val label: String,
    val browserSlot: Int = 1,
    val url: String = UserPrefs.TARGET_IDENTIFY_URL,
    val pageTitle: String = "limited.facebook.com/login/identify/",
    val progress: Int = 0,
    val isLoadingPage: Boolean = false,
    val canGoBack: Boolean = false,
    val canGoForward: Boolean = false,
    val allocatedNumber: NumberRequestData? = null,
    val isRequestingNumber: Boolean = false,
    val isPollingOtp: Boolean = false,
    val pollElapsedSeconds: Int = 0,
    val receivedOtp: OtpData? = null,
    val statusMessage: String? = null,
    val errorMessage: String? = null,
    val accountOutcome: WebAccountOutcome = WebAccountOutcome.IN_PROGRESS,
    val createdRecord: CreatedAccountRecord? = null,
    val failureReason: String? = null,
    val invalidNumberRetries: Int = 0,
    val isIdentifyStage: Boolean = true,
    val isIdentifySearchSubmitted: Boolean = false,
    val identifyRetries: Int = 0,
    val isProxyConnecting: Boolean = false,
    val isProxyActive: Boolean = false,
    val activeProxyLabel: String? = null
)

data class MainUiState(
    val currentDestination: AppDestination = AppDestination.HOME,
    // Config & Inputs
    val apiKey: String = "",
    val baseUrl: String = UserPrefs.DEFAULT_BASE_URL,
    val webCountText: String = "1",
    val inputRange: String = "",
    val inputPassword: String = "",
    val autoRequestNumber: Boolean = true,
    val checkNumberBeforeCreate: Boolean = true,
    // In-App Proxy Config (Single-line unified setup in Profile)
    val proxyEnabled: Boolean = false,
    val proxyProtocol: com.example.network.ProxyProtocol = com.example.network.ProxyProtocol.HTTP,
    val proxyHost: String = "",
    val proxyPort: Int = 0,
    val proxyUsername: String = "",
    val proxyPassword: String = "",
    val proxyPoolText: String = "",
    val proxyRawInput: String = "",
    val isTestingProxy: Boolean = false,
    val proxyTestResult: String? = null,
    val proxyTestSuccess: Boolean? = null,
    // Automation Preferences
    val autoCopyOtp: Boolean = true,
    val autoRefreshEnabled: Boolean = true,
    // API Health & Balance
    val apiHealth: ApiHealthInfo? = null,
    val isCheckingHealth: Boolean = false,
    val healthError: String? = null,
    val balance: BalanceData? = null,
    val isLoadingBalance: Boolean = false,
    val balanceError: String? = null,
    // Web Workspace (1..5 tabs)
    val webTabs: List<WebTabSession> = emptyList(),
    val activeTabId: Int? = null,
    val createdAccounts: List<CreatedAccountRecord> = emptyList(),
    val savedHistory: List<CreatedAccountRecord> = emptyList(),
    val showWebViews: Boolean = false,
    // Live UID Check WebView Dialog (dongvanfb.net/check_live_uid/)
    val liveCheckDialogOpen: Boolean = false,
    val liveCheckTargetUids: List<String> = emptyList(),
    val liveCheckLiveUids: Set<String> = emptySet(),
    val liveCheckDieUids: Set<String> = emptySet(),
    val liveCheckStatusText: String = "",
    val isLiveChecking: Boolean = false,
    // Ranges & Feed
    val selectedRangesTab: RangesSubTab = RangesSubTab.LIVE_FB,
    val liveRanges: List<RangeInfo> = emptyList(),
    val allRanges: List<RangeInfo> = emptyList(),
    val liveServices: List<LiveServiceInfo> = emptyList(),
    val liveFeed: List<LiveFeedItem> = emptyList(),
    val isLoadingRanges: Boolean = false,
    val rangesError: String? = null,
    // OTP History
    val otpHistory: List<OtpHistoryItem> = emptyList(),
    val isLoadingHistory: Boolean = false,
    val historyError: String? = null,
    // Global transient snackbar message & setup warning
    val snackbarMessage: String? = null,
    val setupErrorMessage: String? = null,
    val showTelegramJoinDialog: Boolean = false
) {
    val parsedWebCount: Int
        get() = webCountText.toIntOrNull()?.coerceIn(1, 5) ?: 1

    val configuredProxyEndpoint: com.example.network.ProxyEndpoint?
        get() = com.example.network.ProxyEndpoint(
            type = proxyProtocol,
            host = proxyHost.trim(),
            port = proxyPort,
            username = proxyUsername.trim(),
            password = proxyPassword
        ).takeIf { it.isValid }

    val configuredProxyPool: List<com.example.network.ProxyEndpoint>
        get() = com.example.network.ProxyParser.parsePool(
            proxyPoolText.ifBlank { proxyRawInput },
            proxyProtocol
        )

    val effectiveProxyRawInput: String
        get() = when {
            proxyRawInput.isNotBlank() -> proxyRawInput
            proxyPoolText.isNotBlank() -> proxyPoolText
            configuredProxyEndpoint != null -> configuredProxyEndpoint!!.toSingleLineInput()
            else -> ""
        }

    val hasValidProxyConfigured: Boolean
        get() = configuredProxyEndpoint != null || configuredProxyPool.isNotEmpty()

    val proxySummaryLabel: String
        get() = when {
            configuredProxyPool.size > 1 -> "Pool (${configuredProxyPool.size})"
            configuredProxyPool.size == 1 -> configuredProxyPool.first().shortLabel()
            configuredProxyEndpoint != null -> configuredProxyEndpoint!!.shortLabel()
            else -> "Not set"
        }

    val isApiReady: Boolean
        get() = apiKey.isNotBlank() &&
            baseUrl.isNotBlank() &&
            healthError == null &&
            apiHealth?.online != false &&
            balanceError == null

    val missingSetupItems: List<String>
        get() = buildList {
            if (!isApiReady) add("API")
            if (inputRange.isBlank()) add("Range")
            if (inputPassword.isBlank()) add("Password")
        }

    val activeTab: WebTabSession?
        get() = webTabs.firstOrNull { it.tabId == activeTabId } ?: webTabs.firstOrNull()

    val receivedOtpCountInTabs: Int
        get() = webTabs.count { it.receivedOtp != null }
}
