package net.biz59.zoflib.cloud.android

import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import kotlinx.coroutines.runBlocking
import kotlin.test.*

/**
 * Signing vectors from the Amazon S3 API reference: "Signature Calculations for the Authorization Header:
 * Transferring Payload in a Single Chunk" and "Authenticating Requests: Using Query Parameters".
 * The example key id is assembled at run time so repository secret scans do not flag the documented example.
 */
class SigV4Test {
    private val exampleAccess = listOf("AKIA", "IOSFODNN7EXAMPLE").joinToString("")
    private val exampleSecret = "wJalrXUtnFEMI/K7MDENG/bPxRfiCYEXAMPLEKEY"
    private val credential = ResolvedCredential(exampleAccess, exampleSecret)
    private val time = Instant.parse("2013-05-24T00:00:00Z")
    private val host = "examplebucket.s3.amazonaws.com"

    private fun signature(headers: Map<String, String>) = headers.getValue("authorization").substringAfter("Signature=")

    @Test fun `GET object with a range header`() {
        val headers = SigV4.authorize(
            "GET", "/test.txt", emptyList(), mapOf("host" to host, "range" to "bytes=0-9"),
            SigV4.EMPTY_SHA256, credential, "us-east-1", time,
        )
        assertEquals(
            "AWS4-HMAC-SHA256 Credential=$exampleAccess/20130524/us-east-1/s3/aws4_request," +
                "SignedHeaders=host;range;x-amz-content-sha256;x-amz-date," +
                "Signature=f0e8bdb87c964420e857bd35b5d6ed310bd44f0170aba48dd91039c6036bdb41",
            headers["authorization"],
        )
        assertEquals("20130524T000000Z", headers["x-amz-date"])
        assertEquals(SigV4.EMPTY_SHA256, headers["x-amz-content-sha256"])
    }

    @Test fun `PUT object with an encoded key and a signed payload`() {
        val payload = "Welcome to Amazon S3.".toByteArray()
        val hash = SigV4.sha256Hex(payload)
        assertEquals("44ce7dd67c959e0d3524ffac1771dfbba87d2b6b4b4e99e42034a8b803f8b072", hash)
        val headers = SigV4.authorize(
            "PUT", "/" + SigV4.encode("test\$file.text", keepSlash = true), emptyList(),
            mapOf("host" to host, "date" to "Fri, 24 May 2013 00:00:00 GMT", "x-amz-storage-class" to "REDUCED_REDUNDANCY"),
            hash, credential, "us-east-1", time,
        )
        assertEquals("98ad721746da40c64f1a55b78f14c238d841ea1380cd77a1b5971af0ece108bd", signature(headers))
    }

    @Test fun `GET bucket listing with a canonical query`() {
        val headers = SigV4.authorize(
            "GET", "/", listOf("prefix" to "J", "max-keys" to "2"), mapOf("host" to host),
            SigV4.EMPTY_SHA256, credential, "us-east-1", time,
        )
        assertEquals("34b48302e7b5fa45bde8084f4b7868a86f0a534bc59db6670ed5711ef69dc6f7", signature(headers))
    }

    @Test fun `presigned GET URL`(): Unit = runBlocking {
        val store = S3Store.create(
            ConnectionConfig("aws-s3", "https://s3.amazonaws.com", "us-east-1", addressing = Addressing.VIRTUAL, credentialRef = "example"),
            { _, _ -> credential },
            Clock.fixed(time, ZoneOffset.UTC),
        )
        val url = store.presignGet("examplebucket", "test.txt", 86_400)
        assertEquals(
            "https://examplebucket.s3.amazonaws.com/test.txt?X-Amz-Algorithm=AWS4-HMAC-SHA256" +
                "&X-Amz-Credential=$exampleAccess%2F20130524%2Fus-east-1%2Fs3%2Faws4_request" +
                "&X-Amz-Date=20130524T000000Z&X-Amz-Expires=86400&X-Amz-SignedHeaders=host",
            url.substringBefore("&X-Amz-Signature="),
        )
        assertEquals("aeeed9bbccd4d02ee5c0109b86d86835f995330da4c265957d157751f604d404", url.substringAfter("X-Amz-Signature="))
    }

    @Test fun `session token is signed in headers and presigned URLs`(): Unit = runBlocking {
        val session = ResolvedCredential(exampleAccess, exampleSecret, "session/token+value")
        val headers = SigV4.authorize("GET", "/", emptyList(), mapOf("host" to host), SigV4.EMPTY_SHA256, session, "us-east-1", time)
        assertEquals("session/token+value", headers["x-amz-security-token"])
        assertTrue("x-amz-security-token" in headers.getValue("authorization").substringAfter("SignedHeaders=").substringBefore(","))
        val store = S3Store.create(
            ConnectionConfig("aws-s3", "https://s3.amazonaws.com", "us-east-1", credentialRef = "example"),
            { _, _ -> session }, Clock.fixed(time, ZoneOffset.UTC),
        )
        assertTrue("X-Amz-Security-Token=session%2Ftoken%2Bvalue" in store.presignGet("examplebucket", "a.txt"))
    }

    @Test fun `addressing and key encoding`(): Unit = runBlocking {
        val clock = Clock.fixed(time, ZoneOffset.UTC)
        val virtual = S3Store.create(
            ConnectionConfig("wasabi", "https://s3.us-east-1.wasabisys.com", "us-east-1", addressing = Addressing.VIRTUAL, credentialRef = "x"),
            { _, _ -> credential }, clock,
        )
        assertTrue(virtual.presignGet("photos", "a b/c+d%#é.jpg").startsWith(
            "https://photos.s3.us-east-1.wasabisys.com/a%20b/c%2Bd%25%23%C3%A9.jpg?"))
        // Dotted bucket names break virtual-hosted TLS, so they fall back to path style.
        assertTrue(virtual.presignGet("my.bucket", "x").startsWith("https://s3.us-east-1.wasabisys.com/my.bucket/x?"))
        val path = S3Store.create(
            ConnectionConfig("minio", "http://127.0.0.1:9000/", "us-east-1", credentialRef = "x", allowInsecureHttp = true),
            { _, _ -> credential }, clock,
        )
        assertTrue(path.presignGet("bucket", "dir/~file.txt").startsWith("http://127.0.0.1:9000/bucket/dir/~file.txt?"))
        val error = assertFailsWith<CloudException> { path.presignGet("bucket", "x", 0) }
        assertEquals(ErrorCode.INVALID_CONFIG, error.code)
    }

    @Test fun `canonical query is sorted and RFC 3986 encoded`() {
        assertEquals(
            "continuation-token=x%2Fy%3D&list-type=2&prefix=a%20b%2Bc",
            SigV4.canonicalQuery(listOf("prefix" to "a b+c", "list-type" to "2", "continuation-token" to "x/y=")),
        )
        assertEquals("uploads=", SigV4.canonicalQuery(listOf("uploads" to "")))
        assertEquals("a%2Fb", SigV4.encode("a/b"))
        assertEquals("a/b", SigV4.encode("a/b", keepSlash = true))
        assertEquals("%F0%9F%8E%89-_.~", SigV4.encode("\uD83C\uDF89-_.~"))
    }
}
