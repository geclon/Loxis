import Charts
import SwiftUI

// MARK: - Daylight Summary Card

struct DaylightSummaryCard: View {
    let records: [HealthRecord]
    let capabilities: WatchCapabilities?

    private var todayMinutes: Double? {
        let calendar = Calendar.current
        let now = Date()
        let matching = records.filter { record in
            guard record.kind == "daylight",
                  let mins = record.values["daylightMinutes"], mins.isFinite, mins > 0 else {
                return false
            }
            let date = Date(timeIntervalSince1970: Double(record.endMs) / 1_000.0)
            return calendar.isDate(date, inSameDayAs: now)
        }
        guard !matching.isEmpty else { return nil }
        return matching.reduce(0.0) { $0 + ($1.values["daylightMinutes"] ?? 0) }
    }

    private var shouldShow: Bool {
        if let capabilities {
            return capabilities.supportsDaylight
        }
        return todayMinutes != nil
    }

    var body: some View {
        if shouldShow {
            HStack(spacing: 14) {
                ZStack {
                    Circle().fill(Color.yellow.opacity(0.16))
                    Image(systemName: "sun.max.fill")
                        .font(.title3.weight(.semibold))
                        .foregroundStyle(.orange)
                }
                .frame(width: 48, height: 48)

                VStack(alignment: .leading, spacing: 3) {
                    Text(LoxisL10n.tr("health.daylight.title"))
                        .font(.headline)
                    if let todayMinutes {
                        HStack(alignment: .firstTextBaseline, spacing: 4) {
                            Text("\(Int(todayMinutes.rounded()))")
                                .font(.title2.bold())
                                .monospacedDigit()
                            Text(LoxisL10n.tr("health.unit.minute_short"))
                                .font(.caption)
                                .foregroundStyle(.secondary)
                        }
                        Text(LoxisL10n.tr("health.daylight.summary", "\(Int(todayMinutes.rounded())) \(LoxisL10n.tr("health.unit.minute_short"))"))
                            .font(.caption)
                            .foregroundStyle(.secondary)
                    } else {
                        Text(LoxisL10n.tr("health.daylight.unavailable"))
                            .font(.subheadline)
                            .foregroundStyle(.secondary)
                    }
                }
                Spacer(minLength: 0)
            }
            .healthCard(tint: .yellow)
            .accessibilityElement(children: .combine)
            .modifier(HealthTrendCardDestination(kind: "daylight"))
        }
    }
}

// MARK: - MF-BIA Insights Card

struct MfBiaInsightsCard: View {
    let records: [HealthRecord]

    private var summary: MfBiaTrendSummary? {
        MfBiaTrendSummary.analyze(records: records)
    }

    var body: some View {
        VStack(alignment: .leading, spacing: 12) {
            Text(LoxisL10n.tr("health.mfbia.title"))
                .font(.headline)

            if let summary {
                HStack(spacing: 12) {
                    VStack(alignment: .leading, spacing: 4) {
                        Text(LoxisL10n.tr("health.mfbia.ecw_tbw", ecwLabel(summary.latest.ecwTbwBand)))
                            .font(.caption.weight(.medium))
                            .foregroundStyle(.secondary)
                        HStack(spacing: 6) {
                            Text(String(format: "%.3f", summary.latest.estimatedEcwTbwRatio))
                                .font(.title3.bold())
                                .monospacedDigit()
                            bandPill(ecwLabel(summary.latest.ecwTbwBand), tint: ecwTint(summary.latest.ecwTbwBand))
                        }
                    }
                    .frame(maxWidth: .infinity, alignment: .leading)

                    VStack(alignment: .leading, spacing: 4) {
                        Text(LoxisL10n.tr("health.mfbia.phase_angle", phaseLabel(summary.phaseAngleBand)))
                            .font(.caption.weight(.medium))
                            .foregroundStyle(.secondary)
                        HStack(spacing: 6) {
                            Text(String(format: "%.1f°", summary.latest.phaseAngle50kDeg))
                                .font(.title3.bold())
                                .monospacedDigit()
                            bandPill(phaseLabel(summary.phaseAngleBand), tint: phaseTint(summary.phaseAngleBand))
                        }
                        if let delta = summary.phaseAngle50kDeltaDeg {
                            let sign = delta >= 0 ? "+" : ""
                            Text("\(sign)\(String(format: "%.1f°", delta))")
                                .font(.caption2.weight(.medium))
                                .monospacedDigit()
                                .foregroundStyle(.secondary)
                        }
                    }
                    .frame(maxWidth: .infinity, alignment: .leading)
                }

                if summary.history.count >= 2 {
                    Chart(summary.history) { reading in
                        LineMark(
                            x: .value(LoxisL10n.tr("health.chart.date"), reading.date),
                            y: .value(LoxisL10n.tr("health.trend.phase"), reading.phaseAngle50kDeg)
                        )
                        .foregroundStyle(Color.purple)
                        .interpolationMethod(.catmullRom)
                        PointMark(
                            x: .value(LoxisL10n.tr("health.chart.date"), reading.date),
                            y: .value(LoxisL10n.tr("health.trend.phase"), reading.phaseAngle50kDeg)
                        )
                        .foregroundStyle(Color.purple)
                        .symbolSize(24)
                    }
                    .chartYScale(domain: .automatic(includesZero: false))
                    .frame(height: 110)
                }

                Text(LoxisL10n.tr("health.mfbia.scope"))
                    .font(.footnote)
                    .foregroundStyle(.secondary)
            } else {
                Text(LoxisL10n.tr("health.mfbia.unavailable"))
                    .font(.subheadline)
                    .foregroundStyle(.secondary)
            }
        }
        .healthCard(tint: .purple)
        .modifier(HealthTrendCardDestination(kind: "mfbia"))
    }

