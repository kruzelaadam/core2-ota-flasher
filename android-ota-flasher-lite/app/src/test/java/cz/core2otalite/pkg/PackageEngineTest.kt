package cz.core2otalite.pkg

import cz.core2otalite.pkg.PackageBuilder.AppForm
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class PackageEngineTest {
    private fun res(name: String): ByteArray =
        javaClass.classLoader!!.getResourceAsStream(name)!!.use { it.readBytes() }

    private val base = res("Explorer-fw_1.14.2-A-5174928.zip")
    private val corium = res("Explorer-fw_1.14.3-null.zip")
    private val old = res("Explorer-fw_1.13.44-A-58ee0fb.zip")

    private fun baseApp() = OtaZip.open(base, "base").part(Component.APPLICATION).bytes

    private fun expectError(fragment: String, block: () -> Unit) {
        try {
            block()
            fail("expected error containing \"$fragment\"")
        } catch (e: PackageError) {
            assertTrue("\"${e.message}\" should contain \"$fragment\"", e.message!!.contains(fragment))
        }
    }

    // --- §11 reference values, measured from the real 1.14.2 ---------------------------

    @Test
    fun referenceValuesOf1142() {
        val app = baseApp()
        assertEquals(276749, app.size)
        assertEquals(Epson.MAGIC, Epson.u32(app, 0x1C))
        assertEquals(Epson.MAGIC, Epson.u32(app, 0x28))
        assertEquals(0x12000L, Epson.u32(app, 0x20))
        assertEquals(0x55909L, Epson.u32(app, 0x24))
        assertEquals(0x010E0002L, Epson.u32(app, 0x34))
        assertEquals(0x28E90B9BL, Epson.u32(app, app.size - 4))
        assertEquals(558161692L, Epson.crc32(app))
        assertTrue(Epson.sealViolations(2, app, "app").isEmpty())
        assertEquals(FwVersion(1, 14, 2), Epson.header(app)!!.version)
    }

    @Test
    fun officialPackagesOpen() {
        for (zip in listOf(base, old)) {
            val p = OtaZip.open(zip, "official")
            assertEquals(listOf(0, 1, 2, 3), p.description.firmwares.map { it.type })
        }
    }

    // --- §3.3 seal ---------------------------------------------------------------------

    @Test
    fun specSealOfPaddedBodyReproducesCoriumApplicationExactly() {
        val coriumApp = OtaZip.open(corium, "corium").part(Component.APPLICATION).bytes
        val body = baseApp().copyOfRange(0, 276749 - 4) // original without its trailer
        val r = PackageBuilder.build(base, body, AppForm.BODY, "1.14.3", padBodyIfSameLength = true)
        val built = OtaZip.open(r.zip, "built").part(Component.APPLICATION).bytes
        assertEquals(276753, built.size)
        assertArrayEquals(coriumApp, built)
        assertEquals(558161692L, Epson.crc32(built))
        assertEquals(0x12000L + 276753 - 4, Epson.u32(built, 0x24))
        assertTrue(r.preflight.ok)
    }

    @Test
    fun sameLengthBodyIsRefusedWithoutPadding() {
        val body = baseApp().copyOfRange(0, 276749 - 4)
        expectError("same length") { PackageBuilder.build(base, body, AppForm.BODY, "1.14.3") }
    }

    @Test
    fun sealedInputIsTakenUnchanged() {
        val coriumApp = OtaZip.open(corium, "corium").part(Component.APPLICATION).bytes
        val r = PackageBuilder.build(base, coriumApp, AppForm.SEALED, "1.14.3")
        assertArrayEquals(coriumApp, OtaZip.open(r.zip, "built").part(Component.APPLICATION).bytes)
    }

    @Test
    fun sealedBodyGivenAsBodyIsRefused() {
        expectError("pick Sealed") { PackageBuilder.build(base, baseApp(), AppForm.BODY, "1.14.3") }
    }

    @Test
    fun originalApplicationIsRefusedForSameLength() {
        expectError("same length") { PackageBuilder.build(base, baseApp(), AppForm.SEALED, "1.14.3") }
    }

    // --- §10 anti-patterns -------------------------------------------------------------

    @Test
    fun suffixAfterTrailerIsRefused() {
        val withSuffix = baseApp() + "C2XF".toByteArray() + ByteArray(12)
        expectError("suffix") { PackageBuilder.build(base, withSuffix, AppForm.SEALED, "1.14.3") }
    }

    @Test
    fun bodyInputAlwaysEndsWithItsTrailer() {
        val coriumApp = OtaZip.open(corium, "corium").part(Component.APPLICATION).bytes
        val r = PackageBuilder.build(base, coriumApp.copyOfRange(0, coriumApp.size - 4), AppForm.BODY, "1.14.3")
        val app = OtaZip.open(r.zip, "built").part(Component.APPLICATION).bytes
        assertTrue(Epson.sealViolations(2, app, "app").isEmpty())
    }

    @Test
    fun versionWordChangeIsRefused() {
        val body = baseApp().copyOfRange(0, 276745) + byteArrayOf(-1, -1, -1, -1)
        Epson.putU32(body, 0x34, 0x010E0003L)
        expectError("@0x34") { PackageBuilder.build(base, body, AppForm.BODY, "1.14.3") }
    }

    @Test
    fun notNewerVersionIsRefused() {
        val coriumApp = OtaZip.open(corium, "corium").part(Component.APPLICATION).bytes
        expectError("higher") { PackageBuilder.build(base, coriumApp, AppForm.SEALED, "1.14.2") }
        expectError("higher") { PackageBuilder.build(base, coriumApp, AppForm.SEALED, "1.13.99") }
        expectError("X.Y.Z") { PackageBuilder.build(base, coriumApp, AppForm.SEALED, "1.14") }
    }

    @Test
    fun unsealedEditIsRefusedInSealedMode() {
        val coriumApp = OtaZip.open(corium, "corium").part(Component.APPLICATION).bytes.copyOf()
        coriumApp[0x1000] = (coriumApp[0x1000].toInt() xor 1).toByte()
        expectError("trailer") { PackageBuilder.build(base, coriumApp, AppForm.SEALED, "1.14.3") }
    }

    // --- §3.4 / §4 pre-flight ----------------------------------------------------------

    @Test
    fun builtPackageLayout() {
        val r = PackageBuilder.build(base, baseApp().copyOfRange(0, 276745), AppForm.BODY, "1.14.3", padBodyIfSameLength = true)
        val z = OtaZip.open(r.zip, "built")
        assertEquals(
            listOf("Bootloader1_v1.0.44.bin", "Bootloader2_v1.0.44.bin", "Application_v1.14.2.bin", "Bluetooth_v1.0.54.zip", DESCRIPTION),
            z.entries.map { it.name },
        )
        assertTrue(z.entries.none { it.usesDataDescriptor })
        assertEquals("1.14.3", z.description.packageVersion)
        assertEquals(4, z.description.fileCount)
        val app = z.description.entry(2)
        assertEquals("1.14.3", app.version)
        assertEquals(276753L, app.size)
        assertEquals(558161692L, app.crc32)
        assertEquals(OtaZip.open(base, "b").description.entry(3), z.description.entry(3))
        val v = r.preflight.verified!!
        assertEquals(FwVersion(1, 14, 3), v.offeredVersion)
        assertEquals(FwVersion(1, 14, 2), v.applicationHeaderVersion)
        assertTrue(r.preflight.lines.any { it.contains("type=2") && it.contains("MATCH") && !it.contains("MISMATCH") })
        // Exported for the cross-check with scripts/validate_package.py.
        java.io.File("build/tmp/built-1.14.3.zip").apply { parentFile?.mkdirs() }.writeBytes(r.zip)
        // Builder output is reproducible.
        val again = PackageBuilder.build(base, baseApp().copyOfRange(0, 276745), AppForm.BODY, "1.14.3", padBodyIfSameLength = true)
        assertArrayEquals(r.zip, again.zip)
    }

    @Test
    fun coriumPackagePassesPreflight() {
        val rep = Preflight.run(corium, base)
        assertTrue(rep.text(), rep.ok)
    }

    @Test
    fun officialPackageAgainstItselfFails() {
        val rep = Preflight.run(base, base)
        assertFalse(rep.ok)
        assertNull(rep.verified)
        assertTrue(rep.errors.any { it.contains("same length") })
        assertTrue(rep.errors.any { it.contains("is not higher") })
        assertTrue(rep.errors.any { it.contains("order") || it.contains("last") })
    }

    @Test
    fun wrongBaseFails() {
        val rep = Preflight.run(corium, old)
        assertFalse(rep.ok)
        assertTrue(rep.errors.any { it.contains("base") })
    }

    @Test
    fun dataDescriptorZipFails() {
        val z = OtaZip.open(corium, "c")
        val bos = ByteArrayOutputStream()
        ZipOutputStream(bos).use { out ->
            for (e in z.entries) {
                out.putNextEntry(ZipEntry(e.name)) // DEFLATED + data descriptor
                out.write(e.data)
                out.closeEntry()
            }
        }
        val rep = Preflight.run(bos.toByteArray(), base)
        assertFalse(rep.ok)
        assertTrue(rep.errors.any { it.contains("data descriptor") })
    }

    @Test
    fun changedBootloaderFails() {
        val z = OtaZip.open(corium, "c")
        val bl1 = z.part(Component.BL1).bytes.copyOfRange(0, z.part(Component.BL1).bytes.size - 4)
        bl1[0x500] = (bl1[0x500].toInt() xor 1).toByte()
        val resealed = Epson.seal(0, bl1) // still a valid image, but not BASE's
        val entries = z.entries.map { e -> e.name to if (e.name.startsWith("Bootloader1")) resealed else e.data }
        val rep = Preflight.run(RawZip.writeStored(entries, 0L), base)
        assertFalse(rep.ok)
        assertTrue(rep.errors.any { it.contains("Bootloader1") })
    }

    @Test
    fun verifiedPartsAreSlicesOfTheCheckedBytes() {
        val rep = Preflight.run(corium, base)
        val app = rep.verified!!.part(Component.APPLICATION)
        val coriumApp = OtaZip.open(corium, "corium").part(Component.APPLICATION).bytes
        assertArrayEquals(coriumApp.copyOfRange(100, 612), app.slice(100, 512))
        assertTrue(app.intact())
        assertNotNull(rep.verified)
    }

    @Test
    fun originalFirmwareUnderHigherVersion() {
        val r = PackageBuilder.buildOriginal(base, "1.14.3")
        val z = OtaZip.open(r.zip, "built")
        val app = z.part(Component.APPLICATION).bytes
        val orig = baseApp()
        assertEquals(orig.size + 4, app.size)
        // Code identical apart from the @0x24 end field; then 4 bytes of 0xFF before the new trailer.
        assertArrayEquals(orig.copyOfRange(0, 0x24), app.copyOfRange(0, 0x24))
        assertArrayEquals(orig.copyOfRange(0x28, orig.size - 4), app.copyOfRange(0x28, orig.size - 4))
        assertArrayEquals(byteArrayOf(-1, -1, -1, -1), app.copyOfRange(orig.size - 4, orig.size))
        assertEquals("1.14.3", z.description.packageVersion)
        assertTrue(r.preflight.ok)
        expectError("higher") { PackageBuilder.buildOriginal(base, "1.14.2") }
    }
}
