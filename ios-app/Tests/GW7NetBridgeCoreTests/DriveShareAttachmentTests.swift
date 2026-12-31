import Foundation
import UniformTypeIdentifiers
import XCTest
@testable import WearProxy

final class DriveShareAttachmentTests: XCTestCase {
    private let fm = FileManager.default
    private var root: URL!

    override func setUpWithError() throws {
        root = fm.temporaryDirectory.appendingPathComponent(UUID().uuidString, isDirectory: true)
        try fm.createDirectory(at: root, withIntermediateDirectories: false)
    }

    override func tearDownWithError() throws { try fm.removeItem(at: root) }

    func testFilesURLOnlyCopies19MiBAPKNotLocatorAndSurvivesSourceRemoval() async throws {
        let file = root.appendingPathComponent("Тест 19 MB.apk")
        // Deterministic ZIP_STORED APK-shaped fixture with one inert file, no code/manifest.
        let header = Data(base64Encoded: "UEsDBBQAAAAAAAAAIVD1lzZ2AAAwAQAAMAELAAAAZml4dHVyZS5iaW4=")!
        let footer = Data(base64Encoded: "UEsBAhQAFAAAAAAAAAAhUPWXNnYAADABAAAwAQsAAAAAAAAAAAAAAIABAAAAAGZpeHR1cmUuYmluUEsFBgAAAAABAAEAOQAAACkAMAEAAA==")!
        try header.write(to: file)
        let handle = try FileHandle(forWritingTo: file)
        try handle.seekToEnd()
        let block = Data(repeating: 65, count: 1024 * 1024)
        for _ in 0..<19 { try handle.write(contentsOf: block) }
        try handle.write(contentsOf: footer)
        try handle.close()
        let expected = try Data(contentsOf: file, options: .mappedIfSafe)
        let provider = NSItemProvider(item: file as NSURL, typeIdentifier: UTType.fileURL.identifier)
        let staged = try await DriveShareAttachment.stage(provider, excludingReferenceRoots: [])
        defer { try? fm.removeItem(at: staged.deletingLastPathComponent()) }
        try fm.removeItem(at: file)
        XCTAssertEqual(staged.lastPathComponent, "Тест 19 MB.apk")
        XCTAssertEqual(expected.count, 19_923_064)
        XCTAssertEqual(try Data(contentsOf: staged, options: .mappedIfSafe), expected)
    }

    func testEncodedLocalFileURLAndOrdinaryContentAreStagedAsFiles() async throws {
        let file = root.appendingPathComponent("test.txt")
        let bytes = Data("document bytes".utf8)
        try bytes.write(to: file)
        let pointer = NSItemProvider(item: file.dataRepresentation as NSData, typeIdentifier: UTType.fileURL.identifier)
        let content = NSItemProvider()
        content.registerFileRepresentation(forTypeIdentifier: UTType.plainText.identifier, fileOptions: [], visibility: .all) { done in
            done(file, false, nil); return nil
        }
        let fallback = NSItemProvider(item: file as NSURL, typeIdentifier: UTType.fileURL.identifier)
        fallback.registerFileRepresentation(forTypeIdentifier: UTType.data.identifier, fileOptions: [], visibility: .all) { done in
            done(nil, false, CocoaError(.fileReadNoSuchFile)); return nil
        }
        for provider in [pointer, content, fallback] {
            let staged = try await DriveShareAttachment.stage(provider, excludingReferenceRoots: [])
            defer { try? fm.removeItem(at: staged.deletingLastPathComponent()) }
            XCTAssertEqual(try Data(contentsOf: staged), bytes)
        }
    }

    func testRejectsWebsiteDirectorySymlinkAndPrivateReference() async throws {
        let file = root.appendingPathComponent("private.txt")
        try Data("not shareable".utf8).write(to: file)
        let link = root.appendingPathComponent("link")
        try fm.createSymbolicLink(at: link, withDestinationURL: file)
        let website = URL(string: "https://example.invalid/file.apk")!
        let cases: [(URL, String, [URL])] = [
            (website, UTType.url.identifier, []), (website, UTType.fileURL.identifier, []),
            (root, UTType.fileURL.identifier, []), (link, UTType.fileURL.identifier, []),
            (file, UTType.fileURL.identifier, [root])
        ]
        for (url, type, exclusions) in cases {
            let provider = NSItemProvider(item: url as NSURL, typeIdentifier: type)
            do {
                let unexpected = try await DriveShareAttachment.stage(provider, excludingReferenceRoots: exclusions)
                try? fm.removeItem(at: unexpected.deletingLastPathComponent())
                XCTFail("Unexpectedly staged \(url.lastPathComponent)")
            } catch { /* Never queues a locator, directory, symlink or private payload. */ }
        }
    }
}
