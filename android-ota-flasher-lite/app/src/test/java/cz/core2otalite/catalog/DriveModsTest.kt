package cz.core2otalite.catalog

import cz.core2otalite.pkg.Component
import cz.core2otalite.pkg.FwVersion
import cz.core2otalite.pkg.OtaZip
import cz.core2otalite.pkg.PackageBuilder
import cz.core2otalite.pkg.PackageError
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class DriveModsTest {
    private fun res(name: String): ByteArray = javaClass.classLoader!!.getResourceAsStream(name)!!.use { it.readBytes() }

    private val html =
        """<div class="flip-entries"><div class="flip-entry" id="entry-1FolderIdForTheTestOnly000000000" tabindex="0" role="link"><div class="flip-entry-info"><a href="https://drive.google.com/drive/folders/1FolderIdForTheTestOnly000000000" target="_blank"><div class="flip-entry-title">Corium_1.0.4</div></a></div></div>""" +
            """<div class="flip-entry" id="entry-1FileIdForTheTestOnly00000000000" tabindex="0" role="link"><div class="flip-entry-info"><a href="https://drive.google.com/file/d/1FileIdForTheTestOnly00000000000/view?usp=drive_web" target="_blank"><img alt="As is"/><div class="flip-entry-title">Application_v1.14.2-corium124.bin</div></a></div></div>""" +
            """<div class="flip-entry" id="entry-1AbCdEfGhIjKlMnOpQr" tabindex="0" role="link"><div class="flip-entry-info"><a href="https://docs.google.com/document/d/1AbCdEfGhIjKlMnOpQr/edit" target="_blank"><div class="flip-entry-title">Notes &amp; more</div></a></div></div>"""

    @Test
    fun parsesFoldersAndFilesAndSkipsDocs() {
        val e = DriveMods.parseFolder(html)
        assertEquals(2, e.size)
        assertTrue(e[0].isFolder)
        assertEquals("Corium_1.0.4", e[0].name)
        assertEquals("1FileIdForTheTestOnly00000000000", e[1].id)
        assertEquals("Application_v1.14.2-corium124.bin", e[1].name)
    }

    @Test
    fun decodesUtf8AndWindows1252() {
        assertEquals("· a\nb", DriveMods.decodeText("﻿· a\r\nb".toByteArray(Charsets.UTF_8)))
        assertEquals("· 25 °C", DriveMods.decodeText(byteArrayOf(0xB7.toByte(), 0x20, 0x32, 0x35, 0x20, 0xB0.toByte(), 0x43)))
    }

    @Test
    fun titleComesFromNotesElseFolder() {
        val m = ModRelease("f", "Corium_1.1.2", "b", "x.bin", "n", "Corium 1.2.0 Release Notes\n20.12.2026\n")
        assertEquals("Corium 1.2.0", m.title)
        assertEquals(FwVersion(1, 2, 0), m.sortKey)
        assertEquals("Corium 1.0.4", m.copy(folderName = "Corium_1.0.4", notes = null).title)
    }

    @Test
    fun imageChecks() {
        val app = OtaZip.open(res("Explorer-fw_1.14.2-A-5174928.zip"), "b").part(Component.APPLICATION).bytes
        assertNull(DriveMods.checkImage(app))
        assertEquals(FwVersion(1, 14, 2), DriveMods.builtFor(app))
        val broken = app.copyOf().also { it[100] = (it[100] + 1).toByte() }
        assertNotNull(DriveMods.checkImage(broken))
    }

    /** A modified Application built on 1.14.2 must never be packed with official 1.13.44 (and vice versa). */
    @Test
    fun applicationOfOtherVersionIsRefused() {
        val b1142 = res("Explorer-fw_1.14.2-A-5174928.zip")
        val b1344 = res("Explorer-fw_1.13.44-A-58ee0fb.zip")
        val mod1142 = OtaZip.open(res("Explorer-fw_1.14.3-null.zip"), "m").part(Component.APPLICATION).bytes
        val app1344 = OtaZip.open(b1344, "o").part(Component.APPLICATION).bytes
        for ((base, app, offered) in listOf(Triple(b1344, mod1142, "1.13.45"), Triple(b1142, app1344, "1.14.3"))) {
            try {
                PackageBuilder.build(base, app, PackageBuilder.AppForm.SEALED, offered)
                fail("mismatched version was accepted")
            } catch (e: PackageError) {
                assertTrue(e.message!!, e.message!!.contains("0x34"))
            }
        }
    }
}
