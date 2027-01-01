package com.featherw8.player.audio.tags

import java.io.File

/**
 * A minimal, self-contained ID3v2.3 / v2.4 tag reader-writer.
 *
 * Writing replaces only the text frames the editor owns ([MANAGED_FRAMES]) and keeps every other
 * frame (APIC, TXXX, POPM, PRIV, ...) byte for byte, in its original order. Version fidelity is
 * kept: a v2.3 tag stays v2.3 (plain frame sizes, TYER for the year), a v2.4 tag stays v2.4
 * (syncsafe frame sizes, TDRC), and a file with no tag gets a fresh v2.3. Text is written as UTF-8
 * (encoding byte 3), which every parser from the last decade reads in both versions and which
 * keeps Cyrillic intact. Files with only an ID3v1 tag are handled too: the v1 record is updated in
 * place (Latin-1, as v1 demands) while the new v2 tag is prepended.
 *
 * ID3v2.2 is refused rather than half-supported: its frames cannot be carried into a v2.3 tag
 * without loss, so editing stops with an error instead of eating someone's artwork.
 */
internal object Id3v2Tags {

    private const val HEADER = 10
    private const val FLAG_UNSYNC = 0x80
    private const val FLAG_EXT_HEADER = 0x40
    private const val FLAG_FOOTER = 0x10

    private val MANAGED_FRAMES = listOf("TIT2", "TPE1", "TALB", "TPE2", "TCON", "TYER", "TDRC", "TRCK", "TCOM")
    private val MANAGED_SET = MANAGED_FRAMES.toSet()

    internal class RawFrame(val id: String, val data: ByteArray)

    internal class ParsedTag(
        val version: Int,
        /** Non-managed frames, preserved verbatim. */
        val kept: List<RawFrame>,
        /** Managed frame values keyed by frame id. */
        val texts: Map<String, String>
    )

    fun read(file: File): TagFields {
        val region = readRegion(file) ?: return readV1Only(file)
        val parsed = parseTagBody(region.body, region.version, region.flags)
        val fields = TagFields(
            title = parsed.texts["TIT2"].orEmpty(),
            artist = parsed.texts["TPE1"].orEmpty(),
            album = parsed.texts["TALB"].orEmpty(),
            albumArtist = parsed.texts["TPE2"].orEmpty(),
            genre = parsed.texts["TCON"].orEmpty(),
            year = parsed.texts["TYER"] ?: parsed.texts["TDRC"].orEmpty(),
            trackNumber = parsed.texts["TRCK"].orEmpty(),
            composer = parsed.texts["TCOM"].orEmpty()
        )
        return fields
    }

    fun write(file: File, fields: TagFields) {
        val region = readRegion(file)
        if (region != null && region.version !in 3..4) {
            throw IllegalStateException("unsupported ID3 version")
        }
        val version = region?.version ?: 3
        val kept = region?.let { parseTagBody(it.body, it.version, it.flags).kept }.orEmpty()
        var body = renderFrames(managedFrames(fields, version) + kept, version)
        var flags = 0
        if (needsUnsync(body)) {
            body = unsync(body)
            flags = flags or FLAG_UNSYNC
        }
        // Pad a grown-over tag out to the old region so the next edit fits in place again; pad a
        // fresh one modestly for the same reason.
        val pad: Int = when {
            region == null -> 256
            HEADER + body.size <= region.size -> (region.size - HEADER - body.size).toInt()
            else -> 256
        }
        val tag = renderTag(body, version, flags, pad)
        if (region != null && tag.size <= region.size) {
            TagFileIo.writeRangeInPlace(file, 0, tag)
        } else {
            TagFileIo.replaceRegion(file, 0, region?.size ?: 0L, tag)
        }
        if (readV1Record(file) != null) writeV1(file, fields)
    }

    // ---- region + header ----

    private class TagRegion(val version: Int, val flags: Int, val body: ByteArray, val size: Long)

    /** The whole on-disk tag (header + body + padding + optional footer), or null when absent. */
    private fun readRegion(file: File): TagRegion? {
        if (file.length() < HEADER) return null
        val head = TagFileIo.readRange(file, 0, HEADER)
        if (head.size < HEADER || head.u8At(0) != 'I'.code || head.u8At(1) != 'D'.code || head.u8At(2) != '3'.code) {
            return null
        }
        val version = head.u8At(3)
        if (version !in 3..4) return TagRegion(version, 0, ByteArray(0), HEADER.toLong())
        val flags = head.u8At(5)
        val bodySize = syncsafeDecode(head, 6)
        val total = HEADER + bodySize + if (flags and FLAG_FOOTER != 0) HEADER else 0
        if (file.length() < total) return null
        val body = TagFileIo.readRange(file, HEADER.toLong(), bodySize)
        return TagRegion(version, flags, body, total.toLong())
    }

