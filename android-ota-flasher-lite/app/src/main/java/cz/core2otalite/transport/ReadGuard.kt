package cz.core2otalite.transport

import java.util.BitSet

/**
 * Fail-closed check before every READ answer: the watch may only ask for a block once this run
 * has served every byte of the part before it.
 *
 * The Version/Info tuple cannot tell two images apart: every sealed Epson image has the same
 * file CRC32 (the residue 0x2144DF1C), so two images of one size and offered version look the same
 * to the watch. When the watch continues a download it began earlier (another run, another image,
 * or another app on the link), the bytes it already holds are of unknown origin. In the 2.0.2 log
 * it started at 6000 and later jumped from 8250 to 8700, with bytes this app never served.
 * Serving the rest would complete an image made of two files.
 */
object ReadGuard {
    /**
     * Start of the first byte before [offset] that is not in [served], or null when
     * `[0, offset)` was served in full.
     */
    fun unservedBefore(
        served: BitSet,
        offset: Long,
    ): Int? {
        val gap = served.nextClearBit(0)
        return if (offset > gap) gap else null
    }
}
