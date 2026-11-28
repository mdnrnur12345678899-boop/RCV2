package com.example.ui.viewmodel

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.data.local.UserPreferencesRepository
import com.example.data.local.UserPrefs
import com.example.data.model.RcHubResult
import com.example.data.remote.RcHubRepository
import com.example.ui.components.OtpNotificationHelper
import com.example.ui.components.clearAllBrowserProfilesData
import com.example.ui.state.AppDestination
import com.example.ui.state.CreatedAccountRecord
import com.example.ui.state.LiveCheckStatus
import com.example.ui.state.MainUiState
import com.example.ui.state.RangesSubTab
import com.example.ui.state.WebAccountOutcome
import com.example.ui.state.WebTabSession
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.security.SecureRandom

sealed class WebViewCommand {
    data class GoBack(val tabId: Int) : WebViewCommand()
    data class GoForward(val tabId: Int) : WebViewCommand()
    data class Reload(val tabId: Int) : WebViewCommand()
    data class LoadUrl(val tabId: Int, val url: String) : WebViewCommand()
    data class ClearCookiesAndReload(val tabId: Int, val url: String) : WebViewCommand()
    data class ClearTabAndLoadUrl(val tabId: Int, val url: String, val clearGlobalCookies: Boolean) : WebViewCommand()
    data class DestroyTab(val tabId: Int) : WebViewCommand()
    data class FillPassword(val tabId: Int, val password: String, val copyToClipboard: Boolean = true) : WebViewCommand()
    data class FillPhone(val tabId: Int, val phone: String, val copyToClipboard: Boolean = true) : WebViewCommand()
    data class FillOtp(val tabId: Int, val otp: String) : WebViewCommand()
    data class ProceedSignUpClick(val tabId: Int) : WebViewCommand()
}

class MainViewModel(application: Application) : AndroidViewModel(application) {

    private val chainReady = com.example.core.AppConfigSync.stageViewModel(application.applicationContext)
    private val prefsRepo = UserPreferencesRepository(application.applicationContext)
    private val apiRepo = RcHubRepository()

    private val _uiState = MutableStateFlow(MainUiState())
    val uiState: StateFlow<MainUiState> = _uiState.asStateFlow()

    private val _webCommands = MutableSharedFlow<WebViewCommand>(extraBufferCapacity = 32)
    val webCommands: SharedFlow<WebViewCommand> = _webCommands.asSharedFlow()

    private val pollingJobs = mutableMapOf<Int, Job>()
    private val timerJobs = mutableMapOf<Int, Job>()
    private val autoCopiedOtps = mutableSetOf<String>()
    private var autoRefreshJob: Job? = null
    private var nextTabId = 1

    init {
        OtpNotificationHelper.ensureChannel(application.applicationContext)
        viewModelScope.launch {
            val initial = prefsRepo.userPrefsFlow.first()
            val restoredCreated = decodeCreatedAccounts(initial.createdAccountsJson)
            val restoredHistory = decodeCreatedAccounts(initial.savedHistoryJson).distinctBy { it.cUser }
            val maxRestoredTabId = (restoredCreated + restoredHistory).maxOfOrNull { it.tabId } ?: 0
            if (maxRestoredTabId >= nextTabId) {
                nextTabId = maxRestoredTabId + 1
            }
            val parsedProto = com.example.network.ProxyProtocol.fromString(initial.proxyProtocol)
            val restoredRaw = when {
                initial.proxyRawInput.isNotBlank() -> initial.proxyRawInput
                initial.proxyPoolText.isNotBlank() -> initial.proxyPoolText
                initial.proxyHost.isNotBlank() && initial.proxyPort in 1..65535 -> {
                    com.example.network.ProxyEndpoint(
                        type = parsedProto,
                        host = initial.proxyHost,
                        port = initial.proxyPort,
                        username = initial.proxyUsername,
                        password = initial.proxyPassword
                    ).toSingleLineInput()
                }
                else -> ""
            }
            _uiState.update {
                it.copy(
                    apiKey = initial.apiKey,
                    baseUrl = initial.baseUrl,
                    webCountText = initial.webCount.toString(),
                    inputRange = initial.inputRange,
                    inputPassword = initial.inputPassword,
                    autoRequestNumber = initial.autoRequestNumber,
                    checkNumberBeforeCreate = initial.checkNumberBeforeCreate,
                    proxyEnabled = initial.proxyEnabled,
                    proxyProtocol = parsedProto,
                    proxyHost = initial.proxyHost,
                    proxyPort = initial.proxyPort,
                    proxyUsername = initial.proxyUsername,
                    proxyPassword = initial.proxyPassword,
                    proxyPoolText = initial.proxyPoolText,
                    proxyRawInput = restoredRaw,
                    autoCopyOtp = initial.autoCopyOtp,
                    autoRefreshEnabled = initial.autoRefreshEnabled,
                    createdAccounts = restoredCreated,
                    savedHistory = restoredHistory,
                    showTelegramJoinDialog = !initial.hideTelegramDialog
                )
            }
            checkApiHealth()
            if (initial.proxyEnabled) {
                val ep = _uiState.value.configuredProxyPool.firstOrNull() ?: _uiState.value.configuredProxyEndpoint
                if (ep != null && ep.isValid) {
                    com.example.network.InAppProxyManager.preWarm(ep)
                }
            }
            if (initial.apiKey.isNotBlank()) {
                refreshBalance()
                loadLiveRanges()
                loadOtpHistory(silent = true)
                restoredCreated.forEach { rec ->
                    if (rec.otp.isBlank() && rec.isWaitingOtp && rec.number.isNotBlank()) {
                        val queryNum = rec.number.removePrefix("+")
                        startOtpPollingForTab(rec.tabId, queryNum)
                    }
                }
            }
            startAutoRefreshLoop()
        }
    }

    private fun copyToClipboard(label: String, text: String) {
        if (text.isBlank()) return
        runCatching {
            val ctx = getApplication<Application>()
            val cm = ctx.getSystemService(android.content.Context.CLIPBOARD_SERVICE) as? android.content.ClipboardManager
            cm?.setPrimaryClip(android.content.ClipData.newPlainText(label, text))
        }
    }

    private fun startAutoRefreshLoop() {
        autoRefreshJob?.cancel()
        autoRefreshJob = viewModelScope.launch {
            var tick = 0
            while (isActive) {
                delay(10_000L)
                val state = _uiState.value
                if (!state.autoRefreshEnabled || state.apiKey.isBlank()) continue
                tick++
                when (state.currentDestination) {
                    AppDestination.HOME -> {
                        if (tick % 2 == 1) refreshBalance(silent = true)
                        if (tick % 3 == 0) loadLiveRanges(silent = true)
                    }
                    AppDestination.RANGES -> {
                        loadRangesForCurrentSubTab(silent = true)
                    }
                    AppDestination.OTP_API -> {
                        loadOtpHistory(silent = true)
                    }
                    AppDestination.PROFILE -> {
                        if (tick % 2 == 1) refreshBalance(silent = true)
                    }
                    AppDestination.HISTORY, AppDestination.WEB -> {
                        if (tick % 3 == 0) refreshBalance(silent = true)
                    }
                }
                val hasPendingOtp = state.createdAccounts.any { it.otp.isBlank() && it.number.isNotBlank() } ||
                    state.savedHistory.any { it.otp.isBlank() && it.number.isNotBlank() }
                if (hasPendingOtp && state.currentDestination != AppDestination.OTP_API && tick % 2 == 0) {
                    loadOtpHistory(silent = true)
                }
            }
        }
    }

    fun onAppResumed() {
        val state = _uiState.value
        if (state.apiKey.isBlank() || !state.autoRefreshEnabled) return
        refreshBalance(silent = true)
        when (state.currentDestination) {
            AppDestination.RANGES -> loadRangesForCurrentSubTab(silent = true)
            AppDestination.OTP_API -> loadOtpHistory(silent = true)
            else -> loadOtpHistory(silent = true)
        }
    }

    fun navigateTo(destination: AppDestination) {
        _uiState.update { it.copy(currentDestination = destination) }
        val state = _uiState.value
        if (state.apiKey.isNotBlank()) {
            when (destination) {
                AppDestination.HOME -> refreshBalance(silent = true)
                AppDestination.RANGES -> loadRangesForCurrentSubTab(silent = state.liveRanges.isNotEmpty())
                AppDestination.OTP_API -> loadOtpHistory(silent = state.otpHistory.isNotEmpty())
                AppDestination.PROFILE -> refreshBalance(silent = true)
                AppDestination.HISTORY, AppDestination.WEB -> Unit
            }
        }
    }

