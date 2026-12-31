import Foundation
import XCTest
@testable import WearProxy

final class HealthDashboardLocalizationTests: XCTestCase {
    private let languages = ["en", "uk", "de", "es", "fr", "pl", "nl"]

    private func source(_ name: String) throws -> String {
        let root = URL(fileURLWithPath: #filePath)
            .deletingLastPathComponent()
            .deletingLastPathComponent()
            .deletingLastPathComponent()
        return try String(contentsOf: root.appendingPathComponent("Sources/UI/Health/\(name)"), encoding: .utf8)
    }

    // The UI is compiled by the app, not the Swift package. Validate its source
    // references as well as bundle contents; parity alone missed the raw English titles.
    func testDashboardDisplayKeysResolveInEverySupportedLanguage() throws {
        let text = try source("HealthDashboardView.swift") + source("HealthVitalsGridView.swift")
        let pattern = try NSRegularExpression(pattern: #""(health\.(?:dashboard|vital|history|field|unit)\.[A-Za-z0-9_]+)""#)
        let keys = Set(pattern.matches(in: text, range: NSRange(text.startIndex..<text.endIndex, in: text)).compactMap { match in
            Range(match.range(at: 1), in: text).map { String(text[$0]) }
        })
        XCTAssertFalse(keys.isEmpty)
        for key in keys.sorted() {
            for language in languages {
                let value = try XCTUnwrap(LoxisL10n.localizedString(forKey: key, language: language), "\(language): \(key)")
                XCTAssertFalse(value.isEmpty, "\(language): \(key)")
                XCTAssertNotEqual(value, key, "\(language): \(key)")
            }
        }
    }

    func testPreviouslyUntranslatedDashboardTextUsesLocalization() throws {
        let vitals = try source("HealthVitalsGridView.swift")
        let start = try XCTUnwrap(vitals.range(of: "static func metricTitle(for kind: String)"))
        let end = try XCTUnwrap(vitals.range(of: "static func metricIcon(for kind: String)", range: start.upperBound..<vitals.endIndex))
        let titleFunction = String(vitals[start.lowerBound..<end.lowerBound])
        XCTAssertNil(titleFunction.range(of: #"\breturn\s+"[^"\n]+""#, options: .regularExpression))
        XCTAssertFalse(vitals.contains("Text(\"Latest Vitals\")"))
        XCTAssertFalse(vitals.contains("Button(\"Customize\")"))
        XCTAssertFalse(vitals.contains("% asleep\""))
        XCTAssertFalse(vitals.contains("d ago\""))

        let dashboard = try source("HealthDashboardView.swift")
        XCTAssertFalse(dashboard.contains("Text(\"Measure on Watch\")"))
        XCTAssertFalse(dashboard.contains("Text(\"History\")"))
        XCTAssertFalse(dashboard.contains("historyRow(\"All Measurements"))
        XCTAssertFalse(dashboard.contains("historyRow(\"Body Composition History\""))
        XCTAssertFalse(dashboard.contains("historyRow(\"ECG Library\""))
    }
}