    private fun renderTag(body: ByteArray, version: Int, flags: Int, padding: Int): ByteArray {
        val out = ByteArray(HEADER + body.size + padding)
        out[0] = 'I'.code.toByte(); out[1] = 'D'.code.toByte(); out[2] = '3'.code.toByte()
        out[3] = version.toByte()
        out[4] = 0
        out[5] = flags.toByte()
        val size = syncsafeEncode(body.size + padding)
        System.arraycopy(size, 0, out, 6, 4)
        System.arraycopy(body, 0, out, HEADER, body.size)
        return out
    }

    // ---- frames ----

    private fun parseTagBody(rawBody: ByteArray, version: Int, flags: Int): ParsedTag {
        if (version == 2) throw IllegalStateException("ID3v2.2 is not supported")
        var body = rawBody
        if (flags and FLAG_UNSYNC != 0) body = deUnsync(body)
        var offset = 0
        if (flags and FLAG_EXT_HEADER != 0) {
            if (body.size < 4) return ParsedTag(version, emptyList(), emptyMap())
            val extSize = if (version == 4) syncsafeDecode(body, 0) else body.u32BeAt(0).toInt() + 4
            offset = extSize.coerceIn(4, body.size)
        }
        val kept = ArrayList<RawFrame>()
        val texts = LinkedHashMap<String, String>()
        while (offset + 10 <= body.size) {
            if (body.u8At(offset) == 0) break // padding
            val id = String(body, offset, 4, Charsets.US_ASCII)
            val size = if (version == 4) syncsafeDecode(body, offset + 4) else body.u32BeAt(offset + 4).toInt()
            if (size <= 0 || offset + 10 + size > body.size) break // truncated or corrupt
            val data = body.copyOfRange(offset + 10, offset + 10 + size)
            if (id in MANAGED_SET) {
                if (id !in texts) texts[id] = decodeTextFrame(data)
            } else {
                kept.add(RawFrame(id, data))
            }
            offset += 10 + size
        }
        return ParsedTag(version, kept, texts)
    }

    private fun renderFrames(frames: List<RawFrame>, version: Int): ByteArray {
        val parts = ArrayList<ByteArray>(frames.size)
        var total = 0
        for (frame in frames) {
            val head = ByteArray(10)
            val idBytes = frame.id.asciiBytes()
            System.arraycopy(idBytes, 0, head, 0, 4)
            // Frame sizes are plain BE in v2.3 and syncsafe in v2.4.
            val sizeBytes = if (version == 4) syncsafeEncode(frame.data.size) else int32Be(frame.data.size)
            System.arraycopy(sizeBytes, 0, head, 4, 4)
            parts.add(head)
            parts.add(frame.data)
            total += 10 + frame.data.size
        }
        val out = ByteArray(total)
        var at = 0
        for (part in parts) {
            System.arraycopy(part, 0, out, at, part.size)
            at += part.size
        }
        return out
    }

    private fun managedFrames(fields: TagFields, version: Int): List<RawFrame> {
        val values = linkedMapOf(
            "TIT2" to fields.title,
            "TPE1" to fields.artist,
            "TALB" to fields.album,
            "TPE2" to fields.albumArtist,
            "TCON" to fields.genre,
            (if (version == 4) "TDRC" else "TYER") to fields.year,
            "TRCK" to fields.trackNumber,
            "TCOM" to fields.composer
        )
        val frames = ArrayList<RawFrame>(values.size)
        for ((id, value) in values) {
            if (value.isNotBlank()) frames.add(RawFrame(id, encodeTextFrame(value)))
        }
        return frames
    }

    private fun decodeTextFrame(data: ByteArray): String {
        if (data.isEmpty()) return ""
        val textBytes = data.copyOfRange(1, data.size)
        val charset = when (data.u8At(0)) {
            0 -> Charsets.ISO_8859_1
            1 -> Charsets.UTF_16
            2 -> Charsets.UTF_16BE
            else -> Charsets.UTF_8
        }
        var text = String(textBytes, charset)
        while (text.isNotEmpty() && text.last() == '\u0000') text = text.substring(0, text.length - 1)
        return text
    }