    private func bandPill(_ text: String, tint: Color) -> some View {
        Text(text)
            .font(.caption2.weight(.semibold))
            .foregroundStyle(tint)
            .padding(.horizontal, 7)
            .padding(.vertical, 3)
            .background(tint.opacity(0.14), in: Capsule())
    }

    private func ecwLabel(_ band: EcwTbwBand) -> String {
        LoxisL10n.tr("health.mfbia.ecw_tbw." + band.rawValue)
    }

    private func ecwTint(_ band: EcwTbwBand) -> Color {
        switch band {
        case .lower: return .blue
        case .balanced: return .teal
        case .elevated: return .orange
        }
    }

    private func phaseLabel(_ band: PhaseAngleBand) -> String {
        LoxisL10n.tr("health.mfbia.phase_angle." + band.rawValue)
    }

    private func phaseTint(_ band: PhaseAngleBand) -> Color {
        switch band {
        case .low: return .orange
        case .typical: return .purple
        case .strong: return .teal
        }
    }
}

// MARK: - ECG Rhythm Card

struct EcgRhythmCard: View {
    let trace: ECGTrace
    var providedSummary: EcgRhythmSummary? = nil

    var body: some View {
        let summary = providedSummary ?? EcgRhythmSummary.analyze(trace: trace)
        VStack(alignment: .leading, spacing: 12) {
            HStack {
                Text(LoxisL10n.tr("health.ecg.rhythm.title"))
                    .font(.headline)
                Spacer()
                Text(LoxisL10n.tr("health.ecg.rhythm." + summary.band.rawValue))
                    .font(.caption.weight(.semibold))
                    .foregroundStyle(bandTint(summary.band))
                    .padding(.horizontal, 9)
                    .padding(.vertical, 4)
                    .background(bandTint(summary.band).opacity(0.14), in: Capsule())
            }

            if summary.medianRRMs != nil || summary.rmssdMs != nil || summary.cvPercent != nil {
                Text(LoxisL10n.tr("health.ecg.rhythm.summary", LoxisL10n.tr("health.ecg.rhythm." + summary.band.rawValue)))
                    .font(.caption)
                    .foregroundStyle(.secondary)

                HStack(spacing: 12) {
                    if let rr = summary.medianRRMs {
                        rhythmMetric(label: LoxisL10n.tr("health.ecg.rhythm.median_rr"), value: "\(Int(rr.rounded())) ms")
                    }
                    if let rmssd = summary.rmssdMs {
                        rhythmMetric(label: "RMSSD", value: "\(Int(rmssd.rounded())) ms")
                    }
                    if let cv = summary.cvPercent {
                        rhythmMetric(label: "CV", value: String(format: "%.1f%%", cv))
                    }
                }
            } else {
                Text(LoxisL10n.tr("health.ecg.rhythm.unavailable"))
                    .font(.subheadline)
                    .foregroundStyle(.secondary)
            }

            Text(LoxisL10n.tr("health.ecg.rhythm.scope"))
                .font(.footnote)
                .foregroundStyle(.secondary)
        }
        .healthCard(tint: .pink)
    }

    private func rhythmMetric(label: String, value: String) -> some View {
        VStack(alignment: .leading, spacing: 2) {
            Text(label)
                .font(.caption2.weight(.medium))
                .foregroundStyle(.secondary)
            Text(value)
                .font(.subheadline.weight(.semibold))
                .monospacedDigit()
        }
        .frame(maxWidth: .infinity, alignment: .leading)
    }

    private func bandTint(_ band: EcgRegularityBand) -> Color {
        switch band {
        case .regular: return .teal
        case .variable: return .orange
        case .inconclusive: return .secondary
        }
    }
}

// MARK: - Watch Capabilities Card

