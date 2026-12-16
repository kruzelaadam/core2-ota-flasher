package cz.core2flash.flash

import cz.core2flash.pkg.Component
import cz.core2flash.pkg.VerifiedPackage
import cz.core2flash.transport.TransportEngine
import cz.core2flash.transport.TransportEvent
import kotlinx.coroutines.CancellationException
import java.io.File

/** HowToFlash §8. */
enum class Stage(val code: String, val title: String) {
    S0("S0", "Build + pre-flight"),
    S1("S1", "Connect to the watch"),
    S2("S2", "Read the installed version"),
    S3("S3", "Offer the package (Version/Info)"),
    S4("S4", "Transfer parts (the watch reads)"),
    S5("S5", "Activation (done by the watch)"),
    S6("S6", "Restart (done by the watch)"),
    S7("S7", "Read back the version"),
}

enum class StageState { PENDING, RUNNING, DONE, FAILED, SKIPPED }

enum class Outcome(val title: String) {
    CONFIRMED("SUCCESS — the read-back confirmed the offered version"),
    NOT_CONFIRMED("NOT CONFIRMED — the transfer finished, but the read-back did not show the offered version"),
    FAILED("ERROR"),
    ABORTED("CANCELLED"),
}

sealed class FlashEvent {
    data class StageChanged(val stage: Stage, val state: StageState, val detail: String? = null) : FlashEvent()

    data class Log(val line: String) : FlashEvent()

    data class Transport(val event: TransportEvent) : FlashEvent()

    data class Finished(val outcome: Outcome, val message: String, val commLog: File?) : FlashEvent()
}

/**
 * The binding sequence S0–S7. S0 is proven by the [VerifiedPackage] type (only the
 * pre-flight creates one); everything else is fail-closed: any doubt stops the flow
 * before the next stage and nothing is retried automatically.
 */
