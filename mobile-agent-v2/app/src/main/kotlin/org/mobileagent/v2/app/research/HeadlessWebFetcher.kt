package org.mobileagent.v2.app.research

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import org.mobileagent.v2.app.chat.ChatHistoryStore
import org.mobileagent.v2.kernel.Gate1TaintScanner
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.Proxy
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.net.URI
import java.net.URL
import java.nio.charset.Charset
import java.util.Base64
import java.util.Locale
import java.util.zip.GZIPInputStream
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLSession
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

fun interface HttpFetcher {
    /** Connect to [address], using [uri] for the request path and HTTP/TLS identity. */
    fun get(uri: URI, address: InetAddress): HttpPage
}

internal interface RequestHttpFetcher : HttpFetcher {
    fun request(
        uri: URI,
        address: InetAddress,
        method: String = "GET",
        headers: Map<String, String> = emptyMap(),
        body: ByteArray? = null,
    ): HttpPage

    override fun get(uri: URI, address: InetAddress): HttpPage = request(uri, address)
}

data class HttpPage(
    val status: Int,
    val body: ByteArray = byteArrayOf(),
    val contentType: String? = null,
    val location: String? = null,
)

sealed interface WebFetchResult {
    data class Clean(val source: String, val text: String, val links: List<URI>) : WebFetchResult
    data class Rejected(val reason: WebFetchFailure, val httpStatus: Int? = null) : WebFetchResult
}

internal sealed interface RawWebResult {
    data class Success(val source: String, val text: String, val mime: String) : RawWebResult
    data class Rejected(val reason: WebFetchFailure, val httpStatus: Int? = null) : RawWebResult
}

enum class WebFetchFailure {
    UNSAFE_DESTINATION, NON_PUBLIC_IP, DNS_FAILURE, TIMEOUT, HTTP_REJECTED,
    REDIRECT_LIMIT, UNSUPPORTED_RESPONSE, TOO_LARGE, IO_ERROR, TAINT_BLOCKED, CANCELLED,
}

