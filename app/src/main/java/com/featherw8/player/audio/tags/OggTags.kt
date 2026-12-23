package com.featherw8.player.audio.tags

import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * Ogg Vorbis / Opus tag editing.
 *
 * The comment header ("0x03vorbis" + Vorbis comments, or "OpusTags" + the same) lives in one of
 * the first pages of the stream. Two write paths:
 *
 * - Fast path: the rebuilt comment packet is padded (the Vorbis vendor string is free-form) to the
 *   original packet's exact size, so every packet keeps its length and the original page layout
 *   stays valid. The span's pages are re-rendered with the same segment tables and only the
 *   comment bytes change; the pages are then written in place with fresh CRCs.
 * - General path: when the comment grows past its old packet, the span is re-laced into pages from
 *   scratch and every later page of the same logical stream gets its sequence number shifted and
 *   its CRC recomputed, streaming the file through a temp copy.
 *
 * The span covers all pages holding the comment packet, extended to clean packet boundaries in
 * both directions, so pages outside it never need their layout touched.
 */
internal object OggTags {

    private const val PAGE_HEADER = 27
    private const val MAX_PREFIX = 8 shl 20

    private val VORBIS_MAGIC = byteArrayOf(0x03) + "vorbis".toByteArray(Charsets.US_ASCII)
    private val OPUS_MAGIC = "OpusTags".toByteArray(Charsets.US_ASCII)

    private class Page(
        val offset: Int,
        val size: Int,
        val headerType: Int,
        val granulePos: Long,
        val serial: Int,
        val seq: Int,
        val segments: IntArray
    ) {
        val dataStart: Int get() = offset + PAGE_HEADER + segments.size
        val continuesInto: Boolean get() = segments.isNotEmpty() && segments[segments.size - 1] == 255
        val startsContinued: Boolean get() = headerType and 0x01 != 0
    }

    fun read(file: File): TagFields {
        val buf = readPrefix(file)
        val found = findComment(buf) ?: return TagFields.EMPTY
        val payload = found.packet.copyOfRange(found.magic.size, found.packet.size)
        return VorbisComments.readFields(VorbisComments.parse(payload))
    }

    fun write(file: File, fields: TagFields) {
        val buf = readPrefix(file)
        val found = findComment(buf) ?: throw IllegalStateException("no Vorbis comments found")
        val payload = found.packet.copyOfRange(found.magic.size, found.packet.size)
        val parsed = VorbisComments.parse(payload)
        val (managed, kept) = VorbisComments.splitForWrite(parsed, fields)
        val natural = VorbisComments.render(parsed.vendor.ifBlank { "FeatherW8" }, managed, kept)
        val newPacketSize = found.magic.size + natural.size

        if (newPacketSize <= found.packet.size) {
            // Fast path: pad the vendor string so the comment packet keeps its exact size.
            val deficit = found.packet.size - newPacketSize
            val paddedVendor = parsed.vendor.ifBlank { "FeatherW8" } + " ".repeat(deficit)
            val padded = VorbisComments.render(paddedVendor, managed, kept)
            splicePacket(buf, found, found.magic + padded, file)
        } else {
            generalWrite(file, buf, found, found.magic + natural)
        }
    }

    // ---- finding the comment packet ----

    private class FoundComment(
        val magic: ByteArray,
        val packet: ByteArray,
        /** The complete packets of the span, in order. */
        val spanPackets: List<ByteArray>,
        /** Index of the comment packet inside [spanPackets]. */
        val commentIndex: Int,
        val spanStart: Int,
        val spanEnd: Int
    )