class FlashStateMachine(private val transport: TransportEngine) {
    suspend fun run(mac: String, pkg: VerifiedPackage, emit: (FlashEvent) -> Unit) {
        var stage = Stage.S0
        fun enter(s: Stage, detail: String? = null) {
            stage = s
            emit(FlashEvent.StageChanged(s, StageState.RUNNING, detail))
        }
        fun done(s: Stage, detail: String? = null) = emit(FlashEvent.StageChanged(s, StageState.DONE, detail))
        fun log(line: String) {
            transport.note("SM: $line")
            emit(FlashEvent.Log(line))
        }
        fun fail(message: String): Nothing {
            emit(FlashEvent.StageChanged(stage, StageState.FAILED, message))
            throw StageFailure(message)
        }
        val onTransport: (TransportEvent) -> Unit = { e ->
            emit(FlashEvent.Transport(e))
            when (e) {
                is TransportEvent.Status -> emit(FlashEvent.Log(e.message))
                TransportEvent.Offered -> if (stage == Stage.S3) {
                    done(Stage.S3, "Version/Info accepted")
                    enter(Stage.S4)
                }
                is TransportEvent.PartProgress, is TransportEvent.WatchProgress, is TransportEvent.Dfu ->
                    if (stage == Stage.S3) {
                        done(Stage.S3)
                        enter(Stage.S4)
                    }
            }
        }

        try {
            // S0 ---------------------------------------------------------------------
            enter(Stage.S0)
            val broken = pkg.parts.filterNot { it.intact() }
            if (broken.isNotEmpty()) fail("The bytes of ${broken.map { it.label }} changed after the pre-flight.")
            done(Stage.S0, "package sha256 ${pkg.zipSha256.take(16)}…, offer ${pkg.offeredVersion}")
            transport.unusableReason()?.let { stage = Stage.S1; fail(it) }

            // S1 ---------------------------------------------------------------------
            enter(Stage.S1)
            val serial = transport.connect(mac, onTransport)
            done(Stage.S1, "serial $serial")

            // S2 (I1) ----------------------------------------------------------------
            enter(Stage.S2)
            val installed = transport.readInstalledVersion(serial)
            log("Installed version: ${installed.version ?: "unknown"} (source ${installed.source})")
            val v = installed.version ?: fail("The installed version cannot be read from the watch, and the offer must not be sent without it (I1). The watch's answer is in the comm log.")
            if (v != pkg.baseApplicationVersion) {
                fail("The watch runs $v, but the base package is ${pkg.baseApplicationVersion}. The base must match what the watch runs (§1): pick official $v in section 2.")
            }
            if (pkg.offeredVersion <= v) fail("The offered version ${pkg.offeredVersion} is not higher than the installed $v (I1).")
            done(Stage.S2, "watch $v < offer ${pkg.offeredVersion}")

            // S3–S6 ------------------------------------------------------------------
            enter(Stage.S3)
            val result = transport.transfer(mac, serial, pkg, onTransport)
            if (stage == Stage.S3) done(Stage.S3)
            log(result.summary)

            // S4 verify-after-write (I7): what the phone can check without a verify opcode.
            enter(Stage.S4, "coverage check")
            val partial = result.coverage.filter { it.touched && !it.complete }
            if (partial.isNotEmpty()) {
                fail("The watch reported the end, but did not read these parts in full: " +
                    partial.joinToString { "${it.component.label} ${it.uniqueBytes}/${it.size} B" })
            }
            val app = result.coverage.first { it.component == Component.APPLICATION }
            if (!app.complete) {
                fail("The watch reported the end, but did not read the Application (${app.uniqueBytes}/${app.size} B): the image was not written.")
            }
            done(Stage.S4, result.coverage.filter { it.touched }.joinToString { "${it.component.label} ${it.size} B complete" })

            if (!result.watchReportedDone) fail("The watch did not report PROGRESS 100.")
            done(Stage.S5, "watch: PROGRESS 100" + (result.dfuOutcome?.let { ", radio DFU $it" } ?: ", radio DFU not requested"))
            emit(FlashEvent.StageChanged(Stage.S6, StageState.DONE, "the watch restarts by itself"))

            // S7 (I9) ----------------------------------------------------------------
            enter(Stage.S7)
            val back = transport.readBack(mac, serial, onTransport)
            log("Read-back: ${back.version ?: "unknown"} (source ${back.source})")
            val outcome: Outcome
            val msg: String
            if (back.version == pkg.offeredVersion) {
                done(Stage.S7, "the watch reports ${back.version}")
                outcome = Outcome.CONFIRMED
                msg = "After the restart the watch reports ${back.version}."
            } else {
                emit(FlashEvent.StageChanged(Stage.S7, StageState.FAILED, "the watch reports ${back.version ?: "?"}, offer ${pkg.offeredVersion}"))
                outcome = Outcome.NOT_CONFIRMED
                msg =
                    "The watch read the whole Application and reported 100 %, but after the restart it reports ${back.version ?: "an unknown version"} instead of ${pkg.offeredVersion}. " +
                    "By the spec this is NOT a success. Note: @0x34 of the Application stays ${pkg.applicationHeaderVersion} (§3.2), " +
                    "so if the watch takes its version from the image it shows ${pkg.applicationHeaderVersion} even after a good write. Check the mod on the watch."
            }
            val file = transport.finish("$outcome: $msg")
            emit(FlashEvent.Finished(outcome, msg, file))
        } catch (c: CancellationException) {
            val file = runCatching { transport.abort("cancelled by the user in ${stage.code}") }.getOrNull()
            emit(FlashEvent.StageChanged(stage, StageState.FAILED, "cancelled"))
            emit(FlashEvent.Finished(Outcome.ABORTED, "Cancelled in ${stage.code}. Nothing is retried automatically.", file))
            throw c
        } catch (t: Throwable) {
            val message = if (t is StageFailure) t.message!! else (t.message ?: t.toString())
            if (t !is StageFailure) emit(FlashEvent.StageChanged(stage, StageState.FAILED, message))
            val file = runCatching { transport.finish("FAILED in ${stage.code}: $message") }.getOrNull()
            emit(FlashEvent.Finished(Outcome.FAILED, "${stage.code} ${stage.title}: $message", file))
        } finally {
            transport.disconnect(mac)
        }
    }

    private class StageFailure(message: String) : Exception(message)
}
