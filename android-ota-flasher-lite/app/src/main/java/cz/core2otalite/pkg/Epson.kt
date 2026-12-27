package cz.core2otalite.pkg

import java.util.zip.CRC32

/**
 * Epson S1C31W74 image (BL1 / BL2 / Application). HowToFlash §3.2, §3.3, §11.
 *
 * The image is an opaque blob except for the header words below and the 4-byte CRC
 * trailer. Nothing in here ever edits a sealed image; [seal] only turns an unsealed
 * BODY (no trailer yet) into a sealed image.
 */
object Epson {
    const val MAGIC = 0xDA11C10CL
    /** CRC-32 of any buffer that ends with its own little-endian CRC-32. = 558161692. */
    const val CRC_RESIDUE = 0x2144DF1CL

    const val OFF_MAGIC1 = 0x1C
    const val OFF_LOAD = 0x20
    const val OFF_END = 0x24
    const val OFF_MAGIC2 = 0x28
    const val OFF_VERSION = 0x34
    const val HEADER_LEN = 0x40

    /** Load address by firmwareDescription type. §3.1 */
    val LOAD = mapOf(0 to 0x2000L, 1 to 0xA000L, 2 to 0x12000L)

    fun u32(b: ByteArray, off: Int): Long =
        (b[off].toLong() and 0xFF) or
            ((b[off + 1].toLong() and 0xFF) shl 8) or
            ((b[off + 2].toLong() and 0xFF) shl 16) or
            ((b[off + 3].toLong() and 0xFF) shl 24)

    fun putU32(b: ByteArray, off: Int, v: Long) {
        b[off] = (v and 0xFF).toByte()
        b[off + 1] = ((v ushr 8) and 0xFF).toByte()
        b[off + 2] = ((v ushr 16) and 0xFF).toByte()
        b[off + 3] = ((v ushr 24) and 0xFF).toByte()
    }

    fun crc32(b: ByteArray, from: Int = 0, len: Int = b.size - from): Long =
        CRC32().apply { update(b, from, len) }.value

    fun hex(v: Long) = "0x%08X".format(v)

    data class Header(val load: Long, val end: Long, val versionWord: Long, val trailer: Long) {
        val version: FwVersion get() = FwVersion.fromWord(versionWord)
    }

    fun header(b: ByteArray): Header? =
        if (b.size < HEADER_LEN) {
            null
        } else {
            Header(u32(b, OFF_LOAD), u32(b, OFF_END), u32(b, OFF_VERSION), u32(b, b.size - 4))
        }

    /**
     * §3.3e invariants for a sealed image of [type]. Empty list = sealed correctly.
     * Strict: the trailer must be the last 4 bytes. Nothing may follow it (§7, §10).
     */
    fun sealViolations(type: Int, b: ByteArray, name: String): List<String> {
        val load = LOAD[type] ?: return listOf("$name: type $type is not an Epson image")
        if (b.size < HEADER_LEN) return listOf("$name: ${b.size} B is shorter than the Epson header")
        val out = mutableListOf<String>()
        val m1 = u32(b, OFF_MAGIC1)
        val m2 = u32(b, OFF_MAGIC2)
        if (m1 != MAGIC || m2 != MAGIC) out += "$name: magic @0x1C/@0x28 = ${hex(m1)}/${hex(m2)} ≠ ${hex(MAGIC)}"
        val l = u32(b, OFF_LOAD)
        if (l != load) out += "$name: load @0x20 = ${hex(l)} ≠ ${hex(load)}"
        val end = u32(b, OFF_END)
        val expectedEnd = load + b.size - 4
        if (end != expectedEnd) {
            out += "$name: end @0x24 = ${hex(end)} ≠ load+length−4 = ${hex(expectedEnd)}" +
                if (end < expectedEnd) " (extra bytes after the trailer, a suffix is not allowed)" else ""
        }
        val trailer = u32(b, b.size - 4)
        val body = crc32(b, 0, b.size - 4)
        if (trailer != body) out += "$name: trailer ${hex(trailer)} ≠ crc32(file[:-4]) ${hex(body)}"
        val whole = crc32(b)
        if (whole != CRC_RESIDUE) out += "$name: crc32(whole file) ${hex(whole)} ≠ residue ${hex(CRC_RESIDUE)}"
        return out
    }

    /**
     * §3.3 a–d. [body] is the image WITHOUT its trailer (length L−4), header already
     * final except @0x24. Writes @0x24 = load + L − 4, appends LE crc32(body).
     * The version word @0x34 and every other byte are left untouched.
     */
    fun seal(type: Int, body: ByteArray): ByteArray {
        val load = LOAD.getValue(type)
        require(body.size >= HEADER_LEN) { "the body is shorter than the Epson header" }
        val l = body.size + 4
        val out = body.copyOf(l)
        putU32(out, OFF_END, load + l - 4) // c) before the CRC: @0x24 lies inside the CRC
        putU32(out, l - 4, crc32(out, 0, l - 4)) // d)
        check(crc32(out) == CRC_RESIDUE) { "seal: residue does not match" }
        return out
    }
}
