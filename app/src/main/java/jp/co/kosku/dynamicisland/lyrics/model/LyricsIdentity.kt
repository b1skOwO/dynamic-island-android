package jp.co.kosku.dynamicisland.lyrics.model

/** Identity used for caching and generation checks. Alias of [LyricsTrack.key]. */
val LyricsTrack.identityKey: String
    get() = key
