package cz.core2otalite.pkg

/**
 * A package that passed [Preflight]. The only type the transport engine accepts.
 * Part bytes are private copies; the transport gets slices, never the array.
 */
class VerifiedPackage internal constructor(
    val zipSha256: String,
    val offeredVersion: FwVersion,
    val baseApplicationVersion: FwVersion,
    /** Version word @0x34 of the Application (unchanged from base). */
    val applicationHeaderVersion: FwVersion,
    val baseApplicationLength: Int,
    val parts: List<Part>,
) {
    class Part internal constructor(
        val component: Component,
        val version: String,
        val filename: String,
        private val data: ByteArray,
        /** JSON crc32 as written (unsigned 32-bit value). */
        val crc32: Long,
        val sha256: String,
        val identicalToBase: Boolean,
    ) {
        val type: Int get() = component.type
        val size: Int get() = data.size
        val label: String get() = "${component.label} $version"

        fun slice(offset: Int, length: Int): ByteArray = data.copyOfRange(offset, offset + length)

        /** Copy for the radio DFU (type 3 is handed to mcumgr whole). */
        fun copyBytes(): ByteArray = data.copyOf()

        /** Re-hash right before transfer: the bytes must still be the ones the pre-flight checked. */
        fun intact(): Boolean = sha256(data) == sha256
    }

    fun part(c: Component): Part = parts.first { it.component == c }
}

/** Result of the pre-flight. [verified] is non-null only when every check passed. */
class PreflightReport(val lines: List<String>, val errors: List<String>, val verified: VerifiedPackage?) {
    val ok: Boolean get() = verified != null && errors.isEmpty()

    fun text(): String =
        buildString {
            lines.forEach { appendLine(it) }
            if (errors.isNotEmpty()) {
                appendLine()
                appendLine("PRE-FLIGHT FAILED — nothing will be sent:")
                errors.forEach { appendLine("  ✗ $it") }
            } else {
                appendLine()
                appendLine("PRE-FLIGHT OK — the package may be sent.")
            }
        }
}

/**
 * HowToFlash §4 (+ §3.3e, §3.4). Fail-closed: any finding is an error and the result
 * carries no [VerifiedPackage]. Equivalent to scripts/validate_package.py --base, but
 * stricter: no bytes after a trailer, ZIP order == firmwares[] order with the JSON last,
 * local headers == JSON == bytes, Application length ≠ base, @0x34 unchanged, offered
 * version strictly newer.
 */
