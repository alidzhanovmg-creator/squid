package ru.local.squidproxy

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import javax.net.ssl.SSLParameters
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
const val HEALTHCHECK_TARGET = "example.com:443"

data class ProxyHealthCheckResult(
    val status: String,
    val reason: String = ""
)

object ProxyBridge {
    fun socketFor(
        host: String,
        port: Int,
        timeoutMs: Int = 5_000,
        protectSocket: (Socket) -> Boolean
    ): Socket? {
        val ipv4 = resolveIPv4(host) ?: return null
        val raw = Socket()
        return try {
            raw.tcpNoDelay = true
            if (!protectSocket(raw)) {
                raw.close()
                return null
            }
            raw.connect(InetSocketAddress(ipv4, port), timeoutMs)
            raw
        } catch (_: Exception) {
            raw.close()
            null
        }
    }

    fun sslSocketFor(
        host: String,
        port: Int,
        timeoutMs: Int = 5_000,
        protectSocket: (Socket) -> Boolean
    ): SSLSocket? {
        val raw = socketFor(host, port, timeoutMs, protectSocket) ?: return null
        return try {
            val ssl = (SSLSocketFactory.getDefault() as SSLSocketFactory)
                .createSocket(raw, host, port, true) as SSLSocket
            ssl.soTimeout = timeoutMs
            ssl.sslParameters = SSLParameters().apply {
                if (parseLiteralIPv4(host) == null) {
                    serverNames = listOf(javax.net.ssl.SNIHostName(host))
                }
                endpointIdentificationAlgorithm = "HTTPS"
            }
            ssl.startHandshake()
            ssl
        } catch (_: Exception) {
            raw.close()
            null
        }
    }

    fun healthCheck(
        settings: ProxySettings,
        protectSocket: (Socket) -> Boolean
    ): ProxyHealthCheckResult {
        val address = resolveIPv4(settings.host)
            ?: return ProxyHealthCheckResult(
                "Нет связи с прокси",
                "Не удалось определить IPv4-адрес сервера. Укажите домен или IPv4 без http://."
            )
        var socket: Socket? = null
        return try {
            val raw = Socket()
            socket = raw
            raw.tcpNoDelay = true
            if (!protectSocket(raw)) {
                throw IOException("Не удалось защитить соединение от VPN-маршрутизации")
            }
            raw.connect(InetSocketAddress(address, settings.port), 5_000)

            if (settings.protocol == "HTTPS") {
                val ssl = (SSLSocketFactory.getDefault() as SSLSocketFactory)
                    .createSocket(raw, settings.host, settings.port, true) as SSLSocket
                socket = ssl
                ssl.soTimeout = 5_000
                ssl.sslParameters = SSLParameters().apply {
                    if (parseLiteralIPv4(settings.host) == null) {
                        serverNames = listOf(javax.net.ssl.SNIHostName(settings.host))
                    }
                    endpointIdentificationAlgorithm = "HTTPS"
                }
                ssl.startHandshake()
            }

            val connectedSocket = socket ?: throw IOException("Не удалось открыть соединение с прокси")
            connectedSocket.soTimeout = 5_000
            val request = buildString {
                append("CONNECT $HEALTHCHECK_TARGET HTTP/1.1\r\n")
                append("Host: $HEALTHCHECK_TARGET\r\n")
                authorizationHeader(settings.username, settings.password)?.let {
                    append("$it\r\n")
                }
                append("Proxy-Connection: close\r\n")
                append("Connection: close\r\n\r\n")
            }
            connectedSocket.getOutputStream().apply {
                write(request.toByteArray(Charsets.US_ASCII))
                flush()
            }
            val statusLine = connectedSocket.getInputStream().bufferedReader(Charsets.US_ASCII).readLine()
            val code = statusLine
                ?.takeIf { it.startsWith("HTTP/") }
                ?.split(Regex("\\s+"))
                ?.getOrNull(1)
                ?.toIntOrNull()
            when (code) {
                407 -> ProxyHealthCheckResult(
                    "Ошибка авторизации (407)",
                    "Прокси отклонил учетные данные"
                )
                null -> ProxyHealthCheckResult(
                    "Нет связи с прокси",
                    "Прокси не вернул корректный HTTP-ответ на CONNECT"
                )
                in 100..599 -> ProxyHealthCheckResult("Подключено")
                else -> ProxyHealthCheckResult(
                    "Ошибка прокси ($code)",
                    "Прокси ответил HTTP $code на запрос CONNECT"
                )
            }
        } catch (exception: SocketTimeoutException) {
            ProxyHealthCheckResult(
                "Нет связи с прокси",
                "Истекло время ожидания ответа от ${settings.host}:${settings.port}"
            )
        } catch (exception: Exception) {
            ProxyHealthCheckResult(
                "Нет связи с прокси",
                exception.localizedMessage ?: exception.javaClass.simpleName
            )
        } finally {
            socket?.close()
        }
    }

