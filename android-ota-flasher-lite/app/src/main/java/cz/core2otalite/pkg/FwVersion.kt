package cz.core2otalite.pkg

/** Strict X.Y.Z firmware version. The Epson header packs it as `major<<24 | minor<<16 | patch`. */
data class FwVersion(val major: Int, val minor: Int, val patch: Int) : Comparable<FwVersion> {
    override fun compareTo(other: FwVersion): Int =
        compareValuesBy(this, other, FwVersion::major, FwVersion::minor, FwVersion::patch)

    override fun toString(): String = "$major.$minor.$patch"

    fun nextPatch(): FwVersion = copy(patch = patch + 1)

    companion object {
        private val STRICT = Regex("""(\d{1,3})\.(\d{1,3})\.(\d{1,5})""")

        /** Only exact "X.Y.Z". Anything else is null, never a guess. */
        fun parse(text: String?): FwVersion? {
            val m = STRICT.matchEntire(text?.trim() ?: return null) ?: return null
            val (a, b, c) = m.destructured
            return FwVersion(a.toInt(), b.toInt(), c.toInt())
        }

        fun fromWord(word: Long): FwVersion =
            FwVersion(((word ushr 24) and 0xFF).toInt(), ((word ushr 16) and 0xFF).toInt(), (word and 0xFFFF).toInt())
    }
}
