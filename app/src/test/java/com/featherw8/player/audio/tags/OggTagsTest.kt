package com.featherw8.player.audio.tags

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class OggTagsTest {
    @Rule
    @JvmField
    val tmp = TemporaryFolder()

    private val serial = 0x12345678

    // ---- build helpers ----

    private fun commentPacket(vendor: String, comments: List<String>): ByteArray {
        val vendorBytes = vendor.toByteArray(Charsets.UTF_8)
        val entries = comments.map { it.toByteArray(Charsets.UTF_8) }
        var size = 8 + 4 + vendorBytes.size + 4
        for (e in entries) size += 4 + e.size
        val payload = ByteArray(size)
        payload[0] = 0x03
        "vorbis".toByteArray(Charsets.US_ASCII).copyInto(payload, 1)
        var at = 7
        System.arraycopy(int32Le(vendorBytes.size), 0, payload, at, 4); at += 4
        System.arraycopy(vendorBytes, 0, payload, at, vendorBytes.size); at += vendorBytes.size
        System.arraycopy(int32Le(entries.size), 0, payload, at, 4); at += 4
        for (e in entries) {
            System.arraycopy(int32Le(e.size), 0, payload, at, 4); at += 4
            System.arraycopy(e, 0, payload, at, e.size); at += e.size
        }
        return payload
    }

    private fun lacingOf(packet: ByteArray): List<Int> {
        val segs = ArrayList<Int>()
        var off = 0
        while (off < packet.size) {
            val take = minOf(255, packet.size - off)
            segs.add(take)
            off += take
        }
        if (segs.isEmpty() || segs[segs.size - 1] == 255) segs.add(0)
        return segs
    }

    /** One page carrying a slice of lacing segments and the matching data bytes. */
    private fun pageSegs(headerType: Int, granule: Long, seq: Int, segs: List<Int>, data: ByteArray): ByteArray {
        val dataList = ArrayList<Byte>(data.size)
        for (b in data) dataList.add(b)
        return OggTags.renderPage(headerType, granule, serial, seq, segs, dataList)
    }

    /** One page carrying whole packets (no packet continues past the page). */
    private fun page(headerType: Int, granule: Long, seq: Int, packets: List<ByteArray>): ByteArray {
        val segs = ArrayList<Int>()
        val data = ArrayList<Byte>()
        for (p in packets) {
            segs.addAll(lacingOf(p))
            for (b in p) data.add(b)
        }
        return OggTags.renderPage(headerType, granule, serial, seq, segs, data)
    }

    private fun ident() = byteArrayOf(1) + "vorbis".toByteArray(Charsets.US_ASCII) + ByteArray(16)
    private fun setup() = byteArrayOf(5) + "vorbis".toByteArray(Charsets.US_ASCII) + "setup".toByteArray()
    private fun audio(tag: String) = byteArrayOf(0) + tag.toByteArray()

    private fun standardStream(comment: ByteArray): ByteArray {
        val pages = listOf(
            page(0x02, 0L, 0, listOf(ident())),
            page(0, 0L, 1, listOf(comment, setup())),
            page(0, 1000L, 2, listOf(audio("audio1"), audio("audio2"))),
            page(0x04, 2000L, 3, listOf(audio("audio3")))
        )
        return pages.fold(ByteArray(0)) { acc, p -> acc + p }
    }

    private fun streamFile(bytes: ByteArray, name: String = "track.ogg"): File {
        val file = tmp.newFile(name)
        file.writeBytes(bytes)
        return file
    }

    // ---- assertions ----

    private class TestPage(val seq: Int, val bytes: ByteArray)

    private fun parseTestPages(bytes: ByteArray): List<TestPage> {
        val pages = ArrayList<TestPage>()
        var at = 0
        while (at + 27 <= bytes.size) {
            assertEquals('O'.code, bytes[at].toInt() and 0xFF)
            val segCount = bytes[at + 26].toInt() and 0xFF
            var dataLen = 0
            for (i in 0 until segCount) dataLen += bytes[at + 27 + i].toInt() and 0xFF
            val size = 27 + segCount + dataLen
            val pageBytes = bytes.copyOfRange(at, at + size)
            val seq = ((bytes[at + 18].toInt() and 0xFF) or ((bytes[at + 19].toInt() and 0xFF) shl 8) or
                ((bytes[at + 20].toInt() and 0xFF) shl 16) or ((bytes[at + 21].toInt() and 0xFF) shl 24))
            pages.add(TestPage(seq, pageBytes))
            at += size
        }
        return pages
    }

    private fun assertStreamValid(bytes: ByteArray) {
        val pages = parseTestPages(bytes)
        assertTrue(pages.isNotEmpty())
        pages.forEachIndexed { index, page ->
            val copy = page.bytes.copyOf()
            OggTags.fixPageCrc(copy)
            assertArrayEquals("page $index CRC", page.bytes, copy)
        }
        for (i in 1 until pages.size) {
            assertEquals("sequence at page $i", pages[i - 1].seq + 1, pages[i].seq)
        }
    }

    private fun ByteArray.containsBytes(part: ByteArray): Boolean {
        if (part.isEmpty() || part.size > this.size) return false
        outer@ for (i in 0..this.size - part.size) {
            for (j in part.indices) if (this[i + j] != part[j]) continue@outer
            return true
        }
        return false
    }

    // ---- tests ----

    @Test
    fun roundTripsAllFields() {
        val file = streamFile(standardStream(commentPacket("vendor", listOf("TITLE=Old"))))
        val fields = TagFields("Песня", "Артист", "Альбом", "Альбомист", "Techno", "2024", "3/12", "Композитор")
        OggTags.write(file, fields)
        assertEquals(fields, OggTags.read(file))
        assertStreamValid(file.readBytes())
    }

    @Test
    fun fastPathKeepsFileSizeAndTailPages() {
        val file = streamFile(standardStream(commentPacket("vendor", listOf("TITLE=Old title", "ARTIST=Old artist"))))
        val before = file.length()
        OggTags.write(file, TagFields(title = "New"))
        assertEquals(before, file.length())
        assertEquals("New", OggTags.read(file).title)
        val bytes = file.readBytes()
        assertStreamValid(bytes)
        assertTrue(bytes.containsBytes("audio3".toByteArray()))
    }

    @Test
    fun generalPathBumpsFollowingSequenceNumbers() {
        // The ~70 KB comment packet spans pages 1-2 (255 + 20 lacing segments); the setup and audio
        // packets live on later pages. Growing the comment past ~130 KB forces more span pages, and
        // every later page must shift its sequence number and get a fresh CRC.
        val comment = commentPacket("v".repeat(70_000), listOf("TITLE=Old"))
        val segs = lacingOf(comment)
        val firstData = segs.subList(0, 255).sum()
        val p1 = pageSegs(0, 0L, 1, segs.subList(0, 255), comment.copyOfRange(0, firstData))
        val p2 = pageSegs(0x01, 0L, 2, segs.subList(255, segs.size), comment.copyOfRange(firstData, comment.size))
        val p3 = page(0, 0L, 3, listOf(setup()))
        val p4 = page(0, 1000L, 4, listOf(audio("audio1"), audio("audio2")))
        val p5 = page(0x04, 2000L, 5, listOf(audio("audio3")))
        val stream = listOf(page(0x02, 0L, 0, listOf(ident())), p1, p2, p3, p4, p5)
            .fold(ByteArray(0)) { acc, p -> acc + p }
        val file = streamFile(stream, "big.ogg")
        val pagesBefore = parseTestPages(file.readBytes()).size

        OggTags.write(file, TagFields(title = "z".repeat(140_000)))
        assertEquals("z".repeat(140_000), OggTags.read(file).title)
        val bytes = file.readBytes()
        assertStreamValid(bytes)
        assertTrue(parseTestPages(bytes).size > pagesBefore)
        assertTrue(bytes.containsBytes("audio3".toByteArray()))
    }

    @Test
    fun opusTagsRoundTrip() {
        val head = "OpusHead".toByteArray() + ByteArray(11)
        val commentsBlock = commentPacket("vendor", listOf("TITLE=Old")).let { it.copyOfRange(7, it.size) }
        val tags = "OpusTags".toByteArray() + commentsBlock
        val stream = listOf(
            page(0x02, 0L, 0, listOf(head)),
            page(0, 0L, 1, listOf(tags)),
            page(0x04, 960L, 2, listOf(byteArrayOf(1, 2) + "opusaudio".toByteArray()))
        ).fold(ByteArray(0)) { acc, p -> acc + p }
        val file = streamFile(stream, "track.opus")
        val fields = TagFields(title = "Новая", artist = "Кто-то")
        OggTags.write(file, fields)
        assertEquals(fields, OggTags.read(file))
        assertStreamValid(file.readBytes())
    }

    @Test
    fun keepsCustomComments() {
        val file = streamFile(standardStream(commentPacket("vendor", listOf("TITLE=Old", "MOOD=party"))))
        OggTags.write(file, TagFields(title = "New"))
        assertTrue(file.readBytes().containsBytes("MOOD=party".toByteArray()))
    }
}
