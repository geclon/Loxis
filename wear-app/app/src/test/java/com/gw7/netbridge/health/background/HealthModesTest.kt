package com.gw7.netbridge.health.background

import com.gw7.netbridge.health.ipc.SensorValue
import org.junit.Assert.*
import org.junit.Test

class HealthModesTest {
    @Test fun modesRespectMasterAndNeverPlanTwoDaytimeStreams() {
        val defaults = HealthSettings()
        assertFalse(defaults.background)
        assertFalse(defaults.rawPpg || defaults.highAlert || defaults.lowAlert)
        assertTrue(defaults.sleepSpo2 && defaults.sleepSkinTemp)
        assertEquals(HeartRateMode.EVERY_10_MIN_STILL, defaults.heartRateMode)
        assertEquals(StressMode.MANUAL_ONLY, defaults.stressMode)
        assertTrue(defaults.copy(enabled=true).checkStill)
        val manual = defaults.copy(enabled=true,heartRateMode=HeartRateMode.MANUAL_ONLY)
        assertFalse(manual.background)
        val stress = manual.copy(stressMode=StressMode.CONTINUOUS)
        assertTrue(stress.checkStill)
        val shared = stress.copy(heartRateMode=HeartRateMode.CONTINUOUS)
        assertTrue(shared.continuous)
        assertFalse(shared.checkStill)
    }
    @Test fun samsungPresetIsOnlyAppliedAfterExplicitEnable() {
        val off = HealthSettings()
        assertFalse(off.enabled || off.overnight || off.passive)
        val preset = HealthSettings.samsungDefaults()
        assertTrue(preset.enabled && preset.passive && preset.overnight)
        assertNull(preset.scheduleStartHour); assertNull(preset.scheduleEndHour)
        assertTrue(preset.sleepSpo2 && preset.sleepSkinTemp)
        assertFalse(preset.highAlert || preset.lowAlert || preset.rawPpg)
        assertEquals(120, preset.highBpm); assertEquals(40, preset.lowBpm)
        assertEquals(HeartRateMode.EVERY_10_MIN_STILL, preset.heartRateMode)
        assertEquals(StressMode.MANUAL_ONLY, preset.stressMode)
    }

    @Test fun onlyWatchCanGrantV2AndLegacyPhoneSettingsPreserveExistingConsent() {
        assertFalse(HealthSettings().sleepV2 || HealthSettings.samsungDefaults().sleepV2)
        val local = HealthSettings(enabled = true, overnight = true)
        val proposal = HealthSettings(overnight = true, sleepV2 = true, rawPpg = true)
        val merged = proposal.withWatchConsent(local)
        assertFalse(merged.sleepV2 || merged.rawPpg)
        assertTrue(proposal.copy(sleepV2 = false).withWatchConsent(local.copy(sleepV2 = true)).sleepV2)
        assertFalse(proposal.copy(overnight = false).withWatchConsent(local.copy(sleepV2 = true)).sleepV2)
    }

    @Test fun batteryBoundary() {
        assertTrue(powerPaused(true,90))
        assertTrue(powerPaused(false,15))
        assertTrue(powerPaused(false,0))
        assertFalse(powerPaused(false,16))
        assertFalse(powerPaused(false,Int.MIN_VALUE))
    }
    @Test fun restRequiresEvidenceAndTenMinutesBeforeAlert() {
        val motion = WristMotion()
        assertFalse(motion.still())
        repeat(12) { motion.add(listOf(0f,0f,9.81f).map { SensorValue(floatValue=it) }) }
        assertTrue(motion.still())
        motion.add(listOf(9.81f,0f,0f).map { SensorValue(floatValue=it) })
        assertFalse(motion.still())
        val alerts = RestAlert(HealthSettings(enabled=true,heartRateMode=HeartRateMode.CONTINUOUS,highAlert=true))
        for (time in 0L until 600_000L step 2500) alerts.motion(time,true)
        assertFalse(alerts.check(599_999,130))
        alerts.motion(600_000,true)
        assertFalse(alerts.check(600_000,35))
        assertTrue(alerts.check(600_000,130))
        assertFalse(alerts.check(601_000,130))
        alerts.motion(602_500,false)
        assertFalse(alerts.check(603_000,130))
    }

    @Test fun wristMotionAllowsSeatedMicroMovementAndRejectsActiveMovement() {
        val seated = WristMotion()
        val samples = listOf(0.3f, -0.3f, 0.25f, -0.25f, 0.35f, -0.35f, 0.2f, -0.2f, 0.3f, -0.3f, 0.15f, -0.15f)
        samples.forEach { dx -> seated.add(listOf(dx, 0.1f, 9.81f).map { SensorValue(floatValue = it) }) }
        assertTrue(seated.still())
        val walking = WristMotion()
        repeat(12) { idx -> walking.add(listOf(if (idx % 2 == 0) 1.5f else -1.5f, 0f, 9.81f).map { SensorValue(floatValue = it) }) }
        assertFalse(walking.still())
    }
    @Test fun target30RequestsSeparateLegacyGrantsEvenOnApi36() {
        val body = "android.permission.BODY_SENSORS"
        val background = "android.permission.BODY_SENSORS_BACKGROUND"
        fun next(sdk: Int, target: Int, vararg granted: String) =
            com.gw7.netbridge.health.ipc.HealthPermissions.nextHeartGrant(sdk, target) { it in granted }
        for (sdk in 34..36) {
            assertEquals(body, next(sdk,30))
            assertEquals(background, next(sdk,30,body))
            assertNull(next(sdk,30,body,background))
            assertEquals(body, next(sdk,30,background))
        }
        assertNull(next(32,30,body))
        val granular = "android.permission.health.READ_HEART_RATE"
        assertEquals(granular, next(36,36,body,background))
        assertEquals("android.permission.health.READ_HEALTH_DATA_IN_BACKGROUND", next(36,36,granular))
    }

    @Test fun sleepAndDaytimePowerPoliciesAreIndependentAtEveryBatteryLevel() {
        for (battery in listOf(Int.MIN_VALUE, -1, 0, 1, 15, 16, 80, 100, 101, Int.MAX_VALUE)) {
            assertEquals(battery in 0..15, lowBattery(battery))
            assertEquals(battery !in 16..100, sleepPowerPaused(battery))
            assertEquals(battery in 0..15, powerPaused(false, battery))
            assertTrue(powerPaused(true, battery))
        }
    }

}
