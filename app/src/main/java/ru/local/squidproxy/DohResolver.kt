package ru.local.squidproxy

import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException
import java.net.IDN
import java.net.Socket
import javax.net.ssl.SSLParameters
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

internal object DohResolver {
    private const val CONNECT_TIMEOUT_MS = 5_000
    private const val READ_TIMEOUT_MS = 8_000
    private const val MAX_HEADER_BYTES = 16 * 1024
    private const val MAX_BODY_BYTES = DnsPacket.MAX_MESSAGE_SIZE

    private data class Endpoint(
        val host: String,
        val port: Int
    )

    fun resolve(
        query: ByteArray,
        settings: ProxySettings,
        protectSocket: (Socket) -> Boolean
    ): ByteArray {
        if (!DnsPacket.isQuery(query)) throw IOException("Некорректный DNS-запрос")
        val endpoint = endpoint(settings)
        return request(query, endpoint, settings, protectSocket)
    }

    private fun endpoint(settings: ProxySettings): Endpoint =
        when (settings.dnsMode) {
            DnsMode.GOOGLE -> Endpoint(
                host = "dns.google",
                port = 443
            )
            DnsMode.CLOUDFLARE -> Endpoint(
                host = "cloudflare-dns.com",
                port = 443
            )
            DnsMode.CUSTOM -> {
                if (!isValidDohHost(settings.customDnsHost) ||
                    settings.customDnsPort !in 1..65535
                ) {
                    throw IOException("Некорректные настройки произвольного DoH-сервера")
                }
                Endpoint(
                    IDN.toASCII(settings.customDnsHost.trim()),
                    settings.customDnsPort
                )
            }
            DnsMode.NONE -> throw IOException("DoH отключён")
        }

    private fun request(
        query: ByteArray,
        endpoint: Endpoint,
        settings: ProxySettings,
        protectSocket: (Socket) -> Boolean
    ): ByteArray {
        val upstream = connectThroughProfile(settings, endpoint, protectSocket)
        var tls: SSLSocket? = null
        try {
            val ssl = (SSLSocketFactory.getDefault() as SSLSocketFactory)
                .createSocket(upstream, endpoint.host, endpoint.port, true) as SSLSocket
            tls = ssl
            ssl.soTimeout = READ_TIMEOUT_MS
            ssl.sslParameters = SSLParameters().apply {
                if (ProxyBridge.parseLiteralIPv4(endpoint.host) == null) {
                    serverNames = listOf(javax.net.ssl.SNIHostName(endpoint.host))
                }
                endpointIdentificationAlgorithm = "HTTPS"
            }
            ssl.startHandshake()

            val hostHeader = if (endpoint.port == 443) endpoint.host else
                "${endpoint.host}:${endpoint.port}"
            val request = (
                "POST /dns-query HTTP/1.1\r\n" +
                    "Host: $hostHeader\r\n" +
                    "Accept: application/dns-message\r\n" +
                    "Content-Type: application/dns-message\r\n" +
                    "Content-Length: ${query.size}\r\n" +
                    "Connection: close\r\n\r\n"
                ).toByteArray(Charsets.US_ASCII)
            ssl.getOutputStream().apply {
                write(request)
                write(query)
                flush()
            }
            val response = readResponse(ssl.getInputStream())
            if (!DnsPacket.isResponseFor(response, query)) {
                throw IOException("DoH-сервер вернул некорректный DNS-ответ")
            }
            return response
        } finally {
            try {
                (tls ?: upstream).close()
            } catch (_: IOException) {
            }
        }
    }

    private fun connectThroughProfile(
        settings: ProxySettings,
        endpoint: Endpoint,
        protectSocket: (Socket) -> Boolean
    ): Socket {
        if (settings.protocol == "SOCKS5") {
            return ProxyBridge.socks5SocketFor(
                proxyHost = settings.host,
                proxyPort = settings.port,
                targetHost = endpoint.host,
                targetPort = endpoint.port,
                username = settings.username,
                password = settings.password,
                timeoutMs = CONNECT_TIMEOUT_MS,
                protectSocket = protectSocket
            ) ?: throw IOException(
                "Не удалось подключиться к SOCKS5-серверу ${settings.host}:${settings.port}"
            )
        }

        val proxySocket = when (settings.protocol) {
            "HTTP" -> ProxyBridge.socketFor(
                settings.host,
                settings.port,
                timeoutMs = CONNECT_TIMEOUT_MS,
                protectSocket = protectSocket
            )
            "HTTPS" -> ProxyBridge.sslSocketFor(
                settings.host,
                settings.port,
                timeoutMs = CONNECT_TIMEOUT_MS,
                protectSocket = protectSocket
            )
            else -> throw IOException("Неизвестный протокол прокси")
        } ?: throw IOException(
            "Не удалось подключиться к прокси ${settings.host}:${settings.port}"
        )

        try {
            ProxyBridge.establishHttpConnectTunnel(
                proxySocket,
                endpoint.host,
                endpoint.port,
                settings.username,
                settings.password,
                CONNECT_TIMEOUT_MS
            )
            return proxySocket
        } catch (exception: Exception) {
            try {
                proxySocket.close()
            } catch (_: IOException) {
            }
            throw exception
        }
    }

