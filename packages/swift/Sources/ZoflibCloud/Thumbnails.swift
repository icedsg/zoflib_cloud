import CryptoKit
import Foundation

/// Thumbnails kept beside the files (spec/thumbnails.md, version 1): their names, which keys are reserved, the picture
/// size and the staleness rule. Making and decoding the picture is the app's job.
public enum Thumbnails {
    public static let version = 1
    public static let folder = ".zofle-thumbs/"
    public static let reservedPrefix = ".zofle-"
    public static let contentType = "image/jpeg"
    public static let longSidePx = 400
    public static let smallLongSidePx = 320
    public static let qualitySteps = [80, 70, 60, 50]
    public static let targetMaxBytes = 40 * 1024
    public static let writerMaxBytes = 96 * 1024
    public static let readerMaxBytes = 256 * 1024
    public static let firstViewMaxSourceBytes: Int64 = 20 * 1024 * 1024
    public static let staleAfter: TimeInterval = 3600
    public static let missingRetry: TimeInterval = 86_400
    public static let localCacheDefaultBytes: Int64 = 200 * 1024 * 1024

    /// The thumbnail's key for the file `key` (exactly as listed, byte for byte, no normalization) of `size` bytes.
    public static func name(_ key: String, size: Int64) -> String {
        precondition(size >= 0, "size must not be negative")
        var input = Data("zofle-thumb-v1\n".utf8)
        input.append(contentsOf: Array(key.utf8))
        input.append(0x0A)
        input.append(contentsOf: Array(String(size).utf8))
        let hex = SHA256.hash(data: input).map { String(format: "%02x", $0) }.joined()
        return "\(folder)v\(version)/\(hex.prefix(2))/\(hex).jpg"
    }

    /// App data (first path segment starts with `.zofle-`): never listed, searched, counted or thumbnailed.
    /// Checked on the UTF-8 bytes, before any decoding or normalization.
    public static func isReserved(_ key: String) -> Bool {
        let first = key.utf8.prefix { $0 != 0x2F }
        return first.starts(with: reservedPrefix.utf8)
    }

    /// Whether the file may have a thumbnail: not a folder entry, not reserved, not empty.
    public static func eligible(_ key: String, size: Int64) -> Bool {
        size > 0 && !key.isEmpty && !key.hasSuffix("/") && !isReserved(key)
    }

    /// `items` without reserved keys: for lists, search results and counts the app builds itself.
    public static func visible(_ items: [CloudItem]) -> [CloudItem] { items.filter { !isReserved($0.path) } }

    /// The thumbnail of `item`, or nil when it can have none.
    public static func name(for item: CloudItem) -> String? {
        guard item.kind == .file, let size = item.size, eligible(item.path, size: size) else { return nil }
        return name(item.path, size: size)
    }

    /// Pixel size for a `width` x `height` source (after orientation): long side `longSide`, never upscaled.
    public static func scaledSize(width: Int, height: Int, longSide: Int = longSidePx) -> (width: Int, height: Int) {
        precondition(width > 0 && height > 0, "size must be positive")
        if max(width, height) <= longSide { return (width, height) }
        let scale = Double(longSide) / Double(max(width, height))
        let w = width >= height ? longSide : max(1, Int((Double(width) * scale).rounded()))
        let h = height > width ? longSide : max(1, Int((Double(height) * scale).rounded()))
        return (w, h)
    }

    /// Whether a thumbnail last written at `thumbModified` may be made again for a file modified at `fileModified`.
    public static func isStale(thumbModified: Date, fileModified: Date) -> Bool {
        fileModified.timeIntervalSince(thumbModified) > staleAfter
    }
}
