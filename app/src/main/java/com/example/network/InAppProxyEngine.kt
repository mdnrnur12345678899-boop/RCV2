package com.example.network

import android.util.Base64
import androidx.webkit.ProxyConfig
import androidx.webkit.ProxyController
import androidx.webkit.WebViewFeature
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.BufferedInputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.Locale
import javax.net.ssl.SSLException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import kotlin.coroutines.resume

enum class ProxyProtocol(val label: String) {
    HTTP("HTTP"),
    HTTPS("HTTPS"),
    SOCKS5("SOCKS5");

    companion object {
        fun fromString(raw: String?): ProxyProtocol {
            return when (raw?.trim()?.uppercase(Locale.US)) {
                "HTTPS", "HTTP_TLS" -> HTTPS
                "SOCKS5", "SOCKS" -> SOCKS5
                else -> HTTP
            }
        }
    }
}

data class ProxyEndpoint(
    val type: ProxyProtocol = ProxyProtocol.HTTP,
    val host: String = "",
    val port: Int = 0,
    val username: String = "",
    val password: String = ""
) {
    val isValid: Boolean
        get() = host.isNotBlank() && port in 1..65535

    fun shortLabel(): String {
        if (!isValid) return "Not set"
        return "${type.label} ${host.trim()}:$port"
    }

    fun toSingleLineInput(): String {
        if (!isValid) return ""
        val cleanHost = host.trim()
        return when (type) {
            ProxyProtocol.SOCKS5 -> {
                if (username.isNotBlank()) "socks5://$username:$password@$cleanHost:$port"
                else "socks5://$cleanHost:$port"
            }
            ProxyProtocol.HTTPS -> {
                if (username.isNotBlank()) "https://$username:$password@$cleanHost:$port"
                else "https://$cleanHost:$port"
            }
            ProxyProtocol.HTTP -> {
                if (username.isNotBlank()) "$cleanHost:$port:$username:$password"
                else "$cleanHost:$port"
            }
        }
    }

    fun toFormattedLine(): String = toSingleLineInput()
}

object ProxyParser {

