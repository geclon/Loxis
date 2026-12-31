package com.gw7.netbridge.health.background

import org.junit.Assert.*
import org.junit.Test

class StepWakeEvidenceTest {
    private val scope = StepAccessScope(5, "2026-12-28", "Europe/Kyiv", 1L, "consent")
    private val identity = StepIdentity(scope,"calibration")
    private fun o(count: Int, at: Long, id: StepIdentity = identity,
        scale: StepWakeScale = StepWakeScale.HARDWARE, generation: String = id.generation) =
        StepWakeObservation(id,count,at,scale,generation)
    private fun e(count: Int, at: Long, id: StepIdentity = identity) =
        StepWakeEvidence(id,listOf(o(count,at,id)))
    private fun evidence(vararg observations: StepWakeObservation) =
        StepWakeEvidence(observations.first().identity,observations.toList())

    @Test fun onlyNewSameGenerationFifteenStepEvidenceCanWakeOnce() {
        val d = WakeDetector()
        d.resetEvidence(e(100,1000))
        assertNull(d.onStepsEvidence(e(200,1000),60))
        assertNull(d.onStepsEvidence(e(114,1100),60))
        assertNotNull(d.onStepsEvidence(e(115,1200),61))
        assertNull(d.onStepsEvidence(e(115,1200),61))
        assertNull(d.onStepsEvidence(e(130,1300),62))
    }

    @Test fun noInferredBaselineAndMinimumEpochRule() {
        val d = WakeDetector()
        d.resetEvidence(null)
        assertNull(d.onStepsEvidence(null,60))
        assertNull(d.onStepsEvidence(e(700,1000),60))
        assertNull(d.onStepsEvidence(e(714,1100),61))
        assertNotNull(d.onStepsEvidence(e(715,1200),62))
        d.resetEvidence(e(100,1000))
        assertNull(d.onStepsEvidence(e(115,1200),59))
        assertNotNull(d.onStepsEvidence(e(115,1250),60))
    }

    @Test fun everyScopeChangeStartsBaselineEvenWhenNewCountIsHigher() {
        val newIds = listOf(
            identity.copy(access = scope.copy(day="2026-12-29")),
            identity.copy(access = scope.copy(zone="Europe/Paris")),
            identity.copy(access = scope.copy(boot=6)),
            identity.copy(access = scope.copy(consent="new")),
            identity.copy(generation="reset"))
        for (newId in newIds) {
            val d = WakeDetector()
            d.resetEvidence(e(10,1000))
            assertNull(d.onStepsEvidence(e(500,1100,newId),60))
            if (newId.access.boot == scope.boot)
                assertNull(d.onStepsEvidence(e(999,1001),60))
            assertNull(d.onStepsEvidence(e(514,1150,newId),60))
            assertNotNull(d.onStepsEvidence(e(515,1200,newId),60))
        }
    }

    @Test fun revokedClosingCheckAllowsOnlyNewEvidenceToTryAgain() {
        val d=WakeDetector()
        d.resetEvidence(e(10,1000))
        assertNotNull(d.onStepsEvidence(e(25,1200),60))
        d.rejectStepWake(identity)
        assertNull(d.onStepsEvidence(e(25,1200),60))
        assertNotNull(d.onStepsEvidence(e(25,1250),61))
    }

    @Test fun delayedProviderCorrectionCannotOverrideUnchangedRawScaleAndRealFifteenSurvivesInterleaving() {
        val d=WakeDetector()
        val daily=StepWakeScale.WHS_DAILY
        d.resetEvidence(evidence(o(1001,1000),o(100,999,scale=daily)))
        assertNull(d.onStepsEvidence(evidence(o(1001,1100),o(151,1101,scale=daily)),60))
        assertNull(d.onStepsEvidence(evidence(o(1015,1200),o(165,1201,scale=daily)),61))
        assertEquals(StepWakeScale.HARDWARE,
            d.onStepsEvidence(evidence(o(1016,1300),o(166,1301,scale=daily)),62)?.scale)
        assertNull(d.onStepsEvidence(e(1016,1300),63))
    }

    @Test fun providerOnlyUsesSequentialOwnScaleAndReanchorsCorrection() {
        val d=WakeDetector()
        val daily=StepWakeScale.WHS_DAILY
        fun p(n:Int,t:Long,gen:String="daily-a") = evidence(o(n,t,scale=daily,generation=gen))
        d.resetEvidence(p(100,1000))
        assertNull(d.onStepsEvidence(p(900,1100,"daily-b"),60))
        assertNull(d.onStepsEvidence(p(914,1200,"daily-b"),61))
        assertNotNull(d.onStepsEvidence(p(915,1300,"daily-b"),62))
        // Different provider semantics never add their two counters together.
        d.resetEvidence(p(100,1000))
        assertNull(d.onStepsEvidence(evidence(o(500,1100,scale=StepWakeScale.WHS_DELTA)),60))
    }
}
