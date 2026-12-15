package jp.co.kosku.dynamicisland.lyrics.model

import java.util.Locale

/**
 * Track metadata used for lyrics lookup. Cache identity intentionally excludes
 * album and duration because both commonly vary between players and releases.
 */
data class LyricsTrack(
    val title: String,
    val artist: String,
    val album: String,
    val durationMs: Long
) {
    val identity: Identity = Identity(
        title = normalizeMusicIdentity(title),
        artist = normalizeMusicIdentity(artist)
    )

    /** Stable key used for cache and generation checks; independent of album/length. */
    val key: String = identity.toString()

    data class Identity(
        val title: String,
        val artist: String
    ) {
        override fun toString(): String = "$artist|$title"
    }

    companion object {
        private val whitespace = Regex("\\s+")
        private val featureTail = Regex("(?i)\\s+(?:feat(?:uring)?\\.?|ft\\.?)\\s+.+$")
        private val bracketedReleaseNoise = Regex(
            "(?i)\\s*[\\(\\[\\{]\\s*(?:inst(?:rumental)?|instrumental|official\\s+(?:video|audio|lyrics)|(?:music\\s+)?video|lyrics|remaster(?:ed)?(?:\\s+\\d{4})?|\\d{4}\\s+remaster(?:ed)?)\\s*[\\)\\]\\}]\\s*"
        )
        private val remasterSuffix = Regex("(?i)\\s*[-–—]\\s*remaster(?:ed)?(?:\\s+\\d{4})?\\s*$")
        private val officialSuffix = Regex("(?i)\\s*[-–—]\\s*(?:official\\s+(?:video|audio|lyrics)|(?:music\\s+)?video|lyrics)\\s*$")

        /** Preserves the original constructor fields while canonicalizing common release variants. */
        fun normalizeMusicIdentity(value: String): String {
            var normalized = java.text.Normalizer.normalize(value, java.text.Normalizer.Form.NFKC).trim()
            normalized = featureTail.replace(normalized, "")
            normalized = bracketedReleaseNoise.replace(normalized, " ")
            normalized = remasterSuffix.replace(normalized, "")
            normalized = officialSuffix.replace(normalized, "")
            return normalized.lowercase(Locale.ROOT).replace(whitespace, " ").trim()
        }

        /** Kept as a general whitespace/case normalizer for callers that do not want release cleanup. */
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
    val isPlaying: Boolean,
    val playbackSpeed: Float = 1f,
    val isPaused: Boolean = false
) {
    val track: LyricsTrack
        get() = LyricsTrack(title, artist, album, durationMs)
}
