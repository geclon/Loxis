package com.gw7.netbridge.health.background

import android.Manifest
import android.content.Context
import android.os.SystemClock
import android.provider.Settings
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock
import java.time.Instant
import java.time.ZoneId
import java.util.concurrent.TimeUnit
import java.util.TimeZone

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[34])
class StepCalibrationReadTest {
    private lateinit var app: Context
    private lateinit var store: HealthRecordStore
    private lateinit var originalZone: TimeZone
    private val boot = 9
    @Before fun setup() {
        originalZone=TimeZone.getDefault()
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"))
        app=RuntimeEnvironment.getApplication()
        store=HealthRecordStore(app)
        Shadows.shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(Manifest.permission.ACTIVITY_RECOGNITION)
        Settings.Global.putInt(app.contentResolver,Settings.Global.BOOT_COUNT,boot)
        ShadowSystemClock.advanceBy(30L,TimeUnit.SECONDS)
        runBlocking {
            store.configure(HealthSettings(),System.currentTimeMillis()-10_000L)
            store.configure(HealthSettings(enabled=true,passive=true),System.currentTimeMillis()-10_000L)
        }
    }
    @After fun close() {
        HealthRecordStore.closeForTest(app)
        TimeZone.setDefault(originalZone)
    }
    private fun daily(at: Long, elapsed: Long, count: Int, bootId: Int = boot): PassivePoint {
        val zone=ZoneId.systemDefault()
        return PassivePoint("daily/$bootId/$at/$count","steps",at-60_000,at,count.toDouble(),true,
            Instant.ofEpochMilli(at).atZone(zone).toLocalDate().toString(),bootSeq=bootId,
            captureZone=zone.id,elapsedEndMs=elapsed)
    }

    @Test fun replayDoesNotRequestAnotherRegistrationAndAnchorIsNotNewWakeEvidence() = runBlocking {
        val now=System.currentTimeMillis()
        val elapsed=SystemClock.elapsedRealtime()
        val p=daily(now-100L,elapsed-100L,100)
        assertTrue(store.ingestPassive(listOf(p),now).needsStepCalibration)
        assertFalse(store.ingestPassive(listOf(p),now).needsStepCalibration)
        val identity=store.stepSnapshotIdentity()!!
        val starting=store.observedStepEvidence()!!
        val dailyEvidence = starting.observations.single { it.scale == StepWakeScale.WHS_DAILY }
        assertEquals(100,dailyEvidence.count)
        assertTrue(store.acceptHardwareStepSnapshot(HardwareSteps(now,boot,1000),now,identity,elapsed))
        // The hardware anchor provides only its native boot-relative scale, never a
        // "fresh daily total" calculated from a stale provider baseline.
        val anchored = store.observedStepEvidence()!!
        assertEquals(dailyEvidence,anchored.observations.single { it.scale == StepWakeScale.WHS_DAILY })
        assertEquals(1000,anchored.observations.single { it.scale == StepWakeScale.HARDWARE }.count)
        ShadowSystemClock.advanceBy(1L,TimeUnit.SECONDS)
        val nextNow=now+1_000L
        val nextElapsed=SystemClock.elapsedRealtime()
        assertFalse(store.ingestPassive(listOf(daily(nextNow-100L,nextElapsed-100L,100)),nextNow).needsStepCalibration)
        assertTrue(store.acceptHardwareStepSnapshot(HardwareSteps(nextNow,boot,1015),nextNow,identity,nextElapsed))
        val hardware=store.observedStepEvidence()!!.observations.single { it.scale == StepWakeScale.HARDWARE }
        assertEquals(1015,hardware.count)
        assertEquals(nextElapsed,hardware.observedElapsedMs)
        assertEquals(115,store.observedStepsToday())
    }

    @Test fun deniedPermissionClearsIdentityAndFreshConsentCannotUseOldEvidence() = runBlocking {
        val now=System.currentTimeMillis()
        val elapsed=SystemClock.elapsedRealtime()
        store.ingestPassive(listOf(daily(now,elapsed,50)),now)
        val id=store.stepSnapshotIdentity()!!
        Shadows.shadowOf(RuntimeEnvironment.getApplication()).denyPermissions(Manifest.permission.ACTIVITY_RECOGNITION)
        assertNull(store.observedStepEvidence())
        assertNull(store.stepSnapshotIdentity())
        Shadows.shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(Manifest.permission.ACTIVITY_RECOGNITION)
        assertNull(store.stepSnapshotIdentity())
        assertFalse(store.acceptHardwareStepSnapshot(HardwareSteps(now,boot,200),now,id,elapsed))
        ShadowSystemClock.advanceBy(1L,TimeUnit.SECONDS)
        val nextNow=now+1_000L
        val nextElapsed=SystemClock.elapsedRealtime()
        assertTrue(store.ingestPassive(listOf(daily(nextNow,nextElapsed,65)),nextNow).needsStepCalibration)
        val next=store.observedStepEvidence()!!
        assertNotEquals(id,next.identity)
        assertEquals(65,next.observations.single { it.scale == StepWakeScale.WHS_DAILY }.count)
    }

    @Test fun observedZoneChangeRetiresGenerationEvenIfZoneReturnsAndTtlUsesElapsed() = runBlocking {
        val now=System.currentTimeMillis()
        val elapsed=SystemClock.elapsedRealtime()
        store.ingestPassive(listOf(daily(now,elapsed,30)),now)
        assertNotNull(store.observedStepEvidence(now,elapsed+9_999L,boot,"UTC"))
        assertNull(store.observedStepEvidence(now,elapsed+10_001L,boot,"UTC"))
        val id=store.stepSnapshotIdentity()!!
        assertNull(store.observedStepEvidence(now,elapsed,boot,"Europe/Paris"))
        assertNull(store.stepSnapshotIdentity(now,boot,"UTC"))
        assertFalse(store.acceptHardwareStepSnapshot(HardwareSteps(now,boot,100),now,id,elapsed))
    }