class HeadlessWebFetcher(
    private val httpFetcher: HttpFetcher = UrlConnectionFetcher(),
    private val resolveHost: (String) -> List<InetAddress> = { InetAddress.getAllByName(it).toList() },
    private val allowVpnFakeIp: () -> Boolean = { false },
    private val maxBytes: Int = MAX_BYTES,
) {
    fun fetch(url: String, canContinue: () -> Boolean = { true }): WebFetchResult =
        fetchInternal(url, tolerantSerp = false, canContinue = canContinue)

    fun fetchTolerant(url: String, canContinue: () -> Boolean = { true }): WebFetchResult =
        fetchInternal(url, tolerantSerp = true, canContinue = canContinue)

    internal fun fetchJson(
        url: String,
        method: String = "GET",
        headers: Map<String, String> = emptyMap(),
        jsonBody: ByteArray? = null,
        canContinue: () -> Boolean = { true },
    ): RawWebResult {
        val loaded = executeChecked(url, method, headers, jsonBody, canContinue)
        return when (loaded) {
            is LoadedResponse.Error -> RawWebResult.Rejected(loaded.reason, loaded.httpStatus)
            is LoadedResponse.Ok -> {
                val contentType = loaded.page.contentType ?: "application/json"
                val mime = contentType.substringBefore(';').trim().lowercase(Locale.ROOT)
                if (mime !in JSON_OR_TEXT_TYPES) {
                    return RawWebResult.Rejected(WebFetchFailure.UNSUPPORTED_RESPONSE)
                }
                val charsetName = CHARSET.find(contentType)?.groupValues?.get(1)
                val charset = charsetName?.let { runCatching { Charset.forName(it) }.getOrNull() } ?: Charsets.UTF_8
                RawWebResult.Success(sourceLabel(loaded.uri), loaded.page.body.toString(charset), mime)
            }
        }
    }

    private sealed interface LoadedResponse {
        data class Ok(val uri: URI, val page: HttpPage) : LoadedResponse
        data class Error(val reason: WebFetchFailure, val httpStatus: Int? = null) : LoadedResponse
    }

    private fun fetchInternal(url: String, tolerantSerp: Boolean, canContinue: () -> Boolean): WebFetchResult {
        return when (val loaded = executeChecked(url, "GET", emptyMap(), null, canContinue)) {
            is LoadedResponse.Error -> WebFetchResult.Rejected(loaded.reason, loaded.httpStatus)
            is LoadedResponse.Ok -> decode(loaded.uri, loaded.page, tolerantSerp)
        }
    }

    private fun executeChecked(
        url: String,
        method: String,
        headers: Map<String, String>,
        body: ByteArray?,
        canContinue: () -> Boolean,
    ): LoadedResponse {
        var uri = parseHttpUri(url) ?: return LoadedResponse.Error(WebFetchFailure.UNSAFE_DESTINATION)
        val allowFakeIp = runCatching { allowVpnFakeIp() }.getOrDefault(false)
        repeat(MAX_REDIRECTS + 1) { hop ->
            if (!canContinue() || Thread.currentThread().isInterrupted) {
                return LoadedResponse.Error(WebFetchFailure.CANCELLED)
            }
            val addresses = try {
                resolveHost(uri.host.removeSuffix("."))
            } catch (_: SocketTimeoutException) {
                return LoadedResponse.Error(WebFetchFailure.TIMEOUT)
            } catch (_: UnknownHostException) {
                return LoadedResponse.Error(WebFetchFailure.DNS_FAILURE)
            } catch (_: IOException) {
                return LoadedResponse.Error(WebFetchFailure.IO_ERROR)
            }
            if (addresses.isEmpty()) return LoadedResponse.Error(WebFetchFailure.DNS_FAILURE)
            if (addresses.any { !isPublicAddress(it, allowFakeIp) }) {
                return LoadedResponse.Error(WebFetchFailure.NON_PUBLIC_IP)
            }
            if (!canContinue()) return LoadedResponse.Error(WebFetchFailure.CANCELLED)
            val response = try {
                if (httpFetcher is RequestHttpFetcher && (method != "GET" || headers.isNotEmpty() || body != null)) {
                    httpFetcher.request(uri, addresses.first(), method, headers, body)
                } else {
                    httpFetcher.get(uri, addresses.first())
                }
            } catch (_: PageTooLarge) {
                return LoadedResponse.Error(WebFetchFailure.TOO_LARGE)
            } catch (_: SocketTimeoutException) {
                return LoadedResponse.Error(WebFetchFailure.TIMEOUT)
            } catch (_: IOException) {
                return LoadedResponse.Error(WebFetchFailure.IO_ERROR)
            }
            if (!canContinue()) return LoadedResponse.Error(WebFetchFailure.CANCELLED)
            if (response.body.size > maxBytes) return LoadedResponse.Error(WebFetchFailure.TOO_LARGE)
            if (response.status in REDIRECT_CODES) {
                if (hop == MAX_REDIRECTS) return LoadedResponse.Error(WebFetchFailure.REDIRECT_LIMIT)
                if (body != null && method != "GET") return LoadedResponse.Error(WebFetchFailure.REDIRECT_LIMIT)
                val location = response.location ?: return LoadedResponse.Error(WebFetchFailure.UNSUPPORTED_RESPONSE)
                uri = resolveUri(uri, location) ?: return LoadedResponse.Error(WebFetchFailure.UNSAFE_DESTINATION)
            } else if (response.status !in 200..299) {
                return LoadedResponse.Error(WebFetchFailure.HTTP_REJECTED, response.status)
            } else {
                return LoadedResponse.Ok(uri, response)
            }
        }
        return LoadedResponse.Error(WebFetchFailure.REDIRECT_LIMIT)
    }

    private fun decode(uri: URI, response: HttpPage, tolerantSerp: Boolean): WebFetchResult {
        val contentType = response.contentType ?: "text/html"
        val mime = contentType.substringBefore(';').trim().lowercase(Locale.ROOT)
        if (response.status !in 200..299) return WebFetchResult.Rejected(WebFetchFailure.HTTP_REJECTED, response.status)
        if (mime !in TEXT_TYPES) return rejected(WebFetchFailure.UNSUPPORTED_RESPONSE)
        val charsetName = CHARSET.find(contentType)?.groupValues?.get(1)
        val charset = charsetName?.let { runCatching { Charset.forName(it) }.getOrNull() } ?: Charsets.UTF_8
        val html = response.body.toString(charset)
        val strippedHidden = HIDDEN_HTML.replace(html, " ")
        val visible = if (mime == "text/plain") html else {
            val blockBroken = if (tolerantSerp) BLOCK_TAG_BREAK.replace(strippedHidden, "\n") else strippedHidden
            HTML_TAG.replace(blockBroken, " ")
        }
        val decoded = decodeEntities(visible)
        val rawLinks = if (mime == "text/plain") emptyList() else extractLinks(uri, strippedHidden)
        val rawText = ChatHistoryStore.clean(decoded).replace(WHITESPACE, " ").trim()
        if (!tolerantSerp) {
            if (Gate1TaintScanner.containsTaint(decoded) || Gate1TaintScanner.containsTaint(rawText)) {
                return rejected(WebFetchFailure.TAINT_BLOCKED)
            }
            return WebFetchResult.Clean(sourceLabel(uri), rawText, rawLinks)
        }
        val filteredLines = decoded.lineSequence()
            .map { line ->
                val clean = ChatHistoryStore.clean(line).replace(WHITESPACE, " ").trim()
                if (clean.isEmpty()) ""
                else if (Gate1TaintScanner.containsTaint(line) || Gate1TaintScanner.containsTaint(clean)) "[FILTERED]"
                else clean
            }
            .filter { it.isNotEmpty() }
            .joinToString("\n")
        val cleanLinks = rawLinks.filterNot { link ->
            Gate1TaintScanner.containsTaint(link.toASCIIString())
        }
        val hasUsableText = filteredLines.isNotBlank() && filteredLines != "[FILTERED]"
        if (!hasUsableText && cleanLinks.isEmpty()) {
            return rejected(WebFetchFailure.TAINT_BLOCKED)
        }
        return WebFetchResult.Clean(sourceLabel(uri), filteredLines, cleanLinks)
    }

    private fun extractLinks(page: URI, html: String): List<URI> {
        val bingBlocks = if (page.host in BING_HOSTS) {
            (BING_ALGO_ITEM.findAll(html).map { it.value } + BING_RESULT_HEADING.findAll(html).map { it.value })
        } else {
            emptySequence()
        }
        return (bingBlocks.flatMap(HREF::findAll) + HREF.findAll(html)).mapNotNull { match ->
            val href = decodeEntities(match.groupValues.drop(1).first { it.isNotEmpty() })
            val linked = resolveUri(page, href) ?: return@mapNotNull null
            when {
                page.host in DUCKDUCKGO_HOSTS && linked.host in DUCKDUCKGO_HOSTS && linked.path == "/l/" ->
                    queryParameter(linked, "uddg")?.let(::parseHttpUri)
                page.host in BING_HOSTS && linked.host in BING_HOSTS && linked.path == "/ck/a" -> {
                    val target = queryParameter(linked, "u") ?: return@mapNotNull null
                    val decoded = if (target.startsWith("a1")) {
                        runCatching { Base64.getUrlDecoder().decode(target.drop(2)).toString(Charsets.UTF_8) }.getOrNull()
                    } else target
                    decoded?.let(::parseHttpUri)
                }
                else -> linked
            }
        }.distinct().take(40).toList()
    }

    private fun queryParameter(uri: URI, name: String): String? =
        uri.rawQuery?.split('&')?.firstOrNull { it.substringBefore('=') == name }?.substringAfter('=', "")
            ?.let { runCatching { java.net.URLDecoder.decode(it, Charsets.UTF_8.name()) }.getOrNull() }

    companion object {
        const val MAX_BYTES = 1024 * 1024
        private const val MAX_REDIRECTS = 3
        private val REDIRECT_CODES = setOf(301, 302, 303, 307, 308)
        private val TEXT_TYPES = setOf("text/html", "text/plain", "application/xhtml+xml")
        private val JSON_OR_TEXT_TYPES = TEXT_TYPES + setOf("application/json", "text/json")
        private val DUCKDUCKGO_HOSTS = setOf("duckduckgo.com", "html.duckduckgo.com", "lite.duckduckgo.com")
        private val BING_HOSTS = setOf("bing.com", "cn.bing.com", "www.bing.com")
        private val BING_ALGO_ITEM = Regex("""(?is)<li\b[^>]*class\s*=\s*["'][^"']*\bb_algo\b[^"']*["'][^>]*>.*?</li\s*>""")
        private val BING_RESULT_HEADING = Regex("""(?is)<h2\b[^>]*>.*?</h2\s*>""")
        private val DNS_NAME = Regex("(?=.{1,253}$)(?:[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\\.)+[a-z](?:[a-z0-9-]{0,61}[a-z0-9])?")
        private val LOCAL_SUFFIXES = listOf(".localhost", ".local", ".internal", ".home.arpa", ".onion")
        private val CHARSET = Regex("""(?i)(?:^|;)\s*charset\s*=\s*["']?([a-z0-9_.-]+)""")
        private val HIDDEN_HTML = Regex("""(?is)<!--.*?(?:-->|\z)|<(script|style)\b[^>]*>.*?(?:</\1\s*>|\z)""")
        private val BLOCK_TAG_BREAK = Regex("""(?is)</(?:li|p|div|h[1-6]|tr|article|section)\s*>|<br\b[^>]*>""")
        private val HTML_TAG = Regex("""<(?:[^<>"']++|"[^"]*"|'[^']*')*+>""")
        private val HREF = Regex("""(?i)<a\b[^<>]*?\s+href\s*=\s*(?:"([^"]+)"|'([^']+)'|([^\s<>]+))""")
        private val ENTITY = Regex("""&(#x[0-9a-f]{1,6}|#\d{1,7}|amp|lt|gt|quot|apos|nbsp|yen);""", RegexOption.IGNORE_CASE)
        private val WHITESPACE = Regex("[\\s\\p{Z}]+")
        private val NAMED_ENTITIES = mapOf("amp" to "&", "lt" to "<", "gt" to ">", "quot" to "\"", "apos" to "'", "nbsp" to " ", "yen" to "¥")

        fun isVpnActive(context: Context): Boolean = runCatching {
            val cm = context.applicationContext.getSystemService(ConnectivityManager::class.java) ?: return false
            val active = cm.activeNetwork ?: return false
            val caps = cm.getNetworkCapabilities(active) ?: return false
            caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
        }.getOrDefault(false)

        internal fun decompressAndBound(rawBytes: ByteArray, contentEncoding: String?, limitBytes: Int = MAX_BYTES): ByteArray {
            if (rawBytes.size > limitBytes) throw PageTooLarge()
            val isGzip = contentEncoding?.lowercase(Locale.ROOT)?.contains("gzip") == true
            if (!isGzip) return rawBytes
            return GZIPInputStream(ByteArrayInputStream(rawBytes)).use { gzip ->
                readBoundedStream(gzip, limitBytes)
            }
        }

        internal fun readBoundedStream(input: InputStream, limitBytes: Int, timeoutNs: Long = 10_000_000_000L): ByteArray {
            val output = ByteArrayOutputStream()
            val buffer = ByteArray(8_192)
            val deadline = System.nanoTime() + timeoutNs
            while (true) {
                val remaining = deadline - System.nanoTime()
                if (Thread.currentThread().isInterrupted) throw IOException("interrupted")
                if (remaining <= 0) throw SocketTimeoutException("read deadline exceeded")
                val read = input.read(buffer, 0, minOf(buffer.size, limitBytes + 1 - output.size()))
                if (read < 0) break
                if (output.size() + read > limitBytes) throw PageTooLarge()
                output.write(buffer, 0, read)
            }
            return output.toByteArray()
        }

        internal fun parseHttpUri(raw: String): URI? {
            if (raw.length > 2_048 || '\\' in raw) return null
            val uri = runCatching { URI(raw.trim()) }.getOrNull() ?: return null
            if (!uri.scheme.equals("https", true) && !uri.scheme.equals("http", true)) return null
            if (uri.rawUserInfo != null || (uri.port != -1 && uri.port !in 1..65535)) return null
            val host = uri.host?.removeSuffix(".")?.lowercase(Locale.ROOT) ?: return null
            if (!DNS_NAME.matches(host) || LOCAL_SUFFIXES.any(host::endsWith)) return null
            if (ChatHistoryStore.clean(host) != host || Gate1TaintScanner.containsTaint(host)) return null
            return runCatching {
                val port = if (uri.port == -1) "" else ":${uri.port}"
                val path = uri.rawPath.ifEmpty { "/" }
                val query = uri.rawQuery?.let { "?$it" }.orEmpty()
                URI("${uri.scheme.lowercase(Locale.ROOT)}://$host$port$path$query")
            }.getOrNull()
        }

        private fun resolveUri(base: URI, relative: String): URI? =
            runCatching { base.resolve(relative.trim()).toASCIIString() }.getOrNull()?.let(::parseHttpUri)

        /** Only the verified destination, without credentials, query parameters or fragments. */
        internal fun sourceLabel(uri: URI): String {
            val origin = "${uri.scheme}://${uri.rawAuthority}"
            val path = uri.path
            return if (ChatHistoryStore.clean(path) == path && !Gate1TaintScanner.containsTaint(path)) {
                (origin + uri.rawPath).take(400)
            } else origin
        }

        private fun decodeEntities(html: String): String = ENTITY.replace(html) { match ->
            val entity = match.groupValues[1].lowercase(Locale.ROOT)
            val codePoint = when {
                entity.startsWith("#x") -> entity.substring(2).toIntOrNull(16)
                entity.startsWith('#') -> entity.substring(1).toIntOrNull()
                else -> null
            }
            if (codePoint != null && Character.isValidCodePoint(codePoint)) {
                String(Character.toChars(codePoint))
            } else NAMED_ENTITIES[entity] ?: match.value
        }

        internal fun isPublicAddress(address: InetAddress, allowFakeIp: Boolean = false): Boolean {
            if (address.isAnyLocalAddress || address.isLoopbackAddress || address.isLinkLocalAddress ||
                address.isSiteLocalAddress || address.isMulticastAddress
            ) return false
            val bytes = address.address.map { it.toInt() and 255 }
            val a = bytes[0]
            val b = bytes[1]
            val c = bytes[2]
            if (bytes.size == 4) {
                val isBenchmarkOrFakeIp = a == 198 && b in 18..19
                return a in 1..223 && a !in setOf(10, 127) &&
                    !(a == 100 && b in 64..127) && !(a == 169 && b == 254) && !(a == 172 && b in 16..31) &&
                    !(a == 192 && (b == 168 || b == 0 && c in setOf(0, 2) || b == 88 && c == 99)) &&
                    (!isBenchmarkOrFakeIp || allowFakeIp) &&
                    !(a == 198 && b == 51 && c == 100) && !(a == 203 && b == 0 && c == 113)
            }
            // Permit unicast public IPv6, excluding translation, tunnels and special-use blocks.
            return a in 0x20..0x3f && !(a == 0x20 && b == 0x02) &&
                !(a == 0x20 && b == 0x01 && (c < 0x02 || (c == 0x0d && bytes[3] == 0xb8))) &&
                !(a == 0x3f && b == 0xff)
        }

        private fun rejected(reason: WebFetchFailure) = WebFetchResult.Rejected(reason)
    }
}

