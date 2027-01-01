package com.featherw8.player.audio.tags

/**
 * The metadata the editor edits. Plain text values; an empty value means "no tag / clear it".
 * [year] and [trackNumber] stay raw strings ("2024", "3", "3/12") so every format keeps its own
 * conventions without losing what the user typed.
 */
internal data class TagFields(
    val title: String = "",
    val artist: String = "",
    val album: String = "",
    val albumArtist: String = "",
    val genre: String = "",
    val year: String = "",
    val trackNumber: String = "",
    val composer: String = ""
) {
    companion object {
        val EMPTY = TagFields()
    }
}

/** File-name extensions whose tags the editor can write, grouped by container. */
internal object TagFormats {
    val ID3 = setOf("mp3", "aac")
    val FLAC = setOf("flac")
    val OGG = setOf("ogg", "oga", "opus")
    val MP4 = setOf("m4a", "m4b", "mp4")

    fun canEdit(extension: String): Boolean =
        extension in ID3 || extension in FLAC || extension in OGG || extension in MP4
}
