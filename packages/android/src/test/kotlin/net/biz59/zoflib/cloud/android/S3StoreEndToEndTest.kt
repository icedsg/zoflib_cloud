package net.biz59.zoflib.cloud.android

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.random.Random
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.TestInstance
import kotlin.test.*

/**
 * End-to-end tests against conformance/fake_s3.py, a disposable local server that verifies every SigV4 signature.
 * Skipped when no Python interpreter is on the PATH.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class S3StoreEndToEndTest {
    private val repo = File(System.getProperty("zoflib.repo") ?: "../..")
    private val bucket = "e2e"
    private var server: Process? = null
    private var port = 0
    private lateinit var work: Path
    private lateinit var store: S3Store
    private val big: Path by lazy {
        val file = work.resolve("big.bin")
        val random = Random(7)
        Files.newOutputStream(file).use { out ->
            val chunk = ByteArray(1024 * 1024)
            repeat(40) { random.nextBytes(chunk); out.write(chunk) }
            out.write(chunk, 0, 12_345)
        }
        file
    }

    @BeforeAll fun startServer() {
        val python = listOf("python", "python3").firstOrNull { works(it) }
        assumeTrue(python != null, "Python not found on PATH: skipping end-to-end tests against conformance/fake_s3.py")
        val process = ProcessBuilder(python, File(repo, "conformance/fake_s3.py").path, "0")
            .redirectError(ProcessBuilder.Redirect.DISCARD)
            .start()
        server = process
        port = process.inputStream.bufferedReader().readLine()?.trim()?.toIntOrNull()
            ?: error("fake_s3.py did not print its port")
        work = Files.createTempDirectory("zoflib-android-e2e-")
        store = storeWith("zoflibtestsecret")
    }

    @AfterAll fun stopServer() {
        server?.let { process ->
            process.destroy()
            if (!process.waitFor(5, TimeUnit.SECONDS)) process.destroyForcibly()
        }
        if (::work.isInitialized) work.toFile().deleteRecursively()
    }

    private fun works(command: String): Boolean = try {
        val process = ProcessBuilder(command, "--version").redirectErrorStream(true).start()
        process.inputStream.readBytes()
        process.waitFor(30, TimeUnit.SECONDS) && process.exitValue() == 0
    } catch (_: IOException) {
        false
    }

    private fun storeWith(secret: String, root: String? = bucket) = S3Store.create(
        ConnectionConfig("minio", "http://127.0.0.1:$port", "us-east-1", root = root, credentialRef = "test", allowInsecureHttp = true)
    ) { _, _ -> ResolvedCredential("zoflibtest", secret) }

    private fun file(content: ByteArray): Path = Files.createTempFile(work, "src-", ".bin").also { Files.write(it, content) }

    private suspend fun put(path: String, content: String, options: OperationOptions = OperationOptions()) =
        store.upload(bucket, path, file(content.toByteArray()), options)

    private suspend fun fetch(path: String, options: OperationOptions = OperationOptions()): String {
        val target = work.resolve("down-" + System.nanoTime())
        store.download(bucket, path, target, options)
        return String(Files.readAllBytes(target), Charsets.UTF_8)
    }

    private fun sha256(path: Path) = MessageDigest.getInstance("SHA-256").let { digest ->
        Files.newInputStream(path).use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) { val n = input.read(buffer); if (n < 0) break; digest.update(buffer, 0, n) }
        }
        SigV4.hex(digest.digest())
    }

    private inline fun expectCode(code: ErrorCode, block: () -> Unit): CloudException {
        val error = assertFailsWith<CloudException> { block() }
        assertEquals(code, error.code, error.message)
        return error
    }

    @Test fun `connection and roots`(): Unit = runBlocking {
        assertTrue(store.testConnection().capabilities.containsAll(listOf("list", "upload", "download", "delete")))
        assertEquals(listOf(bucket), store.listRoots().map { it.root })
    }

    @Test fun `upload, list, stat and download`(): Unit = runBlocking {
        val sent = AtomicLong()
        put("basic/docs/readme.txt", "hello", OperationOptions(progress = { sent.set(it) }))
        assertEquals(5, sent.get())
        put("basic/docs/notes/a.md", "# a")
        put("basic/top.txt", "top")
        put("basic/empty.txt", "")

        assertEquals(listOf("basic/docs/", "basic/empty.txt", "basic/top.txt"), store.list(bucket, "basic/").items.map { it.path })
        val docs = store.list(bucket, "basic/docs").items
        assertEquals(listOf("basic/docs/notes/", "basic/docs/readme.txt"), docs.map { it.path })
        assertEquals(listOf(ItemKind.FOLDER, ItemKind.FILE), docs.map { it.kind })
        assertEquals("notes", docs[0].name)

        val readme = store.stat(bucket, "basic/docs/readme.txt")
        assertEquals(5L, readme.size)
        assertEquals("readme.txt", readme.name)
        assertNotNull(readme.etag)
        assertEquals("2026-06-01T00:00:00Z", readme.modified)
        assertEquals(0L, store.stat(bucket, "basic/empty.txt").size)
        assertEquals(ItemKind.FOLDER, store.stat(bucket, "basic/docs/notes").kind)
        assertEquals("basic/docs/notes/", store.stat(bucket, "basic/docs/notes").path)
        expectCode(ErrorCode.NOT_FOUND) { store.stat(bucket, "basic/missing.txt") }

        val received = AtomicLong()
        assertEquals("hello", fetch("basic/docs/readme.txt", OperationOptions(progress = { received.set(it) })))
        assertEquals(5, received.get())
        assertEquals("", fetch("basic/empty.txt"))
        expectCode(ErrorCode.QUOTA) { fetch("basic/docs/readme.txt", OperationOptions(maxBytes = 2)) }
        expectCode(ErrorCode.NOT_FOUND) { fetch("basic/nope.txt") }

        val destination = work.resolve("existing.txt")
        Files.write(destination, "old content".toByteArray())
        val item = store.download(bucket, "basic/top.txt", destination)
        assertEquals("top", String(Files.readAllBytes(destination)))
        assertEquals(3L, item.size)
        assertTrue(Files.list(work).use { files -> files.noneMatch { it.fileName.toString().endsWith(".part") } })
    }

    @Test fun `overwrite fail, rename and replace`(): Unit = runBlocking {
        put("dup/report.pdf", "v1")
        put("dup/README", "r")
        expectCode(ErrorCode.CONFLICT) { put("dup/report.pdf", "v2") }
        assertEquals("v1", fetch("dup/report.pdf"))
        assertEquals("dup/report (1).pdf", put("dup/report.pdf", "v2", OperationOptions(overwrite = Overwrite.RENAME)).items[0].path)
        assertEquals("dup/report (2).pdf", put("dup/report.pdf", "v3", OperationOptions(overwrite = Overwrite.RENAME)).items[0].path)
        assertEquals("dup/README (1)", put("dup/README", "r2", OperationOptions(overwrite = Overwrite.RENAME)).items[0].path)
        val replaced = put("dup/report.pdf", "v4!", OperationOptions(overwrite = Overwrite.REPLACE))
        assertEquals(3L, replaced.items[0].size)
        assertEquals("v4!", fetch("dup/report.pdf"))
    }

    @Test fun `unicode names, spaces and reserved characters`(): Unit = runBlocking {
        val names = listOf(
            "uni/dir with space/a+b %20 #1 é.txt", "uni/café.txt", "uni/cafe\u0301.txt", "uni/party 🎉.png",
            "uni/100% real?.txt", "uni/semi;colon&amp=x.txt", "uni/写真 2026.jpg", "uni/שלום.txt",
        )
        for (name in names) put(name, name)
        for (name in names) assertEquals(name, fetch(name), name)
        val listed = store.list(bucket, "uni/").items.map { it.path }
        assertEquals((names.drop(1) + "uni/dir with space/").sortedWith(utf8Comparator), listed)
        assertEquals(listOf("uni/dir with space/a+b %20 #1 é.txt"), store.list(bucket, "uni/dir with space/").items.map { it.path })

        val (cafe, truncated) = store.search(bucket, "uni/", "CAFÉ")
        assertEquals(setOf("uni/café.txt", "uni/cafe\u0301.txt"), cafe.map { it.path }.toSet())
        assertFalse(truncated)

        val copied = store.copy(bucket, "uni/dir with space/a+b %20 #1 é.txt", "uni/copy +#%?.txt")
        assertEquals("uni/copy +#%?.txt", copied.items[0].path)
        assertEquals("uni/dir with space/a+b %20 #1 é.txt", fetch("uni/copy +#%?.txt"))
        val moved = store.move(bucket, "uni/copy +#%?.txt", "uni/moved 🎉 #2.txt", OperationOptions(destructive = true))
        assertEquals("source_deleted", moved.state)
        expectCode(ErrorCode.NOT_FOUND) { store.stat(bucket, "uni/copy +#%?.txt") }
        assertEquals("שלום.txt", store.stat(bucket, "uni/שלום.txt").name)
        store.delete(bucket, "uni/moved 🎉 #2.txt", OperationOptions(destructive = true))
        expectCode(ErrorCode.NOT_FOUND) { store.stat(bucket, "uni/moved 🎉 #2.txt") }
    }

    @Test fun `list pages and bounded search`(): Unit = runBlocking {
        for (i in 0 until 25) put("pages/img-%02d.jpg".format(i), "x")
        put("pages/zz/deep.jpg", "x")
        val seen = mutableListOf<String>()
        var token: String? = null
        var pages = 0
        do {
            val page = store.list(bucket, "pages/", token, OperationOptions(pageSize = 10))
            assertTrue(page.items.size <= 10)
            seen += page.items.map { it.path }
            token = page.nextToken
            pages++
        } while (token != null)
        assertEquals(3, pages)
        assertEquals((0 until 25).map { "pages/img-%02d.jpg".format(it) } + "pages/zz/", seen)

        val (seven, truncated) = store.search(bucket, "pages/", "IMG-", OperationOptions(limit = 7))
        assertEquals(7, seven.size)
        assertTrue(truncated)
        val (all, complete) = store.search(bucket, "pages/", "img-", OperationOptions(limit = 100, pageSize = 4))
        assertEquals(25, all.size)
        assertFalse(complete)
        assertEquals(listOf("pages/zz/deep.jpg"), store.search(bucket, "pages/", "DEEP").first.map { it.path })
    }

    @Test fun `copy, move, rename and delete rules`(): Unit = runBlocking {
        put("mv/a.txt", "a")
        put("mv/sub/b.txt", "b")
        put("mv/sub/deeper/c.txt", "c")
        expectCode(ErrorCode.CONFIRMATION_REQUIRED) { store.move(bucket, "mv/a.txt", "mv/b.txt") }
        expectCode(ErrorCode.NOT_FOUND) { store.copy(bucket, "mv/none.txt", "mv/x.txt") }
        expectCode(ErrorCode.NOT_FOUND) { store.copy(bucket, "mv/sub", "mv/x.txt") }
        expectCode(ErrorCode.CONFLICT) { store.copy(bucket, "mv/a.txt", "mv/sub/b.txt") }

        val renamed = store.move(bucket, "mv/a.txt", "mv/renamed.txt", OperationOptions(destructive = true))
        assertEquals("move", renamed.operation)
        assertEquals("source_deleted", renamed.state)
        assertEquals("a", fetch("mv/renamed.txt"))
        expectCode(ErrorCode.NOT_FOUND) { store.stat(bucket, "mv/a.txt") }

        expectCode(ErrorCode.CONFIRMATION_REQUIRED) { store.delete(bucket, "mv/renamed.txt") }
        expectCode(ErrorCode.CONFLICT) { store.delete(bucket, "mv/sub/", OperationOptions(destructive = true)) }
        expectCode(ErrorCode.NOT_FOUND) { store.delete(bucket, "mv/missing.txt", OperationOptions(destructive = true)) }
        val removed = store.delete(bucket, "mv/sub", OperationOptions(destructive = true, recursive = true))
        assertEquals(listOf("mv/sub/b.txt", "mv/sub/deeper/c.txt"), removed.items.map { it.path })
        assertEquals(listOf("mv/renamed.txt"), store.list(bucket, "mv/").items.map { it.path })
        store.delete(bucket, "mv/renamed.txt", OperationOptions(destructive = true))
        expectCode(ErrorCode.NOT_FOUND) { store.stat(bucket, "mv/") }
    }

    @Test fun `recursive list is a flat listing of files`(): Unit = runBlocking {
        put("flat/a.txt", "a")
        put("flat/sub/b.txt", "b")
        put("flat/sub/deeper/c.txt", "c")
        put("flat/marker/", "")
        put("flat/marker/d.txt", "d")
        assertEquals(listOf("flat/a.txt", "flat/marker/", "flat/sub/"), store.list(bucket, "flat").items.map { it.path })
        val seen = mutableListOf<CloudItem>()
        var token: String? = null
        do {
            val page = store.list(bucket, "flat", token, OperationOptions(recursive = true, pageSize = 2))
            seen += page.items
            token = page.nextToken
        } while (token != null)
        assertEquals(listOf("flat/a.txt", "flat/marker/d.txt", "flat/sub/b.txt", "flat/sub/deeper/c.txt"), seen.map { it.path })
        assertTrue(seen.all { it.kind == ItemKind.FILE && it.size == 1L })
        assertEquals("c.txt", seen.last().name)
    }

    @Test fun `multipart upload of a 40 MiB file`(): Unit = runBlocking {
        val size = Files.size(big)
        val sent = AtomicLong()
        val receipt = store.upload(bucket, "big/blob.bin", big, OperationOptions(progress = { sent.set(it) }))
        assertEquals(size, sent.get())
        assertEquals(size, receipt.items[0].size)
        assertTrue(receipt.items[0].etag!!.endsWith("-3"), "three 16 MiB parts, got ${receipt.items[0].etag}")
        val target = work.resolve("big-down.bin")
        val received = AtomicLong()
        store.download(bucket, "big/blob.bin", target, OperationOptions(progress = { received.set(it) }))
        assertEquals(size, received.get())
        assertEquals(sha256(big), sha256(target))
    }

    @Test fun `cancelled multipart upload is aborted`(): Unit = runBlocking {
        val aborted = AtomicInteger(0)
        store.onMultipartAbort = { aborted.set(it) }
        try {
            val job = AtomicReference<Job>()
            val failure = AtomicReference<Throwable>()
            val started = launch(Dispatchers.Default) {
                try {
                    store.upload(bucket, "cancel/blob.bin", big, OperationOptions(progress = { sent ->
                        if (sent > 20L * 1024 * 1024) job.get()?.cancel()
                    }))
                } catch (error: Throwable) {
                    failure.set(error)
                }
            }
            job.set(started)
            started.join()
            val error = failure.get()
            assertTrue(error is CloudException && error.code == ErrorCode.CANCELLED, "expected cancelled, got $error")
            assertEquals(204, aborted.get())
            expectCode(ErrorCode.NOT_FOUND) { store.stat(bucket, "cancel/blob.bin") }
        } finally {
            store.onMultipartAbort = null
        }
    }

    @Test fun `resumable upload goes on after a cut without sending finished parts again`(): Unit = runBlocking {
        val size = Files.size(big)
        val start = store.startResumable(bucket, "resume/blob.bin", size, partSize = 8L * 1024 * 1024)
        assertEquals(6, start.partCount)
        val saved = AtomicReference(start)
        val failure = AtomicReference<Throwable>()
        val job = AtomicReference<Job>()
        val first = launch(Dispatchers.Default) {
            try {
                store.continueResumable(bucket, start, big, onPart = { saved.set(it) }, options = OperationOptions(progress = { sent ->
                    if (sent > 20L * 1024 * 1024) job.get()?.cancel()
                }))
            } catch (error: Throwable) {
                failure.set(error)
            }
        }
        job.set(first)
        first.join()
        val error = failure.get()
        assertTrue(error is CloudException && error.code == ErrorCode.CANCELLED, "expected cancelled, got $error")
        val cut = saved.get()
        assertEquals(2, cut.parts.size, "two whole parts before the cut")
        expectCode(ErrorCode.NOT_FOUND) { store.stat(bucket, "resume/blob.bin") }

        // A new process: only the session is known. Parts already on the server are not sent again.
        val firstProgress = AtomicLong(-1)
        val partsSent = AtomicInteger(0)
        val item = store.continueResumable(bucket, cut.copy(parts = emptyList()), big, onPart = { partsSent.incrementAndGet() },
            options = OperationOptions(progress = { firstProgress.compareAndSet(-1, it) }))
        assertEquals(16L * 1024 * 1024, firstProgress.get(), "starts after the two parts the server has")
        assertEquals(1 + 4, partsSent.get(), "the listing, then the four missing parts")
        assertEquals(size, item.size)
        assertTrue(item.etag!!.endsWith("-6"), "six parts, got ${item.etag}")
        val target = work.resolve("resume-down.bin")
        store.download(bucket, "resume/blob.bin", target)
        assertEquals(sha256(big), sha256(target))
    }

    @Test fun `resumable upload that was given up or whose file changed`(): Unit = runBlocking {
        val source = file(ByteArray(6 * 1024 * 1024) { it.toByte() })
        val session = store.startResumable(bucket, "resume/gone.bin", Files.size(source))
        store.abortResumable(bucket, session)
        store.abortResumable(bucket, session)
        expectCode(ErrorCode.NOT_FOUND) { store.continueResumable(bucket, session, source) }
        val other = store.startResumable(bucket, "resume/changed.bin", 123)
        expectCode(ErrorCode.CONFLICT) { store.continueResumable(bucket, other, source) }
        store.abortResumable(bucket, other)
    }

    @Test fun `deadline turns into cancelled`(): Unit = runBlocking {
        expectCode(ErrorCode.CANCELLED) { store.list(bucket, "", options = OperationOptions(deadlineMs = 0)) }
    }

    @Test fun `throttling is retried then reported`(): Unit = runBlocking {
        val error = expectCode(ErrorCode.THROTTLED) { store.list("throttle", "") }
        assertEquals("SlowDown", error.providerCode)
        assertEquals(2_000L, error.retryAfterMs)
    }

    @Test fun `wrong secret is an authentication error that names no secret`(): Unit = runBlocking {
        val bad = storeWith("not-the-right-secret")
        val error = expectCode(ErrorCode.AUTHENTICATION) { bad.testConnection() }
        assertEquals("SignatureDoesNotMatch", error.providerCode)
        for (throwable in generateSequence<Throwable>(error) { it.cause }) {
            val text = throwable.toString()
            assertFalse("not-the-right-secret" in text || "zoflibtest" in text || "Signature=" in text, text)
        }
    }
}
