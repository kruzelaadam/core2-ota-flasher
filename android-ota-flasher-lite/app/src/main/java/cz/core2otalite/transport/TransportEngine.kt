package cz.core2otalite.transport

import cz.core2otalite.pkg.Component
import cz.core2otalite.pkg.FwVersion
import cz.core2otalite.pkg.VerifiedPackage
import java.io.File

/** Version as read from the watch. [version] null = could not be determined (fail-closed upstream). */
data class InstalledVersion(val version: FwVersion?, val source: String, val raw: String)

/** What the phone observed while the watch pulled the package. */
data class PartCoverage(val component: Component, val size: Int, val reads: Int, val uniqueBytes: Int, val bytesServed: Long) {
    val touched: Boolean get() = reads > 0
    val complete: Boolean get() = uniqueBytes == size
}

data class TransferResult(
    /** Watch sent PROGRESS 100. */
    val watchReportedDone: Boolean,
    val coverage: List<PartCoverage>,
    /** null = the watch never asked for the radio DFU. */
    val dfuOutcome: String?,
    val summary: String,
)

/** Progress for the UI. Pure data, no Android types. */
sealed class TransportEvent {
    data class Status(val message: String) : TransportEvent()

    /** Version/Info was accepted by the watch (S3 done). */
    data object Offered : TransportEvent()

    data class PartProgress(val label: String, val percent: Int) : TransportEvent()

    data class WatchProgress(val percent: Int) : TransportEvent()

    data class Dfu(val percent: Int, val stage: String) : TransportEvent()
}

/**
 * The online half (HowToFlash part II). Implementations may only change how bytes get to
 * the watch, never which bytes: they receive a [VerifiedPackage] and serve exact slices.
 */
interface TransportEngine {
    val commLogFile: File

    /** Reason the engine cannot work on this phone, checked before any radio traffic; null = usable. */
    fun unusableReason(): String?

    /** S1. Returns the Whiteboard serial. */
    suspend fun connect(mac: String, onEvent: (TransportEvent) -> Unit): String

    /** S2 / S7. */
    suspend fun readInstalledVersion(serial: String): InstalledVersion

    /** S3–S6: offer, serve the watch until PROGRESS 100 / FAIL_REASON / timeout. Throws on failure. */
    suspend fun transfer(mac: String, serial: String, pkg: VerifiedPackage, onEvent: (TransportEvent) -> Unit): TransferResult

    /** S7: reconnect after the watch rebooted and read the version again. */
    suspend fun readBack(mac: String, serialHint: String, onEvent: (TransportEvent) -> Unit): InstalledVersion

    fun note(line: String)

    fun finish(summary: String): File

    fun abort(reason: String): File

    fun disconnect(mac: String)
}
