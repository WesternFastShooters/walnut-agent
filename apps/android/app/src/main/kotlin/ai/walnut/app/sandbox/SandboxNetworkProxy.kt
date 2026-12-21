package ai.walnut.app.sandbox

import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Codex-CLI-inspired secret placeholder vault:
 * - Hands opaque placeholders to the model / sandbox while keeping real secrets in host memory.
 * - Substitutes placeholders with real secrets ONLY when outbound traffic targets an allowlisted domain.
 * - Fails closed (blocks with 403) if a placeholder or raw secret is sent to any non-allowlisted host.
 */
class SandboxSecretVault {
    data class SecretBinding(
        val placeholder: String,
        val realSecret: String,
        val allowedDomains: Set<String>,
    )

    sealed interface InspectResult {
        data class Allow(val transformedText: String, val substituted: Boolean) : InspectResult
        data class Block(val reason: String) : InspectResult
    }

    private val bindings = mutableListOf<SecretBinding>()

    @Synchronized
    fun register(placeholder: String, realSecret: String, allowedDomains: Set<String>) {
        require(placeholder.length in 8..256 && placeholder.all { it.code in 0x21..0x7E }) {
            "Placeholder must be 8..256 opaque ASCII characters"
        }
        require(realSecret.isNotEmpty() && realSecret.length <= 65_536) {
            "Secret must be 1..65536 characters"
        }
        require(!placeholder.contains(realSecret)) {
            "Placeholder must not contain real secret"
        }
        bindings.removeAll { it.placeholder == placeholder }
        bindings.add(SecretBinding(placeholder, realSecret, allowedDomains.map { it.trim().lowercase() }.filter { it.isNotEmpty() }.toSet()))
    }

    @Synchronized
    fun clear() {
        bindings.clear()
    }

    @Synchronized
    fun isEmpty(): Boolean = bindings.isEmpty()

    @Synchronized
    fun inspectAndSubstitute(host: String, text: String): InspectResult {
        if (bindings.isEmpty() || text.isEmpty()) {
            return InspectResult.Allow(text, substituted = false)
        }
        val cleanHost = NetworkEgressPolicy.normalizeHost(host)
        var current = text
        var substituted = false
        for (b in bindings) {
            val hostAllowed = b.allowedDomains.any { NetworkEgressPolicy.matchesDomainPattern(cleanHost, it) }
            if (b.realSecret in current && !hostAllowed) {
                return InspectResult.Block("raw_secret_exfiltration")
            }
            if (b.placeholder in current) {
                if (!hostAllowed) {
                    return InspectResult.Block("placeholder_exfiltration_to_unauthorized_host")
                }
                current = current.replace(b.placeholder, b.realSecret)
                substituted = true
            }
        }
        return InspectResult.Allow(current, substituted)
    }

    companion object {
        /** Process-scoped shared vault used across phone redactors, sandbox proxy, and Node egress proxy. */
        val shared: SandboxSecretVault = SandboxSecretVault()
    }
}

data class SandboxProxyPolicy(
    val blockLocalAndPrivate: Boolean = true,
    val limitedReadOnly: Boolean = false,
    val allowedDomains: Set<String> = emptySet(),
    val deniedDomains: Set<String> = emptySet(),
    val allowedConnectPorts: Set<Int> = setOf(443, 80),
    val maxRequestBodyBytes: Int = 8 * 1024 * 1024,
    val secretVault: SandboxSecretVault? = null,
    val taintAllowedDomains: List<String> = emptyList(),
)

/**
 * Pure egress policy modeled after Codex CLI's `codex-network-proxy`:
 * - Deny wins over allow; global `*` wildcard is rejected.
 * - Blocks loopback, private (RFC 1918), link-local (169.254/16, fe80::/10), CGNAT (100.64/10),
 *   ULA (fc00::/7), multicast, unspecified, IPv4-mapped IPv6, and obfuscated integer/octal/hex IP literals.
 * - Resolves DNS before connecting and returns the pinned [InetAddress] to mitigate DNS rebinding.
 */
