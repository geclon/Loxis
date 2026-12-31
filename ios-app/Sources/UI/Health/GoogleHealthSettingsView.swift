import AuthenticationServices
import Combine
import CryptoKit
import Foundation
import SwiftUI
import UIKit

/// One explicit, foreground user action at a time. OAuth credentials and
/// granted scopes are read from the client; no tokens are held by the view.
@MainActor
final class GoogleHealthSettingsModel: NSObject, ObservableObject, ASWebAuthenticationPresentationContextProviding {
    static let shared = GoogleHealthSettingsModel()
    @Published private(set) var connection: GoogleHealthConnection?
    /// Nil means legacy/unconfigured, not permission to import a whole OAuth group.
    @Published private(set) var selectedMetrics: Set<GoogleHealthMetric>?
    @Published private(set) var selectionLoading = false
    @Published private(set) var selectionNeedsConfirmation = false
    @Published private(set) var busy = false
    @Published private(set) var unlinking = false
    @Published private(set) var statusKey: String?
    @Published private(set) var lastDate: Date?
    @Published private(set) var lastSuccessDate: Date?
    @Published private(set) var lastSummary: GoogleHealthImportSummary?
    @Published private(set) var lastErrorKey: String?

    private var session: ASWebAuthenticationSession?
    private var anchor: UIWindow?
    private var operation: Task<Void, Never>?
    private var selectionTask: Task<Void, Never>?
    private var selectionGeneration = UUID()
    private var selectionOwner: String?
    private var failedSelectionAccount: String?
    private var generation = UUID()
    private weak var window: UIWindow?
    private var resultAccountID: String?
    private let client = GoogleHealthClient.shared
    private let successKey = "loxis_google_health_last_success_v1"

    private func fingerprint(_ account: String) -> String {
        SHA256.hash(data: Data(account.utf8)).map { String(format: "%02x", $0) }.joined()
    }

    private func restoreSuccess(for account: String?) -> Date? {
        guard let account,
              let saved = UserDefaults.standard.dictionary(forKey: successKey),
              saved["owner"] as? String == fingerprint(account) else { return nil }
        return saved["date"] as? Date
    }

    private func rememberSuccess(account: String, date: Date) {
        // Store only one timestamp and a one-way account discriminator; no
        // access token, health values, or account identifier in defaults.
        UserDefaults.standard.set(["owner": fingerprint(account), "date": date],
                                  forKey: successKey)
        lastSuccessDate = date
    }

    private override init() { super.init() }

    var isConnected: Bool { verifiedNamespace != nil }

    /// History requires the currently verified account. A revoked token,
    /// missing redirect registration, pending unlink or no account hides it.
    var verifiedNamespace: String? {
        guard !unlinking, let connection, !connection.needsReconnect,
              connection.clientRegistrationValid, let account = connection.accountID else { return nil }
        let namespace = GoogleHealthMapper.accountNamespace(account)
        // The core changes this gate synchronously with auth invalidation.
        // A stale SwiftUI connection snapshot cannot reveal an older namespace.
        guard HealthPhoneSync.shared.activeGoogleAccountNamespace == namespace else { return nil }
        return namespace
    }

    func isCurrentNamespace(_ expected: String?) -> Bool {
        guard let expected, expected == verifiedNamespace,
              let current = try? client.snapshot(), !current.needsReconnect,
              let account = current.accountID else { return false }
        return GoogleHealthMapper.accountNamespace(account) == expected
    }

    var configuredMetrics: Set<GoogleHealthMetric> {
        guard verifiedNamespace != nil, let account = connection?.accountID,
              account == selectionOwner, let selectedMetrics else { return [] }
        let granted = connection?.scopes ?? []
        return Set(selectedMetrics.filter { granted.contains($0.scope) })
    }

    var canImport: Bool {
        verifiedNamespace != nil && !selectionLoading && !selectionNeedsConfirmation && !configuredMetrics.isEmpty
    }

    func bindWindow(_ window: UIWindow?) { self.window = window }

