package com.gw7.netbridge.diagnostics

internal enum class DiagnosticSection { BLE, ANCS, AMS, HFP, SLEEP, ECG }

/**
 * Bounded, process-local history of app-owned diagnostics, not a system logcat reader.
 * Callers supply structured bridge states or existing opt-in aggregate health diagnostics.
 * Never append notification content, sensor samples, identifiers, free-form errors or credentials.
 */
internal class DiagnosticHistory(private val limit: Int = 2_000) {
    init { require(limit > 0) }

    private val entries = ArrayDeque<String>()
    private val previousStates = mutableMapOf<DiagnosticSection, String>()
    private var healthGeneration = 0L

    @Synchronized
    fun record(section: DiagnosticSection, message: String) {
        // A single record cannot grow the buffer indefinitely or inject another entry.
        val bounded = message.take(4_096).replace('\n', ' ').replace('\r', ' ')
        if (entries.size == limit) entries.removeFirst()
        entries.addLast("[$section] $bounded")
    }

    @Synchronized
    fun recordState(section: DiagnosticSection, message: String) {
        if (previousStates[section] == message) return
        previousStates[section] = message
        record(section, message)
    }

    @Synchronized
    fun healthGeneration(): Long = healthGeneration

    @Synchronized
    fun recordHealth(section: DiagnosticSection, message: String, generation: Long) {
        if (generation != healthGeneration) return
        if (section == DiagnosticSection.SLEEP || section == DiagnosticSection.ECG) record(section, message)
    }

    @Synchronized
    fun clearHealth() {
        healthGeneration++
        entries.removeAll { it.startsWith("[SLEEP] ") || it.startsWith("[ECG] ") }
    }

    @Synchronized
    fun read(): List<String> = entries.toList()

    fun report(header: List<String>): String = buildString {
        appendLine("Loxis Wear — application diagnostics")
        appendLine("Recent app diagnostic history from the current process; no system logcat.")
        appendLine("Share only with trusted people. History is capped at $limit events.")
        header.forEach { appendLine(it) }
        appendLine()
        val events = read()
        appendLine("Retained diagnostic events: ${events.size}")
        events.forEach { appendLine(it) }
    }
}

internal object WearDiagnosticLog {
    private val history = DiagnosticHistory()

    fun bridgeState(section: DiagnosticSection, state: String) {
        when (section) {
            DiagnosticSection.BLE, DiagnosticSection.ANCS, DiagnosticSection.AMS, DiagnosticSection.HFP ->
                history.recordState(section, state)
            else -> Unit
        }
    }

    fun healthGeneration(): Long = history.healthGeneration()
    fun clearHealth() = history.clearHealth()
    fun sleepAggregate(message: String, generation: Long) =
        history.recordHealth(DiagnosticSection.SLEEP, message, generation)
    fun ecgAggregate(message: String, generation: Long) =
        history.recordHealth(DiagnosticSection.ECG, message, generation)
    fun report(header: List<String>): String = history.report(header)
}
