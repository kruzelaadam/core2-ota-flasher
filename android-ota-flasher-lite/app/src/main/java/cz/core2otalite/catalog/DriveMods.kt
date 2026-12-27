package cz.core2otalite.catalog

import android.content.Context
import cz.core2otalite.BuildConfig
import cz.core2otalite.pkg.Epson
import cz.core2otalite.pkg.FwVersion
import cz.core2otalite.pkg.sha256
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction

/** One modified Application from the shared Google Drive folder: one subfolder = one release. */
data class ModRelease(
    val folderId: String,
    val folderName: String,
    val binId: String,
    val binName: String,
    val notesId: String?,
    /** Release notes as published (UTF-8 or Windows-1252, any line ends). */
    val notes: String?,
) {
    /** "Corium 1.2.4": the notes' first line without "Release Notes", else the folder name. */
    val title: String
        get() {
            val first = notes?.lineSequence()?.map { it.trim() }?.firstOrNull { it.isNotEmpty() }
            val fromNotes = first?.takeIf { it.contains("release notes", true) }?.replace(Regex("(?i)\\s*release notes\\s*"), "")?.trim()
            return fromNotes?.takeIf { it.isNotEmpty() } ?: folderName.replace('_', ' ').trim()
        }

    /** Last X.Y.Z in the title, for sorting (newest first). */
    val sortKey: FwVersion? get() = Regex("""\d+\.\d+\.\d+""").findAll(title).lastOrNull()?.value?.let(FwVersion::parse)

    fun toJson(): JSONObject =
        JSONObject().put("folderId", folderId).put("folderName", folderName).put("binId", binId).put("binName", binName)
            .put("notesId", notesId ?: JSONObject.NULL).put("notes", notes ?: JSONObject.NULL)

    companion object {
        fun fromJson(o: JSONObject) =
            ModRelease(
                o.getString("folderId"), o.getString("folderName"), o.getString("binId"), o.getString("binName"),
                o.optString("notesId").takeIf { !o.isNull("notesId") && it.isNotEmpty() },
                o.optString("notes").takeIf { !o.isNull("notes") },
            )
    }
}

/**
 * Reads the public Drive folder through its embedded folder view (no API key, no sign-in) and
 * downloads files through the public download endpoint. The list is cached for offline use;
 * downloaded binaries are kept with their SHA-256 and checked again on every load.
 */
class DriveMods(context: Context, private val http: OkHttpClient) {
    private val dir = File(context.filesDir, "mods").apply { mkdirs() }
    private val cacheFile = File(dir, "list.json")

    fun cached(): List<ModRelease> =
        runCatching {
            val arr = JSONArray(cacheFile.readText())
            (0 until arr.length()).map { ModRelease.fromJson(arr.getJSONObject(it)) }
        }.getOrDefault(emptyList())

    fun refresh(): List<ModRelease> {
        val root = BuildConfig.DRIVE_FOLDER_ID
        check(root.isNotBlank()) { "no firmware folder is configured in this build" }
        val folders = listFolder(root).filter { it.isFolder }
        if (folders.isEmpty()) error("the shared folder is empty or not reachable")
        val list =
            folders.mapNotNull { f ->
                val files = listFolder(f.id).filter { !it.isFolder }
                val bin = files.firstOrNull { it.name.endsWith(".bin", true) } ?: return@mapNotNull null
                val notes = files.firstOrNull { it.name.endsWith(".txt", true) }
                ModRelease(f.id, f.name, bin.id, bin.name, notes?.id, notes?.let { runCatching { decodeText(download(it.id, MAX_NOTES)) }.getOrNull() })
            }.sortedWith(compareByDescending<ModRelease> { it.sortKey }.thenByDescending { it.folderName })
        if (list.isEmpty()) error("no firmware found in the shared folder")
        runCatching {
            val tmp = File(dir, "list.json.tmp")
            tmp.writeText(JSONArray(list.map { it.toJson() }).toString())
            tmp.renameTo(cacheFile)
        }
        return list
    }

    private fun binFile(m: ModRelease) = File(dir, "${m.binId}.bin")

    private fun shaFile(m: ModRelease) = File(dir, "${m.binId}.sha256")

