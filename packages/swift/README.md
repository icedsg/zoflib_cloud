# ZoflibCloud for Swift

Swift implementation of the zoflib cloud contract for macOS 14+ (the manifest also lists iOS 17). The package
implements contract `0.1.0` (`contractVersion`) and has a generic S3-compatible adapter that signs requests with
SigV4 over `URLSession`; it has no other dependencies.

## Add the package

The repository root has a `Package.swift`, so Swift Package Manager can add it by its git URL. Versions come from git
tags:

```swift
dependencies: [
    .package(url: "https://github.com/icedsg/zoflib_cloud", from: "0.1.0"),
],
targets: [
    .target(name: "MyApp", dependencies: [.product(name: "ZoflibCloud", package: "zoflib_cloud")]),
]
```

In Xcode, use File > Add Package Dependencies with the same URL. The root manifest and `packages/swift/Package.swift`
build the same sources; keep them in step.

## Build and test

From the repository root or from this folder:

```shell
swift build
swift test
python3 conformance/run.py .build/debug/ZoflibCloudDriver
```

(From this folder the suite is `../../conformance/run.py`.) The conformance driver uses an in-memory store by
default and never contacts a provider. With `ZOFLIB_S3_ENDPOINT`, `ZOFLIB_S3_ACCESS` and `ZOFLIB_S3_SECRET` set it
runs the suite through the S3 adapter instead, for example against `conformance/fake_s3.py`. Real-provider testing
must use a disposable bucket.

## Connect to S3

```swift
let config = S3Config(
    endpoint: "https://account-id.r2.cloudflarestorage.com",
    region: "auto",
    credentialRef: "cloud/main",
    root: "my-bucket"
)
let backend = try S3Backend(config: config) { credentialRef, sessionTokenRef in
    try await secretStore.credential(for: credentialRef, sessionToken: sessionTokenRef)
}
let store = CloudStore(backend: backend, root: "my-bucket")

var options = OperationOptions()
options.pageSize = 100
let page = try await store.list("photos/", options)
let file = try await store.download(page.items[0].path, to: cacheFolder.appendingPathComponent("photo.jpg"))
```

## Files, ranges and streaming

- `download(_:to:)` streams the object to a file through `URLSession`'s download task: nothing is held in memory,
  parent folders are created, and the file appears under its name only when complete (a `.zoflib-*.part` file
  beside it, then an atomic replace). `options.maxBytes` is checked before the transfer. `download(_:)` returning
  `Data` stays for small files.
- `read(_:offset:length:)` returns a byte range (`Range: bytes=...`), clamped to the file; empty past the end.
- `signedLink(_:expiresIn:)` returns a presigned GET URL (query-string SigV4, 1 second to 7 days, default 15
  minutes) for a player such as `AVPlayer`, which reads it by byte ranges. Anyone holding the link can read the file
  until it expires: never log, show or store it. Backends without signed links (the memory backend) answer
  `unsupported`.

## Thumbnails and app data

`Thumbnails` follows `spec/thumbnails.md`: `Thumbnails.name(key, size:)` (or `name(for: item)`) gives the
`.zofle-thumbs/v1/...jpg` key, plus `eligible`, `scaledSize` and `isStale`. Keys whose first segment starts with
`.zofle-` are app data: `list` and `search` leave them out (and so every count built from them) unless the call is
made inside such a folder on purpose. `Thumbnails.visible(_:)` filters lists an app builds itself. `stat`, `download`
and `read` reach a thumbnail by its name.

Credentials are requested through the `CredentialProvider` closure for each request and are never serialized or
printed by the package (`Credential` redacts itself). Keep keys in the Keychain and pass only references in
`S3Config`. HTTPS is required; plain HTTP is allowed only for a loopback endpoint with `allowInsecureHttp`.

Uploads are a single PUT; multipart upload is not advertised. Move/rename is copy then
delete and requires `destructive = true`. Delete also requires that flag; deleting a non-empty folder additionally
requires `recursive = true`. Copy and move fail when the destination exists unless `overwrite` says otherwise.
