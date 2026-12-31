import UIKit
import UniformTypeIdentifiers

@MainActor
final class DriveShareController: UIViewController, UITableViewDataSource, UITableViewDelegate {
    private enum Route { case bluetooth, wifi }
    private enum Phase { case idle, loading, working, failed, queued, delivered }
    private let table = UITableView(frame: .zero, style: .insetGrouped)
    private let bar = UIView()
    private let closeButton = UIButton(type: .close)
    private let backButton = UIButton(type: .system)
    private let action = UIButton(type: .system)
    private let meter = UIProgressView(progressViewStyle: .default)
    private let meterLabel = UILabel()
    private weak var receipt: UIImageView?
    private var stagedMetadata: [Int: (name: String, bytes: Int64?)] = [:]
    private lazy var languageBundle = DriveAppGroup.shareLanguageBundle
    private func tr(_ key: String, _ args: CVarArg...) -> String {
        let table = key.hasPrefix("ldrop.") ? "LDrop" : "Localizable"
        let format = languageBundle.localizedString(forKey: key, value: nil, table: table)
        guard !args.isEmpty else { return format }
        return String(format: format, locale: displayLocale, arguments: args)
    }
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
        preferredContentSize = CGSize(width: 440, height: 360)
        configureHeader()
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
        table.separatorInsetReference = .fromCellEdges
        table.sectionHeaderTopPadding = 0
        table.contentInsetAdjustmentBehavior = .never
        table.estimatedSectionHeaderHeight = 26
        table.cellLayoutMarginsFollowReadableWidth = true
        table.contentInset = UIEdgeInsets(top: 0, left: 0, bottom: 8, right: 0)
        table.accessibilityIdentifier = "ldrop.share.sheet"
        action.accessibilityIdentifier = "ldrop.share.action"
        [bar, table, action].forEach { $0.translatesAutoresizingMaskIntoConstraints = false; view.addSubview($0) }
        let g = view.safeAreaLayoutGuide
        action.setContentCompressionResistancePriority(.required, for: .vertical)
        NSLayoutConstraint.activate([
            bar.topAnchor.constraint(equalTo: g.topAnchor, constant: 4), bar.leadingAnchor.constraint(equalTo: g.leadingAnchor),
            bar.trailingAnchor.constraint(equalTo: g.trailingAnchor),
            table.topAnchor.constraint(equalTo: bar.bottomAnchor), table.leadingAnchor.constraint(equalTo: g.leadingAnchor),
            table.trailingAnchor.constraint(equalTo: g.trailingAnchor),
            action.topAnchor.constraint(equalTo: table.bottomAnchor, constant: 4),
            action.leadingAnchor.constraint(equalTo: g.leadingAnchor, constant: 20),
            action.trailingAnchor.constraint(equalTo: g.trailingAnchor, constant: -20),
            action.heightAnchor.constraint(greaterThanOrEqualToConstant: 48),
            action.bottomAnchor.constraint(equalTo: g.bottomAnchor, constant: -12)
        ])
        attachments = (extensionContext?.inputItems as? [NSExtensionItem] ?? []).flatMap { $0.attachments ?? [] }
        if let target = try? DriveBluetoothOutbox.target(),
           let direct = try? DriveExtensionSession.active(), direct.deviceID == target.deviceID {
            preferredDirectRoute = true
            route = .wifi  // Probe before enabling Send. Never change route during delivery.
        }
        loadDestination()
    }

    private func configureHeader() {
        let title = label("L Drop", style: .headline)
        title.textAlignment = .center
        title.accessibilityTraits.insert(.header)
        title.setContentCompressionResistancePriority(.required, for: .vertical)
        let compactHeight = bar.heightAnchor.constraint(equalToConstant: 52)
        compactHeight.priority = .defaultHigh
        // Let UIKit supply the close glyph, its material and contrast variants.
        // Both header controls keep a 44-point target independently of glyph size.
        closeButton.accessibilityLabel = tr("common.close")
        closeButton.accessibilityIdentifier = "ldrop.share.close"
        closeButton.addTarget(self, action: #selector(close), for: .touchUpInside)
        var back = UIButton.Configuration.plain()
        let symbol = UIImage.SymbolConfiguration(pointSize: 15, weight: .semibold)
        back.image = UIImage(systemName: "chevron.backward", withConfiguration: symbol)
        back.baseForegroundColor = .label
        backButton.configuration = back
        backButton.accessibilityLabel = tr("drive.parent")
        backButton.addTarget(self, action: #selector(up), for: .touchUpInside)
        [backButton, title, closeButton].forEach {
            $0.translatesAutoresizingMaskIntoConstraints = false
            bar.addSubview($0)
        }
        NSLayoutConstraint.activate([
            compactHeight,
            bar.heightAnchor.constraint(greaterThanOrEqualToConstant: 52),
            backButton.leadingAnchor.constraint(equalTo: bar.leadingAnchor, constant: 16),
            closeButton.trailingAnchor.constraint(equalTo: bar.trailingAnchor, constant: -16),
            backButton.centerYAnchor.constraint(equalTo: bar.centerYAnchor),
            closeButton.centerYAnchor.constraint(equalTo: bar.centerYAnchor),
            backButton.widthAnchor.constraint(equalToConstant: 44),
            backButton.heightAnchor.constraint(equalToConstant: 44),
            closeButton.widthAnchor.constraint(equalToConstant: 44),
            closeButton.heightAnchor.constraint(equalToConstant: 44),
            title.centerXAnchor.constraint(equalTo: bar.centerXAnchor),
            title.centerYAnchor.constraint(equalTo: bar.centerYAnchor),
            title.leadingAnchor.constraint(greaterThanOrEqualTo: backButton.trailingAnchor, constant: 8),
            title.trailingAnchor.constraint(lessThanOrEqualTo: closeButton.leadingAnchor, constant: -8),
            title.topAnchor.constraint(greaterThanOrEqualTo: bar.topAnchor, constant: 5),
            title.bottomAnchor.constraint(lessThanOrEqualTo: bar.bottomAnchor, constant: -5)
        ])
    }

    // The host owns sheet presentation. Request a compact height, but always pin
    // the action to the actual safe area and let the table scroll if content grows.
    override func viewDidLayoutSubviews() {
        super.viewDidLayoutSubviews()
        guard table.bounds.height > 0, table.contentSize.height > 0 else { return }
        // Measure chrome the host actually allocated: safe areas, scaled header,
        // footer and spacing. Don't add guessed safe-area or button heights.
        let chrome = view.bounds.height - table.bounds.height
        let body = table.contentSize.height + table.adjustedContentInset.top + table.adjustedContentInset.bottom
        let height = min(660, ceil(chrome + body))
        guard abs(preferredContentSize.height - height) > 1 else { return }
        preferredContentSize = CGSize(width: 440, height: height)
    }

    private var terminal: Bool { phase == .queued || phase == .delivered }
    private var validCount: Bool { (1...10).contains(attachments.count) }
    private var locked: Bool { phase == .working || phase == .queued || phase == .delivered || completed > 0 || staged != nil }

    private func render() {
        backButton.isHidden = !(route == .wifi && !history.isEmpty && !locked)
        closeButton.isHidden = terminal
        if phase != .working { meter.isHidden = true }
        meterLabel.isHidden = phase != .working
        let caption: String
        let icon: String
        if !validCount { caption = tr("common.close"); icon = "xmark" }
        else if terminal { caption = tr("common.done"); icon = phase == .delivered ? "checkmark" : "tray.full" }
        else if phase == .working { caption = tr(route == .bluetooth || queuedWiFiFallback ? "share.ui.prepare" : "share.ui.send"); icon = "hourglass" }
        else if phase == .loading { caption = tr("share.ui.browse"); icon = "hourglass" }
        else if phase == .failed { caption = tr(completed > 0 ? "share.ui.remaining" : "common.retry"); icon = "arrow.clockwise" }
        else if queuedWiFiFallback || route == .bluetooth { caption = tr(queuedWiFiFallback ? "share.ui.queue_wifi" : "share.ui.queue_bt"); icon = "tray.and.arrow.down.fill" }
        else { caption = tr(history.isEmpty ? "share.ui.root" : "share.ui.here"); icon = "arrow.up.circle.fill" }
        var c = UIButton.Configuration.filled()
        c.title = caption
        c.titleLineBreakMode = .byWordWrapping
        c.titleAlignment = .center
        c.image = UIImage(systemName: icon)
        c.showsActivityIndicator = phase == .working || phase == .loading
        c.imagePadding = 8
        c.baseBackgroundColor = terminal ? .secondarySystemFill : .systemBlue
        c.baseForegroundColor = terminal ? .label : .white
        c.cornerStyle = .large
        c.buttonSize = .large
        action.configuration = c
        action.isEnabled = !closed && phase != .working && phase != .loading
            && (!validCount || terminal || queuedWiFiFallback || browseFailed || (route == .bluetooth ? paired != nil : deviceID != nil))
        table.reloadData()
        if terminal || phase == .failed { table.setContentOffset(.zero, animated: false) }
        view.setNeedsLayout()
    }

    private func failureMessage(_ error: Error, queuing: Bool) -> String {
        if let failure = error as? DriveBluetoothOutbox.Failure {
            switch failure {
            case .notConfigured: return tr("share.ui.connect")
            case .invalidSelection: return tr("share.ui.selection")
            case .full: return tr("share.ui.full")
            case .busy: return tr("share.ui.busy")
            case .changed: return tr("share.status.connection_changed")
            }
        }
        if let failure = error as? WatchFSError {
            switch failure {
            case .invalidLocalFile: return tr("share.ui.read")
            case .invalidEndpoint: return tr("watchfs.error.invalid_endpoint")
            case .invalidResponse: return tr("watchfs.error.invalid_response")
            case .incompatibleProtocol: return tr("watchfs.error.incompatible_protocol")
            case .invalidPIN: return tr("watchfs.error.invalid_pin")
            case .pairingRejected(let attempts):
                if let attempts { return tr("watchfs.error.pairing_rejected_attempts", attempts) }
                return tr("watchfs.error.pairing_rejected")
            case .unauthorized: return tr("watchfs.error.unauthorized")
            case .transferInProgress: return tr("watchfs.error.transfer_in_progress")
            case .http(let status): return tr("watchfs.error.http_status", status)
            case .chunkChecksumMismatch: return tr("watchfs.error.chunk_checksum_mismatch")
            case .fileChecksumMismatch: return tr("watchfs.error.file_checksum_mismatch")
            }
        }
        if let failure = error as? CocoaError,
           [CocoaError.Code.fileReadNoSuchFile, .fileReadNoPermission, .fileReadUnknown].contains(failure.code) {
            return tr("share.ui.read")
        }
        return queuing ? tr("share.ui.queue_failed", error.localizedDescription)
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
            table.layoutIfNeeded()
            if let receipt, !UIAccessibility.isReduceMotionEnabled {
                receipt.transform = CGAffineTransform(scaleX: 0.86, y: 0.86)
                UIView.animate(withDuration: 0.24, animations: { receipt.transform = .identity })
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
        meterLabel.isHidden = false
        let prefix = tr("share.ui.progress", item, attachments.count)
        guard update.totalSize != 0 else {
            meter.isHidden = true
            meterLabel.text = prefix + " · " + tr("share.banner.confirming")
            return
        }
        let fraction = min(1.0, Double(update.bytesTransferred) / Double(update.totalSize))
        meter.isHidden = false
        meter.setProgress(Float(fraction), animated: !UIAccessibility.isReduceMotionEnabled)
        meterLabel.text = fraction == 1 && !update.isVerified
            ? prefix + " · " + tr("share.banner.confirming") : "\(prefix) · \(Int(fraction * 100))%"
    }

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
        paired = pairedTarget
        return try await session.client()
    }

    private func loadDestination() {
        work?.cancel()
        folders = []
        paired = nil
        queuedWiFiFallback = false
        browseFailed = false
        guard validCount else { notice(tr("share.ui.selection"), .failed); return }
        if route == .bluetooth {
            do {
                paired = try DriveBluetoothOutbox.target()
                notice(tr("share.ui.bt_hint"), .idle)
            } catch {
                paired = nil
                browseFailed = true
                notice(tr("share.ui.connect"), .failed)
            }
            return
        }
        notice(tr("share.ui.browse"), .loading)
        work = Task {
            do {
                let client = try await connection()
                let list: [(name: String, path: String)]
                if let current = history.last {
                    let listing = try await client.listDirectory(path: current.path)
                    list = listing.items.filter(\.isDirectory).map { ($0.name, $0.path) }
                } else {
                    let info = try await client.fetchInfo()
                    list = [("LoxisDrop", "@loxisdrop")] + (info.hasAllFilesAccess ? [(tr("ldrive.storage"), "")] : [])
                }
                try Task.checkCancellation()
                guard !closed else { return }
                preferredDirectRoute = false
                folders = list
                let hint = history.isEmpty ? "share.ui.destination_hint" : (list.isEmpty ? "share.ui.here" : "share.ui.folder")
                notice(tr(hint), .idle)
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
                    notice(tr("share.ui.fallback", target.name), .idle)
                } else {
                    browseFailed = true
                    notice(tr("share.ui.browse_failed"), .failed)
                }
            }
        }
    }

    private enum Section { case file, transport, destination }
    private var sections: [Section] {
        if !validCount || locked { return [.file, .destination] }
        // A short host must present the failure before the optional route picker;
        // a Retry button with its reason below the fold is not actionable.
        if phase == .failed { return [.file, .destination, .transport] }
        return [.file, .transport, .destination]
    }

    func numberOfSections(in tableView: UITableView) -> Int { sections.count }

    func tableView(_ tableView: UITableView, numberOfRowsInSection section: Int) -> Int {
        switch sections[section] {
        case .transport: return 2
        case .destination where !terminal && phase == .idle: return 1 + folders.count
        default: return 1
        }
    }

    func tableView(_ tableView: UITableView, heightForHeaderInSection section: Int) -> CGFloat {
        sections[section] == .transport ? UITableView.automaticDimension : (section == 0 ? 6 : 2)
    }

    func tableView(_ tableView: UITableView, titleForHeaderInSection section: Int) -> String? {
        sections[section] == .transport ? tr("share.ui.route") : nil
    }

    func tableView(_ tableView: UITableView, heightForFooterInSection section: Int) -> CGFloat { 8 }

    private func label(_ text: String, style: UIFont.TextStyle, color: UIColor = .label) -> UILabel {
        let v = UILabel()
        v.text = text; v.font = .preferredFont(forTextStyle: style)
        v.adjustsFontForContentSizeCategory = true; v.numberOfLines = 0; v.textColor = color
        return v
    }

    private func place(_ child: UIView, in cell: UITableViewCell, inset: CGFloat = 14) {
        child.translatesAutoresizingMaskIntoConstraints = false
        let container = cell.contentView
        container.addSubview(child)
        NSLayoutConstraint.activate([
            child.leadingAnchor.constraint(equalTo: container.leadingAnchor, constant: inset),
            child.trailingAnchor.constraint(equalTo: container.trailingAnchor, constant: -inset),
            child.topAnchor.constraint(equalTo: container.topAnchor, constant: inset),
            child.bottomAnchor.constraint(equalTo: container.bottomAnchor, constant: -inset)
        ])
    }

    private func stack(_ rows: [UIView], spacing: CGFloat = 6) -> UIStackView {
        let box = UIStackView(arrangedSubviews: rows)
        box.axis = .vertical; box.spacing = spacing
        return box
    }

    private func summary(symbol: String, title: String, detail: String?, tint: UIColor,
                         titleLineLimit: Int = 0, detailLineLimit: Int = 0, symbolView provided: UIImageView? = nil) -> UIView {
        let symbolView = provided ?? UIImageView()
        let badge = UIView()
        badge.backgroundColor = tint.withAlphaComponent(0.12)
        badge.layer.cornerRadius = 12; badge.layer.cornerCurve = .continuous
        symbolView.image = UIImage(systemName: symbol, withConfiguration: UIImage.SymbolConfiguration(pointSize: 20, weight: .semibold))
        symbolView.tintColor = tint; symbolView.contentMode = .scaleAspectFit
        symbolView.isAccessibilityElement = false
        symbolView.translatesAutoresizingMaskIntoConstraints = false
        badge.addSubview(symbolView)
        NSLayoutConstraint.activate([
            badge.widthAnchor.constraint(equalToConstant: 44), badge.heightAnchor.constraint(equalToConstant: 44),
            symbolView.centerXAnchor.constraint(equalTo: badge.centerXAnchor), symbolView.centerYAnchor.constraint(equalTo: badge.centerYAnchor),
            symbolView.widthAnchor.constraint(equalToConstant: 25), symbolView.heightAnchor.constraint(equalToConstant: 25)
        ])
        let titleLabel = label(title, style: .headline)
        titleLabel.numberOfLines = titleLineLimit
        if titleLineLimit > 0 { titleLabel.lineBreakMode = .byTruncatingMiddle }
        let parts = stack([titleLabel], spacing: 3)
        if let detail, !detail.isEmpty {
            let detailLabel = label(detail, style: .subheadline, color: .secondaryLabel)
            detailLabel.numberOfLines = detailLineLimit
            if detailLineLimit > 0 { detailLabel.lineBreakMode = .byTruncatingMiddle }
            parts.addArrangedSubview(detailLabel)
        }
        let row = UIStackView(arrangedSubviews: [badge, parts])
        row.alignment = .center; row.spacing = 12
        row.isAccessibilityElement = true
        row.accessibilityLabel = [title, detail].compactMap { $0 }.joined(separator: ", ")
        return row
    }

    private func fileSummary() -> UIView {
        let type = attachments.first?.registeredTypeIdentifiers.compactMap { UTType($0) }.first {
            !$0.conforms(to: .url) && $0.conforms(to: .data)
        }
        let key: String, icon: String
        if type?.conforms(to: .image) == true { key = "ldrop.photo"; icon = "photo" }
        else if type?.conforms(to: .movie) == true { key = "ldrop.video"; icon = "film" }
        else { key = "ldrop.file"; icon = "doc" }
        func name(_ i: Int) -> String? {
            let raw = stagedMetadata[i]?.name ?? attachments[i].suggestedName
            guard let last = raw.map({ ($0 as NSString).lastPathComponent }),
                  !last.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty else { return nil }
            return last
        }
        if attachments.count == 1 {
            let filename = name(0)
            var details: [String] = filename == nil ? [] : [tr(key)]
            if let bytes = stagedMetadata[0]?.bytes {
                let format = ByteCountFormatStyle(style: .file, locale: displayLocale)
                details.append(format.format(bytes))
            }
            return summary(symbol: icon, title: filename ?? tr(key), detail: details.joined(separator: " · "), tint: .systemBlue, titleLineLimit: 2)
        }
        let names = attachments.indices.prefix(2).compactMap(name)
        return summary(symbol: "doc.on.doc", title: tr("share.ui.items", attachments.count),
                       detail: names.joined(separator: ", "), tint: .systemBlue, detailLineLimit: 2)
    }

    private var displayLocale: Locale {
        Locale(identifier: languageBundle.bundleURL.pathExtension == "lproj"
               ? languageBundle.bundleURL.deletingPathExtension().lastPathComponent : Locale.current.identifier)
    }

    private func rememberStaged(_ url: URL, name: String, index: Int) {
        // Only inspect the already-materialized, authorized regular file, never probe
        // a provider's URL or load a representation just to render its preview.
        let size = (try? url.resourceValues(forKeys: [.fileSizeKey]))?.fileSize
        stagedMetadata[index] = (name, size.map { Int64($0) })
        if !closed { table.reloadRows(at: [IndexPath(row: 0, section: 0)], with: .none) }
    }

    func tableView(_ tableView: UITableView, cellForRowAt indexPath: IndexPath) -> UITableViewCell {
        if sections[indexPath.section] == .destination && indexPath.row > 0 {
            let cell = tableView.dequeueReusableCell(withIdentifier: "folder") ?? UITableViewCell(style: .default, reuseIdentifier: "folder")
            var cfg = UIListContentConfiguration.cell()
            cfg.text = folders[indexPath.row - 1].name; cfg.textProperties.numberOfLines = 0
            cfg.image = UIImage(systemName: "folder"); cfg.imageProperties.tintColor = .systemBlue
            cell.contentConfiguration = cfg; cell.accessoryType = .disclosureIndicator; cell.accessibilityTraits.insert(.button)
            return cell
        }
        let cell = UITableViewCell(style: .default, reuseIdentifier: nil)
        cell.selectionStyle = .none
        switch sections[indexPath.section] {
        case .file:
            place(fileSummary(), in: cell)
        case .transport:
            let bluetooth = indexPath.row == 0
            let selected = bluetooth ? route == .bluetooth : route == .wifi
            let title = bluetooth ? "Bluetooth" : "Wi-Fi"
            let hint = tr(bluetooth ? "share.ui.bt" : "share.ui.wifi")
            var row = UIListContentConfiguration.subtitleCell()
            row.image = UIImage(systemName: bluetooth ? "antenna.radiowaves.left.and.right" : "wifi")
            row.imageProperties.tintColor = .systemBlue
            row.text = title
            row.secondaryText = hint
            row.secondaryTextProperties.numberOfLines = 0
            row.secondaryTextProperties.color = .secondaryLabel
            cell.contentConfiguration = row
            cell.accessoryType = selected ? .checkmark : .none
            cell.selectionStyle = locked ? .none : .default
            cell.isAccessibilityElement = true
            cell.accessibilityLabel = title + ", " + hint
            cell.accessibilityTraits = locked ? [.notEnabled] : [.button]
            if selected { cell.accessibilityTraits.insert(.selected) }
        case .destination:
            let title: String, symbol: String, tint: UIColor
            switch phase {
            case .queued: title = tr("share.ui.wait"); symbol = "tray.full"; tint = .systemBlue
            case .delivered: title = tr("ldrop.delivered"); symbol = "checkmark"; tint = .systemGreen
            case .working: title = tr(route == .bluetooth || queuedWiFiFallback ? "share.ui.prepare" : "share.ui.send"); symbol = "arrow.up.doc"; tint = .systemBlue
            case .failed: title = tr("ldrop.failed"); symbol = "exclamationmark.triangle"; tint = .systemOrange
            default:
                title = history.last?.name ?? paired?.name ?? tr("share.ui.destination")
                symbol = history.isEmpty ? "clock" : "folder"; tint = .systemBlue
            }
            let detail = phase == .working ? nil : message
            let icon = UIImageView()
            if phase == .delivered { receipt = icon }
            let heading = summary(symbol: symbol, title: title, detail: detail, tint: tint, symbolView: icon)
            if phase == .working {
                meterLabel.textAlignment = .natural
                meterLabel.isHidden = meterLabel.text == title
                place(stack([heading, meterLabel, meter], spacing: 8), in: cell)
            } else { place(heading, in: cell) }
        }
        return cell
    }

    private func changeRoute(_ selected: Route) {
        guard !locked else { return }
        guard route != selected else { return }
        preferredDirectRoute = false; route = selected; history = []; deviceID = nil; loadDestination()
    }

    func tableView(_ tableView: UITableView, didSelectRowAt indexPath: IndexPath) {
        tableView.deselectRow(at: indexPath, animated: true)
        if sections[indexPath.section] == .transport {
            changeRoute(indexPath.row == 0 ? .bluetooth : .wifi)
            return
        }
        guard !locked, phase == .idle, sections[indexPath.section] == .destination,
              indexPath.row > 0, route == .wifi, folders.indices.contains(indexPath.row - 1) else { return }
        history.append(folders[indexPath.row - 1]); loadDestination()
    }

    @objc private func performAction() {
        guard validCount else { close(); return }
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
        notice(tr("share.ui.prepare"), .working)
        work = Task {
            var local: [(url: URL, name: String)] = []
            defer { for f in local { try? FileManager.default.removeItem(at: f.url.deletingLastPathComponent()) } }
            do {
                for (index, provider) in attachments.enumerated() {
                    try Task.checkCancellation()
                    let url = try await Self.stage(provider)
                    let name = Self.fileName(provider, url)
                    local.append((url, name))
                    rememberStaged(url, name: name, index: index)
                }
                try Task.checkCancellation()
                let ticket = try await DriveBluetoothOutbox.enqueue(files: local, target: target, transport: transport)
                for f in local { try? FileManager.default.removeItem(at: f.url.deletingLastPathComponent()) }; local.removeAll()
                guard !closed else { return }
                notice(tr("share.ui.queued", target.name, label), .queued)
                for _ in 0..<45 {
                    try await Task.sleep(nanoseconds: 1_000_000_000)
                    guard !closed, !Task.isCancelled else { return }
                    if DriveBluetoothOutbox.verified(ticket) {
                        notice(tr("share.ui.verified"), .delivered)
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
        notice(tr("share.ui.send"), .working)
        work = Task {
            do {
                while completed < attachments.count {
                    try Task.checkCancellation()
                    let client = try await connection()
                    try Task.checkCancellation()
                    notice(tr("share.ui.progress", completed + 1, attachments.count), .working)
                    if staged == nil {
                        let provider = attachments[completed]
                        let url = try await Self.stage(provider)
                        let name = Self.fileName(provider, url)
                        staged = (url, name, UUID().uuidString.lowercased())
                        rememberStaged(url, name: name, index: completed)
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
                notice(tr("share.ui.verified"), .delivered)
            } catch {
                if Task.isCancelled || closed { cleanStagedFile(); return }
                let reason = failureMessage(error, queuing: false)
                notice(completed == 0 ? reason : tr("share.ui.partial", completed, attachments.count, reason), .failed)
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