    func reload() {
        do {
            let value = try client.snapshot()
            connection = value
            let visibleAccount = verifiedNamespace == nil ? nil : value.accountID
            if visibleAccount != resultAccountID {
                lastDate = nil
                lastSummary = nil
                lastErrorKey = nil
            }
            lastSuccessDate = restoreSuccess(for: visibleAccount)
            loadSelection(accountID: visibleAccount)
        } catch {
            connection = nil
            lastSuccessDate = nil
            lastDate = nil
            lastSummary = nil
            lastErrorKey = nil
            loadSelection(accountID: nil)
            if statusKey == nil { statusKey = "health.google.error" }
        }
    }

    private func loadSelection(accountID: String?) {
        selectionTask?.cancel()
        let ticket = UUID()
        selectionGeneration = ticket
        if accountID != selectionOwner {
            selectedMetrics = nil
            selectionOwner = accountID
        }
        selectionNeedsConfirmation = accountID != nil && failedSelectionAccount == accountID
        guard let accountID, !unlinking else {
            selectionLoading = false
            selectedMetrics = nil
            selectionOwner = nil
            return
        }
        selectionLoading = true
        selectionTask = Task { [weak self] in
            guard let self else { return }
            do {
                let selected = try await GoogleHealthImportService.shared.selectedMetrics(accountID: accountID)
                guard self.selectionGeneration == ticket, !Task.isCancelled,
                      self.connection?.accountID == accountID, !self.unlinking else { return }
                self.selectedMetrics = selected
            } catch {
                guard self.selectionGeneration == ticket, !Task.isCancelled,
                      self.connection?.accountID == accountID, !self.unlinking else { return }
                self.selectedMetrics = nil
                self.selectionNeedsConfirmation = true
                if self.statusKey == nil || self.statusKey == "health.google.selectionSaved" {
                    self.statusKey = self.errorKey(error)
                }
            }
            guard self.selectionGeneration == ticket else { return }
            self.selectionLoading = false
            self.selectionTask = nil
        }
    }

    /// Explicit local choice, independent from the broader Google OAuth scopes.
    /// An empty choice is allowed: it stops future imports of every metric.
    func saveSelection(_ metrics: Set<GoogleHealthMetric>) {
        guard !busy, verifiedNamespace != nil, !selectionLoading, let account = connection?.accountID,
              let current = try? client.snapshot(), current.accountID == account, !current.needsReconnect,
              metrics.allSatisfy({ current.scopes.contains($0.scope) }) else { return }
        let active = UUID()
        generation = active
        busy = true
        statusKey = nil
        operation = Task { [weak self] in
            guard let self else { return }
            do {
                try await GoogleHealthImportService.shared.saveSelection(metrics, accountID: account)
                guard self.generation == active, !Task.isCancelled else { return }
                self.failedSelectionAccount = nil
                self.statusKey = "health.google.selectionSaved"
            } catch {
                guard self.generation == active, !Task.isCancelled else { return }
                self.failedSelectionAccount = account
                self.statusKey = "health.google.selectionFailed"
            }
            guard self.generation == active else { return }
            self.operation = nil
            self.busy = false
            self.reload()
        }
    }

    // ASWebAuthenticationSession retains its presentation context only weakly.
    // Keep the exact presenting scene window alive through the callback.
    func presentationAnchor(for session: ASWebAuthenticationSession) -> ASPresentationAnchor {
        // The session can only be started after the window guard below.
        anchor ?? UIWindow()
    }