object NetworkEgressPolicy {
    sealed interface EgressDecision {
        data class Allowed(val pinnedAddress: InetAddress, val host: String, val port: Int) : EgressDecision
        data class Denied(val code: String, val message: String) : EgressDecision
    }

    private val LOCAL_HOSTS = setOf("localhost", "ip6-localhost", "ip6-loopback")
    private val LOCAL_SUFFIXES = listOf(".localhost", ".local", ".internal", ".lan", ".home.arpa")
    private val ALL_DIGITS = Regex("^[0-9]+$")
    private val HEX_LITERAL = Regex("^0x[0-9a-f]+$", RegexOption.IGNORE_CASE)
    private val IPV4_PART = Regex("^(0x[0-9a-f]+|[0-9]+)$", RegexOption.IGNORE_CASE)

    fun normalizeHost(raw: String): String =
        raw.trim().removePrefix("[").removeSuffix("]").trimEnd('.').lowercase()

    fun matchesDomainPattern(host: String, pattern: String): Boolean {
        val h = normalizeHost(host)
        val p = normalizeHost(pattern)
        if (h.isEmpty() || p.isEmpty() || p == "*") return false
        return when {
            p.startsWith("**.") -> {
                val base = p.removePrefix("**.")
                base.isNotEmpty() && (h == base || h.endsWith(".$base"))
            }
            p.startsWith("*.") -> {
                val base = p.removePrefix("*.")
                base.isNotEmpty() && h.endsWith(".$base")
            }
            else -> h == p
        }
    }

    /** Detects integer (2130706433), hex (0x7f000001), shorthand (127.1), or octal (0177.0.0.1) IPv4 literals. */
    fun isObfuscatedIpLiteral(rawHost: String): Boolean {
        val h = normalizeHost(rawHost)
        if (h.isEmpty()) return false
        if (ALL_DIGITS.matches(h) || HEX_LITERAL.matches(h)) return true
        val parts = h.split('.')
        if (parts.size in 2..4 && parts.all { IPV4_PART.matches(it) }) {
            if (parts.size < 4) return true
            if (parts.any { it.startsWith("0x", ignoreCase = true) || (it.length > 1 && it.startsWith("0")) }) {
                return true
            }
        }
        return false
    }

    fun isLocalOrPrivateHost(rawHost: String): Boolean {
        val h = normalizeHost(rawHost)
        if (h.isEmpty()) return true
        if (h in LOCAL_HOSTS) return true
        if (LOCAL_SUFFIXES.any { h.endsWith(it) }) return true
        if (isObfuscatedIpLiteral(h)) return true
        return false
    }

    fun isLocalOrPrivateAddress(addr: InetAddress): Boolean {
        if (addr.isLoopbackAddress ||
            addr.isAnyLocalAddress ||
            addr.isLinkLocalAddress ||
            addr.isSiteLocalAddress ||
            addr.isMulticastAddress
        ) {
            return true
        }
        val bytes = addr.address
        return when (bytes.size) {
            4 -> isLocalOrPrivateIpv4Bytes(bytes[0], bytes[1], bytes[2], bytes[3])
            16 -> isLocalOrPrivateIpv6Bytes(bytes)
            else -> true
        }
    }

    private fun isLocalOrPrivateIpv4Bytes(b0: Byte, b1: Byte, @Suppress("UNUSED_PARAMETER") b2: Byte, @Suppress("UNUSED_PARAMETER") b3: Byte): Boolean {
        val o0 = b0.toInt() and 0xFF
        val o1 = b1.toInt() and 0xFF
        return when {
            o0 == 0 -> true // 0.0.0.0/8
            o0 == 10 -> true // 10.0.0.0/8
            o0 == 100 && o1 in 64..127 -> true // 100.64.0.0/10 CGNAT
            o0 == 127 -> true // 127.0.0.0/8 loopback
            o0 == 169 && o1 == 254 -> true // 169.254.0.0/16 link-local / metadata
            o0 == 172 && o1 in 16..31 -> true // 172.16.0.0/12
            o0 == 192 && o1 == 168 -> true // 192.168.0.0/16
            o0 >= 224 -> true // multicast & reserved
            else -> false
        }
    }

