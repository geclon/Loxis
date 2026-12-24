import XCTest
@testable import WearProxy

final class HealthWireTests:XCTestCase {
    let id="00000000-0000-4000-8000-000000000001"
    var row:HealthRecord { .init(id:id,kind:"heartRate",startMs:1,endMs:2,values:["bpm":72],source:"wear",quality:"measured") }
    func testMailboxDiscoveryStartsOnCacheMissAndStopsOnNegativeResponse() {
        XCTAssertEqual(HealthDiscovery.next(service:false, characteristic:false, completed:false), .service)
        XCTAssertEqual(HealthDiscovery.next(service:true, characteristic:false, completed:true), .characteristic)
        XCTAssertEqual(HealthDiscovery.next(service:true, characteristic:true, completed:false), .ready)
        XCTAssertEqual(HealthDiscovery.next(service:false, characteristic:false, completed:true), .unavailable)
    }
    func testPullOnEnableManualRefreshAndStaleCompletion() throws {
        let root = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: root) }
        let name = UUID().uuidString
        let defaults = try XCTUnwrap(UserDefaults(suiteName: name))
        defer { defaults.removePersistentDomain(forName: name) }
        let sync = HealthPhoneSync(defaults: defaults, root: root)
        let watch = UUID()
        var pulls = [UUID]()
        var finish: ((Bool) -> Void)?
        sync.installPull { id, authorization, done in
            XCTAssertEqual(id, watch)
            pulls.append(authorization)
            finish = done
        }
        sync.connected(watch)
        sync.syncNow { XCTAssertFalse($0) }
        XCTAssertTrue(pulls.isEmpty)
        XCTAssertTrue(sync.setEnabled(true, expectedPeerId: watch.uuidString))
        let authorization = try XCTUnwrap(pulls.first)
        XCTAssertEqual(pulls.count, 1)
        sync.pullStarted(authorization)
        XCTAssertTrue(sync.isSyncing)
        sync.pullFinished(authorization, success: true)
        finish?(true)
        XCTAssertFalse(sync.isSyncing)
        XCTAssertNotNil(sync.lastSync)
        XCTAssertTrue(try sync.summaries().isEmpty)

        var result: Bool?
        sync.syncNow { result = $0 }
        XCTAssertEqual(pulls, [authorization, authorization])
        sync.pullStarted(authorization)
        sync.connected(UUID())
        XCTAssertFalse(sync.canSync)
        XCTAssertFalse(sync.isSyncing)
        XCTAssertNil(sync.lastSync)
        sync.pullFinished(authorization, success: true)
        finish?(true)
        XCTAssertEqual(result, false)
        sync.syncNow { XCTAssertFalse($0) }
        XCTAssertEqual(pulls.count, 2)
        sync.connected(watch)
        XCTAssertEqual(pulls.count, 3)
        XCTAssertNotEqual(pulls.last, authorization)
        XCTAssertTrue(sync.setEnabled(false))
        XCTAssertNil(sync.lastSync)
    }

    func testBodyCompositionSurvivesDurablePull() throws {
        let root = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: root) }
        let name = UUID().uuidString
        let defaults = try XCTUnwrap(UserDefaults(suiteName: name))
        defer { defaults.removePersistentDomain(forName: name) }
        let sync = HealthPhoneSync(defaults: defaults, root: root)
        let watch = UUID()
        sync.connected(watch)
        XCTAssertTrue(sync.setEnabled(true, expectedPeerId: watch.uuidString))
        let bia = HealthRecord(id: id, kind: "bia", startMs: 1, endMs: 2,
            values: ["bodyFatPercent": 22.5, "skeletalMuscleMassKg": 31, "totalBodyWaterLiters": 40],
            source: "samsung", quality: "measured")
        let saved = expectation(description: "Acknowledged after persistence")
        sync.persist(try HealthWire.records(bia), from: watch) { recordID in
            XCTAssertEqual(recordID, bia.id)
            saved.fulfill()
        }
        wait(for: [saved], timeout: 5)
        XCTAssertEqual(try sync.summaries(), [bia])
        XCTAssertEqual(try HealthPhoneSync(defaults: defaults, root: root).record(id: id), bia)
    }

    func testSettingsProposalRequiresPinnedConnectionAndOmitsPrivateControls() throws {
        let root = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at:root) }
        let name = UUID().uuidString
        let defaults = UserDefaults(suiteName:name)!
        defer { defaults.removePersistentDomain(forName:name) }
        let sync = HealthPhoneSync(defaults:defaults,root:root)
        let watch = UUID()
        var payload: Data?
        sync.connected(watch) { data, _, done in payload = data; done(true) }
        sync.proposeSettings(HealthSettingsProposal(), expectedPeerId:watch.uuidString) { XCTAssertFalse($0) }
        XCTAssertNil(payload)
        XCTAssertTrue(sync.setEnabled(true,expectedPeerId:watch.uuidString))
        sync.proposeSettings(HealthSettingsProposal(), expectedPeerId:watch.uuidString) { XCTAssertTrue($0) }
        let object = try JSONSerialization.jsonObject(with:XCTUnwrap(payload))
        let request = try XCTUnwrap(object as? [String:Any])
        let settings = try XCTUnwrap(request["settings"] as? [String:Any])
        XCTAssertEqual(request["type"] as? String, "settings")
        XCTAssertEqual(settings["hr"] as? String, "EVERY_10_MIN_STILL")
        XCTAssertEqual(Set(settings.keys), ["hr","stress","sleep","oxygen","temperature","start","end","high","low"])
    }
    func testLocalProfileIndependentOfSyncAndErased() throws {
        let root = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at:root) }
        let defaults = UserDefaults(suiteName:UUID().uuidString)!
        let sync = HealthPhoneSync(defaults:defaults,root:root)
        let profile = HealthUserProfile(heightCm:175,weightKg:70,sex:"male",age:30)
        try sync.saveProfile(profile)
        XCTAssertEqual(try sync.localProfile(),profile)
        XCTAssertFalse(sync.isEnabled)
        try sync.erase()
        XCTAssertNil(try sync.localProfile())
    }
    func testSameGoldenBytesAsKotlin() throws {
        let json=#"{"records":[{"endMs":2,"id":"00000000-0000-4000-8000-000000000001","kind":"heartRate","quality":"measured","source":"wear","startMs":1,"values":{"bpm":72}}],"type":"records","v":1}"#
        XCTAssertEqual(try HealthWire.records(row),Data(json.utf8))
        XCTAssertEqual(try HealthWire.decodeRecords(Data(json.utf8)),[row])
        XCTAssertEqual(String(decoding:try HealthWire.ack(id),as:UTF8.self),"{\"ids\":[\""+id+"\"],\"type\":\"ack\",\"v\":1}")
        XCTAssertEqual(String(decoding:try HealthWire.remote("heartRate",nil,id:id),as:UTF8.self),
            "{\"measurement\":\"heartRate\",\"requestId\":\""+id+"\",\"type\":\"measure\",\"v\":1}")
    }
    func testRefusesMalformedAndOversize() throws {
        let json=String(decoding:try HealthWire.records(row),as:UTF8.self)
        for bad in [json.replacingOccurrences(of:"heartRate",with:"unknown"),json+"x",json.replacingOccurrences(of:"\"bpm\":72",with:"\"bpm\":70,\"bpm\":72"),
            json.replacingOccurrences(of:"\"startMs\":1",with:"\"startMs\":4"),
            json.replacingOccurrences(of:"\"v\":1",with:"\"extra\":1,\"v\":1"),
            json.replacingOccurrences(of:"\"bpm\":72",with:"\"bpm\":\"72\""),String(repeating:" ",count:40961)] {
            XCTAssertThrowsError(try HealthWire.decodeRecords(Data(bad.utf8)))
        }
        XCTAssertThrowsError(try HealthWire.remote("invalid",nil))
        XCTAssertThrowsError(try HealthWire.remote(nil,.init(heightCm:175,weightKg:70,sex:"x",age:20)))
    }
    func testMTU23And185CursorRejectsGapsAndMixedTransfers() throws {
        let data=try HealthWire.records(row)
        for mtu in [23,185] {
            var cursor=HealthReadCursor(),pos=0
            while pos<data.count {
                let n=min(mtu-7,176,data.count-pos)
                let part=Data([1,UInt8(truncatingIfNeeded:pos),UInt8(pos>>8),UInt8(truncatingIfNeeded:data.count),UInt8(data.count>>8)])+data.subdata(in:pos..<(pos+n))
                XCTAssertEqual(try cursor.accept(part),pos+n==data.count)
                XCTAssertThrowsError(try cursor.accept(part))
                pos+=n
                XCTAssertEqual(cursor.next,Data([1,UInt8(truncatingIfNeeded:pos),UInt8(pos>>8)]))
            }
            XCTAssertEqual(cursor.buffer,data)
        }
        var cursor=HealthReadCursor()
        XCTAssertThrowsError(try cursor.accept(Data([1,1,0,3,0,0])))
        XCTAssertThrowsError(try cursor.accept(Data([1,0,0,255,255,0])))
    }
    func testDurableDedupAndExplicitErase() throws {
        let dir=FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString,isDirectory:true)
        defer {try? FileManager.default.removeItem(at:dir)}
        let a=HealthInbox(dir);try a.commit(row)
        let b=HealthInbox(dir);try b.commit(row);XCTAssertEqual(try b.records(),[row])
        let altered=HealthRecord(id:id,kind:"heartRate",startMs:1,endMs:2,values:["bpm":73],source:"wear",quality:"measured")
        XCTAssertThrowsError(try b.commit(altered))
        try b.erase();XCTAssertEqual(try a.records(),[])
    }
    func testOptInPinsPresentedPeerAndClearsOnRevocation() throws {
        let name=UUID().uuidString;let defaults=UserDefaults(suiteName:name)!;defer{defaults.removePersistentDomain(forName:name)}
        let s=HealthPhoneSync(defaults:defaults,root:FileManager.default.temporaryDirectory)
        let a=UUID(),b=UUID()
        XCTAssertFalse(s.setEnabled(true,expectedPeerId:a.uuidString))
        s.connected(a);XCTAssertFalse(s.setEnabled(true,expectedPeerId:b.uuidString));XCTAssertTrue(s.setEnabled(true,expectedPeerId:a.uuidString))
        s.connected(b);XCTAssertFalse(s.allowed(b));XCTAssertFalse(s.allowed(a))
        s.connected(a);XCTAssertTrue(s.allowed(a));s.setEnabled(false);XCTAssertFalse(s.allowed(a))
    }
}