    func connect(clientID: String, metrics: Set<GoogleHealthMetric>) {
        guard !busy, !metrics.isEmpty else { return }
        let scopes = Set(metrics.map(\.scope))
        guard let window, window.windowScene?.activationState == .foregroundActive else {
            statusKey = "health.google.noAnchor"
            return
        }
        statusKey = nil
        do {
            let authorization = try client.begin(clientID: clientID, scopes: scopes)
            let active = UUID()
            generation = active
            anchor = window
            busy = true
            let browser = ASWebAuthenticationSession(url: authorization.url, callbackURLScheme: authorization.callbackScheme) { [weak self] url, error in
                Task { @MainActor in
                    guard let self, self.generation == active else { return }
                    self.session = nil
                    self.anchor = nil
                    guard let url, error == nil else {
                        self.client.cancelAuthorization()
                        self.busy = false
                        if (error as? ASWebAuthenticationSessionError)?.code == .canceledLogin {
                            self.statusKey = "health.google.cancelled"
                        } else {
                            self.statusKey = "health.google.error"
                        }
                        self.reload()
                        return
                    }
                    self.operation = Task { [weak self] in
                        guard let self else { return }
                        do {
                            try await self.client.finish(callback: url)
                            guard self.generation == active, !Task.isCancelled else { return }
                            // Only the newly verified account can own the exact
                            // local import choices made before this OAuth request.
                            let verified = try self.client.snapshot()
                            guard let account = verified.accountID else { throw GoogleHealthError.accountNotLinked }
                            // Google may grant fewer scopes than requested. Never
                            // infer additional metric consent from a granted group.
                            let grantedChoices = Set(metrics.filter { verified.scopes.contains($0.scope) })
                            do {
                                try await GoogleHealthImportService.shared.saveSelection(grantedChoices, accountID: account)
                                guard self.generation == active, !Task.isCancelled else { return }
                                self.failedSelectionAccount = nil
                                self.statusKey = grantedChoices == metrics ? "health.google.selectionSaved" : "health.google.denied"
                            } catch {
                                guard self.generation == active, !Task.isCancelled else { return }
                                self.failedSelectionAccount = account
                                self.statusKey = "health.google.selectionFailed"
                            }
                        } catch {
                            if self.generation == active { self.statusKey = self.errorKey(error) }
                        }
                        guard self.generation == active else { return }
                        self.operation = nil
                        self.busy = false
                        self.reload()
                    }
                }
            }
            browser.presentationContextProvider = self
            browser.prefersEphemeralWebBrowserSession = true
            session = browser
            if !browser.start() {
                cancel()
                statusKey = "health.google.noAnchor"
            }
        } catch {
            statusKey = errorKey(error)
            reload()
        }
    }

    func cancel() {
        // Explicit unlink has already been authorized by the confirmation.
        // Keep its best-effort remote result even if the sheet disappears.
        guard !unlinking else { return }
        generation = UUID()
        session?.cancel()
        session = nil
        anchor = nil
        operation?.cancel()
        operation = nil
        if busy { client.cancelAuthorization() }
        busy = false
    }

    func disconnect() {
        guard !unlinking else { return }
        cancel()
        statusKey = nil
        busy = true
        unlinking = true
        loadSelection(accountID: nil)
        let active = UUID()
        generation = active
        operation = Task { [weak self] in
            guard let self else { return }
            do {
                let outcome = try await self.client.unlink()
                guard self.generation == active else { return }
                switch outcome {
                case .revoked: self.statusKey = "health.google.disconnectRevoked"
                case .localOnly: self.statusKey = "health.google.disconnectLocalOnly"
                }
                self.lastDate = nil
                self.lastSuccessDate = nil
                self.lastSummary = nil
                self.lastErrorKey = nil
                self.resultAccountID = nil
                self.failedSelectionAccount = nil
                UserDefaults.standard.removeObject(forKey: self.successKey)
            } catch {
                guard self.generation == active else { return }
                self.statusKey = self.errorKey(error)
            }
            guard self.generation == active else { return }
            self.operation = nil
            self.busy = false
            self.unlinking = false
            self.reload()
        }
    }

