package net.biz59.zoflib.cloud.android

import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.net.URLConnection
import java.net.UnknownHostException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.security.MessageDigest
import java.text.Normalizer
import java.time.Clock
import java.time.Instant
import java.time.format.DateTimeFormatter
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.SSLHandshakeException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

/**
 * Generic S3 adapter over `HttpURLConnection` and AWS Signature Version 4, with no AWS SDK.
 *
 * Every call is a suspend function that does its I/O on [Dispatchers.IO]; cancelling the coroutine closes the
 * connection, and a cancelled multipart upload is aborted on the server.
 */
class S3Store private constructor(
    private val config: ConnectionConfig,
    private val resolver: CredentialResolver,
    private val clock: Clock,
) : CloudStore {
    companion object {
        private const val SINGLE_PUT_LIMIT = 32L * 1024 * 1024
        private const val MIN_PART_SIZE = 16L * 1024 * 1024
        private const val MIN_RESUMABLE_PART = 5L * 1024 * 1024
        private const val PART_COUNT_TARGET = 9_000L
        private const val BUFFER_SIZE = 64 * 1024
        private const val CONNECT_TIMEOUT_MS = 15_000
        private const val READ_TIMEOUT_MS = 60_000
        private const val MAX_ATTEMPTS = 3
        private const val MAX_RETRY_WAIT_MS = 5_000L
        private val RETRY_STATUS = setOf(429, 500, 502, 503, 504)
        private val DNS_BUCKET = Regex("[a-z0-9][a-z0-9-]{1,61}[a-z0-9]")
        private val SIMPLE_EXTENSION = Regex("[A-Za-z0-9]{1,10}")

        fun create(config: ConnectionConfig, resolver: CredentialResolver): S3Store =
            create(config, resolver, Clock.systemUTC())

        internal fun create(config: ConnectionConfig, resolver: CredentialResolver, clock: Clock): S3Store =
            S3Store(config, resolver, clock)
    }

    private val endpoint: URL = try {
        URL(config.endpoint)
    } catch (e: IOException) {
        throw IllegalArgumentException("Endpoint is not a valid URL", e)
    }
    private val scheme = endpoint.protocol.lowercase().also {
        require(it == "https" || it == "http") { "Endpoint must be an http or https URL" }
    }
    private val secure = scheme == "https"
    private val endpointHost: String = endpoint.host.also { require(it.isNotEmpty()) { "Endpoint has no host" } } +
        (if (endpoint.port != -1 && endpoint.port != endpoint.defaultPort) ":${endpoint.port}" else "")
    private val basePath = endpoint.path.trimEnd('/')
    private val region = config.signingRegion ?: config.region
    private val configuredRoot = config.root

    /** Test hook: called with the HTTP status of AbortMultipartUpload (-1 when the abort itself failed). */
    internal var onMultipartAbort: ((Int) -> Unit)? = null

    // ---- contract operations -------------------------------------------------------------------------------------

    override suspend fun testConnection(): Capabilities = mapped(null) {
        val root = configuredRoot
        if (root != null) listPage(root, "", null, null, 1) else listBuckets()
        Capabilities(S3_CAPABILITIES)
    }

    override suspend fun listRoots(): List<CloudItem> = mapped(null) {
        configuredRoot?.let { return@mapped listOf(CloudItem(it, "", it, ItemKind.FOLDER)) }
        listBuckets().map { CloudItem(it, "", it, ItemKind.FOLDER) }.sortedWith(compareBy(utf8Comparator) { it.root })
    }

    override suspend fun list(root: String, path: String, token: String?, options: OperationOptions): Page = mapped(options) {
        currentCoroutineContext().ensureActive()
        val prefix = if (path.isEmpty() || path.endsWith('/')) path else "$path/"
        if (options.recursive) {
            // Android-package extra: a flat listing of every object under the prefix, files only.
            val page = listPage(root, prefix, null, token, options.pageSize.coerceIn(1, 1_000))
            val files = page.objects.filter { !it.key.endsWith('/') }.map { fileItem(root, it) }
            return@mapped Page(files.sortedWith(compareBy(utf8Comparator) { it.path }), page.nextToken)
        }
        val page = listPage(root, prefix, "/", token, options.pageSize.coerceIn(1, 1_000))
        val files = page.objects.filter { it.key != prefix }.map { fileItem(root, it) }
        val folders = page.prefixes.map { CloudItem(root, it, it.trimEnd('/').substringAfterLast('/'), ItemKind.FOLDER) }
        Page((files + folders).sortedWith(compareBy(utf8Comparator) { it.path }), page.nextToken)
    }

    override suspend fun stat(root: String, path: String): CloudItem = mapped(null) {
        currentCoroutineContext().ensureActive()
        when {
            path.isEmpty() -> {
                listPage(root, "", null, null, 1)
                CloudItem(root, "", root, ItemKind.FOLDER)
            }
            path.endsWith('/') -> folderStat(root, path)
            else -> headObject(root, path) ?: folderStat(root, "$path/")
        }
    }

    override suspend fun search(
        root: String,
        under: String,
        query: String,
        options: OperationOptions,
    ): Pair<List<CloudItem>, Boolean> = mapped(options) {
        val foldedQuery = fold(query)
        val found = mutableListOf<CloudItem>()
        var token: String? = null
        do {
            currentCoroutineContext().ensureActive()
            val page = listPage(root, under, null, token, options.pageSize.coerceIn(1, 1_000))
            for (row in page.objects) {
                currentCoroutineContext().ensureActive()
                if (fold(row.key.substringAfterLast('/')).contains(foldedQuery)) {
                    if (found.size >= options.limit) return@mapped found.sortedWith(compareBy(utf8Comparator) { it.path }) to true
                    found += fileItem(root, row)
                }
            }
            token = page.nextToken
        } while (token != null)
        found.sortedWith(compareBy(utf8Comparator) { it.path }) to false
    }

    override suspend fun download(root: String, path: String, destination: Path, options: OperationOptions): CloudItem = mapped(options) {
        currentCoroutineContext().ensureActive()
        val parent = destination.toAbsolutePath().parent
        Files.createDirectories(parent)
        val temporary = Files.createTempFile(parent, ".zoflib-", ".part")
        try {
            val maxBytes = options.maxBytes
            val item = send(Request("GET", root, path)) { response, job ->
                val length = response.header("Content-Length")?.trim()?.toLongOrNull()
                if (maxBytes != null && length != null && length > maxBytes) {
                    throw CloudException(ErrorCode.QUOTA, "Object exceeds maxBytes")
                }
                var total = 0L
                response.stream().use { input ->
                    Files.newOutputStream(temporary, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING).use { output ->
                        val buffer = ByteArray(BUFFER_SIZE)
                        while (true) {
                            job.ensureActive()
                            val read = input.read(buffer)
                            if (read < 0) break
                            total += read
                            if (maxBytes != null && total > maxBytes) throw CloudException(ErrorCode.QUOTA, "Object exceeds maxBytes")
                            output.write(buffer, 0, read)
                            options.progress?.invoke(total)
                        }
                    }
                }
                if (length != null && total != length) throw IOException("Connection closed before the whole object arrived")
                itemFromHeaders(root, path, response)
            }
            currentCoroutineContext().ensureActive()
            try {
                Files.move(temporary, destination, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(temporary, destination, StandardCopyOption.REPLACE_EXISTING)
            }
            item
        } finally {
            Files.deleteIfExists(temporary)
        }
    }

    override suspend fun upload(root: String, path: String, source: Path, options: OperationOptions): OperationReceipt = mapped(options) {
        currentCoroutineContext().ensureActive()
        if (!Files.isRegularFile(source)) throw CloudException(ErrorCode.NOT_FOUND, "Source file not found")
        val target = resolveTarget(root, path, options.overwrite)
        val size = Files.size(source)
        val contentType = contentTypeFor(target)
        if (size <= SINGLE_PUT_LIMIT) {
            send(Request("PUT", root, target, headers = mapOf("content-type" to contentType),
                body = Body.FileSlice(source, 0, size, options.progress))) { _, _ -> }
        } else {
            multipartUpload(root, target, source, size, contentType, options.progress)
        }
        OperationReceipt("upload", "completed", listOf(stat(root, target)))
    }

    override suspend fun copy(root: String, path: String, to: String, options: OperationOptions): OperationReceipt = mapped(options) {
        currentCoroutineContext().ensureActive()
        headObject(root, path) ?: throw CloudException(ErrorCode.NOT_FOUND, "No such item")
        val target = resolveTarget(root, to, options.overwrite)
        val copySource = SigV4.encode(root) + "/" + SigV4.encode(path, keepSlash = true)
        val requestId = send(Request("PUT", root, target, headers = mapOf("x-amz-copy-source" to copySource))) { response, _ ->
            failOnErrorBody(response)
            response.header("x-amz-request-id")
        }
        OperationReceipt("copy", "completed", listOf(stat(root, target)), requestId)
    }

    override suspend fun move(root: String, path: String, to: String, options: OperationOptions): OperationReceipt = mapped(options) {
        if (!options.destructive) throw CloudException(ErrorCode.CONFIRMATION_REQUIRED, "Move deletes the source")
        val copied = copy(root, path, to, options.copy(deadlineMs = null))
        try {
            deleteObject(root, path)
            copied.copy(operation = "move", state = "source_deleted")
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            copied.copy(operation = "move", state = "copied")
        }
    }

    override suspend fun delete(root: String, path: String, options: OperationOptions): OperationReceipt = mapped(options) {
        if (!options.destructive) throw CloudException(ErrorCode.CONFIRMATION_REQUIRED, "Delete needs destructive=true")
        currentCoroutineContext().ensureActive()
        if (path.isNotEmpty() && !path.endsWith('/')) {
            val item = headObject(root, path)
            if (item != null) {
                deleteObject(root, path)
                return@mapped OperationReceipt("delete", "completed", listOf(item))
            }
        }
        val prefix = if (path.endsWith('/')) path else "$path/"
        val all = mutableListOf<CloudItem>()
        var token: String? = null
        do {
            currentCoroutineContext().ensureActive()
            val page = listPage(root, prefix, null, token, 1_000)
            all += page.objects.map { CloudItem(root, it.key, it.key.substringAfterLast('/'), ItemKind.FILE) }
            token = page.nextToken
        } while (token != null)
        if (all.isEmpty()) throw CloudException(ErrorCode.NOT_FOUND, "No such item")
        if (!options.recursive) throw CloudException(ErrorCode.CONFLICT, "Folder has contents")
        for (item in all) {
            currentCoroutineContext().ensureActive()
            deleteObject(root, item.path)
        }
        OperationReceipt("delete", "completed", all.sortedWith(compareBy(utf8Comparator) { it.path }))
    }

    /**
     * A presigned GET URL (query-string SigV4) for streaming, for example a video player. Anyone holding the URL can
     * read the object until it expires, so never log it.
     */
    suspend fun presignGet(root: String, path: String, expiresSeconds: Int = 900): String = mapped(null) {
        val credential = resolveCredential()
        val location = locate(root, path, "")
        val query = SigV4.presignQuery("GET", location.canonicalUri, location.host, credential, region, clock.instant(), expiresSeconds)
        "${location.url}?$query"
    }

    // ---- resumable multipart upload ------------------------------------------------------------------------------

    /**
     * Starts a multipart upload of [size] bytes to [path] that can be continued after a lost connection or a restarted
     * process: keep the returned session (and every session [continueResumable] reports) somewhere that survives, then
     * call [continueResumable] with the same file until it returns. Parts are [partSize] bytes (at least 5 MiB; by
     * default 16 MiB, more for files over about 140 GiB). Nothing is aborted on failure: call [abortResumable] to give up.
     */
    suspend fun startResumable(root: String, path: String, size: Long, partSize: Long? = null): MultipartSession = mapped(null) {
        currentCoroutineContext().ensureActive()
        require(size >= 0) { "size must not be negative" }
        val part = maxOf(partSize ?: MIN_PART_SIZE, MIN_RESUMABLE_PART, (size + PART_COUNT_TARGET - 1) / PART_COUNT_TARGET)
        val uploadId = send(Request("POST", root, path, listOf("uploads" to ""), mapOf("content-type" to contentTypeFor(path)),
            Body.Bytes(ByteArray(0)), idempotent = false)) { response, _ ->
            S3Xml.parse(response.bytes())?.let { S3Xml.text(it, "UploadId")?.trim() }?.takeIf { it.isNotEmpty() }
        } ?: throw CloudException(ErrorCode.PROVIDER_ERROR, "Multipart upload did not start")
        MultipartSession(path, uploadId, part, size)
    }

    /**
     * Sends the parts of [session] the server doesn't have yet (asked with ListParts, so parts that arrived before a cut
     * are not sent again) from [source], then completes the upload and gives the stored object. [onPart] gets the
     * session after every finished part. [OperationOptions.progress] counts bytes of the whole file, parts already there
     * included. A session the server no longer knows fails with [ErrorCode.NOT_FOUND]: start a new one.
     */
    suspend fun continueResumable(
        root: String, session: MultipartSession, source: Path, onPart: (MultipartSession) -> Unit = {},
        options: OperationOptions = OperationOptions(),
    ): CloudItem = mapped(options) {
        currentCoroutineContext().ensureActive()
        if (!Files.isRegularFile(source)) throw CloudException(ErrorCode.NOT_FOUND, "Source file not found")
        if (Files.size(source) != session.size) throw CloudException(ErrorCode.CONFLICT, "Source file changed since the upload started")
        val count = session.partCount
        val there = listParts(root, session.key, session.uploadId)
            .filter { it.number in 1..count && it.size == session.partLength(it.number) }
            .associateBy { it.number }
        var current = session.copy(parts = there.values.map { UploadedPart(it.number, it.etag) }.sortedBy { it.number })
        onPart(current)
        var doneBytes = current.parts.sumOf { session.partLength(it.number) }
        options.progress?.invoke(doneBytes)
        for (number in 1..count) {
            if (number in there) continue
            currentCoroutineContext().ensureActive()
            val offset = (number - 1).toLong() * session.partSize
            val length = session.partLength(number)
            val base = doneBytes
            val partProgress = options.progress?.let { report -> { sent: Long -> report(base + sent) } }
            val query = listOf("partNumber" to number.toString(), "uploadId" to session.uploadId)
            val etag = send(Request("PUT", root, session.key, query, body = Body.FileSlice(source, offset, length, partProgress))) { response, _ ->
                response.header("ETag") ?: throw CloudException(ErrorCode.PROVIDER_ERROR, "Part upload returned no ETag")
            }
            doneBytes += length
            current = current.copy(parts = (current.parts + UploadedPart(number, etag)).sortedBy { it.number })
            onPart(current)
        }
        val xml = buildString {
            append("<CompleteMultipartUpload>")
            current.parts.forEach { part ->
                append("<Part><PartNumber>").append(part.number).append("</PartNumber><ETag>")
                append(S3Xml.escape(part.etag)).append("</ETag></Part>")
            }
            append("</CompleteMultipartUpload>")
        }
        send(Request("POST", root, session.key, listOf("uploadId" to session.uploadId), mapOf("content-type" to "application/xml"),
            Body.Bytes(xml.toByteArray(Charsets.UTF_8)), idempotent = false)) { response, _ -> failOnErrorBody(response) }
        stat(root, session.key)
    }

    /** Gives up a resumable upload: the server drops the parts it holds. An upload it no longer knows is fine. */
    suspend fun abortResumable(root: String, session: MultipartSession) = mapped(null) {
        try {
            send(Request("DELETE", root, session.key, listOf("uploadId" to session.uploadId))) { _, _ -> }
        } catch (error: HttpError) {
            if (error.status != 404) throw error
        }
    }

    private class ListedPart(val number: Int, val etag: String, val size: Long)

    private suspend fun listParts(root: String, key: String, uploadId: String): List<ListedPart> {
        val parts = mutableListOf<ListedPart>()
        var marker: String? = null
        do {
            val query = listOf("uploadId" to uploadId) + (marker?.let { listOf("part-number-marker" to it) } ?: emptyList())
            marker = send(Request("GET", root, key, query)) { response, _ ->
                val doc = S3Xml.parse(response.bytes()) ?: throw CloudException(ErrorCode.PROVIDER_ERROR, "ListParts answer unreadable")
                S3Xml.children(doc, "Part").forEach { part ->
                    val number = S3Xml.text(part, "PartNumber")?.trim()?.toIntOrNull() ?: return@forEach
                    val etag = S3Xml.text(part, "ETag")?.trim() ?: return@forEach
                    parts += ListedPart(number, etag, S3Xml.text(part, "Size")?.trim()?.toLongOrNull() ?: -1)
                }
                if (S3Xml.text(doc, "IsTruncated")?.trim() == "true") S3Xml.text(doc, "NextPartNumberMarker")?.trim()?.takeIf { it.isNotEmpty() } else null
            }
        } while (marker != null)
        return parts
    }

    override fun close() = Unit

    // ---- S3 calls ------------------------------------------------------------------------------------------------

    private suspend fun listBuckets(): List<String> =
        send(Request("GET", null)) { response, _ -> S3Xml.bucketNames(response.bytes()) }

    private suspend fun listPage(root: String, prefix: String, delimiter: String?, token: String?, maxKeys: Int): S3Xml.ListResult {
        val query = mutableListOf("list-type" to "2", "max-keys" to maxKeys.toString())
        if (prefix.isNotEmpty()) query += "prefix" to prefix
        if (delimiter != null) query += "delimiter" to delimiter
        if (token != null) query += "continuation-token" to token
        return send(Request("GET", root, query = query)) { response, _ -> S3Xml.listObjects(response.bytes()) }
    }

    private suspend fun headObject(root: String, key: String): CloudItem? = try {
        send(Request("HEAD", root, key)) { response, _ -> itemFromHeaders(root, key, response) }
    } catch (error: HttpError) {
        if (error.status == 404) null else throw error
    }

    private suspend fun folderStat(root: String, prefix: String): CloudItem {
        val page = listPage(root, prefix, null, null, 1)
        if (page.objects.isEmpty()) throw CloudException(ErrorCode.NOT_FOUND, "No such item")
        return CloudItem(root, prefix, prefix.trimEnd('/').substringAfterLast('/'), ItemKind.FOLDER)
    }

    private suspend fun deleteObject(root: String, key: String) {
        send(Request("DELETE", root, key)) { _, _ -> }
    }

    private suspend fun multipartUpload(root: String, key: String, source: Path, size: Long, contentType: String, progress: ((Long) -> Unit)?) {
        val uploadId = send(Request("POST", root, key, listOf("uploads" to ""), mapOf("content-type" to contentType),
            Body.Bytes(ByteArray(0)), idempotent = false)) { response, _ ->
            S3Xml.parse(response.bytes())?.let { S3Xml.text(it, "UploadId")?.trim() }?.takeIf { it.isNotEmpty() }
        } ?: throw CloudException(ErrorCode.PROVIDER_ERROR, "Multipart upload did not start")
        try {
            val partSize = maxOf(MIN_PART_SIZE, (size + PART_COUNT_TARGET - 1) / PART_COUNT_TARGET)
            val etags = mutableListOf<String>()
            var offset = 0L
            while (offset < size) {
                currentCoroutineContext().ensureActive()
                val length = minOf(partSize, size - offset)
                val base = offset
                val partProgress = progress?.let { report -> { sent: Long -> report(base + sent) } }
                val query = listOf("partNumber" to (etags.size + 1).toString(), "uploadId" to uploadId)
                etags += send(Request("PUT", root, key, query, body = Body.FileSlice(source, offset, length, partProgress))) { response, _ ->
                    response.header("ETag") ?: throw CloudException(ErrorCode.PROVIDER_ERROR, "Part upload returned no ETag")
                }
                offset += length
            }
            val xml = buildString {
                append("<CompleteMultipartUpload>")
                etags.forEachIndexed { index, etag ->
                    append("<Part><PartNumber>").append(index + 1).append("</PartNumber><ETag>")
                    append(S3Xml.escape(etag)).append("</ETag></Part>")
                }
                append("</CompleteMultipartUpload>")
            }
            send(Request("POST", root, key, listOf("uploadId" to uploadId), mapOf("content-type" to "application/xml"),
                Body.Bytes(xml.toByteArray(Charsets.UTF_8)), idempotent = false)) { response, _ -> failOnErrorBody(response) }
        } catch (error: Throwable) {
            withContext(NonCancellable) { abortMultipart(root, key, uploadId) }
            throw error
        }
    }

    private suspend fun abortMultipart(root: String, key: String, uploadId: String) {
        val status = try {
            send(Request("DELETE", root, key, listOf("uploadId" to uploadId))) { response, _ -> response.status }
        } catch (_: Exception) {
            -1
        }
        onMultipartAbort?.invoke(status)
    }

    private suspend fun resolveTarget(root: String, wanted: String, overwrite: Overwrite): String {
        if (overwrite == Overwrite.REPLACE || headObject(root, wanted) == null) return wanted
        if (overwrite == Overwrite.FAIL) throw CloudException(ErrorCode.CONFLICT, "Target exists")
        val slash = wanted.lastIndexOf('/')
        val folder = if (slash >= 0) wanted.substring(0, slash + 1) else ""
        val name = wanted.substring(slash + 1)
        val dot = name.lastIndexOf('.').takeIf { it > 0 } ?: name.length
        val stem = name.substring(0, dot)
        val extension = name.substring(dot)
        var number = 1
        while (true) {
            val candidate = "$folder$stem ($number)$extension"
            if (headObject(root, candidate) == null) return candidate
            number++
        }
    }

    // ---- HTTP and signing ----------------------------------------------------------------------------------------

    private sealed class Body {
        abstract val length: Long

        class Bytes(val data: ByteArray) : Body() {
            override val length: Long get() = data.size.toLong()
        }

        class FileSlice(val file: Path, val offset: Long, override val length: Long, val progress: ((Long) -> Unit)?) : Body()
    }

    private class Request(
        val method: String,
        val bucket: String?,
        val key: String = "",
        val query: List<Pair<String, String>> = emptyList(),
        val headers: Map<String, String> = emptyMap(),
        val body: Body? = null,
        val idempotent: Boolean = true,
    )

    private class Response(val status: Int, private val connection: HttpURLConnection) {
        fun header(name: String): String? = connection.getHeaderField(name)
        fun headerFields(): Map<String?, List<String>> = connection.headerFields
        fun stream(): InputStream = connection.inputStream
        fun bytes(): ByteArray = connection.inputStream.use { it.readBytes() }
    }

    /** A provider answer outside 2xx. Holds no request details, so it can never leak a key or signature. */
    private class HttpError(
        val status: Int,
        val providerCode: String?,
        val requestId: String?,
        val retryAfterMs: Long?,
    ) : Exception("S3 request failed")

    private class Location(val url: String, val host: String, val canonicalUri: String)

    private fun locate(bucket: String?, key: String, query: String): Location {
        val virtual = bucket != null && config.addressing == Addressing.VIRTUAL && DNS_BUCKET.matches(bucket)
        val host = if (virtual) "$bucket.$endpointHost" else endpointHost
        val path = buildString {
            append(basePath)
            if (bucket != null && !virtual) append('/').append(SigV4.encode(bucket))
            if (key.isNotEmpty()) append('/').append(SigV4.encode(key, keepSlash = true))
            if (isEmpty()) append('/')
        }
        return Location("$scheme://$host$path" + (if (query.isEmpty()) "" else "?$query"), host, path)
    }

    private suspend fun resolveCredential(): ResolvedCredential = try {
        resolver.resolve(config.credentialRef, config.sessionTokenRef)
    } catch (error: CloudException) {
        throw error
    } catch (error: CancellationException) {
        throw error
    } catch (error: Exception) {
        throw CloudException(ErrorCode.AUTHENTICATION, "Credentials could not be resolved", cause = error)
    }

    private suspend fun <T> send(request: Request, handle: (Response, Job) -> T): T {
        var attempt = 1
        while (true) {
            currentCoroutineContext().ensureActive()
            val credential = resolveCredential()
            val waitMs = try {
                return exchange(request, credential, handle)
            } catch (error: HttpError) {
                if (!request.idempotent || attempt >= MAX_ATTEMPTS || error.status !in RETRY_STATUS) throw error
                error.retryAfterMs ?: backoff(attempt)
            } catch (error: IOException) {
                currentCoroutineContext().ensureActive()
                if (!request.idempotent || attempt >= MAX_ATTEMPTS || error is SocketTimeoutException ||
                    error is UnknownHostException || error is SSLHandshakeException
                ) throw error
                backoff(attempt)
            }
            delay(waitMs.coerceIn(0, MAX_RETRY_WAIT_MS))
            attempt++
        }
    }

    private fun backoff(attempt: Int): Long = 200L * (1L shl (attempt - 1)) + (Math.random() * 100).toLong()

    private suspend fun <T> exchange(request: Request, credential: ResolvedCredential, handle: (Response, Job) -> T): T =
        withContext(Dispatchers.IO) {
            val job = coroutineContext.job
            val location = locate(request.bucket, request.key, SigV4.canonicalQuery(request.query))
            val body = request.body
            val payloadHash = when (body) {
                null -> SigV4.EMPTY_SHA256
                is Body.Bytes -> SigV4.sha256Hex(body.data)
                is Body.FileSlice -> if (secure) SigV4.UNSIGNED_PAYLOAD else hashSlice(body, job)
            }
            val headers = SigV4.authorize(
                request.method, location.canonicalUri, request.query, request.headers + ("host" to location.host),
                payloadHash, credential, region, clock.instant(),
            )
            val connection = URL(location.url).openConnection() as HttpURLConnection
            connection.requestMethod = request.method
            connection.connectTimeout = CONNECT_TIMEOUT_MS
            connection.readTimeout = READ_TIMEOUT_MS
            connection.instanceFollowRedirects = false
            connection.useCaches = false
            connection.setRequestProperty("Accept-Encoding", "identity")
            for ((name, value) in headers) if (name != "host") connection.setRequestProperty(name, value)
            val sendsBody = body != null || request.method == "PUT" || request.method == "POST"
            if (sendsBody) {
                connection.doOutput = true
                connection.setFixedLengthStreamingMode(body?.length ?: 0L)
            }
            val finished = AtomicBoolean(false)
            val watcher = launch(start = CoroutineStart.UNDISPATCHED) {
                try {
                    awaitCancellation()
                } finally {
                    if (!finished.get()) connection.disconnect()
                }
            }
            var completed = false
            try {
                if (sendsBody) connection.outputStream.use { writeBody(body, it, job) }
                val status = connection.responseCode
                if (status !in 200..299) throw readError(connection, status)
                val result = handle(Response(status, connection), job)
                completed = true
                result
            } catch (error: IOException) {
                job.ensureActive()
                throw error
            } finally {
                finished.set(true)
                watcher.cancel()
                if (!completed) connection.disconnect()
            }
        }

    private fun writeBody(body: Body?, output: OutputStream, job: Job) {
        when (body) {
            null -> Unit
            is Body.Bytes -> output.write(body.data)
            is Body.FileSlice -> readSlice(body, job) { buffer, count, total ->
                output.write(buffer, 0, count)
                body.progress?.invoke(total)
            }
        }
    }

    private fun hashSlice(body: Body.FileSlice, job: Job): String {
        val digest = MessageDigest.getInstance("SHA-256")
        readSlice(body, job) { buffer, count, _ -> digest.update(buffer, 0, count) }
        return SigV4.hex(digest.digest())
    }

    private inline fun readSlice(body: Body.FileSlice, job: Job, consume: (ByteArray, Int, Long) -> Unit) {
        FileChannel.open(body.file, StandardOpenOption.READ).use { channel ->
            channel.position(body.offset)
            val array = ByteArray(BUFFER_SIZE)
            val buffer = ByteBuffer.wrap(array)
            var done = 0L
            while (done < body.length) {
                job.ensureActive()
                buffer.clear()
                buffer.limit(minOf(BUFFER_SIZE.toLong(), body.length - done).toInt())
                val read = channel.read(buffer)
                if (read < 0) throw IOException("Source file changed during upload")
                done += read
                consume(array, read, done)
            }
        }
    }

    private fun readError(connection: HttpURLConnection, status: Int): HttpError {
        val body = try {
            connection.errorStream?.use { readLimited(it, 64 * 1024) } ?: ByteArray(0)
        } catch (_: IOException) {
            ByteArray(0)
        }
        val root = try { S3Xml.parse(body) } catch (_: Exception) { null }
        val code = root?.let { S3Xml.text(it, "Code") }?.trim()?.takeIf { it.isNotEmpty() }
        val requestId = connection.getHeaderField("x-amz-request-id") ?: root?.let { S3Xml.text(it, "RequestId") }
        val retryAfter = connection.getHeaderField("Retry-After")?.trim()?.toLongOrNull()?.times(1_000)
        return HttpError(status, code, requestId, retryAfter)
    }

    /** CopyObject and CompleteMultipartUpload can answer 200 with an error document. */
    private fun failOnErrorBody(response: Response) {
        val root = try { S3Xml.parse(response.bytes()) } catch (_: Exception) { null } ?: return
        if (S3Xml.name(root) == "Error") {
            throw HttpError(response.status, S3Xml.text(root, "Code")?.trim(), S3Xml.text(root, "RequestId"), null)
        }
    }

    private fun readLimited(input: InputStream, limit: Int): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        val buffer = ByteArray(8 * 1024)
        while (out.size() < limit) {
            val read = input.read(buffer, 0, minOf(buffer.size, limit - out.size()))
            if (read < 0) break
            out.write(buffer, 0, read)
        }
        return out.toByteArray()
    }

    // ---- mapping -------------------------------------------------------------------------------------------------

    private suspend fun <T> mapped(options: OperationOptions?, block: suspend () -> T): T = try {
        val deadline = options?.deadlineMs
        if (deadline != null) withTimeout(deadline) { block() } else block()
    } catch (error: CloudException) {
        throw error
    } catch (error: CancellationException) {
        throw CloudException(ErrorCode.CANCELLED, "Operation cancelled", cause = error)
    } catch (error: HttpError) {
        throw error.toCloudException()
    } catch (error: IllegalArgumentException) {
        throw CloudException(ErrorCode.INVALID_CONFIG, "Invalid configuration or argument", cause = error)
    } catch (error: Exception) {
        throw CloudException(ErrorCode.NETWORK, "S3 request failed", cause = error)
    }

    private fun HttpError.toCloudException(): CloudException {
        val code = when (providerCode) {
            "InvalidAccessKeyId", "SignatureDoesNotMatch", "ExpiredToken", "InvalidToken" -> ErrorCode.AUTHENTICATION
            "AccessDenied", "AllAccessDisabled" -> ErrorCode.PERMISSION
            "NoSuchKey", "NoSuchBucket", "NotFound", "NoSuchUpload" -> ErrorCode.NOT_FOUND
            "BucketAlreadyExists", "BucketAlreadyOwnedByYou", "PreconditionFailed", "OperationAborted" -> ErrorCode.CONFLICT
            "SlowDown", "Throttling", "ThrottlingException" -> ErrorCode.THROTTLED
            "QuotaExceeded", "StorageFull" -> ErrorCode.QUOTA
            "PermanentRedirect", "AuthorizationHeaderMalformed", "IllegalLocationConstraintException" -> ErrorCode.INVALID_CONFIG
            null -> when (status) {
                401 -> ErrorCode.AUTHENTICATION
                403 -> ErrorCode.PERMISSION
                404 -> ErrorCode.NOT_FOUND
                409, 412 -> ErrorCode.CONFLICT
                429, 503 -> ErrorCode.THROTTLED
                else -> ErrorCode.PROVIDER_ERROR
            }
            else -> ErrorCode.PROVIDER_ERROR
        }
        val detail = providerCode?.let { "HTTP $status, $it" } ?: "HTTP $status"
        return CloudException(code, "S3 request failed ($detail)", providerCode, requestId,
            if (code == ErrorCode.THROTTLED) retryAfterMs else null)
    }

    // ---- items ---------------------------------------------------------------------------------------------------

    private fun fileItem(root: String, row: S3Xml.ObjectRow) = CloudItem(
        root, row.key, row.key.substringAfterLast('/'), ItemKind.FILE, row.size, isoTime(row.lastModified), row.etag?.trim('"')
    )

    private fun itemFromHeaders(root: String, key: String, response: Response): CloudItem {
        val metadata = response.headerFields().entries.mapNotNull { (name, values) ->
            val lower = name?.lowercase() ?: return@mapNotNull null
            if (lower.startsWith("x-amz-meta-")) lower.removePrefix("x-amz-meta-") to values.firstOrNull().orEmpty() else null
        }.toMap()
        return CloudItem(
            root, key, key.substringAfterLast('/'), ItemKind.FILE,
            response.header("Content-Length")?.trim()?.toLongOrNull(),
            httpTime(response.header("Last-Modified")),
            response.header("ETag")?.trim('"'),
            response.header("x-amz-version-id"),
            response.header("Content-Type"),
            metadata,
        )
    }

    private fun isoTime(value: String?): String? = value?.let {
        try { Instant.parse(it).toString() } catch (_: Exception) { it }
    }

    private fun httpTime(value: String?): String? = value?.let {
        try { Instant.from(DateTimeFormatter.RFC_1123_DATE_TIME.parse(it)).toString() } catch (_: Exception) { it }
    }

    private fun contentTypeFor(key: String): String {
        val extension = key.substringAfterLast('/').substringAfterLast('.', "")
        val guessed = if (SIMPLE_EXTENSION.matches(extension)) URLConnection.guessContentTypeFromName("file.$extension") else null
        return guessed ?: "application/octet-stream"
    }

    private fun fold(value: String): String = Normalizer.normalize(value, Normalizer.Form.NFC).lowercase()
}
