package com.featherw8.player.audio.tags

import java.io.File

/**
 * MP4 / M4A tag editing: the `ilst` atom inside `moov/udta/meta` where iTunes-style metadata
 * lives. Managed items (©nam, ©ART, ©alb, aART, ©gen, ©day, trkn, ©wrt) are replaced or dropped;
 * everything else — `covr` and any exotic item — survives byte for byte. Missing atoms along the
 * `moov > udta > meta > ilst` chain are created (with the conventional `mdir` handler).
 *
 * Changing the moov size moves the mdat that follows it, so every chunk offset (`stco`, `co64`)
 * that points past the old moov gets shifted by the size delta before the atom is written back.
 * Files with the mdat before the moov need no shifts: their offsets never pass the rule.
 */
internal object Mp4Tags {

    private class Box(val type: String, val start: Int, val size: Int, val payloadStart: Int, val payloadSize: Int)

    // ---- public surface ----

    fun read(file: File): TagFields {
        val (offset, size) = locateMoov(file) ?: return TagFields.EMPTY
        val moov = TagFileIo.readRange(file, offset, size)
        return readFrom(moov)
    }

    fun write(file: File, fields: TagFields) {
        val (offset, size) = locateMoov(file) ?: throw IllegalStateException("no moov atom")
        val moov = TagFileIo.readRange(file, offset, size)
        val newMoov = edit(moov, fields, offset + size.toLong())
        TagFileIo.replaceRegion(file, offset, offset + size.toLong(), newMoov)
    }

    internal fun readFrom(moov: ByteArray): TagFields {
        val ilst = findIlst(moov) ?: return TagFields.EMPTY
        return parseIlst(moov.copyOfRange(ilst.payloadStart, ilst.payloadStart + ilst.payloadSize))
    }

    internal fun edit(moov: ByteArray, fields: TagFields, oldMoovEnd: Long): ByteArray {
        val root = Box("moov", 0, moov.size, 8, moov.size - 8)
        val newPayload = editMoovPayload(moov, root, fields)
        val out = box("moov", newPayload)
        val delta = out.size.toLong() - moov.size.toLong()
        if (delta != 0L) fixChunkOffsets(out, delta, oldMoovEnd)
        return out
    }

    // ---- ilst ----

    private fun parseIlst(ilstPayload: ByteArray): TagFields {
        val items = childrenOf(ilstPayload, 0, ilstPayload.size)
        var title = ""; var artist = ""; var album = ""; var albumArtist = ""
        var genre = ""; var year = ""; var track = ""; var composer = ""
        for (item in items) {
            val value = itemValue(ilstPayload, item) ?: continue
            when (item.type) {
                "\u00A9nam" -> if (title.isEmpty()) title = value
                "\u00A9ART" -> if (artist.isEmpty()) artist = value
                "\u00A9alb" -> if (album.isEmpty()) album = value
                "aART" -> if (albumArtist.isEmpty()) albumArtist = value
                "\u00A9gen" -> if (genre.isEmpty()) genre = value
                "\u00A9day" -> if (year.isEmpty()) year = value
                "\u00A9wrt" -> if (composer.isEmpty()) composer = value
                "trkn" -> if (track.isEmpty()) track = value
            }
        }
        return TagFields(title, artist, album, albumArtist, genre, year, track, composer)
    }

    /** The decoded text (or track number) an item carries, or null when its data box is not textual. */
    private fun itemValue(ilstPayload: ByteArray, item: Box): String? {
        val kids = childrenOf(ilstPayload, item.payloadStart, item.payloadStart + item.payloadSize)
        val data = kids.firstOrNull { it.type == "data" } ?: return null
        val content = ilstPayload.copyOfRange(data.payloadStart, data.payloadStart + data.payloadSize)
        return if (item.type == "trkn") {
            // data payload = version/flags (4) + locale (4) + the 8-byte track record.
            if (content.size < 16) return null
            val number = ((content[10].toInt() and 0xFF) shl 8) or (content[11].toInt() and 0xFF)
            val total = ((content[12].toInt() and 0xFF) shl 8) or (content[13].toInt() and 0xFF)
            if (number == 0) "" else if (total == 0) "$number" else "$number/$total"
        } else {
            if (content.size < 8) return null
            String(content, 8, content.size - 8, Charsets.UTF_8)
        }
    }

    private fun editIlst(ilstPayload: ByteArray, fields: TagFields): ByteArray {
        val managed = managedItems(fields)
        val managedKeys = managed.map { it.first }.toSet() + "gnre"
        val out = ArrayList<ByteArray>()
        val seen = HashSet<String>()
        for (item in childrenOf(ilstPayload, 0, ilstPayload.size)) {
            if (item.type in managedKeys) {
                if (!seen.add(item.type)) continue // duplicate managed items: keep only the first slot
                val replacement = managed.firstOrNull { it.first == item.type }?.second
                if (replacement != null) out.add(box(item.type, replacement))
                // else: the field was cleared, so the item goes away
            } else {
                out.add(ilstPayload.copyOfRange(item.start, item.start + item.size))
            }
        }
        for ((type, payload) in managed) {
            if (payload != null && type !in seen) out.add(box(type, payload))
        }
        return concat(out)
    }

