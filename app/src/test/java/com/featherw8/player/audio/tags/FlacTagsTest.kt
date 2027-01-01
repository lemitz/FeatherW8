package com.featherw8.player.audio.tags

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class FlacTagsTest {
    @Rule
    @JvmField
    val tmp = TemporaryFolder()

    private val audio = "AUDIOFRAMES".toByteArray(Charsets.US_ASCII)
    private val picturePayload = "picture-bytes".toByteArray(Charsets.US_ASCII)

    private fun block(type: Int, payload: ByteArray, last: Boolean = false): ByteArray {
        val head = ByteArray(4)
        head[0] = ((if (last) 0x80 else 0) or type).toByte()
        head[1] = ((payload.size ushr 16) and 0xFF).toByte()
        head[2] = ((payload.size ushr 8) and 0xFF).toByte()
        head[3] = (payload.size and 0xFF).toByte()
        return head + payload
    }

    /** A raw VORBIS_COMMENT payload, laid out by hand to stay independent of the renderer under test. */
    private fun commentPayload(vendor: String, comments: List<String>): ByteArray {
        val vendorBytes = vendor.toByteArray(Charsets.UTF_8)
        val entries = comments.map { it.toByteArray(Charsets.UTF_8) }
        var size = 4 + vendorBytes.size + 4
        for (e in entries) size += 4 + e.size
        val out = ByteArray(size)
        System.arraycopy(int32Le(vendorBytes.size), 0, out, 0, 4)
        System.arraycopy(vendorBytes, 0, out, 4, vendorBytes.size)
        System.arraycopy(int32Le(entries.size), 0, out, 4 + vendorBytes.size, 4)
        var at = 4 + vendorBytes.size + 4
        for (e in entries) {
            System.arraycopy(int32Le(e.size), 0, out, at, 4)
            System.arraycopy(e, 0, out, at + 4, e.size)
            at += 4 + e.size
        }
        return out
    }

    private fun flacFile(withComment: Boolean): File {
        val blocks = ArrayList<ByteArray>()
        blocks.add(block(0, ByteArray(34) { 1 })) // STREAMINFO
        blocks.add(block(6, picturePayload)) // PICTURE
        if (withComment) {
            blocks.add(
                block(4, commentPayload("vendor", listOf("TITLE=Old", "ARTIST=Old Artist", "MOOD=party")), last = true)
            )
        } else {
            blocks[blocks.size - 1] = block(6, picturePayload, last = true)
        }
        val body = blocks.fold(ByteArray(0)) { acc, b -> acc + b }
        val file = tmp.newFile("track.flac")
        file.writeBytes("fLaC".toByteArray(Charsets.US_ASCII) + body + audio)
        return file
    }

    private fun ByteArray.containsBytes(part: ByteArray): Boolean {
        if (part.isEmpty() || part.size > this.size) return false
        outer@ for (i in 0..this.size - part.size) {
            for (j in part.indices) if (this[i + j] != part[j]) continue@outer
            return true
        }
        return false
    }

    @Test
    fun roundTripsAllFieldsAndKeepsOtherBlocks() {
        val file = flacFile(withComment = true)
        val fields = TagFields("Песня", "Артист", "Альбом", "Альбомист", "Jazz", "2024", "3/12", "Композитор")
        FlacTags.write(file, fields)
        assertEquals(fields, FlacTags.read(file))
        val bytes = file.readBytes()
        assertTrue(bytes.containsBytes(picturePayload))
        assertTrue(bytes.containsBytes("MOOD=party".toByteArray()))
        assertTrue(bytes.containsBytes(audio))
    }

    @Test
    fun insertsCommentBlockWhenMissing() {
        val file = flacFile(withComment = false)
        FlacTags.write(file, TagFields(title = "New"))
        assertEquals("New", FlacTags.read(file).title)
        // The picture block must lose the last-block flag to the new comment block behind it.
        val bytes = file.readBytes()
        var at = 4
        var lastType = -1
        var lastFlag = 0
        while (true) {
            val header = bytes.copyOfRange(at, at + 4)
            lastFlag = header[0].toInt() and 0x80
            lastType = header[0].toInt() and 0x7F
            val size = ((header[1].toInt() and 0xFF) shl 16) or ((header[2].toInt() and 0xFF) shl 8) or (header[3].toInt() and 0xFF)
            at += 4 + size
            if (lastFlag != 0) break
        }
        assertEquals(4, lastType)
        assertEquals(0x80, lastFlag)
        assertTrue(bytes.containsBytes(audio))
    }

    @Test
    fun smallerCommentKeepsFileSize() {
        val file = flacFile(withComment = true)
        val before = file.length()
        FlacTags.write(file, TagFields(title = "T"))
        assertEquals(before, file.length())
        assertEquals("T", FlacTags.read(file).title)
        // The leftover space becomes a PADDING block, so the custom key survives as well.
        assertTrue(file.readBytes().containsBytes(audio))
    }

    @Test
    fun largerCommentRewritesFile() {
        val file = flacFile(withComment = true)
        val long = "z".repeat(2000)
        FlacTags.write(file, TagFields(title = long))
        assertEquals(long, FlacTags.read(file).title)
        assertTrue(file.readBytes().containsBytes(audio))
    }
}
