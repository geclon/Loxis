import CoreGraphics
import SwiftUI

struct ClipboardCopyButton: View {
    let action: () -> Void
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @State private var attempt: UUID?
    @State private var stacked = false
    @State private var copied = false

    var body: some View {
        Button {
            action()
            attempt = UUID()
        } label: {
            Label {
                Text(copied ? LoxisL10n.tr("common.copied") : LoxisL10n.tr("common.copy"))
                    .contentTransition(.opacity)
            } icon: {
                ZStack {
                    if copied {
                        Image(systemName: "checkmark")
                            .transition(.opacity)
                    } else {
                        Image(systemName: "doc").offset(x: stacked ? 0 : 3, y: stacked ? 0 : -2)
                        Image(systemName: "doc.fill").offset(x: stacked ? 0 : -3, y: stacked ? 0 : 2)
                    }
                }
                .frame(width: 22, height: 22)
            }
        }
        .task(id: attempt) {
            guard attempt != nil else { return }
            do {
                if !reduceMotion, !copied {
                    withAnimation(.easeInOut(duration: 0.16)) { stacked = true }
                    try await Task.sleep(nanoseconds: 160_000_000)
                }
                withAnimation(reduceMotion ? nil : .easeOut(duration: 0.18)) { copied = true }
                try await Task.sleep(nanoseconds: 1_350_000_000)
                withAnimation(reduceMotion ? nil : .easeInOut(duration: 0.20)) {
                    copied = false
                    stacked = false
                }
            } catch { return }
        }
    }
}

/// Matching, original line drawings for the phone and the generic round Wear
/// OS device. Neither silhouette asserts a manufacturer or a model.
struct BridgeDeviceGlyph: View {
    enum Device { case phone, watch }
    let device: Device

    var body: some View {
        Canvas { context, size in
            let scale = min(size.width / 32, size.height / 40)
            guard scale > 0 else { return }
            context.translateBy(x: (size.width - 32 * scale) / 2, y: (size.height - 40 * scale) / 2)
            context.scaleBy(x: scale, y: scale)
            let ink = GraphicsContext.Shading.foreground
            let pen = StrokeStyle(lineWidth: 1.9, lineCap: .round, lineJoin: .round)
            var outline = Path()
            switch device {
            case .phone:
                outline.addRoundedRect(in: CGRect(x: 5, y: 2, width: 22, height: 36),
                                       cornerSize: CGSize(width: 4.5, height: 4.5))
                outline.move(to: CGPoint(x: 12, y: 33.5))
                outline.addLine(to: CGPoint(x: 20, y: 33.5))
                context.fill(Path(roundedRect: CGRect(x: 12.5, y: 5, width: 7, height: 2.6),
                                  cornerRadius: 1.3), with: ink)
            case .watch:
                let face = CGRect(x: 3, y: 8, width: 25, height: 25)
                outline.addEllipse(in: face)
                outline.move(to: CGPoint(x: 9, y: 9.8))
                outline.addLine(to: CGPoint(x: 10.4, y: 3.3))
                outline.addQuadCurve(to: CGPoint(x: 12.5, y: 1.8), control: CGPoint(x: 10.8, y: 1.8))
                outline.addLine(to: CGPoint(x: 18.5, y: 1.8))
                outline.addQuadCurve(to: CGPoint(x: 20.6, y: 3.3), control: CGPoint(x: 20.2, y: 1.8))
                outline.addLine(to: CGPoint(x: 22, y: 9.8))
                outline.move(to: CGPoint(x: 9, y: 31.2))
                outline.addLine(to: CGPoint(x: 10.5, y: 37.3))
                outline.addQuadCurve(to: CGPoint(x: 12.5, y: 38.6), control: CGPoint(x: 10.8, y: 38.6))
                outline.addLine(to: CGPoint(x: 18.5, y: 38.6))
                outline.addQuadCurve(to: CGPoint(x: 20.5, y: 37.3), control: CGPoint(x: 20.2, y: 38.6))
                outline.addLine(to: CGPoint(x: 22, y: 31.2))
                outline.move(to: CGPoint(x: 30.4, y: 15.5))
                outline.addLine(to: CGPoint(x: 30.4, y: 19))
                outline.move(to: CGPoint(x: 15.5, y: 13.4))
                outline.addLine(to: CGPoint(x: 15.5, y: 20.5))
                outline.addLine(to: CGPoint(x: 21, y: 23.3))
            }
            context.stroke(outline, with: ink, style: pen)
        }
        .accessibilityHidden(true)
    }
}

struct FinderWatchMark: View {
    let ringing: Bool
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @State private var started = Date()

