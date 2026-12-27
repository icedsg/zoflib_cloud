# C# package

`Zoflib.Cloud` implements contract 0.1.0 for generic S3-compatible storage. It targets .NET 10 or later and keeps
credentials outside configuration: the host resolves a credential reference only when constructing a client.

```csharp
var config = new S3ConnectionConfig(
    "minio", new Uri("https://objects.example.com"), "us-east-1", "my-secret-reference");
using var cloud = new S3CloudStore(config, async (credentialRef, tokenRef, cancellation) =>
    await secrets.ResolveS3Async(credentialRef, tokenRef, cancellation));
var page = await cloud.ListAsync("photos", "2026/", options: new(PageSize: 100), cancellationToken: ct);
```

Load the 24 data-only S3 presets from the repository catalog with
`ProviderPresets.Load("spec/providers.json")`. Presets provide documented defaults and caveats; they never contain
credentials, and `compatible_by_protocol` is not a claim that a provider has been integration-tested.

Destructive operations require `new OperationOptions(Destructive: true)`. Move is copy-then-delete and reports
`copied` if the delete half fails. HTTP is rejected unless it is explicitly enabled for a loopback development
endpoint. Errors contain normalized codes and safe provider/request identifiers, never response bodies, credentials,
authorization headers, or signed URLs.

## Files, ranges and streaming

- `DownloadToFileAsync(root, path, file)` streams the object to a file: nothing is held in memory, parent folders are
  created, and the file appears under its name only when complete (a `.zoflib-*.part` file beside it, then a
  replace; removed on failure or cancellation). `MaxBytes` is checked before the transfer. `DownloadAsync` to a
  `Stream` stays.
- `ReadAsync(root, path, offset, length)` returns a byte range (`Range: bytes=...`), clamped to the file; empty past
  the end.
- `SignedLinkAsync(root, path, expiresIn)` returns a presigned GET URL (query-string SigV4, 1 second to 7 days,
  default 15 minutes) for a player such as Windows' `MediaPlayer`, which reads it by byte ranges. Anyone holding the
  link can read the file until it expires: never log, show or store it. Stores without signed links (the memory
  store) answer `Unsupported`. Creating an `S3CloudStore` sets `AWSConfigsS3.UseSignatureVersion4 = true` for the
  process, because the AWS SDK otherwise makes SigV2 links for `us-east-1`, which S3-compatible services refuse.

These three are default interface members of `ICloudStore`, so other implementations keep compiling: the defaults
download through `DownloadAsync` (the range default reads the whole object) and answer `Unsupported` for links.

## Thumbnails and app data

`Thumbnails` follows `spec/thumbnails.md`: `Thumbnails.Name(key, size)` (or `NameFor(item)`) gives the
`.zofle-thumbs/v1/...jpg` key, plus `Eligible`, `ScaledSize` and `IsStale`; `ThumbJpeg.WithMeta` / `ReadMeta` put
`ThumbMeta` (kind, size, width, height, length, date taken, pages) into the JPEG's COM segment and read it back.
Keys whose first segment starts with `.zofle-` are app data: `ListAsync` and `SearchAsync` leave them out (and so
every count built from them) unless the call is made inside such a folder on purpose. `Thumbnails.Visible(items)`
filters lists an app builds itself. `StatAsync`, `DownloadAsync` and `ReadAsync` reach a thumbnail by its name.

## Tests

Run package tests and shared conformance from the repository root:

```powershell
dotnet test packages/csharp/Zoflib.Cloud.Tests/Zoflib.Cloud.Tests.csproj
dotnet build packages/csharp/Zoflib.Cloud.Driver/Zoflib.Cloud.Driver.csproj
python conformance/run.py dotnet packages/csharp/Zoflib.Cloud.Driver/bin/Debug/net10.0/Zoflib.Cloud.Driver.dll
```

The generic-S3 integration test runs when `ZOFLIB_S3_ENDPOINT`, `ZOFLIB_S3_ACCESS` and `ZOFLIB_S3_SECRET` point to a
disposable endpoint. CI starts a fresh S3 mock container, exercises all operations plus a 17 MiB multipart upload, and
deletes its temporary bucket. The range, file-download, signed-link and hidden-key test starts
`conformance/fake_s3.py` on a loopback port (Python needed; skipped without it), which checks every header and
query signature.
