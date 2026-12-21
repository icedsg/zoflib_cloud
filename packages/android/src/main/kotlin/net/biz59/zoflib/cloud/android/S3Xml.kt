package net.biz59.zoflib.cloud.android

import java.io.ByteArrayInputStream
import javax.xml.parsers.DocumentBuilderFactory
import org.w3c.dom.Element
import org.w3c.dom.Node
import org.xml.sax.ErrorHandler
import org.xml.sax.SAXParseException

/** Small DOM helpers for S3 responses. The JDK and Android parsers both provide javax.xml.parsers. */
internal object S3Xml {
    class ObjectRow(val key: String, val size: Long?, val lastModified: String?, val etag: String?)
    class ListResult(val objects: List<ObjectRow>, val prefixes: List<String>, val nextToken: String?)

    fun parse(body: ByteArray): Element? {
        if (body.isEmpty()) return null
        val factory = DocumentBuilderFactory.newInstance()
        factory.isNamespaceAware = false
        factory.isExpandEntityReferences = false
        for (feature in listOf(
            "http://apache.org/xml/features/disallow-doctype-decl" to true,
            "http://xml.org/sax/features/external-general-entities" to false,
            "http://xml.org/sax/features/external-parameter-entities" to false,
        )) {
            try { factory.setFeature(feature.first, feature.second) } catch (_: Exception) { }
        }
        val builder = factory.newDocumentBuilder()
        builder.setErrorHandler(object : ErrorHandler {
            override fun warning(exception: SAXParseException) = Unit
            override fun error(exception: SAXParseException) = throw exception
            override fun fatalError(exception: SAXParseException) = throw exception
        })
        return builder.parse(ByteArrayInputStream(body)).documentElement
    }

    fun name(node: Node): String = (node.localName ?: node.nodeName).substringAfter(':')

    fun children(parent: Element, tag: String): List<Element> {
        val out = mutableListOf<Element>()
        val nodes = parent.childNodes
        for (i in 0 until nodes.length) {
            val node = nodes.item(i)
            if (node is Element && name(node) == tag) out += node
        }
        return out
    }

    fun text(parent: Element, tag: String): String? = children(parent, tag).firstOrNull()?.textContent

    fun listObjects(body: ByteArray): ListResult {
        val root = parse(body) ?: return ListResult(emptyList(), emptyList(), null)
        val objects = children(root, "Contents").mapNotNull { row ->
            val key = text(row, "Key") ?: return@mapNotNull null
            ObjectRow(key, text(row, "Size")?.trim()?.toLongOrNull(), text(row, "LastModified")?.trim(), text(row, "ETag"))
        }
        val prefixes = children(root, "CommonPrefixes").mapNotNull { text(it, "Prefix") }
        val truncated = text(root, "IsTruncated")?.trim() == "true"
        val token = text(root, "NextContinuationToken")?.takeIf { truncated && it.isNotEmpty() }
        return ListResult(objects, prefixes, token)
    }

    fun bucketNames(body: ByteArray): List<String> {
        val root = parse(body) ?: return emptyList()
        val buckets = children(root, "Buckets").flatMap { children(it, "Bucket") }
        return buckets.mapNotNull { text(it, "Name") }
    }

    fun escape(value: String): String = buildString(value.length + 16) {
        for (ch in value) when (ch) {
            '&' -> append("&amp;")
            '<' -> append("&lt;")
            '>' -> append("&gt;")
            '"' -> append("&quot;")
            '\'' -> append("&apos;")
            else -> append(ch)
        }
    }
}