    @Test fun consentResetAtSameWallTimeRetiresQueuedCallbackToken() = runBlocking {
        val now=System.currentTimeMillis()
        val elapsed=SystemClock.elapsedRealtime()
        val oldAccess=store.passiveAccessScope(now,boot,"UTC")!!
        val settings=HealthSettings(enabled=true,passive=true)
        store.configure(settings.copy(passive=false),now)
        store.configure(settings,now)
        val p=daily(now,elapsed,100)
        val discarded=store.ingestPassive(listOf(p),now,oldAccess)
        assertFalse(discarded.storedRecords)
        assertFalse(discarded.needsStepCalibration)
        assertNull(store.observedStepsToday())
        val newAccess=store.passiveAccessScope(now,boot,"UTC")!!
        assertNotEquals(oldAccess,newAccess)
        assertTrue(store.ingestPassive(listOf(p),now,newAccess).storedRecords)
    }

    @Test fun exactWHSProjectionCorrectionNeverCountsPreBaselineFiftyStepsAsWake() = runBlocking {
        val now=System.currentTimeMillis()
        val elapsed=SystemClock.elapsedRealtime()
        store.ingestPassive(listOf(daily(now,elapsed,100)),now)
        val id=store.stepSnapshotIdentity()!!
        ShadowSystemClock.advanceBy(11L,TimeUnit.SECONDS)
        assertTrue(store.acceptHardwareStepSnapshot(HardwareSteps(now+11_000,boot,1000),now+11_000,id,elapsed+11_000))
        ShadowSystemClock.advanceBy(8L,TimeUnit.SECONDS)
        assertTrue(store.acceptHardwareStepSnapshot(HardwareSteps(now+19_000,boot,1001),now+19_000,id,elapsed+19_000))
        assertEquals(101,store.observedStepsToday())
        val detector=WakeDetector()
        detector.resetEvidence(store.observedStepEvidence(now+19_000,elapsed+19_000,boot,"UTC"))
        ShadowSystemClock.advanceBy(1L,TimeUnit.SECONDS)
        store.ingestPassive(listOf(daily(now+20_000,elapsed+20_000,151)),now+20_000)
        assertNull(detector.onStepsEvidence(store.observedStepEvidence(now+20_000,elapsed+20_000,boot,"UTC"),60))
        // UI re-anchor after the provider's +50 catch-up does not change the raw scale.
        ShadowSystemClock.advanceBy(1L,TimeUnit.SECONDS)
        assertTrue(store.acceptHardwareStepSnapshot(HardwareSteps(now+21_000,boot,1001),now+21_000,id,elapsed+21_000))
        assertNull(detector.onStepsEvidence(store.observedStepEvidence(now+21_000,elapsed+21_000,boot,"UTC"),60))
        ShadowSystemClock.advanceBy(8L,TimeUnit.SECONDS)
        assertTrue(store.acceptHardwareStepSnapshot(HardwareSteps(now+29_000,boot,1015),now+29_000,id,elapsed+29_000))
        assertNull(detector.onStepsEvidence(store.observedStepEvidence(now+29_000,elapsed+29_000,boot,"UTC"),61))
        ShadowSystemClock.advanceBy(8L,TimeUnit.SECONDS)
        assertTrue(store.acceptHardwareStepSnapshot(HardwareSteps(now+37_000,boot,1016),now+37_000,id,elapsed+37_000))
        assertEquals(StepWakeScale.HARDWARE,
            detector.onStepsEvidence(store.observedStepEvidence(now+37_000,elapsed+37_000,boot,"UTC"),62)?.scale)
    }

    @Test fun observedAppOpsEpochChangeWithoutProviderPermissionCallbackRejectsQueuedOldEvent() = runBlocking {
        val now=System.currentTimeMillis()
        val elapsed=SystemClock.elapsedRealtime()
        val old=store.passiveAccessScope(now,boot,"UTC")!!
        store.ingestPassive(listOf(daily(now,elapsed,50)),now,old)
        val oldId=store.stepSnapshotIdentity()!!
        // No call to HealthPassiveService.onPermissionLost or stepPermissionLost:
        // the public own-app AppOps notification independently retires old access.
        ShadowSystemClock.advanceBy(1L,TimeUnit.SECONDS)
        // Grant is already restored when the independent listener is observed.
        ActivityGrantFence.invalidate()
        val next=store.passiveAccessScope(now+1_000,boot,"UTC")!!
        assertNotEquals(old.grantToken,next.grantToken)
        assertNull(store.stepSnapshotIdentity(now+1_000,boot,"UTC"))
        assertFalse(store.ingestPassive(listOf(daily(now+500,elapsed+500,999)),now+1_000,next).storedRecords)
        assertFalse(store.acceptHardwareStepSnapshot(HardwareSteps(now+500,boot,9999),now+1_000,oldId,elapsed+500))
        ShadowSystemClock.advanceBy(1L,TimeUnit.SECONDS)
        assertTrue(store.ingestPassive(listOf(daily(now+2_000,elapsed+2_000,55)),now+2_000,next).storedRecords)
        assertEquals(55,store.observedStepEvidence(now+2_000,elapsed+2_000,boot,"UTC")!!
            .observations.single { it.scale == StepWakeScale.WHS_DAILY }.count)
    }
}
