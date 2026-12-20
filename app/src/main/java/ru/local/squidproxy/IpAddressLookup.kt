package ru.local.squidproxy

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException
import java.net.Inet6Address
import java.net.InetAddress
import java.net.Inet4Address
import java.net.Socket
import java.net.SocketTimeoutException
import javax.net.ssl.SSLParameters
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

object IpAddressLookup {
    private const val IP_CHECK_HOST = "api.ipify.org"
    private const val IP_CHECK_PORT = 443
    private const val MAX_RESPONSE_BODY = 256
    private const val IO_TIMEOUT_MS = 7_000

    @Suppress("DEPRECATION")
    fun localIp(context: Context): String? {
        val connectivity = context.getSystemService(ConnectivityManager::class.java)
        val activeNetwork = connectivity.activeNetwork
        val candidates = buildList {
            if (activeNetwork != null) add(activeNetwork)
            addAll(connectivity.allNetworks.toList())
        }.distinct()

        for (network in candidates) {
            val capabilities = connectivity.getNetworkCapabilities(network) ?: continue
            if (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) continue
            val addresses = connectivity.getLinkProperties(network)
                ?.linkAddresses
                ?.map { it.address }
                .orEmpty()
            val address = addresses.firstOrNull {
                it is Inet4Address &&
                    !it.isAnyLocalAddress &&
                    !it.isLoopbackAddress &&
                    !it.isLinkLocalAddress
            } ?: addresses.firstOrNull {
                it is Inet6Address &&
                    !it.isAnyLocalAddress &&
                    !it.isLoopbackAddress &&
                    !it.isLinkLocalAddress
            }
            if (address != null) return address.hostAddress
        }
        return null
    }

    fun publicIpDirect(): String {
        val socket = ProxyBridge.socketFor(
            IP_CHECK_HOST,
            IP_CHECK_PORT,
            timeoutMs = IO_TIMEOUT_MS
        ) { true } ?: throw IOException("Не удалось подключиться к сервису определения IP")
        return fetchPublicIpOverTls(socket)
    }

    fun publicIpViaProxy(settings: ProxySettings): String {
        var socket: Socket? = null
        try {
            socket = when (settings.protocol) {
                "HTTP" -> ProxyBridge.socketFor(
                    settings.host,
                    settings.port,
                    timeoutMs = IO_TIMEOUT_MS
                ) { true }
                "HTTPS" -> ProxyBridge.sslSocketFor(
                    settings.host,
                    settings.port,
                    timeoutMs = IO_TIMEOUT_MS
                ) { true }
                "SOCKS5" -> ProxyBridge.socks5SocketFor(
                    proxyHost = settings.host,
                    proxyPort = settings.port,
                    targetHost = IP_CHECK_HOST,
                    targetPort = IP_CHECK_PORT,
                    username = settings.username,
                    password = settings.password,
                    timeoutMs = IO_TIMEOUT_MS
                ) { true }
                else -> throw IOException("Неизвестный протокол прокси")
            } ?: throw IOException("Не удалось подключиться к прокси")

            if (settings.protocol != "SOCKS5") {
                establishHttpConnect(socket, settings)
            }
            return fetchPublicIpOverTls(socket)
        } finally {
            socket?.close()
        }
    }

    private fun establishHttpConnect(socket: Socket, settings: ProxySettings) {
        socket.soTimeout = IO_TIMEOUT_MS
        val request = buildString {
            append("CONNECT $IP_CHECK_HOST:$IP_CHECK_PORT HTTP/1.1\r\n")
            append("Host: $IP_CHECK_HOST:$IP_CHECK_PORT\r\n")
            ProxyBridge.authorizationHeader(settings.username, settings.password)?.let {
                append("$it\r\n")
            }
            append("Proxy-Connection: keep-alive\r\n\r\n")
        }
        socket.getOutputStream().apply {
            write(request.toByteArray(Charsets.US_ASCII))
            flush()
        }
        val response = ProxyBridge.readHttpHeaders(socket.getInputStream(), 16 * 1024)
        val status = String(response, Charsets.ISO_8859_1).lineSequence().firstOrNull()
        val code = status?.split(Regex("\\s+"))?.getOrNull(1)?.toIntOrNull()
        if (code !in 200..299) {
            throw IOException(
                if (code == null) "Прокси вернул некорректный ответ на CONNECT" else
                    "Прокси отклонил CONNECT: HTTP $code"
            )
        }
    }

    private fun fetchPublicIpOverTls(socket: Socket): String {
        val tlsSocket = wrapTls(socket)
        try {
            tlsSocket.soTimeout = IO_TIMEOUT_MS
            tlsSocket.getOutputStream().apply {
                write(
                    ("GET / HTTP/1.1\r\n" +
                        "Host: $IP_CHECK_HOST\r\n" +
                        "Accept: text/plain\r\n" +
                        "Accept-Encoding: identity\r\n" +
                        "Connection: close\r\n\r\n").toByteArray(Charsets.US_ASCII)
                )
                flush()
            }
            return readPublicIpResponse(tlsSocket)
        } finally {
            tlsSocket.close()
        }
    }

