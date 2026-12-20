package ru.local.squidproxy

import android.content.Context
import android.net.Uri
import android.util.Base64
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.security.GeneralSecurityException
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

data class ProxySettings(
    val protocol: String = "HTTP",
    val host: String = "",
    val port: Int = 3128,
    val username: String = "",
    val password: String = "",
    val noProxy: String = "localhost, 127.0.0.1, 10.0.0.0/8, 172.16.0.0/12, 192.168.0.0/16",
    val perAppRoutingEnabled: Boolean = false,
    val tunneledApps: Set<String> = emptySet(),
    val dnsMode: DnsMode = DnsMode.NONE,
    val customDnsHost: String = "",
    val customDnsPort: Int = 443
)

data class ProxyProfile(
    val name: String,
    val settings: ProxySettings
)

data class SavedSettings(
    val proxy: ProxySettings,
    val profiles: List<ProxyProfile>,
    val activeProfileName: String? = null
)

internal fun SavedSettings.resolveActiveProfileName(): String? {
    val explicitlyActive = activeProfileName?.let { activeName ->
        profiles.firstOrNull { it.name.equals(activeName, ignoreCase = true) }?.name
    }
    return explicitlyActive
        ?: profiles.singleOrNull { it.settings == proxy }?.name
}

class SavedSettingsCorruptException(cause: Throwable) : IOException(
    "Не удалось прочитать или расшифровать сохранённые настройки. Данные не удалены.",
    cause
)

private val Context.settingsDataStore by preferencesDataStore("squid_settings")
private val ENCRYPTED_SETTINGS = stringPreferencesKey("encrypted_settings")

object SettingsStore {
    private const val KEY_ALIAS = "squid_proxy_aes_key"

    suspend fun load(context: Context): ProxySettings = loadAll(context).proxy

