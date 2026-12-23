package com.featherw8.player.audio.tags

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class Mp4TagsTest {
    @Rule
    @JvmField
    val tmp = TemporaryFolder()

    // ---- build helpers (kept independent of the code under test) ----

    private fun box(type: String, payload: ByteArray): ByteArray {
        val out = ByteArray(8 + payload.size)
        System.arraycopy(int32Be(8 + payload.size), 0, out, 0, 4)
        System.arraycopy(type.toByteArray(Charsets.ISO_8859_1), 0, out, 4, 4)
        System.arraycopy(payload, 0, out, 8, payload.size)
        return out
    }

    private fun textItem(type: String, text: String): ByteArray =
        box(type, box("data", int32Be(1) + ByteArray(4) + text.toByteArray(Charsets.UTF_8)))

    private fun covrItem(): ByteArray =
        box("covr", box("data", int32Be(13) + ByteArray(4) + "jpegbytes".toByteArray()))

    private fun trknItem(number: Int, total: Int): ByteArray {
        val content = ByteArray(8)
        content[2] = (number ushr 8).toByte(); content[3] = number.toByte()
        content[4] = (total ushr 8).toByte(); content[5] = total.toByte()
        return box("trkn", box("data", int32Be(0) + ByteArray(4) + content))
    }

    private fun stcoBox(): ByteArray {
        val payload = int32Be(0) + int32Be(2) + int32Be(0) + int32Be(0) // entries patched below
        return box("stco", payload)
    }

    private fun trakWithStco(): ByteArray = box("trak", box("mdia", box("minf", box("stbl", stcoBox()))))

    private fun buildMp4(moovFirst: Boolean, withIlst: Boolean): ByteArray {
        val ilstPayload = textItem("\u00A9nam", "Old") + textItem("\u00A9ART", "Old Artist") +
            textItem("\u00A9gen", "Rock") + trknItem(4, 10) + covrItem()
        val udtaPayload = if (withIlst) {
            box("udta", box("meta", int32Be(0) + box("hdlr", ByteArray(25)) + box("ilst", ilstPayload)))
        } else {
            ByteArray(0)
        }
        val moov = box("moov", trakWithStco() + udtaPayload)
        val mdat = box("mdat", "AUDIOAUDIO".toByteArray())
        val bytes = if (moovFirst) moov + mdat else mdat + moov
        // Point the chunk offsets at the mdat payload (two chunks, five bytes apart).
        val mdatPayload = if (moovFirst) moov.size + 8L else 8L
        patchStco(bytes, listOf(mdatPayload, mdatPayload + 5))
        return bytes
    }

    private fun indexOfBytes(hay: ByteArray, needle: ByteArray): Int {
        outer@ for (i in 0..hay.size - needle.size) {
            for (j in needle.indices) if (hay[i + j] != needle[j]) continue@outer
            return i
        }
        return -1
    }

    private fun patchStco(bytes: ByteArray, entries: List<Long>) {
        val idx = indexOfBytes(bytes, "stco".toByteArray())
        assertTrue(idx >= 0)
        entries.forEachIndexed { i, value ->
            System.arraycopy(int32Be(value.toInt()), 0, bytes, idx + 12 + i * 4, 4)
        }
    }

    private fun stcoEntries(bytes: ByteArray): List<Long> {
        val idx = indexOfBytes(bytes, "stco".toByteArray())
        assertTrue(idx >= 0)
        val count = bytes.u32BeAt(idx + 8).toInt()
        return (0 until count).map { bytes.u32BeAt(idx + 12 + it * 4) }
    }

    private fun mp4File(bytes: ByteArray): File {
        val file = tmp.newFile("track.m4a")
        file.writeBytes(bytes)
        return file
    }

    // ---- tests ----

    @Test
    fun readsItems() {
        val file = mp4File(buildMp4(moovFirst = true, withIlst = true))
        val read = Mp4Tags.read(file)
        assertEquals("Old", read.title)
        assertEquals("Old Artist", read.artist)
        assertEquals("Rock", read.genre)
        assertEquals("4/10", read.trackNumber)
    }

    @Test
    fun writeReplacesItemsPreservesCovrAndShiftsStco() {
        val bytes = buildMp4(moovFirst = true, withIlst = true)
        val file = mp4File(bytes)
        val oldEntries = stcoEntries(bytes)
        val oldLength = file.length()
        val fields = TagFields("Новая", "Артист", "Альбом", "Альбомист", "Jazz", "2024", "3/12", "Композитор")
        Mp4Tags.write(file, fields)
        assertEquals(fields, Mp4Tags.read(file))
        assertTrue(file.readBytes().containsBytes("jpegbytes".toByteArray()))
        val delta = file.length() - oldLength
        val newEntries = stcoEntries(file.readBytes())
        assertEquals(oldEntries.map { it + delta }, newEntries)
    }

    @Test
    fun mdatBeforeMoovKeepsOffsets() {
        val bytes = buildMp4(moovFirst = false, withIlst = true)
        val file = mp4File(bytes)
        val oldEntries = stcoEntries(bytes)
        Mp4Tags.write(file, TagFields(title = "Changed"))
        assertEquals(oldEntries, stcoEntries(file.readBytes()))
        assertEquals("Changed", Mp4Tags.read(file).title)
    }

    @Test
    fun createsMissingChain() {
        val file = mp4File(buildMp4(moovFirst = true, withIlst = false))
        assertEquals(TagFields.EMPTY, Mp4Tags.read(file))
        val fields = TagFields(title = "Новая", artist = "Кто-то", trackNumber = "1")
        Mp4Tags.write(file, fields)
        assertEquals(fields, Mp4Tags.read(file))
    }

    @Test
    fun clearingFieldDropsItem() {
        val file = mp4File(buildMp4(moovFirst = true, withIlst = true))
        Mp4Tags.write(file, TagFields(title = "New"))
        val read = Mp4Tags.read(file)
        assertEquals("New", read.title)
        assertEquals("", read.artist)
        assertEquals("", read.genre)
        assertTrue(file.readBytes().containsBytes("jpegbytes".toByteArray()))
    }

    private fun ByteArray.containsBytes(part: ByteArray): Boolean = indexOfBytes(this, part) >= 0
}
