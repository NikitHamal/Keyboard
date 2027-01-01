import CryptoKit
import Foundation

public struct ByakaranManifestArtifact: Codable, Equatable, Sendable {
    public let filename: String
    public let sizeBytes: Int64
    public let sha256: String

    enum CodingKeys: String, CodingKey {
        case filename
        case sizeBytes = "size_bytes"
        case sha256
    }
}

public struct ByakaranManifest: Codable, Equatable, Sendable {
    public let version: String
    public let artifacts: [ByakaranManifestArtifact]
}

public enum ByakaranDownloadError: Error, LocalizedError {
    case badHttpStatus(Int)
    case integrityMismatch(String)
    case cancelled

    public var errorDescription: String? {
        switch self {
        case .badHttpStatus(let code):
            return "Download failed with HTTP status \(code)."
        case .integrityMismatch(let file):
            return "SHA-256 verification failed for \(file)."
        case .cancelled:
            return "Download cancelled."
        }
    }
}

/// Manages on-demand download, SHA-256 verification, and App Group storage of Byakaran v0.1
/// (`byakaran_v0.1_q4_b128_embq8.byk4` + `tokenizer.json`) for both the Host App and Keyboard Extension.
public enum ByakaranModelStore {
    public static let modelVersion = "v0.1"
    public static let storageDirName = "byakaran-v0.1"
    public static let baseURLString = "https://huggingface.co/NikitHamal/transliteration-lm/resolve/main/byakaran-v0.1/"

    public static let modelFileName = "byakaran_v0.1_q4_b128_embq8.byk4"
    public static let modelURL = URL(string: baseURLString + modelFileName)!
    public static let modelSizeBytes: Int64 = 26_812_288
    public static let modelSha256 = "1a1e99f51dd9dd9082eb9fe731a9ebdf2e1998e059a24885b192815cb502c39b"

    public static let tokenizerFileName = "tokenizer.json"
    public static let tokenizerURL = URL(string: baseURLString + tokenizerFileName)!
    public static let tokenizerSizeBytes: Int64 = 2_551_655
    public static let tokenizerSha256 = "c07180056992c20d81be7fcc8485a347dced4497bd808d83211e1389a5f94703"

    public static let manifestFileName = "manifest.json"
    public static let manifestURL = URL(string: baseURLString + manifestFileName)!
    public static let manifestSizeBytes: Int64 = 1_080
    public static let manifestSha256 = "03ef85648d3ba74bc288652b0be28e9ad4c476a1f36a74c420a16c991894e234"

    public static let totalBundleSizeBytes: Int64 = modelSizeBytes + tokenizerSizeBytes

