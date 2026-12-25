package jp.co.kosku.dynamicisland.lyrics

import jp.co.kosku.dynamicisland.lyrics.model.Lyrics
import jp.co.kosku.dynamicisland.lyrics.model.SyncedLine
import jp.co.kosku.dynamicisland.lyrics.model.WordSegment
import jp.co.kosku.dynamicisland.lyrics.ranking.LyricsCandidate
import jp.co.kosku.dynamicisland.lyrics.ranking.LyricsRanker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Requirements 8 and 9: duration filtering and timing-alignment preference. */
class LyricsRankingTest {

    private fun candidate(
        id: String,
        priority: Int = 0,
        durationMs: Long? = 200_000L,
        starts: List<Long>,
        wordSync: Boolean = false
    ): LyricsCandidate {
        val synced = starts.mapIndexed { index, start ->
            val end = starts.getOrNull(index + 1) ?: (start + 3000L)
            SyncedLine(
                startMs = start,
                endMs = end,
                text = "line$index",
                words = if (wordSync) listOf(WordSegment(start, start + 500, "line$index")) else emptyList()
            )
        }
        return LyricsCandidate(
            providerId = id,
            priority = priority,
            lyrics = Lyrics(syncedLines = synced),
            durationMs = durationMs
        )
    }

    @Test
    fun characterLevelSyncBeatsWordAndLineLevelCandidates() {
        val track = track(durationMs = 200_000L)
        val starts = listOf(10_000L, 20_000L)
        val line = candidate("line-sync", priority = 0, starts = starts)
        val word = candidate("word-sync", priority = 0, starts = starts, wordSync = true)
        val character = LyricsCandidate(
            providerId = "character-sync",
            priority = 9,
            lyrics = Lyrics(
                syncedLines = starts.map { start ->
                    SyncedLine(
                        startMs = start,
                        endMs = start + 3_000L,
                        text = "abcd",
                        words = "abcd".mapIndexed { index, characterText ->
                            WordSegment(
                                startMs = start + index * 250L,
                                endMs = start + (index + 1) * 250L,
                                text = characterText.toString()
                            )
                        }
                    )
                }
            ),
            durationMs = 200_000L
        )

        val candidates = listOf(line, word, character)
        val ranked = LyricsRanker.rank(track, candidates)

        assertEquals(3, ranked.size)
        assertEquals("character-sync", ranked.first().candidate.providerId)
        assertEquals("character-sync", LyricsRanker.selectBest(track, candidates)?.providerId)
        assertTrue(character.lyrics.hasCharacterSync)
        assertFalse(word.lyrics.hasCharacterSync)
        assertFalse(line.lyrics.hasCharacterSync)
    }

    @Test
    fun characterSyncRequiresMostlySingleCharacterTimedSegments() {
        val character = Lyrics(
            syncedLines = listOf(
                SyncedLine(
                    startMs = 0L,
                    endMs = 1_000L,
                    text = "abcd",
                    words = listOf(
                        WordSegment(0L, 250L, "a"),
                        WordSegment(250L, 500L, "b"),
                        WordSegment(500L, 750L, "c"),
                        WordSegment(750L, 1_000L, "d")
                    )
                )
            )
        )
        val word = Lyrics(
            syncedLines = listOf(
                SyncedLine(
                    startMs = 0L,
                    endMs = 1_000L,
                    text = "やさしい夜",
                    words = listOf(WordSegment(0L, 500L, "やさしい"), WordSegment(500L, 1_000L, "夜"))
                )
            )
        )
        val oneSegment = Lyrics(
            syncedLines = listOf(
                SyncedLine(
                    startMs = 0L,
                    endMs = 1_000L,
                    text = "a",
                    words = listOf(WordSegment(0L, 1_000L, "a"))
                )
            )
        )

        assertTrue(character.hasCharacterSync)
        assertFalse(word.hasCharacterSync)
        assertFalse(oneSegment.hasCharacterSync)
    }

    @Test
    fun candidatesWithWrongDurationOrOverrunningLyricsAreRejected() {
        val track = track(durationMs = 200_000L)
        val good = candidate("good", starts = listOf(10_000, 20_000))
        val wrongDuration = candidate("wrong-duration", durationMs = 190_000L, starts = listOf(10_000, 20_000))
        val overrun = candidate("overrun", starts = listOf(10_000, 210_000))

        val ranked = LyricsRanker.rank(track, listOf(good, wrongDuration, overrun))
        assertEquals(1, ranked.size)
        assertEquals("good", ranked[0].candidate.providerId)
        assertFalse(LyricsRanker.isStructurallyValid(track, wrongDuration))
        assertFalse(LyricsRanker.isStructurallyValid(track, overrun))
    }

