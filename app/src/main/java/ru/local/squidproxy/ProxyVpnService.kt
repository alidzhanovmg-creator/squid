package ru.local.squidproxy

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.VpnService
import android.os.Build
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.system.OsConstants
import android.util.Log
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.SequenceInputStream
import java.net.*
import java.net.Inet4Address
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.SocketTimeoutException
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.UUID

data class StatusState(
    val status: String = "Отключено",
    val reason: String = ""
)

data class TrafficStats(
    val uploadedBytes: Long = 0,
    val downloadedBytes: Long = 0
)

object TunnelState {
    val status = MutableStateFlow(StatusState())
    val isRunning = MutableStateFlow(false)
    val traffic = MutableStateFlow(TrafficStats())
    val isAppVisible = MutableStateFlow(false)
    val stopCompleted = MutableSharedFlow<Unit>()
}

class ProxyVpnService : VpnService() {
    companion object {
        const val ACTION_STOP = "ru.local.squidproxy.ACTION_STOP"
        const val NOTIFICATION_ID = 101
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var pfd: ParcelFileDescriptor? = null
    private var socksServer: ServerSocket? = null
    private var pool: ExecutorService? = null
    private val activeSocksClients = ConcurrentHashMap.newKeySet<Socket>()
    private val activeUdpRelays = ConcurrentHashMap.newKeySet<DatagramSocket>()
    private var healthJob: Job? = null
    private var reconnectJob: Job? = null
    private var reconnectStartedAtMs: Long = 0L
    private var notificationJob: Job? = null
    private var trafficJob: Job? = null
    private val healthCheckMutex = Mutex()
    private val uploadedBytes = AtomicLong()
    private val downloadedBytes = AtomicLong()
    @Volatile private var localSocksUsername: String? = null
    @Volatile private var localSocksPassword: String? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private var settings = ProxySettings()
    private var terminalFailure: StatusState? = null
    @Volatile private var stopRequested = false
    private var startJob: Job? = null
    private var stopJob: Job? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            requestStop()
            return START_NOT_STICKY
        }
        stopRequested = false
        terminalFailure = null
        TunnelState.status.value = StatusState("Проверка...", "")
        createNotificationChannel()
        startForeground(
            NOTIFICATION_ID,
            buildNotification(),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        )
        observeTunnelStatus()
        startJob?.cancel()
        startJob = scope.launch {
            try {
                val newSettings = SettingsStore.load(applicationContext)
                currentCoroutineContext().ensureActive()
                startTunnel(newSettings)
            } catch (exception: CancellationException) {
                throw exception
            } catch (exception: Exception) {
                Log.e("ProxyVpnService", "Failed to start VPN", exception)
                stopTunnelAfterFailure(
                    ProxyHealthCheckResult(
                        "Ошибка запуска VPN",
                        exception.localizedMessage ?: exception.javaClass.simpleName
                    )
                )
            }
        }
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onTaskRemoved(rootIntent: Intent?) {
        requestStop()
        super.onTaskRemoved(rootIntent)
    }

    override fun onRevoke() {
        stopRequested = true
        startJob?.cancel()
        stopTunnel()
        TunnelState.status.value = StatusState("Отключено", "")
        TunnelState.isRunning.value = false
        stopSelf()
        super.onRevoke()
    }

    override fun onDestroy() {
        val failure = terminalFailure
        stopTunnel()
        failure?.let {
            TunnelState.status.value = it
            TunnelState.isRunning.value = false
        }
        scope.cancel()
        super.onDestroy()
    }

