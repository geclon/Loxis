package com.gw7.netbridge.wifidrop

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WifiDropBleSignalTest {
    @Test
    fun parsesWakeWithIpv4AndAsciiToken() {
        assertEquals(
            WifiDropBleSignal.Wake("192.168.1.10", 8080, "token-._~+/="),
            parse("WFD:1|192.168.1.10|8080|token-._~+/=")
        )
        assertEquals(WifiDropBleSignal.Wake("0.1.254.255", 1, "!"), parse("WFD:1|0.1.254.255|1|!"))
        assertEquals(WifiDropBleSignal.Wake("1.2.3.4", 65535, "~"), parse("WFD:1|1.2.3.4|65535|~"))
    }

    @Test
    fun rejectsBadIpv4AndPorts() {
        listOf("", "1.2.3", "1.2.3.4.5", "1..3.4", "-1.2.3.4", "1.2.3.256", "1.2.3.x",
            " 1.2.3.4", "01.2.3.4", "１.2.3.4", "::1", "phone.local").forEach { host ->
            assertNull(host, parse("WFD:1|$host|8080|token"))
        }
        listOf("", "0", "-1", "65536", "99999999999", "+1", "01", " 1", "1.0", "１").forEach { port ->
            assertNull(port, parse("WFD:1|1.2.3.4|$port|token"))
        }
    }

    @Test
    fun rejectsMissingFieldsWrongCommandAndInvalidTokenBytes() {
        listOf("", "WFD:1", "WFD:1|1.2.3.4", "WFD:1|1.2.3.4|8080", "WFD:01|1.2.3.4|8080|token",
            "wfd:1|1.2.3.4|8080|token", "WFD:0|1.2.3.4|8080|token").forEach { assertNull(it, parse(it)) }
        listOf("", "a b", "a|b", "a|", "a\n", "a\r", "a\u0000", "a\u007f", "aé").forEach { token ->
            assertNull(parse("WFD:1|1.2.3.4|8080|$token"))
        }
        assertNull(WifiDropBleSignal.parseWake("WFD:1|1.2.3.4|8080|".encodeToByteArray() + 0xff.toByte()))
    }

    @Test
    fun matchesSleepExactlyAndEncodesWakeRequest() {
        assertTrue(WifiDropBleSignal.isSleep("WFD:0".encodeToByteArray()))
        listOf("WFD:0\n", "WFD:0|", "WFD:REQ", "WFD:1|1.2.3.4|8080|token").forEach {
            assertFalse(WifiDropBleSignal.isSleep(it.encodeToByteArray()))
        }
        assertNull(parse("WFD:0"))
        assertNull(parse("WFD:REQ"))
        assertArrayEquals("WFD:REQ".encodeToByteArray(), WifiDropBleSignal.encodeWakeRequest())
    }

    @Test
    fun tunnelWakeHasItsOwnCommandAndValidatesToken() {
        val payload = "WFD:BLE|token-._~+/=".encodeToByteArray()
        assertEquals(WifiDropBleSignal.BleWake("token-._~+/="), WifiDropBleSignal.parseBleWake(payload))
        assertTrue(WifiDropBleSignal.hasPrefix(payload))
        assertNull(WifiDropBleSignal.parseWake(payload))
        for (invalid in listOf("WFD:BLE|", "WFD:BLE|x|y", "WFD:BLE|a b", "WFD:BLE_REQ", "WFD:0")) {
            assertNull(invalid, WifiDropBleSignal.parseBleWake(invalid.encodeToByteArray()))
        }
        assertArrayEquals("WFD:BLE_REQ".encodeToByteArray(), WifiDropBleSignal.encodeBleWakeRequest())
    }

    @Test
    fun directWakeIsVersionedAndCanonical() {
        val grant = "11111111-1111-1111-1111-111111111111"
        val payload = "WFD:BLE2|129|token|$grant".encodeToByteArray()
        assertEquals(WifiDropBleSignal.DirectBleWake(129, "token", grant),
            WifiDropBleSignal.parseDirectBleWake(payload))
        assertNull(WifiDropBleSignal.parseBleWake(payload))
        for (invalid in listOf("WFD:BLE2|0|token|$grant", "WFD:BLE2|0129|token|$grant",
            "WFD:BLE2|65536|token|$grant", "WFD:BLE2|129|token|invalid", "WFD:BLE2|129|a b|$grant",
            "WFD:BLE2|129|token|$grant|x", "WFD:BLE|token")) {
            assertNull(invalid, WifiDropBleSignal.parseDirectBleWake(invalid.encodeToByteArray()))
        }
    }

    private fun parse(payload: String) = WifiDropBleSignal.parseWake(payload.encodeToByteArray())
}
