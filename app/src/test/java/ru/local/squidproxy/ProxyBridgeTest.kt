package ru.local.squidproxy

import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.io.IOException
import kotlin.concurrent.thread
import org.junit.Assert.assertEquals
import org.junit.Assert.fail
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
    fun healthCheckAcceptsForbiddenConnectResponse() {
        val result = healthCheckWithResponse(
            "HTTP/1.1 403 Forbidden\r\nContent-Length: 0\r\n\r\n"
        )

        assertEquals("Подключено", result.status)
    }

    @Test
    fun healthCheckReportsProxyAuthorizationFailure() {
        val result = healthCheckWithResponse(
            "HTTP/1.1 407 Proxy Authentication Required\r\nContent-Length: 0\r\n\r\n"
        )

        assertEquals("Ошибка авторизации (407)", result.status)
    }

    @Test
    fun httpConnectTunnelAcceptsSuccessfulResponse() {
        withHttpProxyResponse("HTTP/1.1 200 Connection established\r\n\r\n") { socket ->
            ProxyBridge.establishHttpConnectTunnel(
                socket,
                "dns.google",
                443,
                username = "",
                password = ""
            )
        }
    }

    @Test
    fun httpConnectTunnelRejectsForbiddenResponse() {
        withHttpProxyResponse("HTTP/1.1 403 Forbidden\r\nContent-Length: 0\r\n\r\n") { socket ->
            try {
                ProxyBridge.establishHttpConnectTunnel(
                    socket,
                    "dns.google",
                    443,
                    username = "",
                    password = ""
                )
                fail("Expected CONNECT rejection")
            } catch (exception: IOException) {
                assertEquals("Прокси отклонил CONNECT: HTTP 403", exception.message)
            }
        }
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

    private fun withHttpProxyResponse(response: String, action: (Socket) -> Unit) {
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
            Socket().use { socket ->
                socket.connect(InetAddress.getLoopbackAddress().let {
                    java.net.InetSocketAddress(it, server.localPort)
                })
                action(socket)
            }
            responder.join(5_000)
        }
    }
}
