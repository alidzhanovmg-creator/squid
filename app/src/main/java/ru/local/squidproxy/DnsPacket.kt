package ru.local.squidproxy

internal object DnsPacket {
    const val HEADER_SIZE = 12
    const val MAX_MESSAGE_SIZE = 65_535

    fun isQuery(message: ByteArray): Boolean =
        message.size in HEADER_SIZE..MAX_MESSAGE_SIZE &&
            (message[2].toInt() and 0x80) == 0

    fun isResponseFor(message: ByteArray, query: ByteArray): Boolean =
        message.size in HEADER_SIZE..MAX_MESSAGE_SIZE &&
            (message[2].toInt() and 0x80) != 0 &&
            message[0] == query[0] &&
            message[1] == query[1]

    fun servFail(query: ByteArray): ByteArray? {
        if (!isQuery(query)) return null
        val response = query.copyOf()
        val flags = ((response[2].toInt() and 0xff) shl 8) or
            (response[3].toInt() and 0xff)
        val responseFlags = (flags and 0x7910) or 0x8082
        response[2] = (responseFlags ushr 8).toByte()
        response[3] = responseFlags.toByte()
        response[6] = 0
        response[7] = 0
        response[8] = 0
        response[9] = 0
        response[10] = 0
        response[11] = 0
        return response
    }
}
