package com.featherw8.player.audio.tags

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class Id3v2TagsTest {
    @Rule
    @JvmField
    val tmp = TemporaryFolder()

    private val audio = byteArrayOf(0xFF.toByte(), 0xFB.toByte(), 0x10, 0x20, 0x30, 0x40)

    private fun frame(id: String, payload: ByteArray): ByteArray {
        val out = ByteArray(10 + payload.size)
        System.arraycopy(id.toByteArray(Charsets.US_ASCII), 0, out, 0, 4)
        System.arraycopy(Id3v2Tags.syncsafeEncode(payload.size), 0, out, 4, 4)
        System.arraycopy(payload, 0, out, 10, payload.size)
        return out
    }

    private fun textFrame(id: String, text: String): ByteArray =
        frame(id, byteArrayOf(3) + text.toByteArray(Charsets.UTF_8))

    private fun tag23(frames: List<ByteArray>, padding: Int = 0, unsync: Boolean = false): ByteArray {
        val body = frames.fold(ByteArray(0)) { acc, f -> acc + f } + ByteArray(padding)
        val out = ByteArray(10 + body.size)
        out[0] = 'I'.code.toByte(); out[1] = 'D'.code.toByte(); out[2] = '3'.code.toByte()
        out[3] = 3
        out[4] = 0
        out[5] = if (unsync) 0x80.toByte() else 0.toByte()
        System.arraycopy(Id3v2Tags.syncsafeEncode(body.size), 0, out, 6, 4)
        System.arraycopy(body, 0, out, 10, body.size)
        return out
    }

    private fun tag24(frames: List<ByteArray>, padding: Int = 0): ByteArray {
        val out = tag23(frames, padding)
        out[3] = 4
        return out
    }

    private fun audioFile(bytes: ByteArray, name: String = "track.mp3"): File {
        val file = tmp.newFile(name)
        file.writeBytes(bytes)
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
    fun roundTripsAllFields() {
        val file = audioFile(audio)
        val fields = TagFields("Песня", "Артист", "Альбом", "Альбомист", "Rock", "2024", "3/12", "Композитор")
        Id3v2Tags.write(file, fields)
        assertEquals(fields, Id3v2Tags.read(file))
        assertTrue(file.readBytes().containsBytes(audio))
    }

    @Test
    fun keepsUnknownFramesAndDropsReplacedOnes() {
        val apic = frame("APIC", byteArrayOf(0, 3) + "img/png".toByteArray() + byteArrayOf(0, 1, 2, 3))
        val txxx = textFrame("TXXX", "custom value")
        val file = audioFile(tag23(listOf(textFrame("TIT2", "Old"), apic, txxx)) + audio)
        Id3v2Tags.write(file, TagFields(title = "New", artist = "Someone"))
        val bytes = file.readBytes()
        assertTrue(bytes.containsBytes(apic))
        assertTrue(bytes.containsBytes(txxx))
        val read = Id3v2Tags.read(file)
        assertEquals("New", read.title)
        assertEquals("Someone", read.artist)
    }

    @Test
    fun longValuesRoundTripOnV24() {
        // A frame larger than 127 bytes proves syncsafe frame sizes on both parse and render.
        val long = "щ" .repeat(200)
        val file = audioFile(tag24(listOf(textFrame("TIT2", "Old"))) + audio)
        Id3v2Tags.write(file, TagFields(title = long, year = "2025"))
        val read = Id3v2Tags.read(file)
        assertEquals(long, read.title)
        assertEquals("2025", read.year)
        assertEquals(4, file.readBytes()[3].toInt())
    }

    @Test
    fun inPlaceWriteKeepsFileSize() {
        val file = audioFile(tag23(listOf(textFrame("TIT2", "Old title here"), textFrame("TPE1", "Old artist")), padding = 200) + audio)
        val before = file.length()
        Id3v2Tags.write(file, TagFields(title = "New"))
        assertEquals(before, file.length())
        assertTrue(file.readBytes().containsBytes(audio))
        assertEquals("New", Id3v2Tags.read(file).title)
    }

    @Test
    fun growthRewritesFileKeepingAudio() {
        val file = audioFile(tag23(listOf(textFrame("TIT2", "x"))) + audio)
        val long = "y".repeat(500)
        Id3v2Tags.write(file, TagFields(title = long))
        assertEquals(long, Id3v2Tags.read(file).title)
        assertTrue(file.readBytes().containsBytes(audio))
    }

    @Test
    fun updatesId3v1RecordInPlace() {
        val v1 = ByteArray(128)
        v1[0] = 'T'.code.toByte(); v1[1] = 'A'.code.toByte(); v1[2] = 'G'.code.toByte()
        "Old".toByteArray(Charsets.ISO_8859_1).copyInto(v1, 3)
        "keep me".toByteArray(Charsets.ISO_8859_1).copyInto(v1, 97)
        v1[125] = 0
        v1[126] = 7
        v1[127] = 12
        val file = audioFile(audio + v1)
        Id3v2Tags.write(file, TagFields(title = "Новое", artist = "A", trackNumber = "9"))
        val tail = file.readBytes().let { it.copyOfRange(it.size - 128, it.size) }
        assertEquals("TAG", String(tail, 0, 3, Charsets.ISO_8859_1))
        // Latin-1 has no Cyrillic, so the v1 title degrades to question marks while v2 keeps it intact.
        assertEquals("?????", String(tail, 3, 5, Charsets.ISO_8859_1))
        assertEquals("A", String(tail, 33, 1, Charsets.ISO_8859_1))
        assertEquals("keep me", String(tail, 97, 7, Charsets.ISO_8859_1))
        assertEquals(9, tail[126].toInt())
        assertEquals(12, tail[127].toInt())
        assertEquals("Новое", Id3v2Tags.read(file).title)
    }

    @Test
    fun readsUnsyncTags() {
        // TIT2 with Latin-1 "AÿàB": the FF E0 pair is stored stuffed as FF 00 E0 in the tag body.
        val payload = byteArrayOf(0, 'A'.code.toByte(), 0xFF.toByte(), 0xE0.toByte(), 'B'.code.toByte())
        val body = frame("TIT2", payload)
        val stuffed = body.mapIndexed { i, b ->
            if (b == 0xFF.toByte() && i + 1 < body.size && body[i + 1].toInt() and 0xFF >= 0xE0) {
                listOf(b, 0.toByte())
            } else {
                listOf(b)
            }
        }.flatten().toByteArray()
        val out = ByteArray(10 + stuffed.size)
        out[0] = 'I'.code.toByte(); out[1] = 'D'.code.toByte(); out[2] = '3'.code.toByte()
        out[3] = 3
        out[5] = 0x80.toByte()
        System.arraycopy(Id3v2Tags.syncsafeEncode(stuffed.size), 0, out, 6, 4)
        System.arraycopy(stuffed, 0, out, 10, stuffed.size)
        val file = audioFile(out + audio)
        assertEquals("A\u00FF\u00E0B", Id3v2Tags.read(file).title)
    }

    @Test
    fun clearingFieldRemovesItsFrame() {
        val file = audioFile(tag23(listOf(textFrame("TIT2", "Old"), textFrame("TPE1", "Artist"))) + audio)
        Id3v2Tags.write(file, TagFields(title = "New"))
        val read = Id3v2Tags.read(file)
        assertEquals("New", read.title)
        assertEquals("", read.artist)
    }
}
