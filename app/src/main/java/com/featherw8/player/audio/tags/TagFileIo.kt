package com.featherw8.player.audio.tags

import java.io.File
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * The two file surgeries tag writing needs: overwriting a region in place when the new tag fits
 * the old one, and rewriting the whole file through a temp file when it does not. The temp file
 * is moved over the original in one step where the filesystem allows it, so a failed write never
 * leaves a half-written audio file behind.
 */
internal object TagFileIo {

    fun readRange(file: File, offset: Long, length: Int): ByteArray {
        val out = ByteArray(length)
        RandomAccessFile(file, "r").use { raf ->
            raf.seek(offset)
            var read = 0
            while (read < length) {
                val n = raf.read(out, read, length - read)
                if (n < 0) break
                read += n
            }
            if (read < length) return out.copyOf(read)
        }
        return out
    }

    /** Overwrites [bytes] at [offset]; only valid when the region already exists in the file. */
    fun writeRangeInPlace(file: File, offset: Long, bytes: ByteArray) {
        RandomAccessFile(file, "rw").use { raf ->
            raf.seek(offset)
            raf.write(bytes)
        }
    }

    /** Replaces the region [start, end) with [newBytes], rewriting the file through a temp copy. */
    fun replaceRegion(file: File, start: Long, end: Long, newBytes: ByteArray) {
        val tmp = File(file.parentFile, file.name + ".fw8tmp")
        try {
            file.inputStream().use { input ->
                tmp.outputStream().use { out ->
                    val buf = ByteArray(64 * 1024)
                    copyCount(input, out, start, buf)
                    skipFully(input, end - start)
                    out.write(newBytes)
                    input.copyTo(out)
                }
            }
            try {
                Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
            } catch (_: Throwable) {
                // Fall back to a plain delete + rename where ATOMIC semantics are unavailable.
                if (!file.delete()) error("could not replace ${file.name}")
                if (!tmp.renameTo(file)) error("could not move ${tmp.name} into place")
            }
        } finally {
            if (tmp.exists()) tmp.delete()
        }
    }

    private fun copyCount(input: java.io.InputStream, out: java.io.OutputStream, count: Long, buf: ByteArray) {
        var left = count
        while (left > 0) {
            val want = if (left < buf.size) left.toInt() else buf.size
            val n = input.read(buf, 0, want)
            if (n < 0) error("file shorter than region")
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
            if (input.read() < 0) error("file shorter than region")
            left--
        }
    }
}

// ---- small byte helpers shared by the tag codecs ----

internal fun ByteArray.u8At(index: Int): Int = this[index].toInt() and 0xFF

internal fun ByteArray.u32BeAt(index: Int): Long =
    (u8At(index).toLong() shl 24) or (u8At(index + 1).toLong() shl 16) or
        (u8At(index + 2).toLong() shl 8) or u8At(index + 3).toLong()

internal fun ByteArray.u32LeAt(index: Int): Long =
    u8At(index).toLong() or (u8At(index + 1).toLong() shl 8) or
        (u8At(index + 2).toLong() shl 16) or (u8At(index + 3).toLong() shl 24)

internal fun int32Be(value: Int): ByteArray = byteArrayOf(
    (value ushr 24).toByte(), (value ushr 16).toByte(), (value ushr 8).toByte(), value.toByte()
)

internal fun int32Le(value: Int): ByteArray = byteArrayOf(
    value.toByte(), (value ushr 8).toByte(), (value ushr 16).toByte(), (value ushr 24).toByte()
)

internal fun String.asciiBytes(): ByteArray = this.toByteArray(Charsets.US_ASCII)
