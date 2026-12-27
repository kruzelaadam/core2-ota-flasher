package cz.core2otalite.transport

import android.content.Context
import android.util.Log
import java.io.BufferedWriter
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStreamWriter
import java.io.Writer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * Full communication transcript for firmware-analysis agents.
 * Captures every MDS Whiteboard call (method, URI, contract, response/error)
 * with timestamps. Also mirrored to logcat tag [Core2OtaComm].
 *
 * The file is append-only and flushed after every line, so it is current even if the process
 * dies mid-flash. (Up to 2.0.1 the whole file was rewritten every 8 lines, which grows
 * quadratically once READ blocks flow and stalls the thread that answers the watch.)
 */
class CommSessionLog(
    context: Context,
    sessionLabel: String = "ota",
) {
    private val tag = "Core2OtaComm"
    private val startedAt = System.currentTimeMillis()
    private val stampFmt =
        SimpleDateFormat("HH:mm:ss.SSS", Locale.US).apply {
            timeZone = TimeZone.getDefault()
        }
    private val fileStamp =
        SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).apply {
            timeZone = TimeZone.getDefault()
        }.format(Date(startedAt))

    val file: File =
        File(
            context.getExternalFilesDir(null) ?: context.filesDir,
            "comm-$sessionLabel-$fileStamp.txt",
        )

    /** Guarded by this; null if the file could not be opened (logcat still gets every line). */
    private var writer: Writer? = null

    init {
        file.parentFile?.mkdirs()
        writer =
            runCatching { BufferedWriter(OutputStreamWriter(FileOutputStream(file, false), Charsets.UTF_8)) }
                .onFailure { Log.e(tag, "cannot open ${file.absolutePath}", it) }
                .getOrNull()
        header(
            """
            |# Suunto Core 2 OTA — communication log for firmware agent
            |# Started: ${iso(startedAt)}
            |# File: ${file.absolutePath}
            |#
            |# This log records phone↔MDS Whiteboard calls made by the sideload flasher.
            |# Watch-driven pull OTA (same as the Suunto app):
            |#   SUBSCRIBE MDS/EventListener {"Uri":"<serial>/Update/Transfer/Nordic/Request"}
            |#   PUT …/Update/Transfer/Nordic/Version/Info   ← byte-exact ZIP description
            |#   NOTIFY operation=0 INFO | 1 READ | 2 DFU | 3 PROGRESS | 4 FAIL_REASON
            |#   READ lines: type/offset/size + block CRC (hex / unsigned / signed)
            |#   DFU: mcumgr upload of the type-3 Bluetooth ZIP on a separate GATT link
            |# ---------------------------------------------------------------------------
            """.trimMargin(),
        )
    }

    @Synchronized
    fun header(text: String) {
        appendRaw(text)
    }

    fun note(message: String) {
        append("NOTE", message)
    }

    fun event(kind: String, detail: String) {
        append(kind, detail)
    }

    fun request(method: String, uri: String, body: String) {
        append(
            "REQ",
            "$method $uri\nBODY:\n${body.ifBlank { "(empty)" }}",
        )
    }

    fun response(method: String, uri: String, body: String, elapsedMs: Long) {
        append(
            "RSP",
            "$method $uri (${elapsedMs}ms)\nBODY:\n${body.ifBlank { "(empty)" }}",
        )
    }

    fun error(method: String, uri: String, error: Throwable, elapsedMs: Long) {
        append(
            "ERR",
            "$method $uri (${elapsedMs}ms)\n${error.javaClass.simpleName}: ${error.message}\n${error.stackTraceToString()}",
        )
    }

    fun notify(uri: String, body: String) {
        // Transfer status can be chatty — keep full payload for agent analysis.
        append("NOTIFY", "$uri\nBODY:\n${body.ifBlank { "(empty)" }}")
    }

    fun finish(summary: String): File {
        append(
            "END",
            "$summary\nElapsed=${System.currentTimeMillis() - startedAt}ms\nPath=${file.absolutePath}",
        )
        flush()
        return file
    }

    @Synchronized
    fun flush() {
        try {
            writer?.flush()
        } catch (e: IOException) {
            Log.e(tag, "flush failed", e)
        }
    }

    @Synchronized
    private fun append(kind: String, detail: String) {
        // SimpleDateFormat is not thread-safe: format under the lock.
        appendRaw("[${stampFmt.format(Date())}] $kind $detail")
    }

    @Synchronized
    private fun appendRaw(block: String) {
        // Logcat: split long lines so nothing is truncated silently for adb capture.
        for (chunk in block.chunked(3500)) {
            Log.i(tag, chunk)
        }
        val w = writer ?: return
        try {
            w.write(block)
            w.write("\n")
            w.flush()
        } catch (e: IOException) {
            Log.e(tag, "write failed", e)
        }
    }

    private fun iso(ms: Long): String =
        SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSSZ", Locale.US).format(Date(ms))
}
