package cz.core2otalite.pkg

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.CRC32
import java.util.zip.Inflater
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class PackageError(message: String) : Exception(message)

/**
 * Minimal ZIP reader that exposes what java.util.zip hides: the physical order of the
 * entries and the CRC/size fields of each LOCAL header (HowToFlash §3.4, §4).
 */
object RawZip {
    data class Entry(
        val name: String,
        val method: Int,
        val flags: Int,
        val localOffset: Long,
        val cdCrc: Long,
        val cdCompressed: Long,
        val cdSize: Long,
        val localCrc: Long,
        val localCompressed: Long,
        val localSize: Long,
        val localName: String,
        val data: ByteArray,
    ) {
        val usesDataDescriptor: Boolean get() = flags and 0x08 != 0
    }

    private const val EOCD = 0x06054b50
    private const val CDH = 0x02014b50
    private const val LFH = 0x04034b50

    private fun fail(msg: String): Nothing = throw PackageError(msg)

    /** Entries in physical order (by local header offset). Every entry is inflated and CRC-checked. */
    fun read(zip: ByteArray, label: String): List<Entry> {
        val bb = ByteBuffer.wrap(zip).order(ByteOrder.LITTLE_ENDIAN)
        var eocd = -1
        for (i in zip.size - 22 downTo maxOf(0, zip.size - 22 - 65_535)) {
            if (bb.getInt(i) == EOCD) {
                eocd = i
                break
            }
        }
        if (eocd < 0) fail("$label: not a ZIP (end of central directory missing)")
        val count = bb.getShort(eocd + 10).toInt() and 0xFFFF
        val cdOffset = bb.getInt(eocd + 16).toLong() and 0xFFFFFFFFL
        if (count == 0xFFFF || cdOffset == 0xFFFFFFFFL) fail("$label: ZIP64 is not supported")
        val out = ArrayList<Entry>(count)
        var p = cdOffset.toInt()
        repeat(count) {
            if (p + 46 > zip.size || bb.getInt(p) != CDH) fail("$label: corrupted central directory")
            val flags = bb.getShort(p + 8).toInt() and 0xFFFF
            val method = bb.getShort(p + 10).toInt() and 0xFFFF
            val crc = bb.getInt(p + 16).toLong() and 0xFFFFFFFFL
            val csize = bb.getInt(p + 20).toLong() and 0xFFFFFFFFL
            val usize = bb.getInt(p + 24).toLong() and 0xFFFFFFFFL
            val nlen = bb.getShort(p + 28).toInt() and 0xFFFF
            val xlen = bb.getShort(p + 30).toInt() and 0xFFFF
            val clen = bb.getShort(p + 32).toInt() and 0xFFFF
            val lho = bb.getInt(p + 42).toLong() and 0xFFFFFFFFL
            val name = String(zip, p + 46, nlen, Charsets.UTF_8)
            p += 46 + nlen + xlen + clen

            val l = lho.toInt()
            if (l + 30 > zip.size || bb.getInt(l) != LFH) fail("$label: $name — local header missing")
            val lflags = bb.getShort(l + 6).toInt() and 0xFFFF
            val lmethod = bb.getShort(l + 8).toInt() and 0xFFFF
            val lcrc = bb.getInt(l + 14).toLong() and 0xFFFFFFFFL
            val lcsize = bb.getInt(l + 18).toLong() and 0xFFFFFFFFL
            val lusize = bb.getInt(l + 22).toLong() and 0xFFFFFFFFL
            val lnlen = bb.getShort(l + 26).toInt() and 0xFFFF
            val lxlen = bb.getShort(l + 28).toInt() and 0xFFFF
            val lname = String(zip, l + 30, lnlen, Charsets.UTF_8)
            if (lmethod != method) fail("$label: $name — the local and central headers use different methods")
            val start = l + 30 + lnlen + lxlen
            if (start + csize > zip.size) fail("$label: $name — data run past the end of the file")
            val raw = zip.copyOfRange(start, (start + csize).toInt())
            val data =
                when (method) {
                    0 -> raw
                    8 -> inflate(raw, usize, label, name)
                    else -> fail("$label: $name — compression method $method (only STORED/DEFLATE allowed)")
                }
            if (data.size.toLong() != usize) fail("$label: $name — length ${data.size} ≠ $usize in the central directory")
            val actual = CRC32().apply { update(data) }.value
            if (actual != crc) fail("$label: $name — ZIP CRC ${Epson.hex(crc)} ≠ actual ${Epson.hex(actual)}")
            out += Entry(name, method, lflags, lho, crc, csize, usize, lcrc, lcsize, lusize, lname, data)
        }
        return out.sortedBy { it.localOffset }
    }

    private fun inflate(raw: ByteArray, size: Long, label: String, name: String): ByteArray {
        if (size > 64L * 1024 * 1024) fail("$label: $name — entry too large")
        val inf = Inflater(true)
        try {
            inf.setInput(raw)
            val out = ByteArrayOutputStream(size.toInt())
            val buf = ByteArray(64 * 1024)
            while (!inf.finished()) {
                val n = inf.inflate(buf)
                if (n == 0 && (inf.needsInput() || inf.needsDictionary())) break
                out.write(buf, 0, n)
            }
            if (!inf.finished()) fail("$label: $name — corrupted DEFLATE data")
            return out.toByteArray()
        } catch (e: java.util.zip.DataFormatException) {
            fail("$label: $name — corrupted DEFLATE data (${e.message})")
        } finally {
            inf.end()
        }
    }

    /**
     * Writes STORED entries in the given order. Size and CRC are set before each entry,
     * so every local header carries the real values (no data descriptor).
     */
    fun writeStored(entries: List<Pair<String, ByteArray>>, dosTimeMillis: Long): ByteArray {
        val bos = ByteArrayOutputStream()
        ZipOutputStream(bos).use { z ->
            z.setMethod(ZipOutputStream.STORED)
            for ((name, data) in entries) {
                val e = ZipEntry(name)
                e.method = ZipEntry.STORED
                e.size = data.size.toLong()
                e.compressedSize = data.size.toLong()
                e.crc = CRC32().apply { update(data) }.value
                e.time = dosTimeMillis
                z.putNextEntry(e)
                z.write(data)
                z.closeEntry()
            }
        }
        return bos.toByteArray()
    }
}