    private fun findComment(buf: ByteArray): FoundComment? {
        val pages = parsePages(buf)
        if (pages.isEmpty()) return null
        val packets = ArrayList<ByteArray>()
        val packetPages = ArrayList<Pair<Int, Int>>()
        collectPackets(buf, pages, 0, pages.size - 1, packets, packetPages)
        var commentIndex = -1
        var magic: ByteArray? = null
        for (i in packets.indices) {
            val p = packets[i]
            if (startsWith(p, VORBIS_MAGIC)) {
                commentIndex = i; magic = VORBIS_MAGIC; break
            }
            if (startsWith(p, OPUS_MAGIC)) {
                commentIndex = i; magic = OPUS_MAGIC; break
            }
        }
        if (commentIndex < 0 || magic == null) return null
        // Span: the pages holding the comment packet, extended to clean packet boundaries.
        var spanStart = packetPages[commentIndex].first
        var spanEnd = packetPages[commentIndex].second
        while (spanStart > 0 && pages[spanStart].startsContinued) spanStart--
        while (spanEnd < pages.size - 1 && pages[spanEnd].continuesInto) spanEnd++
        // Recollect the complete packets inside the clean span and remap the comment index.
        val spanPackets = ArrayList<ByteArray>()
        val spanPacketPages = ArrayList<Pair<Int, Int>>()
        collectPackets(buf, pages, spanStart, spanEnd, spanPackets, spanPacketPages)
        var spanComment = -1
        for (i in spanPackets.indices) {
            if (startsWith(spanPackets[i], magic)) { spanComment = i; break }
        }
        if (spanComment < 0) return null
        return FoundComment(magic, spanPackets[spanComment], spanPackets, spanComment, spanStart, spanEnd)
    }

    /** Collects the complete packets of pages [fromPage, toPage]; a partial packet never surfaces. */
    private fun collectPackets(
        buf: ByteArray,
        pages: List<Page>,
        fromPage: Int,
        toPage: Int,
        packets: MutableList<ByteArray>,
        packetPages: MutableList<Pair<Int, Int>>
    ) {
        var current = ArrayList<Byte>()
        var currentStartPage = fromPage
        for (pageIndex in fromPage..toPage) {
            val page = pages[pageIndex]
            if (current.isEmpty()) currentStartPage = pageIndex
            var at = page.dataStart
            for (seg in page.segments) {
                for (i in 0 until seg) {
                    current.add(buf[at])
                    at++
                }
                if (seg < 255) {
                    packets.add(current.toByteArray())
                    packetPages.add(currentStartPage to pageIndex)
                    current = ArrayList()
                }
            }
        }
    }

    private fun startsWith(packet: ByteArray, magic: ByteArray): Boolean {
        if (packet.size < magic.size) return false
        for (i in magic.indices) if (packet[i] != magic[i]) return false
        return true
    }

    // ---- fast path: equal-size splice ----

    private fun splicePacket(buf: ByteArray, found: FoundComment, newPacket: ByteArray, file: File) {
        val pages = parsePages(buf)
        val first = pages[found.spanStart]
        val last = pages[found.spanEnd]
        val out = ArrayList<Byte>(last.offset + last.size - first.offset)
        // Walk the span's segments; wherever a byte belongs to the comment packet, swap in the
        // matching byte of the rebuilt packet.
        var packetIndex = 0
        var packetOffset = 0
        for (pageIndex in found.spanStart..found.spanEnd) {
            val page = pages[pageIndex]
            val pageBytes = buf.copyOfRange(page.offset, page.offset + page.size)
            var at = page.dataStart - page.offset
            for (seg in page.segments) {
                for (i in 0 until seg) {
                    if (packetIndex == found.commentIndex) pageBytes[at] = newPacket[packetOffset]
                    packetOffset++
                    at++
                }
                if (seg < 255) {
                    packetIndex++
                    packetOffset = 0
                }
            }
            fixPageCrc(pageBytes)
            for (b in pageBytes) out.add(b)
        }
        TagFileIo.writeRangeInPlace(file, first.offset.toLong(), out.toByteArray())
    }

    // ---- general path: re-lace and shift the stream ----

