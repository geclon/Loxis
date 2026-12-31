import Foundation
import XCTest
@testable import WearProxy

final class LocalizationParityTests: XCTestCase {
    private let languages = ["en", "uk", "de", "es", "fr", "pl", "nl"]

    private var iosAppRoot: URL {
        URL(fileURLWithPath: #filePath)
            .deletingLastPathComponent() // GW7NetBridgeCoreTests
            .deletingLastPathComponent() // Tests
            .deletingLastPathComponent() // ios-app
    }

    private func loadStrings(at path: String, file: StaticString = #filePath, line: UInt = #line) throws -> [String: String] {
        XCTAssertTrue(FileManager.default.fileExists(atPath: path), "Missing .strings file at \(path)", file: file, line: line)
        let dict = try XCTUnwrap(NSDictionary(contentsOfFile: path) as? [String: String], "Invalid .strings format at \(path)", file: file, line: line)
        return dict
    }

    private func formatSpecifiers(in text: String) -> [String] {
        let stripped = text.replacingOccurrences(of: "%%", with: "")
        guard let regex = try? NSRegularExpression(pattern: #"%(?:\d+\$)?[-+#0']*(?:\d+|\*(?:\d+\$)?)?(?:\.(?:\d*|\*(?:\d+\$)?))?(?:hh|ll|h|l|L|z|j|t|q)?[@diouxXfFeEgGaAcCsSpn]"#) else {
            return []
        }
        let range = NSRange(stripped.startIndex..<stripped.endIndex, in: stripped)
        return regex.matches(in: stripped, range: range).compactMap { match in
            Range(match.range, in: stripped).map { String(stripped[$0]) }
        }
    }

    func testFormatSpecifiersRecognizeWidthPrecisionAndPositionalArguments() {
        XCTAssertEqual(formatSpecifiers(in: "%2$@ / %1$08.2f / %lld / %.*f / 100%%"),
                       ["%2$@", "%1$08.2f", "%lld", "%.*f"])
        XCTAssertTrue(formatSpecifiers(in: "90% coverage").isEmpty)
    }

    private func assertParity(
        tables: [String: [String: String]],
        suiteName: String
    ) throws {
        let base = try XCTUnwrap(tables["en"], "\(suiteName): missing base 'en' table")
        XCTAssertFalse(base.isEmpty, "\(suiteName): base 'en' table is empty")

        for lang in languages {
            let current = try XCTUnwrap(tables[lang], "\(suiteName): missing '\(lang)' table")
            XCTAssertEqual(
                Set(current.keys),
                Set(base.keys),
                "\(suiteName): key set mismatch between 'en' and '\(lang)'"
            )
            for (key, enValue) in base {
                let value = try XCTUnwrap(current[key], "\(suiteName): missing key '\(key)' in '\(lang)'")
                XCTAssertFalse(
                    value.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty,
                    "\(suiteName): empty translation for '\(key)' in '\(lang)'"
                )
                XCTAssertEqual(
                    formatSpecifiers(in: value),
                    formatSpecifiers(in: enValue),
                    "\(suiteName): format specifier mismatch for '\(key)' in '\(lang)'"
                )
            }
        }
    }

    func testLocalizableStringsParityAcrossAllLanguages() throws {
        var tables: [String: [String: String]] = [:]
        for lang in languages {
            let bundlePath = LoxisL10n.bundle.path(
                forResource: "Localizable",
                ofType: "strings",
                inDirectory: nil,
                forLocalization: lang
            ) ?? LoxisL10n.bundle.bundleURL.appendingPathComponent("\(lang).lproj/Localizable.strings").path

            tables[lang] = try loadStrings(at: bundlePath)
        }
        try assertParity(tables: tables, suiteName: "Localizable.strings")

        // Verify runtime bundle resolution works for every language and key.
        let baseKeys = try XCTUnwrap(tables["en"]?.keys)
        for lang in languages {
            for key in baseKeys {
                let resolved = LoxisL10n.localizedString(forKey: key, language: lang)
                XCTAssertNotNil(resolved, "LoxisL10n could not resolve '\(key)' for '\(lang)'")
                XCTAssertFalse(resolved?.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty ?? true)
            }
        }
    }

    func testLocalizableSourceKeysAreUniqueAndComplete() throws {
        // The plist parser can silently collapse duplicate keys. Inspect source as well.
        let keyPattern = try NSRegularExpression(pattern: #"(?m)^[ \t]*"([^"\r\n]+)"[ \t]*="#)
        for lang in languages {
            let path = iosAppRoot.appendingPathComponent("Sources/WearProxy/Resources/\(lang).lproj/Localizable.strings").path
            let source = try String(contentsOfFile: path, encoding: .utf8)
            let range = NSRange(source.startIndex..<source.endIndex, in: source)
            let keys = keyPattern.matches(in: source, range: range).compactMap {
                Range($0.range(at: 1), in: source).map { String(source[$0]) }
            }
            let table = try loadStrings(at: path)
            XCTAssertEqual(keys.count, Set(keys).count, "\(lang): duplicate source key")
            XCTAssertEqual(Set(keys), Set(table.keys), "\(lang): source and parsed keys differ")
            XCTAssertGreaterThanOrEqual(table.count, 936, "\(lang): existing keys must be preserved")
        }
    }

    func testGoogleHealthPhase2CopyResolvesWithoutFormatArguments() throws {
        let suffixes = [
            "title",
            "subtitle",
            "id",
            "setup",
            "request",
            "sleep",
            "vitals",
            "activity",
            "ecg",
            "connect",
            "reconnect",
            "disconnect",
            "sync",
            "last",
            "grants",
            "connected",
            "disconnected",
            "redirect",
            "denied",
            "error",
            "invalid",
            "imported",
            "skipped",
            "partial",
            "never",
            "source",
            "pixel",
            "sleepSource",
            "private",
            "restingHeartRate",
            "respiratoryRate",
            "vo2Max",
            "local",
            "none",
            "needsReconnect",
            "sleepSeparate",
            "recorded",
            "reconnectHint",
            "onWatch",
            "cancelled",
            "rateLimited",
            "noSignal",
            "keepHistory",
            "sleepEmpty",
            "stageAwake",
            "stageLight",
            "stageDeep",
            "stageRem",
            "stageUnknown",
            "stageUnavailable",
            "sleepRecorded",
            "noAnchor",
            "preview",
            "syncZero",
            "syncDone",
            "sleepLocal",
            "noHistory",
            "cloudOnly",
            "importOptions",
            "lastSuccess",
            "reset",
            "matchedWorkout",
            "passiveHr",
            "passiveSteps",
            "passiveDistance",
            "passiveCalories",
            "passiveFloors",
            "passiveElevation",
            "passiveSleep",
            "passiveAbnormalHr",
        ]
        for lang in languages {
            for suffix in suffixes {
                let key = "health.google." + suffix
                let value = try XCTUnwrap(LoxisL10n.localizedString(forKey: key, language: lang), "\(lang): \(key)")
                XCTAssertFalse(value.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)
                XCTAssertTrue(formatSpecifiers(in: value).isEmpty, "\(lang): \(key) must not require format arguments")
            }
        }
    }

    func testSleepDashboardCopyUsesAutomaticDetection() throws {
        let expectedCopy: [String: (title: String, missingEvidence: String)] = [
            "en": ("Sleep", "Automatic sleep detection needs a complete overnight recording."),
            "uk": ("Сон", "Для автоматичного визначення сну потрібен повний запис за ніч."),
            "de": ("Schlaf", "Die automatische Schlaferkennung benötigt eine vollständige Nachtaufzeichnung."),
            "es": ("Sueño", "La detección automática del sueño requiere un registro nocturno completo."),
            "fr": ("Sommeil", "La détection automatique du sommeil nécessite un enregistrement complet de la nuit."),
            "pl": ("Sen", "Automatyczne wykrywanie snu wymaga pełnego zapisu nocy."),
            "nl": ("Slaap", "Automatische slaapdetectie vereist een volledige nachtopname."),
        ]
        for lang in languages {
            let expected = try XCTUnwrap(expectedCopy[lang])
            XCTAssertEqual(LoxisL10n.localizedString(forKey: "health.score.dashboard_title", language: lang),
                           expected.title, lang)
            // Exact matches also guard against reintroducing manual boundary-button instructions.
            XCTAssertEqual(LoxisL10n.localizedString(forKey: "health.score.prefix.reason.missingEvidence", language: lang),
                           expected.missingEvidence, lang)
        }
    }

    func testMotionOnlySleepCopyResolvesWithoutFormatArguments() throws {
        for lang in languages {
            for key in ["health.sleep.motion_only_badge", "health.sleep.motion_only_note"] {
                let value = try XCTUnwrap(LoxisL10n.localizedString(forKey: key, language: lang))
                XCTAssertFalse(value.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty, lang)
                XCTAssertTrue(formatSpecifiers(in: value).isEmpty, lang)
            }
        }
    }

    func testCompactEnergyDashboardStringsResolveWithExpectedFormats() throws {
        let expectedFormats: [String: [String]] = [
            "baseline": [],
            "nights": ["%lld"],
            "days": ["%lld"],
            "status_progress": ["%@", "%@"],
            "reason.missingEvidence": [],
            "reason.buildingBaseline": [],
            "reason.activityUnsupported": [],
            "insight.duration": [],
            "insight.consistency": [],
            "insight.hr": [],
            "insight.hrv": [],
        ]
        for lang in languages {
            for (suffix, format) in expectedFormats {
                let key = "health.energy.card." + suffix
                let value = try XCTUnwrap(LoxisL10n.localizedString(forKey: key, language: lang), "\(lang): \(key)")
                XCTAssertFalse(value.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty, "\(lang): \(key)")
                XCTAssertEqual(formatSpecifiers(in: value), format, "\(lang): \(key)")
            }
        }
    }

    func testInfoPlistStringsParityAcrossAllLanguages() throws {
        let infoPlistPath = iosAppRoot.appendingPathComponent("Sources/Info.plist").path
        let plist = try XCTUnwrap(NSDictionary(contentsOfFile: infoPlistPath) as? [String: Any])
        XCTAssertEqual(plist["CFBundleDevelopmentRegion"] as? String, "en")

        let expectedUsageKeys = Set(plist.keys.filter { $0.hasPrefix("NS") && $0.hasSuffix("UsageDescription") })
        XCTAssertFalse(expectedUsageKeys.isEmpty)

        var tables: [String: [String: String]] = [:]
        for lang in languages {
            let path = iosAppRoot.appendingPathComponent("Sources/Resources/\(lang).lproj/InfoPlist.strings").path
            let dict = try loadStrings(at: path)
            XCTAssertEqual(Set(dict.keys), expectedUsageKeys, "InfoPlist.strings keys mismatch for '\(lang)'")
            tables[lang] = dict
        }
        try assertParity(tables: tables, suiteName: "InfoPlist.strings")
    }

    func testDiagnosticsAndWatchFSErrorsResolveCleanly() {
        for code in DiagnosticCode.allCases {
            let diag = BridgeDiagnosticMapper.diagnostic(for: code)
            XCTAssertFalse(diag.title.isEmpty, "Empty title for \(code)")
            XCTAssertFalse(diag.hint.isEmpty, "Empty hint for \(code)")
            XCTAssertNotEqual(diag.title, "diag.\(code.rawValue).title")
            XCTAssertNotEqual(diag.hint, "diag.\(code.rawValue).hint")
        }

        let errors: [WatchFSError] = [
            .invalidEndpoint,
            .invalidResponse,
            .incompatibleProtocol,
            .invalidPIN,
            .pairingRejected(remainingAttempts: nil),
            .pairingRejected(remainingAttempts: 2),
            .unauthorized,
            .transferInProgress,
            .http(503),
            .chunkChecksumMismatch,
            .fileChecksumMismatch,
            .invalidLocalFile
        ]
        for error in errors {
            let description = error.errorDescription ?? ""
            XCTAssertFalse(description.isEmpty)
            XCTAssertFalse(description.hasPrefix("watchfs.error."))
        }
    }
}