    fun resolveIPv4(host: String): Inet4Address? {
        val trimmed = host.trim()
        val literal = try {
            InetAddress.getByName(trimmed)
        } catch (_: Exception) {
            null
        }
        if (literal is Inet4Address) return literal
        return try {
            InetAddress.getAllByName(trimmed).firstOrNull { it is Inet4Address } as? Inet4Address
        } catch (_: Exception) {
            null
        }
    }

    fun basicAuthorization(username: String, password: String): String =
        android.util.Base64.encodeToString(
            "$username:$password".toByteArray(Charsets.UTF_8),
            android.util.Base64.NO_WRAP
        )

    fun authorizationHeader(username: String, password: String): String? =
        if (username.isBlank() && password.isBlank()) {
            null
        } else {
            "Proxy-Authorization: Basic ${basicAuthorization(username, password)}"
        }

    fun isNoProxy(noProxy: String, host: String?, destination: InetAddress): Boolean {
        val address = destination as? Inet4Address ?: return true
        val addressString = address.hostAddress
        val domain = host?.trim()?.lowercase()?.removePrefix(".")?.removeSuffix(".")
        for (raw in noProxy.split(',', ' ', '\n', '\r', '\t')) {
            val token = raw.trim().lowercase().removeSuffix(".")
            if (token.isEmpty()) continue
            if (token.contains(':')) continue
            if (token.contains('/')) {
                val parts = token.split('/')
                if (parts.size != 2) continue
                val prefix = parts[1].toIntOrNull()
                if (prefix == null || prefix !in 0..32) continue
                val network = parseLiteralIPv4(parts[0]) ?: continue
                if (ipv4InCidr(address, network, prefix)) return true
            } else {
                val literal = parseLiteralIPv4(token)
                if (literal != null) {
                    if (addressString == literal.hostAddress) return true
                } else if (domain != null) {
                    if (token.startsWith(".")) {
                        val suffix = token
                        if (domain == suffix.drop(1) || domain.endsWith(suffix)) return true
                    } else if (domain == token || domain.endsWith(".$token")) {
                        return true
                    }
                }
            }
        }
        return false
    }

    fun parseLiteralIPv4(value: String): Inet4Address? {
        val parts = value.split('.')
        if (parts.size != 4) return null
        val bytes = ByteArray(4)
        for (index in parts.indices) {
            val part = parts[index]
            if (part.isEmpty() || !part.all(Char::isDigit)) return null
            val number = part.toIntOrNull() ?: return null
            if (number !in 0..255) return null
            bytes[index] = number.toByte()
        }
        return try {
            InetAddress.getByAddress(bytes) as? Inet4Address
        } catch (_: Exception) {
            null
        }
    }

    fun ipv4InCidr(address: Inet4Address, network: Inet4Address, prefix: Int): Boolean {
        val addressBits = ipv4Bits(address)
        val networkBits = ipv4Bits(network)
        if (prefix == 0) return true
        val mask = -0x1 shl (32 - prefix)
        return (addressBits and mask) == (networkBits and mask)
    }

    private fun ipv4Bits(address: Inet4Address): Int {
        var value = 0
        for (byte in address.address) value = (value shl 8) or (byte.toInt() and 0xff)
        return value
    }

    fun readHttpHeaders(input: java.io.InputStream): ByteArray {
        val bytes = ByteArrayOutputStream()
        val matchCrLf = byteArrayOf('\r'.code.toByte(), '\n'.code.toByte(), '\r'.code.toByte(), '\n'.code.toByte())
        val matchLf = byteArrayOf('\n'.code.toByte(), '\n'.code.toByte())
        while (true) {
            val next = input.read()
            if (next == -1) break
            bytes.write(next)
            val value = bytes.toByteArray()
            if (value.size >= 4 && value.copyOfRange(value.size - 4, value.size).contentEquals(matchCrLf)) break
            if (value.size >= 2 && value.copyOfRange(value.size - 2, value.size).contentEquals(matchLf)) break
        }
        return bytes.toByteArray()
    }

    fun extractHost(headers: ByteArray): String? {
        val text = String(headers, Charsets.ISO_8859_1)
        val hostLine = text.lineSequence()
            .firstOrNull { it.startsWith("Host:", ignoreCase = true) }
            ?: return null
        var host = hostLine.substringAfter(':').trim()
        if (host.startsWith("[") && host.contains("]")) host = host.substringAfter("]").trimStart(':')
        else host = host.substringBefore(':')
        return host.trim()
    }