    var body: some View {
        TimelineView(.animation(minimumInterval: 1.0 / 30, paused: !ringing || reduceMotion)) { context in
            let beat = max(0, context.date.timeIntervalSince(started)).truncatingRemainder(dividingBy: 1.4)
            let tilt = ringing && !reduceMotion ? 12 * sin(beat * 32) * exp(-beat * 7) : 0
            BridgeDeviceGlyph(device: .watch)
                .foregroundStyle(WorkspaceStyle.action)
                .rotationEffect(.degrees(tilt), anchor: UnitPoint(x: 0.5, y: 0.78))
        }
        .frame(width: 32, height: 40)
        .onChange(of: ringing) { if $0 { started = Date() } }
        .accessibilityHidden(true)
    }
}

@MainActor
struct ClipboardSendButton: View {
    @ObservedObject var clipboard: ClipboardBridge
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @State private var flight: UUID?
    @State private var progress: CGFloat = 0
    @State private var landed = false
    @State private var expanded = false

    private var sending: Bool { clipboard.sendStatus == nil && clipboard.lastSentByteCount > 0 }
    private var finishedFlight: UUID? { landed && clipboard.sendStatus != nil ? flight : nil }

    var body: some View {
        VStack(alignment: .leading, spacing: 0) {
            Button {
                clipboard.sendClipboard()
                guard !reduceMotion, clipboard.lastSentByteCount > 0 else { return }
                progress = 0
                landed = false
                flight = UUID()
            } label: {
                Label(LoxisL10n.tr("watch.clipboard.send_action"), systemImage: "paperplane")
                    .frame(maxWidth: .infinity, minHeight: 44, alignment: .leading)
                    .contentShape(Rectangle())
            }
            .disabled(sending)

            ZStack(alignment: .top) {
                if flight != nil && !reduceMotion {
                    ClipboardFlight(progress: progress, result: landed ? clipboard.sendStatus : nil)
                        .frame(height: 66)
                        .padding(.top, 8)
                        .offset(y: expanded ? 0 : -7)
                        .opacity(expanded ? 1 : 0)
                }
            }
            .frame(height: expanded ? 74 : 0, alignment: .top)
            .clipped()
            .accessibilityHidden(true)
        }
        .task(id: flight) {
            guard flight != nil, !reduceMotion else { return }
            do {
                withAnimation(.easeInOut(duration: 0.29)) { expanded = true }
                try await Task.sleep(nanoseconds: 200_000_000)
                withAnimation(.easeOut(duration: 0.13)) { progress = -0.055 }
                try await Task.sleep(nanoseconds: 130_000_000)
                withAnimation(.timingCurve(0.36, 0, 0.30, 1, duration: 0.62)) { progress = 1 }
                try await Task.sleep(nanoseconds: 620_000_000)
                landed = true
            } catch { return }
        }
        .task(id: finishedFlight) {
            guard let finishedFlight else { return }
            do {
                try await Task.sleep(nanoseconds: 1_250_000_000)
                withAnimation(.easeInOut(duration: 0.31)) { expanded = false }
                try await Task.sleep(nanoseconds: 310_000_000)
                if flight == finishedFlight { flight = nil }
            } catch { return }
        }
        .onChange(of: reduceMotion) {
            guard $0 else { return }
            expanded = false
            flight = nil
        }
    }
}

private struct ClipboardFlight: View, Animatable {
    var progress: CGFloat
    let result: FeatureStatus?

    var animatableData: CGFloat {
        get { progress }
        set { progress = newValue }
    }

    var body: some View {
        GeometryReader { geometry in
            let width = geometry.size.width
            let start = CGPoint(x: 30, y: 47)
            let guide = CGPoint(x: width * 0.47, y: -12)
            let end = CGPoint(x: width - 38, y: 32)
            let route = Path {
                $0.move(to: start)
                $0.addQuadCurve(to: end, control: guide)
            }
            let lift = point(at: progress, from: start, via: guide, to: end)
            let tangent = direction(at: progress, from: start, via: guide, to: end)
            ZStack {
                route.stroke(.secondary.opacity(0.32), style: StrokeStyle(lineWidth: 1.25, dash: [2, 4]))
                trail(from: start, via: guide, to: end)
                    .stroke(BridgePalette.accent, style: StrokeStyle(lineWidth: 1.8, lineCap: .round))
                    .opacity(result == nil ? 1 : 0)
                Image(systemName: "iphone")
                    .font(.system(size: 22, weight: .medium))
                    .foregroundStyle(.secondary)
                    .position(x: 13, y: 47)
                Image("RoundWatch").renderingMode(.template).resizable().scaledToFit()
                    .foregroundStyle(result == .ok ? BridgePalette.accent : Color.secondary)
                    .frame(width: 27, height: 27)
                    .position(x: width - 17, y: 32)
                if let result {
                    Image(systemName: result == .ok ? "checkmark.circle.fill" : "exclamationmark.circle.fill")
                        .font(.system(size: 14, weight: .semibold))
                        .foregroundStyle(result == .ok ? BridgePalette.accent : BridgePalette.waiting)
                        .position(x: width - 8, y: 14)
                        .transition(.scale(scale: 0.68).combined(with: .opacity))
                }
                Image(systemName: "paperplane.fill")
                    .font(.system(size: 17, weight: .medium))
                    .foregroundStyle(BridgePalette.accent)
                    .rotationEffect(.radians(tangent + .pi / 4))
                    .opacity(result == nil ? 1 : 0)
                    .position(lift)
            }
            .animation(.easeOut(duration: 0.22), value: result)
        }
    }