    /**
     * Parses single-line proxy strings:
     * - socks5://user:pass@host:port
     * - http://user:pass@host:port
     * - https://user:pass@host:port
     * - user:pass@host:port
     * - host:port:user:pass
     * - host:port|user|pass
     * - host:port
     */
    fun parseLine(raw: String, defaultProtocol: ProxyProtocol = ProxyProtocol.HTTP): ProxyEndpoint? {
        var text = raw.trim()
        if (text.isBlank()) return null

        var protocol = defaultProtocol
        val lower = text.lowercase(Locale.US)
        when {
            lower.startsWith("socks5h://") -> {
                protocol = ProxyProtocol.SOCKS5
                text = text.substring(10)
            }
            lower.startsWith("socks5://") -> {
                protocol = ProxyProtocol.SOCKS5
                text = text.substring(9)
            }
            lower.startsWith("socks://") -> {
                protocol = ProxyProtocol.SOCKS5
                text = text.substring(8)
            }
            lower.startsWith("https://") -> {
                protocol = ProxyProtocol.HTTPS
                text = text.substring(8)
            }
            lower.startsWith("http://") -> {
                protocol = ProxyProtocol.HTTP
                text = text.substring(7)
            }
        }
        text = text.substringBefore('/').trim()
        if (text.isBlank()) return null

        // Support pipe-separated format (host:port|user|pass or host|port|user|pass)
        if ('|' in text && '@' !in text) {
            val pipeParts = text.split('|').map { it.trim() }.filter { it.isNotEmpty() }
            if (pipeParts.size == 3 && ':' in pipeParts[0]) {
                val hp = pipeParts[0].split(':')
                val h = hp[0].trim()
                val p = hp.getOrNull(1)?.trim()?.toIntOrNull()
                if (h.isNotBlank() && p != null && p in 1..65535) {
                    return ProxyEndpoint(protocol, h, p, pipeParts[1], pipeParts[2])
                }
            } else if (pipeParts.size >= 4) {
                val h = pipeParts[0]
                val p = pipeParts[1].toIntOrNull()
                if (h.isNotBlank() && p != null && p in 1..65535) {
                    return ProxyEndpoint(protocol, h, p, pipeParts[2], pipeParts.drop(3).joinToString("|"))
                }
            }
        }

        var username = ""
        var password = ""
        var hostPortPart = text

        val atIdx = text.lastIndexOf('@')
        if (atIdx != -1) {
            val authPart = text.substring(0, atIdx)
            hostPortPart = text.substring(atIdx + 1)
            val colonIdx = authPart.indexOf(':')
            if (colonIdx != -1) {
                username = authPart.substring(0, colonIdx).trim()
                password = authPart.substring(colonIdx + 1).trim()
            } else {
                username = authPart.trim()
            }
        }

        // Check IPv6 [host]:port
        if (hostPortPart.startsWith("[")) {
            val closeBracket = hostPortPart.indexOf(']')
            if (closeBracket > 1) {
                val host = hostPortPart.substring(1, closeBracket).trim()
                val rest = hostPortPart.substring(closeBracket + 1).removePrefix(":")
                val parts = rest.split(':')
                val port = parts.firstOrNull()?.toIntOrNull() ?: return null
                if (parts.size >= 3 && username.isBlank()) {
                    username = parts[1].trim()
                    password = parts.drop(2).joinToString(":").trim()
                }
                return if (host.isNotBlank() && port in 1..65535) {
                    ProxyEndpoint(protocol, host, port, username, password)
                } else {
                    null
                }
            }
        }

        val colonParts = hostPortPart.split(':')
        return when {
            colonParts.size == 2 -> {
                val host = colonParts[0].trim()
                val port = colonParts[1].trim().toIntOrNull() ?: return null
                if (host.isBlank() || port !in 1..65535) null
                else ProxyEndpoint(protocol, host, port, username, password)
            }
            colonParts.size >= 4 && atIdx == -1 -> {
                // host:port:user:pass (password may itself contain colons)
                val host = colonParts[0].trim()
                val port = colonParts[1].trim().toIntOrNull() ?: return null
                val user = colonParts[2].trim()
                val pass = colonParts.drop(3).joinToString(":").trim()
                if (host.isBlank() || port !in 1..65535) null
                else ProxyEndpoint(protocol, host, port, user, pass)
            }
            else -> null
        }
    }

    fun parsePool(rawPool: String, defaultProtocol: ProxyProtocol = ProxyProtocol.HTTP): List<ProxyEndpoint> {
        return rawPool.split('\n', ',', ';')
            .mapNotNull { parseLine(it, defaultProtocol) }
            .filter { it.isValid }
            .toList()
    }
}

data class ProxyActivationResult(
    val success: Boolean,
    val errorMessage: String? = null
)

/**
 * Embedded app-local proxy relay + WebView ProxyController coordinator.
 * Runs exclusively inside this application process (127.0.0.1 loopback) with zero VPN usage.
 */
object InAppProxyManager {

    private val lock = Any()
    private val proxyMutationMutex = Mutex()
    private val activeTabs = ConcurrentHashMap<Int, ProxyEndpoint>()
    private val resolvedHostCache = ConcurrentHashMap<String, Pair<InetAddress, Long>>()
    private val httpsPlainFallbackHosts = ConcurrentHashMap<String, Boolean>()
    private val verifiedEndpointCache = ConcurrentHashMap<String, Long>()
    private val relayExecutor: ExecutorService = Executors.newCachedThreadPool { runnable ->
        Thread(runnable, "rc-proxy-relay").apply { isDaemon = true }
    }

    @Volatile
    private var serverSocket: ServerSocket? = null

    @Volatile
    private var localPort: Int = 0

    @Volatile
    private var serverRunning = AtomicBoolean(false)

    @Volatile
    private var currentUpstream: ProxyEndpoint? = null

    @Volatile
    private var overrideApplied = false

    fun getActiveTabIds(): Set<Int> = activeTabs.keys.toSet()

    fun isTabProxyActive(tabId: Int): Boolean = activeTabs.containsKey(tabId)

    fun isTabProxyActiveAndApplied(tabId: Int): Boolean =
        activeTabs.containsKey(tabId) && overrideApplied && serverRunning.get()