    /** Managed ilst items for [fields]; a null payload means "cleared, drop the item". */
    private fun managedItems(fields: TagFields): List<Pair<String, ByteArray?>> = listOf(
        "\u00A9nam" to textField(fields.title),
        "\u00A9ART" to textField(fields.artist),
        "\u00A9alb" to textField(fields.album),
        "aART" to textField(fields.albumArtist),
        "\u00A9gen" to textField(fields.genre),
        "\u00A9day" to textField(fields.year),
        "trkn" to trackField(fields.trackNumber),
        "\u00A9wrt" to textField(fields.composer)
    )

    private fun textField(value: String): ByteArray? {
        if (value.isBlank()) return null
        return box("data", int32Be(1) + ByteArray(4) + value.toByteArray(Charsets.UTF_8))
    }

    private fun trackField(value: String): ByteArray? {
        val number = value.substringBefore('/').trim().toIntOrNull() ?: return null
        if (number <= 0) return null
        val total = value.substringAfter('/', "").trim().toIntOrNull() ?: 0
        val content = ByteArray(8)
        content[2] = ((number ushr 8) and 0xFF).toByte()
        content[3] = (number and 0xFF).toByte()
        content[4] = ((total ushr 8) and 0xFF).toByte()
        content[5] = (total and 0xFF).toByte()
        return box("data", int32Be(0) + ByteArray(4) + content)
    }

    // ---- moov / udta / meta ----

    private fun editMoovPayload(moov: ByteArray, root: Box, fields: TagFields): ByteArray {
        val out = ArrayList<ByteArray>()
        var udtaDone = false
        for (child in childrenOf(moov, root.payloadStart, root.payloadStart + root.payloadSize)) {
            if (child.type == "udta") {
                out.add(box("udta", editUdta(moov, child, fields)))
                udtaDone = true
            } else {
                out.add(moov.copyOfRange(child.start, child.start + child.size))
            }
        }
        if (!udtaDone) out.add(box("udta", editUdta(ByteArray(0), Box("udta", 0, 0, 0, 0), fields)))
        return concat(out)
    }

    private fun editUdta(moov: ByteArray, udta: Box, fields: TagFields): ByteArray {
        val out = ArrayList<ByteArray>()
        var metaDone = false
        for (child in childrenOf(moov, udta.payloadStart, udta.payloadStart + udta.payloadSize)) {
            if (child.type == "meta") {
                out.add(box("meta", editMeta(moov, child, fields)))
                metaDone = true
            } else {
                out.add(moov.copyOfRange(child.start, child.start + child.size))
            }
        }
        if (!metaDone) out.add(box("meta", int32Be(0) + mdiaHandler() + box("ilst", editIlst(ByteArray(0), fields))))
        return concat(out)
    }

    private fun editMeta(moov: ByteArray, meta: Box, fields: TagFields): ByteArray {
        val payloadStart = meta.payloadStart
        val payloadEnd = meta.payloadStart + meta.payloadSize
        // meta is a FullBox: its first payload bytes are version/flags.
        val head = if (meta.payloadSize >= 4) moov.copyOfRange(payloadStart, payloadStart + 4) else int32Be(0)
        val childStart = if (meta.payloadSize >= 4) payloadStart + 4 else payloadStart
        val out = ArrayList<ByteArray>()
        var ilstDone = false
        for (child in childrenOf(moov, childStart, payloadEnd)) {
            if (child.type == "ilst") {
                out.add(box("ilst", editIlst(moov.copyOfRange(child.payloadStart, child.payloadStart + child.payloadSize), fields)))
                ilstDone = true
            } else {
                out.add(moov.copyOfRange(child.start, child.start + child.size))
            }
        }
        if (!ilstDone) out.add(box("ilst", editIlst(ByteArray(0), fields)))
        return head + concat(out)
    }

    /** The conventional iTunes metadata handler (`hdlr` with the `mdir` type) for a fresh meta atom. */
    private fun mdiaHandler(): ByteArray {
        val payload = int32Be(0) + int32Be(0) + "mdir".toByteArray(Charsets.ISO_8859_1) +
            ByteArray(12) + byteArrayOf(0)
        return box("hdlr", payload)
    }

    private fun findIlst(moov: ByteArray): Box? {
        val root = Box("moov", 0, moov.size, 8, moov.size - 8)
        val udta = childrenOf(moov, root.payloadStart, root.payloadStart + root.payloadSize)
            .firstOrNull { it.type == "udta" } ?: return null
        val meta = childrenOf(moov, udta.payloadStart, udta.payloadStart + udta.payloadSize)
            .firstOrNull { it.type == "meta" } ?: return null
        val childStart = if (meta.payloadSize >= 4) meta.payloadStart + 4 else meta.payloadStart
        return childrenOf(moov, childStart, meta.payloadStart + meta.payloadSize)
            .firstOrNull { it.type == "ilst" }
    }