    private func point(at t: CGFloat, from start: CGPoint, via control: CGPoint, to end: CGPoint) -> CGPoint {
        let remaining = 1 - t
        return CGPoint(
            x: remaining * remaining * start.x + 2 * remaining * t * control.x + t * t * end.x,
            y: remaining * remaining * start.y + 2 * remaining * t * control.y + t * t * end.y
        )
    }

    private func direction(at t: CGFloat, from start: CGPoint, via control: CGPoint, to end: CGPoint) -> Double {
        let dx = (1 - t) * (control.x - start.x) + t * (end.x - control.x)
        let dy = (1 - t) * (control.y - start.y) + t * (end.y - control.y)
        return atan2(Double(dy), Double(dx))
    }

    private func trail(from start: CGPoint, via control: CGPoint, to end: CGPoint) -> Path {
        let head = min(1, max(0, progress))
        let tail = max(0, head - 0.28)
        let tailPoint = point(at: tail, from: start, via: control, to: end)
        let headPoint = point(at: head, from: start, via: control, to: end)
        let middle = (head + tail) / 2
        let middlePoint = point(at: middle, from: start, via: control, to: end)
        // Recover the control point of this section so the trace ends under the plane.
        let guide = CGPoint(x: 2 * middlePoint.x - (tailPoint.x + headPoint.x) / 2,
                            y: 2 * middlePoint.y - (tailPoint.y + headPoint.y) / 2)
        return Path {
            $0.move(to: tailPoint)
            $0.addQuadCurve(to: headPoint, control: guide)
        }
    }
}

@MainActor
struct WatchSyncButton: View {
    let isSyncing: Bool
    let outcome: WatchSyncOutcome?
    let sync: @MainActor () async -> Void
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @State private var started: Date?
    @State private var manualRequest = false
    @State private var displayedOutcome: WatchSyncOutcome?
    private let cycle: TimeInterval = 1.06

    private struct Activity: Equatable {
        let started: Date?
        let busy: Bool
    }

    var body: some View {
        let busy = manualRequest || isSyncing
        Button {
            guard !busy else { return }
            displayedOutcome = nil
            started = Date()
            manualRequest = true
            Task {
                await sync()
                manualRequest = false
            }
        } label: {
            Label {
                Text(buttonTitle)
                    .contentTransition(reduceMotion ? .identity : .opacity)
            } icon: {
                ZStack {
                    if let displayedOutcome {
                        Image(systemName: resultIcon(displayedOutcome))
                            .foregroundStyle(displayedOutcome == .failed ? Color.orange : BridgePalette.accent)
                            .transition(.opacity)
                    } else {
                        TimelineView(.animation(minimumInterval: 1.0 / 60, paused: started == nil || reduceMotion)) { frame in
                            let elapsed = started.map { max(0, frame.date.timeIntervalSince($0)) } ?? 0
                            let phase = (elapsed / cycle).truncatingRemainder(dividingBy: 1)
                            let moving = started != nil && !reduceMotion
                            SyncArrowGlyph(moving: moving)
                                .rotationEffect(.degrees(moving ? 360 * phase : 0))
                        }
                        .transition(.opacity)
                    }
                }
                .frame(width: 30, height: 30)
                .accessibilityHidden(true)
            }
        }
        .disabled(busy || started != nil)
        .accessibilityLabel(LoxisL10n.tr("watch.sync.now"))
        .accessibilityValue(buttonTitle)
        .onAppear { if isSyncing { started = Date() } }
        .onChange(of: isSyncing) {
            if $0 {
                displayedOutcome = nil
                if started == nil { started = Date() }
            }
        }
        .task(id: Activity(started: started, busy: busy)) {
            guard let started, !busy else { return }
            if !reduceMotion {
                let elapsed = max(0, Date().timeIntervalSince(started))
                let remaining = cycle - elapsed.truncatingRemainder(dividingBy: cycle)
                do { try await Task.sleep(nanoseconds: UInt64(remaining * 1_000_000_000)) } catch { return }
            }
            withAnimation(reduceMotion ? nil : .easeInOut(duration: 0.23)) {
                self.started = nil
                displayedOutcome = outcome
            }
        }
        .task(id: displayedOutcome) {
            guard displayedOutcome != nil else { return }
            do { try await Task.sleep(nanoseconds: 2_300_000_000) } catch { return }
            withAnimation(reduceMotion ? nil : .easeInOut(duration: 0.20)) { displayedOutcome = nil }
        }
    }

