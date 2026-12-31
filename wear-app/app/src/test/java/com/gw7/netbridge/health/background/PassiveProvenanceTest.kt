package com.gw7.netbridge.health.background

import org.junit.Assert.*
import org.junit.Test

class PassiveProvenanceTest {
    private val wallBase=1_800_000_000_000L
    private val reg=WhsRegistration("r","c","grant-old",9,"UTC",1,40_000,wallBase+40_000,
        40_000,true,setOf("steps:daily","distance:delta"),true)
    private fun point(kind:String,daily:Boolean,start:Long,end:Long)=PassivePoint(
        "$kind-$start-$end",kind,wallBase+start,wallBase+end,10.0,daily,"2027-01-15",
        bootSeq=9,captureZone="UTC",elapsedEndMs=end)

    @Test fun exactColdCallbackDropsPreProcessDeltaAndRecoversOnlyFreshDaily() {
        val auth=PassiveCallbackAuthorization(StepAccessScope(9,"2027-01-15","UTC",wallBase,"c-new",
            "grant-new",120_000),2,reg,120_100,wallBase+120_100)
        val old=passiveHistoryDecision(auth,point("distance",false,60_000,119_000),true,"c")
        assertEquals(PassiveHistoryDisposition.DROP,old.disposition)
        assertEquals(PassiveCoverageReason.PRE_GRANT_HISTORY,old.reason)
        assertEquals(PassiveHistoryDisposition.DROP,
            passiveHistoryDecision(auth,point("distance",false,120_000,120_100),true,"c").disposition)
        assertEquals(PassiveHistoryDisposition.DAILY_RECOVERY,
            passiveHistoryDecision(auth,point("steps",true,0,120_100),true,"c").disposition)
        assertEquals(PassiveHistoryDisposition.DROP,
            passiveHistoryDecision(auth,point("steps",true,0,120_100),true,"wrong-consent").disposition)
    }

    @Test fun sameGrantIdenticalReplacementRetainsOldHistoryBoundaryButNotOtherRoutes() {
        val replacement=reg.copy(token="new",beganElapsed=110_000,beganWall=wallBase+110_000)
        val auth=PassiveCallbackAuthorization(StepAccessScope(9,"2027-01-15","UTC",wallBase,"c-scope",
            reg.grant,0),1,replacement,120_100,wallBase+120_100)
        assertEquals(PassiveHistoryDisposition.LIVE,
            passiveHistoryDecision(auth,point("distance",false,60_000,100_000),true,"c").disposition)
        assertEquals(PassiveCoverageReason.REGISTRATION_BOUNDARY,
            passiveHistoryDecision(auth,point("distance",false,39_999,100_000),true,"c").reason)
        assertEquals(PassiveCoverageReason.ROUTE_UNPROVEN,
            passiveHistoryDecision(auth,point("floors",true,0,120_100),true,"c").reason)
        assertEquals(PassiveCoverageReason.REGISTRATION_CHANGED,
            passiveHistoryDecision(auth,point("distance",false,60_000,100_000),false,"c").reason)
    }

    @Test fun activityTransitionMustFollowActualRegistrationAndBeFreshOnSameClock() {
        val latest=reg.copy(beganElapsed=110_000,beganWall=wallBase+110_000)
        assertNull(activityEventElapsed(latest,wallBase+109_999,wallBase+120_000,120_000,0))
        assertEquals(110_000L,activityEventElapsed(latest,wallBase+110_000,wallBase+120_000,120_000,0))
        assertNull(activityEventElapsed(latest,wallBase+120_001,wallBase+120_000,120_000,0))
        assertNull(activityEventElapsed(latest.copy(confirmed=false),wallBase+110_000,wallBase+120_000,120_000,0))
        assertNull(activityEventElapsed(latest,wallBase+110_000,wallBase+130_000,120_000,0))
        assertNull(activityEventElapsed(latest,wallBase+110_000,wallBase+710_001,710_001,0))
    }

    @Test fun backwardsClockAdjustmentWithinToleranceCannotAdmitPreRegistrationAsleep() {
        val elapsed = 52_000L
        val adjustedWall = wallBase + elapsed - 4_000L
        assertNull(activityEventElapsed(reg, reg.beganWall - 2_000L, adjustedWall, elapsed, 0L,
            ActivityTransitionKind.ASLEEP))
        assertEquals(reg.beganElapsed + 4_000L,
            activityEventElapsed(reg, reg.beganWall, adjustedWall, elapsed, 0L, ActivityTransitionKind.ASLEEP))
    }

    @Test fun asleepAndAwakeHaveSeparateDeliveryWindows() {
        val event = 100_000L
        fun mapped(age: Long, kind: ActivityTransitionKind) =
            activityEventElapsed(reg, wallBase + event, wallBase + event + age, event + age, 0, kind)
        for (minutes in listOf(15, 30, 60, 90)) {
            assertEquals(event, mapped(minutes * 60_000L, ActivityTransitionKind.ASLEEP))
            for (kind in listOf(ActivityTransitionKind.UNKNOWN, ActivityTransitionKind.STRICT))
                assertNull(mapped(minutes * 60_000L, kind))
        }
        assertEquals(event, mapped(25 * 60_000L, ActivityTransitionKind.AWAKE))
        assertEquals(event, mapped(WAKE_DELIVERY_MAX_MS, ActivityTransitionKind.AWAKE))
        assertNull(mapped(WAKE_DELIVERY_MAX_MS + 1, ActivityTransitionKind.AWAKE))
        assertEquals(event, mapped(ACTIVITY_TRANSITION_FRESH_MS, ActivityTransitionKind.STRICT))
        assertNull(mapped(ASLEEP_DELIVERY_MAX_MS + 1, ActivityTransitionKind.ASLEEP))
        assertFalse(ActivityEventAuthorization(reg, wallBase + event, event, event,
            ActivityTransitionKind.ASLEEP).kind.permits(false))
    }

    @Test fun stepClaimFreshnessInclusiveAtTenSeconds() {
        val id=StepIdentity(StepAccessScope(9,"2027-01-15","UTC",0,"c"),"g")
        val observation=StepWakeObservation(id,1001,1000,StepWakeScale.HARDWARE,"raw")
        assertTrue(observation.isFreshAt(10_999))
        assertTrue(observation.isFreshAt(11_000))
        assertFalse(observation.isFreshAt(11_001))
        assertFalse(observation.isFreshAt(999))
        assertFalse(PassiveCoverageSummary(0,1,emptySet()).completeForEnergy)
    }
}
