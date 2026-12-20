package ru.local.squidproxy

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

object NoProxyList {
    private const val SERVER_URL = "https://vpn.snuffl.ru/no_proxy"
    private const val MAX_RESPONSE_SIZE_BYTES = 1_048_576
    private const val TIMEOUT_MILLIS = 10_000

    suspend fun fetch(): List<String> = withContext(Dispatchers.IO) {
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
            entries
        } finally {
            connection.disconnect()
        }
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

    private fun splitEntries(content: String): List<String> =
        content.split(',', ' ', '\n', '\r', '\t')
            .map(String::trim)
            .filter(String::isNotEmpty)
}