    private var buttonTitle: String {
        if manualRequest || isSyncing || started != nil { return LoxisL10n.tr("watch.sync.syncing") }
        switch displayedOutcome {
        case .changed(let updated, let deleted):
            if updated == 0 { return LoxisL10n.tr("watch.sync.deleted_count", deleted) }
            return deleted == 0 ? LoxisL10n.tr("watch.sync.updated_count", updated) : LoxisL10n.tr("watch.sync.updated_deleted_count", updated, deleted)
        case .unchanged: return LoxisL10n.tr("watch.sync.unchanged")
        case .failed: return LoxisL10n.tr("watch.sync.failed")
        case .paused: return LoxisL10n.tr("watch.sync.paused")
        case nil: return LoxisL10n.tr("watch.sync.now")
        }
    }

    private func resultIcon(_ outcome: WatchSyncOutcome) -> String {
        switch outcome {
        case .changed, .unchanged: return "checkmark.circle.fill"
        case .failed: return "exclamationmark.circle.fill"
        case .paused: return "pause.circle"
        }
    }
}

private struct SyncArrowGlyph: View {
    let moving: Bool

    var body: some View {
        Canvas { context, size in
            let center = CGPoint(x: size.width / 2, y: size.height / 2)
            let accent = BridgePalette.accent
            drawArrow(in: context, center: center, angle: -.pi * 0.87, color: accent)
            drawArrow(in: context, center: center, angle: .pi * 0.13,
                      color: accent.opacity(moving ? 0.62 : 1))
        }
    }

    private func drawArrow(in context: GraphicsContext, center: CGPoint, angle: CGFloat, color: Color) {
        let radius: CGFloat = 9
        let end: CGFloat = angle + .pi * 0.71
        let tip = CGPoint(x: center.x + radius * CoreGraphics.cos(end),
                          y: center.y + radius * CoreGraphics.sin(end))
        let arc = Path {
            $0.addArc(center: center, radius: radius, startAngle: .radians(Double(angle)),
                      endAngle: .radians(Double(end)), clockwise: false)
        }
        let head = Path {
            $0.move(to: CGPoint(x: tip.x + 4.4 * CoreGraphics.cos(end - 1.02),
                                y: tip.y + 4.4 * CoreGraphics.sin(end - 1.02)))
            $0.addLine(to: tip)
            $0.addLine(to: CGPoint(x: tip.x + 4.4 * CoreGraphics.cos(end - 2.17),
                                   y: tip.y + 4.4 * CoreGraphics.sin(end - 2.17)))
        }
        let stroke = StrokeStyle(lineWidth: 1.65, lineCap: .round, lineJoin: .round)
        context.stroke(arc, with: .color(color), style: stroke)
        context.stroke(head, with: .color(color), style: stroke)
    }
}

struct WatchSyncCounts: View {
    let total: Int
    let updated: Int
    let deleted: Int
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @Environment(\.dynamicTypeSize) private var typeSize

    var body: some View {
        let layout = typeSize.isAccessibilitySize ? AnyLayout(VStackLayout(alignment: .leading)) : AnyLayout(HStackLayout())
        layout {
            metric(LoxisL10n.tr("watch.sync.metric_total"), total)
            metric(LoxisL10n.tr("watch.sync.metric_updated"), updated)
            metric(LoxisL10n.tr("watch.sync.metric_deleted"), deleted)
        }
    }

    private func metric(_ title: String, _ value: Int) -> some View {
        VStack(alignment: .leading, spacing: 3) {
            let number = Text(value, format: .number).font(.title3.weight(.semibold)).monospacedDigit()
            if #available(iOS 17, *), !reduceMotion {
                number.contentTransition(.numericText(value: Double(value)))
                    .animation(.easeOut(duration: 0.27), value: value)
            } else {
                number
            }
            Text(title).font(.caption).foregroundStyle(.secondary)
        }
        .frame(maxWidth: .infinity, alignment: .leading)
        .accessibilityElement(children: .combine)
    }
}
