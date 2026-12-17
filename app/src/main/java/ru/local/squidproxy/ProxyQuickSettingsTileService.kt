package ru.local.squidproxy

import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.VpnService
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch

class ProxyQuickSettingsTileService : TileService() {
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var stateJob: Job? = null

    override fun onStartListening() {
        super.onStartListening()
        updateTileState()
        stateJob?.cancel()
        stateJob = serviceScope.launch {
            TunnelState.isRunning.collect(::updateTileState)
        }
    }

    override fun onStopListening() {
        stateJob?.cancel()
        stateJob = null
        super.onStopListening()
    }

    override fun onClick() {
        super.onClick()
        if (TunnelState.isRunning.value) {
            stopVpnService(this)
            return
        }

        serviceScope.launch {
            try {
                val settings = SettingsStore.load(applicationContext)
                if (settings.host.isBlank()) {
                    openApp(MainActivity.ACTION_OPEN_SETTINGS)
                } else if (VpnService.prepare(this@ProxyQuickSettingsTileService) != null) {
                    openApp(MainActivity.ACTION_START_VPN)
                } else {
                    startVpnService(this@ProxyQuickSettingsTileService)
                }
            } catch (exception: CancellationException) {
                throw exception
            } catch (exception: Exception) {
                Log.e("ProxyQuickSettingsTile", "Failed to start VPN from tile", exception)
                TunnelState.status.value = StatusState(
                    "Ошибка запуска VPN",
                    exception.localizedMessage ?: exception.javaClass.simpleName
                )
                openApp(MainActivity.ACTION_OPEN_SETTINGS)
            }
        }
    }

    override fun onDestroy() {
        stateJob?.cancel()
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun openApp(action: String) {
        val intent = Intent(this, MainActivity::class.java)
            .setAction(action)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        val pendingIntent = PendingIntent.getActivity(
            this,
            0,
            intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        startActivityAndCollapse(pendingIntent)
    }

    private fun updateTileState(isRunning: Boolean = TunnelState.isRunning.value) {
        val tile = qsTile ?: return
        tile.state = if (isRunning) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.label = "Shmel Proxy"
        tile.subtitle = if (isRunning) "VPN включён" else "VPN выключен"
        tile.updateTile()
    }

    companion object {
        fun requestUpdate(context: Context) {
            requestListeningState(
                context,
                ComponentName(context, ProxyQuickSettingsTileService::class.java)
            )
        }
    }
}