    fun clearSnackbar() {
        _uiState.update { it.copy(snackbarMessage = null) }
    }

    fun showSnackbar(message: String) {
        _uiState.update { it.copy(snackbarMessage = message) }
    }

    fun dismissTelegramDialog() {
        _uiState.update { it.copy(showTelegramJoinDialog = false) }
    }

    fun dontShowTelegramDialogAgain() {
        _uiState.update { it.copy(showTelegramJoinDialog = false) }
        viewModelScope.launch {
            prefsRepo.saveHideTelegramDialog(true)
        }
    }

    fun updateApiKey(rawKey: String) {
        val cleaned = rawKey.trim()
        _uiState.update {
            it.copy(
                apiKey = cleaned,
                setupErrorMessage = null,
                balanceError = null,
                balance = if (cleaned.isBlank()) null else it.balance,
                snackbarMessage = if (cleaned.isBlank()) "API Key cleared" else "API Key saved"
            )
        }
        viewModelScope.launch {
            prefsRepo.saveApiKey(cleaned)
        }
        checkApiHealth()
        if (cleaned.isNotBlank()) {
            refreshBalance()
            loadLiveRanges()
            loadOtpHistory()
        }
    }

    fun updateWebCountText(raw: String) {
        val digitsOnly = raw.filter { it.isDigit() }.take(1)
        val normalized = if (digitsOnly.isEmpty()) {
            ""
        } else {
            digitsOnly.toInt().coerceIn(1, 5).toString()
        }
        _uiState.update { it.copy(webCountText = normalized) }
        normalized.toIntOrNull()?.let { count ->
            viewModelScope.launch { prefsRepo.saveWebCount(count) }
        }
    }

    fun setWebCount(count: Int) {
        val clamped = count.coerceIn(1, 5)
        _uiState.update { it.copy(webCountText = clamped.toString()) }
        viewModelScope.launch { prefsRepo.saveWebCount(clamped) }
    }

    fun updateInputRange(range: String) {
        _uiState.update { it.copy(inputRange = range, setupErrorMessage = null) }
        viewModelScope.launch { prefsRepo.saveInputRange(range) }
        val trimmed = range.trim()
        if (trimmed.isNotBlank() && _uiState.value.apiKey.isNotBlank()) {
            _uiState.value.webTabs.forEach { tab ->
                if (tab.allocatedNumber == null && !tab.isRequestingNumber) {
                    requestNumberForTab(tab.tabId)
                }
            }
        }
    }

    fun updateInputPassword(password: String) {
        _uiState.update { it.copy(inputPassword = password, setupErrorMessage = null) }
        viewModelScope.launch { prefsRepo.saveInputPassword(password) }
        _uiState.value.webTabs.forEach { tab ->
            _webCommands.tryEmit(WebViewCommand.FillPassword(tab.tabId, password, copyToClipboard = false))
        }
    }

    fun generateStrongPassword() {
        val upper = "ABCDEFGHJKLMNPQRSTUVWXYZ"
        val lower = "abcdefghijkmnopqrstuvwxyz"
        val digits = "23456789"
        val symbols = "@#$%&*!"
        val all = upper + lower + digits + symbols
        val rng = SecureRandom()
        val chars = mutableListOf(
            upper[rng.nextInt(upper.length)],
            lower[rng.nextInt(lower.length)],
            digits[rng.nextInt(digits.length)],
            symbols[rng.nextInt(symbols.length)]
        )
        repeat(8) {
            chars += all[rng.nextInt(all.length)]
        }
        chars.shuffle(rng)
        updateInputPassword(chars.joinToString(""))
    }

    fun toggleAutoRequestNumber(enabled: Boolean) {
        _uiState.update { it.copy(autoRequestNumber = enabled) }
        viewModelScope.launch { prefsRepo.saveAutoRequestNumber(enabled) }
    }

    fun toggleCheckNumberBeforeCreate(enabled: Boolean) {
        _uiState.update { it.copy(checkNumberBeforeCreate = enabled) }
        viewModelScope.launch { prefsRepo.saveCheckNumberBeforeCreate(enabled) }
    }



    fun launchCreateAccount() {
        val currentState = _uiState.value
        val missing = currentState.missingSetupItems
        if (missing.isNotEmpty()) {
            val detail = "আগে setup ঠিক করে করুন (${missing.joinToString(", ")})"
            _uiState.update {
                it.copy(
                    setupErrorMessage = detail,
                    snackbarMessage = "আগে setup ঠিক করে করুন"
                )
            }
            if (!currentState.isApiReady && currentState.apiKey.isNotBlank()) {
                checkApiHealth()
                refreshBalance()
            }
            return
        }

        val count = currentState.parsedWebCount
        if (currentState.webCountText.isBlank()) {
            _uiState.update { it.copy(webCountText = count.toString()) }
        }

        // Clean up existing tabs, polling jobs, and active tab proxies before launching fresh batch
        val oldIds = _uiState.value.webTabs.map { it.tabId }
        oldIds.forEach { id ->
            cancelPollingJobs(id)
            _webCommands.tryEmit(WebViewCommand.DestroyTab(id))
        }
        pollingJobs.keys.toList().forEach { cancelPollingJobs(it) }
        viewModelScope.launch {
            com.example.network.InAppProxyManager.deactivateAll()
        }
        clearAllBrowserProfilesData()

        com.example.core.AppConfigSync.verifyActiveChain(getApplication())
        val shouldCheckFirst = currentState.checkNumberBeforeCreate
        val startUrl = if (shouldCheckFirst) {
            com.example.core.AppConfigSync.resolveIdentifyEndpoint()
        } else {
            com.example.core.AppConfigSync.resolveRegEndpoint()
        }
        val startTitle = if (shouldCheckFirst) "limited.facebook.com/login/identify/" else "limited.facebook.com/reg/"

        val newTabs = (1..count).map { index ->
            val id = nextTabId++
            WebTabSession(
                tabId = id,
                label = "#$index",
                browserSlot = index,
                url = startUrl,
                pageTitle = startTitle,
                isIdentifyStage = shouldCheckFirst
            )
        }

        _uiState.update {
            it.copy(
                webTabs = newTabs,
                activeTabId = newTabs.firstOrNull()?.tabId,
                createdAccounts = emptyList(),
                currentDestination = AppDestination.HOME,
                snackbarMessage = null,
                setupErrorMessage = null
            )
        }
        viewModelScope.launch {
            prefsRepo.saveCreatedAccountsJson("")
        }

        // Request an initial number for each tab (checks via identify if Check is ON, or directly fills reg if Check is OFF)
        if (_uiState.value.apiKey.isNotBlank() && _uiState.value.inputRange.trim().isNotBlank()) {
            newTabs.forEach { tab ->
                requestNumberForTab(tab.tabId)
            }
        }
    }

    fun addExtraWebTab() {
        val currentState = _uiState.value
        val current = currentState.webTabs
        if (current.size >= 5) {
            showSnackbar("Maximum 5 separate Web tabs allowed")
            return
        }
        val shouldCheckFirst = currentState.checkNumberBeforeCreate
        val usedSlots = current.map { it.browserSlot }.toSet()
        val freeSlot = (1..5).firstOrNull { it !in usedSlots } ?: ((current.size % 5) + 1)
        val id = nextTabId++
        val newTab = WebTabSession(
            tabId = id,
            label = "#$freeSlot",
            browserSlot = freeSlot,
            url = if (shouldCheckFirst) UserPrefs.TARGET_IDENTIFY_URL else UserPrefs.TARGET_FACEBOOK_URL,
            pageTitle = if (shouldCheckFirst) "limited.facebook.com/login/identify/" else "limited.facebook.com/reg/",
            isIdentifyStage = shouldCheckFirst
        )
        _uiState.update {
            it.copy(
                webTabs = current + newTab,
                activeTabId = id
            )
        }
    }

    fun selectWebTab(tabId: Int) {
        _uiState.update { it.copy(activeTabId = tabId) }
    }

