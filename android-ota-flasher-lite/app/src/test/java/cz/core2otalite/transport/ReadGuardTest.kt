package cz.core2otalite.transport

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.util.BitSet

/** Offsets as the watch asked for them in the flasher 2.0.2 log (Application, 450 B blocks). */
class ReadGuardTest {
    private fun served(vararg ranges: IntRange): BitSet =
        BitSet().apply { ranges.forEach { set(it.first, it.last + 1) } }

    @Test
    fun freshDownloadStartsAtZero() {
        assertNull(ReadGuard.unservedBefore(BitSet(), 0))
    }

    @Test
    fun nextBlockAfterServedPrefixIsAllowed() {
        assertNull(ReadGuard.unservedBefore(served(0 until 450), 450))
        assertNull(ReadGuard.unservedBefore(served(0 until 8250), 8250))
    }

    @Test
    fun repeatedEarlierBlockIsAllowed() {
        assertNull(ReadGuard.unservedBefore(served(0 until 900), 450))
        assertNull(ReadGuard.unservedBefore(served(0 until 900), 0))
    }

    @Test
    fun resumeFromAnEarlierDownloadIsRefused() {
        // 2.0.2: the first READ of the run asked for offset 6000.
        assertEquals(0, ReadGuard.unservedBefore(BitSet(), 6000))
    }

    @Test
    fun skippedBlockAfterReconnectIsRefused() {
        // 2.0.2: served up to 8250, after the reconnect the watch asked for 8700.
        assertEquals(8250, ReadGuard.unservedBefore(served(0 until 8250), 8700))
    }

    @Test
    fun holeInsideThePrefixIsRefused() {
        assertEquals(450, ReadGuard.unservedBefore(served(0 until 450, 900 until 1350), 1350))
    }
}