    public static func defaultStorageDirectory() -> URL {
        if let groupURL = FileManager.default.containerURL(
            forSecurityApplicationGroupIdentifier: KeyboardPreferences.appGroupIdentifier
        ) {
            return groupURL.appendingPathComponent(storageDirName, isDirectory: true)
        }
        let appSupport = FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask).first
            ?? FileManager.default.temporaryDirectory
        return appSupport.appendingPathComponent(storageDirName, isDirectory: true)
    }

    public static func modelFileURL(in dir: URL = defaultStorageDirectory()) -> URL {
        dir.appendingPathComponent(modelFileName, isDirectory: false)
    }

    public static func tokenizerFileURL(in dir: URL = defaultStorageDirectory()) -> URL {
        dir.appendingPathComponent(tokenizerFileName, isDirectory: false)
    }

    public static func readyMarkerURL(in dir: URL = defaultStorageDirectory()) -> URL {
        dir.appendingPathComponent(".ready", isDirectory: false)
    }

    public static func isReady(in dir: URL = defaultStorageDirectory()) -> Bool {
        let fm = FileManager.default
        let m = modelFileURL(in: dir)
        let t = tokenizerFileURL(in: dir)
        let r = readyMarkerURL(in: dir)
        guard fm.fileExists(atPath: m.path),
              fm.fileExists(atPath: t.path),
              fm.fileExists(atPath: r.path) else {
            return false
        }
        let mSize = (try? fm.attributesOfItem(atPath: m.path)[.size] as? NSNumber)?.int64Value ?? 0
        let tSize = (try? fm.attributesOfItem(atPath: t.path)[.size] as? NSNumber)?.int64Value ?? 0
        return mSize > 0 && tSize > 0
    }

    public static func downloadedSizeBytes(in dir: URL = defaultStorageDirectory()) -> Int64 {
        guard isReady(in: dir) else { return 0 }
        let fm = FileManager.default
        let mSize = (try? fm.attributesOfItem(atPath: modelFileURL(in: dir).path)[.size] as? NSNumber)?.int64Value ?? 0
        let tSize = (try? fm.attributesOfItem(atPath: tokenizerFileURL(in: dir).path)[.size] as? NSNumber)?.int64Value ?? 0
        return mSize + tSize
    }

    public static func deleteDownloadedModel(in dir: URL = defaultStorageDirectory()) {
        try? FileManager.default.removeItem(at: dir)
    }

    public static func parseManifest(_ rawJson: String) throws -> ByakaranManifest {
        guard let data = rawJson.data(using: .utf8) else {
            throw Byk4Error.invalidFormat("Invalid UTF-8 manifest")
        }
        return try JSONDecoder().decode(ByakaranManifest.self, from: data)
    }

    public static func sha256Hex(data: Data) -> String {
        let digest = SHA256.hash(data: data)
        return digest.map { String(format: "%02x", $0) }.joined()
    }

    public static func sha256Hex(fileURL: URL) throws -> String {
        let handle = try FileHandle(forReadingFrom: fileURL)
        defer { try? handle.close() }
        var hasher = SHA256()
        while autoreleasepool(invoking: {
            let chunk = handle.readData(ofLength: 64 * 1024)
            guard !chunk.isEmpty else { return false }
            hasher.update(data: chunk)
            return true
        }) {}
        let digest = hasher.finalize()
        return digest.map { String(format: "%02x", $0) }.joined()
    }

    public static func verifySha256(fileURL: URL, expectedHex: String) throws -> Bool {
        let actual = try sha256Hex(fileURL: fileURL)
        return actual.caseInsensitiveCompare(expectedHex.trimmingCharacters(in: .whitespacesAndNewlines)) == .orderedSame
    }

    /// Downloads and SHA-256 verifies `tokenizer.json` and `byakaran_v0.1_q4_b128_embq8.byk4`
    /// into the shared App Group container, writing `.ready` only after both files verify.
    public static func downloadBundle(
        to dir: URL = defaultStorageDirectory(),
        session: URLSession = .shared,
        onProgress: @escaping @Sendable (Int64, Int64) -> Void = { _, _ in }
    ) async throws {
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)

        let tokTarget = tokenizerFileURL(in: dir)
        try await downloadAndVerifyFile(
            url: tokenizerURL,
            targetURL: tokTarget,
            expectedSha256: tokenizerSha256,
            fileLabel: tokenizerFileName,
            session: session
        ) { done in
            onProgress(done, totalBundleSizeBytes)
        }

        let modelTarget = modelFileURL(in: dir)
        try await downloadAndVerifyFile(
            url: modelURL,
            targetURL: modelTarget,
            expectedSha256: modelSha256,
            fileLabel: modelFileName,
            session: session
        ) { done in
            onProgress(tokenizerSizeBytes + done, totalBundleSizeBytes)
        }

        let markerData = Data("\(modelVersion)\n".utf8)
        try markerData.write(to: readyMarkerURL(in: dir), options: .atomic)
        onProgress(totalBundleSizeBytes, totalBundleSizeBytes)
    }

    private static func downloadAndVerifyFile(
        url: URL,
        targetURL: URL,
        expectedSha256: String,
        fileLabel: String,
        session: URLSession,
        onBytes: @escaping @Sendable (Int64) -> Void
    ) async throws {
        if FileManager.default.fileExists(atPath: targetURL.path),
           (try? verifySha256(fileURL: targetURL, expectedHex: expectedSha256)) == true {
            let size = (try? FileManager.default.attributesOfItem(atPath: targetURL.path)[.size] as? NSNumber)?.int64Value ?? 0
            onBytes(size)
            return
        }

        let (asyncBytes, response) = try await session.bytes(from: url)
        if let http = response as? HTTPURLResponse, !(200..<300).contains(http.statusCode) {
            throw ByakaranDownloadError.badHttpStatus(http.statusCode)
        }

        let tmpURL = targetURL.appendingPathExtension("tmp")
        try? FileManager.default.removeItem(at: tmpURL)
        _ = FileManager.default.createFile(atPath: tmpURL.path, contents: nil)
        let handle = try FileHandle(forWritingTo: tmpURL)
        defer { try? handle.close() }

        var hasher = SHA256()
        var buffer = Data()
        buffer.reserveCapacity(64 * 1024)
        var written: Int64 = 0
        var lastReported: Int64 = 0

        for try await byte in asyncBytes {
            if Task.isCancelled {
                try? handle.close()
                try? FileManager.default.removeItem(at: tmpURL)
                throw ByakaranDownloadError.cancelled
            }
            buffer.append(byte)
            if buffer.count >= 64 * 1024 {
                hasher.update(data: buffer)
                handle.write(buffer)
                written += Int64(buffer.count)
                buffer.removeAll(keepingCapacity: true)
                if written - lastReported >= 128 * 1024 {
                    lastReported = written
                    onBytes(written)
                }
            }
        }
        if !buffer.isEmpty {
            hasher.update(data: buffer)
            handle.write(buffer)
            written += Int64(buffer.count)
        }
        try handle.close()
        onBytes(written)

        let actualHex = hasher.finalize().map { String(format: "%02x", $0) }.joined()
        guard actualHex.caseInsensitiveCompare(expectedSha256) == .orderedSame else {
            try? FileManager.default.removeItem(at: tmpURL)
            throw ByakaranDownloadError.integrityMismatch(fileLabel)
        }

        if FileManager.default.fileExists(atPath: targetURL.path) {
            try FileManager.default.removeItem(at: targetURL)
        }
        try FileManager.default.moveItem(at: tmpURL, to: targetURL)
    }
}

