import Charts
import MapKit
import SwiftUI
import UIKit
import UniformTypeIdentifiers
import CoreTransferable

// MARK: - Dashboard Summary Card

struct WorkoutSummaryCard: View {
    let records: [HealthRecord]

    @Environment(\.accessibilityReduceMotion) private var reduceMotion

    private var workouts: [WorkoutSessionSummary] {
        records
            .filter { $0.kind == "workoutSessionV1" }
            .compactMap(WorkoutSessionSummary.parse)
            .sorted { $0.endDate > $1.endDate }
    }

    var body: some View {
        VStack(alignment: .leading, spacing: 10) {
            HStack {
                Text(LoxisL10n.tr("health.workout.title"))
                    .font(.title3.bold())
                Spacer()
                if !workouts.isEmpty {
                    NavigationLink(value: HealthRoute.workoutList) {
                        Text(LoxisL10n.tr("health.workout.recent"))
                            .font(.subheadline.weight(.medium))
                    }
                }
            }

            if let latest = workouts.first {
                NavigationLink(value: HealthRoute.workoutDetail(id: latest.id)) {
                    latestWorkoutContent(latest)
                        .healthCard(tint: .teal)
                }
                .buttonStyle(HealthCardPressStyle(reduceMotion: reduceMotion))
            } else {
                HStack(spacing: 14) {
                    ZStack {
                        Circle().fill(Color.teal.opacity(0.12))
                        Image(systemName: "figure.run")
                            .font(.title3.weight(.semibold))
                            .foregroundStyle(.teal)
                    }
                    .frame(width: 48, height: 48)
                    VStack(alignment: .leading, spacing: 3) {
                        Text(LoxisL10n.tr("health.workout.title"))
                            .font(.headline)
                        Text(LoxisL10n.tr("health.workout.empty"))
                            .font(.subheadline)
                            .foregroundStyle(.secondary)
                    }
                    Spacer(minLength: 0)
                }
                .healthCard(tint: .teal)
            }
        }
    }

    private func latestWorkoutContent(_ workout: WorkoutSessionSummary) -> some View {
        VStack(alignment: .leading, spacing: 12) {
            HStack(spacing: 14) {
                ZStack {
                    Circle().fill(Color.teal.opacity(0.14))
                    Image(systemName: workout.mode.sfSymbol)
                        .font(.title3.weight(.semibold))
                        .foregroundStyle(.teal)
                }
                .frame(width: 48, height: 48)

                VStack(alignment: .leading, spacing: 3) {
                    Text(LoxisL10n.tr(workout.mode.localizationKey))
                        .font(.headline)
                        .foregroundStyle(.primary)
                    Text(workout.startDate.formatted(date: .abbreviated, time: .shortened))
                        .font(.caption)
                        .foregroundStyle(.secondary)
                }

                Spacer(minLength: 0)

                Image(systemName: "chevron.right")
                    .font(.caption.weight(.bold))
                    .foregroundStyle(.tertiary)
            }

            HStack(spacing: 10) {
                metricPill(icon: "timer", text: WorkoutFormat.duration(for: workout))
                if let distance = workout.distanceMeters, distance > 0 {
                    metricPill(icon: "map", text: WorkoutFormat.distance(distance))
                }
                if let hr = workout.avgHrBpm {
                    metricPill(icon: "heart.fill", text: "\(Int(hr.rounded())) bpm")
                }
                if let elev = workout.elevationGainMeters, elev > 0 {
                    metricPill(icon: "arrow.up.right", text: "\(Int(elev.rounded())) m")
                }
            }
        }
    }

    private func metricPill(icon: String, text: String) -> some View {
        HStack(spacing: 4) {
            Image(systemName: icon)
                .font(.caption2.weight(.semibold))
                .foregroundStyle(.teal)
            Text(text)
                .font(.caption.weight(.medium))
                .monospacedDigit()
                .lineLimit(1)
        }
        .padding(.horizontal, 8)
        .padding(.vertical, 5)
        .background(Color.teal.opacity(0.10), in: Capsule())
    }
}

