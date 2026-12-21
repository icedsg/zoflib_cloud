package net.biz59.zoflib.cloud.android.conformance

import net.biz59.zoflib.cloud.android.*
import java.io.FileDescriptor
import java.io.FileOutputStream
import java.io.PrintStream
import java.nio.file.Files
import java.util.Base64
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject

// Conformance driver (conformance/README.md). Memory store by default. With ZOFLIB_S3_ENDPOINT, ZOFLIB_S3_ACCESS and
// ZOFLIB_S3_SECRET set it talks to that disposable S3-compatible endpoint (bucket test-bucket, emptied by `reset`);
// never point it at real data.

private const val ROOT = "test-bucket"

private interface Harness {
    val store: CloudStore
    suspend fun reset(seed: List<Pair<String, ByteArray>>)
    suspend fun dump(): List<String>
}

private class MemoryHarness : Harness {
    override val store = MemoryCloudStore()
    override suspend fun reset(seed: List<Pair<String, ByteArray>>) =
        store.reset(seed.associate { it.first to MemoryCloudStore.Entry(it.second, "2026-01-01T00:00:00Z") })
    override suspend fun dump() = store.dump()
}

private class S3Harness(endpoint: String, access: String, secret: String) : Harness {
    override val store: CloudStore = S3Store.create(
        ConnectionConfig("minio", endpoint, "us-east-1", root = ROOT, credentialRef = "env", allowInsecureHttp = true)
    ) { _, _ -> ResolvedCredential(access, secret) }

    override suspend fun reset(seed: List<Pair<String, ByteArray>>) {
        for (key in dump()) store.delete(ROOT, key, OperationOptions(destructive = true))
        for ((path, bytes) in seed) {
            val temp = Files.createTempFile("zoflib-driver-", ".bin")
            try { Files.write(temp, bytes); store.upload(ROOT, path, temp, OperationOptions(overwrite = Overwrite.REPLACE)) }
            finally { Files.deleteIfExists(temp) }
        }
    }

    override suspend fun dump(): List<String> =
        store.search(ROOT, "", "", OperationOptions(limit = Int.MAX_VALUE)).first.map { it.path }.sortedWith(utf8Order)
}

fun main() = runBlocking {
    val out = PrintStream(FileOutputStream(FileDescriptor.out), true, "UTF-8")
    val endpoint = System.getenv("ZOFLIB_S3_ENDPOINT")
    val harness: Harness = if (endpoint.isNullOrEmpty()) MemoryHarness()
    else S3Harness(endpoint, System.getenv("ZOFLIB_S3_ACCESS").orEmpty(), System.getenv("ZOFLIB_S3_SECRET").orEmpty())
    val reader = System.`in`.bufferedReader(Charsets.UTF_8)
    while (true) {
        val line = reader.readLine() ?: break
        if (line.isBlank()) continue
        val request = JSONObject(line)
        val id = request.opt("id") ?: JSONObject.NULL
        val response = JSONObject().put("id", id)
        try {
            response.put("ok", true).put("result", execute(harness, request))
        } catch (error: CloudException) {
            response.put("ok", false).put("error", JSONObject().put("code", error.code.wire).put("message", error.message ?: error.code.wire))
        } catch (error: Exception) {
            response.put("ok", false).put("error", JSONObject().put("code", "provider_error").put("message", "driver error"))
        }
        out.println(response.toString())
    }
}

private fun bytesOf(row: JSONObject): ByteArray =
    if (row.has("content_b64") && !row.isNull("content_b64")) Base64.getDecoder().decode(row.getString("content_b64"))
    else row.optString("content", "").encodeToByteArray()

