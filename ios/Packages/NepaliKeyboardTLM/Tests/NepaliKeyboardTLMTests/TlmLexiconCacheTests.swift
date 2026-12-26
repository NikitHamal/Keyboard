import Foundation
import XCTest
@testable import NepaliKeyboardTLM

final class TlmLexiconCacheTests: XCTestCase {
    private static func repoRootURL() -> URL {
        URL(fileURLWithPath: #filePath)
            .deletingLastPathComponent() // NepaliKeyboardTLMTests
            .deletingLastPathComponent() // Tests
            .deletingLastPathComponent() // NepaliKeyboardTLM
            .deletingLastPathComponent() // Packages
            .deletingLastPathComponent() // ios
            .deletingLastPathComponent() // repo root
    }

    private static func rawAssetsDirURL() -> URL {
        repoRootURL().appendingPathComponent("app/src/main/assets/tlm", isDirectory: true)
    }

    private static func makeTempDir(prefix: String) throws -> URL {
        let dir = FileManager.default.temporaryDirectory
            .appendingPathComponent("\(prefix)-\(UUID().uuidString)", isDirectory: true)
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        return dir
    }

    func testTlx1RoundTripMatchesFullLexiconAndPackLexiconPy() throws {
        let dir = Self.rawAssetsDirURL()
        let tsvURL = dir.appendingPathComponent("lex_ne.tsv")
        let tsvData = try Data(contentsOf: tsvURL, options: .mappedIfSafe)
        var sourceCrc = TlmCRC32()
        sourceCrc.update(tsvData)
        let sourceCrcValue = sourceCrc.value

        let tsvStart = DispatchTime.now().uptimeNanoseconds
        let fromTsv = TlmLexicon(text: String(decoding: tsvData, as: UTF8.self))
        let tsvMs = Double(DispatchTime.now().uptimeNanoseconds - tsvStart) / 1_000_000.0

        let encoded = fromTsv.encodeTlx1(sourceSize: tsvData.count, sourceCRC32: sourceCrcValue)
        XCTAssertGreaterThan(encoded.count, 16)
        XCTAssertEqual(encoded[0], UInt8(ascii: "T"))
        XCTAssertEqual(encoded[1], UInt8(ascii: "L"))
        XCTAssertEqual(encoded[2], UInt8(ascii: "X"))
        XCTAssertEqual(encoded[3], UInt8(ascii: "1"))

        let tlxStart = DispatchTime.now().uptimeNanoseconds
        let fromTlx = try TlmLexicon(
            tlx1Data: encoded,
            expectedSourceSize: tsvData.count,
            expectedSourceCRC32: sourceCrcValue
        )
        let tlxMs = Double(DispatchTime.now().uptimeNanoseconds - tlxStart) / 1_000_000.0

        XCTAssertEqual(fromTsv.freq, fromTlx.freq)
        XCTAssertEqual(fromTsv.full, fromTlx.full)
        XCTAssertEqual(fromTsv.nn, fromTlx.nn)
        XCTAssertEqual(fromTsv.snap, fromTlx.snap)
        XCTAssertEqual(fromTsv.sortedKeys, fromTlx.sortedKeys)

        for probe in ["n", "k", "m", "nm", "kt", "pr", "gr", "sm", "C", "b", "s", "t"] {
            XCTAssertEqual(
                fromTsv.completions(key: probe, n: 8),
                fromTlx.completions(key: probe, n: 8),
                "completions mismatch for \(probe)"
            )
        }

        // Empty lexicon edge case round-trips cleanly.
        let emptyLex = TlmLexicon(text: "")
        let emptyEncoded = emptyLex.encodeTlx1(sourceSize: 0, sourceCRC32: 0)
        let emptyDecoded = try TlmLexicon(tlx1Data: emptyEncoded, expectedSourceSize: 0, expectedSourceCRC32: 0)
        XCTAssertTrue(emptyDecoded.freq.isEmpty)
        XCTAssertTrue(emptyDecoded.full.isEmpty)
        XCTAssertTrue(emptyDecoded.nn.isEmpty)
        XCTAssertTrue(emptyDecoded.snap.isEmpty)
        XCTAssertTrue(emptyDecoded.sortedKeys.isEmpty)

        // Verify byte-for-byte compatibility with tools/pack_lexicon.py.
        #if os(macOS) || os(Linux)
        let tempDir = try Self.makeTempDir(prefix: "tlx1-py-parity")
        defer { try? FileManager.default.removeItem(at: tempDir) }
        let pyOutURL = tempDir.appendingPathComponent("lex_ne.tlx")
        let scriptURL = Self.repoRootURL().appendingPathComponent("tools/pack_lexicon.py")
        if FileManager.default.fileExists(atPath: scriptURL.path) {
            let process = Process()
            process.executableURL = URL(fileURLWithPath: "/usr/bin/env")
            process.arguments = ["python3", scriptURL.path, tsvURL.path, pyOutURL.path]
            try process.run()
            process.waitUntilExit()
            XCTAssertEqual(process.terminationStatus, 0, "tools/pack_lexicon.py failed")
            let pyBytes = try Data(contentsOf: pyOutURL)
            XCTAssertEqual(encoded, pyBytes, "Swift encodeTlx1 must match tools/pack_lexicon.py byte-for-byte")
        }
        #endif

        print(String(
            format: "TlmLexiconCacheTests lexicon benchmark: entries=%d tlxBytes=%d tsv=%.1fms tlx1=%.1fms",
            fromTlx.freq.count,
            encoded.count,
            tsvMs,
            tlxMs
        ))
    }

    func testTlx1ValidationRejectionsAndCleanTsvFallback() async throws {
        let dir = Self.rawAssetsDirURL()
        let tsvData = try Data(contentsOf: dir.appendingPathComponent("lex_ne.tsv"), options: .mappedIfSafe)
        var sourceCrc = TlmCRC32()
        sourceCrc.update(tsvData)
        let sourceCrcValue = sourceCrc.value

        let sampleTsv = Data("नमस्ते\t5000\nनेपाल\t4000\nघर\t3000\nपानी\t2500\nपनि\t2400\n".utf8)
        var sampleCrc = TlmCRC32()
        sampleCrc.update(sampleTsv)
        let sampleLex = TlmLexicon(text: String(decoding: sampleTsv, as: UTF8.self))
        let validTlx = sampleLex.encodeTlx1(sourceSize: sampleTsv.count, sourceCRC32: sampleCrc.value)

        // 1. Truncated data (< 16 bytes and mid-payload truncation)
        XCTAssertThrowsError(try TlmLexicon(tlx1Data: Data([0x54, 0x4C, 0x58, 0x31]))) { error in
            XCTAssertEqual(error as? TlmLexiconError, .truncated)
        }
        XCTAssertThrowsError(try TlmLexicon(tlx1Data: validTlx.prefix(validTlx.count - 2)))

        // 2. Bad magic header
        var badHeader = validTlx
        badHeader[3] = UInt8(ascii: "9")
        XCTAssertThrowsError(try TlmLexicon(tlx1Data: badHeader)) { error in
            XCTAssertEqual(error as? TlmLexiconError, .invalidHeader)
        }

        // 3. Bad trailing CRC32
        var badChecksum = validTlx
        badChecksum[badChecksum.count - 1] ^= 0x01
        XCTAssertThrowsError(try TlmLexicon(tlx1Data: badChecksum)) { error in
            if case .checksumMismatch = error as? TlmLexiconError {
                // expected
            } else {
                XCTFail("Expected checksumMismatch, got \(error)")
            }
        }

        // 4. Mismatched source size or source CRC32
        XCTAssertThrowsError(
            try TlmLexicon(
                tlx1Data: validTlx,
                expectedSourceSize: sampleTsv.count + 1,
                expectedSourceCRC32: sampleCrc.value
            )
        ) { error in
            XCTAssertEqual(error as? TlmLexiconError, .sourceFingerprintMismatch)
        }
        XCTAssertThrowsError(
            try TlmLexicon(
                tlx1Data: validTlx,
                expectedSourceSize: sampleTsv.count,
                expectedSourceCRC32: sampleCrc.value ^ 1
            )
        ) { error in
            XCTAssertEqual(error as? TlmLexiconError, .sourceFingerprintMismatch)
        }

        // 5. TlmLoader falls back cleanly to TSV for truncated, bad-CRC, and mismatched-fingerprint caches.
        let reference = try await TlmLoader.load(
            readData: { name in
                if name == "lex_ne.tlx" { throw TlmLoaderError.missingAsset(name) }
                return try Data(contentsOf: dir.appendingPathComponent(name), options: .mappedIfSafe)
            }
        )

        let mismatchedTlx = sampleLex.encodeTlx1(sourceSize: sampleTsv.count, sourceCRC32: sampleCrc.value)
        let badCacheCases: [(String, Data)] = [
            ("truncated", Data([0x54, 0x4C, 0x58, 0x31, 0x00])),
            ("badChecksum", badChecksum),
            ("mismatchedFingerprint", mismatchedTlx),
        ]
        for (label, badBytes) in badCacheCases {
            let result = try await TlmLoader.load(
                readData: { name in
                    if name == "lex_ne.tlx" { throw TlmLoaderError.missingAsset(name) }
                    return try Data(contentsOf: dir.appendingPathComponent(name), options: .mappedIfSafe)
                },
                readLexiconCache: { badBytes },
                writeLexiconCache: nil
            )
            XCTAssertTrue(result.engine.lexicon is TlmLexicon, "\(label): expected TSV fallback TlmLexicon")
            XCTAssertEqual(result.engine.modelFingerprint, reference.engine.modelFingerprint, "\(label): fingerprint mismatch")
            XCTAssertNotNil(result.engine.prefixes, "\(label): prefixes.bin should still load")
            XCTAssertTrue(
                result.notes.contains { $0.contains("Binary lexicon unavailable") },
                "\(label): expected fallback note, got \(result.notes)"
            )
            XCTAssertEqual(
                try result.engine.suggest(left: "म ", roman: "ghar"),
                try reference.engine.suggest(left: "म ", roman: "ghar"),
                "\(label): suggestion parity mismatch"
            )
        }

        // Sanity check full-lexicon source CRC matches expected non-zero value.
        XCTAssertNotEqual(sourceCrcValue, 0)
    }

    func testConcurrentLoadMatchesSequentialFingerprintAndPrefixes() async throws {
        let dir = Self.rawAssetsDirURL()

        // Compute sequential reference fingerprint in the exact contract order:
        // config.json -> vocab.json -> s2s -> lex_ne.tsv -> direct_ne.tsv -> freq_ne.bin
        var seqFp = TlmPrefixTable.Fingerprint()
        seqFp.add(try Data(contentsOf: dir.appendingPathComponent("config.json")))
        seqFp.add(try Data(contentsOf: dir.appendingPathComponent("vocab.json")))
        let s2sURL: URL = {
            let gguf = dir.appendingPathComponent("s2s.q8_0.gguf")
            if FileManager.default.fileExists(atPath: gguf.path) { return gguf }
            return dir.appendingPathComponent("s2s.tlmw")
        }()
        seqFp.add(try Data(contentsOf: s2sURL))
        seqFp.add(try Data(contentsOf: dir.appendingPathComponent("lex_ne.tsv")))
        seqFp.add(try Data(contentsOf: dir.appendingPathComponent("direct_ne.tsv")))
        let freqURL = dir.appendingPathComponent("freq_ne.bin")
        if FileManager.default.fileExists(atPath: freqURL.path) {
            seqFp.add(try Data(contentsOf: freqURL))
        }

        // Stagger asset reads deliberately so concurrent tasks finish in scrambled order.
        let result = try await TlmLoader.load(
            readData: { name in
                if name == "lex_ne.tlx" { throw TlmLoaderError.missingAsset(name) }
                if name == "lex_ne.tsv" {
                    Thread.sleep(forTimeInterval: 0.03)
                } else if name == "direct_ne.tsv" {
                    Thread.sleep(forTimeInterval: 0.01)
                }
                let url = dir.appendingPathComponent(name)
                guard FileManager.default.fileExists(atPath: url.path) else {
                    throw TlmLoaderError.missingAsset(name)
                }
                return try Data(contentsOf: url, options: .mappedIfSafe)
            }
        )

        XCTAssertEqual(result.engine.modelFingerprint, seqFp.value)
        XCTAssertNotNil(result.engine.prefixes, "prefixes.bin must validate against concurrent fingerprint")
        XCTAssertEqual(result.engine.prefixes?.count, 4609)
    }

    func testLexiconCacheAtomicWriteCleanupAndResilience() throws {
        let tempDir = try Self.makeTempDir(prefix: "tlm-lex-cache-unit")
        defer { try? FileManager.default.removeItem(at: tempDir) }

        let cacheURL = tempDir
            .appendingPathComponent("nested", isDirectory: true)
            .appendingPathComponent(TlmLexiconCache.cacheFileName)
        let tmpURL = TlmLexiconCache.tempFileURL(for: cacheURL)

        // Missing directory & file -> read returns nil cleanly.
        XCTAssertNil(TlmLexiconCache.read(from: cacheURL))

        // Atomic write creates parent directories, writes target, leaves no .tmp behind.
        let payload1 = Data("TLX1-payload-v1".utf8)
        XCTAssertTrue(TlmLexiconCache.writeAtomically(payload1, to: cacheURL))
        XCTAssertFalse(FileManager.default.fileExists(atPath: tmpURL.path))
        XCTAssertEqual(TlmLexiconCache.read(from: cacheURL), payload1)

        // Stale .tmp file is cleaned up on read.
        try Data("stale-partial".utf8).write(to: tmpURL)
        XCTAssertTrue(FileManager.default.fileExists(atPath: tmpURL.path))
        XCTAssertEqual(TlmLexiconCache.read(from: cacheURL), payload1)
        XCTAssertFalse(FileManager.default.fileExists(atPath: tmpURL.path))

        // Overwrite atomically replaces existing cache.
        let payload2 = Data("TLX1-payload-v2-updated".utf8)
        XCTAssertTrue(TlmLexiconCache.writeAtomically(payload2, to: cacheURL))
        XCTAssertFalse(FileManager.default.fileExists(atPath: tmpURL.path))
        XCTAssertEqual(TlmLexiconCache.read(from: cacheURL), payload2)

        // Empty file returns nil on read.
        try Data().write(to: cacheURL)
        XCTAssertNil(TlmLexiconCache.read(from: cacheURL))

        // Cache path pointing to a directory returns nil on read without throwing.
        let dirAsCache = tempDir.appendingPathComponent("is-a-dir", isDirectory: true)
        try FileManager.default.createDirectory(at: dirAsCache, withIntermediateDirectories: true)
        XCTAssertNil(TlmLexiconCache.read(from: dirAsCache))

        // Parent path blocked by a regular file fails gracefully (returns false, never crashes).
        let blockingFile = tempDir.appendingPathComponent("not-a-dir")
        try Data("file".utf8).write(to: blockingFile)
        let impossibleCache = blockingFile.appendingPathComponent(TlmLexiconCache.cacheFileName)
        XCTAssertFalse(TlmLexiconCache.writeAtomically(payload1, to: impossibleCache))
        XCTAssertNil(TlmLexiconCache.read(from: impossibleCache))

        // Read-only parent directory fails gracefully on write (non-fatal).
        let readOnlyDir = tempDir.appendingPathComponent("readonly", isDirectory: true)
        try FileManager.default.createDirectory(at: readOnlyDir, withIntermediateDirectories: true)
        try FileManager.default.setAttributes([.posixPermissions: 0o555], ofItemAtPath: readOnlyDir.path)
        defer { try? FileManager.default.setAttributes([.posixPermissions: 0o755], ofItemAtPath: readOnlyDir.path) }
        let readOnlyCache = readOnlyDir.appendingPathComponent(TlmLexiconCache.cacheFileName)
        // Note: if running as root, chmod 0555 may still be writable; only assert false when non-root.
        if geteuid() != 0 {
            XCTAssertFalse(TlmLexiconCache.writeAtomically(payload1, to: readOnlyCache))
            XCTAssertFalse(FileManager.default.fileExists(atPath: TlmLexiconCache.tempFileURL(for: readOnlyCache).path))
        }
    }

    func testColdStartAsyncCacheWriteAndWarmCacheHitBenchmark() async throws {
        let dir = Self.rawAssetsDirURL()
        let tempDir = try Self.makeTempDir(prefix: "tlm-loader-cache-lifecycle")
        defer { try? FileManager.default.removeItem(at: tempDir) }
        let cacheURL = tempDir
            .appendingPathComponent("tlm", isDirectory: true)
            .appendingPathComponent(TlmLexiconCache.cacheFileName)

        final class AtomicCounter: @unchecked Sendable {
            private let lock = NSLock()
            private var value = 0
            func increment() {
                lock.lock()
                value += 1
                lock.unlock()
            }
            func get() -> Int {
                lock.lock()
                defer { lock.unlock() }
                return value
            }
        }

        // Cold start #1: empty cache -> TSV fallback; background write must NOT block TlmLoader.load.
        let allowWriteToFinish = DispatchSemaphore(value: 0)
        let writeStarted = DispatchSemaphore(value: 0)
        let writeFinished = DispatchSemaphore(value: 0)
        let writeCount = AtomicCounter()

        let coldStartNs = DispatchTime.now().uptimeNanoseconds
        let coldResult = try await TlmLoader.load(
            readData: { name in
                if name == "lex_ne.tlx" { throw TlmLoaderError.missingAsset(name) }
                let url = dir.appendingPathComponent(name)
                guard FileManager.default.fileExists(atPath: url.path) else {
                    throw TlmLoaderError.missingAsset(name)
                }
                return try Data(contentsOf: url, options: .mappedIfSafe)
            },
            readLexiconCache: { TlmLexiconCache.read(from: cacheURL) },
            writeLexiconCache: { data in
                writeStarted.signal()
                _ = allowWriteToFinish.wait(timeout: .now() + 15)
                XCTAssertTrue(TlmLexiconCache.writeAtomically(data, to: cacheURL))
                writeCount.increment()
                writeFinished.signal()
            }
        )
        let coldMs = Double(DispatchTime.now().uptimeNanoseconds - coldStartNs) / 1_000_000.0

        // load returned BEFORE allowWriteToFinish was signaled.
        XCTAssertEqual(writeCount.get(), 0, "Cache write must run asynchronously and not block TlmLoader.load")
        XCTAssertTrue(coldResult.notes.contains { $0.contains("Binary lexicon unavailable") })
        XCTAssertNotNil(coldResult.engine.prefixes)

        allowWriteToFinish.signal()
        XCTAssertEqual(writeStarted.wait(timeout: .now() + 15), .success, "Background cache write did not start")
        XCTAssertEqual(writeFinished.wait(timeout: .now() + 15), .success, "Background cache write did not finish")
        XCTAssertTrue(FileManager.default.fileExists(atPath: cacheURL.path))
        XCTAssertFalse(FileManager.default.fileExists(atPath: TlmLexiconCache.tempFileURL(for: cacheURL).path))

        // Cold start #2: warm TLX1 cache hit via TlmLoader.load(from:lexiconCacheURL:)
        let warmStartNs = DispatchTime.now().uptimeNanoseconds
        let warmResult = try await TlmLoader.load(
            readData: { name in
                if name == "lex_ne.tlx" { throw TlmLoaderError.missingAsset(name) }
                let url = dir.appendingPathComponent(name)
                guard FileManager.default.fileExists(atPath: url.path) else {
                    throw TlmLoaderError.missingAsset(name)
                }
                return try Data(contentsOf: url, options: .mappedIfSafe)
            },
            readLexiconCache: { TlmLexiconCache.read(from: cacheURL) },
            writeLexiconCache: { _ in
                XCTFail("writeLexiconCache must not run on warm TLX1 cache hit")
            }
        )
        let warmMs = Double(DispatchTime.now().uptimeNanoseconds - warmStartNs) / 1_000_000.0

        XCTAssertTrue(warmResult.notes.isEmpty, "Expected empty notes on cache hit, got: \(warmResult.notes)")
        XCTAssertEqual(warmResult.engine.modelFingerprint, coldResult.engine.modelFingerprint)
        XCTAssertNotNil(warmResult.engine.prefixes)

        // Verify identical suggestions between TSV fallback and TLX1 cache hit.
        for word in ["namaste", "kathmandu", "nepal", "ghar", "pani", "sanga", "aauchhu"] {
            for left in ["", "म ", "घर "] {
                let a = try coldResult.engine.suggest(left: left, roman: word)
                let b = try warmResult.engine.suggest(left: left, roman: word)
                XCTAssertEqual(a, b, "Suggestion mismatch for '\(left)\(word)'")
            }
        }

        // Also test TlmInferenceActor.load(from:lexiconCacheURL:) end-to-end.
        let actor = TlmInferenceActor()
        let actorNotes = try await actor.load(from: dir, usePrefixes: true, lexiconCacheURL: cacheURL)
        XCTAssertTrue(actorNotes.isEmpty, "Actor load should hit TLX1 cache cleanly: \(actorNotes)")
        let gen = actor.beginKeystrokeGeneration()
        let actorSugg = try await actor.suggest(left: "म ", roman: "ghar", generation: gen)
        XCTAssertEqual(actorSugg?.words.first, "घर")

        print(String(
            format: "TlmLoader startup timing: tsv_fallback=%.1fms tlx1_cached=%.1fms speedup=%.2fx",
            coldMs,
            warmMs,
            coldMs / max(warmMs, 0.1)
        ))
    }
}