// MARK: - Workout List View

struct WorkoutListView: View {
    let records: [HealthRecord]

    private enum ChartMetric: String, CaseIterable, Identifiable {
        case minutes
        case distance

        var id: String { rawValue }
    }

    @State private var chartMetric: ChartMetric = .minutes

    private var workouts: [WorkoutSessionSummary] {
        records
            .filter { $0.kind == "workoutSessionV1" }
            .compactMap(WorkoutSessionSummary.parse)
            .sorted { $0.endDate > $1.endDate }
    }

    private struct DailyBucket: Identifiable {
        let day: Date
        let minutes: Double?
        let distanceKm: Double
        var id: Date { day }
    }

    private var weeklyBuckets: [DailyBucket] {
        let calendar = Calendar.current
        let today = calendar.startOfDay(for: Date())
        let days = (0..<7).compactMap { calendar.date(byAdding: .day, value: -$0, to: today) }.reversed()
        return days.map { day in
            let matching = workouts.filter { calendar.isDate($0.startDate, inSameDayAs: day) }
            let mins = WorkoutSessionSummary.totalPresentedDurationSec(matching).map { $0 / 60.0 }
            let km = matching.reduce(0.0) { $0 + ($1.distanceMeters ?? 0) / 1_000.0 }
            return DailyBucket(day: day, minutes: mins, distanceKm: km)
        }
    }

    var body: some View {
        List {
            if !workouts.isEmpty {
                Section {
                    VStack(alignment: .leading, spacing: 12) {
                        Picker("", selection: $chartMetric) {
                            Text(LoxisL10n.tr("health.workout.duration")).tag(ChartMetric.minutes)
                            Text(LoxisL10n.tr("health.workout.distance")).tag(ChartMetric.distance)
                        }
                        .pickerStyle(.segmented)

                        Chart(weeklyBuckets) { bucket in
                            if let amount = (chartMetric == .minutes ? bucket.minutes : bucket.distanceKm) {
                                BarMark(
                                    x: .value("Day", bucket.day, unit: .day),
                                    y: .value(chartMetric == .minutes ? "Minutes" : "km", amount)
                                )
                                .foregroundStyle(Color.teal.gradient)
                                .cornerRadius(4)
                            }
                        }
                        .chartXAxis {
                            AxisMarks(values: .stride(by: .day)) { value in
                                AxisValueLabel(format: .dateTime.weekday(.narrow))
                            }
                        }
                        .frame(height: 150)
                    }
                    .padding(.vertical, 6)
                } header: {
                    Text(LoxisL10n.tr("health.workout.recent"))
                }
            }

            Section {
                if workouts.isEmpty {
                    Text(LoxisL10n.tr("health.workout.empty"))
                        .foregroundStyle(.secondary)
                } else {
                    ForEach(workouts) { workout in
                        NavigationLink(value: HealthRoute.workoutDetail(id: workout.id)) {
                            WorkoutListRow(workout: workout)
                        }
                    }
                }
            }
        }
        .listStyle(.insetGrouped)
        .workspaceForm()
        .navigationTitle(LoxisL10n.tr("health.workout.title"))
        .navigationBarTitleDisplayMode(.inline)
    }
}

private struct WorkoutListRow: View {
    let workout: WorkoutSessionSummary

    var body: some View {
        HStack(spacing: 12) {
            Image(systemName: workout.mode.sfSymbol)
                .font(.body.weight(.semibold))
                .foregroundStyle(.teal)
                .frame(width: 34, height: 34)
                .background(Color.teal.opacity(0.12), in: RoundedRectangle(cornerRadius: 9, style: .continuous))

            VStack(alignment: .leading, spacing: 2) {
                Text(LoxisL10n.tr(workout.mode.localizationKey))
                    .font(.body.weight(.medium))
                Text(workout.startDate.formatted(date: .abbreviated, time: .shortened))
                    .font(.caption)
                    .foregroundStyle(.secondary)
            }

            Spacer(minLength: 8)

            VStack(alignment: .trailing, spacing: 2) {
                Text(WorkoutFormat.duration(for: workout))
                    .font(.body.weight(.semibold))
                    .monospacedDigit()
                if let distance = workout.distanceMeters, distance > 0 {
                    Text(WorkoutFormat.distance(distance))
                        .font(.caption)
                        .foregroundStyle(.secondary)
                        .monospacedDigit()
                }
            }
        }
        .padding(.vertical, 2)
    }
}