    private fun wrapTls(socket: Socket): SSLSocket {
        return try {
            val tlsSocket = (SSLSocketFactory.getDefault() as SSLSocketFactory)
                .createSocket(socket, IP_CHECK_HOST, IP_CHECK_PORT, true) as SSLSocket
            tlsSocket.soTimeout = IO_TIMEOUT_MS
            tlsSocket.sslParameters = SSLParameters().apply {
                serverNames = listOf(javax.net.ssl.SNIHostName(IP_CHECK_HOST))
                endpointIdentificationAlgorithm = "HTTPS"
            }
            tlsSocket.startHandshake()
            tlsSocket
        } catch (exception: Exception) {
            try {
                socket.close()
            } catch (_: Exception) {
            }
            throw IOException("Не удалось установить TLS с сервисом определения IP", exception)
        }
    }

    private fun readPublicIpResponse(socket: Socket): String {
        val input = socket.getInputStream()
        val headers = ProxyBridge.readHttpHeaders(input, 16 * 1024)
        val lines = String(headers, Charsets.ISO_8859_1).lineSequence().toList()
        val status = lines.firstOrNull()
        val statusCode = status?.split(Regex("\\s+"))?.getOrNull(1)?.toIntOrNull()
        if (statusCode != 200) {
            throw IOException("Сервис определения IP вернул HTTP ${statusCode ?: "ошибку"}")
        }

        val transferEncoding = lines.firstOrNull {
            it.startsWith("Transfer-Encoding:", ignoreCase = true)
        }?.substringAfter(':')?.trim()
        val contentLength = lines.firstOrNull {
            it.startsWith("Content-Length:", ignoreCase = true)
        }?.substringAfter(':')?.trim()?.toIntOrNull()
        val body = when {
            transferEncoding?.contains("chunked", ignoreCase = true) == true ->
                readChunkedBody(input)
            contentLength != null -> {
                if (contentLength !in 1..MAX_RESPONSE_BODY) {
                    throw IOException("Некорректный размер ответа сервиса определения IP")
                }
                readExactly(input, contentLength)
            }
            else -> readBodyUntilEof(input)
        }
        return validatePublicIp(String(body, Charsets.US_ASCII))
    }

    private fun readChunkedBody(input: java.io.InputStream): ByteArray {
        val body = ByteArrayOutputStream()
        while (true) {
            val sizeLine = readAsciiLine(input)
            val chunkSize = sizeLine.substringBefore(';').trim().toIntOrNull(16)
                ?: throw IOException("Некорректный chunked-ответ сервиса определения IP")
            if (chunkSize == 0) {
                while (readAsciiLine(input).isNotEmpty()) Unit
                return body.toByteArray()
            }
            if (chunkSize < 0 || body.size() + chunkSize > MAX_RESPONSE_BODY) {
                throw IOException("Ответ сервиса определения IP слишком большой")
            }
            body.write(readExactly(input, chunkSize))
            if (input.read() != '\r'.code || input.read() != '\n'.code) {
                throw IOException("Некорректный chunked-ответ сервиса определения IP")
            }
        }
    }

    private fun readBodyUntilEof(input: java.io.InputStream): ByteArray {
        val body = ByteArrayOutputStream()
        val buffer = ByteArray(64)
        while (true) {
            val count = input.read(buffer)
            if (count < 0) return body.toByteArray()
            if (body.size() + count > MAX_RESPONSE_BODY) {
                throw IOException("Ответ сервиса определения IP слишком большой")
            }
            body.write(buffer, 0, count)
        }
    }

    private fun readAsciiLine(input: java.io.InputStream): String {
        val line = ByteArrayOutputStream()
        while (line.size() <= 256) {
            val value = input.read()
            if (value < 0) throw EOFException("Неполный chunked-ответ сервиса определения IP")
            if (value == '\n'.code) {
                val bytes = line.toByteArray()
                val length = if (bytes.lastOrNull() == '\r'.code.toByte()) bytes.size - 1 else bytes.size
                return String(bytes, 0, length, Charsets.US_ASCII)
            }
            line.write(value)
        }
        throw IOException("Слишком длинная строка в ответе сервиса определения IP")
    }

    private fun readExactly(input: java.io.InputStream, length: Int): ByteArray {
        val bytes = ByteArray(length)
        var offset = 0
        while (offset < bytes.size) {
            val count = input.read(bytes, offset, bytes.size - offset)
            if (count < 0) throw EOFException("Неполный ответ сервиса определения IP")
            if (count > 0) offset += count
        }
        return bytes
    }

    private fun validatePublicIp(value: String): String {
        val address = value.trim()
        if (ProxyBridge.parseLiteralIPv4(address) != null) return address
        if (address.contains(':')) {
            val parsed = try {
                InetAddress.getByName(address)
            } catch (_: Exception) {
                null
            }
            if (parsed is Inet6Address) return parsed.hostAddress ?: address
        }
        throw IOException("Сервис определения IP вернул некорректный адрес")
    }
}