struct WatchCapabilitiesCard: View {
    let capabilities: WatchCapabilities?

    @Environment(\.dynamicTypeSize) private var typeSize
    private var columns: [GridItem] {
        if typeSize.isAccessibilitySize { return [GridItem(.flexible())] }
        return [GridItem(.adaptive(minimum: capabilities?.isPixelWatch == true ? 138 : 96), spacing: 8)]
    }

    private var supportedChips: [String] {
        guard let capabilities else { return [] }
        var chips: [String] = []
        if capabilities.supportsBarometer { chips.append(LoxisL10n.tr("watch.capabilities.barometer")) }
        if capabilities.supportsDaylight { chips.append(LoxisL10n.tr("health.trend.daylight")) }
        if capabilities.supportsGPS { chips.append("GPS") }
        if capabilities.supportsMeasure("mfbia") { chips.append("MF-BIA") }
        if capabilities.supportsMeasure("ecg") { chips.append("ECG") }
        if capabilities.supportsMeasure("spo2") { chips.append("SpO2") }
        if capabilities.supportsPpgOnDemand { chips.append(LoxisL10n.tr("watch.capabilities.ppg_on_demand")) }
        if capabilities.isPixelWatch {
            let labels = [
                ("heartRate", "health.google.passiveHr"),
                ("steps", "health.google.passiveSteps"),
                ("distance", "health.google.passiveDistance"),
                ("calories", "health.google.passiveCalories"),
                ("floors", "health.google.passiveFloors"),
                ("elevationGain", "health.google.passiveElevation"),
                ("sleepDetection", "health.google.passiveSleep"),
                ("abnormalHr", "health.google.passiveAbnormalHr"),
            ]
            for (kind, key) in labels where capabilities.whsPassive?.contains(kind) == true {
                chips.append(LoxisL10n.tr(key))
            }
            if capabilities.supportedSensors.contains("stepCounter"),
               capabilities.whsPassive?.contains("steps") != true {
                chips.append(LoxisL10n.tr("health.google.passiveSteps"))
            }
        }
        return chips
    }

    var body: some View {
        VStack(alignment: .leading, spacing: 10) {
            Text(LoxisL10n.tr("watch.capabilities.adaptive.title"))
                .font(.headline)

            if let capabilities {
                Text(LoxisL10n.tr("watch.capabilities.adaptive.device", "\(capabilities.displayName) · \(capabilities.osVersion)"))
                    .font(.subheadline.weight(.medium))

                if supportedChips.isEmpty {
                    Text(LoxisL10n.tr("watch.capabilities.adaptive.unsupported"))
                        .font(.caption)
                        .foregroundStyle(.secondary)
                } else {
                    Text(LoxisL10n.tr("watch.capabilities.adaptive.supported"))
                        .font(.caption.weight(.medium))
                        .foregroundStyle(.secondary)

                    chipsGrid(supportedChips)
                }

                Text(LoxisL10n.tr("watch.capabilities.adaptive.detail"))
                    .font(.footnote)
                    .foregroundStyle(.secondary)
            } else {
                Text(LoxisL10n.tr("watch.capabilities.adaptive.detail"))
                    .font(.subheadline)
                    .foregroundStyle(.secondary)
            }
        }
        .padding(.vertical, 4)
    }

    @ViewBuilder
    private func chipsGrid(_ chips: [String]) -> some View {
        #if compiler(>=6.2)
        if #available(iOS 26, *) {
            GlassEffectContainer(spacing: 8) {
                LazyVGrid(columns: columns, alignment: .leading, spacing: 8) {
                    ForEach(chips, id: \.self) { chip in
                        Text(chip)
                            .font(.caption.weight(.semibold))
                            .lineLimit(capabilities?.isPixelWatch == true ? nil : 1)
                            .padding(.horizontal, 10)
                            .padding(.vertical, 6)
                            .frame(maxWidth: .infinity)
                            .glassEffect(.regular, in: .capsule)
                    }
                }
            }
        } else {
            fallbackChipsGrid(chips)
        }
        #else
        fallbackChipsGrid(chips)
        #endif
    }

    private func fallbackChipsGrid(_ chips: [String]) -> some View {
        LazyVGrid(columns: columns, alignment: .leading, spacing: 8) {
            ForEach(chips, id: \.self) { chip in
                Text(chip)
                    .font(.caption.weight(.semibold))
                    .lineLimit(capabilities?.isPixelWatch == true ? nil : 1)
                    .padding(.horizontal, 10)
                    .padding(.vertical, 6)
                    .frame(maxWidth: .infinity)
                    .background(Color.indigo.opacity(0.10), in: Capsule())
                    .overlay(Capsule().strokeBorder(Color.indigo.opacity(0.20), lineWidth: 0.75))
            }
        }
    }
}