// MARK: - Workout Detail View

@MainActor
struct WorkoutDetailView: View {
    let workoutID: String
    let initialSummary: WorkoutSessionSummary?
    var importedFromGoogle = false
    var googleNamespace: String? = nil
    @ObservedObject private var googleSettings = GoogleHealthSettingsModel.shared

    @Environment(\.dynamicTypeSize) private var typeSize
    @State private var loadedSummary: WorkoutSessionSummary?
    @State private var failed = false
    @State private var routeBusy = false
    @State private var routeMessage: String?

    private var accountVisible: Bool {
        !importedFromGoogle || (googleNamespace != nil && googleNamespace == googleSettings.verifiedNamespace)
    }
    private func accountStillVerified() -> Bool {
        !importedFromGoogle || googleSettings.isCurrentNamespace(googleNamespace)
    }
    private var summary: WorkoutSessionSummary? {
        guard accountVisible else { return nil }
        return loadedSummary ?? initialSummary
    }
    private var workoutLoadID: String {
        importedFromGoogle ? workoutID + ":" + (googleSettings.verifiedNamespace ?? "-") : workoutID
    }

    private var metricColumns: [GridItem] {
        Array(repeating: GridItem(.flexible(), spacing: 12), count: typeSize.isAccessibilitySize ? 1 : 2)
    }

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: WorkspaceStyle.gap) {
                if let summary {
                    headerCard(summary)
                    if importedFromGoogle {
                        Label(LoxisL10n.tr("health.google.source"), systemImage: "icloud")
                            .font(.footnote).foregroundStyle(.secondary)
                    }
                    WorkoutRouteMapView(route: summary.route)
                    if !summary.route.isEmpty, summary.source == "wear", !importedFromGoogle {
                        let version = HealthPhoneSync.shared.dashboardSnapshotVersion
                        ShareLink(item: WorkoutGPXShare(id: summary.id, version: version),
                                  preview: SharePreview("Workout.gpx")) {
                            Label(LoxisL10n.tr("health.workout.gpx.share"), systemImage: "square.and.arrow.up")
                        }
                        if summary.route.allSatisfy({ $0.fixTime != nil && $0.horizontalAccuracy != nil && $0.segmentID != nil }) {
                            Button {
                                guard !routeBusy else { return }
                                routeBusy = true; routeMessage = nil
                                Task {
                                    defer { routeBusy = false }
                                    do {
                                        try await HealthKitManager().saveRoute(for: summary.id, version: version)
                                        routeMessage = "health.workout.route.saved"
                                    } catch { routeMessage = "health.workout.route.unavailable" }
                                }
                            } label: { Label(LoxisL10n.tr("health.workout.route.apple"), systemImage: "heart") }
                            .disabled(routeBusy)
                            if let routeMessage { Text(LoxisL10n.tr(routeMessage)).font(.footnote) }
                        }
                    }
                    if let estimate = WorkoutFitnessEstimate.vo2Max(summary) {
                        LabeledContent(LoxisL10n.tr("health.workout.fitness.vo2"), value: "\(Int(estimate.rounded())) mL/kg/min")
                    }
                    if let hours = WorkoutFitnessEstimate.recoveryHours(summary) {
                        LabeledContent(LoxisL10n.tr("health.workout.fitness.recovery"), value: "\(hours) " + LoxisL10n.tr("health.workout.fitness.hours"))
                    }
                    metricsGrid(summary)
                    if summary.zones.totalSec > 0 {
                        WorkoutHRZonesBar(zones: summary.zones)
                    }
                    if !summary.splits.isEmpty {
                        WorkoutSplitsSection(splits: summary.splits)
                    }
                } else if failed || !accountVisible {
                    Text(LoxisL10n.tr("health.workout.unavailable"))
                        .font(.subheadline)
                        .foregroundStyle(.secondary)
                        .frame(maxWidth: .infinity, alignment: .leading)
                        .healthCard(tint: .teal)
                } else {
                    ProgressView()
                        .frame(maxWidth: .infinity, minHeight: 160)
                }
            }
            .padding(.horizontal, WorkspaceStyle.inset)
            .padding(.vertical, WorkspaceStyle.gap)
        }
        .background(Color(uiColor: .systemGroupedBackground).ignoresSafeArea())
        .softTopScrollEdge()
        .safeAreaInset(edge: .bottom) {
            if let summary {
                bottomSummaryBar(summary)
            }
        }
        .navigationTitle(summary.map { LoxisL10n.tr($0.mode.localizationKey) } ?? LoxisL10n.tr("health.workout.title"))
        .navigationBarTitleDisplayMode(.inline)
        .task(id: workoutLoadID) {
            loadedSummary = nil
            failed = false
            guard accountVisible, accountStillVerified() else { return }
            let id = workoutID
            let imported = importedFromGoogle
            let owner = googleNamespace
            let hydrated: WorkoutSessionSummary? = await Task.detached(priority: .userInitiated) {
                guard let record = try? HealthPhoneSync.shared.record(id: id) else { return nil }
                if imported {
                    guard let owner, record.source == "googleHealth", record.googleAccountNamespace == owner else { return nil }
                } else if record.source == "googleHealth" { return nil }
                return WorkoutSessionSummary.parse(record)
            }.value
            if !Task.isCancelled, accountStillVerified() {
                if let hydrated {
                    loadedSummary = hydrated
                } else if initialSummary == nil {
                    failed = true
                }
            }
        }
        .onChange(of: googleSettings.verifiedNamespace) { _ in
            if importedFromGoogle && !accountVisible { loadedSummary = nil }
        }
    }

    private func headerCard(_ summary: WorkoutSessionSummary) -> some View {
        HStack(spacing: 14) {
            ZStack {
                Circle().fill(Color.teal.opacity(0.14))
                Image(systemName: summary.mode.sfSymbol)
                    .font(.title2.weight(.semibold))
                    .foregroundStyle(.teal)
            }
            .frame(width: 52, height: 52)

            VStack(alignment: .leading, spacing: 3) {
                Text(LoxisL10n.tr(summary.mode.localizationKey))
                    .font(.headline)
                Text(summary.startDate.formatted(date: .long, time: .shortened))
                    .font(.subheadline)
                    .foregroundStyle(.secondary)
            }
            Spacer(minLength: 0)
        }
        .healthCard(tint: .teal)
    }

    private func metricsGrid(_ summary: WorkoutSessionSummary) -> some View {
        LazyVGrid(columns: metricColumns, spacing: 12) {
            metricTile(title: LoxisL10n.tr(summary.source == "appleHealthImport" ? "health.workout.active_duration" : "health.workout.duration"),
                       value: WorkoutFormat.duration(for: summary), tint: .teal)
            if let distance = summary.distanceMeters, distance > 0 {
                metricTile(title: LoxisL10n.tr("health.workout.distance"), value: WorkoutFormat.distance(distance), tint: .blue)
            }
            if summary.mode == .cycle, let speed = summary.averageSpeedKmh {
                metricTile(title: LoxisL10n.tr("health.workout.speed"), value: String(format: "%.1f km/h", speed), tint: .indigo)
            } else if let pace = summary.paceSecondsPerKm {
                metricTile(title: LoxisL10n.tr("health.workout.pace"), value: WorkoutFormat.pace(pace), tint: .indigo)
            }
            if let avgHr = summary.avgHrBpm {
                metricTile(title: LoxisL10n.tr("health.workout.avg_hr"), value: "\(Int(avgHr.rounded())) bpm", tint: .red)
            }
            if let maxHr = summary.maxHrBpm {
                metricTile(title: LoxisL10n.tr("health.workout.max_hr"), value: "\(Int(maxHr.rounded())) bpm", tint: .pink)
            }
            if let elev = summary.elevationGainMeters {
                metricTile(title: Self.tileTitle("health.workout.elevation_gain"), value: "\(Int(elev.rounded())) m", tint: .green)
            }
            if let kcal = summary.caloriesKcal {
                metricTile(title: LoxisL10n.tr("health.workout.calories"), value: "\(Int(kcal.rounded())) kcal", tint: .orange)
            }
            if let steps = summary.steps, steps > 0 {
                metricTile(title: LoxisL10n.tr("health.workout.steps"), value: steps.formatted(), tint: .orange)
            }
            if let sweat = summary.sweatLossMl {
                metricTile(title: Self.tileTitle("health.workout.sweat_loss"), value: "\(Int(sweat.rounded())) mL", tint: .cyan)
            }
        }
    }

    /// Strips the ": %@" suffix from summary localization keys so metric tiles keep a clean label above the value.
    private static func tileTitle(_ key: String) -> String {
        LoxisL10n.tr(key, "")
            .trimmingCharacters(in: CharacterSet.whitespaces.union(CharacterSet(charactersIn: ":")))
    }

    private func metricTile(title: String, value: String, tint: Color) -> some View {
        VStack(alignment: .leading, spacing: 4) {
            Text(title)
                .font(.caption.weight(.medium))
                .foregroundStyle(.secondary)
            Text(value)
                .font(.title3.weight(.semibold))
                .monospacedDigit()
                .foregroundStyle(.primary)
                .lineLimit(1)
                .minimumScaleFactor(0.8)
        }
        .frame(maxWidth: .infinity, alignment: .leading)
        .healthCard(tint: tint)
        .accessibilityElement(children: .combine)
    }

    @ViewBuilder
    private func bottomSummaryBar(_ summary: WorkoutSessionSummary) -> some View {
        #if compiler(>=6.2)
        if #available(iOS 26, *) {
            GlassEffectContainer(spacing: 12) {
                HStack(spacing: 12) {
                    bottomBarContent(summary)
                        .padding(.horizontal, 16)
                        .padding(.vertical, 10)
                        .glassEffect(.regular, in: .capsule)

                    NavigationLink(value: HealthRoute.workoutList) {
                        Label(LoxisL10n.tr("health.workout.recent"), systemImage: "list.bullet")
                            .font(.subheadline.weight(.semibold))
                    }
                    .buttonStyle(.glass)
                    .buttonBorderShape(.capsule)
                }
                .padding(.horizontal)
                .padding(.bottom, 8)
            }
        } else {
            fallbackBottomBar(summary)
        }
        #else
        fallbackBottomBar(summary)
        #endif
    }

    private func fallbackBottomBar(_ summary: WorkoutSessionSummary) -> some View {
        HStack(spacing: 12) {
            bottomBarContent(summary)
                .padding(.horizontal, 16)
                .padding(.vertical, 10)
                .background(.ultraThinMaterial, in: Capsule())
                .overlay(Capsule().strokeBorder(Color.primary.opacity(0.08), lineWidth: 0.5))

            NavigationLink(value: HealthRoute.workoutList) {
                Label(LoxisL10n.tr("health.workout.recent"), systemImage: "list.bullet")
                    .font(.subheadline.weight(.semibold))
            }
            .buttonStyle(.bordered)
            .buttonBorderShape(.capsule)
        }
        .padding(.horizontal)
        .padding(.bottom, 8)
    }

    private func bottomBarContent(_ summary: WorkoutSessionSummary) -> some View {
        HStack(spacing: 10) {
            Image(systemName: summary.mode.sfSymbol)
                .foregroundStyle(.teal)
            Text(WorkoutFormat.duration(for: summary))
                .font(.subheadline.weight(.semibold))
                .monospacedDigit()
            if let dist = summary.distanceMeters, dist > 0 {
                Text("·")
                    .foregroundStyle(.secondary)
                Text(WorkoutFormat.distance(dist))
                    .font(.subheadline.weight(.medium))
                    .monospacedDigit()
            }
        }
    }
}