    @Test
    fun candidateWithUnknownDurationIsAcceptedWithoutBackfill() {
        val track = track(durationMs = 200_000L)
        val unknown = candidate("unknown", durationMs = null, starts = listOf(10_000, 20_000))

        val ranked = LyricsRanker.rank(track, listOf(unknown))
        assertEquals(1, ranked.size)
        assertEquals(0L, ranked[0].durationDeltaMs)
        assertNull(ranked[0].candidate.durationMs)
        assertTrue(LyricsRanker.isStructurallyValid(track, unknown))
    }

    @Test
    fun fiveSecondDurationDeltaIsAcceptedButScoresBelowOneSecondDelta() {
        val track = track(durationMs = 200_000L)
        val oneSecondDelta = candidate("one-second", durationMs = 201_000L, starts = listOf(10_000, 20_000))
        val fiveSecondDelta = candidate("five-seconds", durationMs = 205_000L, starts = listOf(10_000, 20_000))

        val ranked = LyricsRanker.rank(track, listOf(oneSecondDelta, fiveSecondDelta))

        assertEquals(2, ranked.size)
        val oneScore = ranked.single { it.candidate.providerId == "one-second" }.score
        val fiveScore = ranked.single { it.candidate.providerId == "five-seconds" }.score
        assertTrue("5-second candidate should remain eligible", LyricsRanker.isStructurallyValid(track, fiveSecondDelta))
        assertTrue("larger duration delta should reduce score", fiveScore < oneScore)
    }

    private fun candidateWithTexts(
        id: String,
        priority: Int = 0,
        durationMs: Long? = 200_000L,
        entries: List<Pair<Long, String>>,
        wordSync: Boolean = false
    ): LyricsCandidate = LyricsCandidate(
        providerId = id,
        priority = priority,
        lyrics = Lyrics(
            syncedLines = entries.mapIndexed { index, (start, text) ->
                SyncedLine(
                    startMs = start,
                    endMs = entries.getOrNull(index + 1)?.first ?: (start + 3_000L),
                    text = text,
                    words = if (wordSync) listOf(WordSegment(start, start + 500, text)) else emptyList()
                )
            }
        ),
        durationMs = durationMs
    )

    @Test
    fun repeatedChorusLinesDoNotCauseIncorrectRejection() {
        val track = track(durationMs = 200_000L)
        val sung = listOf(
            "v1", "v2", "v3", "v4",
            "chorus1", "chorus2", "chorus3", "chorus4",
            "v5", "v6", "v7", "v8",
            "chorus1", "chorus2", "chorus3", "chorus4"
        )
        val entries = sung.mapIndexed { index, text -> index * 4_000L to text }
        val a = candidateWithTexts("a", priority = 0, entries = entries, wordSync = true)
        val b = candidateWithTexts("b", priority = 1, entries = entries)

        val ranked = LyricsRanker.rank(track, listOf(a, b))

        assertEquals(2, ranked.size)
        assertEquals("a", LyricsRanker.selectBest(track, listOf(a, b))?.providerId)
        assertEquals(16, ranked.first().alignedLines)
    }

    @Test
    fun onlyTwoSharedLinesAreNotEnoughToRejectCandidates() {
        val track = track(durationMs = 200_000L)
        val a = candidateWithTexts(
            id = "a",
            entries = listOf(10_000L to "shared one", 20_000L to "shared two", 30_000L to "a only")
        )
        val b = candidateWithTexts(
            id = "b",
            entries = listOf(100_000L to "shared one", 110_000L to "shared two", 120_000L to "b only")
        )

        val ranked = LyricsRanker.rank(track, listOf(a, b))

        assertEquals(2, ranked.size)
    }

