# zoflib-cloud for Android

A small Kotlin implementation of the zoflib cloud contract `0.1.0` for Android apps and the desktop JVM. It talks to
S3-compatible storage (Amazon S3, Wasabi, Cloudflare R2, Backblaze B2, MinIO and the other `s3` presets in
`spec/providers.json`) with no AWS SDK: plain `HttpURLConnection` and a hand-written AWS Signature Version 4.

- Package `net.biz59.zoflib.cloud.android`, Kotlin 2.0, JDK 17, Android API 26+ (built for minSdk 33 apps).
- One dependency: `kotlinx-coroutines-core`. JSON parsing uses `org.json`, which is part of Android.
- No serialization plugin, so the sources build with the Kotlin version of your app.

## Build and test

Use Gradle 8.13 or newer and JDK 17:

```shell
gradle test installDist
python ../../conformance/run.py build/install/zoflib-cloud-android/bin/zoflib-cloud-android
```

On Windows, use the generated `.bat` launcher in the last command. `gradle test` runs the SigV4 examples from the
Amazon S3 documentation and end-to-end tests against `conformance/fake_s3.py`, a local fake server that checks every
signature. The end-to-end tests start that server with `python` and are skipped when Python is not on the PATH.

The conformance driver uses an in-memory store. With `ZOFLIB_S3_ENDPOINT`, `ZOFLIB_S3_ACCESS` and `ZOFLIB_S3_SECRET`
set, it runs the same suite through the S3 adapter instead (bucket `test-bucket`, emptied on every reset). Point it
only at a disposable server such as `python conformance/fake_s3.py 0`.

## Thumbnails

`Thumbnails` follows `spec/thumbnails.md`: `Thumbnails.name(key, size)` gives the `.zofle-thumbs/` key of a file's
preview (from the key exactly as listed and its size), `nameFor(item)` the same for a listed item (null for folders,
empty files and reserved keys), `visible(items)` drops reserved `.zofle-` keys from a list, search or count, and
`scaledSize(w, h)` the 400 px long-side size. `ThumbJpeg.withMeta(jpeg, ThumbMeta(...))` puts the source facts (kind,
size, width, height, length, date taken, pages) into the JPEG as a COM segment and `ThumbJpeg.readMeta` reads them
back. Making the picture itself (decode, rotate, scale, JPEG quality 80) is up to the app.

## Use

```kotlin
val store = S3Store.create(
    ConnectionConfig(
        provider = "wasabi",
        endpoint = "https://s3.us-east-1.wasabisys.com",
        region = "us-east-1",
        root = "my-bucket",
        credentialRef = "cloud/main",
    )
) { credentialRef, sessionTokenRef ->
    secretStore.resolveS3(credentialRef, sessionTokenRef) // your Keystore-backed lookup
}

val page = store.list("my-bucket", "photos/", options = OperationOptions(pageSize = 100))
store.upload("my-bucket", "photos/beach.jpg", file.toPath(), OperationOptions(progress = { sent -> showProgress(sent) }))
store.download("my-bucket", "photos/beach.jpg", target.toPath())
val streamUrl = store.presignGet("my-bucket", "videos/trip.mp4", expiresSeconds = 900)
```

All calls are suspend functions and do their I/O on `Dispatchers.IO`. Cancelling the coroutine closes the connection
and the call fails with `CloudException(CANCELLED)`. `deadlineMs` works the same way.

- Uploads up to 32 MiB are one PUT. Larger files use multipart upload (parts of at least 16 MiB), streamed from the
  file. A failed or cancelled multipart upload is aborted on the server.
- Resumable uploads (`S3Store` only, not part of the shared contract): `startResumable(root, path, size)` gives a
  `MultipartSession` (key, upload id, part size, finished parts) to keep after every part, for example as JSON;
  `continueResumable(root, session, file, onPart)` asks the server which parts it has (ListParts), sends only the
  others, then completes, so a lost connection or a restarted app goes on where it stopped; `abortResumable` gives
  up. Nothing is aborted on failure. A session the server no longer knows fails with `NOT_FOUND`.
- Downloads go to a temporary file next to the destination, which then replaces the destination.
- `progress` receives the bytes sent or received so far, on the worker thread.
- Requests that fail with 429, 500, 502, 503, 504 or a dropped connection are tried up to 3 times.
- Move and rename are copy then delete and need `destructive = true`. Delete needs it too; a folder with contents
  also needs `recursive = true`.
- Android extra: `list` with `OperationOptions(recursive = true)` returns a flat listing of every file under the
  path (no folder entries), page by page. Without it, `list` returns one level, as in every other package.
- `presignGet` returns a time-limited URL for a video player or a download manager. Anyone with the URL can read the
  object until it expires, so do not log or share it.
- Errors carry a contract code, the provider's error code and the request id. They never contain credentials,
  signatures or signed URLs. `ResolvedCredential.toString()` prints nothing secret.

Provider presets: put `spec/providers.json` in your assets and call `ProviderPresets.load(json)`, or
`ProviderPresets.s3(json)` for only the providers this adapter can talk to.

Keep access keys in the Android Keystore (or storage encrypted with it) and pass only references in
`ConnectionConfig`. Do not put keys in resources, intents, saved state, logs or WorkManager input. HTTPS is required
unless `allowInsecureHttp` is set for local development.

## Add it to an app

Either copy `src/main/kotlin/net/biz59/zoflib/cloud/android/` into your app module (it needs only
`kotlinx-coroutines-core`), or include this Gradle project:

```kotlin
// settings.gradle.kts
includeBuild("path/to/zoflib_cloud/packages/android")
// app/build.gradle.kts
dependencies { implementation("net.biz59.zoflib.cloud:zoflib-cloud-android:0.1.0") }
```

Apps that use it need the `android.permission.INTERNET` permission.
