package cz.core2otalite.catalog

import android.content.Context
import cz.core2otalite.BuildConfig
import cz.core2otalite.pkg.Component
import cz.core2otalite.pkg.FwVersion
import cz.core2otalite.pkg.OtaZip
import cz.core2otalite.pkg.PackageError
import cz.core2otalite.pkg.sha256
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** One official Core 2 (Explorer A) firmware package from Suunto's catalog. */
data class OfficialFirmware(
    val version: FwVersion,
    val url: String,
    val uploadDate: String?,
) {
    val fileName: String get() = url.substringAfterLast('/')
}

/**
 * Suunto's firmware catalog (the endpoint the stock app uses) and the local store of downloaded
 * packages. The list is refreshed on every app start and cached for offline use. Only HTTPS URLs on
 * Suunto's firmware host with a plain `Explorer-fw_X.Y.Z-A-<id>.zip` name are accepted.
 */
class FirmwareCatalog(context: Context, private val http: OkHttpClient) {
    private val dir = File(context.filesDir, "firmware").apply { mkdirs() }
    private val cacheFile = File(dir, "catalog.json")

    /** Last known list: cached catalog, else the built-in fallback. Newest first. */
    fun cached(): List<OfficialFirmware> = runCatching { parse(JSONArray(cacheFile.readText())) }.getOrNull()?.takeIf { it.isNotEmpty() } ?: FALLBACK

    /** Fetches the catalog from Suunto and caches it. Throws when it cannot be read. */
    fun refresh(): List<OfficialFirmware> {
        check(BuildConfig.SUUNTO_APPKEY.isNotBlank()) { "no catalog key in this build" }
        val url = "$HOST/firmware/devices/Explorer/A/history?appkey=${BuildConfig.SUUNTO_APPKEY}"
        val body =
            http.newCall(Request.Builder().url(url).build()).execute().use { r ->
                if (!r.isSuccessful) error("catalog HTTP ${r.code}")
                r.body?.string() ?: error("empty catalog response")
            }
        val arr = JSONArray(body)
        val list = parse(arr)
        if (list.isEmpty()) error("catalog lists no Core 2 firmware")
        runCatching {
            val tmp = File(dir, "catalog.json.tmp")
            tmp.writeText(arr.toString())
            tmp.renameTo(cacheFile)
        }
        return list
    }

    fun file(fw: OfficialFirmware): File = File(dir, fw.fileName)

    private fun shaFile(fw: OfficialFirmware): File = File(dir, fw.fileName + ".sha256")

    fun isDownloaded(fw: OfficialFirmware): Boolean = file(fw).isFile && shaFile(fw).isFile

    /** Bytes of a downloaded package; the stored SHA-256 must still match. */
    fun load(fw: OfficialFirmware): ByteArray {
        val bytes = file(fw).readBytes()
        val expected = shaFile(fw).readText().trim()
        if (sha256(bytes) != expected) {
            delete(fw)
            error("stored ${fw.fileName} is corrupted and was deleted; download it again")
        }
        return bytes
    }

    fun delete(fw: OfficialFirmware) {
        file(fw).delete()
        shaFile(fw).delete()
    }

    /** Downloads, verifies and stores [fw]. Returns the verified bytes. */
    fun download(fw: OfficialFirmware): ByteArray {
        val bytes =
            http.newCall(Request.Builder().url(fw.url).build()).execute().use { r ->
                if (!r.isSuccessful) error("HTTP ${r.code}")
                r.body?.bytes() ?: error("empty response")
            }
        verify(fw, bytes)
        val tmp = File(dir, fw.fileName + ".tmp")
        tmp.writeBytes(bytes)
        shaFile(fw).writeText(sha256(bytes))
        if (!tmp.renameTo(file(fw))) {
            tmp.delete()
            shaFile(fw).delete()
            error("cannot store ${fw.fileName}")
        }
        return bytes
    }

    companion object {
        private const val HOST = "https://devices.suunto-operations.com"
        private val NAME = Regex("""Explorer-fw_(\d+\.\d+\.\d+)-A-[0-9A-Za-z]+\.zip""")

        /** Packages whose SHA-256 this project has checked; a download must match exactly. */
        val KNOWN_SHA256 =
            mapOf(
                "1.14.2" to "9fb483956941fa29527ffae06f65afadbfc09df019af8e478f3241b57b09e89d",
                "1.13.44" to "cdf43a50046793a8f8846c22f65c99918888bd071e112dda989031b8eb80abf9",
            )

        /** Used until the catalog has been read once (no network, no key). */
        val FALLBACK =
            listOf(
                OfficialFirmware(FwVersion(1, 14, 2), "$HOST/firmwares/Explorer-fw_1.14.2-A-5174928.zip", "2026-11-10"),
                OfficialFirmware(FwVersion(1, 13, 44), "$HOST/firmwares/Explorer-fw_1.13.44-A-58ee0fb.zip", "2026-08-31"),
                OfficialFirmware(FwVersion(1, 13, 38), "$HOST/firmwares/Explorer-fw_1.13.38-A-5a5259f.zip", null),
            )

        fun parse(arr: JSONArray): List<OfficialFirmware> =
            buildList {
                for (i in 0 until arr.length()) {
                    val o: JSONObject = arr.optJSONObject(i) ?: continue
                    val url = o.optString("LatestFirmwareURI")
                    val m = NAME.matchEntire(url.substringAfterLast('/')) ?: continue
                    if (!url.startsWith("$HOST/firmwares/")) continue
                    val v = FwVersion.parse(o.optString("LatestFirmwareVersion")) ?: continue
                    if (v.toString() != m.groupValues[1]) continue
                    add(OfficialFirmware(v, url, o.optString("FirmwareUploadDate").take(10).ifBlank { null }))
                }
            }.distinctBy { it.version }.sortedByDescending { it.version }

        /** Known hash must match; otherwise the package must parse and its Application must be [fw]'s version. */
        fun verify(fw: OfficialFirmware, bytes: ByteArray) {
            val sha = sha256(bytes)
            KNOWN_SHA256[fw.version.toString()]?.let {
                if (sha != it) error("SHA-256 $sha does not match the known $it, file rejected")
                return
            }
            val app =
                try {
                    OtaZip.open(bytes, fw.fileName).part(Component.APPLICATION)
                } catch (e: PackageError) {
                    error("not a valid Core 2 package: ${e.message}")
                }
            if (FwVersion.parse(app.desc.version) != fw.version) {
                error("package says Application ${app.desc.version}, catalog says ${fw.version}, file rejected")
            }
        }
    }
}