    fun pickEndpointForSlot(
        browserSlot: Int,
        primary: ProxyEndpoint,
        pool: List<ProxyEndpoint>
    ): ProxyEndpoint? {
        val validPool = pool.filter { it.isValid }
        if (validPool.isNotEmpty()) {
            return validPool[(browserSlot - 1).coerceAtLeast(0) % validPool.size]
        }
        return primary.takeIf { it.isValid }
    }

    private fun endpointCacheKey(endpoint: ProxyEndpoint): String =
        "${endpoint.type.name}:${endpoint.host.trim()}:${endpoint.port}:${endpoint.username}:${endpoint.password.hashCode()}"

    suspend fun verifyUpstreamReady(
        endpoint: ProxyEndpoint,
        forceProbe: Boolean = false
    ): Result<Unit> = withContext(Dispatchers.IO) {
        if (!endpoint.isValid) {
            return@withContext Result.failure(IllegalArgumentException("Invalid proxy configuration"))
        }
        val key = endpointCacheKey(endpoint)
        val now = System.currentTimeMillis()
        val cachedAt = verifiedEndpointCache[key]
        if (!forceProbe && cachedAt != null && now - cachedAt < 30_000L) {
            return@withContext Result.success(Unit)
        }
        var probeSock: Socket? = null
        return@withContext try {
            probeSock = connectThroughUpstream(endpoint, "limited.facebook.com", 443, timeoutMs = 5_500)
            verifiedEndpointCache[key] = System.currentTimeMillis()
            Result.success(Unit)
        } catch (firstErr: Exception) {
            runCatching { probeSock?.close() }
            probeSock = null
            // Single quick retry on transient handshake/network glitch
            try {
                probeSock = connectThroughUpstream(endpoint, "limited.facebook.com", 443, timeoutMs = 5_500)
                verifiedEndpointCache[key] = System.currentTimeMillis()
                Result.success(Unit)
            } catch (secondErr: Exception) {
                verifiedEndpointCache.remove(key)
                Result.failure(secondErr)
            }
        } finally {
            runCatching { probeSock?.close() }
        }
    }

    suspend fun preWarm(endpoint: ProxyEndpoint) = withContext(Dispatchers.IO) {
        if (!endpoint.isValid) return@withContext
        ensureLocalServerRunning()
        runCatching { resolveAddressCached(endpoint.host.trim()) }
        verifyUpstreamReady(endpoint, forceProbe = false)
    }

    suspend fun activateForTab(tabId: Int, endpoint: ProxyEndpoint): Boolean =
        activateAndVerifyForTab(tabId, endpoint).success

    suspend fun activateAndVerifyForTab(tabId: Int, endpoint: ProxyEndpoint): ProxyActivationResult =
        proxyMutationMutex.withLock {
            if (!endpoint.isValid) {
                return@withLock ProxyActivationResult(false, "Proxy configuration is invalid")
            }
            val port = ensureLocalServerRunning()
                ?: return@withLock ProxyActivationResult(false, "Failed to start local proxy relay")

            val verifyRes = verifyUpstreamReady(endpoint, forceProbe = false)
            if (verifyRes.isFailure) {
                val msg = verifyRes.exceptionOrNull()?.localizedMessage ?: "Proxy unreachable"
                return@withLock ProxyActivationResult(false, msg)
            }

            activeTabs[tabId] = endpoint
            currentUpstream = endpoint

            if (overrideApplied && serverRunning.get()) {
                return@withLock ProxyActivationResult(true)
            }
            val applied = applyWebViewProxyOverride(port)
            if (!applied) {
                activeTabs.remove(tabId)
                currentUpstream = activeTabs.values.firstOrNull()
                return@withLock ProxyActivationResult(false, "WebView proxy override unsupported or failed")
            }
            return@withLock ProxyActivationResult(true)
        }

    suspend fun deactivateForTab(tabId: Int) = proxyMutationMutex.withLock {
        activeTabs.remove(tabId)
        if (activeTabs.isEmpty()) {
            currentUpstream = null
            if (overrideApplied) {
                clearWebViewProxyOverride()
            }
        } else {
            currentUpstream = activeTabs.values.firstOrNull()
        }
    }

