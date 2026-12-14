package jp.co.kosku.dynamicisland.lyrics.model

import java.util.Locale

data class LyricsTrack(
    val title: String,
    val artist: String,
    val album: String,
    val durationMs: Long
) {
    val identity: Identity = Identity(
        title = normalize(title),
        artist = normalize(artist),
        album = normalize(album)
    )

    /** Stable key used for caching, generation checks and provider requests. */
    val key: String = "$identity|${durationMs / 1000L}"

    data class Identity(
        val title: String,
        val artist: String,
        val album: String
    ) {
        override fun toString(): String = "$artist|$title|$album"
    }

    companion object {
        private val whitespace = Regex("\\s+")

        fun normalize(value: String): String =
            value.trim().lowercase(Locale.ROOT).replace(whitespace, " ")
    }
}

data class MediaSnapshot(
    val title: String,
    val artist: String,
    val album: String,
    val positionMs: Long,
    val durationMs: Long,
    val sampledAtMs: Long,
    val isPlaying: Boolean
) {
    val track: LyricsTrack
        get() = LyricsTrack(title, artist, album, durationMs)
}