private class PageTooLarge : IOException()

private class UrlConnectionFetcher : RequestHttpFetcher {
    override fun request(
        uri: URI,
        address: InetAddress,
        method: String,
        headers: Map<String, String>,
        body: ByteArray?,
    ): HttpPage {
        val host = checkNotNull(uri.host)
        val path = uri.rawPath + uri.rawQuery?.let { "?$it" }.orEmpty()
        val ip = checkNotNull(address.hostAddress).substringBefore('%')
        val pinnedUrl = URL(uri.scheme, if (':' in ip) "[$ip]" else ip, uri.port, path)
        val connection = pinnedUrl.openConnection(Proxy.NO_PROXY) as HttpURLConnection
        try {
            connection.requestMethod = method
            connection.instanceFollowRedirects = false
            connection.useCaches = false
            connection.connectTimeout = CONNECT_TIMEOUT_MS
            connection.readTimeout = READ_TIMEOUT_MS
            connection.setRequestProperty("Host", uri.rawAuthority)
            connection.setRequestProperty("Connection", "close")
            connection.setRequestProperty("User-Agent", DEFAULT_USER_AGENT)
            connection.setRequestProperty("Accept", "text/html, application/xhtml+xml, application/json, text/plain")
            connection.setRequestProperty("Accept-Language", "zh-CN,zh;q=0.9,en;q=0.8")
            connection.setRequestProperty("Accept-Encoding", "gzip, identity")
            headers.forEach { (k, v) -> connection.setRequestProperty(k, v) }
            if (connection is HttpsURLConnection) {
                val tls = PinnedTlsFactory(host, address)
                connection.sslSocketFactory = tls
                connection.hostnameVerifier = HostnameVerifier { _, session -> tls.verified(session) }
            }
            if (body != null) {
                connection.doOutput = true
                connection.setFixedLengthStreamingMode(body.size)
                connection.outputStream.use { it.write(body) }
            }
            val status = connection.responseCode
            val location = connection.getHeaderField("Location")
            if (status !in 200..299) return HttpPage(status, location = location)
            if (connection.contentLengthLong > HeadlessWebFetcher.MAX_BYTES) throw PageTooLarge()
            val wireBytes = connection.inputStream.use { input ->
                HeadlessWebFetcher.readBoundedStream(input, HeadlessWebFetcher.MAX_BYTES, READ_TIMEOUT_MS * 1_000_000L)
            }
            val decodedBody = HeadlessWebFetcher.decompressAndBound(
                wireBytes,
                connection.contentEncoding,
                HeadlessWebFetcher.MAX_BYTES,
            )
            return HttpPage(status, decodedBody, connection.contentType)
        } finally {
            connection.disconnect()
        }
    }

