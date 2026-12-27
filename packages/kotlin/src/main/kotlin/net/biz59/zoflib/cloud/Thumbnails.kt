package net.biz59.zoflib.cloud

import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull

/**
 * Thumbnails kept beside the files (spec/thumbnails.md, version 1): their names, which keys are reserved, the picture
 * size and the facts carried inside the JPEG. Pure functions; making and decoding the picture is the app's job.
 */
object Thumbnails {
    const val VERSION = 1
    const val FOLDER = ".zofle-thumbs/"
    const val RESERVED_PREFIX = ".zofle-"
    const val CONTENT_TYPE = "image/jpeg"
    const val LONG_SIDE_PX = 400
    const val SMALL_LONG_SIDE_PX = 320
    const val QUALITY_START = 80
    val QUALITY_STEPS = listOf(80, 70, 60, 50)
    const val TARGET_MAX_BYTES = 40 * 1024
    const val WRITER_MAX_BYTES = 96 * 1024
    const val READER_MAX_BYTES = 256 * 1024
    const val FIRST_VIEW_MAX_SOURCE_BYTES = 20L * 1024 * 1024
    const val STALE_AFTER_MS = 3_600_000L
    const val MISSING_RETRY_MS = 86_400_000L
    const val LOCAL_CACHE_DEFAULT_BYTES = 200L * 1024 * 1024

    private val NAME_TAG = "zofle-thumb-v1\n".toByteArray(Charsets.US_ASCII)
    private val HEX = "0123456789abcdef".toCharArray()

    /** The thumbnail's key for the file [key] (exactly as listed, no normalization) of [size] bytes. */
    fun name(key: String, size: Long): String {
        require(size >= 0) { "size must not be negative" }
        val digest = MessageDigest.getInstance("SHA-256").run {
            update(NAME_TAG)
            update(key.toByteArray(Charsets.UTF_8))
            update('\n'.code.toByte())
            update(size.toString().toByteArray(Charsets.US_ASCII))
            digest()
        }
        val hex = CharArray(64)
        digest.forEachIndexed { i, b ->
            hex[i * 2] = HEX[(b.toInt() shr 4) and 0xf]
            hex[i * 2 + 1] = HEX[b.toInt() and 0xf]
        }
        val h = String(hex)
        return "${FOLDER}v$VERSION/${h.substring(0, 2)}/$h.jpg"
    }

    /** App data (first path segment starts with `.zofle-`): never listed, searched, counted or thumbnailed. */
    fun isReserved(key: String): Boolean = key.substringBefore('/').startsWith(RESERVED_PREFIX)

    /** Whether the file may have a thumbnail: not a folder entry, not reserved, not empty. */
    fun eligible(key: String, size: Long): Boolean =
        size > 0 && key.isNotEmpty() && !key.endsWith("/") && !isReserved(key)

    /** [items] without reserved keys: use on every list, search result and count. */
    fun visible(items: List<CloudItem>): List<CloudItem> = items.filterNot { isReserved(it.path) }

    /** The thumbnail of [item], or null when it can have none. */
    fun nameFor(item: CloudItem): String? {
        val size = item.size ?: return null
        return if (item.kind == ItemKind.FILE && eligible(item.path, size)) name(item.path, size) else null
    }

    /** Pixel size of the thumbnail for a [width] x [height] source (after orientation): long side [longSide], never upscaled. */
    fun scaledSize(width: Int, height: Int, longSide: Int = LONG_SIDE_PX): Pair<Int, Int> {
        require(width > 0 && height > 0) { "size must be positive" }
        val long = maxOf(width, height)
        if (long <= longSide) return width to height
        val scale = longSide.toDouble() / long
        val w = if (width >= height) longSide else maxOf(1, Math.round(width * scale).toInt())
        val h = if (height > width) longSide else maxOf(1, Math.round(height * scale).toInt())
        return w to h
    }

    /** Whether a thumbnail last written at [thumbModifiedMs] may be made again for a file modified at [fileModifiedMs]. */
    fun isStale(thumbModifiedMs: Long, fileModifiedMs: Long): Boolean = fileModifiedMs - thumbModifiedMs > STALE_AFTER_MS
}

enum class ThumbKind(val wire: String) {
    IMAGE("image"), VIDEO("video"), AUDIO("audio"), PDF("pdf"), OTHER("other");

    companion object {
        fun of(wire: String): ThumbKind = entries.firstOrNull { it.wire == wire } ?: OTHER
    }
}

