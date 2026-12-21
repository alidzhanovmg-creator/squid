package ru.local.squidproxy

import android.app.Activity
import android.content.Intent
import android.net.VpnService
import android.os.Bundle
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.compose.setContent
import androidx.core.view.WindowCompat
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

enum class Screen { Main, Settings }

class MainActivity : ComponentActivity() {
    private val screenState = mutableStateOf(Screen.Main)
    private val vpnPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            startVpnService(this)
        }
    }

    companion object {
        const val ACTION_OPEN_SETTINGS = "ru.local.squidproxy.ACTION_OPEN_SETTINGS"
        const val ACTION_START_VPN = "ru.local.squidproxy.ACTION_START_VPN"
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowCompat.getInsetsController(window, window.decorView).apply {
            isAppearanceLightStatusBars = true
            isAppearanceLightNavigationBars = true
        }
        lifecycleScope.launch {
            InstalledAppsCache.preload(applicationContext)
        }
        setContent {
            MaterialTheme {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = MaterialTheme.colorScheme.background
                ) {
                    AppScreen(this, screenState)
                }
            }
        }
        handleTileAction(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleTileAction(intent)
    }

    override fun onStart() {
        super.onStart()
        TunnelState.isAppVisible.value = true
    }

    override fun onStop() {
        TunnelState.isAppVisible.value = false
        super.onStop()
    }

    fun requestVpnPermission(intent: Intent) {
        vpnPermissionLauncher.launch(intent)
    }

    private fun handleTileAction(intent: Intent?) {
        when (intent?.action) {
            ACTION_OPEN_SETTINGS -> screenState.value = Screen.Settings
            ACTION_START_VPN -> lifecycleScope.launch {
                try {
                    val settings = SettingsStore.load(this@MainActivity)
                    if (settings.host.isBlank()) {
                        screenState.value = Screen.Settings
                        return@launch
                    }
                    val prepareIntent = VpnService.prepare(this@MainActivity)
                    if (prepareIntent != null) {
                        requestVpnPermission(prepareIntent)
                    } else {
                        startVpnService(this@MainActivity)
                    }
                } catch (exception: CancellationException) {
                    throw exception
                } catch (exception: Exception) {
                    Log.e("MainActivity", "Failed to start VPN from tile", exception)
                    TunnelState.status.value = StatusState(
                        "Ошибка запуска VPN",
                        exception.localizedMessage ?: exception.javaClass.simpleName
                    )
                }
            }
        }
    }
}

@Composable
fun AppScreen(activity: MainActivity, screenState: MutableState<Screen>) {
    var screen by screenState
    if (screen == Screen.Main) {
        MainScreen(
            onOpenSettings = { screen = Screen.Settings },
            activity = activity
        )
    } else {
        SettingsScreen(
            onSaved = { screen = Screen.Main },
            onBack = { screen = Screen.Main }
        )
    }
}