/// Thread-safe Byakaran v0.1 engine wrapper with lazy mmap loading and graceful fallback.
public final class ByakaranFixService: @unchecked Sendable {
    private let lock = NSLock()
    private let storageDir: URL
    private var cachedModel: ByakaranModel?
    private var cachedTokenizer: ByakaranTokenizer?

    public init(storageDir: URL = ByakaranModelStore.defaultStorageDirectory()) {
        self.storageDir = storageDir
    }

    public var isReady: Bool {
        ByakaranModelStore.isReady(in: storageDir)
    }

    public func release() {
        lock.lock()
        cachedModel = nil
        cachedTokenizer = nil
        lock.unlock()
    }

    /// Fixes Nepali grammar & spelling using Byakaran v0.1 if downloaded and enabled;
    /// falls back gracefully to `ByakaranGuard.byakaranGuard(text)` when unavailable.
    public func fixText(_ text: String, preset: ByakaranPreset = .balanced, enabled: Bool = true) -> String {
        guard enabled, isReady else {
            return ByakaranGuard.byakaranGuard(text)
        }
        lock.lock()
        let model: ByakaranModel
        let tokenizer: ByakaranTokenizer
        if let m = cachedModel, let t = cachedTokenizer {
            model = m
            tokenizer = t
        } else {
            do {
                let m = try ByakaranModel.loadMapped(url: ByakaranModelStore.modelFileURL(in: storageDir))
                let t = try ByakaranTokenizer.fromFile(url: ByakaranModelStore.tokenizerFileURL(in: storageDir))
                cachedModel = m
                cachedTokenizer = t
                model = m
                tokenizer = t
            } catch {
                lock.unlock()
                return ByakaranGuard.byakaranGuard(text)
            }
        }
        lock.unlock()

        return model.correctText(
            tokenizer: tokenizer,
            text: text,
            opts: ByakaranCorrectionOptions(preset: preset.rawValue)
        ).text
    }
}
