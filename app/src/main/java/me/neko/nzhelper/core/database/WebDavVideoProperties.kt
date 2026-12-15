package me.neko.nzhelper.core.database

import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.w3c.dom.DOMException
import org.w3c.dom.Element
import org.xml.sax.InputSource
import org.xml.sax.SAXException
import org.xml.sax.helpers.DefaultHandler
import java.io.IOException
import java.io.StringReader
import javax.xml.parsers.DocumentBuilderFactory
import javax.xml.parsers.ParserConfigurationException

/** Only a missing resource or reliable file properties can bypass a verification GET. */
internal sealed interface WebDavVideoProperties {
    data object Missing : WebDavVideoProperties
    data object Unknown : WebDavVideoProperties
    data class File(val length: Long, val etag: String?) : WebDavVideoProperties

    companion object {
        private const val MAX_RESPONSE_BYTES = 64 * 1024L
        private val query = """
            <propfind xmlns="DAV:"><prop>
                <getcontentlength/><getetag/><resourcetype/>
            </prop></propfind>
        """.trimIndent().toRequestBody("application/xml; charset=utf-8".toMediaType())

        fun fetch(client: OkHttpClient, request: Request): WebDavVideoProperties {
            val probe = request.newBuilder()
                .method("PROPFIND", query)
                .header("Depth", "0")
                .build()
            return try {
                client.newCall(probe).execute().use { response ->
                    if (response.request.url != request.url) return Unknown
                    if (response.code == 404) return Missing
                    if (response.code != 207) return Unknown
                    val source = response.body.source()
                    if (source.request(MAX_RESPONSE_BYTES + 1)) return Unknown
                    parse(source.readUtf8(), request.url)
                }
            } catch (_: IOException) {
                Unknown
            }
        }

        private fun parse(xml: String, url: HttpUrl): WebDavVideoProperties {
            val root = parseDavMultistatus(xml) ?: return Unknown
            val target = root.children("response").singleOrNull { response ->
                val href = response.children("href").singleOrNull()?.textContent?.trim()
                !href.isNullOrEmpty() && url.resolve(href) == url
            } ?: return Unknown

            // A 404 on an individual property (often getetag) does not mean the file is missing.
            if (target.children("status").isNotEmpty()) {
                return if (target.statusCode() == 404) Missing else Unknown
            }
            val props = target.children("propstat").filter { it.statusCode() == 200 }
                .mapNotNull { it.children("prop").singleOrNull() }
            val type = props.flatMap { it.children("resourcetype") }.singleOrNull() ?: return Unknown
            if (type.getElementsByTagName("*").length != 0 || type.textContent.isNotBlank()) return Unknown
            val length = props.flatMap { it.children("getcontentlength") }.singleOrNull()
                ?.textContent?.trim()?.toLongOrNull()?.takeIf { it > 0 } ?: return Unknown
            val tag = props.flatMap { it.children("getetag") }.singleOrNull()?.textContent?.trim()
            return File(length, tag)
        }
    }
}

private const val DAV = "DAV:"

/** Caller bounds the response size. Parse the same character stream we inspected. */
internal fun parseDavMultistatus(xml: String): Element? {
    if ("<!DOCTYPE" in xml) return null
    return try {
        val builder = DocumentBuilderFactory.newInstance().apply {
            isNamespaceAware = true
            isExpandEntityReferences = false
        }.newDocumentBuilder()
        builder.setErrorHandler(DefaultHandler())
        builder.setEntityResolver { _, _ -> throw SAXException("External entity") }
        val source = InputSource(StringReader(xml.removePrefix("\uFEFF")))
        builder.parse(source).documentElement?.takeIf {
            it.namespaceURI == DAV && it.localName == "multistatus"
        }
    } catch (_: SAXException) {
        null
    } catch (_: DOMException) {
        null
    } catch (_: ParserConfigurationException) {
        null
    } catch (_: IOException) {
        null
    }
}

internal fun Element.children(name: String): List<Element> = buildList {
    var node = firstChild
    while (node != null) {
        if (node is Element && node.namespaceURI == DAV && node.localName == name) add(node)
        node = node.nextSibling
    }
}

private val statusLine = Regex("""HTTP/\d+(?:\.\d+)?\s+(\d{3})(?:\s+.*)?""")

internal fun Element.statusCode(): Int? {
    val value = children("status").singleOrNull()?.textContent?.trim() ?: return null
    return statusLine.matchEntire(value)?.groupValues?.get(1)?.toIntOrNull()
}
