package cz.core2otalite.pkg

/**
 * HowToFlash §1, §3.3, §3.4: BASE package + modified Application + offered version →
 * OTA ZIP. The result is always passed through [Preflight] before it is returned.
 *
 * Only the Application may differ from BASE. A SEALED input is taken as an opaque blob
 * and never re-sealed or edited; a BODY input is sealed exactly once by [Epson.seal].
 */
object PackageBuilder {
    enum class AppForm {
        /** Finished image whose last 4 bytes are its CRC trailer. Must already satisfy §3.3e. */
        SEALED,

        /** Image without trailer (length L−4). The builder writes @0x24 and appends the trailer. */
        BODY,
    }

    class Result(val zip: ByteArray, val log: List<String>, val preflight: PreflightReport)

    /** 4 bytes of erased-flash value, inserted at the end of the BODY (before the trailer). */
    private val NEUTRAL_PAD = byteArrayOf(-1, -1, -1, -1)

    /** Fixed DOS time for every entry: the built ZIP is reproducible. 2026-01-01 00:00 local. */
    private val ENTRY_TIME = java.util.GregorianCalendar(2026, 0, 1, 0, 0, 0).timeInMillis

    fun build(
        baseZip: ByteArray,
        application: ByteArray,
        form: AppForm,
        offeredVersion: String,
        padBodyIfSameLength: Boolean = false,
        packageInfo: String? = null,
    ): Result {
        val log = mutableListOf<String>()
        val base = OtaZip.open(baseZip, "BASE")
        val baseApp = base.part(Component.APPLICATION)
        val baseHeader = Epson.header(baseApp.bytes)!!
        log += "BASE ${base.description.packageVersion}: Application ${baseApp.bytes.size} B, @0x34 ${Epson.hex(baseHeader.versionWord)}"

        val offered = FwVersion.parse(offeredVersion) ?: throw PackageError("the offered version \"$offeredVersion\" is not in the form X.Y.Z")
        val baseV = FwVersion.parse(baseApp.desc.version) ?: throw PackageError("base Application version \"${baseApp.desc.version}\" is not X.Y.Z")
        if (offered <= baseV) throw PackageError("the offered version $offered must be higher than the base $baseV")

        val sealed: ByteArray =
            when (form) {
                AppForm.SEALED -> {
                    val v = Epson.sealViolations(2, application, "Application")
                    if (v.isNotEmpty()) {
                        throw PackageError("the input is not sealed correctly (the tool does not re-seal sealed images; if it has no trailer pick Body): " + v.joinToString("; "))
                    }
                    log += "Application: sealed input ${application.size} B taken unchanged"
                    application.copyOf()
                }
                AppForm.BODY -> {
                    if (application.size < Epson.HEADER_LEN) throw PackageError("the Application body is shorter than the header")
                    if (Epson.crc32(application) == Epson.CRC_RESIDUE) {
                        throw PackageError("the input already ends with a valid trailer: it looks like a sealed image, pick Sealed")
                    }
                    var body = application
                    if (body.size + 4 == baseApp.bytes.size) {
                        if (!padBodyIfSameLength) {
                            throw PackageError(
                                "the sealed image would have the same length as the base (${baseApp.bytes.size} B) and the watch would not read it. " +
                                    "Change the body length, or turn on the 4-byte 0xFF padding.",
                            )
                        }
                        body = body + NEUTRAL_PAD
                        log += "body padded with 4 bytes of 0xFF at the end (inside the body, before the trailer)"
                    }
                    checkBodyHeader(body, baseHeader)
                    val s = Epson.seal(2, body)
                    log += "Application sealed: L=${s.size} B, @0x24=${Epson.hex(Epson.u32(s, Epson.OFF_END))}, trailer=${Epson.hex(Epson.u32(s, s.size - 4))}"
                    s
                }
            }
        if (sealed.size == baseApp.bytes.size) {
            throw PackageError("the Application has the same length as the base (${sealed.size} B): the watch would not read it (I2)")
        }
        val h = Epson.header(sealed)!!
        if (h.versionWord != baseHeader.versionWord) {
            throw PackageError("@0x34 Application ${Epson.hex(h.versionWord)} ≠ base ${Epson.hex(baseHeader.versionWord)}: the version word must not change")
        }

        val firmwares =
            base.description.firmwares.map { fw ->
                if (fw.type == Component.APPLICATION.type) {
                    fw.copy(version = offered.toString(), size = sealed.size.toLong(), crc32 = Epson.crc32(sealed))
                } else {
                    fw
                }
            }
        val desc =
            Description(
                packageInfo = packageInfo ?: base.description.packageInfo,
                fileCount = 4,
                packageVersion = offered.toString(),
                firmwares = firmwares,
            )
        val blobs = base.parts.associate { it.desc.filename to it.bytes }.toMutableMap()
        blobs[baseApp.desc.filename] = sealed
        val entries = firmwares.map { it.filename to blobs.getValue(it.filename) } + (DESCRIPTION to desc.toJson().toByteArray(Charsets.UTF_8))
        val zip = RawZip.writeStored(entries, ENTRY_TIME)
        log += "ZIP: ${entries.joinToString(", ") { it.first }} (STORED, JSON last), ${zip.size} B"

        val report = Preflight.run(zip, baseZip)
        if (!report.ok) throw PackageError("the built package failed the pre-flight:\n" + report.errors.joinToString("\n"))
        return Result(zip, log, report)
    }

    /**
     * Official firmware under a higher offered version. The official Application has the base
     * length, which the watch would not read (I2), so its body (trailer removed) is padded with
     * 4 bytes of 0xFF and sealed again; code and the other three parts stay byte-identical.
     */
    fun buildOriginal(baseZip: ByteArray, offeredVersion: String): Result {
        val app = OtaZip.open(baseZip, "BASE").part(Component.APPLICATION).bytes
        val r = build(baseZip, app.copyOfRange(0, app.size - 4), AppForm.BODY, offeredVersion, padBodyIfSameLength = true)
        return Result(r.zip, listOf("original firmware: official Application body + 4 B 0xFF, re-sealed") + r.log, r.preflight)
    }

    /** §3.3a: header of the BODY before sealing (load, magic, @0x34 as in BASE). */
    private fun checkBodyHeader(body: ByteArray, base: Epson.Header) {
        val m1 = Epson.u32(body, Epson.OFF_MAGIC1)
        val m2 = Epson.u32(body, Epson.OFF_MAGIC2)
        if (m1 != Epson.MAGIC || m2 != Epson.MAGIC) throw PackageError("body: magic @0x1C/@0x28 ${Epson.hex(m1)}/${Epson.hex(m2)} ≠ ${Epson.hex(Epson.MAGIC)}")
        val load = Epson.u32(body, Epson.OFF_LOAD)
        if (load != 0x12000L) throw PackageError("body: load @0x20 ${Epson.hex(load)} ≠ 0x00012000")
        val ver = Epson.u32(body, Epson.OFF_VERSION)
        if (ver != base.versionWord) throw PackageError("body: @0x34 ${Epson.hex(ver)} ≠ base ${Epson.hex(base.versionWord)}: the version word must not change")
    }
}