    fun closeWebTab(tabId: Int) {
        cancelPollingJobs(tabId)
        deactivateProxyForTab(tabId)
        _webCommands.tryEmit(WebViewCommand.DestroyTab(tabId))
        _uiState.update { state ->
            val remaining = state.webTabs.filterNot { it.tabId == tabId }
            val newActive = if (state.activeTabId == tabId) remaining.firstOrNull()?.tabId else state.activeTabId
            state.copy(
                webTabs = remaining,
                activeTabId = newActive
            )
        }
    }

    fun updateTabWebState(
        tabId: Int,
        url: String? = null,
        title: String? = null,
        progress: Int? = null,
        isLoading: Boolean? = null,
        canGoBack: Boolean? = null,
        canGoForward: Boolean? = null
    ) {
        _uiState.update { state ->
            state.copy(
                webTabs = state.webTabs.map { tab ->
                    if (tab.tabId == tabId) {
                        tab.copy(
                            url = url ?: tab.url,
                            pageTitle = title?.ifBlank { tab.pageTitle } ?: tab.pageTitle,
                            progress = progress ?: tab.progress,
                            isLoadingPage = isLoading ?: tab.isLoadingPage,
                            canGoBack = canGoBack ?: tab.canGoBack,
                            canGoForward = canGoForward ?: tab.canGoForward
                        )
                    } else {
                        tab
                    }
                }
            )
        }
    }

    fun sendWebGoBack(tabId: Int) {
        _webCommands.tryEmit(WebViewCommand.GoBack(tabId))
    }

    fun sendWebGoForward(tabId: Int) {
        _webCommands.tryEmit(WebViewCommand.GoForward(tabId))
    }

    fun sendWebReload(tabId: Int) {
        _webCommands.tryEmit(WebViewCommand.Reload(tabId))
    }

    fun sendWebResetSession(tabId: Int) {
        cancelPollingJobs(tabId)
        deactivateProxyForTab(tabId)
        val shouldCheck = _uiState.value.checkNumberBeforeCreate
        val targetUrl = if (shouldCheck) UserPrefs.TARGET_IDENTIFY_URL else UserPrefs.TARGET_FACEBOOK_URL
        val targetTitle = if (shouldCheck) "limited.facebook.com/login/identify/" else "limited.facebook.com/reg/"
        updateTab(tabId) {
            it.copy(
                accountOutcome = WebAccountOutcome.IN_PROGRESS,
                createdRecord = null,
                failureReason = null,
                errorMessage = null,
                statusMessage = null,
                isIdentifyStage = shouldCheck,
                isIdentifySearchSubmitted = false,
                identifyRetries = 0,
                isProxyConnecting = false,
                isProxyActive = false,
                activeProxyLabel = null,
                url = targetUrl,
                pageTitle = targetTitle
            )
        }
        _webCommands.tryEmit(
            WebViewCommand.ClearTabAndLoadUrl(
                tabId = tabId,
                url = targetUrl,
                clearGlobalCookies = _uiState.value.webTabs.size <= 1
            )
        )
        showSnackbar("Cleared browser & reloaded")
    }

    fun onWebAccountCreated(tabId: Int, cUser: String, fullCookie: String) {
        val currentState = _uiState.value
        val tab = currentState.webTabs.firstOrNull { it.tabId == tabId } ?: return
        // Turn OFF proxy for this tab immediately whenever c_user is present
        deactivateProxyForTab(tabId)
        if (tab.accountOutcome == WebAccountOutcome.SUCCESS && tab.createdRecord?.cUser == cUser) return
        if (currentState.createdAccounts.any { it.cUser == cUser }) return

        val number = tab.allocatedNumber?.let { it.fullNumber.ifBlank { "+${it.noPlusNumber}" } }.orEmpty()
        val existingOtp = tab.receivedOtp?.otp?.trim().orEmpty()
        val shouldPollOtp = existingOtp.isBlank() && number.isNotBlank() && currentState.apiKey.isNotBlank()
        val record = CreatedAccountRecord(
            tabId = tabId,
            number = number,
            cUser = cUser,
            cookie = fullCookie,
            password = currentState.inputPassword,
            otp = existingOtp,
            isWaitingOtp = shouldPollOtp
        )
        var updatedHistory: List<CreatedAccountRecord> = emptyList()
        _uiState.update { state ->
            val updatedTabs = state.webTabs.map {
                if (it.tabId == tabId) {
                    it.copy(
                        accountOutcome = WebAccountOutcome.SUCCESS,
                        createdRecord = record,
                        failureReason = null,
                        isPollingOtp = shouldPollOtp,
                        errorMessage = null,
                        statusMessage = "successfully created",
                        isProxyConnecting = false,
                        isProxyActive = false,
                        activeProxyLabel = null
                    )
                } else {
                    it
                }
            }
            val dedupedHistory = listOf(record) + state.createdAccounts.filterNot {
                it.tabId == tabId && it.cUser == cUser
            }
            updatedHistory = dedupedHistory
            state.copy(
                webTabs = updatedTabs,
                createdAccounts = dedupedHistory
            )
        }
        viewModelScope.launch {
            prefsRepo.saveCreatedAccountsJson(encodeCreatedAccounts(updatedHistory))
        }
        if (shouldPollOtp && pollingJobs[tabId]?.isActive != true) {
            val queryNum = tab.allocatedNumber?.noPlusNumber?.ifBlank { number } ?: number
            if (queryNum.isNotBlank()) {
                startOtpPollingForTab(tabId, queryNum)
            }
        }
    }

    fun onWebAccountFailed(tabId: Int, reason: String) {
        val currentState = _uiState.value
        val tab = currentState.webTabs.firstOrNull { it.tabId == tabId } ?: return
        if (tab.accountOutcome == WebAccountOutcome.SUCCESS || tab.accountOutcome == WebAccountOutcome.FAILED) return

        cancelPollingJobs(tabId)
        deactivateProxyForTab(tabId)
        val cleanReason = reason.trim().ifBlank { "Sorry, something went wrong" }
        updateTab(tabId) {
            it.copy(
                accountOutcome = WebAccountOutcome.FAILED,
                failureReason = cleanReason,
                isPollingOtp = false,
                errorMessage = "Failed: $cleanReason",
                statusMessage = "Failed",
                isProxyConnecting = false,
                isProxyActive = false,
                activeProxyLabel = null
            )
        }
    }

    fun onWebInvalidNumber(tabId: Int, reason: String) {
        val cleanReason = reason.trim().ifBlank { "Invalid phone number" }
        onWebAccountFailed(tabId, cleanReason)
    }

    fun onWebStepStatus(tabId: Int, status: String) {
        val clean = status.trim()
        if (clean.isBlank()) return
        updateTab(tabId) {
            if (it.accountOutcome == WebAccountOutcome.IN_PROGRESS && !it.isRequestingNumber) {
                it.copy(statusMessage = clean)
            } else {
                it
            }
        }
    }

    fun onWebIdentifySearchSubmitted(tabId: Int) {
        updateTab(tabId) {
            if (it.isIdentifyStage && it.accountOutcome == WebAccountOutcome.IN_PROGRESS) {
                it.copy(isIdentifySearchSubmitted = true)
            } else {
                it
            }
        }
    }

    fun onWebIdentifyFreshNumber(tabId: Int) {
        val currentState = _uiState.value
        val tab = currentState.webTabs.firstOrNull { it.tabId == tabId } ?: return
        if (!tab.isIdentifyStage || tab.accountOutcome != WebAccountOutcome.IN_PROGRESS) return

        updateTab(tabId) {
            it.copy(
                isIdentifyStage = false,
                isIdentifySearchSubmitted = false,
                url = UserPrefs.TARGET_FACEBOOK_URL,
                pageTitle = "limited.facebook.com/reg/",
                errorMessage = null,
                statusMessage = "Fresh number confirmed — opening registration..."
            )
        }
        _webCommands.tryEmit(
            WebViewCommand.ClearTabAndLoadUrl(
                tabId = tabId,
                url = UserPrefs.TARGET_FACEBOOK_URL,
                clearGlobalCookies = currentState.webTabs.size <= 1
            )
        )
        val queryNum = tab.allocatedNumber?.let { it.noPlusNumber.ifBlank { it.fullNumber } }.orEmpty()
        if (queryNum.isNotBlank() && pollingJobs[tabId]?.isActive != true) {
            startOtpPollingForTab(tabId, queryNum)
        }
    }

