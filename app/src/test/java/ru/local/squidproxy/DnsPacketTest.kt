package ru.local.squidproxy

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DnsPacketTest {
    @Test
    fun servFailPreservesIdAndQuestionCountAndClearsAnswerSections() {
        val query = byteArrayOf(
            0x12, 0x34, 0x01, 0x00,
            0x00, 0x01, 0x00, 0x00,
            0x00, 0x00, 0x00, 0x00
        )

        val response = DnsPacket.servFail(query)

        assertNotNull(response)
        assertArrayEquals(byteArrayOf(0x12, 0x34), response!!.copyOfRange(0, 2))
        assertTrue(DnsPacket.isResponseFor(response, query))
        assertArrayEquals(byteArrayOf(0x00, 0x01), response.copyOfRange(4, 6))
        assertArrayEquals(byteArrayOf(0x00, 0x00), response.copyOfRange(6, 8))
        assertArrayEquals(byteArrayOf(0x00, 0x00), response.copyOfRange(8, 10))
        assertArrayEquals(byteArrayOf(0x00, 0x00), response.copyOfRange(10, 12))
    }

    @Test
    fun rejectsMalformedQueriesAndMismatchedResponses() {
        assertNull(DnsPacket.servFail(byteArrayOf(1, 2, 3)))

        val query = ByteArray(DnsPacket.HEADER_SIZE)
        val response = DnsPacket.servFail(query)!!
        assertFalse(DnsPacket.isResponseFor(response, query.copyOf().apply { this[0] = 1 }))
        assertTrue(DnsPacket.isQuery(query))
    }
}
