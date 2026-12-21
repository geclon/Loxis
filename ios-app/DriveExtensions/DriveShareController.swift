import UIKit
import UniformTypeIdentifiers

@MainActor
final class DriveShareController: UIViewController, UITableViewDataSource, UITableViewDelegate {
    private enum Route { case bluetooth, wifi }
    private enum Phase { case idle, loading, working, failed, queued, delivered }
    private let table = UITableView(frame: .zero, style: .insetGrouped)
    private let bar = UINavigationBar()
    private let nav = UINavigationItem(title: "L Drop")
    private let action = UIButton(type: .system)
    private let meter = UIProgressView(progressViewStyle: .default)
    private let meterLabel = UILabel()
    private let feedback = UIStackView()
    private let receipt = UIImageView(image: UIImage(systemName: "checkmark.circle.fill"))
    private var route: Route = .bluetooth
    private var phase: Phase = .idle
    private var message = ""
    private var paired: DriveBluetoothOutbox.Target?
    private var folders: [(name: String, path: String)] = []
    private var history: [(name: String, path: String)] = []
    private var attachments: [NSItemProvider] = []
    private var work: Task<Void, Never>?
    private var deviceID: String?
    private var completed = 0
    private var staged: (url: URL, name: String, transferID: String)?
    // Direct folder browsing needs an already authenticated Wi-Fi session. A fresh
    // explicit user tap can instead request a paired host handoff to LoxisDrop.
    private var queuedWiFiFallback = false
    private var browseFailed = false
    private var closed = false
    private var preferredDirectRoute = false

