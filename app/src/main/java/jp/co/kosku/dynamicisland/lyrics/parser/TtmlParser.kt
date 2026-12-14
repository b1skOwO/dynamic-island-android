package jp.co.kosku.dynamicisland.lyrics.parser

import jp.co.kosku.dynamicisland.lyrics.model.Lyrics
import jp.co.kosku.dynamicisland.lyrics.model.ParseResult
import jp.co.kosku.dynamicisland.lyrics.model.SyncedLine
import jp.co.kosku.dynamicisland.lyrics.model.WordSegment
import org.w3c.dom.Element
import org.w3c.dom.Node
import javax.xml.parsers.DocumentBuilderFactory
import java.io.ByteArrayInputStream

/**
 * TTML parser using the standard JDK DOM parser (never android.util.Xml, so it
 * stays unit-testable). XXE is disabled; nesting depth is bounded.
 *
 * Supports `<p begin end>` lines, `<span begin end>` word timing and
 * `ttm:role="x-bg"` background vocals.
 */
object TtmlParser {

    fun parse(xml: String): ParseResult {
        if (xml.isBlank()) return ParseResult.Error("EmptyInput")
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
            val start = ParserSupport.parseClock(p.getAttribute("begin"))
                ?: continue
            if (start > ParserLimits.MAX_TIME_MS) return ParseResult.Error("TimestampTooLarge")
            val explicitEnd = ParserSupport.parseClock(p.getAttribute("end"))
            val isBackground = isBackgroundElement(p)

            val wordSpans = mutableListOf<Element>()
            collectElements(p, "span", wordSpans)
            val words = mutableListOf<WordSegment>()
            for (span in wordSpans) {
                val wStart = ParserSupport.parseClock(span.getAttribute("begin")) ?: continue
                if (wStart > ParserLimits.MAX_TIME_MS) return ParseResult.Error("TimestampTooLarge")
                val wEnd = ParserSupport.parseClock(span.getAttribute("end")) ?: (wStart + 500L)
                val text = span.textContent?.trim().orEmpty()
                if (text.isEmpty()) continue
                words += WordSegment(
                    startMs = wStart,
                    endMs = wEnd.coerceAtMost(ParserLimits.MAX_TIME_MS),
                    text = text
                )
            }
            val lineText = p.textContent?.replace(Regex("\\s+"), " ")?.trim().orEmpty()
            val end = explicitEnd ?: words.maxOfOrNull { it.endMs } ?: (start + 4000L)
            lines += SyncedLine(
                startMs = start,
                endMs = end.coerceIn(start, ParserLimits.MAX_TIME_MS),
                text = lineText,
                words = words,
                isBackground = isBackground
            )
        }

        if (lines.isEmpty()) return ParseResult.Error("NoLyrics")
        lines.sortBy { it.startMs }
        return ParseResult.Success(Lyrics(syncedLines = lines))
    }

    private fun isBackgroundElement(element: Element): Boolean {
        var current: Node? = element
        while (current != null && current is Element) {
            if (current.getAttribute("ttm:role").equals("x-bg", ignoreCase = true)) return true
            current = current.parentNode
        }
        return false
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
            if (element.tagName.equals(tag, ignoreCase = true) ||
                element.localName.equals(tag, ignoreCase = true)
            ) {
                out += element
            }
            collectElements(child, tag, out)
        }
    }
}
