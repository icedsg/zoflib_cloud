package net.biz59.zoflib.cloud.android

import java.io.File
import org.json.JSONObject
import kotlin.test.*

class ModelsTest {
    private val repo = File(System.getProperty("zoflib.repo") ?: "../..")
    private fun spec(name: String) = File(repo, "spec/$name").readText(Charsets.UTF_8)

    @Test fun `plain HTTP needs explicit development opt in`() {
        assertFailsWith<IllegalArgumentException> {
            ConnectionConfig("minio", "http://127.0.0.1:9000", "us-east-1", credentialRef = "test")
        }
        ConnectionConfig("minio", "http://127.0.0.1:9000", "us-east-1", credentialRef = "test", allowInsecureHttp = true)
    }

    @Test fun `credentials never print`() {
        val text = ResolvedCredential("visible-access-id", "visible-secret-value", "visible-token").toString()
        assertFalse("visible" in text)
    }

    @Test fun `contract version and error codes match the spec`() {
        assertEquals(JSONObject(spec("contract.json")).getString("contract_version"), CONTRACT_VERSION)
        val errors = JSONObject(spec("errors.json")).getJSONArray("errors")
        val codes = (0 until errors.length()).map { errors.getJSONObject(it).getString("code") }.toSet()
        assertEquals(codes, ErrorCode.entries.map { it.wire }.toSet())
    }

    @Test fun `capabilities are contract capabilities`() {
        val known = JSONObject(spec("contract.json")).getJSONArray("capabilities").toList().toSet()
        assertTrue(known.containsAll(S3_CAPABILITIES))
    }

    @Test fun `provider presets load the shared catalog`() {
        val all = ProviderPresets.load(spec("providers.json"))
        assertEquals(30, all.size)
        assertEquals("https://s3.<region>.wasabisys.com", all.getValue("wasabi").endpointTemplate)
        assertNull(all.getValue("minio").endpointTemplate)
        val s3 = ProviderPresets.s3(spec("providers.json"))
        assertTrue(s3.isNotEmpty())
        assertTrue(s3.all { it.protocol == "s3" && it.classification == "compatible_by_protocol" })
        assertTrue(s3.any { it.id == "aws-s3" } && s3.any { it.id == "cloudflare-r2" } && s3.any { it.id == "backblaze-b2" })
        assertTrue(s3.none { it.id == "google-drive" })
    }

    @Test fun `UTF8 comparator follows byte order`() {
        val values = listOf("\uD800\uDC00", "\uE000")
        assertEquals(listOf("\uE000", "\uD800\uDC00"), values.sortedWith(utf8Comparator))
    }

    @Test fun `multipart session parts`() {
        val session = MultipartSession("k", "u", 10, 25, listOf(UploadedPart(1, "a"), UploadedPart(3, "c")))
        assertEquals(3, session.partCount)
        assertEquals(listOf(10L, 10L, 5L), (1..3).map(session::partLength))
        assertEquals(15L, session.uploadedBytes)
        assertEquals(1, MultipartSession("k", "u", 10, 0).partCount)
        assertEquals(2, MultipartSession("k", "u", 10, 20).partCount)
        assertFalse(session.toString().contains("u,"))
    }
}
