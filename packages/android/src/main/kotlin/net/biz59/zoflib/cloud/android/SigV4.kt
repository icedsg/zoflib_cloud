package net.biz59.zoflib.cloud.android

import java.security.MessageDigest
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.TreeMap
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/** AWS Signature Version 4 for S3: header authorization and query-string presigning. */
internal object SigV4 {
    const val ALGORITHM = "AWS4-HMAC-SHA256"
    const val UNSIGNED_PAYLOAD = "UNSIGNED-PAYLOAD"
    const val EMPTY_SHA256 = "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"
    private const val SERVICE = "s3"
    private val amzDate = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC)
    private val hexDigits = "0123456789ABCDEF".toCharArray()

    /** RFC 3986 percent-encoding of UTF-8 bytes; only unreserved characters stay, plus '/' when [keepSlash]. */
    fun encode(value: String, keepSlash: Boolean = false): String {
        val bytes = value.toByteArray(Charsets.UTF_8)
        val out = StringBuilder(bytes.size + 16)
        for (b in bytes) {
            val c = b.toInt() and 0xff
            val ch = c.toChar()
            if (ch in 'A'..'Z' || ch in 'a'..'z' || ch in '0'..'9' || ch == '-' || ch == '_' || ch == '.' || ch == '~' ||
                (keepSlash && ch == '/')
            ) {
                out.append(ch)
            } else {
                out.append('%').append(hexDigits[c shr 4]).append(hexDigits[c and 0x0f])
            }
        }
        return out.toString()
    }

    /** Query parameters (raw, not encoded) to the sorted, encoded canonical form; also used as the wire query. */
    fun canonicalQuery(query: List<Pair<String, String>>): String = query
        .map { encode(it.first) to encode(it.second) }
        .sortedWith(compareBy<Pair<String, String>>({ it.first }, { it.second }))
        .joinToString("&") { "${it.first}=${it.second}" }

    /**
     * Returns every header to send (names lowercase), including `host` (which the HTTP client sets itself),
     * `x-amz-date`, `x-amz-content-sha256`, `x-amz-security-token` when there is a session token, and `authorization`.
     * [headers] must contain `host`; all of them are signed.
     */
    fun authorize(
        method: String,
        canonicalUri: String,
        query: List<Pair<String, String>>,
        headers: Map<String, String>,
        payloadHash: String,
        credential: ResolvedCredential,
        region: String,
        now: Instant,
    ): Map<String, String> {
        val date = amzDate.format(now)
        val day = date.substring(0, 8)
        val all = TreeMap<String, String>()
        headers.forEach { (name, value) -> all[name.lowercase()] = value }
        require("host" in all) { "host header missing" }
        all["x-amz-date"] = date
        all["x-amz-content-sha256"] = payloadHash
        credential.sessionToken?.let { all["x-amz-security-token"] = it }
        val signedHeaders = all.keys.joinToString(";")
        val canonicalHeaders = all.entries.joinToString("") { "${it.key}:${trimValue(it.value)}\n" }
        val canonicalRequest = listOf(method, canonicalUri, canonicalQuery(query), canonicalHeaders, signedHeaders, payloadHash)
            .joinToString("\n")
        val scope = "$day/$region/$SERVICE/aws4_request"
        val signature = signature(credential.secretKey, day, region, stringToSign(date, scope, canonicalRequest))
        all["authorization"] = "$ALGORITHM Credential=${credential.accessKey}/$scope,SignedHeaders=$signedHeaders,Signature=$signature"
        return all
    }

    /** Query string (without '?') for a presigned request that signs only the host header. */
    fun presignQuery(
        method: String,
        canonicalUri: String,
        host: String,
        credential: ResolvedCredential,
        region: String,
        now: Instant,
        expiresSeconds: Int,
    ): String {
        require(expiresSeconds in 1..604_800) { "expiresSeconds must be between 1 and 604800" }
        val date = amzDate.format(now)
        val day = date.substring(0, 8)
        val scope = "$day/$region/$SERVICE/aws4_request"
        val params = mutableListOf(
            "X-Amz-Algorithm" to ALGORITHM,
            "X-Amz-Credential" to "${credential.accessKey}/$scope",
            "X-Amz-Date" to date,
            "X-Amz-Expires" to expiresSeconds.toString(),
            "X-Amz-SignedHeaders" to "host",
        )
        credential.sessionToken?.let { params += "X-Amz-Security-Token" to it }
        val query = canonicalQuery(params)
        val canonicalRequest = listOf(method, canonicalUri, query, "host:${trimValue(host)}\n", "host", UNSIGNED_PAYLOAD)
            .joinToString("\n")
        val signature = signature(credential.secretKey, day, region, stringToSign(date, scope, canonicalRequest))
        return "$query&X-Amz-Signature=$signature"
    }

    fun sha256Hex(data: ByteArray): String = hex(MessageDigest.getInstance("SHA-256").digest(data))

    fun hex(bytes: ByteArray): String {
        val out = StringBuilder(bytes.size * 2)
        for (b in bytes) {
            val c = b.toInt() and 0xff
            out.append(hexDigits[c shr 4].lowercaseChar()).append(hexDigits[c and 0x0f].lowercaseChar())
        }
        return out.toString()
    }

    private fun stringToSign(date: String, scope: String, canonicalRequest: String) =
        "$ALGORITHM\n$date\n$scope\n${sha256Hex(canonicalRequest.toByteArray(Charsets.UTF_8))}"

    private fun signature(secret: String, day: String, region: String, stringToSign: String): String {
        var key = hmac(("AWS4$secret").toByteArray(Charsets.UTF_8), day)
        key = hmac(key, region)
        key = hmac(key, SERVICE)
        key = hmac(key, "aws4_request")
        return hex(hmac(key, stringToSign))
    }

    private fun hmac(key: ByteArray, data: String): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        return mac.doFinal(data.toByteArray(Charsets.UTF_8))
    }

    private fun trimValue(value: String): String = value.trim().replace(Regex(" {2,}"), " ")
}