    private fun encodeTextFrame(value: String): ByteArray {
        val text = value.toByteArray(Charsets.UTF_8)
        val out = ByteArray(text.size + 1)
        out[0] = 3 // UTF-8
        System.arraycopy(text, 0, out, 1, text.size)
        return out
    }

    // ---- synchronisation ----

    private fun needsUnsync(body: ByteArray): Boolean {
        for (i in body.indices) {
            if (body.u8At(i) == 0xFF) {
                if (i == body.size - 1) return true
                if (body.u8At(i + 1) and 0xE0 == 0xE0) return true
            }
        }
        return false
    }

    private fun unsync(body: ByteArray): ByteArray {
        val out = ArrayList<Byte>(body.size + 16)
        for (i in body.indices) {
            val b = body.u8At(i)
            out.add(body[i])
            if (b == 0xFF && (i == body.size - 1 || body.u8At(i + 1) >= 0xE0)) out.add(0)
        }
        return out.toByteArray()
    }

    private fun deUnsync(body: ByteArray): ByteArray {
        val out = ArrayList<Byte>(body.size)
        var i = 0
        while (i < body.size) {
            out.add(body[i])
            if (body.u8At(i) == 0xFF && i + 1 < body.size && body.u8At(i + 1) == 0) {
                i += 2 // drop the stuffed zero
            } else {
                i += 1
            }
        }
        return out.toByteArray()
    }

    // ---- syncsafe integers ----

    internal fun syncsafeDecode(bytes: ByteArray, at: Int): Int =
        (bytes.u8At(at) shl 21) or (bytes.u8At(at + 1) shl 14) or (bytes.u8At(at + 2) shl 7) or bytes.u8At(at + 3)

    internal fun syncsafeEncode(value: Int): ByteArray = byteArrayOf(
        (value ushr 21 and 0x7F).toByte(),
        (value ushr 14 and 0x7F).toByte(),
        (value ushr 7 and 0x7F).toByte(),
        (value and 0x7F).toByte()
    )

    // ---- ID3v1 ----

    private fun readV1Only(file: File): TagFields {
        val v1 = readV1Record(file) ?: return TagFields.EMPTY
        return TagFields(
            title = v1Latin1(v1, 3, 30),
            artist = v1Latin1(v1, 33, 30),
            album = v1Latin1(v1, 63, 30),
            year = v1Latin1(v1, 93, 4),
            trackNumber = if (v1.u8At(125) == 0 && v1.u8At(126) != 0) v1.u8At(126).toString() else ""
        )
    }

    private fun readV1Record(file: File): ByteArray? {
        if (file.length() < 128) return null
        val tail = TagFileIo.readRange(file, file.length() - 128, 128)
        if (tail.size < 128) return null
        if (tail.u8At(0) != 'T'.code || tail.u8At(1) != 'A'.code || tail.u8At(2) != 'G'.code) return null
        return tail
    }

    private fun v1Latin1(record: ByteArray, at: Int, len: Int): String {
        var end = at + len
        while (end > at && (record[end - 1] == 0.toByte() || record[end - 1] == ' '.code.toByte())) end--
        return String(record, at, end - at, Charsets.ISO_8859_1)
    }

    /** Rewrites the managed fields of an existing v1 record in place, keeping its comment and genre. */
    private fun writeV1(file: File, fields: TagFields) {
        val record = readV1Record(file) ?: return
        copyLatin1(fields.title, record, 3, 30)
        copyLatin1(fields.artist, record, 33, 30)
        copyLatin1(fields.album, record, 63, 30)
        copyLatin1(fields.year, record, 93, 4)
        val track = fields.trackNumber.substringBefore('/').trim().toIntOrNull()
        if (record.u8At(125) == 0 && record.u8At(126) != 0 && track != null) {
            record[126] = (track and 0xFF).toByte()
        }
        TagFileIo.writeRangeInPlace(file, file.length() - 128, record)
    }

    private fun copyLatin1(value: String, into: ByteArray, at: Int, len: Int) {
        for (i in 0 until len) into[at + i] = 0
        var i = 0
        for (ch in value) {
            if (i >= len) break
            val code = ch.code
            into[at + i] = (if (code < 256) code else '?'.code).toByte()
            i++
        }
    }
}