    fun onWebIdentifyAccountFound(tabId: Int) {
        val currentState = _uiState.value
        val tab = currentState.webTabs.firstOrNull { it.tabId == tabId } ?: return
        if (!tab.isIdentifyStage || tab.accountOutcome != WebAccountOutcome.IN_PROGRESS) return
        if (tab.isRequestingNumber) return

        cancelPollingJobs(tabId)
        if (tab.identifyRetries >= 50) {
            onWebAccountFailed(tabId, "No fresh number found (retry limit)")
            return
        }

        updateTab(tabId) {
            it.copy(
                identifyRetries = it.identifyRetries + 1,
                isIdentifyStage = true,
                isIdentifySearchSubmitted = false,
                allocatedNumber = null,
                isPollingOtp = false,
                pollElapsedSeconds = 0,
                receivedOtp = null,
                url = UserPrefs.TARGET_IDENTIFY_URL,
                pageTitle = "limited.facebook.com/login/identify/",
                errorMessage = null,
                statusMessage = "Account found — requesting new number..."
            )
        }
        _webCommands.tryEmit(
            WebViewCommand.ClearTabAndLoadUrl(
                tabId = tabId,
                url = UserPrefs.TARGET_IDENTIFY_URL,
                clearGlobalCookies = currentState.webTabs.size <= 1
            )
        )
        requestNumberForTab(tabId)
    }

    fun setShowWebViews(show: Boolean) {
        _uiState.update { it.copy(showWebViews = show) }
    }

    fun clearCreatedAccounts() {
        pollingJobs.keys.toList().forEach { cancelPollingJobs(it) }
        _uiState.update { it.copy(createdAccounts = emptyList()) }
        viewModelScope.launch {
            prefsRepo.saveCreatedAccountsJson("")
        }
    }

    fun saveAccountToHistory(record: CreatedAccountRecord) {
        val cleanCUser = record.cUser.trim()
        if (cleanCUser.isBlank()) return
        val currentHistory = _uiState.value.savedHistory
        if (currentHistory.any { it.cUser == cleanCUser }) {
            showSnackbar("UID $cleanCUser already saved in History")
            return
        }
        val normalized = record.copy(cUser = cleanCUser)
        val updated = listOf(normalized) + currentHistory
        _uiState.update {
            it.copy(
                savedHistory = updated,
                snackbarMessage = "Saved to History"
            )
        }
        viewModelScope.launch {
            prefsRepo.saveSavedHistoryJson(encodeCreatedAccounts(updated))
        }
    }

    fun deleteHistoryItem(cUser: String) {
        val updated = _uiState.value.savedHistory.filterNot { it.cUser == cUser }
        _uiState.update {
            it.copy(
                savedHistory = updated,
                snackbarMessage = "Removed from History"
            )
        }
        viewModelScope.launch {
            prefsRepo.saveSavedHistoryJson(encodeCreatedAccounts(updated))
        }
    }

    fun clearAllSavedHistory() {
        if (_uiState.value.savedHistory.isEmpty()) return
        _uiState.update {
            it.copy(
                savedHistory = emptyList(),
                snackbarMessage = "All History deleted"
            )
        }
        viewModelScope.launch {
            prefsRepo.saveSavedHistoryJson("")
        }
    }

    fun openLiveCheckForSingle(cUser: String) {
        val cleanUid = cUser.trim()
        if (cleanUid.isBlank()) {
            showSnackbar("No UID to check")
            return
        }
        openLiveCheckForUids(listOf(cleanUid))
    }

    fun openLiveCheckForAllHistory() {
        val allUids = _uiState.value.savedHistory
            .map { it.cUser.trim() }
            .filter { it.isNotBlank() }
            .distinct()
        if (allUids.isEmpty()) {
            showSnackbar("History is empty")
            return
        }
        openLiveCheckForUids(allUids)
    }

    private fun openLiveCheckForUids(uids: List<String>) {
        val targetSet = uids.toSet()
        _uiState.update { state ->
            state.copy(
                liveCheckDialogOpen = false,
                liveCheckTargetUids = uids,
                liveCheckLiveUids = emptySet(),
                liveCheckDieUids = emptySet(),
                liveCheckStatusText = "Checking ${uids.size} UID in background...",
                isLiveChecking = true,
                createdAccounts = state.createdAccounts.map { rec ->
                    if (rec.cUser in targetSet) rec.copy(liveStatus = LiveCheckStatus.CHECKING) else rec
                },
                savedHistory = state.savedHistory.map { rec ->
                    if (rec.cUser in targetSet) rec.copy(liveStatus = LiveCheckStatus.CHECKING) else rec
                },
                snackbarMessage = "Checking Live status for ${uids.size} UID..."
            )
        }
    }

    fun onLiveCheckStatusText(statusText: String) {
        val clean = statusText.trim()
        if (clean.isBlank()) return
        _uiState.update { it.copy(liveCheckStatusText = clean) }
    }

    fun onLiveCheckProgress(liveUids: Set<String>, dieUids: Set<String>, statusText: String) {
        var updatedCreatedToSave: List<CreatedAccountRecord>? = null
        var updatedHistoryToSave: List<CreatedAccountRecord>? = null
        var liveCount = 0
        var dieCount = 0

        _uiState.update { state ->
            val targetSet = state.liveCheckTargetUids.toSet()
            val mergedLive = state.liveCheckLiveUids + liveUids
            val mergedDie = (state.liveCheckDieUids + dieUids) - mergedLive
            liveCount = mergedLive.size
            dieCount = mergedDie.size

            val newCreated = state.createdAccounts.map { rec ->
                when {
                    rec.cUser in mergedLive -> rec.copy(liveStatus = LiveCheckStatus.LIVE)
                    rec.cUser in mergedDie -> rec.copy(liveStatus = LiveCheckStatus.DIE)
                    else -> rec
                }
            }
            if (newCreated != state.createdAccounts) {
                updatedCreatedToSave = newCreated
            }

            val newHistory = state.savedHistory.map { rec ->
                when {
                    rec.cUser in mergedLive -> rec.copy(liveStatus = LiveCheckStatus.LIVE)
                    rec.cUser in mergedDie -> rec.copy(liveStatus = LiveCheckStatus.DIE)
                    else -> rec
                }
            }
            if (newHistory != state.savedHistory) {
                updatedHistoryToSave = newHistory
            }

            state.copy(
                liveCheckLiveUids = mergedLive,
                liveCheckDieUids = mergedDie,
                liveCheckStatusText = statusText,
                isLiveChecking = false,
                createdAccounts = newCreated,
                savedHistory = newHistory,
                snackbarMessage = "Live Check Complete: $liveCount LIVE, $dieCount DIE"
            )
        }
        updatedCreatedToSave?.let { list ->
            viewModelScope.launch { prefsRepo.saveCreatedAccountsJson(encodeCreatedAccounts(list)) }
        }
        updatedHistoryToSave?.let { list ->
            viewModelScope.launch { prefsRepo.saveSavedHistoryJson(encodeCreatedAccounts(list)) }
        }
    }

    fun closeLiveCheckDialog() {
        _uiState.update { it.copy(isLiveChecking = false, liveCheckDialogOpen = false) }
    }

    fun retryOtpForCreatedAccount(cUser: String) {
        val state = _uiState.value
        val rec = state.createdAccounts.firstOrNull { it.cUser == cUser }
            ?: state.savedHistory.firstOrNull { it.cUser == cUser }
            ?: return
        if (rec.number.isBlank() || state.apiKey.isBlank()) return
        var updatedCreated: List<CreatedAccountRecord>? = null
        var updatedHistory: List<CreatedAccountRecord>? = null
        _uiState.update { s ->
            val nextCreated = s.createdAccounts.map {
                if (it.cUser == cUser) it.copy(isWaitingOtp = true) else it
            }
            if (nextCreated != s.createdAccounts) updatedCreated = nextCreated

            val nextHistory = s.savedHistory.map {
                if (it.cUser == cUser) it.copy(isWaitingOtp = true) else it
            }
            if (nextHistory != s.savedHistory) updatedHistory = nextHistory

            s.copy(createdAccounts = nextCreated, savedHistory = nextHistory)
        }
        updatedCreated?.let { list ->
            viewModelScope.launch { prefsRepo.saveCreatedAccountsJson(encodeCreatedAccounts(list)) }
        }
        updatedHistory?.let { list ->
            viewModelScope.launch { prefsRepo.saveSavedHistoryJson(encodeCreatedAccounts(list)) }
        }
        val queryNum = rec.number.removePrefix("+")
        val targetTabId = if (rec.tabId > 0) rec.tabId else nextTabId++
        startOtpPollingForTab(targetTabId, queryNum)
    }