    private suspend fun startTunnel(newSettings: ProxySettings) {
        TunnelState.status.value = StatusState("Проверка...", "")
        ProxyQuickSettingsTileService.requestUpdate(this)

        val healthCheck = ProxyBridge.healthCheck(newSettings, ::protect)
        currentCoroutineContext().ensureActive()
        if (stopRequested) {
            stopTunnel()
            return
        }
        if (healthCheck.status != "Подключено" && healthCheck.status != "Нет связи с прокси") {
            stopTunnelAfterFailure(healthCheck)
            return
        }
        if (healthCheck.status != "Подключено") {
            TunnelState.status.value = StatusState(healthCheck.status, healthCheck.reason)
        }

        stopTunnelResources(updateState = false)
        settings = newSettings
        if (healthCheck.status == "Подключено") {
            TunnelState.status.value = StatusState("Проверка...", "")
        }

        val builder = Builder()
            .setSession("Shmel Proxy")
            .setMtu(1500)
            .addAddress("10.8.0.2", 32)
            .addRoute("0.0.0.0", 0)
            .allowFamily(OsConstants.AF_INET)
        if (settings.dnsMode != DnsMode.NONE) {
            builder.addDnsServer("10.8.0.2")
        }
        try {
            if (settings.perAppRoutingEnabled) {
                val selectedApps = settings.tunneledApps.filter { it != packageName }
                if (selectedApps.isEmpty()) {
                    stopTunnelAfterFailure(
                        ProxyHealthCheckResult(
                            "Ошибка настроек приложений",
                            "Выберите хотя бы одно приложение для туннелирования"
                        )
                    )
                    return
                }
                selectedApps.forEach { builder.addAllowedApplication(it) }
            } else {
                // The app's proxy connections must use the underlying network, not feed back into its VPN.
                builder.addDisallowedApplication(packageName)
            }
        } catch (_: android.content.pm.PackageManager.NameNotFoundException) {
            stopTunnelAfterFailure(
                ProxyHealthCheckResult(
                    "Ошибка настроек приложений",
                    "Одно из выбранных приложений больше не установлено"
                )
            )
            return
        }

        for (token in settings.noProxy.split(',', ' ', '\n', '\r', '\t')) {
            val record = token.trim()
            if (record.isEmpty() || record.contains(':') || !record.contains('/')) continue
            val parts = record.split('/')
            if (parts.size != 2) continue
            val ipText = parts[0]
            val prefix = parts[1].toIntOrNull()
            if (prefix !in 0..32) continue
            val prefixValue = prefix ?: continue
            val ip = ProxyBridge.parseLiteralIPv4(ipText)
            if (ip is Inet4Address) {
                try {
                    builder.excludeRoute(android.net.IpPrefix(ip, prefixValue))
                } catch (_: Exception) {
                }
            }
        }

        val established = try {
            builder.establish()
        } catch (_: Exception) {
            stopTunnelAfterFailure(
                ProxyHealthCheckResult("Нет связи с прокси", "Не удалось запустить VPN")
            )
            return
        }
        if (established == null) {
            stopTunnelAfterFailure(
                ProxyHealthCheckResult("Нет связи с прокси", "Не удалось создать VPN-интерфейс")
            )
            return
        }
        val coroutineContext = currentCoroutineContext()
        if (!coroutineContext.isActive || stopRequested) {
            established.close()
            return
        }
        pfd = established
        if (stopRequested) {
            stopTunnel()
            return
        }

        socksServer = try {
            ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        } catch (_: Exception) {
            stopTunnelAfterFailure(
                ProxyHealthCheckResult(
                    "Нет связи с прокси",
                    "Не удалось запустить локальный мост"
                )
            )
            null
        }
        if (stopRequested) {
            stopTunnel()
            return
        }
        val server = socksServer ?: return
        pool = ThreadPoolExecutor(
            0,
            64,
            60L,
            TimeUnit.SECONDS,
            SynchronousQueue()
        )
        val clientPool = pool!!
        val socksUsername = UUID.randomUUID().toString().replace("-", "")
        val socksPassword = UUID.randomUUID().toString().replace("-", "")
        localSocksUsername = socksUsername
        localSocksPassword = socksPassword

        val config = File(cacheDir, "hev-socks5-tunnel.yaml")
        config.writeText(
            "tunnel:\n" +
                "  mtu: 1500\n" +
                "  ipv4: 10.8.0.2\n" +
                "socks5:\n" +
                "  address: 127.0.0.1\n" +
                "  port: ${server.localPort}\n" +
                "  username: $socksUsername\n" +
                "  password: $socksPassword\n" +
                if (settings.dnsMode == DnsMode.NONE) "" else "  udp: udp\n",
            Charsets.UTF_8
        )

        if (stopRequested) {
            stopTunnel()
            return
        }
        if (!startNativeTunnel(config.absolutePath, established.fd)) {
            return
        }
        TunnelState.isRunning.value = true
        currentCoroutineContext().ensureActive()
        if (stopRequested || !TunnelState.isRunning.value) {
            stopTunnel()
            return
        }

        clientPool.execute {
            while (!server.isClosed) {
                try {
                    val client = server.accept()
                    activeSocksClients.add(client)
                    try {
                        clientPool.execute { handleSocksClient(client) }
                    } catch (_: RejectedExecutionException) {
                        activeSocksClients.remove(client)
                        try {
                            client.close()
                        } catch (_: Exception) {
                        }
                    }
                } catch (_: Exception) {
                    break
                }
            }
        }

        if (!TunnelState.isRunning.value) return
        registerNetworkCallback()
        runHealthCheck()
        healthJob = scope.launch {
            while (isActive && TunnelState.isRunning.value) {
                delay(15_000)
                runHealthCheck()
            }
        }
        trafficJob = scope.launch {
            while (isActive && TunnelState.isRunning.value) {
                if (TunnelState.isAppVisible.value) {
                    TunnelState.traffic.value = TrafficStats(
                        uploadedBytes = uploadedBytes.get(),
                        downloadedBytes = downloadedBytes.get()
                    )
                    delay(1_000)
                } else {
                    delay(15_000)
                }
            }
        }
    }