private struct WorkoutGPXShare: Transferable {
    let id: String
    let version: HealthDashboardSnapshotVersion
    static var transferRepresentation: some TransferRepresentation {
        DataRepresentation(exportedContentType: UTType(filenameExtension: "gpx", conformingTo: .xml) ?? .xml) { item in
            let sync = HealthPhoneSync.shared
            guard sync.isCurrentDashboardSnapshot(item.version),
                  let record = try sync.record(id: item.id), record.source == "wear",
                  let workout = WorkoutSessionSummary.parse(record),
                  let data = WorkoutGPXExporter.data(for: workout),
                  sync.isCurrentDashboardSnapshot(item.version) else { throw CocoaError(.fileReadNoSuchFile) }
            return data
        }.suggestedFileName("Workout.gpx")
    }
}

// MARK: - Route Map View (iOS 16+ MKMapView)

struct WorkoutRouteMapView: View {
    let route: [WorkoutRoutePoint]

    var body: some View {
        VStack(alignment: .leading, spacing: 10) {
            Text(LoxisL10n.tr("health.workout.route"))
                .font(.headline)

            if route.count >= 2 {
                WorkoutPolylineMapRepresentable(route: route)
                    .frame(height: 210)
                    .clipShape(RoundedRectangle(cornerRadius: 16, style: .continuous))
                    .overlay(
                        RoundedRectangle(cornerRadius: 16, style: .continuous)
                            .strokeBorder(Color.primary.opacity(0.08), lineWidth: 0.75)
                    )
            } else {
                HStack(spacing: 12) {
                    Image(systemName: "map")
                        .font(.title3)
                        .foregroundStyle(.secondary)
                    Text(LoxisL10n.tr("health.workout.unavailable"))
                        .font(.subheadline)
                        .foregroundStyle(.secondary)
                    Spacer(minLength: 0)
                }
                .healthCard()
            }
        }
    }
}

