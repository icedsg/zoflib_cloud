import Foundation

public enum CloudCapability: String, Sendable, CaseIterable {
    case list, stat, search, upload, download, copy, move, rename, delete
    case multipartUpload = "multipart_upload"
}

public enum ItemKind: String, Sendable { case file, folder }

public struct CloudItem: Sendable, Equatable, Identifiable {
    public var root: String
    public var path: String
    public var name: String
    public var kind: ItemKind
    public var size: Int64?
    public var modified: String?
    public var etag: String?
    public var id: String { root + "/" + path }
    public var isFolder: Bool { kind == .folder }

    /// For apps that keep listings themselves (a local index) and show them before the live listing.
    public init(root: String, path: String, name: String, kind: ItemKind, size: Int64?, modified: String?, etag: String?) {
        self.root = root; self.path = path; self.name = name; self.kind = kind; self.size = size; self.modified = modified; self.etag = etag
    }
}

public struct CloudPage: Sendable, Equatable {
    public var items: [CloudItem]
    public var nextToken: String?
}

public struct SearchResult: Sendable, Equatable {
    public var items: [CloudItem]
    public var truncated: Bool
}

public enum OverwriteMode: String, Sendable { case fail, replace, rename }

public struct OperationOptions: Sendable {
    public var root: String?
    public var pageSize = 1000
    public var limit = 1000
    public var maxBytes: Int64?
    public var overwrite: OverwriteMode = .fail
    /// delete and the delete half of move refuse to run without it.
    public var destructive = false
    public var recursive = false
    public var token: String?
    public init() {}
}

public enum ReceiptState: String, Sendable { case completed, copied, sourceDeleted = "source_deleted", partial, nothingToDo = "nothing_to_do" }

public struct OperationReceipt: Sendable, Equatable {
    public var operation: String
    public var state: ReceiptState
    public var items: [CloudItem]
}

/// What a backend answers for one object.
public struct BackendObject: Sendable, Equatable {
    public var key: String
    public var size: Int64
    public var modified: String?
    public var etag: String
}

public struct BackendPage: Sendable {
    public var objects: [BackendObject]
    public var prefixes: [String]
    public var nextToken: String?
    public init(objects: [BackendObject], prefixes: [String], nextToken: String?) {
        self.objects = objects; self.prefixes = prefixes; self.nextToken = nextToken
    }
}

/// Keys are full object keys. Backends throw CloudError.
public protocol CloudBackend: Sendable {
    func listPage(prefix: String, delimiter: String?, token: String?, maxKeys: Int) async throws -> BackendPage
    func head(_ key: String) async throws -> BackendObject?
    func get(_ key: String) async throws -> Data
    func put(_ key: String, _ data: Data) async throws -> BackendObject
    func copy(_ src: String, to dst: String) async throws
    func delete(_ key: String) async throws
    /// Bytes `offset ..< offset + length` of the object (the caller keeps the range inside the object).
    func getRange(_ key: String, offset: Int64, length: Int64) async throws -> Data
    /// Writes the object to `file` (created or replaced) without holding it in memory.
    func download(_ key: String, to file: URL) async throws -> BackendObject
    /// A link anyone can GET until it expires. Never log or show it.
    func signedGet(_ key: String, expiresIn seconds: Int) async throws -> URL
}

/// Defaults for backends that hold objects in memory anyway (tests); S3Backend streams instead.
public extension CloudBackend {
    func getRange(_ key: String, offset: Int64, length: Int64) async throws -> Data {
        let d = try await get(key)
        let from = Int(min(Int64(d.count), max(0, offset)))
        return d.subdata(in: from..<Int(min(Int64(d.count), Int64(from) + max(0, length))))
    }

    func download(_ key: String, to file: URL) async throws -> BackendObject {
        let d = try await get(key)
        try d.write(to: file)
        guard let o = try await head(key) else { throw CloudError(.notFound, "no such item") }
        return o
    }

    func signedGet(_ key: String, expiresIn seconds: Int) async throws -> URL {
        throw CloudError(.unsupported, "this backend has no signed links")
    }
}
