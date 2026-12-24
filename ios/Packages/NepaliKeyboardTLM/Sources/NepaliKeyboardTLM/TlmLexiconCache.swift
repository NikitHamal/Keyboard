import Foundation
#if canImport(Darwin)
import Darwin
#elseif canImport(Glibc)
import Glibc
#endif

/// On-device atomic cache helper for the compiled `TLX1` binary lexicon index.
///
/// Mirrors `app/src/main/java/np/com/nepalikeyboard/tlm/TlmLexiconCache.kt`:
/// all I/O, rename, and delete failures are treated as non-fatal so callers always
/// fall back cleanly to parsing `lex_ne.tsv`.
public enum TlmLexiconCache {
    public static let cacheFileName = "lex_ne.tlx"
    private static let tempSuffix = ".tmp"

    public static func tempFileURL(for cacheFileURL: URL) -> URL {
        cacheFileURL
            .deletingLastPathComponent()
            .appendingPathComponent(cacheFileURL.lastPathComponent + tempSuffix)
    }

    /// Deletes any stale temporary file left behind by a failed or interrupted write.
    public static func cleanupStaleTempFiles(for cacheFileURL: URL) {
        let fm = FileManager.default
        let tmpURL = tempFileURL(for: cacheFileURL)
        if fm.fileExists(atPath: tmpURL.path) {
            try? fm.removeItem(at: tmpURL)
        }
    }

    /// Reads cached `TLX1` bytes if present and non-empty, cleaning up any stale temp file first.
    /// Returns `nil` on cache miss or any I/O error.
    public static func read(from cacheFileURL: URL) -> Data? {
        cleanupStaleTempFiles(for: cacheFileURL)
        let fm = FileManager.default
        var isDirectory: ObjCBool = false
        guard fm.fileExists(atPath: cacheFileURL.path, isDirectory: &isDirectory),
              !isDirectory.boolValue else {
            return nil
        }
        guard let attrs = try? fm.attributesOfItem(atPath: cacheFileURL.path),
              let fileSize = attrs[.size] as? NSNumber,
              fileSize.int64Value > 0 else {
            return nil
        }
        if let mapped = try? Data(contentsOf: cacheFileURL, options: .mappedIfSafe) {
            return mapped.isEmpty ? nil : mapped
        }
        if let plain = try? Data(contentsOf: cacheFileURL) {
            return plain.isEmpty ? nil : plain
        }
        return nil
    }

    /// Writes `TLX1` bytes to a sibling temporary file and atomically renames it into place.
    /// Returns `true` on success and `false` on any I/O failure without throwing.
    @discardableResult
    public static func writeAtomically(_ data: Data, to cacheFileURL: URL) -> Bool {
        let fm = FileManager.default
        let dirURL = cacheFileURL.deletingLastPathComponent()
        let tmpURL = tempFileURL(for: cacheFileURL)
        do {
            var isDirectory: ObjCBool = false
            if fm.fileExists(atPath: dirURL.path, isDirectory: &isDirectory) {
                guard isDirectory.boolValue else { return false }
            } else {
                try fm.createDirectory(at: dirURL, withIntermediateDirectories: true)
            }

            if fm.fileExists(atPath: tmpURL.path) {
                try fm.removeItem(at: tmpURL)
            }

            try data.write(to: tmpURL)

            #if canImport(Darwin) || canImport(Glibc)
            if rename(tmpURL.path, cacheFileURL.path) == 0 {
                return true
            }
            #endif

            if fm.fileExists(atPath: cacheFileURL.path) {
                try fm.removeItem(at: cacheFileURL)
            }
            try fm.moveItem(at: tmpURL, to: cacheFileURL)
            return true
        } catch {
            try? fm.removeItem(at: tmpURL)
            return false
        }
    }
}