    func syncNow() {
        guard !busy, canImport, let account = connection?.accountID,
              UIApplication.shared.isProtectedDataAvailable else { return }
        let end = Date()
        let start = end.addingTimeInterval(-7 * 86400)
        let active = UUID()
        generation = active
        busy = true
        statusKey = nil
        operation = Task { [weak self] in
            guard let self else { return }
            do {
                let summary = try await GoogleHealthImportService.shared.sync(start: start, end: end, timeZone: .current)
                guard self.generation == active, !Task.isCancelled else { return }
                self.resultAccountID = account
                self.lastDate = Date()
                self.lastSummary = summary
                self.lastErrorKey = nil
                if summary.failedMetrics.isEmpty && !summary.hasMore {
                    self.rememberSuccess(account: account, date: Date())
                }
                if !summary.failedMetrics.isEmpty {
                    self.statusKey = "health.google.partial"
                } else if summary.hasMore {
                    self.statusKey = "health.google.catchupPending"
                } else {
                    self.statusKey = summary.imported == 0 ? "health.google.syncZero" : "health.google.syncDone"
                }
            } catch {
                guard self.generation == active, !Task.isCancelled else { return }
                self.resultAccountID = account
                self.lastDate = Date()
                self.lastSummary = nil
                self.lastErrorKey = self.errorKey(error)
                self.statusKey = self.lastErrorKey
            }
            guard self.generation == active else { return }
            self.operation = nil
            self.busy = false
            self.reload()
        }
    }

    private func errorKey(_ error: Error) -> String {
        guard let error = error as? GoogleHealthError else { return "health.google.error" }
        switch error {
        case .clientID, .noScopes: return "health.google.invalid"
        case .unregisteredRedirect: return "health.google.redirect"
        case .accessDenied, .missingScope: return "health.google.denied"
        case .accountNotLinked: return "health.google.accountNotLinked"
        case .accountMismatch: return "health.google.accountMismatch"
        case .reconnectRequired: return "health.google.needsReconnect"
        case .rateLimited: return "health.google.rateLimited"
        case .cancelled: return "health.google.cancelled"
        default: return "health.google.error"
        }
    }
}

private struct GoogleAuthWindowReader: UIViewRepresentable {
    var onWindow: (UIWindow?) -> Void

    final class Reader: UIView {
        var onWindow: ((UIWindow?) -> Void)?
        override func didMoveToWindow() {
            super.didMoveToWindow()
            onWindow?(window)
        }
    }

    func makeUIView(context: Context) -> Reader {
        let view = Reader(frame: .zero)
        view.isUserInteractionEnabled = false
        view.onWindow = onWindow
        return view
    }

    func updateUIView(_ view: Reader, context: Context) {
        view.onWindow = onWindow
        onWindow(view.window)
    }
}

@MainActor
struct GoogleHealthSettingsView: View {
    @ObservedObject private var model = GoogleHealthSettingsModel.shared
    @Environment(\.dismiss) private var dismiss
    @State private var clientID = ""
    @State private var requestedMetrics: Set<GoogleHealthMetric> = []
    @State private var confirmDisconnect = false

    private var hasUnsavedChoices: Bool {
        requestedMetrics != (model.selectedMetrics ?? [])
    }

    private var canSaveChoices: Bool {
        guard model.verifiedNamespace != nil, !model.busy, !model.selectionLoading,
              let granted = model.connection?.scopes else { return false }
        return (hasUnsavedChoices || model.selectedMetrics == nil || model.selectionNeedsConfirmation) &&
            requestedMetrics.allSatisfy { granted.contains($0.scope) }
    }