private struct WorkoutPolylineMapRepresentable: UIViewRepresentable {
    let route: [WorkoutRoutePoint]

    func makeCoordinator() -> Coordinator {
        Coordinator()
    }

    func makeUIView(context: Context) -> MKMapView {
        let mapView = MKMapView()
        mapView.delegate = context.coordinator
        mapView.mapType = .mutedStandard
        mapView.showsCompass = false
        mapView.isPitchEnabled = false
        mapView.isRotateEnabled = false
        return mapView
    }

    func updateUIView(_ mapView: MKMapView, context: Context) {
        mapView.removeOverlays(mapView.overlays)
        var segments: [[CLLocationCoordinate2D]] = []
        var previous: Int?
        for p in route {
            if segments.isEmpty || p.segmentID != previous { segments.append([]) }
            segments[segments.count - 1].append(.init(latitude: p.latitude, longitude: p.longitude))
            previous = p.segmentID
        }
        var bounds = MKMapRect.null
        for coords in segments where coords.count >= 2 {
            let line = MKPolyline(coordinates: coords, count: coords.count)
            mapView.addOverlay(line); bounds = bounds.union(line.boundingMapRect)
        }
        guard !bounds.isNull else { return }
        let padding = UIEdgeInsets(top: 28, left: 28, bottom: 28, right: 28)
        mapView.setVisibleMapRect(bounds, edgePadding: padding, animated: false)
    }

