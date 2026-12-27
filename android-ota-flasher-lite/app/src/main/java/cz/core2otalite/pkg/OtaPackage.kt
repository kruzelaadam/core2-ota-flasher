package cz.core2otalite.pkg

import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest

const val DESCRIPTION = "firmwareDescription.json"
const val MCUBOOT_MAGIC = 0x96F3B83DL

/** firmwareDescription.json `type` values. §3.1 */
enum class Component(val type: Int, val label: String) {
    BL1(0, "Bootloader1"),
    BL2(1, "Bootloader2"),
    APPLICATION(2, "Application"),
    BLUETOOTH(3, "Bluetooth"),
    ;

    val isEpson: Boolean get() = this != BLUETOOTH

    companion object {
        fun of(type: Int): Component? = entries.firstOrNull { it.type == type }
    }
}

fun sha256(b: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }

/** One `firmwares[]` row as written in the JSON. */
data class DescEntry(val type: Int, val version: String, val filename: String, val size: Long, val crc32: Long)

/** firmwareDescription.json, parsed strictly. Unknown keys are refused (they could not be carried over faithfully). */
data class Description(
    val packageInfo: String?,
    val fileCount: Int?,
    val packageVersion: String?,
    val firmwares: List<DescEntry>,
) {
    fun entry(type: Int): DescEntry = firmwares.first { it.type == type }

    /** Deterministic serialization: fixed key order, 2-space indent. */
    fun toJson(): String =
        buildString {
            append("{\n  \"meta\": {\n")
            val meta = buildList {
                packageInfo?.let { add("\"package_info\": ${q(it)}") }
                fileCount?.let { add("\"file_count\": $it") }
                packageVersion?.let { add("\"package_version\": ${q(it)}") }
            }
            append(meta.joinToString(",\n") { "    $it" })
            append("\n  },\n  \"firmwares\": [\n")
            append(
                firmwares.joinToString(",\n") { f ->
                    "    {\n      \"type\": ${f.type},\n      \"version\": ${q(f.version)},\n" +
                        "      \"filename\": ${q(f.filename)},\n      \"size\": ${f.size},\n      \"crc32\": ${f.crc32}\n    }"
                },
            )
            append("\n  ]\n}")
        }

    companion object {
        private val META_KEYS = setOf("package_info", "file_count", "package_version")
        private val FW_KEYS = setOf("type", "version", "filename", "size", "crc32")

        private fun q(s: String): String =
            buildString {
                append('"')
                for (c in s) {
                    when {
                        c == '"' -> append("\\\"")
                        c == '\\' -> append("\\\\")
                        c == '\n' -> append("\\n")
                        c == '\r' -> append("\\r")
                        c == '\t' -> append("\\t")
                        c < ' ' -> append("\\u%04x".format(c.code))
                        else -> append(c)
                    }
                }
                append('"')
            }

        fun parse(bytes: ByteArray, label: String): Description {
            val text =
                runCatching { Charsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(bytes)).toString() }
                    .getOrElse { throw PackageError("$label: $DESCRIPTION is not UTF-8") }
            val root = runCatching { JSONObject(text) }.getOrElse { throw PackageError("$label: $DESCRIPTION is not JSON (${it.message})") }
            val extraRoot = root.keys().asSequence().toSet() - setOf("meta", "firmwares")
            if (extraRoot.isNotEmpty()) throw PackageError("$label: $DESCRIPTION has unknown keys $extraRoot")
            val meta = root.optJSONObject("meta") ?: JSONObject()
            val extraMeta = meta.keys().asSequence().toSet() - META_KEYS
            if (extraMeta.isNotEmpty()) throw PackageError("$label: meta has unknown keys $extraMeta")
            val arr: JSONArray = root.optJSONArray("firmwares") ?: throw PackageError("$label: firmwares[] is missing")
            val fws =
                (0 until arr.length()).map { i ->
                    val o = arr.optJSONObject(i) ?: throw PackageError("$label: firmwares[$i] is not an object")
                    val extra = o.keys().asSequence().toSet() - FW_KEYS
                    if (extra.isNotEmpty()) throw PackageError("$label: firmwares[$i] has unknown keys $extra")
                    for (k in FW_KEYS) if (!o.has(k)) throw PackageError("$label: firmwares[$i] has no \"$k\"")
                    DescEntry(
                        type = o.getInt("type"),
                        version = o.get("version").toString(),
                        filename = o.getString("filename"),
                        size = o.getLong("size"),
                        crc32 = o.getLong("crc32"),
                    )
                }
            return Description(
                packageInfo = if (meta.has("package_info")) meta.get("package_info").toString() else null,
                fileCount = if (meta.has("file_count")) meta.getInt("file_count") else null,
                packageVersion = if (meta.has("package_version")) meta.get("package_version").toString() else null,
                firmwares = fws,
            )
        }
    }
}