    suspend fun deactivateAll() = proxyMutationMutex.withLock {
        activeTabs.clear()
        currentUpstream = null
        if (overrideApplied) {
            clearWebViewProxyOverride()
        }
        stopLocalServer()
    }

    private fun ensureLocalServerRunning(): Int? {
        synchronized(lock) {
            val existing = serverSocket
            if (existing != null && !existing.isClosed && serverRunning.get() && localPort in 1..65535) {
                return localPort
            }
            return runCatching {
                val ss = ServerSocket(0, 64, InetAddress.getByName("127.0.0.1"))
                serverSocket = ss
                localPort = ss.localPort
                serverRunning.set(true)
                val acceptThread = Thread({
                    acceptLoop(ss)
                }, "rc-local-proxy-$localPort").apply {
                    isDaemon = true
                }
                acceptThread.start()
                localPort
            }.getOrNull()
        }
    }

    private fun stopLocalServer() {
        synchronized(lock) {
            serverRunning.set(false)
            runCatching { serverSocket?.close() }
            serverSocket = null
            localPort = 0
        }
    }

    private suspend fun applyWebViewProxyOverride(port: Int): Boolean {
        if (!runCatching { WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE) }.getOrDefault(false)) {
            return false
        }
        return withContext(Dispatchers.Main) {
            withTimeoutOrNull(2500L) {
                suspendCancellableCoroutine { cont ->
                    runCatching {
                        val config = ProxyConfig.Builder()
                            .addProxyRule("http://127.0.0.1:$port")
                            .addBypassRule("127.0.0.1")
                            .addBypassRule("localhost")
                            .addBypassRule("<local>")
                            .addBypassRule("*.zero-bot.org")
                            .addBypassRule("dongvanfb.net")
                            .build()
                        ProxyController.getInstance().setProxyOverride(
                            config,
                            { runnable -> runnable.run() },
                            {
                                overrideApplied = true
                                if (cont.isActive) cont.resume(true)
                            }
                        )
                    }.onFailure {
                        if (cont.isActive) cont.resume(false)
                    }
                }
            } ?: false
        }
    }

    private suspend fun clearWebViewProxyOverride() {
        if (!runCatching { WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE) }.getOrDefault(false)) {
            overrideApplied = false
            return
        }
        withContext(Dispatchers.Main) {
            withTimeoutOrNull(2000L) {
                suspendCancellableCoroutine { cont ->
                    runCatching {
                        ProxyController.getInstance().clearProxyOverride(
                            { runnable -> runnable.run() },
                            {
                                overrideApplied = false
                                if (cont.isActive) cont.resume(Unit)
                            }
                        )
                    }.onFailure {
                        overrideApplied = false
                        if (cont.isActive) cont.resume(Unit)
                    }
                }
            }
            overrideApplied = false
        }
    }

    suspend fun testProxyConnection(endpoint: ProxyEndpoint): Result<String> = withContext(Dispatchers.IO) {
        if (!endpoint.isValid) {
            return@withContext Result.failure(IllegalArgumentException("Enter valid proxy (e.g. ip:port:user:pass)"))
        }
        var upstream: Socket? = null
        try {
            val start = System.currentTimeMillis()
            val cleanHost = endpoint.host.trim()
            val cacheKey = "$cleanHost:${endpoint.port}"
            upstream = connectThroughUpstream(endpoint, "limited.facebook.com", 443, timeoutMs = 8_000)
            val elapsed = (System.currentTimeMillis() - start).coerceAtLeast(1L)
            val transportLabel = if (endpoint.type == ProxyProtocol.HTTPS && httpsPlainFallbackHosts[cacheKey] == true) {
                "HTTP Tunnel"
            } else {
                endpoint.type.label
            }
            Result.success("Connected via $transportLabel (${elapsed}ms)")
        } catch (e: Exception) {
            Result.failure(Exception(e.localizedMessage ?: "Proxy connection failed"))
        } finally {
            runCatching { upstream?.close() }
        }
    }

    private fun resolveAddressCached(host: String): InetAddress {
        val now = System.currentTimeMillis()
        val cached = resolvedHostCache[host]
        if (cached != null && now - cached.second < 60_000L) {
            return cached.first
        }
        val addr = InetAddress.getByName(host)
        resolvedHostCache[host] = addr to now
        return addr
    }

    private fun openConfiguredUpstreamSocket(host: String, port: Int, timeoutMs: Int): Socket {
        val addr = resolveAddressCached(host)
        return Socket().apply {
            receiveBufferSize = 65_536
            sendBufferSize = 65_536
            tcpNoDelay = true
            keepAlive = true
            connect(InetSocketAddress(addr, port), timeoutMs)
            soTimeout = 60_000
        }
    }

    private fun acceptLoop(ss: ServerSocket) {
        while (serverRunning.get() && !ss.isClosed) {
            try {
                val client = ss.accept()
                relayExecutor.execute { handleLocalClient(client) }
            } catch (_: Exception) {
                if (!serverRunning.get() || ss.isClosed) break
            }
        }
    }

    private fun handleLocalClient(client: Socket) {
        var upstream: Socket? = null
        try {
            client.soTimeout = 30_000
            client.tcpNoDelay = true
            client.receiveBufferSize = 65_536
            client.sendBufferSize = 65_536
            val clientIn = BufferedInputStream(client.getInputStream(), 32 * 1024)
            val clientOut = client.getOutputStream()

            val headerBlock = readHttpHeaderBlock(clientIn) ?: return
            val lines = headerBlock.split("\r\n").filter { it.isNotEmpty() }
            if (lines.isEmpty()) return

            val requestLineParts = lines[0].split(' ')
            if (requestLineParts.size < 2) return
            val method = requestLineParts[0].uppercase(Locale.US)
            val targetRaw = requestLineParts[1]

            val endpoint = currentUpstream
            if (method == "CONNECT") {
                val (targetHost, targetPort) = parseHostPort(targetRaw, 443)
                if (targetHost.isBlank()) return
                upstream = if (endpoint != null && endpoint.isValid) {
                    connectThroughUpstream(endpoint, targetHost, targetPort, timeoutMs = 8_000)
                } else {
                    openConfiguredUpstreamSocket(targetHost, targetPort, 8_000)
                }
                clientOut.write("HTTP/1.1 200 Connection Established\r\nProxy-Agent: RC-InApp-Proxy\r\n\r\n".toByteArray(Charsets.US_ASCII))
                clientOut.flush()
                client.soTimeout = 60_000
                relayBidirectional(client, clientIn, clientOut, upstream)
            } else {
                // Plain HTTP request fallback
                val hostHeader = lines.firstOrNull { it.lowercase(Locale.US).startsWith("host:") }
                    ?.substringAfter(':')?.trim().orEmpty()
                val uriHostPort = if (targetRaw.startsWith("http://", ignoreCase = true)) {
                    targetRaw.substring(7).substringBefore('/')
                } else {
                    hostHeader
                }
                val (targetHost, targetPort) = parseHostPort(uriHostPort, 80)
                if (targetHost.isBlank()) return
                val cleanEpHost = endpoint?.host?.trim().orEmpty()
                val usePlainHttpProxy = endpoint != null && endpoint.isValid && (
                    endpoint.type == ProxyProtocol.HTTP ||
                        (endpoint.type == ProxyProtocol.HTTPS && httpsPlainFallbackHosts["$cleanEpHost:${endpoint.port}"] == true)
                    )
                upstream = if (usePlainHttpProxy && endpoint != null) {
                    openConfiguredUpstreamSocket(cleanEpHost, endpoint.port, 8_000).also { up ->
                        val upOut = up.getOutputStream()
                        val modifiedHeaders = buildString {
                            append(lines[0]).append("\r\n")
                            for (i in 1 until lines.size) {
                                val l = lines[i]
                                if (!l.lowercase(Locale.US).startsWith("proxy-connection:") &&
                                    !l.lowercase(Locale.US).startsWith("proxy-authorization:")
                                ) {
                                    append(l).append("\r\n")
                                }
                            }
                            if (endpoint.username.isNotBlank()) {
                                val creds = Base64.encodeToString(
                                    "${endpoint.username}:${endpoint.password}".toByteArray(Charsets.UTF_8),
                                    Base64.NO_WRAP
                                )
                                append("Proxy-Authorization: Basic ").append(creds).append("\r\n")
                            }
                            append("Connection: close\r\n\r\n")
                        }
                        upOut.write(modifiedHeaders.toByteArray(Charsets.US_ASCII))
                        upOut.flush()
                    }
                } else if (endpoint != null && endpoint.isValid) {
                    connectThroughUpstream(endpoint, targetHost, targetPort, timeoutMs = 8_000).also { up ->
                        val path = if (targetRaw.startsWith("http://", ignoreCase = true)) {
                            "/" + targetRaw.substring(7).substringAfter('/', "")
                        } else {
                            targetRaw
                        }
                        val rebuilt = buildString {
                            append("$method $path ${requestLineParts.getOrElse(2) { "HTTP/1.1" }}\r\n")
                            for (i in 1 until lines.size) {
                                val l = lines[i]
                                if (!l.lowercase(Locale.US).startsWith("proxy-")) {
                                    append(l).append("\r\n")
                                }
                            }
                            append("\r\n")
                        }
                        up.getOutputStream().write(rebuilt.toByteArray(Charsets.US_ASCII))
                        up.getOutputStream().flush()
                    }
                } else {
                    openConfiguredUpstreamSocket(targetHost, targetPort, 8_000).also { up ->
                        val rebuilt = "$headerBlock\r\n\r\n"
                        up.getOutputStream().write(rebuilt.toByteArray(Charsets.US_ASCII))
                        up.getOutputStream().flush()
                    }
                }
                client.soTimeout = 60_000
                relayBidirectional(client, clientIn, clientOut, upstream)
            }
        } catch (_: Exception) {
        } finally {
            runCatching { upstream?.close() }
            runCatching { client.close() }
        }
    }

    private fun connectThroughUpstream(
        endpoint: ProxyEndpoint,
        targetHost: String,
        targetPort: Int,
        timeoutMs: Int
    ): Socket {
        val cleanHost = endpoint.host.trim()
        val cacheKey = "$cleanHost:${endpoint.port}"
        return when (endpoint.type) {
            ProxyProtocol.HTTP -> {
                val sock = openConfiguredUpstreamSocket(cleanHost, endpoint.port, timeoutMs)
                try {
                    performHttpConnectHandshake(sock, targetHost, targetPort, endpoint.username, endpoint.password)
                    sock
                } catch (e: Exception) {
                    runCatching { sock.close() }
                    throw e
                }
            }
            ProxyProtocol.HTTPS -> {
                // Most commercial HTTP/HTTPS proxies accept plain HTTP CONNECT on the proxy port to tunnel HTTPS.
                // Try TLS proxy-socket first unless already known to speak plain HTTP CONNECT; fall back automatically on TLS header mismatch.
                if (httpsPlainFallbackHosts[cacheKey] == true) {
                    val plainSock = openConfiguredUpstreamSocket(cleanHost, endpoint.port, timeoutMs)
                    try {
                        performHttpConnectHandshake(plainSock, targetHost, targetPort, endpoint.username, endpoint.password)
                        return plainSock
                    } catch (e: Exception) {
                        runCatching { plainSock.close() }
                        throw e
                    }
                }
                val baseSock = openConfiguredUpstreamSocket(cleanHost, endpoint.port, timeoutMs)
                var sslSock: SSLSocket? = null
                try {
                    sslSock = (SSLSocketFactory.getDefault() as SSLSocketFactory).createSocket(
                        baseSock,
                        cleanHost,
                        endpoint.port,
                        true
                    ) as SSLSocket
                    sslSock.soTimeout = minOf(timeoutMs, 5_000)
                    sslSock.startHandshake()
                    sslSock.soTimeout = 60_000
                    performHttpConnectHandshake(sslSock, targetHost, targetPort, endpoint.username, endpoint.password)
                    sslSock
                } catch (tlsErr: IOException) {
                    runCatching { sslSock?.close() }
                    runCatching { baseSock.close() }
                    val plainSock = openConfiguredUpstreamSocket(cleanHost, endpoint.port, timeoutMs)
                    try {
                        performHttpConnectHandshake(plainSock, targetHost, targetPort, endpoint.username, endpoint.password)
                        httpsPlainFallbackHosts[cacheKey] = true
                        plainSock
                    } catch (plainErr: Exception) {
                        runCatching { plainSock.close() }
                        throw tlsErr
                    }
                } catch (e: Exception) {
                    runCatching { sslSock?.close() }
                    runCatching { baseSock.close() }
                    throw e
                }
            }
            ProxyProtocol.SOCKS5 -> {
                val sock = openConfiguredUpstreamSocket(cleanHost, endpoint.port, timeoutMs)
                try {
                    performSocks5Handshake(sock, targetHost, targetPort, endpoint.username, endpoint.password)
                    sock
                } catch (e: Exception) {
                    runCatching { sock.close() }
                    throw e
                }
            }
        }
    }

    private fun performHttpConnectHandshake(
        sock: Socket,
        targetHost: String,
        targetPort: Int,
        username: String,
        password: String
    ) {
        val out = sock.getOutputStream()
        val req = buildString {
            append("CONNECT $targetHost:$targetPort HTTP/1.1\r\n")
            append("Host: $targetHost:$targetPort\r\n")
            if (username.isNotBlank()) {
                val creds = Base64.encodeToString(
                    "$username:$password".toByteArray(Charsets.UTF_8),
                    Base64.NO_WRAP
                )
                append("Proxy-Authorization: Basic $creds\r\n")
            }
            append("Proxy-Connection: Keep-Alive\r\n\r\n")
        }
        out.write(req.toByteArray(Charsets.US_ASCII))
        out.flush()

        val respHeader = readHttpHeaderBlockRaw(sock.getInputStream())
            ?: throw EOFException("Upstream proxy closed connection")
        val statusLine = respHeader.lineSequence().firstOrNull().orEmpty()
        val statusCode = statusLine.split(' ').getOrNull(1)?.toIntOrNull() ?: 0
        if (statusCode !in 200..299) {
            throw IllegalStateException("Proxy rejected tunnel ($statusLine)")
        }
    }

    private fun performSocks5Handshake(
        sock: Socket,
        targetHost: String,
        targetPort: Int,
        username: String,
        password: String
    ) {
        val input = sock.getInputStream()
        val output = sock.getOutputStream()
        val hasAuth = username.isNotBlank() || password.isNotBlank()

        if (hasAuth) {
            output.write(byteArrayOf(0x05, 0x02, 0x00, 0x02))
        } else {
            output.write(byteArrayOf(0x05, 0x01, 0x00))
        }
        output.flush()

        val methodResp = ByteArray(2)
        readExact(input, methodResp)
        if (methodResp[0].toInt() != 0x05) {
            throw IllegalStateException("Invalid SOCKS5 greeting")
        }
        val chosenMethod = methodResp[1].toInt() and 0xFF
        when (chosenMethod) {
            0x00 -> Unit
            0x02 -> {
                val userBytes = username.toByteArray(Charsets.UTF_8).take(255).toByteArray()
                val passBytes = password.toByteArray(Charsets.UTF_8).take(255).toByteArray()
                val authPkt = ByteArray(3 + userBytes.size + passBytes.size)
                authPkt[0] = 0x01
                authPkt[1] = userBytes.size.toByte()
                System.arraycopy(userBytes, 0, authPkt, 2, userBytes.size)
                authPkt[2 + userBytes.size] = passBytes.size.toByte()
                System.arraycopy(passBytes, 0, authPkt, 3 + userBytes.size, passBytes.size)
                output.write(authPkt)
                output.flush()

                val authResp = ByteArray(2)
                readExact(input, authResp)
                if (authResp[1].toInt() != 0x00) {
                    throw IllegalStateException("SOCKS5 authentication failed")
                }
            }
            else -> throw IllegalStateException("SOCKS5 auth method unsupported (0x${chosenMethod.toString(16)})")
        }

        val hostBytes = targetHost.toByteArray(Charsets.UTF_8)
        if (hostBytes.size > 255) throw IllegalArgumentException("Host name too long")
        val req = ByteArray(7 + hostBytes.size)
        req[0] = 0x05 // VER
        req[1] = 0x01 // CONNECT
        req[2] = 0x00 // RSV
        req[3] = 0x03 // DOMAINNAME
        req[4] = hostBytes.size.toByte()
        System.arraycopy(hostBytes, 0, req, 5, hostBytes.size)
        req[5 + hostBytes.size] = ((targetPort ushr 8) and 0xFF).toByte()
        req[6 + hostBytes.size] = (targetPort and 0xFF).toByte()
        output.write(req)
        output.flush()

        val head = ByteArray(4)
        readExact(input, head)
        if (head[1].toInt() != 0x00) {
            throw IllegalStateException("SOCKS5 CONNECT error code ${head[1].toInt() and 0xFF}")
        }
        when (head[3].toInt() and 0xFF) {
            0x01 -> readExact(input, ByteArray(6)) // IPv4 + port
            0x04 -> readExact(input, ByteArray(18)) // IPv6 + port
            0x03 -> {
                val lenByte = ByteArray(1)
                readExact(input, lenByte)
                val len = lenByte[0].toInt() and 0xFF
                readExact(input, ByteArray(len + 2))
            }
            else -> throw IllegalStateException("Unknown SOCKS5 address type")
        }
    }

    private fun relayBidirectional(
        client: Socket,
        clientIn: InputStream,
        clientOut: OutputStream,
        upstream: Socket
    ) {
        val upIn = upstream.getInputStream()
        val upOut = upstream.getOutputStream()

        val pumpUpToClient = relayExecutor.submit {
            try {
                copyStream(upIn, clientOut)
            } catch (_: Exception) {
            } finally {
                runCatching { client.shutdownOutput() }
            }
        }
        try {
            copyStream(clientIn, upOut)
        } catch (_: Exception) {
        } finally {
            runCatching { upstream.shutdownOutput() }
        }
        runCatching { pumpUpToClient.get() }
    }

    private fun copyStream(input: InputStream, output: OutputStream) {
        val buf = ByteArray(64 * 1024)
        while (true) {
            val read = input.read(buf)
            if (read <= 0) break
            output.write(buf, 0, read)
            output.flush()
        }
    }

    private fun readHttpHeaderBlock(input: BufferedInputStream): String? {
        val sb = StringBuilder()
        var prev3 = 0
        var prev2 = 0
        var prev1 = 0
        while (sb.length < 16_384) {
            val b = input.read()
            if (b == -1) return null
            sb.append(b.toChar())
            if (prev3 == '\r'.code && prev2 == '\n'.code && prev1 == '\r'.code && b == '\n'.code) {
                return sb.toString().dropLast(4)
            }
            prev3 = prev2
            prev2 = prev1
            prev1 = b
        }
        return null
    }

    private fun readHttpHeaderBlockRaw(input: InputStream): String? {
        val sb = StringBuilder()
        var prev3 = 0
        var prev2 = 0
        var prev1 = 0
        while (sb.length < 16_384) {
            val b = input.read()
            if (b == -1) return null
            sb.append(b.toChar())
            if (prev3 == '\r'.code && prev2 == '\n'.code && prev1 == '\r'.code && b == '\n'.code) {
                return sb.toString().dropLast(4)
            }
            prev3 = prev2
            prev2 = prev1
            prev1 = b
        }
        return null
    }

    private fun readExact(input: InputStream, buf: ByteArray) {
        var offset = 0
        while (offset < buf.size) {
            val r = input.read(buf, offset, buf.size - offset)
            if (r < 0) throw EOFException("Unexpected EOF")
            offset += r
        }
    }

    private fun parseHostPort(raw: String, defaultPort: Int): Pair<String, Int> {
        val clean = raw.trim()
        if (clean.startsWith("[")) {
            val end = clean.indexOf(']')
            if (end > 1) {
                val h = clean.substring(1, end)
                val p = clean.substring(end + 1).removePrefix(":").toIntOrNull() ?: defaultPort
                return h to p
            }
        }
        val idx = clean.lastIndexOf(':')
        return if (idx > 0) {
            clean.substring(0, idx).trim() to (clean.substring(idx + 1).trim().toIntOrNull() ?: defaultPort)
        } else {
            clean to defaultPort
        }
    }
}