object Preflight {
    fun run(packageZip: ByteArray, baseZip: ByteArray): PreflightReport {
        val lines = mutableListOf<String>()
        val errors = mutableListOf<String>()
        fun ok(msg: String) = lines.add("  ✓ $msg")
        fun bad(msg: String) = errors.add(msg)

        val base =
            try {
                OtaZip.open(baseZip, "BASE")
            } catch (e: PackageError) {
                return PreflightReport(lines, listOf(e.message ?: e.toString()), null)
            }
        val pkg =
            try {
                OtaZip.open(packageZip, "PACKAGE")
            } catch (e: PackageError) {
                return PreflightReport(lines, listOf(e.message ?: e.toString()), null)
            }
        lines += "BASE  sha256 ${sha256(baseZip)}  package_version=${base.description.packageVersion}"
        lines += "PACKAGE sha256 ${sha256(packageZip)}  package_version=${pkg.description.packageVersion}"
        ok("both ZIPs unpack, JSON size/crc32 == bytes == central directory, Epson parts sealed, BT = MCUboot")

        // --- ZIP layout (§3.4) -------------------------------------------------------
        val names = pkg.entries.map { it.name }
        val declared = pkg.description.firmwares.map { it.filename }
        if (names.size != 5) bad("the ZIP has ${names.size} entries, it must have 5 (4 parts + JSON): $names")
        if (names.lastOrNull() != DESCRIPTION) bad("$DESCRIPTION is not the last ZIP entry (order $names)")
        if (names.filter { it != DESCRIPTION } != declared) bad("ZIP order ${names.filter { it != DESCRIPTION }} ≠ firmwares[] order $declared")
        else ok("ZIP order == firmwares[], JSON last")
        val fc = pkg.description.fileCount
        if (fc != 4 || pkg.description.firmwares.size != 4) bad("meta.file_count=$fc, firmwares=${pkg.description.firmwares.size} (must be 4)")
        else ok("meta.file_count == 4")

        // --- local headers == JSON == bytes (§4) ----------------------------------------
        for (e in pkg.entries) {
            if (e.usesDataDescriptor) {
                bad("${e.name}: the local header uses a data descriptor (CRC/size are not in the header)")
                continue
            }
            if (e.localCrc != e.cdCrc || e.localSize != e.cdSize || e.localCompressed != e.cdCompressed) {
                bad("${e.name}: local header (crc ${Epson.hex(e.localCrc)}, ${e.localSize} B) ≠ central directory (crc ${Epson.hex(e.cdCrc)}, ${e.cdSize} B)")
            }
        }
        for (p in pkg.parts) {
            val e = p.entry
            if (e.localSize != p.desc.size || e.localCrc != (p.desc.crc32 and 0xFFFFFFFFL)) {
                bad("${p.desc.filename}: JSON (size ${p.desc.size}, crc32 ${p.desc.crc32}) ≠ local header (size ${e.localSize}, crc ${e.localCrc})")
            }
            if (p.desc.crc32 < 0 || p.desc.crc32 > 0x7FFFFFFFL) {
                bad("${p.desc.filename}: crc32 ${p.desc.crc32} is not a positive int32 (official packages use no other values)")
            }
        }

        // --- unchanged parts byte-identical with BASE (§3.4) -----------------------------
        for (c in listOf(Component.BL1, Component.BL2, Component.BLUETOOTH)) {
            val p = pkg.part(c)
            val b = base.part(c)
            when {
                !p.bytes.contentEquals(b.bytes) -> bad("${c.label}: the bytes differ from the base (BL1/BL2/Bluetooth must not change)")
                p.desc != b.desc -> bad("${c.label}: JSON row ${p.desc} ≠ base ${b.desc}")
                else -> ok("${c.label} ${p.desc.version} identical to the base byte for byte (${p.desc.size} B, sha256 ${sha256(p.bytes).take(16)}…)")
            }
        }
        val bt = runCatching { OtaZip.checkBluetooth(pkg.part(Component.BLUETOOTH).bytes, "Bluetooth") }
        bt.onSuccess { ok("Bluetooth: $it (unchanged, not re-signed)") }.onFailure { bad(it.message ?: "Bluetooth") }

        // --- Application (§3.2, §3.3e) ----------------------------------------------------
        val app = pkg.part(Component.APPLICATION)
        val baseApp = base.part(Component.APPLICATION)
        val seal = Epson.sealViolations(2, app.bytes, "Application")
        if (seal.isEmpty()) ok("Application sealed: magic, load 0x12000, @0x24, trailer, residue 558161692, nothing after the trailer")
        errors += seal
        val ah = Epson.header(app.bytes)
        val bh = Epson.header(baseApp.bytes)
        if (app.bytes.size == baseApp.bytes.size) {
            bad("the Application has the same length as the base (${app.bytes.size} B): the watch would not read it (I2, §3.3b)")
        } else {
            ok("Application length ${app.bytes.size} B ≠ base ${baseApp.bytes.size} B")
        }
        if (ah == null || bh == null || ah.versionWord != bh.versionWord) {
            bad("version word @0x34 ${ah?.let { Epson.hex(it.versionWord) }} ≠ base ${bh?.let { Epson.hex(it.versionWord) }} (must not change)")
        } else {
            ok("@0x34 unchanged: ${Epson.hex(ah.versionWord)} (${ah.version})")
        }
        if (app.desc.filename != baseApp.desc.filename) {
            lines += "  · Application file name ${app.desc.filename} (base ${baseApp.desc.filename})"
        }

        // --- versions (§3.4, I1) ------------------------------------------------------------
        val offered = FwVersion.parse(app.desc.version)
        val metaOffered = FwVersion.parse(pkg.description.packageVersion)
        val baseAppV = FwVersion.parse(baseApp.desc.version)
        val baseMetaV = FwVersion.parse(base.description.packageVersion)
        when {
            offered == null -> bad("type 2 version \"${app.desc.version}\" is not X.Y.Z")
            baseAppV == null -> bad("base type 2 version \"${baseApp.desc.version}\" is not X.Y.Z")
            offered <= baseAppV -> bad("the offered Application version $offered is not higher than the base $baseAppV")
            else -> ok("type 2 version $offered > BASE $baseAppV")
        }
        when {
            metaOffered == null -> bad("meta.package_version \"${pkg.description.packageVersion}\" is not X.Y.Z")
            baseMetaV != null && metaOffered <= baseMetaV -> bad("meta.package_version $metaOffered is not higher than the base $baseMetaV")
            offered != null && metaOffered != offered -> bad("meta.package_version $metaOffered ≠ type 2 version $offered")
            else -> ok("meta.package_version $metaOffered")
        }

        // --- the line §4 requires --------------------------------------------------------
        val crcBytes = app.crc32
        lines +=
            "  type=2 Application ${app.desc.version}  ${app.desc.filename}  " +
            "size JSON=${app.desc.size} bytes=${app.bytes.size} ZIP=${app.entry.localSize}  " +
            "crc32 JSON=${app.desc.crc32} bytes=$crcBytes ZIP=${app.entry.localCrc}" +
            if (app.desc.size == app.bytes.size.toLong() && app.desc.crc32 == crcBytes && crcBytes == app.entry.localCrc) "  → MATCH" else "  → MISMATCH"
        lines += "  Application sha256 ${sha256(app.bytes)}"

        if (errors.isNotEmpty() || offered == null || baseAppV == null || ah == null) {
            return PreflightReport(lines, errors, null)
        }
        val parts =
            pkg.parts.map { p ->
                VerifiedPackage.Part(
                    component = p.component,
                    version = p.desc.version,
                    filename = p.desc.filename,
                    data = p.bytes.copyOf(),
                    crc32 = p.desc.crc32 and 0xFFFFFFFFL,
                    sha256 = sha256(p.bytes),
                    identicalToBase = p.component != Component.APPLICATION,
                )
            }
        return PreflightReport(
            lines,
            errors,
            VerifiedPackage(sha256(packageZip), offered, baseAppV, ah.version, baseApp.bytes.size, parts),
        )
    }
}
