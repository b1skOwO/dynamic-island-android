package jp.co.kosku.dynamicisland.lyrics.provider

import jp.co.kosku.dynamicisland.lyrics.model.FetchResult
import jp.co.kosku.dynamicisland.lyrics.model.Lyrics
import jp.co.kosku.dynamicisland.lyrics.model.LyricsTrack
import jp.co.kosku.dynamicisland.lyrics.model.ParseResult
import jp.co.kosku.dynamicisland.lyrics.model.SyncedLine
import jp.co.kosku.dynamicisland.lyrics.model.WordSegment
import jp.co.kosku.dynamicisland.lyrics.parser.LrcParser
import java.io.StringReader
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.text.SimpleDateFormat
import java.util.Base64
import java.util.Locale
import java.util.TimeZone
import kotlinx.coroutines.CancellationException
import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilder
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.math.abs
import org.w3c.dom.Document
import org.w3c.dom.Element
import org.xml.sax.ErrorHandler
import org.xml.sax.InputSource
import org.xml.sax.SAXException
import org.xml.sax.SAXParseException

class PetitLyricsProvider(
    private val httpClient: LyricsHttpClient,
    override val priority: Int = 0
) : LyricsProvider {
    override val id: String = ID

    override suspend fun fetch(track: LyricsTrack): FetchResult {
        if (!hasUsableIdentity(track)) return FetchResult.Miss(ID, "InvalidIdentity")

        val headers = mapOf(
            "Content-Type" to "application/x-www-form-urlencoded; charset=UTF-8",
            "Accept" to "XML",
            "User-Agent" to "DynamicIsland/1.0.1 (jp.co.kosku.dynamicisland; PetitLyricsProvider)"
        )
        val form = mapOf(
            "clientAppId" to "p1110417",
            "terminalType" to "10",
            "lyricsType" to "3",
            "key_title" to track.title,
            "key_artist" to track.artist,
            "key_album" to track.album
        )

        val response = try {
            httpClient.postForm(URL, headers, form)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return FetchResult.Failed(ID, e.message ?: "NetworkError")
        }

        if (response.statusCode == 429) {
            return FetchResult.Miss(ID, "RateLimited", parseRetryAfter(response.headers))
        }
        if (response.statusCode !in 200..299) {
            return FetchResult.Failed(ID, "HTTP ${response.statusCode}")
        }
        return parseResponse(response.body, track)
    }

    internal fun parseResponse(body: String, track: LyricsTrack): FetchResult {
        val trackTitle = normalize(track.title)
        val trackArtist = normalize(track.artist)
        if (trackTitle.isEmpty() || trackArtist.isEmpty()) {
            return FetchResult.Miss(ID, "InvalidIdentity")
        }
        if (body.length > MAX_RESPONSE_CHARS) {
            return FetchResult.Failed(ID, "ResponseTooLarge")
        }
        if (body.isBlank()) {
            return FetchResult.Failed(ID, "InvalidXml")
        }

        val doc = parseXml(body) ?: return FetchResult.Failed(ID, "InvalidXml")
        val root = doc.documentElement ?: return FetchResult.Failed(ID, "InvalidXml")
        if (root.tagName != "response") {
            return FetchResult.Failed(ID, "InvalidXml")
        }

        val songsEl = firstChildElement(root, "songs")
            ?: return FetchResult.Miss(ID, "NoSongs")
        val songEls = childElements(songsEl, "song")
        if (songEls.isEmpty()) {
            return FetchResult.Miss(ID, "NoSongs")
        }
        if (songEls.size > MAX_SONGS) {
            return FetchResult.Failed(ID, "TooManySongs")
        }

        val candidates = ArrayList<Candidate>(songEls.size)
        for (song in songEls) {
            val title = (childText(song, "title") ?: "").trim()
            val artist = (childText(song, "artist") ?: "").trim()
            if (title.length > MAX_META_CHARS || artist.length > MAX_META_CHARS) {
                return FetchResult.Failed(ID, "MetadataTooLarge")
            }
            val duration = (childText(song, "duration") ?: "")
                .trim()
                .toLongOrNull()
                ?.takeIf { it >= 0L }
            val data = childText(song, "lyricsData") ?: ""
            candidates += Candidate(title, artist, duration, data)
        }

        var best: Candidate? = null
        var bestIdentity = Int.MIN_VALUE
        var bestDurationDiff = Long.MAX_VALUE

        for (candidate in candidates) {
            val candidateTitle = normalize(candidate.title)
            val candidateArtist = normalize(candidate.artist)
            if (candidateTitle.isEmpty() || candidateArtist.isEmpty()) continue

            val titleQuality = identityQuality(candidateTitle, trackTitle)
            if (titleQuality < 0) continue

            val artistQuality = identityQuality(candidateArtist, trackArtist)
            if (artistQuality < 0) continue

            val identity = titleQuality * 2 + artistQuality
            val durationDiff = durationDifference(track.durationMs, candidate.durationMs)
            if (durationDiff != Long.MAX_VALUE / 4L && durationDiff > MAX_DURATION_DELTA_MS) continue
            if (best == null ||
                identity > bestIdentity ||
                (identity == bestIdentity && durationDiff < bestDurationDiff)
            ) {
                best = candidate
                bestIdentity = identity
                bestDurationDiff = durationDiff
            }
        }

        val selected = best ?: return FetchResult.Miss(ID, "NoMatchingSong")
        val compact = selected.data.filterNot { it.isWhitespace() }
        if (compact.isEmpty()) {
            return FetchResult.Miss(ID, "NoLyrics")
        }
        if (compact.length > MAX_BASE64_CHARS) {
            return FetchResult.Failed(ID, "PayloadTooLarge")
        }

        val payload = try {
            Base64.getDecoder().decode(compact)
        } catch (e: IllegalArgumentException) {
            return FetchResult.Failed(ID, "InvalidBase64")
        }
        if (payload.size > MAX_PAYLOAD_BYTES) {
            return FetchResult.Failed(ID, "PayloadTooLarge")
        }
        if (payload.isEmpty()) {
            return FetchResult.Miss(ID, "NoLyrics")
        }

        val durationMs = selected.durationMs?.takeIf { it > 0L }
        return parsePayload(payload, durationMs)
    }

    private fun parsePayload(bytes: ByteArray, durationMs: Long?): FetchResult {
        if (looksLikeLsy(bytes) || looksBinary(bytes)) {
            return FetchResult.Miss(ID, "UnsupportedSyncPayload")
        }
        val decoded = decodeUtf8Strict(bytes)
            ?: return FetchResult.Failed(ID, "InvalidUtf8")
        val text = stripBom(decoded)
        if (text.isBlank()) {
            return FetchResult.Miss(ID, "NoLyrics")
        }
        if (text.length > MAX_RESPONSE_CHARS) {
            return FetchResult.Failed(ID, "PayloadTooLarge")
        }

        if (looksLikeWsy(text)) {
            return parseWsy(text, durationMs)
        }

        val parsed = try {
            LrcParser.parse(text)
        } catch (e: Exception) {
            null
        }
        return if (parsed is ParseResult.Success) {
            FetchResult.Found(ID, parsed.lyrics, durationMs)
        } else {
            FetchResult.Found(ID, Lyrics(plainText = text), durationMs)
        }
    }

    private fun parseWsy(text: String, durationMs: Long?): FetchResult {
        val doc = parseXml(text) ?: return FetchResult.Failed(ID, "InvalidXml")
        val root = doc.documentElement ?: return FetchResult.Failed(ID, "InvalidXml")
        if (root.tagName != "wsy") {
            return FetchResult.Failed(ID, "InvalidXml")
        }

        val lineNodes = root.getElementsByTagName("line")
        if (lineNodes.length > MAX_LINES) {
            return FetchResult.Failed(ID, "TooManyLines")
        }

        val drafts = ArrayList<Draft>(lineNodes.length)
        var totalWords = 0

        for (i in 0 until lineNodes.length) {
            val lineEl = lineNodes.item(i) as? Element ?: continue
            val wordEls = childElements(lineEl, "word")
            if (wordEls.size > MAX_WORDS_PER_LINE) {
                return FetchResult.Failed(ID, "TooManyWords")
            }
            totalWords += wordEls.size
            if (totalWords > MAX_TOTAL_WORDS) {
                return FetchResult.Failed(ID, "TooManyWords")
            }

            val words = ArrayList<WordSegment>(wordEls.size)
            for (wordEl in wordEls) {
                val start = (childText(wordEl, "starttime") ?: "").trim().toLongOrNull()
                    ?: continue
                val end = (childText(wordEl, "endtime") ?: "").trim().toLongOrNull()
                    ?: continue
                val wordText = childText(wordEl, "wordstring") ?: ""
                if (wordText.length > MAX_WORD_CHARS) {
                    return FetchResult.Failed(ID, "WordTooLarge")
                }
                val safeStart = start.coerceAtLeast(0L).coerceAtMost(Long.MAX_VALUE - 1L)
                val safeEnd = end.coerceAtLeast(safeStart).coerceAtMost(Long.MAX_VALUE)
                words += WordSegment(safeStart, safeEnd, wordText)
            }
            if (words.isEmpty()) continue

            val rawLine = childText(lineEl, "linestring") ?: ""
            if (rawLine.length > MAX_LINE_CHARS) {
                return FetchResult.Failed(ID, "LineTooLarge")
            }
            val lineString = rawLine.trim()
            val lineText = if (lineString.isBlank()) {
                words.joinToString("") { it.text }
            } else {
                lineString
            }
            if (lineText.length > MAX_LINE_CHARS) {
                return FetchResult.Failed(ID, "LineTooLarge")
            }

            drafts += Draft(
                startMs = words.first().startMs,
                finalEndMs = words.last().endMs,
                text = lineText,
                words = words
            )
        }

        if (drafts.isEmpty()) {
            return FetchResult.Miss(ID, "NoLyrics")
        }

        drafts.sortBy { it.startMs }
        val lines = ArrayList<SyncedLine>(drafts.size)
        for (i in drafts.indices) {
            val draft = drafts[i]
            val nextStart = drafts.getOrNull(i + 1)?.startMs
            val candidateEnd = nextStart ?: draft.finalEndMs
            val end = maxOf(candidateEnd, draft.startMs + 1L)
            lines += SyncedLine(draft.startMs, end, draft.text, draft.words)
        }

        return FetchResult.Found(ID, Lyrics(syncedLines = lines), durationMs)
    }

    private fun parseXml(text: String): Document? {
        if (containsForbiddenDeclaration(text)) return null
        return try {
            secureBuilder().parse(InputSource(StringReader(text)))
        } catch (e: Exception) {
            null
        }
    }

    private fun secureBuilder(): DocumentBuilder {
        val factory = DocumentBuilderFactory.newInstance()
        factory.isNamespaceAware = false
        factory.isValidating = false
        factory.isExpandEntityReferences = false
        try {
            factory.isXIncludeAware = false
        } catch (_: Exception) {
        }

        safeFeature(factory, XMLConstants.FEATURE_SECURE_PROCESSING, true)
        safeFeature(factory, "http://apache.org/xml/features/disallow-doctype-decl", true)
        safeFeature(factory, "http://xml.org/sax/features/external-general-entities", false)
        safeFeature(factory, "http://xml.org/sax/features/external-parameter-entities", false)
        safeFeature(factory, "http://apache.org/xml/features/nonvalidating/load-external-dtd", false)

        val builder = factory.newDocumentBuilder()
        builder.setEntityResolver { _, _ -> throw SAXException("External entities blocked") }
        builder.setErrorHandler(object : ErrorHandler {
            override fun warning(e: SAXParseException) = Unit
            override fun error(e: SAXParseException) {
                throw e
            }

            override fun fatalError(e: SAXParseException) {
                throw e
            }
        })
        return builder
    }

    private fun safeFeature(factory: DocumentBuilderFactory, name: String, value: Boolean) {
        try {
            factory.setFeature(name, value)
        } catch (_: Exception) {
        }
    }

    private fun containsForbiddenDeclaration(text: String): Boolean =
        text.contains("<!DOCTYPE", ignoreCase = true) ||
            text.contains("<!ENTITY", ignoreCase = true)

    private fun firstChildElement(parent: Element, name: String): Element? {
        val nodes = parent.childNodes
        for (i in 0 until nodes.length) {
            val node = nodes.item(i)
            if (node is Element && node.tagName == name) return node
        }
        return null
    }

    private fun childElements(parent: Element, name: String): List<Element> {
        val result = ArrayList<Element>()
        val nodes = parent.childNodes
        for (i in 0 until nodes.length) {
            val node = nodes.item(i)
            if (node is Element && node.tagName == name) result += node
        }
        return result
    }

    private fun childText(parent: Element, name: String): String? =
        firstChildElement(parent, name)?.textContent

    private fun normalize(value: String): String =
        LyricsTrack.normalizeMusicIdentity(value).trim().lowercase(Locale.ROOT)

    private fun hasUsableIdentity(track: LyricsTrack): Boolean =
        normalize(track.title).isNotEmpty() && normalize(track.artist).isNotEmpty()

    private fun identityQuality(a: String, b: String): Int {
        if (a == b) return 100
        if (a.isEmpty() || b.isEmpty()) return -1
        val shorter = minOf(a.length, b.length)
        if (shorter >= 3 && (a.contains(b) || b.contains(a))) return 85
        val similarity = similarity(a, b)
        return if (similarity >= 0.82) (similarity * 70.0).toInt() + 10 else -1
    }

    private fun similarity(a0: String, b0: String): Double {
        val a = a0.take(256)
        val b = b0.take(256)
        val maxLen = maxOf(a.length, b.length)
        if (maxLen == 0) return 1.0

        var previous = IntArray(b.length + 1) { it }
        var current = IntArray(b.length + 1)
        for (i in 1..a.length) {
            current[0] = i
            for (j in 1..b.length) {
                val substitution = previous[j - 1] + if (a[i - 1] == b[j - 1]) 0 else 1
                current[j] = minOf(previous[j] + 1, current[j - 1] + 1, substitution)
            }
            val swap = previous
            previous = current
            current = swap
        }
        return 1.0 - previous[b.length].toDouble() / maxLen.toDouble()
    }

    private fun durationDifference(trackMs: Long, candidateMs: Long?): Long =
        if (trackMs > 0L && candidateMs != null && candidateMs > 0L) {
            abs(trackMs - candidateMs)
        } else {
            Long.MAX_VALUE / 4L
        }

    private fun decodeUtf8Strict(bytes: ByteArray): String? {
        val decoder = Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
        return try {
            decoder.decode(ByteBuffer.wrap(bytes)).toString()
        } catch (e: CharacterCodingException) {
            null
        }
    }

    private fun stripBom(text: String): String =
        if (text.startsWith('\uFEFF')) text.substring(1) else text

    private fun looksLikeWsy(text: String): Boolean {
        val head = text.trimStart().take(2048)
        return head.startsWith("<wsy") ||
            (head.startsWith("<?xml") && head.contains("<wsy"))
    }

    private fun looksLikeLsy(bytes: ByteArray): Boolean {
        val offset = if (
            bytes.size >= 3 &&
            (bytes[0].toInt() and 0xff) == 0xEF &&
            (bytes[1].toInt() and 0xff) == 0xBB &&
            (bytes[2].toInt() and 0xff) == 0xBF
        ) {
            3
        } else {
            0
        }
        if (bytes.size < offset + 3) return false
        return (bytes[offset].toInt() and 0xff) == 0x4C &&
            (bytes[offset + 1].toInt() and 0xff) == 0x53 &&
            (bytes[offset + 2].toInt() and 0xff) == 0x59
    }

    private fun looksBinary(bytes: ByteArray): Boolean {
        var bad = 0
        for (byte in bytes) {
            val value = byte.toInt() and 0xff
            if (value == 0) return true
            if (value < 0x09 || value in 0x0E..0x1F || value == 0x7F) bad++
        }
        return bad > bytes.size / 20 + 1
    }

    private fun parseRetryAfter(headers: Map<String, String>): Long? {
        val raw = headers.entries
            .firstOrNull { it.key.equals("Retry-After", ignoreCase = true) }
            ?.value
            ?.trim()
            ?: return null
        if (raw.isEmpty()) return null

        raw.toLongOrNull()?.let { seconds ->
            val safeSeconds = seconds.coerceAtLeast(0L)
            return if (safeSeconds > Long.MAX_VALUE / 1000L) {
                Long.MAX_VALUE
            } else {
                safeSeconds * 1000L
            }
        }

        return try {
            val format = SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss zzz", Locale.US)
            format.timeZone = TimeZone.getTimeZone("GMT")
            val time = format.parse(raw)?.time ?: return null
            (time - System.currentTimeMillis()).coerceAtLeast(0L)
        } catch (e: Exception) {
            null
        }
    }

    private data class Candidate(
        val title: String,
        val artist: String,
        val durationMs: Long?,
        val data: String
    )

    private data class Draft(
        val startMs: Long,
        val finalEndMs: Long,
        val text: String,
        val words: List<WordSegment>
    )

    private companion object {
        const val ID = "petitlyrics"
        const val URL = "https://p0.petitlyrics.com/api/GetPetitLyricsData.php"
        const val MAX_RESPONSE_CHARS = 2 * 1024 * 1024
        const val MAX_BASE64_CHARS = 1_400_000
        const val MAX_PAYLOAD_BYTES = 1024 * 1024
        const val MAX_SONGS = 64
        const val MAX_LINES = 5000
        const val MAX_WORDS_PER_LINE = 2000
        const val MAX_TOTAL_WORDS = 100000
        const val MAX_META_CHARS = 512
        const val MAX_LINE_CHARS = 20000
        const val MAX_WORD_CHARS = 1024
        const val MAX_DURATION_DELTA_MS = 8_000L
    }
}
