package com.boxlog.app.scanner

import com.boxlog.app.model.CommandType
import com.boxlog.app.model.ScanEvent
import com.boxlog.app.model.SessionConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 9.1 扫码过滤必测用例。
 */
class BarcodeFilterEngineTest {

    private val engine = BarcodeFilterEngine()

    private fun scan(raw: String, format: BarcodeFormatKind) = engine.classify(raw, format)

    @Test
    fun testWaybillWhitelist_validMajorCouriers() {
        val waybills = listOf(
            "SF1012345678901",
            "YT7312345678901",
            "JT5123456789012",
            "JDVA12345678901",
            "DPK123456789012",
            "EA123456789CN",
            "78123456789012"
        )
        for (code in waybills) {
            val event = scan(code, BarcodeFormatKind.CODE_128)
            assertTrue("$code 应被白名单放行，实际 $event", event is ScanEvent.Waybill)
            assertEquals(code, (event as ScanEvent.Waybill).code)
        }
    }

    @Test
    fun testBlacklist_blocksProductBarcodeAndSortCode() {
        val blocked = listOf(
            "6923450656181",           // 69 开头 13 位商品码
            "102-A03-18",              // 含横杠三段码
            "https://express.com/123", // 协议头
            "A012"                     // 过短
        )
        for (raw in blocked) {
            assertEquals("$raw 应被忽略", ScanEvent.Ignored, scan(raw, BarcodeFormatKind.CODE_128))
        }
    }

    @Test
    fun testBlacklist_blocksUnderscoreAndSpaceSeparators() {
        assertEquals(ScanEvent.Ignored, scan("SF1012 345678901", BarcodeFormatKind.CODE_128))
        assertEquals(ScanEvent.Ignored, scan("SF1012_345678901", BarcodeFormatKind.CODE_128))
    }

    @Test
    fun testQrChannel_onlyAcceptsBoxLogCommands() {
        val ignoredQr = listOf(
            "https://weixin.qq.com/r/xxx",
            "123456789012",
            "6987654321098",
            "BOXLOG:CMD:UNKNOWN"
        )
        for (raw in ignoredQr) {
            assertEquals("$raw 应被忽略", ScanEvent.Ignored, scan(raw, BarcodeFormatKind.QR_CODE))
        }

        val expectations = mapOf(
            "BOXLOG:CMD:STOP" to CommandType.STOP,
            "BOXLOG:CMD:FLAG:ABNORMAL" to CommandType.FLAG_ABNORMAL,
            "BOXLOG:CMD:FLAG:MISSING" to CommandType.FLAG_MISSING,
            "BOXLOG:CMD:FLAG:DAMAGED" to CommandType.FLAG_DAMAGED,
            "BOXLOG:CMD:FLAG:WRONG" to CommandType.FLAG_WRONG,
            "BOXLOG:CMD:APPEND" to CommandType.APPEND,
            "BOXLOG:CMD:CANCEL" to CommandType.CANCEL
        )
        for ((raw, expected) in expectations) {
            val event = scan(raw, BarcodeFormatKind.QR_CODE)
            assertEquals(raw, ScanEvent.Command(expected), event)
        }
    }

    @Test
    fun testQrChannel_acceptsCommandWithWhitespaceAndLowercase() {
        val event = scan("  boxlog:cmd:stop  ", BarcodeFormatKind.QR_CODE)
        assertEquals(ScanEvent.Command(CommandType.STOP), event)
    }

    @Test
    fun testLooseMode_allowsCustomAlphanumeric() {
        val strict = BarcodeFilterEngine()
        assertEquals(
            ScanEvent.Ignored,
            strict.classify("LP00123456789012", BarcodeFormatKind.CODE_128)
        )

        val loose = BarcodeFilterEngine {
            SessionConfig.DEFAULT.copy(looseWaybillMode = true)
        }
        assertTrue(
            loose.classify("LP00123456789012", BarcodeFormatKind.CODE_128) is ScanEvent.Waybill
        )
        // 宽松模式下 69 商品码依然拦截
        assertEquals(
            ScanEvent.Ignored,
            loose.classify("6923450656181", BarcodeFormatKind.CODE_128)
        )
    }

    @Test
    fun testUnknownFormat_isIgnored() {
        assertEquals(
            ScanEvent.Ignored,
            scan("SF1012345678901", BarcodeFormatKind.OTHER)
        )
    }
}
