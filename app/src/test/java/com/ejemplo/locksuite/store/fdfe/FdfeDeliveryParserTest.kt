package com.ejemplo.locksuite.store.fdfe

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FdfeDeliveryParserTest {

    private fun writeVarintField(w: ProtoWire.Writer, fn: Int, v: Long) {
        w.writeTag(fn, ProtoWire.WIRE_VARINT)
        w.writeVarint(v)
    }

    private fun buildItem(
        pkg: String,
        title: String,
        vc: Long,
        vn: String,
        size: Long,
        micros: Long = 0L,
        offerType: Int = 1
    ): ByteArray {
        val appDetails = ProtoWire.Writer().apply {
            writeVarintField(this, 3, vc)
            writeString(4, vn)
            writeString(5, title)
            writeVarintField(this, 9, size)
            writeString(14, pkg)
        }.toByteArray()
        val docDetails = ProtoWire.Writer().apply {
            writeBytes(1, appDetails)
        }.toByteArray()
        val offer = ProtoWire.Writer().apply {
            writeVarintField(this, 1, micros)
            writeVarintField(this, 8, offerType.toLong())
        }.toByteArray()
        return ProtoWire.Writer().apply {
            writeString(1, pkg)
            writeString(5, title)
            writeBytes(8, offer)
            writeBytes(13, docDetails)
        }.toByteArray()
    }

    @Test
    fun parseDetailsResponse_freeAndPaidApps() {
        val freeItem = buildItem("com.waze", "Waze", 1022555L, "5.0.1", 85_000_000L, micros = 0L, offerType = 1)
        val wrapperFree = ProtoWire.Writer().apply {
            writeBytes(1, ProtoWire.Writer().apply {
                writeBytes(2, ProtoWire.Writer().apply {
                    writeBytes(4, freeItem)
                }.toByteArray())
            }.toByteArray())
        }.toByteArray()

        val (det, err) = FdfeDeliveryParser.parseDetailsResponse(wrapperFree)
        assertNull(err)
        assertNotNull(det)
        assertEquals("com.waze", det!!.packageName)
        assertEquals(1022555L, det.versionCode)
        assertEquals("5.0.1", det.versionName)
        assertEquals(85_000_000L, det.downloadSizeBytes)
        assertTrue(det.isFree)

        val paidItem = buildItem("com.paid.app", "Paid", 10L, "1.0", 1_000_000L, micros = 4_990_000L, offerType = 1)
        val wrapperPaid = ProtoWire.Writer().apply {
            writeBytes(1, ProtoWire.Writer().apply {
                writeBytes(2, ProtoWire.Writer().apply {
                    writeBytes(4, paidItem)
                }.toByteArray())
            }.toByteArray())
        }.toByteArray()
        val (paidDet, _) = FdfeDeliveryParser.parseDetailsResponse(wrapperPaid)
        assertFalse(paidDet!!.isFree)
    }

    @Test
    fun parseBulkDetailsResponse_decodesMultipleApps() {
        val e1 = ProtoWire.Writer().apply { writeBytes(1, buildItem("com.waze", "Waze", 10L, "1.0", 500L)) }.toByteArray()
        val e2 = ProtoWire.Writer().apply { writeBytes(1, buildItem("com.whatsapp", "WhatsApp", 20L, "2.0", 900L)) }.toByteArray()
        val bulkResp = ProtoWire.Writer().apply {
            writeBytes(1, e1)
            writeBytes(1, e2)
        }.toByteArray()
        val wrapper = ProtoWire.Writer().apply {
            writeBytes(1, ProtoWire.Writer().apply {
                writeBytes(19, bulkResp)
            }.toByteArray())
        }.toByteArray()

        val (map, err) = FdfeDeliveryParser.parseBulkDetailsResponse(wrapper)
        assertNull(err)
        assertEquals(2, map.size)
        assertEquals(10L, map["com.waze"]!!.versionCode)
        assertEquals(20L, map["com.whatsapp"]!!.versionCode)
    }

    @Test
    fun parseDeliveryResponse_extractsSplitsCookiesAndSha256() {
        val sha256Hex = "a".repeat(64)
        val split = ProtoWire.Writer().apply {
            writeString(1, "config.arm64_v8a")
            writeVarintField(this, 2, 12_345L)
            writeString(5, "https://redirector.gvt1.com/s1.apk")
            writeString(9, sha256Hex)
        }.toByteArray()
        val cookie = ProtoWire.Writer().apply {
            writeString(1, "MarketDA")
            writeString(2, "secret123")
        }.toByteArray()
        val appDelivery = ProtoWire.Writer().apply {
            writeVarintField(this, 1, 99_999L)
            writeString(3, "https://redirector.gvt1.com/base.apk")
            writeBytes(5, cookie)
            writeBytes(15, split)
            writeString(19, sha256Hex)
        }.toByteArray()
        val wrapper = ProtoWire.Writer().apply {
            writeBytes(1, ProtoWire.Writer().apply {
                writeBytes(21, ProtoWire.Writer().apply {
                    writeVarintField(this, 1, 1L)
                    writeBytes(2, appDelivery)
                }.toByteArray())
            }.toByteArray())
        }.toByteArray()

        val del = FdfeDeliveryParser.parseDeliveryResponse(wrapper)
        assertNull(del.serverError)
        assertEquals("https://redirector.gvt1.com/base.apk", del.basePart!!.effectiveUrl())
        assertEquals(sha256Hex, del.basePart!!.sha256Hex)
        assertEquals(1, del.splits.size)
        assertEquals("config.arm64_v8a.apk", del.splits[0].name)
        assertEquals("MarketDA=secret123", del.cookieHeaderValue())
    }
}
