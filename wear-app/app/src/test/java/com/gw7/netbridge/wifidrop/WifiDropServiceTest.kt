package com.gw7.netbridge.wifidrop

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34])
class WifiDropServiceTest {
    @Test fun oppositeModeDoesNotFilterPhoneWakeBeforeServiceStart() {
        val app = RuntimeEnvironment.getApplication()
        WifiDropService.saveTransportMode(app, LDropTransportMode.BLUETOOTH_POWER_SAVING)
        WifiDropService.startFromBleWake(app, "192.168.1.2", 8080, "token")
        assertEquals(WifiDropService.ACTION_BLE_WAKE, shadowOf(app).nextStartedService.action)
        WifiDropService.saveTransportMode(app, LDropTransportMode.WIFI_FAST)
        WifiDropService.startFromBleTunnelWake(app, "token")
        assertEquals(WifiDropService.ACTION_BLE_TUNNEL_WAKE, shadowOf(app).nextStartedService.action)
    }

    @Test fun phoneWakeSwitchesAndPersistsBothWaysOnlyWhileIdle() {
        val app = RuntimeEnvironment.getApplication()
        val bluetooth = LDropTransportMode.BLUETOOTH_POWER_SAVING
        WifiDropService.saveTransportMode(app, bluetooth)
        for (requested in listOf(LDropTransportMode.WIFI_FAST, bluetooth)) {
            val previous = WifiDropService.transportMode(app)
            assertFalse(WifiDropService.acceptWake(app, requested, busy = true))
            assertEquals(previous, WifiDropService.transportMode(app))
            assertTrue(WifiDropService.acceptWake(app, requested, busy = false))
            assertEquals(requested, WifiDropService.transportMode(app))
        }
    }
}
