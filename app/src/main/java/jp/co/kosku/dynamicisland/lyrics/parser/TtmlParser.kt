package jp.co.kosku.dynamicisland.lyrics.parser

import jp.co.kosku.dynamicisland.lyrics.model.Lyrics
import jp.co.kosku.dynamicisland.lyrics.model.ParseResult
import jp.co.kosku.dynamicisland.lyrics.model.SyncedLine
import jp.co.kosku.dynamicisland.lyrics.model.WordSegment
import org.w3c.dom.Element
import org.w3c.dom.Node
import java.io.ByteArrayInputStream
import java.util.Locale
import javax.xml.parsers.DocumentBuilderFactory

/**
 * TTML parser using the standard JDK DOM parser (never android.util.Xml, so it
 * stays unit-testable). XXE is disabled; nesting depth is bounded.
 *
 * Supports `<p begin end dur>`, `<span begin end dur>` word timing,
 * `ttm:role="x-bg"` background vocals and skips translation/transliteration
 * roles from Apple Music / BetterLyrics style TTML.
 */
object TtmlParser {

    private val skippedRoles = setOf("x-translation", "x-transliteration")
    private val backgroundRole = setOf("x-bg")
    private val whitespace = Regex("[\\s\\u00A0\\u3000]+")

    fun parse(xml: String): ParseResult {
        if (xml.isBlank()) return ParseResult.Error("EmptyInput")
        if (xml.length > ParserLimits.MAX_DECOMPRESSED_BYTES) return ParseResult.Error("InputTooLarge")
        val document = try {
            val factory = DocumentBuilderFactory.newInstance().apply {
                isNamespaceAware = false
                isExpandEntityReferences = false
                isXIncludeAware = false
                setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
                setFeature("http://xml.org/sax/features/external-general-entities", false)
                setFeature("http://xml.org/sax/features/external-parameter-entities", false)
                setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false)
            }
            factory.newDocumentBuilder()
                .parse(ByteArrayInputStream(xml.toByteArray(Charsets.UTF_8)))
        } catch (e: Exception) {
            return ParseResult.Error("MalformedXml:${e.message ?: e.javaClass.simpleName}")
        }

        val root = document.documentElement ?: return ParseResult.Error("MalformedXml:NoRoot")

        val depthProbe = maxDepth(root, 0)
        if (depthProbe > ParserLimits.MAX_XML_DEPTH) return ParseResult.Error("XmlTooDeep")

        val paragraphs = mutableListOf<Element>()
        collectElements(root, "p", paragraphs)
        if (paragraphs.isEmpty()) return ParseResult.Error("NoLyrics")
        if (paragraphs.size > ParserLimits.MAX_LINES) return ParseResult.Error("TooManyLines")

        val lines = mutableListOf<SyncedLine>()
        for (p in paragraphs) {
            // Translation and transliteration paragraphs are metadata, not the
            // lyrics to follow while the song plays.
            if (hasRoleInAncestors(p, skippedRoles)) continue
            val start = ParserSupport.parseClock(p.getAttribute("begin")) ?: continue
            val isBackground = hasRoleInAncestors(p, backgroundRole)
            val lineText = normalizedTextOf(p, includeBackground = isBackground)
            val words = mutableListOf<WordSegment>()
            collectWords(p, words, includeBackground = isBackground)
            val explicitEnd = explicitEnd(p, start)
            val wordEnd = words.maxOfOrNull { it.endMs }
            val end = (explicitEnd ?: wordEnd ?: (start + 4_000L))
                .coerceIn(start, ParserLimits.MAX_TIME_MS)
            lines += SyncedLine(
                startMs = start,
                endMs = end,
                text = lineText,
                words = words,
                isBackground = isBackground
            )
        }