private suspend fun execute(harness: Harness, request: JSONObject): Any {
    val store = harness.store
    val op = request.getString("op")
    val args = request.optJSONObject("args") ?: JSONObject()
    val o = request.optJSONObject("options") ?: JSONObject()
    if (o.opt("cancel") == "before" && op != "reset" && op != "dump") {
        throw CloudException(ErrorCode.CANCELLED, "Cancelled before start")
    }
    val options = OperationOptions(
        pageSize = o.optInt("page_size", 1_000),
        limit = o.optInt("limit", 1_000),
        maxBytes = if (o.has("max_bytes")) o.getLong("max_bytes") else null,
        overwrite = when (o.optString("overwrite")) { "replace" -> Overwrite.REPLACE; "rename" -> Overwrite.RENAME; else -> Overwrite.FAIL },
        destructive = o.optBoolean("destructive", false),
        recursive = o.optBoolean("recursive", false),
    )
    val root = args.optString("root", ROOT)
    return when (op) {
        "reset" -> {
            val seed = args.optJSONArray("seed") ?: JSONArray()
            harness.reset((0 until seed.length()).map { seed.getJSONObject(it).let { row -> row.getString("path") to bytesOf(row) } })
            JSONObject().put("count", seed.length())
        }
        "dump" -> JSONArray(harness.dump())
        "testConnection" -> JSONObject().put("capabilities", JSONArray(store.testConnection().capabilities.toList()))
        "listRoots" -> JSONArray(store.listRoots().map(::itemJson))
        "list" -> store.list(root, args.optString("path", ""), args.optString("token").ifEmpty { null }, options).let { page ->
            JSONObject().put("items", JSONArray(page.items.map(::itemJson))).put("next_token", page.nextToken ?: JSONObject.NULL)
        }
        "stat" -> itemJson(store.stat(root, args.getString("path")))
        "search" -> {
            val cancelAfter = o.optJSONObject("cancel")?.optInt("after_items")
            val actual = if (cancelAfter != null) options.copy(limit = maxOf(options.limit, cancelAfter + 1)) else options
            val (items, truncated) = store.search(root, args.optString("under", ""), args.getString("query"), actual)
            if (cancelAfter != null && items.size >= cancelAfter) throw CloudException(ErrorCode.CANCELLED, "Cancelled after $cancelAfter items")
            JSONObject().put("items", JSONArray(items.map(::itemJson))).put("truncated", truncated)
        }
        "download" -> {
            val temp = Files.createTempFile("zoflib-driver-", ".bin")
            try {
                val item = store.download(root, args.getString("path"), temp, options)
                JSONObject().put("content_b64", Base64.getEncoder().encodeToString(Files.readAllBytes(temp))).put("size", orNull(item.size))
            } finally { Files.deleteIfExists(temp) }
        }
        "upload" -> {
            val temp = Files.createTempFile("zoflib-driver-", ".bin")
            try { Files.write(temp, bytesOf(args)); receiptJson(store.upload(root, args.getString("path"), temp, options)) }
            finally { Files.deleteIfExists(temp) }
        }
        "copy" -> receiptJson(store.copy(root, args.getString("path"), args.getString("to"), options))
        "move" -> receiptJson(store.move(root, args.getString("path"), args.getString("to"), options))
        "delete" -> receiptJson(store.delete(root, args.getString("path"), options))
        else -> throw CloudException(ErrorCode.UNSUPPORTED, "Unknown operation")
    }
}

private fun orNull(value: Any?): Any = value ?: JSONObject.NULL

private fun itemJson(item: CloudItem): JSONObject = JSONObject()
    .put("root", item.root).put("path", item.path).put("name", item.name).put("kind", item.kind.wire)
    .put("size", orNull(item.size)).put("modified", orNull(item.modified)).put("etag", orNull(item.etag))
    .put("version_id", orNull(item.versionId)).put("content_type", orNull(item.contentType))
    .put("metadata", JSONObject(item.metadata))

private fun receiptJson(receipt: OperationReceipt): JSONObject = JSONObject()
    .put("operation", receipt.operation).put("state", receipt.state)
    .put("items", JSONArray(receipt.items.map(::itemJson)))
    .put("request_id", orNull(receipt.requestId))
    .put("undo", receipt.undo?.let { JSONObject(it) } ?: JSONObject.NULL)
