package ru.local.squidproxy

import android.content.Context
import android.content.Intent
import android.net.VpnService
import android.util.AtomicFile
import android.util.Log
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream

private const val INSTALLED_APPS_CACHE_FILE = "installed_apps_cache.json"

private fun proxyConfigFileName(host: String, username: String): String {
    val serverName = host.trim().replace(Regex("[\\\\/:*?\"<>|\\p{Cntrl}]"), "_").trim()
    val userName = username.trim().replace(Regex("[\\\\/:*?\"<>|\\p{Cntrl}]"), "_").trim()
    return "${serverName.ifEmpty { "proxy" }} - ${userName.ifEmpty { "user" }}.json"
}

internal data class SelectableApp(
    val packageName: String,
    val label: String
)

internal data class InstalledAppsSnapshot(
    val apps: List<SelectableApp> = emptyList(),
    val isLoaded: Boolean = false,
    val isRefreshing: Boolean = false,
    val error: String = ""
)

internal object InstalledAppsCache {
    val state = MutableStateFlow(InstalledAppsSnapshot())
    private val lock = Any()
    private var scanInProgress = false

    suspend fun preload(context: Context) {
        val shouldScan = synchronized(lock) {
            if (state.value.isLoaded || scanInProgress) {
                false
            } else {
                scanInProgress = true
                true
            }
        }
        if (!shouldScan) return

        try {
            val cachedApps = withContext(Dispatchers.IO) { readCache(context) }
            if (cachedApps != null) {
                state.value = InstalledAppsSnapshot(
                    apps = cachedApps,
                    isLoaded = true,
                    isRefreshing = true
                )
            }
            val apps = withContext(Dispatchers.IO) {
                val packageManager = context.packageManager
                val launcherIntent = Intent(Intent.ACTION_MAIN)
                    .addCategory(Intent.CATEGORY_LAUNCHER)
                packageManager.queryIntentActivities(launcherIntent, 0)
                    .mapNotNull { resolveInfo ->
                        val activityInfo = resolveInfo.activityInfo ?: return@mapNotNull null
                        val packageName = activityInfo.packageName
                        if (packageName == context.packageName) return@mapNotNull null
                        packageName to resolveInfo
                    }
                    .distinctBy { it.first }
                    .map { (packageName, resolveInfo) ->
                        SelectableApp(
                            packageName = packageName,
                            label = resolveInfo.loadLabel(packageManager).toString()
                        )
                    }
                    .sortedBy { it.label.lowercase() }
            }
            if (apps != cachedApps) {
                withContext(Dispatchers.IO) { writeCache(context, apps) }
            }
            state.value = InstalledAppsSnapshot(apps = apps, isLoaded = true)
        } catch (exception: CancellationException) {
            throw exception
        } catch (exception: Exception) {
            state.value = state.value.copy(
                isLoaded = true,
                isRefreshing = false,
                error = exception.localizedMessage ?: exception.javaClass.simpleName
            )
        } finally {
            synchronized(lock) {
                scanInProgress = false
            }
        }
    }

    private fun readCache(context: Context): List<SelectableApp>? {
        val cache = AtomicFile(File(context.cacheDir, INSTALLED_APPS_CACHE_FILE))
        if (!cache.baseFile.exists()) return null
        return try {
            val json = JSONArray(cache.openRead().bufferedReader().use { it.readText() })
            buildList {
                for (index in 0 until json.length()) {
                    val item = json.getJSONObject(index)
                    add(
                        SelectableApp(
                            packageName = item.getString("packageName"),
                            label = item.getString("label")
                        )
                    )
                }
            }
        } catch (_: Exception) {
            Log.w("InstalledAppsCache", "Discarding unreadable installed-app cache")
            null
        }
    }

    private fun writeCache(context: Context, apps: List<SelectableApp>) {
        val cache = AtomicFile(File(context.cacheDir, INSTALLED_APPS_CACHE_FILE))
        val json = JSONArray().apply {
            apps.forEach { app ->
                put(
                    JSONObject()
                        .put("packageName", app.packageName)
                        .put("label", app.label)
                )
            }
        }
        var output: FileOutputStream? = null
        try {
            output = cache.startWrite()
            output.write(json.toString().toByteArray(Charsets.UTF_8))
            cache.finishWrite(output)
        } catch (exception: Exception) {
            output?.let(cache::failWrite)
            throw exception
        }
    }
}

