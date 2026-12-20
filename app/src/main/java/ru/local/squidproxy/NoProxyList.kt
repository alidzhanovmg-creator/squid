package ru.local.squidproxy

import android.util.AtomicFile
import android.util.Log
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

data class CachedNoProxyList(
    val entries: List<String>,
    val updatedAt: Long
)

data class NoProxySyncResult(
    val entries: List<String>,
    val updatedAt: Long,
    val usedCache: Boolean,
    val serverError: String? = null,
    val cacheSaved: Boolean = true
)

object NoProxyList {
    private const val SERVER_URL = "https://vpn.snuffl.ru/no_proxy"
    private const val CACHE_FILE = "server_no_proxy_cache.json"
    private const val MAX_RESPONSE_SIZE_BYTES = 1_048_576
    private const val TIMEOUT_MILLIS = 10_000

    suspend fun cached(context: android.content.Context): CachedNoProxyList? =
        withContext(Dispatchers.IO) { readCache(context) }

    suspend fun sync(context: android.content.Context): NoProxySyncResult =
        withContext(Dispatchers.IO) {
            val entries = try {
                fetchFromServer()
            } catch (exception: CancellationException) {
                throw exception
            } catch (exception: Exception) {
                val cached = readCache(context) ?: throw exception
                return@withContext NoProxySyncResult(
                    entries = cached.entries,
                    updatedAt = cached.updatedAt,
                    usedCache = true,
                    serverError = exception.localizedMessage ?: exception.javaClass.simpleName
                )
            }

            val updatedAt = System.currentTimeMillis()
            val cacheSaved = try {
                writeCache(context, CachedNoProxyList(entries, updatedAt))
                true
            } catch (exception: Exception) {
                Log.e("NoProxyList", "Failed to save server exception cache", exception)
                false
            }
            NoProxySyncResult(entries, updatedAt, usedCache = false, cacheSaved = cacheSaved)
        }

    fun merge(local: String, remoteEntries: List<String>): String {
        val seen = local.split(',', ' ', '\n', '\r', '\t')
            .mapNotNull { it.trim().takeIf(String::isNotEmpty) }
            .mapTo(mutableSetOf()) { it.lowercase(Locale.ROOT) }
        val additions = remoteEntries
            .map(String::trim)
            .filter { it.isNotEmpty() && seen.add(it.lowercase(Locale.ROOT)) }

        if (additions.isEmpty()) return local
        val current = local.trimEnd()
        return if (current.isEmpty()) {
            additions.joinToString(", ")
        } else {
            "$current, ${additions.joinToString(", ")}"
        }
    }

    private fun fetchFromServer(): List<String> {
        val connection = URL(SERVER_URL).openConnection() as HttpURLConnection
        connection.connectTimeout = TIMEOUT_MILLIS
        connection.readTimeout = TIMEOUT_MILLIS
        connection.useCaches = false
        try {
            val responseCode = connection.responseCode
            if (responseCode !in 200..299) {
                throw IOException("Сервер вернул HTTP $responseCode")
            }
            val content = connection.inputStream.use { input ->
                val output = ByteArrayOutputStream()
                val buffer = ByteArray(8 * 1024)
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    if (output.size() + count > MAX_RESPONSE_SIZE_BYTES) {
                        throw IOException("Список исключений с сервера слишком большой")
                    }
                    output.write(buffer, 0, count)
                }
                output.toString(Charsets.UTF_8.name())
            }
            val entries = splitEntries(content)
            if (entries.isEmpty()) throw IOException("Сервер вернул пустой список исключений")
            return entries
        } finally {
            connection.disconnect()
        }
    }

    private fun readCache(context: android.content.Context): CachedNoProxyList? {
        val cache = AtomicFile(File(context.filesDir, CACHE_FILE))
        if (!cache.baseFile.exists()) return null
        return try {
            val json = JSONObject(cache.openRead().bufferedReader(Charsets.UTF_8).use { it.readText() })
            val entries = json.optJSONArray("entries")?.let(::parseEntries).orEmpty()
            val updatedAt = json.optLong("updatedAt", 0L)
            if (entries.isEmpty() || updatedAt <= 0L) null else CachedNoProxyList(entries, updatedAt)
        } catch (exception: Exception) {
            Log.w("NoProxyList", "Ignoring unreadable server exception cache", exception)
            null
        }
    }

    private fun writeCache(context: android.content.Context, cached: CachedNoProxyList) {
        val file = AtomicFile(File(context.filesDir, CACHE_FILE))
        val json = JSONObject()
            .put("updatedAt", cached.updatedAt)
            .put("entries", JSONArray(cached.entries))
        var output: FileOutputStream? = null
        try {
            output = file.startWrite()
            output.write(json.toString().toByteArray(Charsets.UTF_8))
            file.finishWrite(output)
        } catch (exception: Exception) {
            output?.let(file::failWrite)
            throw exception
        }
    }

    private fun parseEntries(array: JSONArray): List<String> =
        buildList {
            for (index in 0 until array.length()) {
                array.optString(index).trim().takeIf(String::isNotEmpty)?.let(::add)
            }
        }

    private fun splitEntries(content: String): List<String> =
        content.split(',', ' ', '\n', '\r', '\t')
            .map(String::trim)
            .filter(String::isNotEmpty)
}