    private fun generalWrite(file: File, buf: ByteArray, found: FoundComment, newPacket: ByteArray) {
        val pages = parsePages(buf)
        val first = pages[found.spanStart]
        val last = pages[found.spanEnd]
        val spanPackets = ArrayList(found.spanPackets)
        spanPackets[found.commentIndex] = newPacket

        // Flatten the packets into one lacing stream: each packet contributes its 255-byte
        // segments plus a terminating zero segment when it ends on a 255 boundary.
        val allSegs = ArrayList<Int>()
        val allData = ArrayList<Byte>()
        for (packet in spanPackets) {
            var off = 0
            while (off < packet.size) {
                val take = minOf(255, packet.size - off)
                allSegs.add(take)
                for (i in 0 until take) allData.add(packet[off + i])
                off += take
            }
            if (allSegs.isEmpty() || allSegs[allSegs.size - 1] == 255) allSegs.add(0)
        }

        // Re-lace greedily: up to 255 segments per page.
        val rebuilt = ArrayList<ByteArray>()
        var segAt = 0
        var dataAt = 0
        var seq = first.seq
        while (segAt < allSegs.size) {
            val take = minOf(255, allSegs.size - segAt)
            val segments = ArrayList<Int>(take)
            var dataLen = 0
            for (i in 0 until take) {
                val seg = allSegs[segAt + i]
                segments.add(seg)
                dataLen += seg
            }
            val data = ArrayList<Byte>(dataLen)
            for (i in 0 until dataLen) data.add(allData[dataAt + i])
            var headerType = 0
            if (segAt > 0 && allSegs[segAt - 1] == 255) headerType = headerType or 0x01
            if (rebuilt.isEmpty()) headerType = headerType or (first.headerType and 0x02)
            val isLast = segAt + take >= allSegs.size
            if (isLast && last.headerType and 0x04 != 0) headerType = headerType or 0x04
            // Copy granule positions per span page where the original span has one; rebuilt pages
            // beyond it inherit the last one (seeking quirk at worst, never a corrupt stream).
            val spanCount = found.spanEnd - found.spanStart + 1
            val granule = if (rebuilt.size < spanCount) {
                pages[found.spanStart + rebuilt.size].granulePos
            } else {
                last.granulePos
            }
            rebuilt.add(renderPage(headerType, granule, first.serial, seq, segments, data))
            segAt += take
            dataAt += dataLen
            seq++
        }
        val delta = rebuilt.size - (found.spanEnd - found.spanStart + 1)

        // Stream the whole file through a temp copy: prefix, rebuilt span, then the tail pages
        // with sequence numbers of the same stream shifted by delta and CRCs recomputed.
        val tmp = File(file.parentFile, file.name + ".fw8tmp")
        try {
            file.inputStream().use { input ->
                tmp.outputStream().use { out ->
                    val buf64 = ByteArray(64 * 1024)
                    copyCount(input, out, first.offset.toLong(), buf64)
                    for (page in rebuilt) out.write(page)
                    skipFully(input, (last.offset + last.size - first.offset).toLong())
                    streamTail(input, out, first.serial, delta)
                }
            }
            moveOver(file, tmp)
        } finally {
            if (tmp.exists()) tmp.delete()
        }
    }

    /** Copies the rest of the stream page by page, fixing sequence numbers and CRCs of [serial]. */
    private fun streamTail(input: java.io.InputStream, out: java.io.OutputStream, serial: Int, delta: Int) {
        val head = ByteArray(PAGE_HEADER)
        while (true) {
            val n = readFully(input, head)
            if (n == 0) return
            if (n < PAGE_HEADER || !isOggS(head, 0)) {
                out.write(head, 0, n)
                input.copyTo(out)
                return
            }
            val segCount = head[26].toInt() and 0xFF
            val segTable = ByteArray(segCount)
            val segRead = readFully(input, segTable)
            if (segRead < segCount) {
                out.write(head, 0, PAGE_HEADER)
                out.write(segTable, 0, segRead)
                input.copyTo(out)
                return
            }
            var dataLen = 0
            for (i in 0 until segCount) {
                dataLen += segTable[i].toInt() and 0xFF
            }
            val data = ByteArray(dataLen)
            val dataRead = readFully(input, data)
            if (dataRead < dataLen) {
                out.write(head, 0, PAGE_HEADER)
                out.write(segTable, 0, segRead)
                out.write(data, 0, dataRead)
                input.copyTo(out)
                return
            }
            val pageBytes = head + segTable + data
            val pageSerial = pageBytes.u32LeAt(14).toInt()
            if (pageSerial == serial && delta != 0) {
                val newSeq = pageBytes.u32LeAt(18).toInt() + delta
                System.arraycopy(int32Le(newSeq), 0, pageBytes, 18, 4)
                fixPageCrc(pageBytes)
            }
            out.write(pageBytes)
        }
    }

    // ---- page plumbing ----