fun startVpnService(context: Context) {
    val intent = Intent(context, ProxyVpnService::class.java)
    context.startForegroundService(intent)
}

fun stopVpnService(context: Context) {
    val intent = Intent(context, ProxyVpnService::class.java)
        .setAction(ProxyVpnService.ACTION_STOP)
    context.startService(intent)
}

suspend fun stopVpnServiceAndWait(context: Context) = coroutineScope {
    val stopped = async(start = CoroutineStart.UNDISPATCHED) {
        TunnelState.stopCompleted.first()
    }
    stopVpnService(context)
    if (withTimeoutOrNull(15_000) { stopped.await() } == null) {
        throw IllegalStateException("VPN shutdown timed out")
    }
}

@Composable
fun MainScreen(onOpenSettings: () -> Unit, activity: MainActivity) {
    val state by TunnelState.status.collectAsStateWithLifecycle()
    val isRunning by TunnelState.isRunning.collectAsStateWithLifecycle()
    val context = activity
    val scope = rememberCoroutineScope()
    var exitError by remember { mutableStateOf("") }
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(20.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            StatusDot(state.status)
            Spacer(Modifier.width(8.dp))
            Text(state.status, style = MaterialTheme.typography.titleMedium)
            Spacer(Modifier.weight(1f))
            TextButton(onClick = onOpenSettings) { Text("Настройки") }
        }
        Spacer(Modifier.weight(1f))
        Column(
            modifier = Modifier.fillMaxWidth(),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            val isOff = !isRunning
            Button(
                onClick = {
                    if (isOff) {
                        scope.launch {
                            val settings = SettingsStore.load(activity)
                            if (settings.host.isBlank()) {
                                onOpenSettings()
                                return@launch
                            }
                            val prepareIntent = VpnService.prepare(activity)
                            if (prepareIntent != null) {
                                activity.requestVpnPermission(prepareIntent)
                            } else {
                                startVpnService(activity)
                            }
                        }
                    } else {
                        stopVpnService(context)
                    }
                },
                modifier = Modifier.widthIn(min = 220.dp)
            ) {
                Text(if (isOff) "Подключить" else "Отключить")
            }
            Spacer(Modifier.height(12.dp))
            OutlinedButton(
                onClick = {
                    scope.launch {
                        exitError = ""
                        try {
                            stopVpnServiceAndWait(activity)
                            activity.finishAndRemoveTask()
                        } catch (exception: CancellationException) {
                            throw exception
                        } catch (exception: Exception) {
                            Log.e("MainScreen", "Failed to stop VPN before exit", exception)
                            exitError = "Не удалось отключить VPN. Приложение осталось открытым."
                        }
                    }
                },
                modifier = Modifier.widthIn(min = 220.dp)
            ) {
                Text("Выйти из приложения")
            }
            if (exitError.isNotBlank()) {
                Spacer(Modifier.height(8.dp))
                Text(exitError, color = MaterialTheme.colorScheme.error)
            }
            if (state.reason.isNotBlank()) {
                Spacer(Modifier.height(8.dp))
                Text(
                    state.reason,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error
                )
            }
        }
        Spacer(Modifier.weight(1f))
        Text(
            text = "Версия ${BuildConfig.VERSION_NAME}",
            modifier = Modifier.fillMaxWidth(),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            style = MaterialTheme.typography.labelSmall,
            textAlign = TextAlign.Center
        )
    }
}

@Composable
private fun StatusDot(status: String) {
    val color = when (status) {
        "Подключено" -> Color(0xFF2E7D32)
        "Проверка..." -> Color(0xFFF9A825)
        "Ошибка авторизации (407)", "Нет связи с прокси",
        "Ошибка настроек приложений", "Ошибка запуска VPN" -> Color(0xFFC62828)
        else -> if (status.startsWith("Ошибка прокси")) Color(0xFFC62828) else Color(0xFF757575)
    }
    Spacer(
        Modifier
            .size(10.dp)
            .background(color, shape = MaterialTheme.shapes.extraLarge)
    )
}

