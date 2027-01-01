import XCTest
@testable import WearProxy

final class DiagnosticLogTextTests: XCTestCase {
    func testAllRetainedLinesAreExportedInOrderAsUTF8() {
        let lines = (0..<2_000).map { "[10:00] Запис \($0)" }
        XCTAssertEqual(DiagnosticLogText.render(lines), lines.joined(separator: "\n") + "\n")
        XCTAssertEqual(DiagnosticLogText.render([]), "")
    }

    func testActiveCredentialIsRemovedEvenWithoutFieldName() {
        XCTAssertEqual(DiagnosticLogText.render(["unexpected exact-current-token"], secrets: ["exact-current-token"]),
                       "unexpected [redacted]\n")
    }

    func testCredentialsAreScrubbedButDiagnosticContextIsRetained() {
        let text = DiagnosticLogText.render([
            "bridge ready — 2 streams",
            "Authorization: Bearer test-a-secret",
            "Cookie: session=test-b-secret; other=test-c-secret",
            "refresh_token=test-d-secret retries=2",
            "clientSecret: \"test-e-secret with spaces\" error=401",
            "url=https://person:test-f-secret@localhost/path?token=test-g-secret&retry=3"
        ])
        for secret in ["test-a-secret", "test-b-secret", "test-c-secret", "test-d-secret",
                       "test-e-secret", "test-f-secret", "test-g-secret"] {
            XCTAssertFalse(text.contains(secret))
        }
        XCTAssertTrue(text.contains("bridge ready — 2 streams"))
        XCTAssertTrue(text.contains("retries=2"))
        XCTAssertTrue(text.contains("error=401"))
        XCTAssertTrue(text.contains("retry=3"))
    }
}
