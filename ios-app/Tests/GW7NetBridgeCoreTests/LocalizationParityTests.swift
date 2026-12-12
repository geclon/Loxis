import Foundation
import XCTest
@testable import WearProxy

final class LocalizationParityTests: XCTestCase {
    private let languages = ["en", "uk", "de", "es", "fr", "pl"]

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
        guard let regex = try? NSRegularExpression(pattern: "%(?:\\d+\\$)?(?:ll|l|h)?[@duifcs]") else {
            return []
        }
        let range = NSRange(stripped.startIndex..<stripped.endIndex, in: stripped)
        return regex.matches(in: stripped, range: range).compactMap { match in
            Range(match.range, in: stripped).map { String(stripped[$0]) }
        }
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