    private fun isLocalOrPrivateIpv6Bytes(bytes: ByteArray): Boolean {
        val allZero = bytes.all { it == 0.toByte() }
        if (allZero) return true // ::
        val isLoopback = (0 until 15).all { bytes[it] == 0.toByte() } && bytes[15] == 1.toByte()
        if (isLoopback) return true // ::1
        val b0 = bytes[0].toInt() and 0xFF
        val b1 = bytes[1].toInt() and 0xFF
        if ((b0 and 0xFE) == 0xFC) return true // fc00::/7 ULA
        if (b0 == 0xFE && (b1 and 0xC0) == 0x80) return true // fe80::/10 link-local
        if (b0 == 0xFF) return true // ff00::/8 multicast
        // IPv4-mapped IPv6 ::ffff:a.b.c.d
        val isIpv4Mapped = (0 until 10).all { bytes[it] == 0.toByte() } &&
            bytes[10] == 0xFF.toByte() && bytes[11] == 0xFF.toByte()
        if (isIpv4Mapped) {
            return isLocalOrPrivateIpv4Bytes(bytes[12], bytes[13], bytes[14], bytes[15])
        }
        return false
    }

    fun resolveAndVerify(
        rawHost: String,
        port: Int,
        policy: SandboxProxyPolicy,
        resolver: (String) -> Array<InetAddress> = InetAddress::getAllByName,
    ): EgressDecision = evaluate(rawHost, port, policy, privacyTainted = false, resolver = resolver)

    fun evaluate(
        rawHost: String,
        port: Int,
        policy: SandboxProxyPolicy,
        privacyTainted: Boolean = false,
        resolver: (String) -> Array<InetAddress> = InetAddress::getAllByName,
    ): EgressDecision {
        val cleanHost = normalizeHost(rawHost)
        if (cleanHost.isEmpty() || cleanHost.any { it.isWhitespace() || it.isISOControl() }) {
            return EgressDecision.Denied("invalid_host", "Target host is empty or malformed")
        }
        if (port !in 1..65535) {
            return EgressDecision.Denied("invalid_port", "Target port out of range: $port")
        }
        if (policy.deniedDomains.any { matchesDomainPattern(cleanHost, it) }) {
            return EgressDecision.Denied("domain_denied", "Domain denied by proxy policy: $cleanHost")
        }
        if (policy.allowedDomains.isNotEmpty() && policy.allowedDomains.none { matchesDomainPattern(cleanHost, it) }) {
            return EgressDecision.Denied("domain_not_allowlisted", "Domain not in proxy allowlist: $cleanHost")
        }
        if (privacyTainted && policy.taintAllowedDomains.none { matchesDomainPattern(cleanHost, it) }) {
            return EgressDecision.Denied(
                "privacy_taint_blocked",
                "Domain blocked while privacy taint is active: $cleanHost",
            )
        }
        if (policy.blockLocalAndPrivate && isLocalOrPrivateHost(cleanHost)) {
            return EgressDecision.Denied("local_or_private_host", "Local or private host blocked: $cleanHost")
        }
        val resolved = runCatching { resolver(cleanHost) }.getOrNull()
        if (resolved == null || resolved.isEmpty()) {
            return EgressDecision.Denied("dns_resolution_failed", "Failed to resolve host: $cleanHost")
        }
        if (policy.blockLocalAndPrivate && resolved.any { isLocalOrPrivateAddress(it) }) {
            return EgressDecision.Denied(
                "resolved_to_local_or_private_ip",
                "Host $cleanHost resolved to a blocked local or private IP",
            )
        }
        // Prefer IPv4 if available, otherwise first resolved address.
        val pinned = resolved.firstOrNull { it is Inet4Address } ?: resolved.firstOrNull { it is Inet6Address } ?: resolved.first()
        return EgressDecision.Allowed(pinnedAddress = pinned, host = cleanHost, port = port)
    }
}

