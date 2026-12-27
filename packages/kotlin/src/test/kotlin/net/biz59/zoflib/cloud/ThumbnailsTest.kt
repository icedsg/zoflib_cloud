package net.biz59.zoflib.cloud

import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import javax.imageio.ImageIO
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlin.test.*

class ThumbnailsTest {
    private val repo = File(System.getProperty("zoflib.repo") ?: "../..")

    private fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }

    @Test fun `names, eligibility and reserved keys match the shared fixtures`() {
        val cases = Json.parseToJsonElement(
            File(repo, "fixtures/thumbnails/names.json").readText(Charsets.UTF_8)
        ).jsonObject.getValue("cases").jsonArray
        assertTrue(cases.size >= 20)
        for (element in cases) {
            val c = element.jsonObject
            val key = c.getValue("key").jsonPrimitive.content
            val size = c.getValue("size").jsonPrimitive.long
            val note = c.getValue("note").jsonPrimitive.content
            assertEquals(c.getValue("key_utf8_hex").jsonPrimitive.content, hex(key.toByteArray(Charsets.UTF_8)), "key bytes: $note")
            assertEquals(c.getValue("name").jsonPrimitive.content, Thumbnails.name(key, size), "name: $note")
            assertEquals(c.getValue("eligible").jsonPrimitive.boolean, Thumbnails.eligible(key, size), "eligible: $note")
            assertEquals(c.getValue("hidden").jsonPrimitive.boolean, Thumbnails.isReserved(key), "hidden: $note")
        }
    }

    @Test fun `constants match spec thumbnails json`() {
        val s = Json.parseToJsonElement(
            File(repo, "spec/thumbnails.json").readText(Charsets.UTF_8)
        ).jsonObject
        assertEquals(s.getValue("folder").jsonPrimitive.content, Thumbnails.FOLDER)
        assertEquals(s.getValue("reserved_first_segment_prefix").jsonPrimitive.content, Thumbnails.RESERVED_PREFIX)
        val img = s.getValue("image").jsonObject
        assertEquals(img.getValue("format").jsonPrimitive.content, Thumbnails.CONTENT_TYPE)
        assertEquals(img.getValue("long_side_px").jsonPrimitive.int, Thumbnails.LONG_SIDE_PX)
        assertEquals(img.getValue("quality_start").jsonPrimitive.int, Thumbnails.QUALITY_START)
        assertEquals(img.getValue("target_max_bytes").jsonPrimitive.int, Thumbnails.TARGET_MAX_BYTES)
        assertEquals(img.getValue("writer_max_bytes").jsonPrimitive.int, Thumbnails.WRITER_MAX_BYTES)
        assertEquals(img.getValue("reader_max_bytes").jsonPrimitive.int, Thumbnails.READER_MAX_BYTES)
        assertEquals(s.getValue("metadata").jsonObject.getValue("max_body_bytes").jsonPrimitive.int, ThumbMeta.MAX_BODY_BYTES)
        assertEquals(s.getValue("first_view_max_source_bytes").jsonPrimitive.long, Thumbnails.FIRST_VIEW_MAX_SOURCE_BYTES)
        assertEquals(s.getValue("stale_after_seconds").jsonPrimitive.long * 1000, Thumbnails.STALE_AFTER_MS)
        assertEquals(s.getValue("missing_retry_seconds").jsonPrimitive.long * 1000, Thumbnails.MISSING_RETRY_MS)
        assertEquals(s.getValue("local_cache_default_bytes").jsonPrimitive.long, Thumbnails.LOCAL_CACHE_DEFAULT_BYTES)
    }

    @Test fun `NFC and NFD keys get different thumbnails`() {
        assertNotEquals(Thumbnails.name("café.jpg", 10), Thumbnails.name("café.jpg", 10))
    }

    @Test fun `reserved keys are left out of lists and have no thumbnail`() {
        val items = listOf(
            CloudItem("b", ".zofle-thumbs/", ".zofle-thumbs", ItemKind.FOLDER),
            CloudItem("b", ".zofle-inbox/x.zofle", "x.zofle", ItemKind.FILE, 5),
            CloudItem("b", "photos/", "photos", ItemKind.FOLDER),
            CloudItem("b", "a.jpg", "a.jpg", ItemKind.FILE, 7),
            CloudItem("b", "photos/.zofle-thumbs/b.jpg", "b.jpg", ItemKind.FILE, 9),
        )
        assertEquals(listOf("photos/", "a.jpg", "photos/.zofle-thumbs/b.jpg"), Thumbnails.visible(items).map { it.path })
        assertNull(Thumbnails.nameFor(items[0]))
        assertNull(Thumbnails.nameFor(items[1]))
        assertNull(Thumbnails.nameFor(items[2]))
        assertEquals(Thumbnails.name("a.jpg", 7), Thumbnails.nameFor(items[3]))
        assertNull(Thumbnails.nameFor(CloudItem("b", "nosize.jpg", "nosize.jpg", ItemKind.FILE, null)))
    }

    @Test fun `scaled size keeps the aspect and never upscales`() {
        assertEquals(400 to 300, Thumbnails.scaledSize(4032, 3024))
        assertEquals(300 to 400, Thumbnails.scaledSize(3024, 4032))
        assertEquals(400 to 400, Thumbnails.scaledSize(5000, 5000))
        assertEquals(400 to 1, Thumbnails.scaledSize(20000, 10))
        assertEquals(320 to 240, Thumbnails.scaledSize(640, 480, Thumbnails.SMALL_LONG_SIDE_PX))
        assertEquals(200 to 100, Thumbnails.scaledSize(200, 100))
        assertFailsWith<IllegalArgumentException> { Thumbnails.scaledSize(0, 10) }
    }

    @Test fun `stale after one hour`() {
        assertFalse(Thumbnails.isStale(thumbModifiedMs = 1_000, fileModifiedMs = 1_000 + 3_600_000))
        assertTrue(Thumbnails.isStale(thumbModifiedMs = 1_000, fileModifiedMs = 1_001 + 3_600_000))
        assertFalse(Thumbnails.isStale(thumbModifiedMs = 9_000_000, fileModifiedMs = 1_000))
    }

    @Test fun `metadata json is compact and parses back`() {
        val m = ThumbMeta(ThumbKind.IMAGE, 3481234, 4032, 3024, taken = "2026-07-14T18:02:11+02:00")
        assertEquals("""{"v":1,"kind":"image","size":3481234,"w":4032,"h":3024,"taken":"2026-07-14T18:02:11+02:00"}""", m.toJson())
        assertEquals(m, ThumbMeta.parse(m.toJson()))
        val v = ThumbMeta(ThumbKind.VIDEO, 5368709120, 3840, 2160, durationMs = 61_250)
        assertEquals(v, ThumbMeta.parse(v.toJson()))
        val future = ThumbMeta.parse("""{"v":2,"kind":"hologram","size":5,"extra":[1,2]}""")!!
        assertEquals(2, future.version)
        assertEquals(ThumbKind.OTHER, future.kind)
        assertNull(ThumbMeta.parse("""{"kind":"image"}"""))
        assertNull(ThumbMeta.parse("not json"))
        assertNull(ThumbMeta.parse("""{"v":1,"kind":"image","size":1,"taken":"yesterday"}""")!!.taken)
        assertFailsWith<IllegalArgumentException> { ThumbMeta(ThumbKind.IMAGE, 1, taken = "2026-07-14 18:02") }
    }

    private fun jpeg(w: Int = 400, h: Int = 300): ByteArray {
        val img = BufferedImage(w, h, BufferedImage.TYPE_INT_RGB)
        for (y in 0 until h) for (x in 0 until w) img.setRGB(x, y, (x * 255 / w shl 16) or (y * 255 / h shl 8) or 0x40)
        return ByteArrayOutputStream().also { ImageIO.write(img, "jpg", it) }.toByteArray()
    }

    @Test fun `metadata segment goes after JFIF, survives decoding and replaces an old one`() {
        val plain = jpeg()
        assertEquals(0xE0, plain[3].toInt() and 0xFF, "ImageIO writes JFIF APP0 first")
        assertNull(ThumbJpeg.readMeta(plain))
        val meta = ThumbMeta(ThumbKind.IMAGE, 2048000, 4032, 3024, taken = "2026-12-27T08:15:00Z")
        val tagged = ThumbJpeg.withMeta(plain, meta)
        assertEquals(meta, ThumbJpeg.readMeta(tagged))
        val app0Len = ((plain[4].toInt() and 0xFF) shl 8) or (plain[5].toInt() and 0xFF)
        val comAt = 4 + app0Len
        assertEquals(0xFF, tagged[comAt].toInt() and 0xFF)
        assertEquals(0xFE, tagged[comAt + 1].toInt() and 0xFF)
        val decoded = ImageIO.read(ByteArrayInputStream(tagged))
        assertEquals(400, decoded.width)
        assertEquals(300, decoded.height)
        val again = ThumbJpeg.withMeta(tagged, meta.copy(size = 1))
        assertEquals(1, ThumbJpeg.readMeta(again)!!.size)
        assertEquals(tagged.size, again.size + (meta.toJson().length - meta.copy(size = 1).toJson().length))
    }

    @Test fun `metadata segment without APP0 goes right after SOI`() {
        val plain = jpeg()
        val app0Len = ((plain[4].toInt() and 0xFF) shl 8) or (plain[5].toInt() and 0xFF)
        val noApp0 = plain.copyOfRange(0, 2) + plain.copyOfRange(4 + app0Len, plain.size)
        val tagged = ThumbJpeg.withMeta(noApp0, ThumbMeta(ThumbKind.PDF, 99, pages = 12))
        assertEquals(0xFE, tagged[3].toInt() and 0xFF)
        assertEquals(12, ThumbJpeg.readMeta(tagged)!!.pages)
        assertNotNull(ImageIO.read(ByteArrayInputStream(tagged)))
    }

    @Test fun `not a jpeg`() {
        assertNull(ThumbJpeg.readMeta(byteArrayOf(1, 2, 3, 4, 5)))
        assertFailsWith<IllegalArgumentException> { ThumbJpeg.withMeta("GIF89a....".toByteArray(), ThumbMeta(ThumbKind.IMAGE, 1)) }
    }
}
