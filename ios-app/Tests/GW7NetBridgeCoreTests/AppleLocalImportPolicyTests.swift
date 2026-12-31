import XCTest
@testable import WearProxy

final class AppleLocalImportPolicyTests: XCTestCase {
    private let source = "org.example.health"
    private func heartRateAnchorKey(for bundle:String) -> String {
        "scoped-v2:\(AppleHealthImportSchema.sourceID(bundle)):HKQuantityTypeIdentifierHeartRate"
    }
    private func sample(_ kind:String = "heartRate", _ unit:String = "bpm", _ value:Double = 67,
                        from:String? = nil, id:String? = nil, end:Int64 = 1100) -> AppleHealthImportSchema.Sample {
        .init(kind:kind,sourceBundle:from ?? source,startMs:1000,endMs:end,value:value,unit:unit,uuid:id)
    }
    func testUnitsSourceDedupAndWireRejection() throws {
        let r = try AppleHealthImportSchema.record(sample(),allowed:[source])
        XCTAssertEqual(try AppleHealthImportSchema.record(sample(),allowed:[source]),r)
        XCTAssertThrowsError(try AppleHealthImportSchema.record(sample("heartRate","count",67),allowed:[source]))
        XCTAssertThrowsError(try AppleHealthImportSchema.record(sample(from:"com.loxis.app"),allowed:["com.loxis.app"]))
        XCTAssertThrowsError(try AppleHealthImportSchema.record(sample(),allowed:[]))
        XCTAssertThrowsError(try HealthWire.records(r))
        XCTAssertTrue(HealthShortcutsSelection.localMeasured([r]).isEmpty)
        let raw = try XCTUnwrap(try JSONSerialization.jsonObject(with:JSONEncoder().encode(r)) as? [String:Any])
        let packet = try JSONSerialization.data(withJSONObject:["v":1,"type":"records","records":[raw]])
        XCTAssertThrowsError(try HealthWire.decodeRecords(packet))
    }
    func testMalformedAndDuplicateJSONAndBoundedInput() {
        for bad in ["{\"v\":1,\"v\":1,\"samples\":[]}", "{\"v\":2,\"samples\":[]}",String(repeating:" ",count:131073)] {
            XCTAssertThrowsError(try AppleHealthImportSchema.parse(Data(bad.utf8),allowed:[source]))
        }
    }
    func testWorkoutProjectionIndependentOfImportOrder() throws {
        let w = try AppleHealthImportSchema.record(sample("workout","mode",0,end:121000),allowed:[source])
        let native = HealthRecord(id:UUID().uuidString.lowercased(),kind:"workoutSessionV1",startMs:w.startMs,endMs:w.endMs,
            values:w.values,source:"wear",quality:"measured")
        for arr in [[native,w],[w,native]] { XCTAssertEqual(HealthLocalImportPolicy.visibleWorkouts(in:arr).map(\.id),[native.id]) }
        let stage = try AppleHealthImportSchema.record(sample("sleepStage","stage",2,end:11000),allowed:[source])
        XCTAssertFalse(stage.isSleepFeature); XCTAssertFalse(HealthLocalImportPolicy.isNative(stage.source))
    }
    func testConsentScopeAndEraseWithoutWatch() throws {
        let url = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at:url) }
        let phone = HealthPhoneSync(root:url)
        XCTAssertThrowsError(try phone.externalImportGeneration(source:"appleHealthImport"))
        try phone.configureAppleImport(enabled:true,sources:[source])
        let a = try phone.externalImportGeneration(source:"appleHealthImport")
        let r = try AppleHealthImportSchema.record(sample(),allowed:[source])
        XCTAssertEqual(try phone.commitExternalImport([r],generation:a,source:"appleHealthImport"),1)
        XCTAssertEqual(try phone.commitExternalImport([r],generation:a,source:"appleHealthImport"),0)
        XCTAssertEqual(try phone.summaries().map(\.id),[r.id])
        XCTAssertTrue(try phone.dashboardSnapshot().analyticsRecords.isEmpty)
        try phone.configureAppleImport(sources:[])
        XCTAssertTrue(try phone.summaries().isEmpty)
        XCTAssertThrowsError(try phone.commitExternalImport([r],generation:a,source:"appleHealthImport"))
        try phone.erase()
        XCTAssertTrue(try phone.summaries().isEmpty); XCTAssertFalse(phone.appleImportEnabled)
    }

    func testMixedAnchoredPageAdvancesThenImportsNextPageAndMetric() async throws {
        let url = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at:url) }
        let phone = HealthPhoneSync(root:url)
        try phone.configureAppleImport(enabled:true,sources:[source])
        let token = try phone.externalImportGeneration(source:"appleHealthImport")
        var stored = 0, invalid = 0
        for kind in ["heartRate","spo2"] {
            let raw: [[AppleHealthImportSchema.Sample]] = kind == "heartRate"
                ? [[sample(id:UUID().uuidString),sample("heartRate","bpm",301,id:UUID().uuidString)],
                   [sample("heartRate","bpm",71,id:UUID().uuidString)]]
                : [[sample("spo2","percent",97,id:UUID().uuidString)]]
            var i = 0
            let totals = try await AppleAnchoredImport.drain(initial:nil,current:{},fetch:{ old in
                XCTAssertEqual(old, i == 0 ? nil : Data([UInt8(i)]))
                let page = AppleAnchoredImport.normalized(raw[i],allowed:[self.source]); i += 1
                // 128 queried objects incl. nonselected-source samples on the first HR page.
                return .init(rows:page.rows,deleted:[],anchor:Data([UInt8(i)]),count:i < raw.count ? 128 : raw[i-1].count,rejected:page.rejected)
            },apply:{ page,old in
                let n = try phone.commitExternalImport(page.rows,generation:token,source:"appleHealthImport",appleRoute:.direct)
                try phone.advanceAppleAnchor(type:kind,old:old,new:page.anchor,generation:token)
                return n
            })
            stored += totals.inserted; invalid += totals.rejected
            XCTAssertEqual(try phone.appleAnchor(type:kind,generation:token),Data([UInt8(raw.count)]))
        }
        XCTAssertEqual(stored,3); XCTAssertEqual(invalid,1)
        XCTAssertEqual(try phone.summaries().count,3)
    }
    func testFailedCommitNeverAdvancesAnchoredCursor() async throws {
        var fetches = 0
        do {
            _ = try await AppleAnchoredImport.drain(initial:nil,current:{},fetch:{ _ in
                fetches += 1
                return .init(rows:[],deleted:[],anchor:Data([1]),count:128)
            },apply:{ _,_ in throw HealthWire.Error.full })
            XCTFail("Store failure must escape without acknowledgement")
        } catch HealthWire.Error.full { }
        XCTAssertEqual(fetches,1)
    }
    func testLastSourceDeletionRequiresNoLiveSamplesAndIsScoped() async throws {
        let url = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at:url) }
        let other = "org.example.second", phone = HealthPhoneSync(root:url)
        try phone.configureAppleImport(enabled:true,sources:[source,other])
        let token = try phone.externalImportGeneration(source:"appleHealthImport")
        let r = try AppleHealthImportSchema.record(sample(id:UUID().uuidString),allowed:[source])
        _ = try phone.commitExternalImport([r],generation:token,source:"appleHealthImport",appleRoute:.direct)
        try phone.removeAppleImportedIDs([r.id],generation:token,sourceID:AppleHealthImportSchema.sourceID(other))
        XCTAssertEqual(try phone.summaries().map(\.id),[r.id])
        let old = Data([1]), new = Data([2]), key = heartRateAnchorKey(for:source)
        try phone.advanceAppleAnchor(type:key,old:nil,new:old,generation:token)
        _ = try await AppleAnchoredImport.drain(initial:old,current:{},fetch:{ seen in
            XCTAssertEqual(seen,old); return .init(rows:[],deleted:[r.id],anchor:new,count:1)
        },apply:{ batch,prior in
            try phone.removeAppleImportedIDs(batch.deleted,generation:token,sourceID:AppleHealthImportSchema.sourceID(self.source))
            try phone.advanceAppleAnchor(type:key,old:prior,new:batch.anchor,generation:token); return 0
        })
        XCTAssertTrue(try phone.summaries().isEmpty)
        try phone.configureAppleImport(sources:[other]); try phone.configureAppleImport(sources:[source,other])
        let next = try phone.externalImportGeneration(source:"appleHealthImport")
        XCTAssertEqual(try phone.appleAnchor(type:key,generation:next),new)
    }
    func testDirectAndAnonymousShortcutNeverDuplicateOrMergeCanonicalUUIDs() throws {
        let url = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at:url) }
        let phone = HealthPhoneSync(root:url)
        try phone.configureAppleImport(enabled:true,sources:[source])
        let token = try phone.externalImportGeneration(source:"appleHealthImport")
        let pair = try (0..<2).map { _ in try AppleHealthImportSchema.record(sample(id:UUID().uuidString),allowed:[source]) }
        let anonymous = try AppleHealthImportSchema.record(sample(),allowed:[source])
        XCTAssertEqual(try phone.commitExternalImport(pair,generation:token,source:"appleHealthImport",appleRoute:.direct),2)
        XCTAssertThrowsError(try phone.commitExternalImport([anonymous],generation:token,source:"appleHealthImport",appleRoute:.shortcut))
        try phone.setAppleImportRoute(.shortcut,for:source)
        let next = try phone.externalImportGeneration(source:"appleHealthImport")
        XCTAssertNotEqual(next,token)
        XCTAssertEqual(phone.appleImportCutoffs(for:source),["heartRate":1000])
        XCTAssertEqual(try phone.commitExternalImport([anonymous],generation:next,source:"appleHealthImport",appleRoute:.shortcut),0)
        let older = AppleHealthImportSchema.Sample(kind:"spo2",sourceBundle:source,startMs:500,endMs:500,value:97,unit:"percent",uuid:nil)
        let oxygen = try AppleHealthImportSchema.record(older,allowed:[source])
        XCTAssertEqual(try phone.commitExternalImport([oxygen],generation:next,source:"appleHealthImport",appleRoute:.shortcut),1)
        try phone.removeAppleImportedIDs([pair[0].id],generation:next,sourceID:AppleHealthImportSchema.sourceID(source))
        XCTAssertEqual(Set(try phone.summaries().map(\.id)),[pair[1].id,oxygen.id])
    }
    func testShortcutFirstRequiresExplicitSwitchBeforeDirectIngestion() throws {
        let url = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at:url) }
        let phone = HealthPhoneSync(root:url)
        try phone.configureAppleImport(enabled:true,sources:[source])
        let token = try phone.externalImportGeneration(source:"appleHealthImport")
        let anonymous = try AppleHealthImportSchema.record(sample(),allowed:[source])
        let canonical = try AppleHealthImportSchema.record(sample(id:UUID().uuidString),allowed:[source])
        XCTAssertEqual(try phone.commitExternalImport([anonymous],generation:token,source:"appleHealthImport",appleRoute:.shortcut),1)
        XCTAssertEqual(try phone.commitExternalImport([canonical],generation:token,source:"appleHealthImport",appleRoute:.direct),0)
        try phone.setAppleImportRoute(.direct,for:source)
        let next = try phone.externalImportGeneration(source:"appleHealthImport")
        XCTAssertEqual(try phone.commitExternalImport([canonical],generation:next,source:"appleHealthImport",appleRoute:.direct),0)
        XCTAssertEqual(try phone.summaries().map(\.id),[anonymous.id])
    }
    func testDeletedLastCanonicalSampleCannotReturnOnChannelSwitch() throws {
        let url = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at:url) }
        let phone = HealthPhoneSync(root:url)
        try phone.configureAppleImport(enabled:true,sources:[source])
        let token = phone.appleImportGeneration
        let canonical = try AppleHealthImportSchema.record(sample(id:UUID().uuidString),allowed:[source])
        _ = try phone.commitExternalImport([canonical],generation:token,source:"appleHealthImport",appleRoute:.direct)
        try phone.removeAppleImportedIDs([canonical.id],generation:token,sourceID:AppleHealthImportSchema.sourceID(source))
        try phone.setAppleImportRoute(.shortcut,for:source)
        let anonymous = try AppleHealthImportSchema.record(sample(),allowed:[source])
        XCTAssertEqual(try phone.commitExternalImport([anonymous],generation:phone.appleImportGeneration,
                                                      source:"appleHealthImport",appleRoute:.shortcut),0)
        XCTAssertTrue(try phone.summaries().isEmpty)
    }
    @MainActor func testRevokingSourceInvalidatesVisibilityBeforeReturning() throws {
        let url = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at:url) }
        let phone = HealthPhoneSync(root:url)
        try phone.configureAppleImport(enabled:true,sources:[source])
        let token = phone.appleImportGeneration
        let seen = expectation(description:"synchronous generation-changed event")
        let observer = NotificationCenter.default.addObserver(forName:HealthPhoneSync.appleImportVisibilityDidChange,object:nil,queue:nil) { note in
            guard (note.object as? HealthPhoneSync) === phone else { return }
            XCTAssertTrue(Thread.isMainThread)
            XCTAssertGreaterThan(phone.appleImportGeneration,token)
            XCTAssertTrue(phone.appleImportSources.isEmpty)
            seen.fulfill()
        }
        defer { NotificationCenter.default.removeObserver(observer) }
        try phone.configureAppleImport(sources:[])
        wait(for:[seen],timeout:0)
    }

    func testProtectedFileImportCannotResumeAfterLockOrErase() throws {
        let url = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at:url) }
        let phone = HealthPhoneSync(root:url)
        let row = HealthRecord(id:UUID().uuidString.lowercased(),kind:"ecg",startMs:0,endMs:30000,
                               values:["durationSec":30,"sampleRateHz":250],source:"fileImport",quality:"measured",
                               payloadBase64:Data(count:15000).base64EncodedString())
        let token = try phone.externalImportGeneration(source:"fileImport")
        phone.refreshPin(available:false); phone.refreshPin(available:true)
        XCTAssertThrowsError(try phone.commitExternalImport([row],generation:token,source:"fileImport"))
        let next = try phone.externalImportGeneration(source:"fileImport")
        XCTAssertEqual(try phone.commitExternalImport([row],generation:next,source:"fileImport"),1)
        XCTAssertEqual(try phone.record(id:row.id),row)
        XCTAssertThrowsError(try HealthWire.records(row))
        try phone.erase()
        XCTAssertThrowsError(try phone.commitExternalImport([row],generation:next,source:"fileImport"))
        XCTAssertTrue(try phone.records().isEmpty)
    }
    func testAnchorCASFailureAndExternalWritesReserveNativeCapacity() throws {
        let url = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at:url) }
        let phone = HealthPhoneSync(root:url,recordLimit:4)
        try phone.configureAppleImport(enabled:true,sources:[source])
        let token = try phone.externalImportGeneration(source:"appleHealthImport")
        let other = "org.other.health"
        let keyA = heartRateAnchorKey(for:source), keyB = heartRateAnchorKey(for:other)
        try phone.advanceAppleAnchor(type:keyA,old:nil,new:Data([1]),generation:token)
        XCTAssertThrowsError(try phone.advanceAppleAnchor(type:keyA,old:nil,new:Data([2]),generation:token))
        XCTAssertEqual(try phone.appleAnchor(type:keyA,generation:token),Data([1]))
        let rows = try (0..<4).map {
            try AppleHealthImportSchema.record(sample("heartRate","bpm",Double(62+$0)),allowed:[source])
        }
        XCTAssertEqual(try phone.commitExternalImport(Array(rows.prefix(3)),generation:token,source:"appleHealthImport"),3)
        XCTAssertThrowsError(try phone.commitExternalImport([rows[3]],generation:token,source:"appleHealthImport"))
        try phone.configureAppleImport(sources:[source,other])
        let next = try phone.externalImportGeneration(source:"appleHealthImport")
        XCTAssertNotEqual(next,token)
        XCTAssertEqual(try phone.appleAnchor(type:keyA,generation:next),Data([1]))
        XCTAssertNil(try phone.appleAnchor(type:keyB,generation:next))
        // Supply the correct prior values: only the stale generation should cause rejection.
        XCTAssertThrowsError(try phone.advanceAppleAnchor(type:keyA,old:Data([1]),new:Data([3]),generation:token))
        XCTAssertThrowsError(try phone.advanceAppleAnchor(type:keyB,old:nil,new:Data([3]),generation:token))
        try phone.advanceAppleAnchor(type:keyB,old:nil,new:Data([2]),generation:next)
        XCTAssertEqual(try phone.appleAnchor(type:keyB,generation:next),Data([2]))
        XCTAssertEqual(try phone.appleAnchor(type:keyA,generation:next),Data([1]))
        try phone.erase()
        XCTAssertFalse(phone.appleImportEnabled)
    }
}
