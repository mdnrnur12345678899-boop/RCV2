package com.example

import org.junit.Assert.*
import org.junit.Test

/**
 * Example local unit test, which will execute on the development machine (host).
 *
 * See [testing documentation](http://d.android.com/tools/testing).
 */
class ExampleUnitTest {
  @Test
  fun addition_isCorrect() {
    assertEquals(4, 2 + 2)
  }

  @Test
  fun webCount_clampsBetweenOneAndFive() {
    assertEquals(1, com.example.ui.state.MainUiState(webCountText = "0").parsedWebCount)
    assertEquals(2, com.example.ui.state.MainUiState(webCountText = "2").parsedWebCount)
    assertEquals(5, com.example.ui.state.MainUiState(webCountText = "5").parsedWebCount)
    assertEquals(5, com.example.ui.state.MainUiState(webCountText = "9").parsedWebCount)
    assertEquals(1, com.example.ui.state.MainUiState(webCountText = "").parsedWebCount)
  }

  @Test
  fun defaultUrls_matchUserSpecification() {
    assertEquals(
      "https://sidbuyermukter-rc-iasin.4h4.zero-bot.org/api/v1",
      com.example.data.local.UserPrefs.DEFAULT_BASE_URL
    )
    assertEquals(
      "https://limited.facebook.com/reg/",
      com.example.data.local.UserPrefs.TARGET_FACEBOOK_URL
    )
  }

  @Test
  fun userPrefs_autoRequestNumber_defaultsToTrue() {
    assertTrue(com.example.data.local.UserPrefs().autoRequestNumber)
  }
}