    private fun readResponse(input: java.io.InputStream): ByteArray {
        val headerBytes = ByteArrayOutputStream()
        var previous1 = -1
        var previous2 = -1
        var previous3 = -1
        while (headerBytes.size() < MAX_HEADER_BYTES) {
            val next = input.read()
            if (next < 0) throw EOFException("DoH-ответ оборвался до HTTP-заголовков")
            headerBytes.write(next)
            if (previous3 == '\r'.code && previous2 == '\n'.code &&
                previous1 == '\r'.code && next == '\n'.code
            ) {
                break
            }
            previous3 = previous2
            previous2 = previous1
            previous1 = next
        }
        if (headerBytes.size() >= MAX_HEADER_BYTES) {
            throw IOException("Заголовки DoH-ответа слишком велики")
        }
        val lines = String(headerBytes.toByteArray(), Charsets.ISO_8859_1)
            .split("\r\n")
            .filter(String::isNotEmpty)
        val statusCode = lines.firstOrNull()
            ?.split(' ')
            ?.getOrNull(1)
            ?.toIntOrNull()
        if (statusCode != 200) throw IOException("DoH-сервер вернул HTTP $statusCode")
        val headers = lines.drop(1).mapNotNull { line ->
            val separator = line.indexOf(':')
            if (separator <= 0) null else
                line.substring(0, separator).trim().lowercase() to
                    line.substring(separator + 1).trim()
        }.toMap()
        if (!headers["content-type"].orEmpty().startsWith("application/dns-message", true)) {
            throw IOException("DoH-сервер вернул неожиданный тип содержимого")
        }

        val transferEncoding = headers["transfer-encoding"]
        val body = if (transferEncoding?.contains("chunked", ignoreCase = true) == true) {
            readChunkedBody(input)
        } else {
            val length = headers["content-length"]?.toIntOrNull()
                ?: throw IOException("В DoH-ответе отсутствует корректная длина")
            if (length !in DnsPacket.HEADER_SIZE..MAX_BODY_BYTES) {
                throw IOException("Размер DoH-ответа недопустим")
            }
            ByteArray(length).also { readExactly(input, it) }
        }
        if (body.size !in DnsPacket.HEADER_SIZE..MAX_BODY_BYTES) {
            throw IOException("Размер DNS-ответа недопустим")
        }
        return body
    }

    private fun readChunkedBody(input: java.io.InputStream): ByteArray {
        val output = ByteArrayOutputStream()
        while (true) {
            val line = readLine(input)
            val length = line.substringBefore(';').trim().toIntOrNull(16)
                ?: throw IOException("Некорректная длина DoH-чанка")
            if (length < 0 || output.size() + length > MAX_BODY_BYTES) {
                throw IOException("Размер DoH-ответа слишком велик")
            }
            if (length == 0) {
                while (readLine(input).isNotEmpty()) Unit
                return output.toByteArray()
            }
            val chunk = ByteArray(length)
            readExactly(input, chunk)
            if (input.read() != '\r'.code || input.read() != '\n'.code) {
                throw IOException("Некорректное завершение DoH-чанка")
            }
            output.write(chunk)
        }
    }

    private fun readLine(input: java.io.InputStream): String {
        val line = ByteArrayOutputStream()
        while (line.size() <= MAX_HEADER_BYTES) {
            val next = input.read()
            if (next < 0) throw EOFException("DoH-ответ оборвался в HTTP-чанке")
            if (next == '\n'.code) {
                val bytes = line.toByteArray()
                if (bytes.isEmpty() || bytes.last() != '\r'.code.toByte()) {
                    throw IOException("Некорректная строка HTTP-чанка")
                }
                return String(bytes, 0, bytes.size - 1, Charsets.US_ASCII)
            }
            line.write(next)
        }
        throw IOException("Строка HTTP-чанка слишком велика")
    }

    private fun readExactly(input: java.io.InputStream, bytes: ByteArray) {
        var offset = 0
        while (offset < bytes.size) {
            val count = input.read(bytes, offset, bytes.size - offset)
            if (count < 0) throw EOFException("DoH-ответ оборвался")
            if (count > 0) offset += count
        }
    }
}
