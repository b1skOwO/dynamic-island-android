package jp.co.kosku.dynamicisland.lyrics

import jp.co.kosku.dynamicisland.lyrics.sync.LyricsSyncAdjustment
import jp.co.kosku.dynamicisland.lyrics.sync.LyricsSyncAdjustmentCodec
import jp.co.kosku.dynamicisland.lyrics.sync.LyricsSyncAdjustments
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LyricsSyncAdjustmentsTest {

    @Test
    fun offsetsAreClampedPerTrackAndPersisted() {
        val saved = mutableListOf<Map<String, LyricsSyncAdjustment>>()
        val store = LyricsSyncAdjustments(persist = { saved += it })

        assertEquals(0L, store.offsetMs("artist|song"))
        assertEquals(250L, store.adjustOffset("artist|song", 250L))
        assertEquals(250L, store.offsetMs("artist|song"))
        assertEquals(0L, store.offsetMs("other|song"))
        assertEquals(10_000L, store.adjustOffset("artist|song", 100_000L))
        assertEquals(-10_000L, store.adjustOffset("artist|song", -100_000L))
        assertEquals(-10_000L, saved.last()["artist|song"]?.offsetMs)

        val reloaded = LyricsSyncAdjustments(initial = saved.last())
        assertEquals(-10_000L, reloaded.offsetMs("artist|song"))

        store.resetOffset("artist|song")
        assertNull(store.entries.value["artist|song"])
    }

    @Test
    fun rejectedProvidersAccumulateAndKeepOffsetEntry() {
        val store = LyricsSyncAdjustments()
        assertTrue(store.rejectProvider("artist|song", "lyricsplus"))
        assertFalse(store.rejectProvider("artist|song", "lyricsplus"))
        assertTrue(store.rejectProvider("artist|song", "lrclib"))
        store.setOffset("artist|song", 500L)

        assertEquals(setOf("lyricsplus", "lrclib"), store.rejectedProviderIds("artist|song"))
        assertEquals(500L, store.offsetMs("artist|song"))

        store.resetOffset("artist|song")
        assertEquals(0L, store.offsetMs("artist|song"))
        assertEquals(setOf("lyricsplus", "lrclib"), store.rejectedProviderIds("artist|song"))
        assertTrue("rejections keep the entry alive", store.entries.value.containsKey("artist|song"))
    }

    @Test
    fun providerPreferencePersistsWithOffsetAndClearsWhenRejected() {
        val saved = mutableListOf<Map<String, LyricsSyncAdjustment>>()
        val store = LyricsSyncAdjustments(persist = { saved += it })

        store.setOffset("artist|song", 750L)
        assertTrue(store.rememberProvider("artist|song", "lyricsplus"))
        assertFalse(store.rememberProvider("artist|song", "lyricsplus"))
        assertEquals("lyricsplus", store.preferredProviderId("artist|song"))
        assertEquals(750L, store.offsetMs("artist|song"))

        val reloaded = LyricsSyncAdjustments(initial = saved.last())
        assertEquals("lyricsplus", reloaded.preferredProviderId("artist|song"))
        assertEquals(750L, reloaded.offsetMs("artist|song"))
        reloaded.adjustOffset("artist|song", 250L)
        assertEquals("lyricsplus", reloaded.preferredProviderId("artist|song"))
        assertEquals(1_000L, reloaded.offsetMs("artist|song"))

        assertTrue(reloaded.rejectProvider("artist|song", "lyricsplus"))
        assertNull(reloaded.preferredProviderId("artist|song"))
        assertEquals(1_000L, reloaded.offsetMs("artist|song"))
        assertTrue(reloaded.entries.value.containsKey("artist|song"))
    }

    @Test
    fun codecRoundTripsAdjustmentsAndIgnoresMalformedData() {
        val original = mapOf(
            "artist|title" to LyricsSyncAdjustment(-750L, setOf("lyricsplus", "lrclib"), "unison"),
            "別のartist|曲" to LyricsSyncAdjustment(0L, setOf("netease"))
        )

        val encoded = LyricsSyncAdjustmentCodec.encode(original)

        assertEquals(original, LyricsSyncAdjustmentCodec.decode(encoded))
        assertEquals(
            emptyMap<String, LyricsSyncAdjustment>(),
            LyricsSyncAdjustmentCodec.decode("not-json")
        )
        assertEquals(10_000L, LyricsSyncAdjustmentCodec.decode(
            """{"artist|song":{"offsetMs":99999,"rejected":["p", ""]}}"""
        )["artist|song"]?.offsetMs)
    }
}