    @Test
    fun verifiedDurationIsPreferredWhenScoreWouldOtherwiseFavorUnknownLength() {
        val track = track(durationMs = 200_000L)
        val unverified = LyricsCandidate(
            providerId = "unverified",
            priority = 0,
            lyrics = lines(10_000L, 20_000L, 30_000L),
            durationMs = null
        )
        val verified = LyricsCandidate(
            providerId = "verified",
            priority = 1,
            lyrics = lines(10_000L, 20_000L, 30_000L),
            durationMs = 200_300L
        )

        val best = LyricsRanker.selectBest(track, listOf(unverified, verified))

        assertEquals("verified", best?.providerId)
        assertTrue(LyricsRanker.rank(track, listOf(verified)).single().isVerified)
    }

    @Test
    fun providerPriorityBreaksExactScoreTies() {
        val track = track(durationMs = 200_000L)
        val later = candidateWithTexts("later", priority = 2, entries = listOf(10_000L to "same", 20_000L to "line", 30_000L to "here"))
        val earlier = candidateWithTexts("earlier", priority = 0, entries = listOf(10_000L to "same", 20_000L to "line", 30_000L to "here"))

        val ranked = LyricsRanker.rank(track, listOf(later, earlier))

        assertEquals("earlier", ranked.first().candidate.providerId)
        assertEquals(ranked[0].score, ranked[1].score, 0.0001)
    }

    @Test
    fun syncedLyricsBeatAPlainCandidateWithBetterDurationAndPriority() {
        val track = track(durationMs = 200_000L)
        val plain = LyricsCandidate(
            providerId = "plain",
            priority = 0,
            lyrics = Lyrics(plainText = "plain lyrics"),
            durationMs = 200_000L
        )
        // 300ms duration difference and a lower priority would have lost under the
        // old single score formula: 100 (plain) vs 100 - 3 + 5 - 3 = 99.
        val synced = candidate("synced", priority = 1, durationMs = 200_300L, starts = listOf(10_000, 20_000))

        val ranked = LyricsRanker.rank(track, listOf(plain, synced))

        assertEquals("synced", ranked.single().candidate.providerId)
        assertEquals("synced", LyricsRanker.selectBest(track, listOf(plain, synced))?.providerId)
    }

    @Test
    fun plainCandidateIsStillSelectableWhenNoSyncedCandidateExists() {
        val track = track(durationMs = 200_000L)
        val plain = LyricsCandidate(
            providerId = "plain",
            priority = 0,
            lyrics = Lyrics(plainText = "plain lyrics"),
            durationMs = 200_000L
        )

        assertEquals("plain", LyricsRanker.selectBest(track, listOf(plain))?.providerId)
    }

    @Test
    fun alignmentPreferenceRejectsOffsetCandidateAndKeepsMatchingOne() {
        val track = track(durationMs = 200_000L)
        // A and B align (same timings); C is shifted by 8 seconds.
        val a = candidate("a", priority = 1, starts = listOf(10_000, 20_000, 30_000, 40_000), wordSync = true)
        val b = candidate("b", priority = 0, starts = listOf(10_000, 20_000, 30_000, 40_000))
        val shifted = candidate("c", starts = listOf(18_000, 28_000, 38_000, 48_000))

        val ranked = LyricsRanker.rank(track, listOf(a, b, shifted))
        assertTrue(ranked.none { it.candidate.providerId == "c" })
        assertEquals("a", ranked.first().candidate.providerId)
        val best = LyricsRanker.selectBest(track, listOf(a, b, shifted))
        assertEquals("a", best?.providerId)
    }

    @Test
    fun bestEffortSyncedCandidateIsReturnedWhenEveryTimingDisagrees() {
        val track = track(durationMs = 200_000L)
        val a = candidate("a", starts = listOf(10_000, 20_000, 30_000, 40_000), wordSync = true)
        val b = candidate("b", starts = listOf(18_000, 28_000, 38_000, 48_000))

        val ranked = LyricsRanker.rank(track, listOf(a, b))

        assertEquals(2, ranked.size)
        assertEquals("a", ranked.first().candidate.providerId)
        assertEquals("a", LyricsRanker.selectBest(track, listOf(a, b))?.providerId)
    }

    @Test
    fun singleCandidateWithReasonableDurationIsAccepted() {
        val track = track(durationMs = 200_000L)
        val only = candidate("only", starts = listOf(10_000, 70_000, 130_000), wordSync = true)
        assertNull(
            LyricsRanker.selectBest(
                track,
                listOf(candidate("bad", durationMs = 100_000L, starts = listOf(5_000)))
            )
        )
        assertEquals("only", LyricsRanker.selectBest(track, listOf(only))?.providerId)
    }
}
