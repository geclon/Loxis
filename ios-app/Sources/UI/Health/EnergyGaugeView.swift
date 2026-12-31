import SwiftUI

struct EnergyGaugeView: View {
    let day: EnergyDashboardDay?
    var estimate: EnergyOvernightEstimate? = nil

    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @Environment(\.dynamicTypeSize) private var typeSize
    @ScaledMetric(relativeTo: .largeTitle) private var scoreSize: CGFloat = 44

    private var separatesReadout: Bool { typeSize >= .xxLarge }

    var body: some View {
        VStack(spacing: 8) {
            if separatesReadout {
                arc
                readout
            } else {
                arc.overlay(alignment: .bottom) {
                    readout.padding(.horizontal, 32).padding(.bottom, 4)
                }
            }
        }
        .frame(maxWidth: .infinity)
        .accessibilityElement(children: .combine)
    }

    private var arc: some View {
        EnergyArcTrack(score: day?.displayedScore ?? estimate?.value)
            .aspectRatio(220.0 / 119, contentMode: .fit)
            .frame(maxWidth: 220)
            .animation(reduceMotion ? nil : .spring(response: 0.38, dampingFraction: 0.86),
                       value: day?.displayedScore ?? estimate?.value)
            .accessibilityHidden(true)
    }

    private var readout: some View {
        VStack(spacing: 3) {
            if let score = day?.displayedScore {
                ViewThatFits(in: .horizontal) {
                    HStack(alignment: .firstTextBaseline, spacing: 7) {
                        scoreText(score)
                        EnergyDeltaBadge(delta: day?.delta)
                    }
                    VStack(spacing: 3) {
                        scoreText(score)
                        EnergyDeltaBadge(delta: day?.delta)
                    }
                }
                if let tier = day?.tier {
                    Text(tier.label)
                        .font(.subheadline.weight(.semibold))
                }
            } else if let estimate {
                scoreText(estimate.value)
                    .accessibilityLabel(estimate.presentationTitle + ": " + estimate.value.formatted())
            } else {
                Image(systemName: "bolt.heart")
                    .font(.title2)
                    .foregroundStyle(.secondary)
                    .accessibilityHidden(true)
                Text(day?.availability.status ?? LoxisL10n.tr("health.score.unavailable"))
                    .font(.subheadline.weight(.semibold))
                    .foregroundStyle(.secondary)
            }
        }
        .multilineTextAlignment(.center)
    }

    private func scoreText(_ score: Int) -> some View {
        Text(score.formatted())
            .font(.system(size: separatesReadout ? scoreSize : min(scoreSize, 46),
                          weight: .bold, design: .rounded).monospacedDigit())
            .accessibilityLabel(LoxisL10n.tr("health.energy.accessibility.score", score.formatted()))
    }
}

struct EnergyDeltaBadge: View {
    let delta: Int?

    var body: some View {
        if let delta {
            Text(label(for: delta))
                .font(.caption.weight(.semibold).monospacedDigit())
                .foregroundStyle(.primary)
                .fixedSize(horizontal: true, vertical: false)
                .padding(.horizontal, 6)
                .padding(.vertical, 3)
                .background(Color.primary.opacity(0.07), in: Capsule())
                .accessibilityLabel(accessibilityLabel(for: delta))
        }
    }

    private func label(for delta: Int) -> String {
        if delta == 0 { return LoxisL10n.tr("health.energy.delta.same") }
        let key = delta > 0 ? "health.energy.delta.up" : "health.energy.delta.down"
        return LoxisL10n.tr(key, delta.magnitude.formatted())
    }

    private func accessibilityLabel(for delta: Int) -> String {
        if delta == 0 { return LoxisL10n.tr("health.energy.accessibility.delta.same") }
        let key = delta > 0 ? "health.energy.accessibility.delta.up" : "health.energy.accessibility.delta.down"
        return LoxisL10n.tr(key, delta.magnitude.formatted())
    }
}

private struct EnergyArcTrack: View {
    let score: Int?
    @Environment(\.accessibilityReduceTransparency) private var reduceTransparency

    var body: some View {
        GeometryReader { geometry in
            let lineWidth = geometry.size.width * 0.08
            let style = StrokeStyle(lineWidth: lineWidth, lineCap: .round)
            let track = Color(uiColor: reduceTransparency ? .systemGray3 : .systemGray5)
            ZStack {
                EnergyArc(fraction: 1).stroke(track, style: style)
                if let score {
                    EnergyArc(fraction: Double(score) / 100)
                        .stroke(LinearGradient(colors: [.cyan, .blue], startPoint: .leading, endPoint: .trailing),
                                style: style)
                }
            }
            .padding(lineWidth / 2)
        }
    }
}

private struct EnergyArc: Shape {
    var fraction: Double

    var animatableData: Double {
        get { fraction }
        set { fraction = newValue }
    }

    func path(in rect: CGRect) -> Path {
        let sweep = 180.0
        let start = 180.0
        let radius = min(rect.width / 2, rect.height)
        let center = CGPoint(x: rect.midX, y: rect.minY + radius)
        let progress = min(1, max(0, fraction))
        var path = Path()
        if progress > 0 {
            path.addArc(center: center, radius: radius, startAngle: .degrees(start),
                        endAngle: .degrees(start + sweep * progress), clockwise: false)
        }
        return path
    }
}