    private fun stopTunnel() {
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopTunnelResources()
    }

    private fun requestStop() {
        if (stopJob?.isActive == true) return
        stopRequested = true
        val pendingStart = startJob
        pendingStart?.cancel()
        stopJob = scope.launch {
            pendingStart?.join()
            stopTunnelResources()
            withContext(Dispatchers.Main.immediate) {
                stopForeground(STOP_FOREGROUND_REMOVE)
            }
            TunnelState.stopCompleted.emit(Unit)
            withContext(Dispatchers.Main.immediate) {
                stopSelf()
            }
        }
    }

    private fun stopTunnelAfterFailure(result: ProxyHealthCheckResult) {
        val failure = StatusState(result.status, result.reason)
        stopRequested = true
        terminalFailure = failure
        stopTunnel()
        TunnelState.status.value = failure
        TunnelState.isRunning.value = false
        stopSelf()
    }

    private fun stopTunnelResources(updateState: Boolean = true) {
        healthJob?.cancel()
        healthJob = null
        trafficJob?.cancel()
        trafficJob = null
        uploadedBytes.set(0)
        downloadedBytes.set(0)
        TunnelState.traffic.value = TrafficStats()
        networkCallback?.let {
            (getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager).unregisterNetworkCallback(it)
        }
        networkCallback = null
        reconnectJob?.cancel()
        reconnectJob = null
        reconnectStartedAtMs = 0L
        pool?.shutdownNow()
        pool = null
        activeSocksClients.toList().forEach { client ->
            try {
                client.close()
            } catch (_: Exception) {
            }
        }
        activeSocksClients.clear()
        activeUdpRelays.toList().forEach { relay ->
            try {
                relay.close()
            } catch (_: Exception) {
            }
        }
        activeUdpRelays.clear()
        socksServer?.close()
        socksServer = null
        stopNativeTunnel()
        localSocksUsername = null
        localSocksPassword = null
        // The native tunnel borrows this descriptor and leaves closing it to the caller.
        pfd?.close()
        pfd = null
        if (updateState) {
            TunnelState.status.value = StatusState("Отключено", "")
            TunnelState.isRunning.value = false
            ProxyQuickSettingsTileService.requestUpdate(this)
        }
    }

    private fun createNotificationChannel() {
        val manager = getSystemService(NotificationManager::class.java)
        val channel = NotificationChannel(
            "squid_vpn_channel",
            "Shmel Proxy",
            NotificationManager.IMPORTANCE_LOW
        )
        manager.createNotificationChannel(channel)
    }

