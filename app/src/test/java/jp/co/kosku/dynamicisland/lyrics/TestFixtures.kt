package jp.co.kosku.dynamicisland.lyrics

import jp.co.kosku.dynamicisland.lyrics.model.FetchResult
import jp.co.kosku.dynamicisland.lyrics.model.Lyrics
import jp.co.kosku.dynamicisland.lyrics.model.LyricsTrack
import jp.co.kosku.dynamicisland.lyrics.model.MediaSnapshot
import jp.co.kosku.dynamicisland.lyrics.model.SyncedLine
import jp.co.kosku.dynamicisland.lyrics.model.WordSegment
import jp.co.kosku.dynamicisland.lyrics.provider.LyricsProvider

fun track(
    title: String = "Song",
    artist: String = "Artist",
    album: String = "Album",
    durationMs: Long = 200_000L
) = LyricsTrack(title, artist, album, durationMs)

fun snapshot(
    title: String = "Song",
    artist: String = "Artist",
    album: String = "Album",
    positionMs: Long = 0L,
    durationMs: Long = 200_000L,
    sampledAtMs: Long = 0L,
    isPlaying: Boolean = true
) = MediaSnapshot(title, artist, album, positionMs, durationMs, sampledAtMs, isPlaying)

fun lines(vararg starts: Long, textPrefix: String = "line"): Lyrics {
    val synced = starts.mapIndexed { index, start ->
        val end = starts.getOrNull(index + 1) ?: (start + 4000L)
        SyncedLine(startMs = start, endMs = end, text = "$textPrefix$index")
    }
    return Lyrics(syncedLines = synced, plainText = null)
}

class FakeProvider(
    override val id: String,
    override val priority: Int = 0,
    private val counter: IntArray = IntArray(1),
    private val delayMs: Long = 0L,
    private val resultProvider: (LyricsTrack) -> FetchResult
) : LyricsProvider {

    override suspend fun fetch(track: LyricsTrack): FetchResult {
        counter[0] += 1
        if (delayMs > 0) kotlinx.coroutines.delay(delayMs)
        return resultProvider(track)
    }

    val calls: Int get() = counter[0]
}

fun characterSyncLyrics(startMs: Long = 10_000L, text: String = "abcd"): Lyrics {
    val words = text.mapIndexed { index, character ->
        WordSegment(
            startMs = startMs + index * 250L,
            endMs = startMs + (index + 1) * 250L,
            text = character.toString()
        )
    }
    return Lyrics(
        syncedLines = listOf(
            SyncedLine(
                startMs = startMs,
                endMs = startMs + 4_000L,
                text = text,
                words = words
            )
        )
    )
}

fun wordTimedLyrics(startMs: Long = 10_000L, text: String = "abcd"): Lyrics {
    val split = text.length / 2
    val words = listOf(
        WordSegment(startMs, startMs + 1_000L, text.take(split)),
        WordSegment(startMs + 1_000L, startMs + 2_000L, text.drop(split))
    )
    return Lyrics(
        syncedLines = listOf(
            SyncedLine(
                startMs = startMs,
                endMs = startMs + 4_000L,
                text = text,
                words = words
            )
        )
    )
}

fun found(providerId: String, lyrics: Lyrics) = FetchResult.Found(providerId, lyrics)