    final class Coordinator: NSObject, MKMapViewDelegate {
        func mapView(_ mapView: MKMapView, rendererFor overlay: MKOverlay) -> MKOverlayRenderer {
            guard let polyline = overlay as? MKPolyline else {
                return MKOverlayRenderer(overlay: overlay)
            }
            let renderer = MKPolylineRenderer(polyline: polyline)
            renderer.strokeColor = UIColor.systemTeal
            renderer.lineWidth = 4
            renderer.lineCap = .round
            renderer.lineJoin = .round
            return renderer
        }
    }
}

// MARK: - HR Zones Bar

struct WorkoutHRZonesBar: View {
    let zones: WorkoutHeartRateZones

    private var entries: [(label: String, seconds: Double, fraction: Double, color: Color)] {
        let seconds = [zones.zone1Sec, zones.zone2Sec, zones.zone3Sec, zones.zone4Sec, zones.zone5Sec]
        let fracs = zones.fractions
        let colors: [Color] = [.gray, .blue, .green, .orange, .red]
        return (0..<5).map { idx in
            ("Z\(idx + 1)", seconds[idx], fracs[idx], colors[idx])
        }
    }

    var body: some View {
        VStack(alignment: .leading, spacing: 12) {
            Text(LoxisL10n.tr("health.workout.hr_zones"))
                .font(.headline)

            GeometryReader { geo in
                let totalWidth = max(1, geo.size.width)
                HStack(spacing: 2) {
                    ForEach(entries, id: \.label) { entry in
                        if entry.fraction > 0 {
                            RoundedRectangle(cornerRadius: 4, style: .continuous)
                                .fill(entry.color)
                                .frame(width: max(4, totalWidth * entry.fraction))
                        }
                    }
                }
            }
            .frame(height: 12)
            .clipShape(Capsule())

            VStack(spacing: 6) {
                ForEach(entries, id: \.label) { entry in
                    HStack(spacing: 8) {
                        Circle()
                            .fill(entry.color)
                            .frame(width: 8, height: 8)
                        Text(entry.label)
                            .font(.caption.weight(.semibold))
                            .monospacedDigit()
                        Spacer()
                        Text(WorkoutFormat.duration(entry.seconds))
                            .font(.caption)
                            .foregroundStyle(.secondary)
                            .monospacedDigit()
                    }
                }
            }
        }
        .healthCard()
    }
}