    /** The modified Application, from the local store or downloaded now. Always a correctly sealed image. */
    fun application(m: ModRelease): ByteArray {
        val f = binFile(m)
        if (f.isFile && shaFile(m).isFile) {
            val b = f.readBytes()
            if (sha256(b) == shaFile(m).readText().trim() && checkImage(b) == null) return b
            f.delete()
            shaFile(m).delete()
        }
        val b = download(m.binId, MAX_BIN)
        checkImage(b)?.let { error("${m.binName} is not a valid Core 2 Application: $it") }
        val tmp = File(dir, "${m.binId}.tmp")
        tmp.writeBytes(b)
        shaFile(m).writeText(sha256(b))
        if (!tmp.renameTo(f)) tmp.delete()
        return b
    }

    private fun download(id: String, max: Int): ByteArray {
        require(ID.matches(id)) { "bad file id" }
        val url = "https://drive.usercontent.google.com/download?id=$id&export=download&confirm=t"
        return http.newCall(Request.Builder().url(url).build()).execute().use { r ->
            if (!r.isSuccessful) error("download HTTP ${r.code}")
            val type = r.header("Content-Type").orEmpty()
            if (type.startsWith("text/html")) error("Google Drive did not allow the download (try again later)")
            val body = r.body ?: error("empty download")
            if (body.contentLength() > max) error("file too large")
            val bytes = body.byteStream().use { readUpTo(it, max + 1) }
            if (bytes.size > max) error("file too large")
            bytes
        }
    }

    private fun readUpTo(input: java.io.InputStream, limit: Int): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        val buf = ByteArray(16 * 1024)
        while (out.size() < limit) {
            val n = input.read(buf, 0, minOf(buf.size, limit - out.size()))
            if (n < 0) break
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }

    internal class Entry(val id: String, val name: String, val isFolder: Boolean)

    private fun listFolder(id: String): List<Entry> {
        require(ID.matches(id)) { "bad folder id" }
        val html =
            http.newCall(Request.Builder().url("https://drive.google.com/embeddedfolderview?id=$id").build()).execute().use { r ->
                if (!r.isSuccessful) error("Google Drive HTTP ${r.code}")
                r.body?.string() ?: error("empty folder page")
            }
        return parseFolder(html)
    }

    companion object {
        private val ID = Regex("[A-Za-z0-9_-]{10,100}")
        private const val MAX_BIN = 2 * 1024 * 1024
        private const val MAX_NOTES = 256 * 1024
        private val ENTRY =
            Regex("""<div class="flip-entry" id="entry-([A-Za-z0-9_-]+)".*?<a href="([^"]+)".*?<div class="flip-entry-title">([^<]*)</div>""", RegexOption.DOT_MATCHES_ALL)

        internal fun parseFolder(html: String): List<Entry> =
            ENTRY.findAll(html).mapNotNull { m ->
                val (id, href, title) = m.destructured
                val name = unescape(title).trim()
                when {
                    href.contains("/drive/folders/$id") -> Entry(id, name, true)
                    href.contains("/file/d/$id") -> Entry(id, name, false)
                    else -> null // Google Docs and other non-file entries
                }
            }.toList()

        private fun unescape(s: String) =
            s.replace("&amp;", "&").replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"").replace("&#39;", "'")
                .replace(Regex("&#(\\d+);")) { it.groupValues[1].toInt().toChar().toString() }

        /** UTF-8 (with or without BOM); anything that is not valid UTF-8 is read as Windows-1252. */
        fun decodeText(b: ByteArray): String {
            val text =
                try {
                    Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT)
                        .decode(ByteBuffer.wrap(b)).toString()
                } catch (_: CharacterCodingException) {
                    String(b, Charset.forName("windows-1252"))
                }
            return text.removePrefix("﻿").replace("\r\n", "\n").replace('\r', '\n')
        }

        /** Null when [b] is a sealed Core 2 Application image (magic, load address, end address, CRC trailer). */
        fun checkImage(b: ByteArray): String? {
            if (b.size < Epson.HEADER_LEN + 4) return "too short"
            return Epson.sealViolations(2, b, "Application").takeIf { it.isNotEmpty() }?.joinToString("; ")
        }

        /** Suunto firmware the image is built on (header word @0x34). */
        fun builtFor(b: ByteArray): FwVersion = FwVersion.fromWord(Epson.u32(b, Epson.OFF_VERSION))
    }
}