@Composable
fun SettingsScreen(onSaved: () -> Unit, onBack: () -> Unit) {
    val scope = rememberCoroutineScope()
    val context = androidx.compose.ui.platform.LocalContext.current
    val installedApps by InstalledAppsCache.state.collectAsStateWithLifecycle()
    BackHandler(onBack = onBack)
    var loaded by remember { mutableStateOf(false) }
    var protocol by remember { mutableStateOf("HTTP") }
    var host by remember { mutableStateOf("") }
    var port by remember { mutableStateOf("3128") }
    var username by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var noProxy by remember {
        mutableStateOf("localhost, 127.0.0.1, 10.0.0.0/8, 172.16.0.0/12, 192.168.0.0/16")
    }
    var loadServerNoProxy by remember { mutableStateOf(false) }
    var loadingServerNoProxy by remember { mutableStateOf(false) }
    var noProxyMessage by remember { mutableStateOf("") }
    var perAppRoutingEnabled by remember { mutableStateOf(false) }
    var tunneledApps by remember { mutableStateOf(emptySet<String>()) }
    var passwordVisible by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf("") }
    var fileMessage by remember { mutableStateOf("") }
    var pendingExport by remember { mutableStateOf<ProxySettings?>(null) }

    val exportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/json")
    ) { uri ->
        val settingsToExport = pendingExport
        pendingExport = null
        if (uri != null && settingsToExport != null) {
            scope.launch {
                try {
                    SettingsStore.ProxyConfigFile.export(context, uri, settingsToExport)
                    error = ""
                    fileMessage = "Конфигурация экспортирована без пароля."
                } catch (exception: CancellationException) {
                    throw exception
                } catch (exception: Exception) {
                    Log.e("SettingsScreen", "Failed to export proxy configuration", exception)
                    error = "Не удалось экспортировать конфигурацию: " +
                        (exception.localizedMessage ?: exception.javaClass.simpleName)
                    fileMessage = ""
                }
            }
        }
    }
    val importLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            scope.launch {
                try {
                    val imported = SettingsStore.ProxyConfigFile.import(context, uri)
                    protocol = imported.protocol
                    host = imported.host
                    port = imported.port.toString()
                    username = imported.username
                    password = ""
                    noProxy = imported.noProxy
                    perAppRoutingEnabled = imported.perAppRoutingEnabled
                    tunneledApps = imported.tunneledApps
                    error = ""
                    fileMessage = "Конфигурация загружена. При необходимости введите учётные данные Squid и нажмите «Сохранить»."
                } catch (exception: CancellationException) {
                    throw exception
                } catch (exception: Exception) {
                    Log.e("SettingsScreen", "Failed to import proxy configuration", exception)
                    error = "Не удалось импортировать конфигурацию: " +
                        (exception.localizedMessage ?: exception.javaClass.simpleName)
                    fileMessage = ""
                }
            }
        }
    }

    LaunchedEffect(Unit) {
        val settings = SettingsStore.load(context)
        protocol = settings.protocol
        host = settings.host
        port = settings.port.toString()
        username = settings.username
        password = settings.password
        noProxy = settings.noProxy
        perAppRoutingEnabled = settings.perAppRoutingEnabled
        tunneledApps = settings.tunneledApps
        loaded = true
    }

    fun saveSettings(portNumber: Int) {
        scope.launch {
            try {
                SettingsStore.save(
                    context,
                    ProxySettings(
                        protocol = protocol,
                        host = host.trim(),
                        port = portNumber,
                        username = username,
                        password = password,
                        noProxy = noProxy,
                        perAppRoutingEnabled = perAppRoutingEnabled,
                        tunneledApps = tunneledApps
                    )
                )
                val vpnRunning = TunnelState.isRunning.value
                if (vpnRunning) startVpnService(context)
                onSaved()
            } catch (exception: CancellationException) {
                throw exception
            } catch (exception: Exception) {
                Log.e("SettingsScreen", "Failed to save proxy settings", exception)
                val detail = exception.localizedMessage ?: exception.javaClass.simpleName
                error = "Не удалось сохранить настройки: $detail"
            }
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .windowInsetsPadding(WindowInsets.safeDrawing)
            .imePadding()
            .verticalScroll(rememberScrollState())
            .padding(20.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text("Настройки", style = MaterialTheme.typography.headlineSmall)
            Spacer(Modifier.weight(1f))
            TextButton(onClick = onBack) {
                Text("Назад")
            }
        }
        Spacer(Modifier.height(16.dp))
        Text("Протокол")
        Spacer(Modifier.height(4.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterChip(
                selected = protocol == "HTTP",
                onClick = { protocol = "HTTP" },
                label = { Text("HTTP") }
            )
            FilterChip(
                selected = protocol == "HTTPS",
                onClick = { protocol = "HTTPS" },
                label = { Text("HTTPS") }
            )
        }
        Spacer(Modifier.height(8.dp))
        OutlinedTextField(
            value = host,
            onValueChange = { host = it },
            label = { Text("Сервер") },
            modifier = Modifier.fillMaxWidth(),
            singleLine = true
        )
        Spacer(Modifier.height(8.dp))
        OutlinedTextField(
            value = port,
            onValueChange = { port = it.filter(Char::isDigit).take(5) },
            label = { Text("Порт") },
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            modifier = Modifier.fillMaxWidth(),
            singleLine = true
        )
        Spacer(Modifier.height(8.dp))
        OutlinedTextField(
            value = username,
            onValueChange = { username = it },
            label = { Text("Имя пользователя") },
            modifier = Modifier.fillMaxWidth(),
            singleLine = true
        )
        Spacer(Modifier.height(8.dp))
        OutlinedTextField(
            value = password,
            onValueChange = { password = it },
            label = { Text("Пароль") },
            visualTransformation = if (passwordVisible) VisualTransformation.None else PasswordVisualTransformation(),
            trailingIcon = {
                TextButton(onClick = { passwordVisible = !passwordVisible }) {
                    Text(if (passwordVisible) "Скрыть" else "Показать")
                }
            },
            modifier = Modifier.fillMaxWidth(),
            singleLine = true
        )
        Spacer(Modifier.height(8.dp))
        OutlinedTextField(
            value = noProxy,
            onValueChange = { noProxy = it },
            label = { Text("NO_PROXY") },
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 100.dp),
            minLines = 3
        )
        Row(verticalAlignment = Alignment.CenterVertically) {
            Checkbox(
                checked = loadServerNoProxy,
                onCheckedChange = { checked ->
                    loadServerNoProxy = checked
                    noProxyMessage = ""
                    error = ""
                    if (checked) {
                        loadingServerNoProxy = true
                        scope.launch {
                            try {
                                noProxy = NoProxyList.merge(noProxy, NoProxyList.fetch())
                                noProxyMessage = "Список исключений с сервера добавлен."
                            } catch (exception: CancellationException) {
                                throw exception
                            } catch (exception: Exception) {
                                Log.e("SettingsScreen", "Failed to load server no-proxy list", exception)
                                loadServerNoProxy = false
                                error = "Не удалось загрузить исключения с сервера: " +
                                    (exception.localizedMessage ?: exception.javaClass.simpleName)
                            } finally {
                                loadingServerNoProxy = false
                            }
                        }
                    }
                },
                enabled = loaded && !loadingServerNoProxy
            )
            Text(
                if (loadingServerNoProxy) "Загружаем исключения с сервера…" else "Подгрузить исключения с сервера",
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        if (noProxyMessage.isNotBlank()) {
            Text(noProxyMessage, style = MaterialTheme.typography.bodySmall)
        }
        Spacer(Modifier.height(16.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text("Раздельная маршрутизация по приложениям")
                Text(
                    if (perAppRoutingEnabled) {
                        "Через VPN идут только выбранные приложения"
                    } else {
                        "Через VPN идут все приложения"
                    },
                    style = MaterialTheme.typography.bodySmall
                )
            }
            Switch(
                checked = perAppRoutingEnabled,
                onCheckedChange = {
                    perAppRoutingEnabled = it
                    error = ""
                },
                enabled = loaded
            )
        }
        Text(
            "После сохранения активный VPN переподключится автоматически",
            style = MaterialTheme.typography.bodySmall
        )
        if (perAppRoutingEnabled) {
            Spacer(Modifier.height(8.dp))
            Text("Туннелировать приложения")
            when {
                !installedApps.isLoaded -> Text(
                    "Загружаем список приложений…",
                    style = MaterialTheme.typography.bodySmall
                )
                installedApps.apps.isEmpty() -> Text(
                    installedApps.error.ifBlank {
                        "Не удалось найти приложения с ярлыками запуска"
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = if (installedApps.error.isNotBlank()) {
                        MaterialTheme.colorScheme.error
                    } else {
                        MaterialTheme.colorScheme.onSurface
                    }
                )
                else -> {
                    val availableApps = installedApps.apps
                    if (installedApps.error.isNotBlank()) {
                        Text(
                            "Не удалось обновить список: ${installedApps.error}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error
                        )
                    }
                    if (installedApps.isRefreshing) {
                        Text(
                            "Обновляем список в фоне…",
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                    val allAppsSelected = availableApps.all { it.packageName in tunneledApps }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Checkbox(
                            checked = allAppsSelected,
                            onCheckedChange = { checked ->
                                tunneledApps = if (checked) {
                                    availableApps.mapTo(mutableSetOf()) { it.packageName }
                                } else {
                                    emptySet()
                                }
                                error = ""
                            }
                        )
                        Text("Выбрать все")
                    }
                    LazyColumn(
                        modifier = Modifier.heightIn(max = 360.dp)
                    ) {
                        items(availableApps, key = SelectableApp::packageName) { app ->
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(vertical = 4.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Checkbox(
                                    checked = app.packageName in tunneledApps,
                                    onCheckedChange = { checked ->
                                        tunneledApps = if (checked) {
                                            tunneledApps + app.packageName
                                        } else {
                                            tunneledApps - app.packageName
                                        }
                                        error = ""
                                    }
                                )
                                Column {
                                    Text(app.label)
                                    Text(
                                        app.packageName,
                                        style = MaterialTheme.typography.bodySmall
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
        Spacer(Modifier.height(16.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            OutlinedButton(
                onClick = {
                    val portNumber = port.toIntOrNull()
                    if (portNumber == null || portNumber !in 1..65535) {
                        error = "Порт должен быть от 1 до 65535"
                    } else {
                        pendingExport = ProxySettings(
                            protocol = protocol,
                            host = host.trim(),
                            port = portNumber,
                            username = username,
                            password = password,
                            noProxy = noProxy,
                            perAppRoutingEnabled = perAppRoutingEnabled,
                            tunneledApps = tunneledApps
                        )
                        error = ""
                        fileMessage = ""
                        exportLauncher.launch(proxyConfigFileName(host, username))
                    }
                },
                enabled = loaded,
                modifier = Modifier.weight(1f)
            ) {
                Text("Экспорт")
            }
            OutlinedButton(
                onClick = {
                    error = ""
                    fileMessage = ""
                    importLauncher.launch(arrayOf("application/json", "text/plain", "application/octet-stream"))
                },
                enabled = loaded,
                modifier = Modifier.weight(1f)
            ) {
                Text("Импорт")
            }
        }
        Text(
            "Файл конфигурации не содержит пароль Squid.",
            style = MaterialTheme.typography.bodySmall
        )
        if (fileMessage.isNotBlank()) {
            Spacer(Modifier.height(4.dp))
            Text(fileMessage, style = MaterialTheme.typography.bodySmall)
        }
        Spacer(Modifier.height(12.dp))
        if (error.isNotBlank()) {
            Text(error, color = MaterialTheme.colorScheme.error)
            Spacer(Modifier.height(4.dp))
        }
        Button(
            onClick = {
                val portNumber = port.toIntOrNull()
                error = when {
                    host.trim().isEmpty() -> "Введите сервер"
                    portNumber == null || portNumber !in 1..65535 -> "Порт должен быть от 1 до 65535"
                    username.isBlank() != password.isBlank() ->
                        "Заполните оба поля или оставьте логин и пароль пустыми"
                    perAppRoutingEnabled && tunneledApps.isEmpty() ->
                        "Выберите хотя бы одно приложение или выключите режим"
                    else -> ""
                }
                if (error.isEmpty()) {
                    saveSettings(portNumber!!)
                }
            },
            enabled = loaded,
            modifier = Modifier.fillMaxWidth()
        ) {
            Text("Сохранить")
        }
    }
}