// MARK: - Splits Section

struct WorkoutSplitsSection: View {
    let splits: [WorkoutSplit]

    var body: some View {
        VStack(alignment: .leading, spacing: 10) {
            Text(LoxisL10n.tr("health.workout.splits"))
                .font(.headline)

            VStack(spacing: 0) {
                ForEach(Array(splits.enumerated()), id: \.element.id) { index, split in
                    if index > 0 { Divider() }
                    HStack(spacing: 12) {
                        Text("\(split.km) km")
                            .font(.subheadline.weight(.semibold))
                            .monospacedDigit()
                            .frame(width: 52, alignment: .leading)

                        Text(WorkoutFormat.duration(split.durationSec))
                            .font(.subheadline)
                            .monospacedDigit()

                        Spacer(minLength: 8)

                        if let hr = split.avgHrBpm {
                            Text("\(Int(hr.rounded())) bpm")
                                .font(.caption)
                                .foregroundStyle(.secondary)
                                .monospacedDigit()
                        }

                        if let elev = split.elevationDeltaM {
                            let sign = elev >= 0 ? "+" : ""
                            Text("\(sign)\(Int(elev.rounded())) m")
                                .font(.caption)
                                .foregroundStyle(.secondary)
                                .monospacedDigit()
                                .frame(width: 54, alignment: .trailing)
                        }
                    }
                    .padding(.vertical, 9)
                }
            }
            .healthCard()
        }
    }
}

// MARK: - Formatting

private enum WorkoutFormat {
    static func duration(for summary: WorkoutSessionSummary) -> String {
        summary.presentedDurationSec.map { duration($0) } ?? LoxisL10n.tr("health.workout.unavailable")
    }

    static func duration(_ seconds: Double) -> String {
        let total = max(0, Int(seconds.rounded()))
        let h = total / 3_600
        let m = (total % 3_600) / 60
        let s = total % 60
        if h > 0 {
            return String(format: "%d:%02d:%02d", h, m, s)
        }
        return String(format: "%d:%02d", m, s)
    }

    static func distance(_ meters: Double) -> String {
        if meters >= 1_000 {
            return String(format: "%.2f km", meters / 1_000.0)
        }
        return "\(Int(meters.rounded())) m"
    }

    static func pace(_ secondsPerKm: Double) -> String {
        let total = max(0, Int(secondsPerKm.rounded()))
        let m = total / 60
        let s = total % 60
        return String(format: "%d:%02d /km", m, s)
    }
}
