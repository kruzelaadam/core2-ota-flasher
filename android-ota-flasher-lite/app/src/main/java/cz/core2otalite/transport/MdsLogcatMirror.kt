package cz.core2otalite.transport

import android.util.Log
import java.io.BufferedReader
import java.io.InputStreamReader
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Mirrors this process' logcat into [CommSessionLog]: BleManager, BluetoothGatt, the libmds
 * native log (SDS DeviceConnector, Whiteboard routes) and the MDS Java layer. All tags are read
 * because the tag of the native DeviceConnector lines is not known; lines are kept by keyword.
 *
 * The comm log writes every line to logcat itself (tag [OWN_TAGS]); those lines are skipped,
 * otherwise each mirrored line would be mirrored again.
 */
class MdsLogcatMirror(
    private val commLog: CommSessionLog,
) {
    private val tag = "MdsLogcatMirror"
    private val running = AtomicBoolean(false)
    private var thread: Thread? = null

    @Volatile
    private var logcatProc: java.lang.Process? = null

    fun start() {
        if (!running.compareAndSet(false, true)) return
        val pid = android.os.Process.myPid()
        thread =
            Thread({
                try {
                    val proc =
                        Runtime.getRuntime().exec(arrayOf("logcat", "-v", "time", "--pid=$pid", "*:V"))
                    logcatProc = proc
                    BufferedReader(InputStreamReader(proc.inputStream)).use { reader ->
                        while (running.get()) {
                            val line = reader.readLine() ?: break
                            if (line.isBlank()) continue
                            if (tagOf(line) in OWN_TAGS) continue
                            if (isInteresting(line)) commLog.note("LOGCAT $line")
                        }
                    }
                } catch (t: Throwable) {
                    Log.w(tag, "logcat mirror failed", t)
                    if (running.get()) commLog.note("LOGCAT mirror failed: ${t.message}")
                } finally {
                    running.set(false)
                    runCatching { logcatProc?.destroy() }
                }
            }, "mds-logcat-mirror")
        thread?.start()
        commLog.note("LOGCAT mirror started pid=$pid (all tags, keyword filter)")
    }

    fun stop() {
        running.set(false)
        runCatching { logcatProc?.destroy() }
        thread = null
        logcatProc = null
    }

    /** `-v time`: `12-14 22:30:18.416 D/BleManager(22694): …` → `BleManager`. */
    private fun tagOf(line: String): String? {
        val slash = line.indexOf('/')
        val paren = line.indexOf('(', startIndex = slash + 1)
        if (slash < 0 || paren < 0) return null
        return line.substring(slash + 1, paren).trim()
    }

    private fun isInteresting(line: String): Boolean {
        val l = line.lowercase()
        // MDS request/response bookkeeping is very chatty: only the parts that matter here.
        if (l.contains("[sds request]") || l.contains("[sds response]")) {
            return SDS_KEYS.any { l.contains(it) }
        }
        return KEYS.any { l.contains(it) }
    }

    private companion object {
        /** Tags this app writes itself (the comm log mirrors every line to logcat). */
        val OWN_TAGS = setOf("Core2OtaComm", "MdsLogcatMirror", "MdsBridge")

        val SDS_KEYS =
            listOf(
                "connecteddevices", "connectingdevices", "serial", "deviceinfo", "bypass",
                "whiteboard", "nordic", "update/transfer", "eventlistener", "system/mode",
            )

        val KEYS =
            listOf(
                // BleManager / BluetoothGatt
                "bypass", "connect", "notification", "received data", "sendcb", "service uuid",
                "got service", "device discovered", "status=",
                // libmds: SDS DeviceConnector, Whiteboard routes, HELLO handling
                "deviceconnector", "whiteboard", "hello", "route", "mode switch", "unresponsive",
                "finaliz", "timeout", "devicelost", "device delete", "dropping existing",
                "serial", "deserial", "wb_comm", "wb_data",
                // OTA resources and subscriptions
                "nordic", "update/transfer", "eventlistener", "subscri", "not_found",
            )
    }
}
