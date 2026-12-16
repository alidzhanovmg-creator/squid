package ru.local.squidproxy

import android.net.VpnService
import java.io.ByteArrayOutputStream
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import javax.net.ssl.SSLParameters
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
const val HEALTHCHECK_TARGET = "example.com:443"

object ProxyBridge {
    fun socketFor(
        vpnService: VpnService,
        host: String,
        port: Int,
        timeoutMs: Int = 5_000
    ): Socket? {
        val ipv4 = resolveIPv4(host) ?: return null
        val raw = Socket()
        return try {
            if (!vpnService.protect(raw)) {
                raw.close()
                null
            } else {
                raw.tcpNoDelay = true
                raw.connect(InetSocketAddress(ipv4, port), timeoutMs)
                raw
            }
        } catch (_: Exception) {
            raw.close()
            null
        }
    }

    fun sslSocketFor(
        vpnService: VpnService,
        host: String,
        port: Int,
        timeoutMs: Int = 5_000
    ): SSLSocket? {
        val raw = socketFor(vpnService, host, port, timeoutMs) ?: return null
        return try {
            val ssl = (SSLSocketFactory.getDefault() as SSLSocketFactory)
                .createSocket(raw, host, port, true) as SSLSocket
            ssl.soTimeout = timeoutMs
            ssl.sslParameters = SSLParameters().apply {
                serverNames = listOf(javax.net.ssl.SNIHostName(host))
                endpointIdentificationAlgorithm = "HTTPS"
            }
            ssl.startHandshake()
            ssl
        } catch (_: Exception) {
            raw.close()
            null
        }
    }

    fun healthCheck(vpnService: VpnService, settings: ProxySettings): String {
        val target = HEALTHCHECK_TARGET.substringBefore(':')
        val port = 443
        val socket = try {
            if (settings.protocol == "HTTPS") {
                sslSocketFor(vpnService, settings.host, settings.port)
            } else {
                socketFor(vpnService, settings.host, settings.port)
            }
        } catch (_: Exception) {
            null
        } ?: return "Нет связи с прокси"

        return try {
            socket.soTimeout = 5_000
            val authorization = basicAuthorization(settings.username, settings.password)
            socket.getOutputStream().apply {
                write(
                    ("CONNECT $HEALTHCHECK_TARGET HTTP/1.1\r\n" +
                        "Host: $HEALTHCHECK_TARGET\r\n" +
                        "Proxy-Authorization: Basic $authorization\r\n" +
                        "Proxy-Connection: close\r\n" +
                        "Connection: close\r\n\r\n").toByteArray(Charsets.US_ASCII)
                )
                flush()
            }
            val statusLine = socket.getInputStream().bufferedReader(Charsets.US_ASCII).readLine()
            val code = statusLine?.split(' ')?.getOrNull(1)?.toIntOrNull()
            when (code) {
                407 -> "Ошибка авторизации (407)"
                null -> "Нет связи с прокси"
                else -> if (code in 100..599) "Подключено" else "Нет связи с прокси"
            }
        } catch (_: SocketTimeoutException) {
            "Нет связи с прокси"
        } catch (_: Exception) {
            "Нет связи с прокси"
        } finally {
            socket.close()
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

    fun readTlsClientHello(input: java.io.InputStream): ByteArray? {
        val first = ByteArray(5)
        var read = 0
        while (read < first.size) {
            val count = input.read(first, read, first.size - read)
            if (count <= 0) return null
            read += count
        }
        if (first[0].toInt() and 0xff != 22) return null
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