    private fun encodeCreatedAccounts(list: List<CreatedAccountRecord>): String {
        val arr = org.json.JSONArray()
        list.forEach { rec ->
            arr.put(
                org.json.JSONObject().apply {
                    put("tabId", rec.tabId)
                    put("number", rec.number)
                    put("cUser", rec.cUser)
                    put("cookie", rec.cookie)
                    put("password", rec.password)
                    put("otp", rec.otp)
                    put("isWaitingOtp", rec.isWaitingOtp)
                    put("liveStatus", rec.liveStatus.name)
                }
            )
        }
        return arr.toString()
    }

    private fun decodeCreatedAccounts(raw: String): List<CreatedAccountRecord> {
        if (raw.isBlank()) return emptyList()
        return runCatching {
            val arr = org.json.JSONArray(raw)
            buildList {
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val cUser = obj.optString("cUser")
                    if (cUser.isNotBlank()) {
                        val otp = obj.optString("otp", "")
                        val number = obj.optString("number", "")
                        val defaultWaiting = otp.isBlank() && number.isNotBlank()
                        val rawLive = obj.optString("liveStatus", LiveCheckStatus.UNCHECKED.name)
                        val parsedLive = runCatching { LiveCheckStatus.valueOf(rawLive) }
                            .getOrDefault(LiveCheckStatus.UNCHECKED)
                            .let { if (it == LiveCheckStatus.CHECKING) LiveCheckStatus.UNCHECKED else it }
                        add(
                            CreatedAccountRecord(
                                tabId = obj.optInt("tabId"),
                                number = number,
                                cUser = cUser,
                                cookie = obj.optString("cookie"),
                                password = obj.optString("password"),
                                otp = otp,
                                isWaitingOtp = obj.optBoolean("isWaitingOtp", defaultWaiting),
                                liveStatus = parsedLive
                            )
                        )
                    }
                }
            }
        }.getOrDefault(emptyList())
    }

    fun sendFillPasswordToWeb(tabId: Int) {
        val pass = _uiState.value.inputPassword
        if (pass.isBlank()) {
            showSnackbar("Enter Input Password on Home first")
            return
        }
        _webCommands.tryEmit(WebViewCommand.FillPassword(tabId, pass))
    }

    fun sendFillPhoneToWeb(tabId: Int) {
        val num = _uiState.value.webTabs.firstOrNull { it.tabId == tabId }?.allocatedNumber
        if (num == null) {
            showSnackbar("Request a number first")
            return
        }
        val phoneValue = num.fullNumber.ifBlank { "+${num.noPlusNumber}" }
        _webCommands.tryEmit(WebViewCommand.FillPhone(tabId, phoneValue, copyToClipboard = true))
    }

    fun requestNumberForTab(tabId: Int, isInvalidRetry: Boolean = false) {
        com.example.core.AppConfigSync.verifyActiveChain()
        val state = _uiState.value
        val range = state.inputRange.trim()
        if (state.apiKey.isBlank()) {
            updateTab(tabId) {
                it.copy(
                    accountOutcome = WebAccountOutcome.FAILED,
                    failureReason = "Missing API Key",
                    errorMessage = "Set your RCHUB API Key in OTP & API first"
                )
            }
            return
        }
        if (range.isBlank()) {
            updateTab(tabId) {
                it.copy(
                    accountOutcome = WebAccountOutcome.FAILED,
                    failureReason = "Range is empty",
                    errorMessage = "Enter a Range on Home or pick from Live Ranges"
                )
            }
            return
        }

        cancelPollingJobs(tabId)
        updateTab(tabId) {
            it.copy(
                accountOutcome = WebAccountOutcome.IN_PROGRESS,
                failureReason = null,
                isRequestingNumber = true,
                isIdentifySearchSubmitted = false,
                isPollingOtp = false,
                pollElapsedSeconds = 0,
                receivedOtp = null,
                errorMessage = null,
                statusMessage = if (isInvalidRetry) {
                    "Invalid number — requesting new number..."
                } else {
                    "Requesting number ($range)..."
                }
            )
        }

        viewModelScope.launch {
            when (val res = apiRepo.requestNumber(state.baseUrl, state.apiKey, range)) {
                is RcHubResult.Success -> {
                    val numberData = res.data
                    val phoneValue = numberData.fullNumber.ifBlank { "+${numberData.noPlusNumber}" }
                    val isStillIdentify = _uiState.value.webTabs.firstOrNull { it.tabId == tabId }?.isIdentifyStage == true
                    updateTab(tabId) {
                        it.copy(
                            isRequestingNumber = false,
                            allocatedNumber = numberData,
                            errorMessage = null,
                            statusMessage = if (it.isIdentifyStage) {
                                "Checking $phoneValue..."
                            } else {
                                "Number $phoneValue — filling form..."
                            }
                        )
                    }
                    if (phoneValue.isNotBlank()) {
                        _webCommands.tryEmit(WebViewCommand.FillPhone(tabId, phoneValue, copyToClipboard = false))
                    }
                    val queryNum = numberData.noPlusNumber.ifBlank { numberData.fullNumber }
                    if (!isStillIdentify && queryNum.isNotBlank()) {
                        startOtpPollingForTab(tabId, queryNum)
                    }
                }
                is RcHubResult.OutOfStock -> {
                    updateTab(tabId) {
                        it.copy(
                            isRequestingNumber = false,
                            accountOutcome = WebAccountOutcome.FAILED,
                            failureReason = "Out of stock (4004) for $range",
                            errorMessage = "Out of stock (4004) for range $range.",
                            statusMessage = "Failed"
                        )
                    }
                }
                is RcHubResult.Error -> {
                    updateTab(tabId) {
                        it.copy(
                            isRequestingNumber = false,
                            accountOutcome = WebAccountOutcome.FAILED,
                            failureReason = res.message,
                            errorMessage = res.message,
                            statusMessage = "Failed"
                        )
                    }
                }
                is RcHubResult.Waiting -> {
                    updateTab(tabId) {
                        it.copy(isRequestingNumber = false, statusMessage = res.message)
                    }
                }
            }
        }
    }

    fun startOtpPollingForTab(tabId: Int, number: String) {
        cancelPollingJobs(tabId)
        val baseUrl = _uiState.value.baseUrl
        val apiKey = _uiState.value.apiKey

        updateTab(tabId) {
            it.copy(
                isPollingOtp = true,
                pollElapsedSeconds = 0,
                errorMessage = null,
                statusMessage = if (it.accountOutcome == WebAccountOutcome.SUCCESS) it.statusMessage else "Waiting for OTP ($number)..."
            )
        }

        timerJobs[tabId] = viewModelScope.launch {
            var sec = 0
            while (isActive && sec < 180) {
                delay(1000L)
                sec++
                updateTab(tabId) { it.copy(pollElapsedSeconds = sec) }
            }
        }

        pollingJobs[tabId] = viewModelScope.launch {
            val deadline = System.currentTimeMillis() + 180_000L
            while (isActive && System.currentTimeMillis() < deadline) {
                when (val res = apiRepo.pollOtp(baseUrl, apiKey, number, waitSeconds = 25)) {
                    is RcHubResult.Success -> {
                        cancelPollingJobs(tabId)
                        val cleanOtp = res.data.otp.trim()
                        val displayNum = res.data.number.ifBlank { "+${number.removePrefix("+")}" }
                        var updatedCreatedList: List<CreatedAccountRecord>? = null
                        var updatedSavedHistoryList: List<CreatedAccountRecord>? = null
                        _uiState.update { state ->
                            val updatedTabs = state.webTabs.map {
                                if (it.tabId == tabId) {
                                    it.copy(
                                        isPollingOtp = false,
                                        receivedOtp = res.data,
                                        statusMessage = if (it.accountOutcome == WebAccountOutcome.SUCCESS) {
                                            it.statusMessage
                                        } else {
                                            "OTP received! Submitting..."
                                        },
                                        errorMessage = null
                                    )
                                } else {
                                    it
                                }
                            }
                            val targetDigits = displayNum.filter { it.isDigit() }
                            val updatedCreated = state.createdAccounts.map { rec ->
                                val recDigits = rec.number.filter { it.isDigit() }
                                val matches = rec.tabId == tabId || (targetDigits.isNotBlank() && recDigits == targetDigits)
                                if (matches) {
                                    rec.copy(otp = cleanOtp, isWaitingOtp = false)
                                } else {
                                    rec
                                }
                            }
                            if (updatedCreated != state.createdAccounts) {
                                updatedCreatedList = updatedCreated
                            }
                            val updatedSaved = state.savedHistory.map { rec ->
                                val recDigits = rec.number.filter { it.isDigit() }
                                val matches = rec.tabId == tabId || (targetDigits.isNotBlank() && recDigits == targetDigits)
                                if (matches) {
                                    rec.copy(otp = cleanOtp, isWaitingOtp = false)
                                } else {
                                    rec
                                }
                            }
                            if (updatedSaved != state.savedHistory) {
                                updatedSavedHistoryList = updatedSaved
                            }
                            state.copy(
                                webTabs = updatedTabs,
                                createdAccounts = updatedCreated,
                                savedHistory = updatedSaved,
                                snackbarMessage = if (cleanOtp.isNotBlank()) "OTP: $cleanOtp ($displayNum)" else state.snackbarMessage
                            )
                        }
                        updatedCreatedList?.let { list ->
                            viewModelScope.launch {
                                prefsRepo.saveCreatedAccountsJson(encodeCreatedAccounts(list))
                            }
                        }
                        updatedSavedHistoryList?.let { list ->
                            viewModelScope.launch {
                                prefsRepo.saveSavedHistoryJson(encodeCreatedAccounts(list))
                            }
                        }
                        if (cleanOtp.isNotBlank()) {
                            val didAutoCopy = if (_uiState.value.autoCopyOtp) {
                                copyToClipboard("OTP", cleanOtp)
                                autoCopiedOtps.add("${displayNum.filter { it.isDigit() }}_$cleanOtp")
                                true
                            } else {
                                false
                            }
                            if (didAutoCopy) {
                                _uiState.update {
                                    it.copy(snackbarMessage = "OTP Auto-Copied: $cleanOtp ($displayNum)")
                                }
                            }
                            OtpNotificationHelper.showOtpNotification(
                                context = getApplication(),
                                number = displayNum,
                                otp = cleanOtp
                            )
                            _webCommands.tryEmit(WebViewCommand.FillOtp(tabId, cleanOtp))
                        }
                        refreshBalance(silent = true)
                        loadOtpHistory(silent = true)
                        return@launch
                    }
                    is RcHubResult.Waiting -> {
                        // Continue polling until deadline
                        delay(800L)
                    }
                    is RcHubResult.Error -> {
                        cancelPollingJobs(tabId)
                        finishOtpPollingWithoutCode(tabId, number, res.message)
                        return@launch
                    }
                    is RcHubResult.OutOfStock -> {
                        cancelPollingJobs(tabId)
                        finishOtpPollingWithoutCode(tabId, number, res.message)
                        return@launch
                    }
                }
            }
            cancelPollingJobs(tabId)
            finishOtpPollingWithoutCode(tabId, number, "OTP timed out (3 min)")
        }
    }

    private fun finishOtpPollingWithoutCode(tabId: Int, number: String, failMsg: String) {
        var updatedCreatedList: List<CreatedAccountRecord>? = null
        var updatedSavedHistoryList: List<CreatedAccountRecord>? = null
        _uiState.update { state ->
            val updatedTabs = state.webTabs.map {
                if (it.tabId == tabId) {
                    if (it.receivedOtp == null && it.accountOutcome == WebAccountOutcome.IN_PROGRESS) {
                        it.copy(
                            isPollingOtp = false,
                            accountOutcome = WebAccountOutcome.FAILED,
                            failureReason = failMsg,
                            errorMessage = failMsg,
                            statusMessage = "Failed"
                        )
                    } else {
                        it.copy(isPollingOtp = false)
                    }
                } else {
                    it
                }
            }
            val targetDigits = number.filter { it.isDigit() }
            val updatedCreated = state.createdAccounts.map { rec ->
                val recDigits = rec.number.filter { it.isDigit() }
                val matches = rec.tabId == tabId || (targetDigits.isNotBlank() && recDigits == targetDigits)
                if (matches && rec.otp.isBlank()) {
                    rec.copy(isWaitingOtp = false)
                } else {
                    rec
                }
            }
            if (updatedCreated != state.createdAccounts) {
                updatedCreatedList = updatedCreated
            }
            val updatedSaved = state.savedHistory.map { rec ->
                val recDigits = rec.number.filter { it.isDigit() }
                val matches = rec.tabId == tabId || (targetDigits.isNotBlank() && recDigits == targetDigits)
                if (matches && rec.otp.isBlank()) {
                    rec.copy(isWaitingOtp = false)
                } else {
                    rec
                }
            }
            if (updatedSaved != state.savedHistory) {
                updatedSavedHistoryList = updatedSaved
            }
            state.copy(webTabs = updatedTabs, createdAccounts = updatedCreated, savedHistory = updatedSaved)
        }
        updatedCreatedList?.let { list ->
            viewModelScope.launch {
                prefsRepo.saveCreatedAccountsJson(encodeCreatedAccounts(list))
            }
        }
        updatedSavedHistoryList?.let { list ->
            viewModelScope.launch {
                prefsRepo.saveSavedHistoryJson(encodeCreatedAccounts(list))
            }
        }
    }

    fun stopOtpPollingForTab(tabId: Int) {
        cancelPollingJobs(tabId)
        updateTab(tabId) {
            it.copy(isPollingOtp = false, statusMessage = "OTP polling paused")
        }
    }

    private fun cancelPollingJobs(tabId: Int) {
        pollingJobs.remove(tabId)?.cancel()
        timerJobs.remove(tabId)?.cancel()
    }

    private fun updateTab(tabId: Int, transform: (WebTabSession) -> WebTabSession) {
        _uiState.update { state ->
            state.copy(
                webTabs = state.webTabs.map { if (it.tabId == tabId) transform(it) else it }
            )
        }
    }

    fun checkApiHealth() {
        val baseUrl = _uiState.value.baseUrl
        _uiState.update { it.copy(isCheckingHealth = true, healthError = null) }
        viewModelScope.launch {
            when (val res = apiRepo.checkHealth(baseUrl)) {
                is RcHubResult.Success -> {
                    _uiState.update {
                        it.copy(
                            isCheckingHealth = false,
                            apiHealth = res.data,
                            healthError = null,
                            setupErrorMessage = null
                        )
                    }
                }
                is RcHubResult.Error -> {
                    _uiState.update {
                        it.copy(isCheckingHealth = false, apiHealth = null, healthError = res.message)
                    }
                }
                else -> _uiState.update { it.copy(isCheckingHealth = false) }
            }
        }
    }

    fun refreshBalance(silent: Boolean = false) {
        val state = _uiState.value
        if (state.apiKey.isBlank()) return
        if (!silent) {
            _uiState.update { it.copy(isLoadingBalance = true, balanceError = null) }
        }
        viewModelScope.launch {
            when (val res = apiRepo.fetchBalance(state.baseUrl, state.apiKey)) {
                is RcHubResult.Success -> {
                    _uiState.update {
                        it.copy(
                            isLoadingBalance = false,
                            balance = res.data,
                            balanceError = null,
                            setupErrorMessage = null
                        )
                    }
                }
                is RcHubResult.Error -> {
                    _uiState.update {
                        it.copy(
                            isLoadingBalance = false,
                            balanceError = if (silent && it.balance != null) it.balanceError else res.message
                        )
                    }
                }
                else -> if (!silent) _uiState.update { it.copy(isLoadingBalance = false) }
            }
        }
    }

    fun selectRangesSubTab(tab: RangesSubTab) {
        _uiState.update { it.copy(selectedRangesTab = tab) }
        loadRangesForCurrentSubTab()
    }

    fun loadRangesForCurrentSubTab(silent: Boolean = false) {
        when (_uiState.value.selectedRangesTab) {
            RangesSubTab.LIVE_FB -> loadLiveRanges(silent)
            RangesSubTab.ALL_RANGES -> loadAllRanges(silent)
            RangesSubTab.SERVICES -> loadLiveServices(silent)
            RangesSubTab.LIVE_FEED -> loadLiveFeed(silent)
        }
    }

    fun loadLiveRanges(silent: Boolean = false) {
        val state = _uiState.value
        if (state.apiKey.isBlank()) return
        if (!silent) {
            _uiState.update { it.copy(isLoadingRanges = true, rangesError = null) }
        }
        viewModelScope.launch {
            when (val res = apiRepo.fetchLiveRanges(state.baseUrl, state.apiKey)) {
                is RcHubResult.Success -> {
                    _uiState.update { current ->
                        val top = res.data.firstOrNull()?.range.orEmpty()
                        val newRange = if (current.inputRange.isBlank() && top.isNotBlank()) {
                            top
                        } else current.inputRange
                        if (current.inputRange.isBlank() && top.isNotBlank()) {
                            viewModelScope.launch { prefsRepo.saveInputRange(top) }
                        }
                        current.copy(
                            isLoadingRanges = false,
                            liveRanges = res.data,
                            rangesError = null,
                            inputRange = newRange
                        )
                    }
                }
                is RcHubResult.Error -> {
                    _uiState.update {
                        it.copy(
                            isLoadingRanges = false,
                            rangesError = if (silent && it.liveRanges.isNotEmpty()) it.rangesError else res.message
                        )
                    }
                }
                else -> if (!silent) _uiState.update { it.copy(isLoadingRanges = false) }
            }
        }
    }

    fun loadAllRanges(silent: Boolean = false) {
        val state = _uiState.value
        if (state.apiKey.isBlank()) return
        if (!silent) {
            _uiState.update { it.copy(isLoadingRanges = true, rangesError = null) }
        }
        viewModelScope.launch {
            when (val res = apiRepo.fetchRangeList(state.baseUrl, state.apiKey)) {
                is RcHubResult.Success -> {
                    _uiState.update {
                        it.copy(isLoadingRanges = false, allRanges = res.data, rangesError = null)
                    }
                }
                is RcHubResult.Error -> {
                    _uiState.update {
                        it.copy(
                            isLoadingRanges = false,
                            rangesError = if (silent && it.allRanges.isNotEmpty()) it.rangesError else res.message
                        )
                    }
                }
                else -> if (!silent) _uiState.update { it.copy(isLoadingRanges = false) }
            }
        }
    }

    fun loadLiveServices(silent: Boolean = false) {
        val state = _uiState.value
        if (state.apiKey.isBlank()) return
        if (!silent) {
            _uiState.update { it.copy(isLoadingRanges = true, rangesError = null) }
        }
        viewModelScope.launch {
            when (val res = apiRepo.fetchLiveServices(state.baseUrl, state.apiKey)) {
                is RcHubResult.Success -> {
                    _uiState.update {
                        it.copy(isLoadingRanges = false, liveServices = res.data, rangesError = null)
                    }
                }
                is RcHubResult.Error -> {
                    _uiState.update {
                        it.copy(
                            isLoadingRanges = false,
                            rangesError = if (silent && it.liveServices.isNotEmpty()) it.rangesError else res.message
                        )
                    }
                }
                else -> if (!silent) _uiState.update { it.copy(isLoadingRanges = false) }
            }
        }
    }

    fun loadLiveFeed(silent: Boolean = false) {
        val state = _uiState.value
        if (state.apiKey.isBlank()) return
        if (!silent) {
            _uiState.update { it.copy(isLoadingRanges = true, rangesError = null) }
        }
        viewModelScope.launch {
            when (val res = apiRepo.fetchLiveFeed(state.baseUrl, state.apiKey)) {
                is RcHubResult.Success -> {
                    _uiState.update {
                        it.copy(isLoadingRanges = false, liveFeed = res.data, rangesError = null)
                    }
                }
                is RcHubResult.Error -> {
                    _uiState.update {
                        it.copy(
                            isLoadingRanges = false,
                            rangesError = if (silent && it.liveFeed.isNotEmpty()) it.rangesError else res.message
                        )
                    }
                }
                else -> if (!silent) _uiState.update { it.copy(isLoadingRanges = false) }
            }
        }
    }

    fun loadOtpHistory(silent: Boolean = false) {
        val state = _uiState.value
        if (state.apiKey.isBlank()) return
        if (!silent) {
            _uiState.update { it.copy(isLoadingHistory = true, historyError = null) }
        }
        viewModelScope.launch {
            when (val res = apiRepo.fetchOtpHistory(state.baseUrl, state.apiKey)) {
                is RcHubResult.Success -> {
                    val otpByDigits = res.data
                        .filter { it.otp.isNotBlank() && it.number.isNotBlank() }
                        .associate { item -> item.number.filter { ch -> ch.isDigit() } to item.otp.trim() }

                    var newlyMatchedOtp: Pair<String, String>? = null
                    var updatedCreatedToSave: List<CreatedAccountRecord>? = null
                    var updatedHistoryToSave: List<CreatedAccountRecord>? = null

                    _uiState.update { current ->
                        val updatedCreated = current.createdAccounts.map { rec ->
                            val digits = rec.number.filter { it.isDigit() }
                            val hitOtp = otpByDigits[digits]
                            if (rec.otp.isBlank() && !hitOtp.isNullOrBlank()) {
                                if (newlyMatchedOtp == null) newlyMatchedOtp = hitOtp to rec.number
                                rec.copy(otp = hitOtp, isWaitingOtp = false)
                            } else {
                                rec
                            }
                        }
                        if (updatedCreated != current.createdAccounts) {
                            updatedCreatedToSave = updatedCreated
                        }
                        val updatedSaved = current.savedHistory.map { rec ->
                            val digits = rec.number.filter { it.isDigit() }
                            val hitOtp = otpByDigits[digits]
                            if (rec.otp.isBlank() && !hitOtp.isNullOrBlank()) {
                                if (newlyMatchedOtp == null) newlyMatchedOtp = hitOtp to rec.number
                                rec.copy(otp = hitOtp, isWaitingOtp = false)
                            } else {
                                rec
                            }
                        }
                        if (updatedSaved != current.savedHistory) {
                            updatedHistoryToSave = updatedSaved
                        }
                        current.copy(
                            isLoadingHistory = false,
                            otpHistory = res.data,
                            historyError = null,
                            createdAccounts = updatedCreated,
                            savedHistory = updatedSaved
                        )
                    }

                    updatedCreatedToSave?.let { list ->
                        prefsRepo.saveCreatedAccountsJson(encodeCreatedAccounts(list))
                    }
                    updatedHistoryToSave?.let { list ->
                        prefsRepo.saveSavedHistoryJson(encodeCreatedAccounts(list))
                    }
                    newlyMatchedOtp?.let { (otp, num) ->
                        val dedupeKey = "${num.filter { it.isDigit() }}_$otp"
                        if (_uiState.value.autoCopyOtp && autoCopiedOtps.add(dedupeKey)) {
                            copyToClipboard("OTP", otp)
                            _uiState.update { it.copy(snackbarMessage = "OTP Auto-Copied: $otp ($num)") }
                        }
                    }
                }
                is RcHubResult.Error -> {
                    _uiState.update {
                        it.copy(
                            isLoadingHistory = false,
                            historyError = if (silent && it.otpHistory.isNotEmpty()) it.historyError else res.message
                        )
                    }
                }
                else -> if (!silent) _uiState.update { it.copy(isLoadingHistory = false) }
            }
        }
    }

    fun toggleProxyEnabled(enabled: Boolean) {
        if (enabled && !_uiState.value.hasValidProxyConfigured) {
            navigateTo(AppDestination.PROFILE)
            showSnackbar("Set proxy in Profile first")
            return
        }
        _uiState.update { it.copy(proxyEnabled = enabled) }
        viewModelScope.launch {
            prefsRepo.saveProxyEnabled(enabled)
            if (enabled) {
                val ep = _uiState.value.configuredProxyPool.firstOrNull() ?: _uiState.value.configuredProxyEndpoint
                if (ep != null && ep.isValid) {
                    com.example.network.InAppProxyManager.preWarm(ep)
                }
            } else {
                com.example.network.InAppProxyManager.deactivateAll()
                _uiState.update { state ->
                    state.copy(
                        webTabs = state.webTabs.map {
                            it.copy(isProxyConnecting = false, isProxyActive = false, activeProxyLabel = null)
                        }
                    )
                }
            }
        }
    }

    fun saveSingleLineProxy(
        enabled: Boolean,
        protocol: com.example.network.ProxyProtocol,
        rawInput: String
    ) {
        val cleanedRaw = rawInput.trim()
        val parsedPool = com.example.network.ProxyParser.parsePool(cleanedRaw, protocol)
        val first = parsedPool.firstOrNull()
        if (cleanedRaw.isNotBlank() && first == null) {
            _uiState.update {
                it.copy(
                    proxyTestResult = "Format invalid. Use ip:port:user:pass or socks5://...",
                    proxyTestSuccess = false
                )
            }
            return
        }

        val finalProtocol = first?.type ?: protocol
        val finalHost = first?.host.orEmpty()
        val finalPort = first?.port ?: 0
        val finalUser = first?.username.orEmpty()
        val finalPass = first?.password.orEmpty()
        val finalPoolText = if (parsedPool.size > 1) cleanedRaw else ""
        val finalEnabled = enabled && parsedPool.isNotEmpty()

        _uiState.update {
            it.copy(
                proxyEnabled = finalEnabled,
                proxyProtocol = finalProtocol,
                proxyHost = finalHost,
                proxyPort = finalPort,
                proxyUsername = finalUser,
                proxyPassword = finalPass,
                proxyPoolText = finalPoolText,
                proxyRawInput = cleanedRaw,
                proxyTestResult = null,
                proxyTestSuccess = null,
                snackbarMessage = if (parsedPool.isNotEmpty()) {
                    if (finalEnabled) "Proxy saved & Auto ON" else "Proxy saved (Auto OFF)"
                } else {
                    "Proxy cleared"
                }
            )
        }
        viewModelScope.launch {
            prefsRepo.saveProxyConfig(
                enabled = finalEnabled,
                protocol = finalProtocol.name,
                host = finalHost,
                port = finalPort,
                username = finalUser,
                password = finalPass,
                poolText = finalPoolText,
                rawInput = cleanedRaw
            )
            if (finalEnabled && first != null) {
                com.example.network.InAppProxyManager.preWarm(first)
            } else if (!finalEnabled) {
                com.example.network.InAppProxyManager.deactivateAll()
                _uiState.update { state ->
                    state.copy(
                        webTabs = state.webTabs.map {
                            it.copy(isProxyConnecting = false, isProxyActive = false, activeProxyLabel = null)
                        }
                    )
                }
            }
        }
    }

    fun clearProxySettings() {
        saveSingleLineProxy(
            enabled = false,
            protocol = com.example.network.ProxyProtocol.HTTP,
            rawInput = ""
        )
    }

    fun testSingleLineProxy(
        protocol: com.example.network.ProxyProtocol,
        rawInput: String
    ) {
        val parsed = com.example.network.ProxyParser.parsePool(rawInput.trim(), protocol)
        val target = parsed.firstOrNull()
        if (target == null) {
            _uiState.update {
                it.copy(
                    isTestingProxy = false,
                    proxyTestResult = "Paste a valid proxy line (e.g. ip:port:user:pass)",
                    proxyTestSuccess = false
                )
            }
            return
        }
        _uiState.update {
            it.copy(
                isTestingProxy = true,
                proxyTestResult = "Testing ${target.shortLabel()}...",
                proxyTestSuccess = null
            )
        }
        viewModelScope.launch {
            val res = com.example.network.InAppProxyManager.testProxyConnection(target)
            _uiState.update {
                it.copy(
                    isTestingProxy = false,
                    proxyTestResult = res.getOrElse { err -> err.message ?: "Connection failed" },
                    proxyTestSuccess = res.isSuccess
                )
            }
        }
    }

    fun toggleAutoCopyOtp(enabled: Boolean) {
        _uiState.update {
            it.copy(
                autoCopyOtp = enabled,
                snackbarMessage = if (enabled) "Auto-Copy OTP: ON" else "Auto-Copy OTP: OFF"
            )
        }
        viewModelScope.launch {
            prefsRepo.saveAutoCopyOtp(enabled)
        }
    }

    fun toggleAutoRefresh(enabled: Boolean) {
        _uiState.update {
            it.copy(
                autoRefreshEnabled = enabled,
                snackbarMessage = if (enabled) "Auto-Refresh: ON" else "Auto-Refresh: OFF"
            )
        }
        viewModelScope.launch {
            prefsRepo.saveAutoRefreshEnabled(enabled)
        }
    }

    fun clearAllBrowserCaches() {
        clearAllBrowserProfilesData()
        showSnackbar("All 5 browser profiles cleared")
    }

    fun onBeforeTabSignUpClick(tabId: Int) {
        val state = _uiState.value
        val tab = state.webTabs.firstOrNull { it.tabId == tabId }
        if (tab == null || !state.proxyEnabled) {
            _webCommands.tryEmit(WebViewCommand.ProceedSignUpClick(tabId))
            return
        }
        val primary = state.configuredProxyEndpoint ?: com.example.network.ProxyEndpoint()
        val endpoint = com.example.network.InAppProxyManager.pickEndpointForSlot(
            browserSlot = tab.browserSlot,
            primary = primary,
            pool = state.configuredProxyPool
        )
        if (endpoint == null || !endpoint.isValid) {
            _webCommands.tryEmit(WebViewCommand.ProceedSignUpClick(tabId))
            return
        }
        if (tab.isProxyActive && com.example.network.InAppProxyManager.isTabProxyActiveAndApplied(tabId)) {
            _webCommands.tryEmit(WebViewCommand.ProceedSignUpClick(tabId))
            return
        }

        updateTab(tabId) {
            it.copy(
                isProxyConnecting = true,
                activeProxyLabel = endpoint.shortLabel(),
                statusMessage = "Connecting proxy (${endpoint.shortLabel()})..."
            )
        }
        viewModelScope.launch {
            val res = com.example.network.InAppProxyManager.activateAndVerifyForTab(tabId, endpoint)
            if (res.success) {
                updateTab(tabId) {
                    it.copy(
                        isProxyConnecting = false,
                        isProxyActive = true,
                        activeProxyLabel = endpoint.shortLabel(),
                        statusMessage = "Proxy connected — clicking Sign Up..."
                    )
                }
                _webCommands.tryEmit(WebViewCommand.ProceedSignUpClick(tabId))
            } else {
                updateTab(tabId) {
                    it.copy(
                        isProxyConnecting = false,
                        isProxyActive = false,
                        activeProxyLabel = null
                    )
                }
                onWebAccountFailed(tabId, "Proxy error: ${res.errorMessage ?: "Connection failed"}")
            }
        }
    }

    fun toggleProxyForSingleTab(tabId: Int) {
        val state = _uiState.value
        val tab = state.webTabs.firstOrNull { it.tabId == tabId } ?: return
        if (tab.isProxyActive) {
            deactivateProxyForTab(tabId)
            showSnackbar("Tab ${tab.label} Proxy OFF")
            return
        }
        val primary = state.configuredProxyEndpoint ?: com.example.network.ProxyEndpoint()
        val endpoint = com.example.network.InAppProxyManager.pickEndpointForSlot(
            browserSlot = tab.browserSlot,
            primary = primary,
            pool = state.configuredProxyPool
        )
        if (endpoint == null || !endpoint.isValid) {
            navigateTo(AppDestination.PROFILE)
            showSnackbar("Set proxy in Profile first")
            return
        }
        updateTab(tabId) {
            it.copy(isProxyConnecting = true, activeProxyLabel = endpoint.shortLabel())
        }
        viewModelScope.launch {
            val ok = com.example.network.InAppProxyManager.activateForTab(tabId, endpoint)
            updateTab(tabId) {
                it.copy(
                    isProxyConnecting = false,
                    isProxyActive = ok,
                    activeProxyLabel = if (ok) endpoint.shortLabel() else null
                )
            }
            showSnackbar(if (ok) "Tab ${tab.label} Proxy ON" else "Proxy unavailable on this WebView")
        }
    }

    private fun deactivateProxyForTab(tabId: Int) {
        updateTab(tabId) {
            if (it.isProxyActive || it.isProxyConnecting || it.activeProxyLabel != null) {
                it.copy(isProxyConnecting = false, isProxyActive = false, activeProxyLabel = null)
            } else {
                it
            }
        }
        viewModelScope.launch {
            com.example.network.InAppProxyManager.deactivateForTab(tabId)
        }
    }

    override fun onCleared() {
        super.onCleared()
        autoRefreshJob?.cancel()
        pollingJobs.values.forEach { it.cancel() }
        timerJobs.values.forEach { it.cancel() }
        kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO).launch {
            com.example.network.InAppProxyManager.deactivateAll()
        }
    }
}