/** A component read from a ZIP: JSON row + the real bytes + the ZIP entry it came from. */
class PartData(val desc: DescEntry, val entry: RawZip.Entry) {
    val component: Component get() = Component.of(desc.type)!!
    val bytes: ByteArray get() = entry.data
    val crc32: Long get() = Epson.crc32(entry.data)
}

/**
 * A ZIP opened and checked for internal consistency (any OTA ZIP, official or built):
 * root-level unique names, JSON present, types 0..3 once each, every listed file present,
 * JSON size/crc32 == bytes == central directory, Epson parts sealed strictly, Bluetooth
 * part is a nested ZIP with manifest.json + MCUboot image.
 */
class OtaZip(val label: String, val zip: ByteArray, val entries: List<RawZip.Entry>, val description: Description, val parts: List<PartData>) {
    fun part(c: Component): PartData = parts.first { it.desc.type == c.type }

    companion object {
        fun open(zip: ByteArray, label: String): OtaZip {
            val entries = RawZip.read(zip, label)
            val seen = HashSet<String>()
            for (e in entries) {
                if (e.name.isBlank() || e.name.contains('/') || e.name.contains('\\') || e.name == "." || e.name == "..") {
                    throw PackageError("$label: entry \"${e.name}\" is not in the ZIP root")
                }
                if (!seen.add(e.name)) throw PackageError("$label: \"${e.name}\" is in the ZIP twice")
                if (e.localName != e.name) throw PackageError("$label: local header name \"${e.localName}\" ≠ \"${e.name}\"")
            }
            val byName = entries.associateBy { it.name }
            val descEntry = byName[DESCRIPTION] ?: throw PackageError("$label: $DESCRIPTION is missing")
            val desc = Description.parse(descEntry.data, label)
            val types = desc.firmwares.map { it.type }
            if (types.sorted() != listOf(0, 1, 2, 3)) throw PackageError("$label: firmwares[] must have type 0,1,2,3 exactly once (has $types)")
            if (desc.firmwares.map { it.filename }.toSet().size != 4) throw PackageError("$label: two components share one file")
            val parts =
                desc.firmwares.map { fw ->
                    val e = byName[fw.filename] ?: throw PackageError("$label: ${fw.filename} is in the JSON but not in the ZIP")
                    val p = PartData(fw, e)
                    val name = "${p.component.label} (${fw.filename})"
                    if (fw.size != e.data.size.toLong()) throw PackageError("$label: $name JSON size ${fw.size} ≠ ${e.data.size} B")
                    if ((fw.crc32 and 0xFFFFFFFFL) != p.crc32) {
                        throw PackageError("$label: $name JSON crc32 ${fw.crc32} ≠ crc32(bytes) ${p.crc32}")
                    }
                    if (p.component.isEpson) {
                        val v = Epson.sealViolations(fw.type, e.data, name)
                        if (v.isNotEmpty()) throw PackageError("$label: " + v.joinToString("; "))
                    } else {
                        checkBluetooth(e.data, "$label: $name")
                    }
                    p
                }
            return OtaZip(label, zip, entries, desc, parts)
        }

        /** Returns a one-line description of the nested MCUboot image. §6 */
        fun checkBluetooth(data: ByteArray, name: String): String {
            val inner = RawZip.read(data, name)
            val names = inner.map { it.name }
            if (names.size != names.toSet().size) throw PackageError("$name: duplicate inner entries $names")
            val manifest = inner.firstOrNull { it.name == "manifest.json" } ?: throw PackageError("$name: manifest.json is missing")
            val files = JSONObject(String(manifest.data, Charsets.UTF_8)).optJSONArray("files")
            if (files == null || files.length() < 1) throw PackageError("$name: manifest.json lists no file")
            val f0 = files.getJSONObject(0)
            val imageName = f0.getString("file")
            val image = inner.firstOrNull { it.name == imageName }?.data ?: throw PackageError("$name: $imageName is missing")
            if (image.size < 32 || Epson.u32(image, 0) != MCUBOOT_MAGIC) {
                throw PackageError("$name: $imageName has no MCUboot magic ${Epson.hex(MCUBOOT_MAGIC)}")
            }
            return "inner=$imageName ${image.size} B soc=${f0.optString("soc", "?")} " +
                "image_index=${f0.optString("image_index", "0")} slots=${f0.optString("slot_index_primary", "?")}/" +
                f0.optString("slot_index_secondary", "?")
        }
    }
}