    private fun parsePages(buf: ByteArray): List<Page> {
        val pages = ArrayList<Page>()
        var at = 0
        while (at + PAGE_HEADER <= buf.size && isOggS(buf, at)) {
            if (buf.u8At(at + 4) != 0) break // unknown stream version
            val headerType = buf.u8At(at + 5)
            var granule = 0L
            for (i in 0 until 8) granule = granule or (buf.u8At(at + 6 + i).toLong() shl (8 * i))
            val serial = buf.u32LeAt(at + 14).toInt()
            val seq = buf.u32LeAt(at + 18).toInt()
            val segCount = buf.u8At(at + 26)
            if (at + PAGE_HEADER + segCount > buf.size) break
            val segments = IntArray(segCount)
            var dataLen = 0
            for (i in 0 until segCount) {
                val v = buf.u8At(at + PAGE_HEADER + i)
                segments[i] = v
                dataLen += v
            }
            val size = PAGE_HEADER + segCount + dataLen
            if (at + size > buf.size) break
            pages.add(Page(at, size, headerType, granule, serial, seq, segments))
            at += size
        }
        return pages
    }

    private fun isOggS(buf: ByteArray, at: Int): Boolean =
        at + 4 <= buf.size && buf.u8At(at) == 'O'.code && buf.u8At(at + 1) == 'g'.code &&
            buf.u8At(at + 2) == 'g'.code && buf.u8At(at + 3) == 'S'.code

    internal fun renderPage(
        headerType: Int,
        granule: Long,
        serial: Int,
        seq: Int,
        segments: List<Int>,
        data: List<Byte>
    ): ByteArray {
        val page = ByteArray(PAGE_HEADER + segments.size + data.size)
        page[0] = 'O'.code.toByte(); page[1] = 'g'.code.toByte(); page[2] = 'g'.code.toByte(); page[3] = 'S'.code.toByte()
        page[4] = 0
        page[5] = headerType.toByte()
        var g = granule
        for (i in 0 until 8) {
            page[6 + i] = (g and 0xFF).toByte()
            g = g ushr 8
        }
        System.arraycopy(int32Le(serial), 0, page, 14, 4)
        System.arraycopy(int32Le(seq), 0, page, 18, 4)
        // The CRC field stays zero while the checksum is computed.
        page[26] = segments.size.toByte()
        for (i in segments.indices) page[PAGE_HEADER + i] = segments[i].toByte()
        var at = PAGE_HEADER + segments.size
        for (b in data) {
            page[at] = b
            at++
        }
        fixPageCrc(page)
        return page
    }

    /** Recomputes the Ogg CRC-32 (poly 0x04C11DB7, unreflected) of a page in place. */
    internal fun fixPageCrc(page: ByteArray) {
        page[22] = 0; page[23] = 0; page[24] = 0; page[25] = 0
        var crc = 0
        for (b in page) {
            crc = (crc shl 8) xor CRC_TABLE[((crc ushr 24) xor (b.toInt() and 0xFF)) and 0xFF]
        }
        System.arraycopy(int32Le(crc), 0, page, 22, 4)
    }

    private val CRC_TABLE = IntArray(256) { index ->
        var r = index shl 24
        repeat(8) {
            r = if (r and 0x80000000.toInt() != 0) (r shl 1) xor 0x04C11DB7 else (r shl 1)
        }
        r
    }

    // ---- raw file helpers ----

    private fun readPrefix(file: File): ByteArray {
        var size = 128 * 1024
        while (true) {
            val buf = TagFileIo.readRange(file, 0, size)
            if (findComment(buf) != null) return buf
            if (buf.size < size || size >= MAX_PREFIX) return buf
            size = minOf(size * 2, MAX_PREFIX)
        }
    }

    private fun readFully(input: java.io.InputStream, into: ByteArray): Int {
        var read = 0
        while (read < into.size) {
            val n = input.read(into, read, into.size - read)
            if (n < 0) break
            read += n
        }
        return read
    }

    private fun copyCount(input: java.io.InputStream, out: java.io.OutputStream, count: Long, buf: ByteArray) {
        var left = count
        while (left > 0) {
            val want = if (left < buf.size) left.toInt() else buf.size
            val n = input.read(buf, 0, want)
            if (n < 0) error("file shorter than expected")
            out.write(buf, 0, n)
            left -= n
        }
    }

    private fun skipFully(input: java.io.InputStream, count: Long) {
        var left = count
        while (left > 0) {
            val skipped = input.skip(left)
            if (skipped > 0) {
                left -= skipped
                continue
            }
            if (input.read() < 0) error("file shorter than expected")
            left--
        }
    }

    private fun moveOver(file: File, tmp: File) {
        try {
            Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
        } catch (_: Throwable) {
            if (!file.delete()) error("could not replace ${file.name}")
            if (!tmp.renameTo(file)) error("could not move ${tmp.name} into place")
        }
    }
}