    private var registeredRedirect: Bool {
        if clientID.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
            return GoogleHealthOAuth.registeredSchemes().contains { $0.hasPrefix("com.googleusercontent.apps.") }
        }
        guard let scheme = try? GoogleHealthOAuth.scheme(for: clientID.trimmingCharacters(in: .whitespacesAndNewlines))
        else { return false }
        return GoogleHealthOAuth.registeredSchemes().contains(scheme)
    }

    var body: some View {
        NavigationStack {
            Form {
                Section {
                    Label(LoxisL10n.tr(model.unlinking ? "health.google.disconnecting" :
                                        (model.isConnected ? "health.google.connected" : "health.google.disconnected")),
                          systemImage: model.isConnected ? "checkmark.circle.fill" : "person.crop.circle")
                        .foregroundStyle(model.isConnected ? Color.green : Color.secondary)
                    Text(LoxisL10n.tr("health.google.private")).font(.footnote).foregroundStyle(.secondary)
                    if model.connection?.needsReconnect == true {
                        Text(LoxisL10n.tr("health.google.needsReconnect")).foregroundStyle(.secondary)
                    }
                } header: {
                    Text(LoxisL10n.tr("health.google.title"))
                }

                Section {
                    TextField(LoxisL10n.tr("health.google.id"), text: $clientID)
                        .autocorrectionDisabled()
                        .textInputAutocapitalization(.never)
                        .keyboardType(.asciiCapable)
                        .disabled(model.busy || model.connection?.accountID != nil)
                    Text(LoxisL10n.tr("health.google.setup")).font(.footnote).foregroundStyle(.secondary)
                    if !registeredRedirect {
                        Text(LoxisL10n.tr("health.google.redirect"))
                            .font(.footnote).foregroundStyle(.secondary)
                    }
                    Text(LoxisL10n.tr("health.google.metricConsentDetail"))
                        .font(.footnote).foregroundStyle(.secondary)
                    ForEach(GoogleHealthMetric.allCases, id: \.self) { metric in
                        Toggle(GoogleHealthPresentation.metricTitle(for: metric.rawValue), isOn: Binding(
                            get: { requestedMetrics.contains(metric) },
                            set: { enabled in
                                if enabled { requestedMetrics.insert(metric) } else { requestedMetrics.remove(metric) }
                            }
                        ))
                        .disabled(model.busy || model.selectionLoading)
                    }
                    if model.connection?.accountID != nil {
                        Button(LoxisL10n.tr("health.google.saveChoices")) {
                            model.saveSelection(requestedMetrics)
                        }
                        .disabled(!canSaveChoices)
                    }
                    Button {
                        model.connect(clientID: clientID, metrics: requestedMetrics)
                    } label: {
                        Label(LoxisL10n.tr(model.connection?.accountID == nil ? "health.google.connect" : "health.google.reconnect"),
                              systemImage: "person.badge.key")
                    }
                    .disabled(model.busy || model.selectionLoading || !registeredRedirect || requestedMetrics.isEmpty ||
                              clientID.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)
                } header: {
                    Text(LoxisL10n.tr("health.google.request"))
                }

                Section {
                    if let granted = model.connection?.scopes, !granted.isEmpty {
                        ForEach(GoogleHealthScope.allCases.filter { granted.contains($0) }, id: \.self) { scope in
                            Label(LoxisL10n.tr(scope.titleKey), systemImage: "checkmark")
                        }
                    } else {
                        Text(LoxisL10n.tr("health.google.none")).foregroundStyle(.secondary)
                    }
                    Text(LoxisL10n.tr("health.google.selectedImports")).font(.headline)
                    if model.selectionLoading {
                        ProgressView()
                    } else if model.configuredMetrics.isEmpty {
                        Text(LoxisL10n.tr("health.google.selectionRequired")).foregroundStyle(.secondary)
                    } else {
                        ForEach(GoogleHealthMetric.allCases.filter { model.configuredMetrics.contains($0) }, id: \.self) { metric in
                            Label(GoogleHealthPresentation.metricTitle(for: metric.rawValue), systemImage: "checkmark.circle")
                        }
                    }
                    if hasUnsavedChoices || model.selectionNeedsConfirmation {
                        Text(LoxisL10n.tr("health.google.saveChoicesBeforeSync"))
                            .font(.footnote).foregroundStyle(.secondary)
                    }
                    Button { model.syncNow() } label: {
                        Label(LoxisL10n.tr("health.google.sync"), systemImage: "arrow.clockwise")
                    }
                    .disabled(!model.canImport || model.busy || hasUnsavedChoices)
                    Text(LoxisL10n.tr("health.google.catchupInfo"))
                        .font(.footnote).foregroundStyle(.secondary)
                    if model.busy {
                        if model.unlinking {
                            ProgressView(LoxisL10n.tr("health.google.disconnecting"))
                        } else {
                            ProgressView()
                        }
                    }
                    if let date = model.lastSuccessDate {
                        LabeledContent(LoxisL10n.tr("health.google.lastSuccess"),
                                       value: date.formatted(date: .abbreviated, time: .shortened))
                    }
                    if let date = model.lastDate {
                        LabeledContent(LoxisL10n.tr("health.google.last"), value: date.formatted(date: .abbreviated, time: .shortened))
                        if let summary = model.lastSummary {
                            LabeledContent(LoxisL10n.tr("health.google.imported"), value: summary.imported.formatted())
                            LabeledContent(LoxisL10n.tr("health.google.skipped"), value: summary.skipped.formatted())
                            if !summary.failedMetrics.isEmpty {
                                Text(LoxisL10n.tr("health.google.partial")).foregroundStyle(.orange)
                                ForEach(Array(Set(summary.failedMetrics)).sorted(), id: \.self) { metric in
                                    Label(GoogleHealthPresentation.metricTitle(for: metric), systemImage: "exclamationmark.circle")
                                        .font(.subheadline).foregroundStyle(.secondary)
                                }
                            }
                            if summary.hasMore {
                                Text(LoxisL10n.tr("health.google.catchupPending"))
                                    .font(.footnote).foregroundStyle(.secondary)
                            }
                        }
                        if let key = model.lastErrorKey { Text(LoxisL10n.tr(key)).foregroundStyle(.secondary) }
                    } else if model.lastSuccessDate == nil {
                        Text(LoxisL10n.tr("health.google.never")).foregroundStyle(.secondary)
                    }
                } header: {
                    Text(LoxisL10n.tr("health.google.grants"))
                }

                if let key = model.statusKey {
                    Section {
                        Text(LoxisL10n.tr(key)).font(.footnote).foregroundStyle(.secondary)
                        if key == "health.google.disconnectLocalOnly",
                           let url = URL(string: "https://myaccount.google.com/connections") {
                            Link(LoxisL10n.tr("health.google.manageConnections"), destination: url)
                        }
                        if key == "health.google.accountNotLinked",
                           let url = URL(string: "https://fitbit.google.com/auth/signup") {
                            Link(LoxisL10n.tr("health.google.setupAccount"), destination: url)
                        }
                    }
                }
                if model.connection?.accountID != nil {
                    Section {
                        Button(role: .destructive) { confirmDisconnect = true } label: {
                            Text(LoxisL10n.tr("health.google.disconnect"))
                        }
                        .disabled(model.unlinking)
                    } footer: {
                        Text(LoxisL10n.tr("health.google.keepHistory"))
                    }
                }
            }
            .softTopScrollEdge()
            .navigationTitle(LoxisL10n.tr("health.google.title"))
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .confirmationAction) {
                    Button(LoxisL10n.tr("common.done")) { model.cancel(); dismiss() }.disabled(model.unlinking)
                }
            }
            .background(GoogleAuthWindowReader(onWindow: model.bindWindow).frame(width: 0, height: 0))
        }
        .onAppear {
            model.reload()
            if let connection = model.connection {
                clientID = connection.clientID ?? clientID
            }
            requestedMetrics = model.selectedMetrics ?? []
        }
        .onChange(of: model.selectedMetrics) { value in
            requestedMetrics = value ?? []
        }
        .onChange(of: model.verifiedNamespace) { _ in
            requestedMetrics = model.selectedMetrics ?? []
        }
        .onReceive(NotificationCenter.default.publisher(for: UIApplication.protectedDataWillBecomeUnavailableNotification)) { _ in
            model.cancel()
            dismiss()
        }
        .onDisappear { model.cancel() }
        .interactiveDismissDisabled(model.busy)
        .confirmationDialog(LoxisL10n.tr("health.google.disconnect"), isPresented: $confirmDisconnect, titleVisibility: .visible) {
            Button(LoxisL10n.tr("health.google.disconnect"), role: .destructive) { model.disconnect() }
            Button(LoxisL10n.tr("common.cancel"), role: .cancel) {}
        } message: { Text(LoxisL10n.tr("health.google.revokeWarning")) }
        .privacySensitive()
    }
}

private extension GoogleHealthScope {
    var titleKey: String {
        switch self {
        case .sleep: return "health.google.sleep"
        case .vitals: return "health.google.vitals"
        case .activity: return "health.google.activityGrant"
        case .ecg: return "health.google.ecg"
        }
    }
}
