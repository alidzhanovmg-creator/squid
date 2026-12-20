package ru.local.squidproxy

import java.net.IDN

enum class DnsMode(val label: String) {
    NONE("Без DoH"),
    GOOGLE("Google"),
    CLOUDFLARE("Cloudflare"),
    CUSTOM("Произвольный");

    companion object {
        fun fromStorage(value: String?): DnsMode =
            entries.firstOrNull { it.name == value } ?: NONE
    }
}

internal fun isValidDohHost(value: String): Boolean {
    val host = value.trim().removeSuffix(".")
    if (host.isEmpty() || host.contains('/') || host.contains(':') || host.any(Char::isWhitespace)) {
        return false
    }
    return try {
        val ascii = IDN.toASCII(host, IDN.USE_STD3_ASCII_RULES)
        ascii.length <= 253 && ascii.split('.').all { label ->
            label.isNotEmpty() && label.length <= 63
        }
    } catch (_: IllegalArgumentException) {
        false
    }
}
