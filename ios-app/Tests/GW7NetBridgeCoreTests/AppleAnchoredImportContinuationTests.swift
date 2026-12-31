import XCTest
@testable import WearProxy

final class AppleAnchoredImportContinuationTests: XCTestCase {
    func testManualContinuationReachesSelectedSampleAfter512UnrelatedObjects() async throws {
        let root = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at:root) }
        let phone = HealthPhoneSync(root:root)
        let selected = "org.example.chosen", other = "org.example.unrelated"
        try phone.configureAppleImport(enabled:true,sources:[selected])
        let generation = try phone.externalImportGeneration(source:"appleHealthImport")
        let key = "scoped-v2:\(AppleHealthImportSchema.sourceID(selected)):heartRate"
        func sample(_ source:String) -> AppleHealthImportSchema.Sample {
            .init(kind:"heartRate",sourceBundle:source,startMs:1000,endMs:1100,
                  value:67,unit:"bpm",uuid:UUID().uuidString)
        }
        let unrelated = (0..<512).map { _ in sample(other) }
        let chosen = sample(selected)
        let rows = unrelated + [chosen]
        var visited: [Int] = []
        func run() async throws -> AppleAnchoredImport.Totals {
            let saved = try phone.appleAnchor(type:key,generation:generation)
            return try await AppleAnchoredImport.drain(initial:saved,current:{},fetch:{ anchor in
                let page = Int(anchor?.first ?? 0)
                visited.append(page)
                let raw = Array(rows.dropFirst(page * 128).prefix(128))
                let result = AppleAnchoredImport.normalized(raw,allowed:[selected])
                return .init(rows:result.rows,deleted:[],anchor:Data([UInt8(page + 1)]),
                             count:raw.count,rejected:result.rejected)
            },apply:{ page,previous in
                let inserted = page.rows.isEmpty ? 0 : try phone.commitExternalImport(
                    page.rows,generation:generation,source:"appleHealthImport",appleRoute:.direct)
                try phone.advanceAppleAnchor(type:key,old:previous,new:page.anchor,generation:generation)
                return inserted
            })
        }

        let first = try await run()
        XCTAssertEqual(visited,[0,1,2,3])
        XCTAssertEqual(first.inserted,0); XCTAssertEqual(first.skipped,0)
        XCTAssertTrue(first.moreMayRemain)
        XCTAssertEqual(try phone.appleAnchor(type:key,generation:generation),Data([4]))
        XCTAssertTrue(try phone.summaries().isEmpty)

        let next = try await run()
        XCTAssertEqual(visited,[0,1,2,3,4])
        XCTAssertEqual(next.inserted,1); XCTAssertEqual(next.skipped,0)
        XCTAssertFalse(next.moreMayRemain)
        let expected = try AppleHealthImportSchema.record(chosen,allowed:[selected])
        XCTAssertEqual(try phone.summaries().map(\.id),[expected.id])
    }

    func testFullDeletionOnlyLastPageIsPartialEvenWhenOtherChannelFinishes() async throws {
        var applied = 0
        let deletion = try await AppleAnchoredImport.drain(initial:nil,current:{},fetch:{ old in
            let page = Int(old?.first ?? 0)
            return .init(rows:[],deleted:(0..<128).map { "deleted-\(page)-\($0)" },
                         anchor:Data([UInt8(page + 1)]),count:128)
        },apply:{ page,_ in applied += page.deleted.count; return 0 })
        XCTAssertTrue(deletion.moreMayRemain); XCTAssertEqual(applied,512)
        let finished = try await AppleAnchoredImport.drain(initial:nil,current:{},fetch:{ _ in
            .init(rows:[],deleted:[],anchor:Data([1]),count:1,rejected:1)
        },apply:{ _,_ in 0 })
        XCTAssertFalse(finished.moreMayRemain)
        for order in [[deletion,finished],[finished,deletion]] {
            var all = AppleAnchoredImport.Totals()
            for channel in order { all.merge(channel) }
            XCTAssertTrue(all.moreMayRemain)
            XCTAssertEqual(all.inserted,0); XCTAssertEqual(all.skipped,1)
        }
    }
}
