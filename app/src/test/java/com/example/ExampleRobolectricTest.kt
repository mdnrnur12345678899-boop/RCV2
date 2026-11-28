package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ExampleRobolectricTest {

  @Test
  fun `read string from context`() {
    val context = ApplicationProvider.getApplicationContext<Context>()
    val appName = context.getString(R.string.app_name)
    assertEquals("RC TOOLS V2", appName)
  }

  @Test
  fun `web count clamps between 1 and 5`() {
    assertEquals(1, com.example.ui.state.MainUiState(webCountText = "0").parsedWebCount)
    assertEquals(3, com.example.ui.state.MainUiState(webCountText = "3").parsedWebCount)
    assertEquals(5, com.example.ui.state.MainUiState(webCountText = "9").parsedWebCount)
    assertEquals(1, com.example.ui.state.MainUiState(webCountText = "").parsedWebCount)
  }

  @Test
  fun `missing setup items detects missing api range and password`() {
    val allMissing = com.example.ui.state.MainUiState(
      apiKey = "",
      inputRange = "",
      inputPassword = ""
    )
    assertEquals(listOf("API", "Range", "Password"), allMissing.missingSetupItems)

    val allReady = com.example.ui.state.MainUiState(
      apiKey = "RCHUBKEY8248213",
      inputRange = "26134",
      inputPassword = "StrongPass@123"
    )
    assertEquals(emptyList<String>(), allReady.missingSetupItems)
  }

  @Test
  fun `default api key is empty and new tab starts in identify stage`() {
    assertEquals("", com.example.data.local.UserPrefs.DEFAULT_API_KEY)
    val defaultPrefs = com.example.data.local.UserPrefs()
    assertEquals("", defaultPrefs.apiKey)

    val tab = com.example.ui.state.WebTabSession(tabId = 1, label = "#1")
    assertEquals(true, tab.isIdentifyStage)
    assertEquals(1, tab.browserSlot)
    assertEquals(com.example.data.local.UserPrefs.TARGET_IDENTIFY_URL, tab.url)
    assertEquals(true, defaultPrefs.checkNumberBeforeCreate)
    assertEquals(true, com.example.ui.state.MainUiState().checkNumberBeforeCreate)
  }

  @Test
  fun `each of 5 browser slots maps to a unique profile name`() {
    val profiles = (1..5).map { com.example.ui.components.profileNameForSlot(it) }
    assertEquals(
      listOf("rc_browser_1", "rc_browser_2", "rc_browser_3", "rc_browser_4", "rc_browser_5"),
      profiles
    )
    assertEquals(5, profiles.toSet().size)
    assertEquals("rc_browser_1", com.example.ui.components.profileNameForSlot(0))
    assertEquals("rc_browser_5", com.example.ui.components.profileNameForSlot(9))
  }

  @Test
  fun `clearing browser profiles safely succeeds in jvm environment`() {
    com.example.ui.components.clearAllBrowserProfilesData()
    com.example.ui.components.clearBrowserProfileData(1)
  }
}
