package ru.local.squidproxy

import java.net.InetAddress
import java.net.ServerSocket
import kotlin.concurrent.thread
import org.junit.Assert.assertEquals
import org.junit.Test

class ProxyBridgeTest {
    @Test
    fun healthCheckAcceptsSuccessfulConnectResponse() {
        val result = healthCheckWithResponse(
            "HTTP/1.1 200 Connection established\r\nContent-Length: 0\r\n\r\n"
        )

        assertEquals("Подключено", result.status)
    }

    @Test
    fun healthCheckRejectsForbiddenConnectResponse() {
        val result = healthCheckWithResponse(
            "HTTP/1.1 403 Forbidden\r\nContent-Length: 0\r\n\r\n"
        )

        assertEquals("Ошибка прокси (403)", result.status)
    }

    private fun healthCheckWithResponse(response: String): ProxyHealthCheckResult {
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
            val responder = thread(isDaemon = true) {
                server.accept().use { socket ->
                    val reader = socket.getInputStream().bufferedReader(Charsets.US_ASCII)
                    while (reader.readLine()?.isNotEmpty() == true) Unit
                    socket.getOutputStream().apply {
                        write(response.toByteArray(Charsets.US_ASCII))
                        flush()
                    }
                }
            }
            val result = ProxyBridge.healthCheck(
                ProxySettings(host = "127.0.0.1", port = server.localPort)
            ) { true }
            responder.join(5_000)
            return result
        }
    }
}