        if (lines.isEmpty()) return ParseResult.Error("NoLyrics")
        lines.sortBy { it.startMs }
        return ParseResult.Success(
            Lyrics(
                syncedLines = lines,
                trackDurationMs = bodyDuration(root)
            )
        )
    }

    private fun bodyDuration(root: Element): Long {
        var body: Element? = null
        if (tagMatches(root, "body")) {
            body = root
        } else {
            val found = mutableListOf<Element>()
            collectElements(root, "body", found)
            body = found.firstOrNull()
        }
        val element = body ?: return 0L
        val begin = ParserSupport.parseClock(element.getAttribute("begin")) ?: 0L
        ParserSupport.parseClock(element.getAttribute("dur"))?.let {
            return (begin + it).coerceAtMost(ParserLimits.MAX_TIME_MS)
        }
        return ParserSupport.parseClock(element.getAttribute("end")) ?: 0L
    }

    private fun normalize(text: String): String =
        text.replace(whitespace, " ").trim()

    private fun normalizedTextOf(element: Element, includeBackground: Boolean): String {
        val builder = StringBuilder()
        appendText(element, builder, includeBackground)
        return normalize(builder.toString())
    }

    private fun appendText(node: Node, out: StringBuilder, includeBackground: Boolean) {
        val children = node.childNodes
        for (i in 0 until children.length) {
            val child = children.item(i)
            when (child.nodeType) {
                Node.TEXT_NODE, Node.CDATA_SECTION_NODE -> out.append(child.nodeValue)
                Node.ELEMENT_NODE -> {
                    val element = child as Element
                    if (tagMatches(element, "br")) {
                        out.append(' ')
                    } else if (isExcluded(element, includeBackground)) {
                        // Keep words on either side from being glued together.
                        out.append(' ')
                    } else {
                        appendText(element, out, includeBackground)
                    }
                }
            }
        }
    }

    private fun collectWords(node: Node, words: MutableList<WordSegment>, includeBackground: Boolean) {
        val children = node.childNodes
        for (i in 0 until children.length) {
            val child = children.item(i)
            if (child.nodeType != Node.ELEMENT_NODE) continue
            val element = child as Element
            if (isExcluded(element, includeBackground)) continue
            if (isTimedSpan(element)) {
                // A timed span that contains other timed spans is a container;
                // its children carry the finer word timing.
                if (!hasTimedSpanDescendant(element, includeBackground)) {
                    val start = ParserSupport.parseClock(element.getAttribute("begin"))
                    if (start != null) {
                        val end = wordEnd(element, start)
                        val text = normalizedTextOf(element, includeBackground)
                        if (text.isNotEmpty()) {
                            words += WordSegment(startMs = start, endMs = end, text = text)
                        }
                    }
                }
            }
            collectWords(element, words, includeBackground)
        }
    }

    private fun hasTimedSpanDescendant(element: Element, includeBackground: Boolean): Boolean {
        val children = element.childNodes
        for (i in 0 until children.length) {
            val child = children.item(i)
            if (child.nodeType != Node.ELEMENT_NODE) continue
            val descendant = child as Element
            if (isExcluded(descendant, includeBackground)) continue
            if (isTimedSpan(descendant)) return true
            if (hasTimedSpanDescendant(descendant, includeBackground)) return true
        }
        return false
    }

    private fun isTimedSpan(element: Element): Boolean =
        tagMatches(element, "span") && element.getAttribute("begin").isNotBlank()

    private fun explicitEnd(element: Element, start: Long): Long? {
        ParserSupport.parseClock(element.getAttribute("end"))?.let { return it }
        val duration = ParserSupport.parseClock(element.getAttribute("dur")) ?: return null
        return (start + duration).coerceAtMost(ParserLimits.MAX_TIME_MS)
    }

    private fun wordEnd(element: Element, start: Long): Long {
        explicitEnd(element, start)?.let { return it.coerceIn(start, ParserLimits.MAX_TIME_MS) }
        return (start + 500L).coerceAtMost(ParserLimits.MAX_TIME_MS)
    }

    private fun isExcluded(element: Element, includeBackground: Boolean): Boolean {
        val role = roleOf(element) ?: return false
        if (role in skippedRoles) return true
        return !includeBackground && role == "x-bg"
    }

    private fun roleOf(element: Element): String? {
        val attributes = element.attributes
        for (i in 0 until attributes.length) {
            val attribute = attributes.item(i)
            val name = attribute.nodeName ?: continue
            if (name == "role" || name.endsWith(":role")) {
                val value = attribute.nodeValue?.trim()
                if (!value.isNullOrEmpty()) return value.lowercase(Locale.ROOT)
            }
        }
        return null
    }

    private fun hasRoleInAncestors(element: Element, roles: Set<String>): Boolean {
        var current: Node? = element
        while (current != null) {
            val currentElement = current as? Element ?: break
            if (roleOf(currentElement) in roles) return true
            current = currentElement.parentNode
        }
        return false
    }

    private fun tagMatches(element: Element, tag: String): Boolean {
        val name = element.tagName
        return name.equals(tag, ignoreCase = true) ||
            name.substringAfterLast(':').equals(tag, ignoreCase = true)
    }

    private fun maxDepth(node: Node, depth: Int): Int {
        var max = depth
        val children = node.childNodes
        for (i in 0 until children.length) {
            val child = children.item(i)
            if (child.nodeType == Node.ELEMENT_NODE) {
                max = maxOf(max, maxDepth(child, depth + 1))
                if (max > ParserLimits.MAX_XML_DEPTH + 1) return max
            }
        }
        return max
    }

    private fun collectElements(node: Node, tag: String, out: MutableList<Element>) {
        val children = node.childNodes
        for (i in 0 until children.length) {
            val child = children.item(i)
            if (child.nodeType != Node.ELEMENT_NODE) continue
            val element = child as Element
            if (tagMatches(element, tag)) out += element
            collectElements(child, tag, out)
        }
    }
}