    override func viewDidLoad() {
        super.viewDidLoad()
        view.backgroundColor = .systemGroupedBackground
        preferredContentSize = CGSize(width: 460, height: 530)
        bar.prefersLargeTitles = false
        nav.largeTitleDisplayMode = .never
        nav.title = "L Drop"
        let look = UINavigationBarAppearance()
        look.configureWithOpaqueBackground()
        look.backgroundColor = .systemGroupedBackground
        look.shadowColor = .clear
        bar.standardAppearance = look
        bar.scrollEdgeAppearance = look
        bar.items = [nav]
        table.dataSource = self
        table.delegate = self
        table.rowHeight = UITableView.automaticDimension
        table.estimatedRowHeight = 60
        table.backgroundColor = .systemGroupedBackground
        action.addTarget(self, action: #selector(performAction), for: .touchUpInside)
        meterLabel.font = .preferredFont(forTextStyle: .footnote)
        meterLabel.adjustsFontForContentSizeCategory = true
        meterLabel.numberOfLines = 0
        meterLabel.textAlignment = .center
        meterLabel.textColor = .secondaryLabel
        meter.isAccessibilityElement = false // The label speaks the item, phase and percentage.
        receipt.tintColor = .systemGreen
        receipt.contentMode = .scaleAspectFit
        receipt.isAccessibilityElement = false
        receipt.preferredSymbolConfiguration = UIImage.SymbolConfiguration(pointSize: 31, weight: .medium)
        feedback.axis = .vertical
        feedback.spacing = 6
        [receipt, meterLabel, meter].forEach { feedback.addArrangedSubview($0) }
        [bar, table, feedback, action].forEach { $0.translatesAutoresizingMaskIntoConstraints = false; view.addSubview($0) }
        let g = view.safeAreaLayoutGuide
        NSLayoutConstraint.activate([
            bar.topAnchor.constraint(equalTo: g.topAnchor), bar.leadingAnchor.constraint(equalTo: g.leadingAnchor),
            bar.trailingAnchor.constraint(equalTo: g.trailingAnchor),
            table.topAnchor.constraint(equalTo: bar.bottomAnchor), table.leadingAnchor.constraint(equalTo: g.leadingAnchor),
            table.trailingAnchor.constraint(equalTo: g.trailingAnchor), table.bottomAnchor.constraint(equalTo: feedback.topAnchor, constant: -4),
            feedback.leadingAnchor.constraint(equalTo: action.leadingAnchor),
            feedback.trailingAnchor.constraint(equalTo: action.trailingAnchor),
            feedback.bottomAnchor.constraint(equalTo: action.topAnchor, constant: -8),
            action.leadingAnchor.constraint(equalTo: g.leadingAnchor, constant: 20), action.trailingAnchor.constraint(equalTo: g.trailingAnchor, constant: -20),
            action.bottomAnchor.constraint(equalTo: g.bottomAnchor, constant: -12), action.heightAnchor.constraint(greaterThanOrEqualToConstant: 48)
        ])
        attachments = (extensionContext?.inputItems as? [NSExtensionItem] ?? []).flatMap { $0.attachments ?? [] }
        if let target = try? DriveBluetoothOutbox.target(),
           let direct = try? DriveExtensionSession.active(), direct.deviceID == target.deviceID {
            preferredDirectRoute = true
            route = .wifi  // Probe before enabling Send. Never change route during delivery.
        }
        loadDestination()
    }

    private var terminal: Bool { phase == .queued || phase == .delivered }
    private var validCount: Bool { (1...10).contains(attachments.count) }
    private var locked: Bool { phase == .working || phase == .queued || phase == .delivered || completed > 0 || staged != nil }

    private func render() {
        nav.leftBarButtonItem = route == .wifi && !history.isEmpty && !locked
            ? UIBarButtonItem(image: UIImage(systemName: "chevron.backward"), style: .plain, target: self, action: #selector(up)) : nil
        nav.leftBarButtonItem?.accessibilityLabel = LoxisL10n.tr("drive.parent")
        nav.rightBarButtonItem = terminal ? nil :
            UIBarButtonItem(barButtonSystemItem: .close, target: self, action: #selector(close))
        receipt.isHidden = phase != .delivered
        if phase != .working { meter.isHidden = true }
        meterLabel.isHidden = phase != .working
        feedback.isHidden = phase != .working && phase != .delivered
        let caption: String
        let icon: String
        if terminal { caption = LoxisL10n.tr("common.done"); icon = phase == .delivered ? "checkmark" : "tray.full" }
        else if phase == .working { caption = LoxisL10n.tr(route == .bluetooth || queuedWiFiFallback ? "share.ui.prepare" : "share.ui.send"); icon = "hourglass" }
        else if phase == .loading { caption = LoxisL10n.tr("share.ui.browse"); icon = "hourglass" }
        else if phase == .failed { caption = LoxisL10n.tr(completed > 0 ? "share.ui.remaining" : "common.retry"); icon = "arrow.clockwise" }
        else if queuedWiFiFallback || route == .bluetooth { caption = LoxisL10n.tr(queuedWiFiFallback ? "share.ui.queue_wifi" : "share.ui.queue_bt"); icon = "tray.and.arrow.down.fill" }
        else { caption = LoxisL10n.tr(history.isEmpty ? "share.ui.root" : "share.ui.here"); icon = "arrow.up.circle.fill" }
        var c = UIButton.Configuration.filled()
        c.title = caption
        c.titleLineBreakMode = .byWordWrapping
        c.titleAlignment = .center
        c.image = UIImage(systemName: icon)
        c.showsActivityIndicator = phase == .working || phase == .loading
        c.imagePadding = 8
        c.cornerStyle = .capsule
        c.buttonSize = .large
        action.configuration = c
        action.isEnabled = !closed && validCount && phase != .working && phase != .loading
            && (terminal || queuedWiFiFallback || browseFailed || (route == .bluetooth ? paired != nil : deviceID != nil))
        table.reloadData()
        if phase == .failed || terminal {
            table.scrollToRow(at: IndexPath(row: 0, section: terminal ? 1 : 2), at: .none, animated: false)
        }
    }

    private func failureMessage(_ error: Error, queuing: Bool) -> String {
        if let failure = error as? DriveBluetoothOutbox.Failure {
            switch failure {
            case .notConfigured: return LoxisL10n.tr("share.ui.connect")
            case .invalidSelection: return LoxisL10n.tr("share.ui.selection")
            case .full: return LoxisL10n.tr("share.ui.full")
            case .busy: return LoxisL10n.tr("share.ui.busy")
            case .changed: return LoxisL10n.tr("share.status.connection_changed")
            }
        }
        if let failure = error as? WatchFSError, case .invalidLocalFile = failure {
            return LoxisL10n.tr("share.ui.read")
        }
        if let failure = error as? CocoaError,
           [CocoaError.Code.fileReadNoSuchFile, .fileReadNoPermission, .fileReadUnknown].contains(failure.code) {
            return LoxisL10n.tr("share.ui.read")
        }
        return queuing ? LoxisL10n.tr("share.ui.queue_failed", error.localizedDescription)
            : error.localizedDescription
    }

    private func notice(_ text: String, _ next: Phase) {
        message = text
        phase = next
        meter.isHidden = true
        meter.setProgress(0, animated: false)
        meterLabel.text = next == .working ? text : nil
        render()
        if next == .delivered {
            receipt.transform = .identity
            if !UIAccessibility.isReduceMotionEnabled {
                receipt.transform = CGAffineTransform(scaleX: 0.76, y: 0.76)
                UIView.animate(withDuration: 0.36, delay: 0, usingSpringWithDamping: 0.76,
                               initialSpringVelocity: 0, options: [.beginFromCurrentState, .allowUserInteraction],
                               animations: { self.receipt.transform = .identity }, completion: nil)
            }
            UINotificationFeedbackGenerator().notificationOccurred(.success)
        }
        if next == .failed || next == .queued || next == .delivered {
            UIAccessibility.post(notification: .announcement, argument: text)
        }
    }

    /// Progress is the watch's acknowledged offset for this file, not bytes read locally.
    private func updateMeter(_ update: WatchFSTransferUpdate, item: Int) {
        guard !closed, phase == .working, route == .wifi else { return }
        let prefix = LoxisL10n.tr("share.ui.progress", item, attachments.count)
        guard update.totalSize != 0 else {
            meter.isHidden = true
            meterLabel.text = prefix + " · " + LoxisL10n.tr("share.banner.confirming")
            return
        }
        let fraction = min(1.0, Double(update.bytesTransferred) / Double(update.totalSize))
        meter.isHidden = false
        meter.setProgress(Float(fraction), animated: !UIAccessibility.isReduceMotionEnabled)
        meterLabel.text = fraction == 1 && !update.isVerified
            ? prefix + " · " + LoxisL10n.tr("share.banner.confirming") : "\(prefix) · \(Int(fraction * 100))%"
    }

    private static let bluetoothIcon: UIImage = {
        let format = UIGraphicsImageRendererFormat.preferred()
        let image = UIGraphicsImageRenderer(size: CGSize(width: 24, height: 24), format: format).image { context in
            let p = UIBezierPath()
            p.move(to: CGPoint(x: 6.5, y: 6.7))
            p.addLine(to: CGPoint(x: 17.8, y: 17.3))
            p.addLine(to: CGPoint(x: 11.5, y: 22))
            p.addLine(to: CGPoint(x: 11.5, y: 2))
            p.addLine(to: CGPoint(x: 17.8, y: 6.7))
            p.addLine(to: CGPoint(x: 6.5, y: 17.3))
            p.lineWidth = 2.1; p.lineCapStyle = .round; p.lineJoinStyle = .round
            context.cgContext.setStrokeColor(UIColor.black.cgColor)
            p.stroke()
        }
        return image.withRenderingMode(.alwaysTemplate)
    }()

    @objc private func close() {
        guard !closed else { return }
        closed = true
        work?.cancel()
        // A running operation owns its temporary files until it unwinds.
        if phase != .working { cleanStagedFile() }
        extensionContext?.cancelRequest(withError: CocoaError(.userCancelled))
    }

    @objc private func up() {
        guard !locked else { return }
        _ = history.popLast()
        loadDestination()
    }

    private func connection() async throws -> WatchFileManagerClient {
        let session = try DriveExtensionSession.active()
        let pairedTarget = try DriveBluetoothOutbox.target()
        guard pairedTarget.deviceID == session.deviceID else { throw WatchFSError.unauthorized }
        if let deviceID, deviceID != session.deviceID { throw WatchFSError.unauthorized }
        deviceID = session.deviceID
        return try await session.client()
    }

    private func loadDestination() {
        work?.cancel()
        folders = []
        queuedWiFiFallback = false
        browseFailed = false
        guard validCount else { notice(LoxisL10n.tr("share.ui.selection"), .failed); return }
        if route == .bluetooth {
            do {
                paired = try DriveBluetoothOutbox.target()
                notice(LoxisL10n.tr("share.ui.bt_hint"), .idle)
            } catch {
                paired = nil
                browseFailed = true
                notice(LoxisL10n.tr("share.ui.connect"), .failed)
            }
            return
        }
        notice(LoxisL10n.tr("share.ui.browse"), .loading)
        work = Task {
            do {
                let client = try await connection()
                let list: [(name: String, path: String)]
                if let current = history.last {
                    let listing = try await client.listDirectory(path: current.path)
                    list = listing.items.filter(\.isDirectory).map { ($0.name, $0.path) }
                } else {
                    let info = try await client.fetchInfo()
                    list = [("LoxisDrop", "@loxisdrop")] + (info.hasAllFilesAccess ? [(LoxisL10n.tr("ldrive.storage"), "")] : [])
                }
                try Task.checkCancellation()
                guard !closed else { return }
                preferredDirectRoute = false
                folders = list
                let hint = history.isEmpty ? "share.ui.destination_hint" : (list.isEmpty ? "share.ui.here" : "share.ui.folder")
                notice(LoxisL10n.tr(hint), .idle)
            } catch {
                guard !Task.isCancelled, !closed else { return }
                if preferredDirectRoute && history.isEmpty && !locked {
                    preferredDirectRoute = false
                    route = .bluetooth
                    deviceID = nil
                    loadDestination()
                    return
                }
                // Do not change a previously selected destination, replay a partial
                // direct upload, or attach the selection to a different watch.
                if history.isEmpty, staged == nil, completed == 0,
                   let target = try? DriveBluetoothOutbox.target(),
                   deviceID == nil || deviceID == target.deviceID {
                    paired = target
                    queuedWiFiFallback = true
                    notice(LoxisL10n.tr("share.ui.fallback", target.name), .idle)
                } else {
                    browseFailed = true
                    notice(LoxisL10n.tr("share.ui.browse_failed"), .failed)
                }
            }
        }
    }

    // Once queued or delivered, replace the transport choices with a single, readable receipt.
    private func sectionRole(_ section: Int) -> Int { terminal && section == 1 ? 2 : section }
    func numberOfSections(in tableView: UITableView) -> Int { terminal ? 2 : 3 }
    func tableView(_ tableView: UITableView, numberOfRowsInSection section: Int) -> Int {
        switch sectionRole(section) { case 0: return 1; case 1: return 2; default: return terminal ? 1 : 1 + folders.count }
    }

    func tableView(_ tableView: UITableView, titleForHeaderInSection section: Int) -> String? {
        switch sectionRole(section) {
        case 0: return nil
        case 1: return LoxisL10n.tr("share.ui.route")
        default: return terminal ? nil : LoxisL10n.tr("share.ui.destination")
        }
    }

    func tableView(_ tableView: UITableView, cellForRowAt indexPath: IndexPath) -> UITableViewCell {
        let cell = UITableViewCell(style: .subtitle, reuseIdentifier: nil)
        var content = UIListContentConfiguration.subtitleCell()
        let title: String
        var detail: String?
        let icon: String
        var customImage: UIImage?
        cell.selectionStyle = .none
        switch sectionRole(indexPath.section) {
        case 0:
            title = (attachments.count == 1 ? attachments.first?.suggestedName : nil)
                ?? LoxisL10n.tr("share.ui.items", attachments.count)
            if attachments.count > 1 { detail = attachments.prefix(2).compactMap(\.suggestedName).joined(separator: ", ") }
            icon = attachments.first?.hasItemConformingToTypeIdentifier(UTType.image.identifier) == true ? "photo" : "doc"
        case 1:
            let bt = indexPath.row == 0
            title = bt ? "Bluetooth" : "Wi-Fi"
            detail = LoxisL10n.tr(bt ? "share.ui.bt" : "share.ui.wifi")
            icon = "wifi"
            if bt { customImage = Self.bluetoothIcon }
            if bt == (route == .bluetooth) { cell.accessoryType = .checkmark; cell.accessibilityTraits.insert(.selected) }
            if !locked { cell.selectionStyle = .default; cell.accessibilityTraits.insert(.button) }
        default:
            if indexPath.row == 0 {
                switch phase {
                case .delivered: title = "L Drop"
                case .queued: title = LoxisL10n.tr("share.ui.wait")
                default:
                    title = route == .bluetooth ? (paired?.name ?? "Bluetooth")
                        : (history.last?.name ?? LoxisL10n.tr("share.ui.folders"))
                }
                detail = message
                icon = phase == .failed ? "exclamationmark.circle" : phase == .queued ? "tray.full" : phase == .delivered ? "checkmark.circle" : "folder"
            } else {
                title = folders[indexPath.row - 1].name
                icon = "folder"
                cell.accessoryType = .disclosureIndicator
                if !locked { cell.selectionStyle = .default; cell.accessibilityTraits.insert(.button) }
            }
        }
        content.text = title; content.secondaryText = detail; content.image = customImage ?? UIImage(systemName: icon)
        content.textProperties.numberOfLines = 0; content.secondaryTextProperties.numberOfLines = 0
        content.textProperties.adjustsFontForContentSizeCategory = true
        content.secondaryTextProperties.adjustsFontForContentSizeCategory = true
        content.imageProperties.tintColor = phase == .failed && indexPath.section == 2 && indexPath.row == 0 ? .systemRed : .systemBlue
        cell.contentConfiguration = content
        return cell
    }

    func tableView(_ tableView: UITableView, didSelectRowAt indexPath: IndexPath) {
        tableView.deselectRow(at: indexPath, animated: true)
        guard !locked else { return }
        if indexPath.section == 1 {
            let selected: Route = indexPath.row == 0 ? .bluetooth : .wifi
            guard route != selected else { return }
            preferredDirectRoute = false; route = selected; history = []; deviceID = nil; loadDestination()
        } else if indexPath.section == 2 && indexPath.row > 0 && route == .wifi {
            history.append(folders[indexPath.row - 1]); loadDestination()
        }
    }

    @objc private func performAction() {
        if phase == .queued || phase == .delivered {
            guard !closed else { return }
            closed = true
            work?.cancel() // stop watching the receipt, not the committed transfer
            extensionContext?.completeRequest(returningItems: nil)
        } else if browseFailed { loadDestination() }
        else if route == .bluetooth || queuedWiFiFallback { queueBluetooth() }
        else { uploadWiFi() }
    }

    private static func fileName(_ provider: NSItemProvider, _ url: URL) -> String {
        var name = (provider.suggestedName ?? url.lastPathComponent) as NSString
        if name.pathExtension.isEmpty && !url.pathExtension.isEmpty {
            name = (name.appendingPathExtension(url.pathExtension) ?? url.lastPathComponent) as NSString
        }
        return name.lastPathComponent
    }

    private func queueBluetooth() {
        guard let target = paired, validCount, phase != .working else { return }
        let transport: DriveBluetoothOutbox.Transport = route == .bluetooth ? .bluetooth : .wifi
        let label = transport == .bluetooth ? "Bluetooth" : "Wi-Fi"
        notice(LoxisL10n.tr("share.ui.prepare"), .working)
        work = Task {
            var local: [(url: URL, name: String)] = []
            defer { for f in local { try? FileManager.default.removeItem(at: f.url.deletingLastPathComponent()) } }
            do {
                for provider in attachments {
                    try Task.checkCancellation()
                    let url = try await Self.stage(provider)
                    local.append((url, Self.fileName(provider, url)))
                }
                try Task.checkCancellation()
                let ticket = try await DriveBluetoothOutbox.enqueue(files: local, target: target, transport: transport)
                for f in local { try? FileManager.default.removeItem(at: f.url.deletingLastPathComponent()) }; local.removeAll()
                guard !closed else { return }
                notice(LoxisL10n.tr("share.ui.queued", target.name, label), .queued)
                for _ in 0..<45 {
                    try await Task.sleep(nanoseconds: 1_000_000_000)
                    guard !closed, !Task.isCancelled else { return }
                    if DriveBluetoothOutbox.verified(ticket) {
                        notice(LoxisL10n.tr("share.ui.verified"), .delivered)
                        return
                    }
                }
            } catch {
                guard !Task.isCancelled, !closed else { return }
                notice(failureMessage(error, queuing: true), .failed)
            }
        }
    }

    private func uploadWiFi() {
        guard route == .wifi, !queuedWiFiFallback, !browseFailed, deviceID != nil, phase != .working else { return }
        let path = history.last?.path ?? "@loxisdrop"
        notice(LoxisL10n.tr("share.ui.send"), .working)
        work = Task {
            do {
                while completed < attachments.count {
                    try Task.checkCancellation()
                    let client = try await connection()
                    try Task.checkCancellation()
                    notice(LoxisL10n.tr("share.ui.progress", completed + 1, attachments.count), .working)
                    if staged == nil {
                        let provider = attachments[completed]
                        let url = try await Self.stage(provider)
                        staged = (url, Self.fileName(provider, url), UUID().uuidString.lowercased())
                    }
                    guard let staged else { throw WatchFSError.invalidLocalFile }
                    try Task.checkCancellation()
                    let item = completed + 1
                    try await client.uploadFileResumable(fileURL: staged.url, dirPath: path, fileName: staged.name,
                                                         transferId: staged.transferID) { [weak self] update in
                        await self?.updateMeter(update, item: item)
                    }
                    cleanStagedFile()
                    completed += 1
                }
                try Task.checkCancellation()
                guard !closed else { return }
                notice(LoxisL10n.tr("share.ui.verified"), .delivered)
            } catch {
                if Task.isCancelled || closed { cleanStagedFile(); return }
                let reason = failureMessage(error, queuing: false)
                notice(completed == 0 ? reason : LoxisL10n.tr("share.ui.partial", completed, attachments.count, reason), .failed)
            }
        }
    }

    private func cleanStagedFile() {
        if let staged { try? FileManager.default.removeItem(at: staged.url.deletingLastPathComponent()) }
        staged = nil
    }

    private static func stage(_ provider: NSItemProvider) async throws -> URL {
        var privateRoots = [URL(fileURLWithPath: NSHomeDirectory(), isDirectory: true), Bundle.main.bundleURL]
        if let group = DriveAppGroup.accessibleIdentifier,
           let root = FileManager.default.containerURL(forSecurityApplicationGroupIdentifier: group) {
            privateRoots.append(root)
        }
        return try await DriveShareAttachment.stage(provider, excludingReferenceRoots: privateRoots)
    }
}