/** Facts about the source file carried in the thumbnail's COM segment (spec/thumbnails.md section 3). */
data class ThumbMeta(
    val kind: ThumbKind,
    val size: Long,
    val width: Int? = null,
    val height: Int? = null,
    val durationMs: Long? = null,
    val taken: String? = null,
    val pages: Int? = null,
    val version: Int = Thumbnails.VERSION,
) {
    init {
        require(size >= 0) { "size must not be negative" }
        require(taken == null || TAKEN.matches(taken)) { "taken must be YYYY-MM-DDTHH:MM:SS with an optional Z or +HH:MM" }
    }

    /** The JSON body, fields in a fixed order, no spaces. */
    fun toJson(): String = buildString {
        append("{\"v\":").append(version)
        append(",\"kind\":\"").append(kind.wire).append('"')
        append(",\"size\":").append(size)
        width?.let { append(",\"w\":").append(it) }
        height?.let { append(",\"h\":").append(it) }
        durationMs?.let { append(",\"duration_ms\":").append(it) }
        taken?.let { append(",\"taken\":\"").append(it).append('"') }
        pages?.let { append(",\"pages\":").append(it) }
        append('}')
    }

    companion object {
        const val MAX_BODY_BYTES = 1024
        private val TAKEN = Regex("""\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}(Z|[+-]\d{2}:\d{2})?""")

        /** Reads a body; null when it is not a JSON object with `v`, `kind` and `size`. Unknown fields are ignored. */
        fun parse(json: String): ThumbMeta? = try {
            val o = Json.parseToJsonElement(json).jsonObject
            fun num(k: String): Long? = o[k]?.jsonPrimitive?.takeIf { !it.isString }?.longOrNull
            val kindWire = o["kind"]?.jsonPrimitive?.takeIf { it.isString }?.content ?: return null
            val size = num("size") ?: return null
            val version = o["v"]?.jsonPrimitive?.takeIf { !it.isString }?.intOrNull ?: return null
            val taken = o["taken"]?.jsonPrimitive?.takeIf { it.isString }?.content
                ?.takeIf { it.isNotEmpty() && TAKEN.matches(it) }
            ThumbMeta(
                kind = ThumbKind.of(kindWire),
                size = size,
                width = num("w")?.toInt(),
                height = num("h")?.toInt(),
                durationMs = num("duration_ms"),
                taken = taken,
                pages = num("pages")?.toInt(),
                version = version,
            )
        } catch (_: Exception) {
            null
        }
    }
}

/** Puts [ThumbMeta] into a JPEG and reads it back, as a COM segment before the first SOS. */
object ThumbJpeg {
    private val PREFIX = "zofle-thumb\u0000".toByteArray(Charsets.US_ASCII)

    /** [jpeg] with the metadata segment after APP0 (JFIF) when there is one, else after SOI. Any old one is dropped. */
    fun withMeta(jpeg: ByteArray, meta: ThumbMeta): ByteArray {
        val body = meta.toJson().toByteArray(Charsets.UTF_8)
        require(body.size <= ThumbMeta.MAX_BODY_BYTES) { "metadata over ${ThumbMeta.MAX_BODY_BYTES} bytes" }
        val segments = segments(jpeg) ?: throw IllegalArgumentException("not a JPEG")
        val payload = PREFIX + body
        val out = ByteArrayOutputStream(jpeg.size + payload.size + 4)
        out.write(jpeg, 0, 2)
        var at = 2
        var written = false
        for (s in segments) {
            if (!written && s.marker != APP0) {
                writeCom(out, payload); written = true
            }
            if (s.marker == COM && s.isOurs(jpeg)) { at = s.end; continue }
            out.write(jpeg, s.start, s.end - s.start)
            at = s.end
        }
        if (!written) writeCom(out, payload)
        out.write(jpeg, at, jpeg.size - at)
        return out.toByteArray()
    }

    /** The metadata in [jpeg], or null when it has none or it does not parse. */
    fun readMeta(jpeg: ByteArray): ThumbMeta? {
        val segments = segments(jpeg) ?: return null
        val s = segments.firstOrNull { it.marker == COM && it.isOurs(jpeg) } ?: return null
        val from = s.start + 4 + PREFIX.size
        return ThumbMeta.parse(String(jpeg, from, s.end - from, Charsets.UTF_8))
    }

    private const val SOI = 0xD8
    private const val SOS = 0xDA
    private const val APP0 = 0xE0
    private const val COM = 0xFE

    private class Segment(val marker: Int, val start: Int, val end: Int)

    private fun Segment.isOurs(jpeg: ByteArray): Boolean {
        val from = start + 4
        if (end - from < PREFIX.size) return false
        return PREFIX.indices.all { jpeg[from + it] == PREFIX[it] }
    }

    /** Marker segments between SOI and SOS (SOS itself excluded); null when [jpeg] is not a well-formed JPEG start. */
    private fun segments(jpeg: ByteArray): List<Segment>? {
        if (jpeg.size < 4 || u(jpeg, 0) != 0xFF || u(jpeg, 1) != SOI) return null
        val list = ArrayList<Segment>()
        var i = 2
        while (i + 4 <= jpeg.size) {
            if (u(jpeg, i) != 0xFF) return null
            val marker = u(jpeg, i + 1)
            if (marker == SOS) return list
            val len = (u(jpeg, i + 2) shl 8) or u(jpeg, i + 3)
            if (len < 2 || i + 2 + len > jpeg.size) return null
            list += Segment(marker, i, i + 2 + len)
            i += 2 + len
        }
        return null
    }

    private fun writeCom(out: ByteArrayOutputStream, payload: ByteArray) {
        val len = payload.size + 2
        out.write(0xFF); out.write(COM); out.write(len shr 8); out.write(len and 0xFF)
        out.write(payload)
    }

    private fun u(b: ByteArray, i: Int) = b[i].toInt() and 0xFF
}