/**
 * Local loopback-only HTTP / HTTPS CONNECT policy proxy for Walnut's Linux sandbox.
 * Listens exclusively on `127.0.0.1:0` and enforces [NetworkEgressPolicy] + [SandboxSecretVault].
 */
class SandboxNetworkProxy(
    @Volatile var policy: SandboxProxyPolicy = SandboxProxyPolicy(),
    private val resolver: (String) -> Array<InetAddress> = InetAddress::getAllByName,
    private val onAudit: (decision: String, host: String, detail: String) -> Unit = { _, _, _ -> },
) {
    private data class TaintState(val source: String, val expiresAtMs: Long)

    private val running = AtomicBoolean(false)
    private val taintState = AtomicReference<TaintState?>(null)

    @Volatile
    var port: Int = -1
        private set

    val proxyUrl: String
        get() = if (running.get() && port > 0) "http://127.0.0.1:$port" else ""

    val secretVault: SandboxSecretVault?
        get() = policy.secretVault

    fun markPrivacyTainted(source: String, ttlMs: Long = DEFAULT_TAINT_TTL_MS) {
        val cleanSource = source.trim().ifEmpty { "unknown" }
        val safeTtl = ttlMs.coerceAtLeast(1L)
        val expiresAt = System.currentTimeMillis() + safeTtl
        taintState.set(TaintState(source = cleanSource, expiresAtMs = expiresAt))
        onAudit("PRIVACY_TAINT_SET", cleanSource, "ttlMs=$safeTtl")
    }

    fun clearPrivacyTaint() {
        val prev = taintState.getAndSet(null)
        if (prev != null) {
            onAudit("PRIVACY_TAINT_CLEARED", prev.source, "manual_clear")
        }
    }

    fun isPrivacyTainted(): Boolean {
        val cur = taintState.get() ?: return false
        if (System.currentTimeMillis() >= cur.expiresAtMs) {
            taintState.compareAndSet(cur, null)
            return false
        }
        return true
    }

    fun taintSource(): String? {
        val cur = taintState.get() ?: return null
        if (System.currentTimeMillis() >= cur.expiresAtMs) {
            taintState.compareAndSet(cur, null)
            return null
        }
        return cur.source
    }

    @Volatile
    private var serverSocket: ServerSocket? = null

    @Volatile
    private var acceptThread: Thread? = null

    @Volatile
    private var executor: ExecutorService? = null

    fun isRunning(): Boolean = running.get() && port > 0

    @Synchronized
    fun start(): String {
        if (running.get() && port > 0) return proxyUrl
        val ss = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        serverSocket = ss
        port = ss.localPort
        running.set(true)

        val pool = Executors.newFixedThreadPool(16) { r ->
            Thread(r, "walnut-sandbox-proxy-worker").apply { isDaemon = true }
        }
        executor = pool
        acceptThread = Thread({
            while (running.get() && !ss.isClosed) {
                val client = try {
                    ss.accept()
                } catch (_: Throwable) {
                    if (!running.get() || ss.isClosed) break
                    continue
                }
                try {
                    pool.execute { handleClient(client) }
                } catch (_: RejectedExecutionException) {
                    runCatching { client.close() }
                }
            }
        }, "walnut-sandbox-proxy-accept").apply {
            isDaemon = true
            start()
        }
        return proxyUrl
    }

    @Synchronized
    fun stop() {
        if (!running.compareAndSet(true, false)) return
        runCatching { serverSocket?.close() }
        serverSocket = null
        acceptThread?.interrupt()
        acceptThread = null
        runCatching { executor?.shutdownNow() }
        executor = null
        port = -1
    }

    private fun handleClient(socket: Socket) {
        socket.use { client ->
            client.soTimeout = CLIENT_TIMEOUT_MS
            val input = BufferedInputStream(client.getInputStream())
            val output = client.getOutputStream()

            val headerBlock = readHeaderBlock(input) ?: return
            val lines = headerBlock.split("\r\n").filter { it.isNotEmpty() }
            if (lines.isEmpty()) return

            val parts = lines[0].split(' ')
            if (parts.size < 3) {
                writeError(output, 400, "Bad Request", "malformed_request_line")
                return
            }
            val method = parts[0].uppercase()
            val target = parts[1]
            val version = parts[2]
            val headers = ArrayList<Pair<String, String>>(lines.size)
            for (i in 1 until lines.size) {
                val idx = lines[i].indexOf(':')
                if (idx > 0) {
                    headers += lines[i].substring(0, idx).trim() to lines[i].substring(idx + 1).trim()
                }
            }

            if (method == "CONNECT") {
                handleConnect(client, input, output, target)
            } else {
                handleHttpForward(input, output, method, target, version, headers)
            }
        }
    }

    private fun handleConnect(client: Socket, clientIn: InputStream, clientOut: OutputStream, authority: String) {
        val curPolicy = policy
        val (host, targetPort) = parseAuthority(authority, defaultPort = 443)
            ?: run {
                writeError(clientOut, 400, "Bad Request", "invalid_connect_authority")
                return
            }

        if (curPolicy.limitedReadOnly) {
            onAudit("PROXY_DENY", host, "connect_blocked_in_limited_mode")
            writeError(clientOut, 403, "Forbidden", "connect_blocked_in_limited_mode")
            return
        }
        if (targetPort !in curPolicy.allowedConnectPorts) {
            onAudit("PROXY_DENY", host, "port_not_allowed:$targetPort")
            writeError(clientOut, 403, "Forbidden", "port_not_allowed")
            return
        }
        val decision = NetworkEgressPolicy.evaluate(host, targetPort, curPolicy, privacyTainted = isPrivacyTainted(), resolver = resolver)
        if (decision is NetworkEgressPolicy.EgressDecision.Denied) {
            if (decision.code == "privacy_taint_blocked") {
                onAudit("PROXY_TAINT_BLOCK", host, "privacy_taint_blocked:source=${taintSource() ?: "unknown"}")
            } else {
                onAudit("PROXY_DENY", host, decision.code)
            }
            writeError(clientOut, 403, "Forbidden", decision.code)
            return
        }
        val allowed = decision as NetworkEgressPolicy.EgressDecision.Allowed
        val upstream = Socket()
        try {
            upstream.connect(InetSocketAddress(allowed.pinnedAddress, allowed.port), CONNECT_TIMEOUT_MS)
            upstream.soTimeout = TUNNEL_TIMEOUT_MS
            onAudit("PROXY_CONNECT_ALLOW", allowed.host, "${allowed.pinnedAddress.hostAddress}:${allowed.port}")
            clientOut.write("HTTP/1.1 200 Connection Established\r\n\r\n".toByteArray(Charsets.US_ASCII))
            clientOut.flush()
            relayBidirectional(client, clientIn, clientOut, upstream)
        } catch (t: Throwable) {
            runCatching { upstream.close() }
            writeError(clientOut, 502, "Bad Gateway", "upstream_connect_failed")
        }
    }

    private fun handleHttpForward(
        clientIn: InputStream,
        clientOut: OutputStream,
        method: String,
        rawTarget: String,
        version: String,
        headers: List<Pair<String, String>>,
    ) {
        val curPolicy = policy
        if (curPolicy.limitedReadOnly && method !in READ_ONLY_METHODS) {
            onAudit("PROXY_DENY", rawTarget, "method_not_allowed_in_limited_mode:$method")
            writeError(clientOut, 403, "Forbidden", "method_not_allowed_in_limited_mode")
            return
        }

        val parsed = parseHttpTarget(rawTarget, headers)
            ?: run {
                writeError(clientOut, 400, "Bad Request", "invalid_http_target")
                return
            }
        val (host, targetPort, originPath) = parsed

        val decision = NetworkEgressPolicy.evaluate(host, targetPort, curPolicy, privacyTainted = isPrivacyTainted(), resolver = resolver)
        if (decision is NetworkEgressPolicy.EgressDecision.Denied) {
            if (decision.code == "privacy_taint_blocked") {
                onAudit("PROXY_TAINT_BLOCK", host, "privacy_taint_blocked:source=${taintSource() ?: "unknown"}")
            } else {
                onAudit("PROXY_DENY", host, decision.code)
            }
            writeError(clientOut, 403, "Forbidden", decision.code)
            return
        }
        val allowed = decision as NetworkEgressPolicy.EgressDecision.Allowed

        val contentLength = headers.firstOrNull { it.first.equals("Content-Length", ignoreCase = true) }
            ?.second?.toIntOrNull()?.coerceAtLeast(0) ?: 0
        if (contentLength > curPolicy.maxRequestBodyBytes) {
            onAudit("PROXY_DENY", allowed.host, "request_body_too_large:$contentLength")
            writeError(clientOut, 413, "Payload Too Large", "request_body_too_large")
            return
        }
        val rawBody = if (contentLength > 0) readExact(clientIn, contentLength) else ByteArray(0)

        var finalPath = originPath
        var finalBody = rawBody
        val finalHeaders = ArrayList<Pair<String, String>>(headers.size)
        val vault = curPolicy.secretVault

        if (vault != null && !vault.isEmpty()) {
            when (val pathCheck = vault.inspectAndSubstitute(allowed.host, finalPath)) {
                is SandboxSecretVault.InspectResult.Block -> {
                    onAudit("PROXY_SECRET_BLOCK", allowed.host, pathCheck.reason)
                    writeError(clientOut, 403, "Forbidden", pathCheck.reason)
                    return
                }
                is SandboxSecretVault.InspectResult.Allow -> finalPath = pathCheck.transformedText
            }
        }

        for ((name, value) in headers) {
            val lower = name.lowercase()
            if (lower in HOP_BY_HOP_HEADERS || lower == "content-length") continue
            var outVal = value
            if (vault != null && !vault.isEmpty() && lower !in FRAMING_HEADERS) {
                when (val hCheck = vault.inspectAndSubstitute(allowed.host, value)) {
                    is SandboxSecretVault.InspectResult.Block -> {
                        onAudit("PROXY_SECRET_BLOCK", allowed.host, hCheck.reason)
                        writeError(clientOut, 403, "Forbidden", hCheck.reason)
                        return
                    }
                    is SandboxSecretVault.InspectResult.Allow -> outVal = hCheck.transformedText
                }
            }
            finalHeaders += name to outVal
        }

        if (vault != null && !vault.isEmpty() && finalBody.isNotEmpty()) {
            val bodyStr = String(finalBody, Charsets.UTF_8)
            when (val bCheck = vault.inspectAndSubstitute(allowed.host, bodyStr)) {
                is SandboxSecretVault.InspectResult.Block -> {
                    onAudit("PROXY_SECRET_BLOCK", allowed.host, bCheck.reason)
                    writeError(clientOut, 403, "Forbidden", bCheck.reason)
                    return
                }
                is SandboxSecretVault.InspectResult.Allow -> {
                    if (bCheck.substituted) {
                        finalBody = bCheck.transformedText.toByteArray(Charsets.UTF_8)
                    }
                }
            }
        }

        val upstream = Socket()
        try {
            upstream.connect(InetSocketAddress(allowed.pinnedAddress, allowed.port), CONNECT_TIMEOUT_MS)
            upstream.soTimeout = CLIENT_TIMEOUT_MS
            onAudit("PROXY_HTTP_ALLOW", allowed.host, "$method $originPath")

            val upOut = upstream.getOutputStream()
            val reqHead = StringBuilder()
            reqHead.append(method).append(' ').append(finalPath).append(' ').append(version).append("\r\n")
            if (finalHeaders.none { it.first.equals("Host", ignoreCase = true) }) {
                val hostHeader = if (allowed.port == 80) allowed.host else "${allowed.host}:${allowed.port}"
                reqHead.append("Host: ").append(hostHeader).append("\r\n")
            }
            for ((k, v) in finalHeaders) {
                reqHead.append(k).append(": ").append(v).append("\r\n")
            }
            if (finalBody.isNotEmpty() || contentLength > 0) {
                reqHead.append("Content-Length: ").append(finalBody.size).append("\r\n")
            }
            reqHead.append("Connection: close\r\n\r\n")
            upOut.write(reqHead.toString().toByteArray(Charsets.ISO_8859_1))
            if (finalBody.isNotEmpty()) {
                upOut.write(finalBody)
            }
            upOut.flush()

            val upIn = upstream.getInputStream()
            val buf = ByteArray(16 * 1024)
            while (true) {
                val n = upIn.read(buf)
                if (n < 0) break
                clientOut.write(buf, 0, n)
            }
            clientOut.flush()
        } catch (_: Throwable) {
            writeError(clientOut, 502, "Bad Gateway", "upstream_request_failed")
        } finally {
            runCatching { upstream.close() }
        }
    }

    private fun relayBidirectional(client: Socket, clientIn: InputStream, clientOut: OutputStream, upstream: Socket) {
        val upIn = upstream.getInputStream()
        val upOut = upstream.getOutputStream()
        val t1 = Thread({
            runCatching {
                val buf = ByteArray(16 * 1024)
                while (true) {
                    val n = clientIn.read(buf)
                    if (n < 0) break
                    upOut.write(buf, 0, n)
                    upOut.flush()
                }
                runCatching { upstream.shutdownOutput() }
            }
        }, "walnut-proxy-c2u").apply { isDaemon = true; start() }

        runCatching {
            val buf = ByteArray(16 * 1024)
            while (true) {
                val n = upIn.read(buf)
                if (n < 0) break
                clientOut.write(buf, 0, n)
                clientOut.flush()
            }
            runCatching { client.shutdownOutput() }
        }
        runCatching { t1.join(3_000L) }
        runCatching { upstream.close() }
    }

    private fun parseAuthority(raw: String, defaultPort: Int): Pair<String, Int>? {
        val s = raw.trim()
        if (s.isEmpty()) return null
        if (s.startsWith("[")) {
            val end = s.indexOf(']')
            if (end <= 1) return null
            val host = s.substring(1, end)
            val rest = s.substring(end + 1)
            val port = if (rest.startsWith(":")) rest.substring(1).toIntOrNull() ?: return null else defaultPort
            return host to port
        }
        val colon = s.lastIndexOf(':')
        if (colon > 0 && s.indexOf(':') == colon) {
            val host = s.substring(0, colon)
            val port = s.substring(colon + 1).toIntOrNull() ?: return null
            return host to port
        }
        return s to defaultPort
    }

    private fun parseHttpTarget(rawTarget: String, headers: List<Pair<String, String>>): Triple<String, Int, String>? {
        if (rawTarget.startsWith("http://", ignoreCase = true) || rawTarget.startsWith("https://", ignoreCase = true)) {
            val uri = runCatching { URI(rawTarget) }.getOrNull() ?: return null
            val host = uri.host ?: return null
            val defaultPort = if (uri.scheme.equals("https", ignoreCase = true)) 443 else 80
            val port = if (uri.port > 0) uri.port else defaultPort
            val path = buildString {
                append(uri.rawPath?.takeIf { it.isNotEmpty() } ?: "/")
                if (!uri.rawQuery.isNullOrEmpty()) append('?').append(uri.rawQuery)
            }
            return Triple(host, port, path)
        }
        val hostHeader = headers.firstOrNull { it.first.equals("Host", ignoreCase = true) }?.second ?: return null
        val (host, port) = parseAuthority(hostHeader, defaultPort = 80) ?: return null
        val path = if (rawTarget.startsWith("/")) rawTarget else "/$rawTarget"
        return Triple(host, port, path)
    }

    private fun readHeaderBlock(input: InputStream): String? {
        val out = ByteArrayOutputStream(512)
        var state = 0
        while (out.size() < MAX_HEADER_BYTES) {
            val b = input.read()
            if (b < 0) return null
            out.write(b)
            state = when {
                state == 0 && b == '\r'.code -> 1
                state == 1 && b == '\n'.code -> 2
                state == 2 && b == '\r'.code -> 3
                state == 3 && b == '\n'.code -> return String(out.toByteArray(), Charsets.ISO_8859_1)
                b == '\r'.code -> 1
                else -> 0
            }
        }
        return null
    }

    private fun readExact(input: InputStream, length: Int): ByteArray {
        val buf = ByteArray(length)
        var off = 0
        while (off < length) {
            val n = input.read(buf, off, length - off)
            if (n < 0) break
            off += n
        }
        return if (off == length) buf else buf.copyOf(off)
    }

    private fun writeError(output: OutputStream, status: Int, reason: String, code: String) {
        val body = "{\"ok\":false,\"error\":\"$code\"}\n".toByteArray(Charsets.UTF_8)
        val resp = "HTTP/1.1 $status $reason\r\n" +
            "Content-Type: application/json\r\n" +
            "Content-Length: ${body.size}\r\n" +
            "X-Walnut-Proxy-Error: $code\r\n" +
            "Connection: close\r\n\r\n"
        runCatching {
            output.write(resp.toByteArray(Charsets.US_ASCII))
            output.write(body)
            output.flush()
        }
    }

    companion object {
        const val DEFAULT_TAINT_TTL_MS = 10 * 60_000L
        private const val MAX_HEADER_BYTES = 32 * 1024
        private const val CLIENT_TIMEOUT_MS = 30_000
        private const val CONNECT_TIMEOUT_MS = 10_000
        private const val TUNNEL_TIMEOUT_MS = 60_000
        private val READ_ONLY_METHODS = setOf("GET", "HEAD", "OPTIONS")
        private val HOP_BY_HOP_HEADERS = setOf("proxy-connection", "proxy-authorization", "connection", "keep-alive", "transfer-encoding", "te", "trailer", "upgrade")
        private val FRAMING_HEADERS = setOf("host", "content-length", "transfer-encoding", "connection")
    }
}

/**
 * Process-scoped registry linking privacy-read events (SMS, photos, clipboard) to all active
 * [SandboxNetworkProxy] instances (sandbox egress proxy + Node runtime egress proxy) without
 * requiring an Android [android.content.Context].
 */
object PrivacyTaintRegistry {
    private val proxies = CopyOnWriteArrayList<SandboxNetworkProxy>()

    fun register(proxy: SandboxNetworkProxy) {
        proxies.addIfAbsent(proxy)
    }

    fun unregister(proxy: SandboxNetworkProxy) {
        proxies.remove(proxy)
    }

    fun markTainted(source: String, ttlMs: Long = SandboxNetworkProxy.DEFAULT_TAINT_TTL_MS) {
        for (proxy in proxies) {
            proxy.markPrivacyTainted(source, ttlMs)
        }
    }

    fun clearAll() {
        for (proxy in proxies) {
            proxy.clearPrivacyTaint()
        }
    }
}