    fun readInitialPayload(input: java.io.InputStream): ByteArray? {
        val first = ByteArray(5)
        var read = 0
        while (read < first.size) {
            val count = input.read(first, read, first.size - read)
            if (count <= 0) return null
            read += count
        }
        if (first[0].toInt() and 0xff != 22) return first
        val recordLength = ((first[3].toInt() and 0xff) shl 8) or (first[4].toInt() and 0xff)
        val rest = ByteArray(recordLength)
        read = 0
        while (read < rest.size) {
            val count = input.read(rest, read, rest.size - read)
            if (count <= 0) break
            read += count
        }
        return first + rest.copyOf(read)
    }

    fun isHttpRequestPrefix(prefix: ByteArray): Boolean {
        val text = String(prefix, Charsets.US_ASCII)
        val methods = listOf(
            "GET ", "POST ", "PUT ", "DELETE ", "HEAD ", "OPTIONS ", "PATCH ",
            "CONNECT ", "TRACE ", "PROPFIND ", "PROPPATCH ", "MKCOL ", "COPY ",
            "MOVE ", "LOCK ", "UNLOCK ", "SEARCH ", "REPORT ", "M-SEARCH ",
            "NOTIFY ", "SUBSCRIBE ", "UNSUBSCRIBE "
        )
        return methods.any { it.startsWith(text) || text.startsWith(it) }
    }

    fun extractSni(clientHello: ByteArray): String? {
        if (clientHello.size < 43) return null
        var pos = 5 + 4
        if (pos + 34 > clientHello.size) return null
        pos += 34
        if (pos >= clientHello.size) return null
        val sessionLength = clientHello[pos].toInt() and 0xff
        pos += 1 + sessionLength
        if (pos + 2 > clientHello.size) return null
        val cipherLength = ((clientHello[pos].toInt() and 0xff) shl 8) or (clientHello[pos + 1].toInt() and 0xff)
        pos += 2 + cipherLength
        if (pos >= clientHello.size) return null
        val compressionLength = clientHello[pos].toInt() and 0xff
        pos += 1 + compressionLength
        if (pos + 2 > clientHello.size) return null
        val extensionsLength = ((clientHello[pos].toInt() and 0xff) shl 8) or (clientHello[pos + 1].toInt() and 0xff)
        pos += 2
        val end = (pos + extensionsLength).coerceAtMost(clientHello.size)
        while (pos + 4 <= end) {
            val type = ((clientHello[pos].toInt() and 0xff) shl 8) or (clientHello[pos + 1].toInt() and 0xff)
            val length = ((clientHello[pos + 2].toInt() and 0xff) shl 8) or (clientHello[pos + 3].toInt() and 0xff)
            pos += 4
            if (pos + length > end) break
            if (type == 0) {
                var sniPos = pos + 2
                if (sniPos + 3 <= pos + length) {
                    val nameType = clientHello[sniPos].toInt() and 0xff
                    val nameLength = ((clientHello[sniPos + 1].toInt() and 0xff) shl 8) or
                        (clientHello[sniPos + 2].toInt() and 0xff)
                    sniPos += 3
                    if (nameType == 0 && sniPos + nameLength <= pos + length) {
                        return String(clientHello, sniPos, nameLength, Charsets.UTF_8)
                    }
                }
            }
            pos += length
        }
        return null
    }

    fun copyTo(from: Socket, to: Socket) {
        from.soTimeout = 60_000
        to.soTimeout = 60_000
        try {
            val input = from.getInputStream()
            val output = to.getOutputStream()
            val buffer = ByteArray(16 * 1024)
            while (true) {
                val count = input.read(buffer)
                if (count == -1) break
                if (count > 0) {
                    output.write(buffer, 0, count)
                    output.flush()
                }
            }
        } catch (_: Exception) {
        } finally {
            try {
                to.shutdownOutput()
            } catch (_: Exception) {
            }
        }
    }

    fun copyBidirectional(first: Socket, second: Socket) {
        first.soTimeout = 60_000
        second.soTimeout = 60_000
        val firstToSecond = Thread {
            try {
                copyDirection(first, second)
            } catch (_: Exception) {
            }
        }
        val secondToFirst = Thread {
            try {
                copyDirection(second, first)
            } catch (_: Exception) {
            }
        }
        firstToSecond.start()
        secondToFirst.start()
        try {
            firstToSecond.join()
            secondToFirst.join()
        } finally {
            try {
                first.close()
            } catch (_: Exception) {
            }
            try {
                second.close()
            } catch (_: Exception) {
            }
        }
    }

    private fun copyDirection(from: Socket, to: Socket) {
        val input = from.getInputStream()
        val output = to.getOutputStream()
        val buffer = ByteArray(16 * 1024)
        while (true) {
            val count = input.read(buffer)
            if (count == -1) break
            if (count > 0) {
                output.write(buffer, 0, count)
                output.flush()
            }
        }
        try {
            to.shutdownOutput()
        } catch (_: Exception) {
        }
    }
}