    companion object {
        private const val CONNECT_TIMEOUT_MS = 6_000
        private const val READ_TIMEOUT_MS = 10_000
        private const val DEFAULT_USER_AGENT =
            "Mozilla/5.0 (Linux; Android 14; Mobile) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"
    }
}

/** The TCP connection uses a checked IP while TLS authenticates the original DNS name. */
private class PinnedTlsFactory(
    private val name: String,
    private val address: InetAddress,
    private val delegate: SSLSocketFactory = SSLSocketFactory.getDefault() as SSLSocketFactory,
) : SSLSocketFactory() {
    private var verifiedSession: SSLSession? = null

    fun verified(session: SSLSession): Boolean = verifiedSession == session && session.peerHost.equals(name, true)

    override fun getDefaultCipherSuites(): Array<String> = delegate.defaultCipherSuites
    override fun getSupportedCipherSuites(): Array<String> = delegate.supportedCipherSuites
    override fun createSocket(): Socket = Socket()

    override fun createSocket(socket: Socket, host: String, port: Int, autoClose: Boolean): Socket {
        if (socket.inetAddress != address) throw IOException("unexpected network peer")
        val tls = delegate.createSocket(socket, name, port, autoClose) as SSLSocket
        try {
            tls.sslParameters = tls.sslParameters.apply { endpointIdentificationAlgorithm = "HTTPS" }
            tls.startHandshake()
            verifiedSession = tls.session
            return tls
        } catch (failure: IOException) {
            tls.close()
            throw failure
        }
    }

    override fun createSocket(host: String, port: Int): Socket = throw IOException("pinned socket required")
    override fun createSocket(host: String, port: Int, local: InetAddress, localPort: Int): Socket =
        throw IOException("pinned socket required")
    override fun createSocket(host: InetAddress, port: Int): Socket = throw IOException("pinned socket required")
    override fun createSocket(host: InetAddress, port: Int, local: InetAddress, localPort: Int): Socket =
        throw IOException("pinned socket required")
}
