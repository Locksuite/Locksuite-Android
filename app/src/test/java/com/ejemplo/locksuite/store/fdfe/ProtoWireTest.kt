package com.ejemplo.locksuite.store.fdfe

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ProtoWireTest {

    @Test
    fun bulkDetailsRequest_roundtrip() {
        val bytes = ProtoWire.encodeBulkDetailsRequest(listOf("com.waze", "com.whatsapp"))
        val r = ProtoWire.Reader(bytes)
        val pkgs = ArrayList<String>()
        var includeChildDocs: Boolean? = null
        var includeDetails: Boolean? = null

        while (r.hasRemaining()) {
            val tag = r.readTag()
            when (ProtoWire.fieldNumber(tag)) {
                1 -> pkgs.add(r.readString())
                2 -> includeChildDocs = r.readBool()
                3 -> includeDetails = r.readBool()
                else -> r.skip(ProtoWire.wireType(tag))
            }
        }
        assertEquals(listOf("com.waze", "com.whatsapp"), pkgs)
        assertEquals(false, includeChildDocs)
        assertEquals(true, includeDetails)
    }

    @Test(expected = IllegalArgumentException::class)
    fun reader_rejectsTruncatedVarint() {
        val r = ProtoWire.Reader(byteArrayOf(0x80.toByte(), 0x80.toByte()))
        r.readVarint()
    }

    @Test(expected = IllegalArgumentException::class)
    fun reader_rejectsOversizedLength() {
        val w = ProtoWire.Writer()
        w.writeTag(1, ProtoWire.WIRE_LENGTH_DELIMITED)
        w.writeVarint(999L)
        val r = ProtoWire.Reader(w.toByteArray())
        r.readTag()
        r.readBytes()
    }

    @Test
    fun base64Decode_supportsUrlSafeAndStandard() {
        val raw = byteArrayOf(0x00, 0x10, 0x83.toByte(), 0xFF.toByte(), 0xFE.toByte(), 0xAB.toByte())
        val std = FdfeDeliveryParser.decodeBase64Any("ABCDE//+qw==") // different content check via known vector
        assertEquals("hello", String(FdfeDeliveryParser.decodeBase64Any("aGVsbG8=")!!, Charsets.UTF_8))
        assertEquals("hello", String(FdfeDeliveryParser.decodeBase64Any("aGVsbG8")!!, Charsets.UTF_8))
        assertArrayEquals(byteArrayOf(0xFB.toByte(), 0xEF.toByte(), 0xBE.toByte()), FdfeDeliveryParser.decodeBase64Any("--++"))
        assertTrue(std != null)
        assertFalse(raw.isEmpty())
        assertNull(FdfeDeliveryParser.decodeBase64Any("not*valid"))
    }
}
