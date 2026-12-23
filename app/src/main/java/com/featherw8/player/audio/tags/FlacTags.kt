package com.featherw8.player.audio.tags

import java.io.File

/**
 * FLAC metadata: "fLaC" followed by a chain of blocks
 * (`[lastFlag<<7 | type] [24-bit big-endian length] [payload]`) and then the audio frames.
 * Only the VORBIS_COMMENT block (type 4) is rebuilt; STREAMINFO, PICTURE, SEEKTABLE and any
 * other block survive byte for byte, and the block that ends up last keeps the last-block flag.
 */
internal object FlacTags {

    private const val TYPE_VORBIS_COMMENT = 4

    private class Block(val type: Int, val payload: ByteArray)

    fun read(file: File): TagFields {
        val region = readMetadata(file) ?: return TagFields.EMPTY
        val comment = region.second.firstOrNull { it.type == TYPE_VORBIS_COMMENT }?.payload
            ?: return TagFields.EMPTY
        return VorbisComments.readFields(VorbisComments.parse(comment))
    }

    fun write(file: File, fields: TagFields) {
        val (blocks, regionEnd) = readMetadata(file) ?: throw IllegalStateException("not a FLAC file")
        val old = blocks.firstOrNull { it.type == TYPE_VORBIS_COMMENT }?.payload
        val parsed = old?.let { VorbisComments.parse(it) } ?: VorbisComments.CommentBlock("FeatherW8", emptyList())
        val (managed, kept) = VorbisComments.splitForWrite(parsed, fields)
        val newComment = VorbisComments.render(parsed.vendor.ifBlank { "FeatherW8" }, managed, kept)

        val rebuilt = ArrayList<Block>(blocks.size + 1)
        var commentPlaced = false
        for (block in blocks) {
            if (block.type == TYPE_VORBIS_COMMENT) {
                rebuilt.add(Block(TYPE_VORBIS_COMMENT, newComment))
                commentPlaced = true
            } else {
                rebuilt.add(block)
            }
        }
        if (!commentPlaced) rebuilt.add(Block(TYPE_VORBIS_COMMENT, newComment))

        val out = ArrayList<Byte>(4096)
        for (b in "fLaC".toByteArray(Charsets.US_ASCII)) out.add(b)
        rebuilt.forEachIndexed { index, block ->
            val last = index == rebuilt.size - 1
            out.add(((if (last) 0x80 else 0) or (block.type and 0x7F)).toByte())
            out.add(((block.payload.size ushr 16) and 0xFF).toByte())
            out.add(((block.payload.size ushr 8) and 0xFF).toByte())
            out.add((block.payload.size and 0xFF).toByte())
            for (b in block.payload) out.add(b)
        }
        val bytes = out.toByteArray()
        val gap = regionEnd - bytes.size
        when {
            gap == 0 -> TagFileIo.writeRangeInPlace(file, 0, bytes)
            // Keep the audio frames exactly where they are and spend the leftover on a PADDING block.
            gap >= 4 -> TagFileIo.writeRangeInPlace(file, 0, padOut(bytes, regionEnd))
            else -> TagFileIo.replaceRegion(file, 0, regionEnd.toLong(), bytes)
        }
    }

    /** Turns a too-short metadata region into an exactly-sized one by appending a PADDING block. */
    private fun padOut(bytes: ByteArray, target: Int): ByteArray {
        val out = ArrayList<Byte>(target)
        for (b in bytes) out.add(b)
        // Un-set the last-block flag on the block that used to be last...
        val headerStart = findLastBlockHeader(out, bytes.size)
        out[headerStart] = (out[headerStart].toInt() and 0x7F).toByte()
        // ...and append a fresh PADDING block (type 1) sized to make the region exactly [target].
        out.add(0x81.toByte())
        val payload = target - out.size - 3
        if (payload < 0) error("padding would overflow")
        out.add(((payload ushr 16) and 0xFF).toByte())
        out.add(((payload ushr 8) and 0xFF).toByte())
        out.add((payload and 0xFF).toByte())
        for (i in 0 until payload) out.add(0)
        return out.toByteArray()
    }

    /** Offset of the header of the last metadata block inside the rendered bytes. */
    private fun findLastBlockHeader(out: ArrayList<Byte>, limit: Int): Int {
        var at = 4
        var header = at
        while (at < limit) {
            header = at
            val size = (out.u8(at) shl 16) or (out.u8(at + 1) shl 8) or out.u8(at + 2)
            at += 4 + size
        }
        return header
    }

    private fun ArrayList<Byte>.u8(index: Int): Int = this[index].toInt() and 0xFF

    /** The metadata block list and the offset where the audio frames begin. */
    private fun readMetadata(file: File): Pair<List<Block>, Int>? {
        val head = TagFileIo.readRange(file, 0, 8)
        if (head.size < 8 || String(head, 0, 4, Charsets.US_ASCII) != "fLaC") return null
        val blocks = ArrayList<Block>()
        var at = 4
        while (true) {
            val header = TagFileIo.readRange(file, at.toLong(), 4)
            if (header.size < 4) return null
            val last = header.u8At(0) and 0x80 != 0
            val type = header.u8At(0) and 0x7F
            val size = (header.u8At(1) shl 16) or (header.u8At(2) shl 8) or header.u8At(3)
            val payload = TagFileIo.readRange(file, (at + 4).toLong(), size)
            if (payload.size < size) return null
            blocks.add(Block(type, payload))
            at += 4 + size
            if (last) break
            if (blocks.size > 64) return null // absurd chain; refuse rather than loop
        }
        return blocks to at
    }
}
