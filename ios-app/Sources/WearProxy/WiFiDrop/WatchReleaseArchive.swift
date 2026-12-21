import Compression
import Foundation

/// Reads only the root APK from a Loxis watch release ZIP. No paths from the
/// archive are written to disk, and both the input and decoded size are bounded.
enum WatchReleaseArchive {
    enum ArchiveError: Error { case invalidArchive, missingAPK }

    private struct Entry {
        let method: Int
        let flags: Int
        let crc: UInt32
        let compressedSize: Int
        let size: Int
        let localOffset: Int
    }

    private static let apkName = Data("Loxis-WearOS.apk".utf8)
    private static let maximumSize = LoxisRelease.maximumWatchDownloadSize

    static func extractAPK(from archive: Data) throws -> Data {
        guard archive.count <= maximumSize else { throw ArchiveError.invalidArchive }
        let (entry, directoryOffset) = try findAPK(in: archive)
        let offset = entry.localOffset
        guard offset <= directoryOffset - 30,
              try integer(archive, offset, bytes: 4) == 0x04034b50,
              try integer(archive, offset + 6, bytes: 2) == entry.flags,
              try integer(archive, offset + 8, bytes: 2) == entry.method else { throw ArchiveError.invalidArchive }
        let nameLength = try integer(archive, offset + 26, bytes: 2)
        let extraLength = try integer(archive, offset + 28, bytes: 2)
        let nameStart = offset + 30
        let start = nameStart + nameLength + extraLength
        guard start <= directoryOffset, nameLength == apkName.count,
              archive.subdata(in: nameStart..<(nameStart + nameLength)) == apkName,
              entry.compressedSize <= directoryOffset - start else { throw ArchiveError.invalidArchive }
        let compressed = archive.subdata(in: start..<(start + entry.compressedSize))
        let apk: Data
        if entry.method == 0 {
            apk = compressed
        } else if entry.method == 8 {
            apk = try inflate(compressed, expectedSize: entry.size)
        } else {
            throw ArchiveError.invalidArchive
        }
        guard apk.count == entry.size, crc32(apk) == entry.crc else { throw ArchiveError.invalidArchive }
        return apk
    }

    private static func findAPK(in archive: Data) throws -> (Entry, Int) {
        let end = try endOfDirectory(in: archive)
        let disk = try integer(archive, end + 4, bytes: 2)
        let directoryDisk = try integer(archive, end + 6, bytes: 2)
        let entriesOnDisk = try integer(archive, end + 8, bytes: 2)
        let entries = try integer(archive, end + 10, bytes: 2)
        let directorySize = try integer(archive, end + 12, bytes: 4)
        let directoryOffset = try integer(archive, end + 16, bytes: 4)
        guard disk == 0, directoryDisk == 0, entriesOnDisk == entries, (1...1024).contains(entries),
              directoryOffset <= end, directorySize == end - directoryOffset else { throw ArchiveError.invalidArchive }
        var cursor = directoryOffset
        var result: Entry?
        for _ in 0..<entries {
            guard cursor <= end - 46, try integer(archive, cursor, bytes: 4) == 0x02014b50 else {
                throw ArchiveError.invalidArchive
            }
            let nameLength = try integer(archive, cursor + 28, bytes: 2)
            let extraLength = try integer(archive, cursor + 30, bytes: 2)
            let commentLength = try integer(archive, cursor + 32, bytes: 2)
            let nameStart = cursor + 46
            let next = nameStart + nameLength + extraLength + commentLength
            guard next <= end else { throw ArchiveError.invalidArchive }
            if nameLength == apkName.count && archive.subdata(in: nameStart..<(nameStart + nameLength)) == apkName {
                let entry = Entry(method: try integer(archive, cursor + 10, bytes: 2),
                                  flags: try integer(archive, cursor + 8, bytes: 2),
                                  crc: UInt32(try integer(archive, cursor + 16, bytes: 4)),
                                  compressedSize: try integer(archive, cursor + 20, bytes: 4),
                                  size: try integer(archive, cursor + 24, bytes: 4),
                                  localOffset: try integer(archive, cursor + 42, bytes: 4))
                let attributes = try integer(archive, cursor + 38, bytes: 4)
                guard result == nil, entry.flags & 0x2041 == 0, (1...maximumSize).contains(entry.size),
                      (1...maximumSize).contains(entry.compressedSize),
                      (attributes >> 16) & 0xf000 != 0xa000,
                      try integer(archive, cursor + 34, bytes: 2) == 0 else { throw ArchiveError.invalidArchive }
                result = entry
            }
            cursor = next
        }
        guard cursor == end else { throw ArchiveError.invalidArchive }
        guard let result else { throw ArchiveError.missingAPK }
        return (result, directoryOffset)
    }

    private static func endOfDirectory(in archive: Data) throws -> Int {
        guard archive.count >= 22 else { throw ArchiveError.invalidArchive }
        for offset in stride(from: archive.count - 22, through: max(0, archive.count - 65_557), by: -1) {
            if try integer(archive, offset, bytes: 4) == 0x06054b50,
               try integer(archive, offset + 20, bytes: 2) == archive.count - offset - 22 {
                return offset
            }
        }
        throw ArchiveError.invalidArchive
    }

    private static func integer(_ data: Data, _ offset: Int, bytes: Int) throws -> Int {
        guard offset >= 0, offset <= data.count - bytes else { throw ArchiveError.invalidArchive }
        var value = 0
        for index in 0..<bytes { value |= Int(data[offset + index]) << (index * 8) }
        return value
    }

    private static func inflate(_ compressed: Data, expectedSize: Int) throws -> Data {
        var output = Data(count: expectedSize + 1)
        let count = output.withUnsafeMutableBytes { destination in
            compressed.withUnsafeBytes { source in
                compression_decode_buffer(destination.bindMemory(to: UInt8.self).baseAddress!, expectedSize + 1,
                                          source.bindMemory(to: UInt8.self).baseAddress!, compressed.count, nil,
                                          COMPRESSION_ZLIB)
            }
        }
        guard count == expectedSize else { throw ArchiveError.invalidArchive }
        output.removeLast()
        return output
    }

    private static let crcTable: [UInt32] = (0..<256).map { index in
        var value = UInt32(index)
        for _ in 0..<8 { value = value & 1 == 0 ? value >> 1 : (value >> 1) ^ 0xedb88320 }
        return value
    }

    private static func crc32(_ data: Data) -> UInt32 {
        var value = UInt32.max
        for byte in data { value = (value >> 8) ^ crcTable[Int((value ^ UInt32(byte)) & 0xff)] }
        return value ^ UInt32.max
    }
}
