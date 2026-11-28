package com.example.data.local

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

private val Context.dataStore: DataStore<Preferences> by preferencesDataStore(name = "rchub_prefs")

data class UserPrefs(
    val apiKey: String = DEFAULT_API_KEY,
    val baseUrl: String = DEFAULT_BASE_URL,
    val webCount: Int = 1,
    val inputRange: String = "",
    val inputPassword: String = "",
    val autoRequestNumber: Boolean = true,
    val checkNumberBeforeCreate: Boolean = true,
    val createdAccountsJson: String = "",
    val savedHistoryJson: String = "",
    val hideTelegramDialog: Boolean = false,
    val showWebViews: Boolean = true
) {
    companion object {
        const val DEFAULT_BASE_URL = "https://sidbuyermukter-rc-iasin.4h4.zero-bot.org/api/v1"
        const val DEFAULT_API_KEY = ""
        const val TARGET_IDENTIFY_URL = "https://limited.facebook.com/login/identify/?"
        const val TARGET_FACEBOOK_URL = "https://limited.facebook.com/reg/"
        const val TARGET_LIVE_CHECK_URL = "https://dongvanfb.net/check_live_uid/"
    }
}

class UserPreferencesRepository(private val context: Context) {

    private object Keys {
        val API_KEY = stringPreferencesKey("api_key")
        val WEB_COUNT = intPreferencesKey("web_count")
        val INPUT_RANGE = stringPreferencesKey("input_range")
        val INPUT_PASSWORD = stringPreferencesKey("input_password")
        val AUTO_REQUEST_NUMBER = booleanPreferencesKey("auto_request_number")
        val CHECK_NUMBER_BEFORE_CREATE = booleanPreferencesKey("check_number_before_create")
        val CREATED_ACCOUNTS_JSON = stringPreferencesKey("created_accounts_json")
        val SAVED_HISTORY_JSON = stringPreferencesKey("saved_history_json")
        val HIDE_TELEGRAM_DIALOG = booleanPreferencesKey("hide_telegram_dialog")
        val SHOW_WEB_VIEWS = booleanPreferencesKey("show_web_views")
    }

    val userPrefsFlow: Flow<UserPrefs> = context.dataStore.data.map { prefs ->
        UserPrefs(
            apiKey = prefs[Keys.API_KEY].orEmpty(),
            baseUrl = UserPrefs.DEFAULT_BASE_URL,
            webCount = (prefs[Keys.WEB_COUNT] ?: 1).coerceIn(1, 5),
            inputRange = prefs[Keys.INPUT_RANGE] ?: "",
            inputPassword = prefs[Keys.INPUT_PASSWORD] ?: "",
            autoRequestNumber = prefs[Keys.AUTO_REQUEST_NUMBER] ?: true,
            checkNumberBeforeCreate = prefs[Keys.CHECK_NUMBER_BEFORE_CREATE] ?: true,
            createdAccountsJson = prefs[Keys.CREATED_ACCOUNTS_JSON] ?: "",
            savedHistoryJson = prefs[Keys.SAVED_HISTORY_JSON] ?: "",
            hideTelegramDialog = prefs[Keys.HIDE_TELEGRAM_DIALOG] ?: false,
            showWebViews = prefs[Keys.SHOW_WEB_VIEWS] ?: true
        )
    }

    suspend fun saveApiKey(apiKey: String) {
        context.dataStore.edit { it[Keys.API_KEY] = apiKey.trim() }
    }

    suspend fun saveWebCount(count: Int) {
        context.dataStore.edit { it[Keys.WEB_COUNT] = count.coerceIn(1, 5) }
    }

    suspend fun saveInputRange(range: String) {
        context.dataStore.edit { it[Keys.INPUT_RANGE] = range.trim() }
    }

    suspend fun saveInputPassword(password: String) {
        context.dataStore.edit { it[Keys.INPUT_PASSWORD] = password }
    }

    suspend fun saveAutoRequestNumber(enabled: Boolean) {
        context.dataStore.edit { it[Keys.AUTO_REQUEST_NUMBER] = enabled }
    }

    suspend fun saveCheckNumberBeforeCreate(enabled: Boolean) {
        context.dataStore.edit { it[Keys.CHECK_NUMBER_BEFORE_CREATE] = enabled }
    }

    suspend fun saveCreatedAccountsJson(json: String) {
        context.dataStore.edit { it[Keys.CREATED_ACCOUNTS_JSON] = json }
    }

    suspend fun saveSavedHistoryJson(json: String) {
        context.dataStore.edit { it[Keys.SAVED_HISTORY_JSON] = json }
    }

    suspend fun saveHideTelegramDialog(hide: Boolean) {
        context.dataStore.edit { it[Keys.HIDE_TELEGRAM_DIALOG] = hide }
    }

    suspend fun saveShowWebViews(show: Boolean) {
        context.dataStore.edit { it[Keys.SHOW_WEB_VIEWS] = show }
    }
}