    private fun buildNotification(state: StatusState = TunnelState.status.value): Notification {
        val stopIntent = Intent(this, ProxyVpnService::class.java).setAction(ACTION_STOP)
        val pending = PendingIntent.getService(
            this,
            0,
            stopIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val notificationText = if (state.reason.isBlank()) {
            state.status
        } else {
            "${state.status}: ${state.reason}"
        }
        return NotificationCompat.Builder(this, "squid_vpn_channel")
            .setSmallIcon(R.drawable.ic_vpn)
            .setContentTitle("Shmel Proxy")
            .setContentText(notificationText)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .addAction(R.drawable.ic_vpn, "Отключить", pending)
            .build()
    }

    private fun observeTunnelStatus() {
        notificationJob?.cancel()
        notificationJob = scope.launch {
            TunnelState.status.collect { state ->
                if (stopRequested || !TunnelState.isRunning.value) return@collect
                val manager = getSystemService(NotificationManager::class.java)
                manager.notify(NOTIFICATION_ID, buildNotification(state))
            }
        }
    }

    private fun registerNetworkCallback() {
        val manager = getSystemService(ConnectivityManager::class.java)
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                runHealthCheck()
            }

            override fun onLost(network: Network) {
                if (TunnelState.isRunning.value) {
                    TunnelState.status.value = StatusState(
                        "Нет связи с прокси",
                        "Сетевое подключение было потеряно"
                    )
                    scheduleReconnect()
                    runHealthCheck()
                }
            }
        }
        try {
            manager.registerNetworkCallback(
                NetworkRequest.Builder()
                    .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    .build(),
                callback
            )
            networkCallback = callback
        } catch (_: Exception) {
        }
    }

    private fun runHealthCheck() {
        scope.launch {
            performHealthCheck()
        }
    }

    private suspend fun performHealthCheck() {
        healthCheckMutex.withLock {
            if (stopRequested || !TunnelState.isRunning.value) return
            val result = ProxyBridge.healthCheck(settings, ::protect)
            if (stopRequested || !TunnelState.isRunning.value) return
            if (result.status != "Подключено") {
                if (result.status == "Нет связи с прокси") {
                    TunnelState.status.value = StatusState(result.status, result.reason)
                    scheduleReconnect()
                } else {
                    reconnectJob?.cancel()
                    reconnectJob = null
                    stopTunnelAfterFailure(result)
                }
                return
            }
            reconnectJob?.cancel()
            reconnectJob = null
            reconnectStartedAtMs = 0L
            TunnelState.status.value = StatusState(result.status, "")
        }
    }

    private fun scheduleReconnect() {
        if (stopRequested || !TunnelState.isRunning.value) return
        if (reconnectJob?.isActive == true) return
        reconnectStartedAtMs =
            if (reconnectStartedAtMs == 0L) SystemClock.elapsedRealtime() else reconnectStartedAtMs
        reconnectJob = scope.launch {
            while (isActive && !stopRequested && TunnelState.isRunning.value) {
                delay(5_000)
                if (!isActive || stopRequested || !TunnelState.isRunning.value) break
                if (SystemClock.elapsedRealtime() - reconnectStartedAtMs >= 5 * 60_000L) {
                    reconnectStartedAtMs = 0L
                    requestStop()
                    break
                }
                performHealthCheck()
                if (TunnelState.status.value.status == "Подключено") break
            }
            reconnectJob = null
        }
    }

    private fun handleSocksClient(client: Socket) {
        client.soTimeout = 30_000
        try {
            val input = client.getInputStream()
            val output = client.getOutputStream()
            val hello = ByteArray(2)
            if (readExactly(input, hello) != 2 || hello[0].toInt() != 5) return
            val methodCount = hello[1].toInt() and 0xff
            val methods = ByteArray(methodCount)
            if (readExactly(input, methods) != methodCount) return
            if (methods.none { (it.toInt() and 0xff) == 2 }) {
                output.write(byteArrayOf(5, 0xff.toByte()))
                output.flush()
                return
            }
            output.write(byteArrayOf(5, 2))
            output.flush()
            val authenticated = authenticateLocalSocks(input)
            output.write(byteArrayOf(1, if (authenticated) 0 else 1))
            output.flush()
            if (!authenticated) return

            val header = ByteArray(4)
            if (readExactly(input, header) != 4 || header[0].toInt() != 5) return
            val command = header[1].toInt() and 0xff
            if (command != 1 && command != 3) {
                output.write(byteArrayOf(5, 7, 0, 1, 0, 0, 0, 0, 0, 0))
                output.flush()
                return
            }
            val atyp = header[3].toInt() and 0xff
            val host: String
            val destination: InetAddress?
            when (atyp) {
                0x01 -> {
                    val bytes = ByteArray(4)
                    if (readExactly(input, bytes) != 4) return
                    destination = InetAddress.getByAddress(bytes)
                    if (destination !is Inet4Address) return
                    host = destination.hostAddress ?: return
                }
                0x03 -> {
                    val lengthByte = input.read()
                    if (lengthByte <= 0) return
                    val bytes = ByteArray(lengthByte)
                    if (readExactly(input, bytes) != lengthByte) return
                    host = String(bytes, Charsets.US_ASCII)
                    destination = ProxyBridge.parseLiteralIPv4(host)
                }
                else -> {
                    output.write(byteArrayOf(5, 8, 0, 1, 0, 0, 0, 0, 0, 0))
                    output.flush()
                    return
                }
            }
            val portBytes = ByteArray(2)
            if (readExactly(input, portBytes) != 2) return
            val port = ((portBytes[0].toInt() and 0xff) shl 8) or (portBytes[1].toInt() and 0xff)
            if (command == 3) {
                if (settings.dnsMode == DnsMode.NONE) {
                    output.write(byteArrayOf(5, 7, 0, 1, 0, 0, 0, 0, 0, 0))
                    output.flush()
                    return
                }
                handleSocksUdpAssociate(client, input, output)
                return
            }
            routeTcp(client, input, output, host, destination, port)
        } catch (_: Exception) {
        } finally {
            activeSocksClients.remove(client)
            try {
                client.close()
            } catch (_: Exception) {
            }
        }
    }

    private fun authenticateLocalSocks(input: InputStream): Boolean {
        val version = input.read()
        val usernameLength = input.read()
        if (version != 1 || usernameLength !in 1..255) return false
        val username = ByteArray(usernameLength)
        if (readExactly(input, username) != usernameLength) return false
        val passwordLength = input.read()
        if (passwordLength !in 1..255) return false
        val password = ByteArray(passwordLength)
        if (readExactly(input, password) != passwordLength) return false

        val expectedUsername = localSocksUsername?.toByteArray(Charsets.UTF_8) ?: return false
        val expectedPassword = localSocksPassword?.toByteArray(Charsets.UTF_8) ?: return false
        return MessageDigest.isEqual(username, expectedUsername) and
            MessageDigest.isEqual(password, expectedPassword)
    }

    private fun routeTcp(
        client: Socket,
        input: InputStream,
        output: OutputStream,
        host: String,
        destination: InetAddress?,
        port: Int
    ) {
        if (settings.dnsMode != DnsMode.NONE && port == 53) {
            handleDnsOverTcp(input, output)
            return
        }
        val noProxy = ProxyBridge.isNoProxy(settings.noProxy, host, destination)
        if (noProxy) {
            openDirect(client, input, output, host, destination, port)
            return
        }
        if (settings.protocol == "SOCKS5" && port != 80 && port != 443) {
            openSocks5Tunnel(client, output, destination?.hostAddress ?: host, port)
            return
        }
        if (port != 80 && port != 443) {
            openDirect(client, input, output, host, destination, port)
            return
        }
        if (port == 80) {
            handleHttpProxy(client, input, output, host, destination)
        } else {
            handleHttpsProxy(client, input, output, host, destination)
        }
    }

    private fun handleDnsOverTcp(
        input: InputStream,
        output: OutputStream
    ) {
        val lengthBytes = ByteArray(2)
        while (readExactly(input, lengthBytes) == lengthBytes.size) {
            val length = ((lengthBytes[0].toInt() and 0xff) shl 8) or
                (lengthBytes[1].toInt() and 0xff)
            if (length !in DnsPacket.HEADER_SIZE..DnsPacket.MAX_MESSAGE_SIZE) return
            val query = ByteArray(length)
            if (readExactly(input, query) != length) return
            val response = try {
                DohResolver.resolve(query, settings, ::protect)
            } catch (exception: Exception) {
                reportProxyTrafficError(
                    "Ошибка DoH: ${exception.localizedMessage ?: exception.javaClass.simpleName}"
                )
                DnsPacket.servFail(query) ?: return
            }
            output.write(byteArrayOf((response.size ushr 8).toByte(), response.size.toByte()))
            output.write(response)
            output.flush()
            uploadedBytes.addAndGet(query.size.toLong() + 2)
            downloadedBytes.addAndGet(response.size.toLong() + 2)
        }
    }

    private data class SocksUdpDatagram(
        val responseHeader: ByteArray,
        val destinationPort: Int,
        val dnsPayload: ByteArray
    )

    private fun handleSocksUdpAssociate(
        client: Socket,
        controlInput: InputStream,
        output: OutputStream
    ) {
        val relay = try {
            DatagramSocket(null).apply {
                bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0))
                soTimeout = 1_000
            }
        } catch (_: Exception) {
            output.write(byteArrayOf(5, 1, 0, 1, 0, 0, 0, 0, 0, 0))
            output.flush()
            return
        }
        activeUdpRelays.add(relay)
        try {
            val port = relay.localPort
            output.write(
                byteArrayOf(
                    5, 0, 0, 1, 127, 0, 0, 1,
                    (port ushr 8).toByte(), port.toByte()
                )
            )
            output.flush()
            client.soTimeout = 1_000
            var clientUdpPort: Int? = null
            while (!client.isClosed && !relay.isClosed) {
                val packet = DatagramPacket(ByteArray(65_535), 65_535)
                try {
                    relay.receive(packet)
                } catch (_: SocketTimeoutException) {
                    try {
                        if (controlInput.read() < 0) return
                        return
                    } catch (_: SocketTimeoutException) {
                        continue
                    }
                }
                if (!packet.address.isLoopbackAddress) continue
                if (clientUdpPort == null) clientUdpPort = packet.port
                if (clientUdpPort != packet.port) continue
                val request = parseSocksUdpPacket(packet.data, packet.length) ?: continue
                if (request.destinationPort != 53) continue
                val response = try {
                    DohResolver.resolve(request.dnsPayload, settings, ::protect)
                } catch (exception: Exception) {
                    reportProxyTrafficError(
                        "Ошибка DoH: ${exception.localizedMessage ?: exception.javaClass.simpleName}"
                    )
                    DnsPacket.servFail(request.dnsPayload) ?: continue
                }
                val responsePayload = if (request.responseHeader.size + response.size > 65_507) {
                    DnsPacket.servFail(request.dnsPayload) ?: continue
                } else {
                    response
                }
                val responsePacket = request.responseHeader + responsePayload
                relay.send(
                    DatagramPacket(
                        responsePacket,
                        responsePacket.size,
                        packet.address,
                        packet.port
                    )
                )
                uploadedBytes.addAndGet(request.dnsPayload.size.toLong())
                downloadedBytes.addAndGet(response.size.toLong())
            }
        } finally {
            activeUdpRelays.remove(relay)
            relay.close()
        }
    }

    private fun parseSocksUdpPacket(bytes: ByteArray, length: Int): SocksUdpDatagram? {
        if (length < 10 || bytes[0] != 0.toByte() || bytes[1] != 0.toByte() ||
            bytes[2] != 0.toByte()
        ) return null
        var index = 4
        when (bytes[3].toInt() and 0xff) {
            1 -> index += 4
            3 -> {
                if (index >= length) return null
                index += 1 + (bytes[index].toInt() and 0xff)
            }
            4 -> index += 16
            else -> return null
        }
        if (index + 2 >= length) return null
        val destinationPort = ((bytes[index].toInt() and 0xff) shl 8) or
            (bytes[index + 1].toInt() and 0xff)
        val payloadOffset = index + 2
        val payload = bytes.copyOfRange(payloadOffset, length)
        if (!DnsPacket.isQuery(payload)) return null
        return SocksUdpDatagram(bytes.copyOfRange(0, payloadOffset), destinationPort, payload)
    }

    private fun openDirect(
        client: Socket,
        input: InputStream,
        output: OutputStream,
        host: String,
        destination: InetAddress?,
        port: Int
    ) {
        val upstream = ProxyBridge.socketFor(destination?.hostAddress ?: host, port, protectSocket = ::protect)
            ?: return
        writeSocksTcpSuccess(output)
        copyTraffic(client, client, upstream)
    }

    private fun writeSocksTcpSuccess(output: OutputStream) {
        output.write(byteArrayOf(5, 0, 0, 1, 0, 0, 0, 0, 0, 0))
        output.flush()
    }

    private fun handleHttpProxy(
        client: Socket,
        input: java.io.InputStream,
        output: java.io.OutputStream,
        host: String,
        destination: InetAddress?
    ) {
        val initial = ProxyBridge.readInitialPayload(input) ?: return
        if (!ProxyBridge.isHttpRequestPrefix(initial)) {
            openProxyTunnel(client, output, destination?.hostAddress ?: host, 80, initial)
            return
        }
        val headers = ProxyBridge.readHttpHeaders(SequenceInputStream(ByteArrayInputStream(initial), input))
        val headerHost = ProxyBridge.extractHost(headers) ?: host
        if (ProxyBridge.isNoProxy(settings.noProxy, headerHost, destination)) {
            openDirectWithInitial(client, input, output, headerHost, destination, 80, headers)
            return
        }
        val socks5 = settings.protocol == "SOCKS5"
        val upstream = if (socks5) {
            socks5SocketFor(headerHost, 80)
        } else {
            connectProxySocket(80)
        }
        if (upstream == null) {
            if (!socks5) {
                reportProxyTrafficError("Не удалось подключиться к Squid для HTTP-запроса")
            }
            return
        }
        try {
            upstream.soTimeout = 30_000
            writeSocksTcpSuccess(output)
            val payload = if (socks5) headers else rewriteHttp(headers, headerHost)
            upstream.getOutputStream().write(payload)
            upstream.getOutputStream().flush()
            uploadedBytes.addAndGet(payload.size.toLong())
            copyTraffic(client, upstream, client)
        } finally {
            upstream.close()
        }
    }

    private fun handleHttpsProxy(
        client: Socket,
        input: java.io.InputStream,
        output: java.io.OutputStream,
        host: String,
        destination: InetAddress?
    ) {
        val hello = ProxyBridge.readInitialPayload(input) ?: return
        val sni = ProxyBridge.extractSni(hello)
        val targetHost = sni ?: (destination?.hostAddress ?: host)
        if (ProxyBridge.isNoProxy(settings.noProxy, sni, destination)) {
            val targetAddress = if (sni != null) {
                ProxyBridge.resolveIPv4(sni) ?: destination
            } else {
                destination
            }
            openDirectWithInitial(client, input, output, targetHost, targetAddress, 443, hello)
            return
        }
        openProxyTunnel(client, output, targetHost, 443, hello)
    }

    private fun openProxyTunnel(
        client: Socket,
        output: OutputStream,
        targetHost: String,
        targetPort: Int,
        initial: ByteArray
    ) {
        val socks5 = settings.protocol == "SOCKS5"
        val upstream = if (socks5) {
            socks5SocketFor(targetHost, targetPort)
        } else {
            connectProxySocket(targetPort)
        }
        if (upstream == null) {
            if (!socks5) reportProxyTrafficError("Не удалось подключиться к Squid для CONNECT")
            return
        }
        try {
            upstream.soTimeout = 30_000
            if (!socks5) {
                val request = buildString {
                    append("CONNECT $targetHost:$targetPort HTTP/1.1\r\n")
                    append("Host: $targetHost:$targetPort\r\n")
                    ProxyBridge.authorizationHeader(settings.username, settings.password)?.let {
                        append("$it\r\n")
                    }
                    append("Proxy-Connection: keep-alive\r\n\r\n")
                }
                upstream.getOutputStream().write(request.toByteArray(Charsets.US_ASCII))
                upstream.getOutputStream().flush()
                val responseHeaders = ProxyBridge.readHttpHeaders(upstream.getInputStream())
                val status = String(responseHeaders, Charsets.ISO_8859_1)
                    .lineSequence()
                    .firstOrNull()
                val code = status?.split(' ')?.getOrNull(1)?.toIntOrNull()
                if (code !in 200..299) {
                    reportProxyTrafficError(
                        if (code == null) "Squid вернул некорректный ответ на CONNECT" else
                            "Squid отклонил CONNECT на порт $targetPort: HTTP $code"
                    )
                    return
                }
            }
            writeSocksTcpSuccess(output)
            upstream.getOutputStream().write(initial)
            upstream.getOutputStream().flush()
            uploadedBytes.addAndGet(initial.size.toLong())
            copyTraffic(client, upstream, client)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        } catch (exception: Exception) {
            val detail = exception.localizedMessage
                ?.takeIf(String::isNotBlank)
                ?: exception.javaClass.simpleName
            reportProxyTrafficError(
                "Ошибка передачи данных через CONNECT на порт $targetPort: $detail"
            )
        } finally {
            upstream.close()
        }
    }

    private fun openDirectWithInitial(
        client: Socket,
        input: java.io.InputStream,
        output: java.io.OutputStream,
        host: String,
        destination: InetAddress?,
        port: Int,
        initial: ByteArray
    ) {
        val upstream = ProxyBridge.socketFor(
            destination?.hostAddress ?: host,
            port,
            protectSocket = ::protect
        ) ?: return
        try {
            writeSocksTcpSuccess(output)
            upstream.getOutputStream().write(initial)
            upstream.getOutputStream().flush()
            uploadedBytes.addAndGet(initial.size.toLong())
            copyTraffic(client, upstream, client)
        } finally {
            upstream.close()
        }
    }

    private fun connectProxySocket(portHint: Int): java.net.Socket? =
        if (settings.protocol == "HTTPS") {
            ProxyBridge.sslSocketFor(settings.host, settings.port, protectSocket = ::protect)
        } else {
            ProxyBridge.socketFor(settings.host, settings.port, protectSocket = ::protect)
        }

    private fun socks5SocketFor(targetHost: String, targetPort: Int): Socket? =
        try {
            ProxyBridge.socks5SocketFor(
                proxyHost = settings.host,
                proxyPort = settings.port,
                targetHost = targetHost,
                targetPort = targetPort,
                username = settings.username,
                password = settings.password,
                protectSocket = ::protect
            ) ?: run {
                reportProxyTrafficError(
                    "Не удалось подключиться к SOCKS5-серверу ${settings.host}:${settings.port}"
                )
                null
            }
        } catch (exception: IOException) {
            val detail = exception.localizedMessage
                ?.takeIf(String::isNotBlank)
                ?: exception.javaClass.simpleName
            reportProxyTrafficError("Ошибка SOCKS5 для $targetHost:$targetPort: $detail")
            null
        }

    private fun openSocks5Tunnel(
        client: Socket,
        output: OutputStream,
        targetHost: String,
        targetPort: Int
    ) {
        val upstream = socks5SocketFor(targetHost, targetPort)
        if (upstream == null) return
        try {
            writeSocksTcpSuccess(output)
            copyTraffic(client, upstream, client)
        } finally {
            upstream.close()
        }
    }

    private fun copyTraffic(client: Socket, first: Socket, second: Socket) {
        ProxyBridge.copyBidirectional(first, second) { source, count ->
            if (source === client) {
                uploadedBytes.addAndGet(count.toLong())
            } else {
                downloadedBytes.addAndGet(count.toLong())
            }
        }
    }

    private fun reportProxyTrafficError(reason: String) {
        Log.e("ProxyVpnService", reason)
        TunnelState.status.value = TunnelState.status.value.copy(reason = reason)
    }

    private fun rewriteHttp(headers: ByteArray, host: String): ByteArray {
        val text = String(headers, Charsets.ISO_8859_1)
        val lines = text.replace("\r\n", "\n").split('\n')
        val result = StringBuilder()
        val start = lines.firstOrNull().orEmpty()
        val parts = start.split(' ')
        val method = parts.firstOrNull() ?: "GET"
        val path = parts.getOrNull(1) ?: "/"
        val finalPath = if (path.startsWith("http://")) {
            val uri = java.net.URI(path)
            uri.rawPath.ifEmpty { "/" } +
                if (uri.rawQuery != null) "?${uri.rawQuery}" else ""
        } else path
        result.append("$method http://$host$finalPath HTTP/1.1\r\n")
        for (line in lines.drop(1)) {
            if (line.isBlank()) continue
            val name = line.substringBefore(':').trim()
            if (!name.equals("Proxy-Authorization", true) &&
                !name.equals("Connection", true) &&
                !name.equals("Proxy-Connection", true)
            ) {
                result.append(line).append("\r\n")
            }
        }
        ProxyBridge.authorizationHeader(settings.username, settings.password)?.let {
            result.append(it).append("\r\n")
        }
        result.append("Connection: close\r\n")
        result.append("Proxy-Connection: close\r\n")
        result.append("\r\n")
        return result.toString().toByteArray(Charsets.ISO_8859_1)
    }

    private fun readExactly(input: java.io.InputStream, bytes: ByteArray): Int {
        var read = 0
        while (read < bytes.size) {
            val count = input.read(bytes, read, bytes.size - read)
            if (count <= 0) break
            read += count
        }
        return read
    }

    private fun startNativeTunnel(configPath: String, fd: Int): Boolean {
        try {
            val type = Class.forName("hev.htproxy.TProxyService")
            val method = type.methods.firstOrNull {
                it.name == "TProxyStartService" &&
                    it.parameterTypes.size == 2 &&
                    it.parameterTypes[0] == String::class.java &&
                    it.parameterTypes[1] == Int::class.javaPrimitiveType
            }
            if (method == null) {
                stopTunnelAfterFailure(
                    ProxyHealthCheckResult("Нет связи с прокси", "hev-socks5-tunnel.aar не найден")
                )
                return false
            } else {
                val started = (method.invoke(null, configPath, fd) as? Number)?.toInt()
                if (started == null || started != 0) {
                    stopTunnelAfterFailure(
                        ProxyHealthCheckResult("Нет связи с прокси", "Не удалось запустить туннель")
                    )
                    return false
                }
            }
        } catch (_: Throwable) {
            stopTunnelAfterFailure(
                ProxyHealthCheckResult("Нет связи с прокси", "hev-socks5-tunnel.aar не найден")
            )
            return false
        }
        return true
    }

    private fun stopNativeTunnel() {
        try {
            val type = Class.forName("hev.htproxy.TProxyService")
            val method = type.methods.firstOrNull {
                it.name == "TProxyStopService" && it.parameterTypes.isEmpty()
            }
            if (method == null) {
                Log.e("ProxyVpnService", "Native tunnel stop method not found")
                return
            }
            method.invoke(null)
        } catch (exception: Exception) {
            Log.e("ProxyVpnService", "Failed to stop native tunnel", exception)
        }
    }
}