    suspend fun loadAll(context: Context): SavedSettings {
        val encoded = context.settingsDataStore.data.first()[ENCRYPTED_SETTINGS]
        if (encoded.isNullOrEmpty()) return SavedSettings(ProxySettings(), emptyList())
        return try {
            val bytes = Base64.decode(encoded, Base64.NO_WRAP)
            if (bytes.size <= 12) throw GeneralSecurityException("Invalid encrypted settings")
            val iv = bytes.copyOfRange(0, 12)
            val ciphertext = bytes.copyOfRange(12, bytes.size)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, getKey(), GCMParameterSpec(128, iv))
            val json = JSONObject(String(cipher.doFinal(ciphertext), Charsets.UTF_8))
            SavedSettings(
                proxy = readSettings(json),
                profiles = readProfiles(json.optJSONArray("profiles")),
                activeProfileName = json.optString("activeProfileName").trim()
                    .takeIf(String::isNotEmpty)
            )
        } catch (exception: Exception) {
            throw SavedSettingsCorruptException(exception)
        }
    }

    suspend fun save(
        context: Context,
        settings: ProxySettings,
        profiles: List<ProxyProfile>? = null,
        activeProfileName: String? = null
    ) = withContext(Dispatchers.IO) {
        val savedProfiles = profiles ?: loadAll(context).profiles
        val json = writeSettings(settings)
            .put("profiles", writeProfiles(savedProfiles))
            .put("activeProfileName", activeProfileName)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, getKey())
        val iv = cipher.iv ?: throw GeneralSecurityException("Android Keystore did not provide an IV")
        val ciphertext = cipher.doFinal(json.toString().toByteArray(Charsets.UTF_8))
        val encoded = Base64.encodeToString(iv + ciphertext, Base64.NO_WRAP)
        context.settingsDataStore.edit { preferences ->
            preferences[ENCRYPTED_SETTINGS] = encoded
        }
    }

    suspend fun saveProfile(
        context: Context,
        name: String,
        settings: ProxySettings
    ): List<ProxyProfile> {
        val normalizedName = name.trim()
        require(normalizedName.isNotEmpty()) { "Введите название профиля" }
        val saved = loadAll(context)
        val updatedProfiles = saved.profiles
            .filterNot { it.name.equals(normalizedName, ignoreCase = true) } +
            ProxyProfile(normalizedName, settings)
        save(context, saved.proxy, updatedProfiles, saved.activeProfileName)
        return updatedProfiles
    }

    suspend fun deleteProfile(context: Context, name: String): List<ProxyProfile> {
        val saved = loadAll(context)
        val updatedProfiles = saved.profiles.filterNot { it.name == name }
        val activeProfileName = saved.activeProfileName?.takeUnless { it == name }
        save(context, saved.proxy, updatedProfiles, activeProfileName)
        return updatedProfiles
    }

    private fun readSettings(json: JSONObject): ProxySettings =
        ProxySettings(
                protocol = json.optString("protocol")
                    .takeIf { it == "HTTP" || it == "HTTPS" || it == "SOCKS5" }
                    ?: "HTTP",
                host = json.optString("host").trim(),
                port = json.optInt("port", 3128).coerceIn(1, 65535),
                username = json.optString("username"),
                password = json.optString("password"),
                noProxy = json.optString(
                    "noProxy",
                    "localhost, 127.0.0.1, 10.0.0.0/8, 172.16.0.0/12, 192.168.0.0/16"
                ),
                perAppRoutingEnabled = json.optBoolean("perAppRoutingEnabled", false),
                tunneledApps = json.optJSONArray("tunneledApps")
                    ?.let { apps ->
                        buildSet {
                            for (index in 0 until apps.length()) {
                                apps.optString(index)
                                    .takeIf { it.isNotBlank() }
                                    ?.let(::add)
                            }
                        }
                    }
                    ?: emptySet(),
            dnsMode = DnsMode.fromStorage(json.optString("dnsMode", DnsMode.NONE.name)),
            customDnsHost = json.optString("customDnsHost").trim(),
            customDnsPort = json.optInt("customDnsPort", 443).coerceIn(1, 65535)
        )

    private fun readProfiles(array: JSONArray?): List<ProxyProfile> =
        buildList {
            if (array == null) return@buildList
            for (index in 0 until array.length()) {
                val profile = array.optJSONObject(index) ?: continue
                val name = profile.optString("name").trim()
                val settings = profile.optJSONObject("settings") ?: continue
                if (name.isNotEmpty()) {
                    add(ProxyProfile(name, readSettings(settings)))
                }
            }
        }

    private fun writeProfiles(profiles: List<ProxyProfile>): JSONArray =
        JSONArray().apply {
            profiles.forEach { profile ->
                put(
                    JSONObject()
                        .put("name", profile.name)
                        .put("settings", writeSettings(profile.settings))
                )
            }
        }

    private fun writeSettings(settings: ProxySettings): JSONObject =
        JSONObject()
            .put("protocol", settings.protocol)
            .put("host", settings.host)
            .put("port", settings.port)
            .put("username", settings.username)
            .put("password", settings.password)
            .put("noProxy", settings.noProxy)
            .put("perAppRoutingEnabled", settings.perAppRoutingEnabled)
            .put("tunneledApps", JSONArray(settings.tunneledApps.sorted()))
            .put("dnsMode", settings.dnsMode.name)
            .put("customDnsHost", settings.customDnsHost)
            .put("customDnsPort", settings.customDnsPort)

    object ProxyConfigFile {
        private const val FORMAT_VERSION = 1
        private const val MAX_FILE_SIZE_BYTES = 1_048_576

        suspend fun export(context: Context, uri: Uri, settings: ProxySettings) =
            withContext(Dispatchers.IO) {
                val json = JSONObject()
                    .put("formatVersion", FORMAT_VERSION)
                    .put("protocol", settings.protocol)
                    .put("host", settings.host)
                    .put("port", settings.port)
                    .put("username", settings.username)
                    .put("noProxy", settings.noProxy)
                    .put("perAppRoutingEnabled", settings.perAppRoutingEnabled)
                    .put("tunneledApps", JSONArray(settings.tunneledApps.sorted()))
                    .put("dnsMode", settings.dnsMode.name)
                    .put("customDnsHost", settings.customDnsHost)
                    .put("customDnsPort", settings.customDnsPort)
                val output = context.contentResolver.openOutputStream(uri, "wt")
                    ?: throw IOException("Не удалось открыть файл для записи")
                output.use {
                    it.write(json.toString(2).toByteArray(Charsets.UTF_8))
                }
            }

        suspend fun import(context: Context, uri: Uri): ProxySettings = withContext(Dispatchers.IO) {
            val input = context.contentResolver.openInputStream(uri)
                ?: throw IOException("Не удалось открыть файл для чтения")
            val bytes = input.use { stream ->
                val output = ByteArrayOutputStream()
                val buffer = ByteArray(8 * 1024)
                while (true) {
                    val count = stream.read(buffer)
                    if (count < 0) break
                    if (output.size() + count > MAX_FILE_SIZE_BYTES) {
                        throw IOException("Файл конфигурации слишком большой")
                    }
                    output.write(buffer, 0, count)
                }
                output.toByteArray()
            }
            decode(bytes)
        }

        private fun decode(bytes: ByteArray): ProxySettings {
            val json = JSONObject(String(bytes, Charsets.UTF_8))
            require(json.optInt("formatVersion", -1) == FORMAT_VERSION) {
                "Неподдерживаемый формат файла конфигурации"
            }
            val protocol = json.getString("protocol")
            require(protocol == "HTTP" || protocol == "HTTPS" || protocol == "SOCKS5") {
                "Неизвестный протокол прокси"
            }
            val port = json.getInt("port")
            require(port in 1..65535) {
                "Порт должен быть от 1 до 65535"
            }
            val dnsModeValue = json.optString("dnsMode", DnsMode.NONE.name)
            val dnsMode = if (dnsModeValue == "PROFILE_PROXY") DnsMode.NONE else
                DnsMode.entries.firstOrNull { it.name == dnsModeValue }
                ?: throw IllegalArgumentException("Неизвестный режим DNS")
            val customDnsHost = json.optString("customDnsHost").trim()
            val customDnsPort = json.optInt("customDnsPort", 443)
            if (dnsMode == DnsMode.CUSTOM) {
                require(isValidDohHost(customDnsHost)) {
                    "Укажите корректный адрес DoH-сервера"
                }
                require(customDnsPort in 1..65535) {
                    "Порт DoH-сервера должен быть от 1 до 65535"
                }
            }
            val apps = json.optJSONArray("tunneledApps")?.let { array ->
                buildSet {
                    for (index in 0 until array.length()) {
                        add(array.getString(index))
                    }
                }
            } ?: emptySet()
            return ProxySettings(
                protocol = protocol,
                host = json.getString("host").trim(),
                port = port,
                username = json.getString("username"),
                password = "",
                noProxy = json.optString("noProxy", ProxySettings().noProxy),
                perAppRoutingEnabled = json.optBoolean("perAppRoutingEnabled", false),
                tunneledApps = apps,
                dnsMode = dnsMode,
                customDnsHost = customDnsHost,
                customDnsPort = customDnsPort.coerceIn(1, 65535)
            )
        }
    }

    suspend fun reset(context: Context) = withContext(Dispatchers.IO) {
        context.settingsDataStore.edit { it.remove(ENCRYPTED_SETTINGS) }
        KeyStore.getInstance("AndroidKeyStore").apply {
            load(null)
            if (containsAlias(KEY_ALIAS)) deleteEntry(KEY_ALIAS)
        }
    }

    private fun getKey(): SecretKey {
        val androidKeyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val existing = androidKeyStore.getKey(KEY_ALIAS, null) as? SecretKey
        if (existing != null) return existing
        val keyGenerator = KeyGenerator.getInstance("AES", "AndroidKeyStore")
        keyGenerator.init(
            android.security.keystore.KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                android.security.keystore.KeyProperties.PURPOSE_ENCRYPT or android.security.keystore.KeyProperties.PURPOSE_DECRYPT
            ).setBlockModes(android.security.keystore.KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(android.security.keystore.KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        return keyGenerator.generateKey()
    }
}
