package com.featherw8.player.audio.tags

/**
 * The VORBIS_COMMENT block used by FLAC, Ogg Vorbis and Opus: a vendor string plus
 * `KEY=value` UTF-8 comments, all lengths little-endian. Keys are case-insensitive ASCII.
 * Comments the editor does not own are preserved in their original order.
 */
internal object VorbisComments {

    /** Keys the editor owns; anything else passes through untouched. */
    private val MANAGED_KEYS = listOf(
        "TITLE", "ARTIST", "ALBUM", "ALBUMARTIST", "GENRE", "DATE", "TRACKNUMBER", "TRACKTOTAL", "COMPOSER"
    )
    private val MANAGED_SET = MANAGED_KEYS.toSet()

    internal class CommentBlock(val vendor: String, val comments: List<Pair<String, String>>) {
        fun valueOf(key: String): String =
            comments.firstOrNull { it.first.equals(key, ignoreCase = true) }?.second.orEmpty()
    }

    /** Parses a raw VORBIS_COMMENT payload (without any FLAC/Ogg framing around it). */
    fun parse(block: ByteArray): CommentBlock {
        if (block.size < 8) return CommentBlock("", emptyList())
        val vendorLen = block.u32LeAt(0).toInt().coerceIn(0, block.size - 8)
        val vendor = String(block, 4, vendorLen, Charsets.UTF_8)
        var at = 4 + vendorLen
        val count = block.u32LeAt(at).toInt().coerceIn(0, block.size)
        at += 4
        val comments = ArrayList<Pair<String, String>>(count)
        var read = 0
        while (read < count && at + 4 <= block.size) {
            val len = block.u32LeAt(at).toInt().coerceIn(0, block.size - at - 4)
            at += 4
            val entry = String(block, at, len, Charsets.UTF_8)
            at += len
            val eq = entry.indexOf('=')
            if (eq > 0) comments.add(entry.substring(0, eq) to entry.substring(eq + 1))
            read++
        }
        return CommentBlock(vendor, comments)
    }

    /** Renders a VORBIS_COMMENT payload, managed keys first in canonical order, the rest kept. */
    fun render(vendor: String, managed: List<Pair<String, String>>, kept: List<Pair<String, String>>): ByteArray {
        val vendorBytes = vendor.toByteArray(Charsets.UTF_8)
        val entries = ArrayList<ByteArray>(managed.size + kept.size)
        for ((key, value) in managed + kept) {
            entries.add("$key=$value".toByteArray(Charsets.UTF_8))
        }
        var size = 4 + vendorBytes.size + 4
        for (entry in entries) size += 4 + entry.size
        val out = ByteArray(size)
        System.arraycopy(int32Le(vendorBytes.size), 0, out, 0, 4)
        System.arraycopy(vendorBytes, 0, out, 4, vendorBytes.size)
        System.arraycopy(int32Le(entries.size), 0, out, 4 + vendorBytes.size, 4)
        var at = 4 + vendorBytes.size + 4
        for (entry in entries) {
            System.arraycopy(int32Le(entry.size), 0, out, at, 4)
            System.arraycopy(entry, 0, out, at + 4, entry.size)
            at += 4 + entry.size
        }
        return out
    }

    fun readFields(block: CommentBlock): TagFields {
        var track = block.valueOf("TRACKNUMBER")
        val total = block.valueOf("TRACKTOTAL")
        if (total.isNotBlank()) track = "$track/$total"
        return TagFields(
            title = block.valueOf("TITLE"),
            artist = block.valueOf("ARTIST"),
            album = block.valueOf("ALBUM"),
            albumArtist = block.valueOf("ALBUMARTIST").ifBlank { block.valueOf("ALBUM ARTIST") },
            genre = block.valueOf("GENRE"),
            year = block.valueOf("DATE"),
            trackNumber = track,
            composer = block.valueOf("COMPOSER")
        )
    }

    /** Managed pairs for [fields] (skipping blanks) and the kept pairs, managed keys stripped. */
    fun splitForWrite(block: CommentBlock, fields: TagFields): Pair<List<Pair<String, String>>, List<Pair<String, String>>> {
        val managed = ArrayList<Pair<String, String>>()
        fun add(key: String, value: String) {
            if (value.isNotBlank()) managed.add(key to value)
        }
        add("TITLE", fields.title)
        add("ARTIST", fields.artist)
        add("ALBUM", fields.album)
        add("ALBUMARTIST", fields.albumArtist)
        add("GENRE", fields.genre)
        add("DATE", fields.year)
        val number = fields.trackNumber.substringBefore('/').trim()
        val total = fields.trackNumber.substringAfter('/', "").trim()
        add("TRACKNUMBER", number)
        add("TRACKTOTAL", total)
        add("COMPOSER", fields.composer)
        val kept = block.comments.filter { (key, _) -> key.uppercase() !in MANAGED_SET }
        return managed to kept
    }
}
