package com.gw7.netbridge.diagnostics

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WearDiagnosticLogTest {
    @Test
    fun newestEventsRetainedInOrderAndStateDuplicatesDropped() {
        val history = DiagnosticHistory(3)
        history.recordState(DiagnosticSection.BLE, "state=CONNECTED controlsReady=true")
        history.recordState(DiagnosticSection.BLE, "state=CONNECTED controlsReady=true")
        history.recordState(DiagnosticSection.ANCS, "state=SUBSCRIBED")
        val generation = history.healthGeneration()
        history.recordHealth(DiagnosticSection.SLEEP, "completionReason=marker-committed", generation)
        history.recordHealth(DiagnosticSection.SLEEP, "completionReason=drain-deadline", generation)
        assertEquals(listOf(
            "[ANCS] state=SUBSCRIBED",
            "[SLEEP] completionReason=marker-committed",
            "[SLEEP] completionReason=drain-deadline"
        ), history.read())
    }

    @Test
    fun reportIncludesSnapshotAllRetainedEventsAndExplicitScope() {
        val history = DiagnosticHistory(3)
        history.recordState(DiagnosticSection.AMS, "state=SUBSCRIBED")
        history.recordHealth(DiagnosticSection.ECG, "cause=saved", history.healthGeneration())
        val report = history.report(listOf("version=116", "SysProxy present=false"))
        assertTrue(report.contains("current process; no system logcat"))
        assertTrue(report.contains("version=116\nSysProxy present=false"))
        assertTrue(report.contains("Retained diagnostic events: 2"))
        assertTrue(report.endsWith("[AMS] state=SUBSCRIBED\n[ECG] cause=saved\n"))
    }

    @Test
    fun eraseRemovesHealthAggregatesAndFencesLateTerminalReports() {
        val history = DiagnosticHistory(5)
        val oldGeneration = history.healthGeneration()
        history.recordState(DiagnosticSection.HFP, "state=CONNECTED")
        history.recordHealth(DiagnosticSection.SLEEP, "accQualifiedEpochs=123", oldGeneration)
        history.recordHealth(DiagnosticSection.ECG, "cause=saved", oldGeneration)
        history.clearHealth()
        history.recordHealth(DiagnosticSection.SLEEP, "completionReason=stale", oldGeneration)
        val newGeneration = history.healthGeneration()
        history.recordHealth(DiagnosticSection.SLEEP, "completionReason=new", newGeneration)
        assertEquals(listOf("[HFP] state=CONNECTED", "[SLEEP] completionReason=new"), history.read())
        assertFalse(history.report(emptyList()).contains("completionReason=stale"))
    }

    @Test
    fun eventLengthIsBoundedAndEmbeddedNewlinesCannotInjectEntries() {
        val history = DiagnosticHistory(2)
        history.recordHealth(DiagnosticSection.SLEEP, "first\nsecond\rthird", history.healthGeneration())
        history.recordHealth(DiagnosticSection.SLEEP, "x".repeat(5_000), history.healthGeneration())
        assertEquals("[SLEEP] first second third", history.read().first())
        assertEquals("[SLEEP] ".length + 4_096, history.read().last().length)
    }
}
