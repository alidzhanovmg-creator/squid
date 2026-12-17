package ru.local.squidproxy

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch

enum class Screen { Main, Settings }

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        lifecycleScope.launch {
            InstalledAppsCache.preload(applicationContext)
        }
        setContent {
            MaterialTheme {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = MaterialTheme.colorScheme.background
                ) {
                    AppScreen(this)
                }
            }
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == 1001 && resultCode == Activity.RESULT_OK) {
            startVpnService(this)
        }
    }
}

@Composable
fun AppScreen(activity: MainActivity) {
    var screen by remember { mutableStateOf(Screen.Main) }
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