    // ---- chunk offsets ----

    private fun fixChunkOffsets(moov: ByteArray, delta: Long, oldMoovEnd: Long) {
        fixChunkOffsetsIn(moov, 8, moov.size, delta, oldMoovEnd)
    }

    private fun fixChunkOffsetsIn(moov: ByteArray, from: Int, to: Int, delta: Long, oldMoovEnd: Long) {
        for (child in childrenOf(moov, from, to)) {
            when (child.type) {
                "stco" -> patchStco(moov, child, delta, oldMoovEnd)
                "co64" -> patchCo64(moov, child, delta, oldMoovEnd)
                else -> if (child.payloadSize > 0 && isContainer(child.type)) {
                    fixChunkOffsetsIn(moov, child.payloadStart, child.payloadStart + child.payloadSize, delta, oldMoovEnd)
                }
            }
        }
    }

    private fun isContainer(type: String): Boolean =
        type == "trak" || type == "mdia" || type == "minf" || type == "stbl" || type == "udta"

    private fun patchStco(moov: ByteArray, box: Box, delta: Long, oldMoovEnd: Long) {
        val payload = box.payloadStart
        if (box.payloadSize < 8) return
        val count = moov.u32BeAt(payload + 4).toInt()
        var at = payload + 8
        for (i in 0 until count) {
            if (at + 4 > moov.size) return
            val value = moov.u32BeAt(at)
            if (value >= oldMoovEnd) System.arraycopy(int32Be((value + delta).toInt()), 0, moov, at, 4)
            at += 4
        }
    }

    private fun patchCo64(moov: ByteArray, box: Box, delta: Long, oldMoovEnd: Long) {
        val payload = box.payloadStart
        if (box.payloadSize < 8) return
        val count = moov.u32BeAt(payload + 4).toInt()
        var at = payload + 8
        for (i in 0 until count) {
            if (at + 8 > moov.size) return
            val hi = moov.u32BeAt(at)
            val lo = moov.u32BeAt(at + 4)
            val value = (hi shl 32) or lo
            if (value >= oldMoovEnd) {
                val shifted = value + delta
                System.arraycopy(int32Be((shifted ushr 32).toInt()), 0, moov, at, 4)
                System.arraycopy(int32Be(shifted.toInt()), 0, moov, at + 4, 4)
            }
            at += 8
        }
    }

    // ---- box plumbing ----

    /** The child boxes of the payload range [from, to); box offsets are absolute in [bytes]. */
    private fun childrenOf(bytes: ByteArray, from: Int, to: Int): List<Box> {
        val out = ArrayList<Box>()
        var at = from
        while (at + 8 <= to) {
            val size32 = bytes.u32BeAt(at)
            val type = String(bytes, at + 4, 4, Charsets.ISO_8859_1)
            var header = 8
            var total = size32
            when {
                size32 == 1L -> {
                    if (at + 16 > to) break
                    val hi = bytes.u32BeAt(at + 8)
                    val lo = bytes.u32BeAt(at + 12)
                    total = (hi shl 32) or lo
                    header = 16
                }
                size32 == 0L -> total = (to - at).toLong()
            }
            if (total < header || at + total > to) break
            out.add(Box(type, at, total.toInt(), at + header, (total - header).toInt()))
            at += total.toInt()
        }
        return out
    }

    private fun box(type: String, payload: ByteArray): ByteArray {
        val out = ByteArray(8 + payload.size)
        System.arraycopy(int32Be(8 + payload.size), 0, out, 0, 4)
        System.arraycopy(type.toByteArray(Charsets.ISO_8859_1), 0, out, 4, 4)
        System.arraycopy(payload, 0, out, 8, payload.size)
        return out
    }

    private fun concat(parts: List<ByteArray>): ByteArray {
        var total = 0
        for (p in parts) total += p.size
        val out = ByteArray(total)
        var at = 0
        for (p in parts) {
            System.arraycopy(p, 0, out, at, p.size)
            at += p.size
        }
        return out
    }

    /** The moov box's file offset and total size, found by scanning the top-level boxes. */
    private fun locateMoov(file: File): Pair<Long, Int>? {
        var at = 0L
        val length = file.length()
        while (at + 8 <= length) {
            val head = TagFileIo.readRange(file, at, 16)
            if (head.size < 8) return null
            val size32 = head.u32BeAt(0)
            val type = String(head, 4, 4, Charsets.ISO_8859_1)
            var header = 8L
            var total = size32
            when {
                size32 == 1L -> {
                    if (head.size < 16) return null
                    total = (head.u32BeAt(8) shl 32) or head.u32BeAt(12)
                    header = 16L
                }
                size32 == 0L -> total = length - at
            }
            if (total < header) return null
            if (type == "moov") {
                if (total > Int.MAX_VALUE) return null
                return at to total.toInt()
            }
            at += total
        }
        return null
    }
}
