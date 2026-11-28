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

  @Test
  fun proxyParser_parsesCommonFormatsCorrectly() {
    val socks = com.example.network.ProxyParser.parseLine("socks5://user1:pass1@192.168.1.10:1080")
    assertNotNull(socks)
    assertEquals(com.example.network.ProxyProtocol.SOCKS5, socks!!.type)
    assertEquals("192.168.1.10", socks.host)
    assertEquals(1080, socks.port)
    assertEquals("user1", socks.username)
    assertEquals("pass1", socks.password)

    val colonAuth = com.example.network.ProxyParser.parseLine(
      "45.77.12.34:8080:myuser:my:pass",
      com.example.network.ProxyProtocol.HTTPS
    )
    assertNotNull(colonAuth)
    assertEquals(com.example.network.ProxyProtocol.HTTPS, colonAuth!!.type)
    assertEquals("45.77.12.34", colonAuth.host)
    assertEquals(8080, colonAuth.port)
    assertEquals("myuser", colonAuth.username)
    assertEquals("my:pass", colonAuth.password)

    val hostPortOnly = com.example.network.ProxyParser.parseLine("10.0.0.5:3128")
    assertNotNull(hostPortOnly)
    assertEquals(com.example.network.ProxyProtocol.HTTP, hostPortOnly!!.type)
    assertEquals("10.0.0.5", hostPortOnly.host)
    assertEquals(3128, hostPortOnly.port)
    assertEquals("", hostPortOnly.username)

    assertNull(com.example.network.ProxyParser.parseLine("invalid-proxy-line"))
    assertNull(com.example.network.ProxyParser.parseLine("127.0.0.1:99999"))
  }

  @Test
  fun proxyPoolAndSlotSelection_rotateAcrossBrowserSlots() {
    val pool = com.example.network.ProxyParser.parsePool(
      """
      1.1.1.1:8001
      socks5://u:p@2.2.2.2:1080
      https://3.3.3.3:443
      """.trimIndent()
    )
    assertEquals(3, pool.size)

    val primary = com.example.network.ProxyEndpoint(com.example.network.ProxyProtocol.HTTP, "9.9.9.9", 8080)
    assertEquals("1.1.1.1", com.example.network.InAppProxyManager.pickEndpointForSlot(1, primary, pool)?.host)
    assertEquals("2.2.2.2", com.example.network.InAppProxyManager.pickEndpointForSlot(2, primary, pool)?.host)
    assertEquals("3.3.3.3", com.example.network.InAppProxyManager.pickEndpointForSlot(3, primary, pool)?.host)
    assertEquals("1.1.1.1", com.example.network.InAppProxyManager.pickEndpointForSlot(4, primary, pool)?.host)
    assertEquals("9.9.9.9", com.example.network.InAppProxyManager.pickEndpointForSlot(2, primary, emptyList())?.host)
  }

  @Test
  fun mainUiState_proxySummaryAndValidityWork() {
    val emptyState = com.example.ui.state.MainUiState()
    assertFalse(emptyState.hasValidProxyConfigured)
    assertEquals("Not set", emptyState.proxySummaryLabel)

    val configured = com.example.ui.state.MainUiState(
      proxyProtocol = com.example.network.ProxyProtocol.SOCKS5,
      proxyHost = "12.34.56.78",
      proxyPort = 1080
    )
    assertTrue(configured.hasValidProxyConfigured)
    assertEquals("SOCKS5 12.34.56.78:1080", configured.proxySummaryLabel)

    val pooled = com.example.ui.state.MainUiState(
      proxyPoolText = "1.1.1.1:80\n2.2.2.2:80"
    )
    assertTrue(pooled.hasValidProxyConfigured)
    assertEquals("Pool (2)", pooled.proxySummaryLabel)
    assertEquals("1.1.1.1:80\n2.2.2.2:80", pooled.effectiveProxyRawInput)

    val synthesizedRaw = com.example.ui.state.MainUiState(
      proxyProtocol = com.example.network.ProxyProtocol.HTTPS,
      proxyHost = "jb.trustsource.live",
      proxyPort = 10000,
      proxyUsername = "user1",
      proxyPassword = "secret"
    )
    assertEquals("https://user1:secret@jb.trustsource.live:10000", synthesizedRaw.effectiveProxyRawInput)
  }

  @Test
  fun proxyParser_parsesPipeAndSocks5hFormats() {
    val pipeParsed = com.example.network.ProxyParser.parseLine("jb.trustsource.live:10000|u1|p1")
    assertNotNull(pipeParsed)
    assertEquals("jb.trustsource.live", pipeParsed!!.host)
    assertEquals(10000, pipeParsed.port)
    assertEquals("u1", pipeParsed.username)
    assertEquals("p1", pipeParsed.password)

    val socks5hParsed = com.example.network.ProxyParser.parseLine("socks5h://u2:p2@9.8.7.6:1080")
    assertNotNull(socks5hParsed)
    assertEquals(com.example.network.ProxyProtocol.SOCKS5, socks5hParsed!!.type)
    assertEquals("9.8.7.6", socks5hParsed.host)
    assertEquals(1080, socks5hParsed.port)
    assertEquals("socks5://u2:p2@9.8.7.6:1080", socks5hParsed.toSingleLineInput())
  }
}
