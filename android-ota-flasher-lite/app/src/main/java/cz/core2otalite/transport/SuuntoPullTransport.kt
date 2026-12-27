package cz.core2otalite.transport

import android.content.Context
import cz.core2otalite.pkg.Component
import cz.core2otalite.pkg.FwVersion
import cz.core2otalite.pkg.VerifiedPackage
import cz.core2otalite.transport.TransportProfile as P
import cz.core2otalite.transport.ble.BondedCore2Devices
import cz.core2otalite.transport.ble.LinkGuard
import cz.core2otalite.transport.mds.MdsEngine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.BitSet
import java.util.zip.CRC32

/**
 * Watch-driven pull OTA, as the stock Suunto app runs it for Core 2 [REFERENCE]:
 * subscribe Nordic/Request → PUT Version/Info → answer INFO / READ / DFU until PROGRESS 100
 * or FAIL_REASON. Adapted from flasher 0.4.10 OtaSession; the protocol handling is the same,
 * the differences are:
 *  - it only accepts a [VerifiedPackage]; every READ answer is an exact slice of the
 *    pre-flighted bytes and the slices' hashes are re-checked before the offer;
 *  - it never retries a flash by itself and never touches a byte of the payload;
 *  - it records per-part coverage so the state machine can verify after write (I7).
 */
class SuuntoPullTransport(private val context: Context) : TransportEngine {
    private val commLog = CommSessionLog(context)
    private val mds = MdsBridge(context, commLog)

    @Volatile
    private var dfu: BluetoothDfu? = null

    override val commLogFile: File get() = commLog.file

    override fun unusableReason(): String? =
        if (mds.engine.kind == MdsEngine.Kind.MOVESENSE) {
            "The bundled Movesense engine is running (${mds.engine.description}). It cannot open the Core 2 OTA channel " +
                "[REFERENCE: docs/OTA_PROTOCOL.md]. Install the official Suunto app (it may stay without Bluetooth permission) and restart this app."
        } else {
            null
        }

    override fun note(line: String) = commLog.note(line)

    override fun finish(summary: String): File = commLog.finish(summary)

    override fun abort(reason: String): File {
        dfu?.release()
        dfu = null
        mds.abort()
        return commLog.finish("ABORTED: $reason")
    }

    override fun disconnect(mac: String) {
        runCatching { mds.disconnect(mac) }
    }

    // --- S1 ---------------------------------------------------------------------------

    override suspend fun connect(mac: String, onEvent: (TransportEvent) -> Unit): String {
        val hint = BondedCore2Devices.list(context).firstOrNull { it.address.equals(mac, true) }?.serial
        guardOtherClients(mac, onEvent)
        var last: Throwable? = null
        for (attempt in 1..P.CONNECT_ATTEMPTS) {
            commLog.note("connectAttempt=$attempt/${P.CONNECT_ATTEMPTS} mac=$mac")
            try {
                val c = mds.connect(macAddress = mac, serialHint = hint, timeoutMs = P.CONNECT_TIMEOUT_MS) { onEvent(TransportEvent.Status(it)) }
                val serial = c.serial.ifBlank { hint ?: error("MDS connected, but the serial is empty") }
                commLog.note("connected serial=$serial via=${c.via} mode=${c.mode ?: "?"}")
                awaitWhiteboardReady(serial, onEvent)
                return serial
            } catch (c: CancellationException) {
                throw c
            } catch (t: Throwable) {
                last = t
                commLog.note("connectAttempt=$attempt failed: ${t.message}")
                runCatching { mds.disconnect(mac) }
                if (attempt < P.CONNECT_ATTEMPTS) {
                    onEvent(TransportEvent.Status("Connecting failed (${t.message}), next attempt in ${P.RECONNECT_DELAY_MS / 1000} s…"))
                    pauseBeforeReconnect(mac)
                }
            }
        }
        throw last ?: IllegalStateException("MDS connect selhal")
    }

    /**
     * Fail-closed before the first connect [LinkGuard]: no known Whiteboard client may hold
     * Bluetooth, and once this app is off the watch, no other app may have an LE link to it.
     */
    private suspend fun guardOtherClients(mac: String, onEvent: (TransportEvent) -> Unit) {
        val states = LinkGuard.clientStates(context)
        commLog.note("LINK_GUARD apps: ${states.joinToString("; ")}")
        LinkGuard.blockerMessage(states.filter { it.blocks })?.let {
            commLog.event("LINK_GUARD", "blocked: ${states.filter { s -> s.blocks }.joinToString { s -> s.client.packageName }}")
            error(it)
        }
        onEvent(TransportEvent.Status("Checking that no other app is connected to the watch…"))
        dropOwnLink(mac)
        when (awaitLinkDown(mac, P.FOREIGN_LINK_GRACE_MS)) {
            true -> {
                commLog.event("FOREIGN_LINK", "before connect: LE link to $mac is up although this app is not on it")
                error(
                    "Another app is connected to the watch: the BLE link stays up although the flasher is not connected. " +
                        "Remove the Nearby devices permission from the Suunto app (and any other app that uses the watch), " +
                        "turn Bluetooth off and on and start the flash again.",
                )
            }
            false -> commLog.note("LINK_GUARD before connect: LE link to $mac is down, no other app on the watch")
            null -> commLog.note("LINK_GUARD before connect: system link state unknown (getConnectedDevices failed)")
        }
    }

    /** Make sure our own GATT link is gone. */
    private suspend fun dropOwnLink(mac: String) {
        val deadline = System.currentTimeMillis() + 10_000
        while (mds.isLinkUp(mac) && System.currentTimeMillis() < deadline) {
            runCatching { mds.disconnect(mac) }
            delay(300)
        }
    }

    /** Polls the system-wide LE link state until it is down; returns the last state (null = unknown). */
    private suspend fun awaitLinkDown(mac: String, timeoutMs: Long): Boolean? {
        val deadline = System.currentTimeMillis() + timeoutMs
        var up = LinkGuard.linkUp(context, mac)
        while (up == true && System.currentTimeMillis() < deadline) {
            delay(250)
            up = LinkGuard.linkUp(context, mac)
        }
        return up
    }

    /**
     * Make sure our GATT link is gone, then wait the stock reconnect delay [REFERENCE].
     *
     * With [guardOthers], the LE link must be down at the end of the pause as well. If it stays up
     * while this app is off it, another app is on the watch and may answer its READ requests with
     * other bytes (2.0.2 log), so the run stops (fail-closed). Without it (read-back, after the
     * radio DFU) the state is only logged.
     */
    private suspend fun pauseBeforeReconnect(mac: String, guardOthers: Boolean = true) {
        dropOwnLink(mac)
        val t0 = System.currentTimeMillis()
        var downAfterMs: Long? = null
        while (System.currentTimeMillis() - t0 < P.RECONNECT_DELAY_MS) {
            if (downAfterMs == null && LinkGuard.linkUp(context, mac) == false) downAfterMs = System.currentTimeMillis() - t0
            delay(250)
        }
        var upNow = LinkGuard.linkUp(context, mac)
        if (upNow == true) upNow = awaitLinkDown(mac, P.FOREIGN_LINK_GRACE_MS)
        commLog.note(
            "LINK_GUARD pause: LE link " +
                (downAfterMs?.let { "down ${it} ms after this app left" } ?: "still up when the stock delay ended") +
                ", now ${when (upNow) { true -> "UP (another app)"; false -> "down"; null -> "unknown" }}",
        )
        if (!guardOthers) return
        LinkGuard.blockerMessage(LinkGuard.blockers(context))?.let { error(it) }
        if (upNow == true) {
            commLog.event("FOREIGN_LINK", "LE link to $mac stayed up while this app was off it")
            error(
                "The watch stayed connected to another app after the flasher disconnected. That app may have sent it other data, " +
                    "so the transfer stops (fail-closed). Remove the Nearby devices permission from the Suunto app (and any other app that uses the watch), " +
                    "turn Bluetooth off and on, and offer a different version so the watch starts from zero.",
            )
        }
    }

    private suspend fun awaitWhiteboardReady(serial: String, onEvent: (TransportEvent) -> Unit) {
        val uri = "suunto://$serial${P.RES_INFO}"
        repeat(25) { attempt ->
            if (runCatching { mds.get(uri, "{}") }.isSuccess) {
                commLog.note("whiteboardReady attempt=$attempt")
                return
            }
            onEvent(TransportEvent.Status("Waiting for the watch to answer /Info (${attempt + 1}/25)…"))
            delay(400)
        }
        error("The watch did not answer $uri. Make sure the Suunto app has no Bluetooth access, toggle Bluetooth and wake the watch.")
    }

    // --- S2 / S7 ------------------------------------------------------------------------

    override suspend fun readInstalledVersion(serial: String): InstalledVersion {
        val raws = StringBuilder()
        val found = mutableListOf<Pair<FwVersion, String>>()
        for (res in P.VERSION_RESOURCES) {
            val raw = runCatching { mds.get("suunto://$serial$res", "{}") }.getOrNull() ?: continue
            raws.append(res).append(": ").append(raw.take(600)).append('\n')
            versionCandidates(raw).forEach { found += it to res }
        }
        commLog.note("installedVersion candidates=${found.map { "${it.first}@${it.second}" }} raw=\n$raws")
        val best = found.maxByOrNull { it.first }
        return InstalledVersion(best?.first, best?.second ?: "-", raws.toString().trim())
    }

    /** X.Y.Z strings (or packed 0x01mmpppp words) under version/firmware/sw keys. [ZACHYTIT] exact field. */
    private fun versionCandidates(raw: String): List<FwVersion> {
        val out = ArrayList<FwVersion>()
        fun walk(node: Any?, key: String?, depth: Int) {
            if (depth > 6 || node == null) return
            val keyed = key != null && (key.contains("version", true) || key.contains("firmware", true) || key.equals("sw", true))
            when (node) {
                is JSONObject -> node.keys().forEach { k -> walk(node.opt(k), k, depth + 1) }
                is JSONArray -> for (i in 0 until node.length()) walk(node.opt(i), key, depth + 1)
                is String -> if (keyed) FwVersion.parse(node)?.let { out += it }
                is Number -> if (keyed) node.toLong().takeIf { it in 0x01000000L..0x01FFFFFFL }?.let { out += FwVersion.fromWord(it) }
            }
        }
        runCatching { walk(JSONObject(raw), null, 0) }
        // Only plausible Core 2 application versions (1.x with x ≥ 10); bootloader 1.0.x / BT 1.0.x are other components.
        return out.filter { it.major == 1 && it.minor >= 10 }
    }

    override suspend fun readBack(mac: String, serialHint: String, onEvent: (TransportEvent) -> Unit): InstalledVersion {
        runCatching { mds.disconnect(mac) }
        val deadline = System.currentTimeMillis() + P.READBACK_WINDOW_MS
        var last: Throwable? = null
        var attempt = 0
        while (System.currentTimeMillis() < deadline) {
            attempt++
            pauseBeforeReconnect(mac, guardOthers = false) // the transfer is over: only log
            try {
                onEvent(TransportEvent.Status("Read-back: connecting to the watch after its restart ($attempt)…"))
                val serial = mds.connect(mac, serialHint, timeoutMs = P.REGISTRATION_TIMEOUT_MS) { onEvent(TransportEvent.Status("Read-back: $it")) }.serial.ifBlank { serialHint }
                awaitWhiteboardReady(serial, onEvent)
                return readInstalledVersion(serial)
            } catch (c: CancellationException) {
                throw c
            } catch (t: Throwable) {
                last = t
                commLog.note("readBack attempt=$attempt failed: ${t.message}")
                runCatching { mds.disconnect(mac) }
            }
        }
        error("Read-back: the watch did not reconnect within ${P.READBACK_WINDOW_MS / 60_000} min (${last?.message}).")
    }

    // --- S3–S6 ----------------------------------------------------------------------------

    private sealed class Event(val generation: Int) {
        class Notify(generation: Int, val raw: String) : Event(generation)

        class SubscriptionError(generation: Int, val error: Throwable) : Event(generation)

        class LinkLost(generation: Int, val reason: String) : Event(generation)

        class FromDfu(val event: BluetoothDfu.Event) : Event(-1)
    }

    /** The watch dropped again (or its OTA resource was not up yet) while the channel was being re-opened. */
    private class ArmInterrupted(message: String) : Exception(message)

    private sealed class Step {
        data object Continue : Step()

        data object StartDfu : Step()

        data object Completed : Step()

        data class Failed(val message: String) : Step()
    }

    override suspend fun transfer(mac: String, serial: String, pkg: VerifiedPackage, onEvent: (TransportEvent) -> Unit): TransferResult {
        for (p in pkg.parts) {
            check(p.intact()) { "${p.label}: the bytes changed after the pre-flight, transfer stopped" }
            commLog.note("part type=${p.type} ${p.label} file=${p.filename} size=${p.size} crc32=${p.crc32} sha256=${p.sha256}")
        }
        commLog.note("package sha256=${pkg.zipSha256} offered=${pkg.offeredVersion} @0x34=${pkg.applicationHeaderVersion}")

        var currentSerial = serial
        val server = Server(pkg, onEvent)
        val events = Channel<Event>(Channel.UNLIMITED)
        var generation = 0
        var linkDown = false
        var dropsBeforeData = 0
        var watchdog: Job? = null
        var forwarder: Job? = null
        var subscription: MdsBridge.LiveSubscription? = null

        try {
            coroutineScope {
                /**
                 * Subscribe Nordic/Request and offer, as stock does on every connect [REFERENCE:
                 * NordicOtaModel.subscribeOtaCheck]. When the watch drops again meanwhile (another
                 * HELLO) or its OTA resource is not up yet (404/502), this throws [ArmInterrupted]
                 * and the caller goes back to reconnecting instead of giving up.
                 */
                suspend fun arm(afterReconnect: Boolean) {
                    val gen = ++generation
                    val uri = "suunto://$currentSerial${P.RES_REQUEST}"
                    commLog.note("arm gen=$gen afterReconnect=$afterReconnect serial=$currentSerial dropsBeforeData=$dropsBeforeData")
                    onEvent(TransportEvent.Status("Opening the watch's OTA channel (Nordic/Request)…"))
                    var last: Throwable? = null
                    var opened: MdsBridge.LiveSubscription? = null
                    for (attempt in 0 until 8) {
                        if (!mds.isLinkUp(mac)) {
                            throw ArmInterrupted("the link dropped while opening the OTA channel ${last?.message?.let { "($it)" } ?: ""}".trim())
                        }
                        try {
                            opened = mds.openSubscription(uri, viaEventListener = true)
                            break
                        } catch (c: CancellationException) {
                            throw c
                        } catch (t: Throwable) {
                            last = t
                            val retryable = t.message?.contains("404") == true || t.message?.contains("502") == true
                            commLog.note("Nordic/Request subscribe attempt ${attempt + 1} failed: ${t.message}")
                            if (!retryable || attempt == 7) {
                                if (retryable) throw ArmInterrupted("the OTA channel is still unavailable (${t.message})")
                                error("The watch's OTA channel cannot be opened: ${t.message}. Make sure the Suunto app has no Bluetooth access, keep the watch awake and try again.")
                            }
                            delay(1_000)
                        }
                    }
                    val sub = opened ?: error("Nordic/Request: no subscription")
                    subscription = sub
                    forwarder = launch { for (r in sub.events) events.send(r.fold({ Event.Notify(gen, it) }, { Event.SubscriptionError(gen, it) })) }
                    mds.linkLostListener = { events.trySend(Event.LinkLost(gen, it)) }
                    watchdog =
                        launch {
                            while (isActive) {
                                delay(2_000)
                                if (!mds.isLinkUp(mac)) {
                                    events.send(Event.LinkLost(gen, "BLE link down"))
                                    break
                                }
                            }
                        }
                    try {
                        putVersionInfo(currentSerial, pkg)
                    } catch (c: CancellationException) {
                        throw c
                    } catch (t: Throwable) {
                        if (!mds.isLinkUp(mac)) throw ArmInterrupted("the link dropped during Version/Info (${t.message})")
                        throw t
                    }
                    onEvent(TransportEvent.Offered)
                    onEvent(
                        TransportEvent.Status(
                            if (dropsBeforeData == 0) {
                                "Offer sent. Confirm the update on the watch and keep the app open; the watch restarts before it reads."
                            } else {
                                "Reconnected. Waiting for the watch to start reading the firmware."
                            },
                        ),
                    )
                }

                fun disarm() {
                    generation++
                    watchdog?.cancel()
                    forwarder?.cancel()
                    mds.linkLostListener = null
                    subscription?.close()
                    subscription = null
                }

                suspend fun reconnect(reason: String, guardOthers: Boolean) {
                    onEvent(TransportEvent.Status("Link lost ($reason), waiting for the watch…"))
                    val deadline = System.currentTimeMillis() + P.RECONNECT_WINDOW_MS
                    var attempt = 0
                    var last: Throwable? = null
                    while (System.currentTimeMillis() < deadline) {
                        attempt++
                        pauseBeforeReconnect(mac, guardOthers)
                        try {
                            val c = mds.connect(mac, currentSerial, timeoutMs = P.REGISTRATION_TIMEOUT_MS) { onEvent(TransportEvent.Status("Reconnect $attempt: $it")) }
                            currentSerial = c.serial.ifBlank { currentSerial }
                            commLog.note("reconnect attempt=$attempt registered mode=${c.mode ?: "?"} via=${c.via}")
                            awaitWhiteboardReady(currentSerial, onEvent)
                            commLog.note("reconnected attempt=$attempt after: $reason")
                            return
                        } catch (c: CancellationException) {
                            throw c
                        } catch (t: Throwable) {
                            last = t
                            commLog.note("reconnect attempt=$attempt failed: ${t.message}")
                        }
                    }
                    error("The watch did not reconnect within ${P.RECONNECT_WINDOW_MS / 60_000} min after \"$reason\" (${last?.message}). ${server.summary()}")
                }

                /**
                 * Reconnect + re-arm until the channel is open again; every drop counts against the limit.
                 * [guardOthers] = false only after the radio DFU, when mcumgr's own GATT link may still be
                 * closing.
                 */
                suspend fun reconnectAndArm(reason: String, guardOthers: Boolean = true) {
                    var why = reason
                    while (true) {
                        if (!server.started) {
                            dropsBeforeData++
                            if (dropsBeforeData > P.MAX_DROPS_BEFORE_DATA) {
                                error("The watch dropped the link $dropsBeforeData× before it read anything. ${server.summary()}")
                            }
                        }
                        reconnect(why, guardOthers)
                        try {
                            arm(afterReconnect = true)
                            return
                        } catch (e: ArmInterrupted) {
                            disarm()
                            why = e.message ?: "dropout while opening the channel"
                            commLog.event("LINK_LOST", "while opening the channel: $why ${server.summary()}")
                        }
                    }
                }

                suspend fun recoverLink(reason: String) {
                    if (linkDown) return
                    linkDown = true
                    disarm()
                    commLog.event("LINK_LOST", "$reason ${server.summary()}")
                    if (server.dfuRunning) {
                        onEvent(TransportEvent.Status("The radio restarts for the DFU, waiting for mcumgr…"))
                        return
                    }
                    reconnectAndArm(reason)
                    linkDown = false
                }

                try {
                    try {
                        arm(afterReconnect = false)
                    } catch (e: ArmInterrupted) {
                        disarm()
                        commLog.event("LINK_LOST", "during the first offer: ${e.message} ${server.summary()}")
                        reconnectAndArm(e.message ?: "dropout while opening the channel")
                    }
                    loop@ while (true) {
                        val idle =
                            when {
                                server.dfuRunning -> P.DFU_IDLE_MS
                                !server.started -> P.FIRST_REQUEST_MS
                                else -> P.TRANSFER_IDLE_MS
                            }
                        val ev =
                            withTimeoutOrNull(idle) { events.receive() }
                                ?: error(
                                    (if (server.started) "The watch has been silent for ${idle / 60_000} min. " else "The watch did not ask for data within ${idle / 60_000} min. ") +
                                        server.summary(),
                                )
                        if (ev.generation != generation && ev !is Event.FromDfu) continue
                        when (ev) {
                            is Event.Notify -> {
                                val r =
                                    try {
                                        server.handle(ev.raw, currentSerial)
                                    } catch (c: CancellationException) {
                                        throw c
                                    } catch (t: Throwable) {
                                        // The answer did not reach the watch because the link went down: the
                                        // watch asks again after the reconnect (it drives the transfer).
                                        if (mds.isLinkUp(mac)) throw t
                                        recoverLink("the answer did not reach the watch, link down (${t.message})")
                                        continue@loop
                                    }
                                when (r) {
                                    Step.Continue -> Unit
                                    Step.StartDfu -> startDfu(mac, pkg, server, events, onEvent)
                                    Step.Completed ->
                                        if (server.dfuRunning) {
                                            onEvent(TransportEvent.Status("The watch reports 100 %, waiting for the radio DFU to finish…"))
                                        } else {
                                            break@loop
                                        }
                                    is Step.Failed -> error(r.message)
                                }
                            }
                            is Event.SubscriptionError ->
                                if (!mds.isLinkUp(mac)) recoverLink("subscription error, link down") else error("OTA channel error: ${ev.error.message}. ${server.summary()}")
                            is Event.LinkLost -> recoverLink(ev.reason)
                            is Event.FromDfu ->
                                when (val outcome = server.onDfu(ev.event)) {
                                    null -> Unit
                                    else -> {
                                        dfu?.release()
                                        dfu = null
                                        if (outcome is Step.Failed) error(outcome.message)
                                        if (server.completed) break@loop
                                        if (linkDown) {
                                            reconnectAndArm("radio DFU", guardOthers = false)
                                            linkDown = false
                                        }
                                    }
                                }
                        }
                    }
                } finally {
                    disarm()
                }
            }
        } finally {
            dfu?.release()
            dfu = null
        }
        return TransferResult(server.completed, server.coverage(), server.dfuResult, server.summary())
    }

    private fun startDfu(mac: String, pkg: VerifiedPackage, server: Server, events: Channel<Event>, onEvent: (TransportEvent) -> Unit) {
        if (server.dfuRunning) {
            commLog.note("DFU requested again while running, ignored")
            return
        }
        val part = pkg.part(Component.BLUETOOTH)
        val (images, description) = BluetoothDfu.imagesFrom(part.copyBytes()) // original signed blob, unchanged (§6)
        commLog.event("DFU_START", "${part.label} ${part.filename} → $description")
        onEvent(TransportEvent.Dfu(0, "start"))
        val d = BluetoothDfu(context, mac)
        dfu = d
        server.dfuStarted()
        try {
            d.start(images) { events.trySend(Event.FromDfu(it)) }
        } catch (t: Throwable) {
            events.trySend(Event.FromDfu(BluetoothDfu.Event.Failed("NONE", "start: ${t.message}")))
        }
    }

    /** PUT Version/Info: one row per part, in firmwares[] order, values exactly as pre-flighted (I3). */
    private suspend fun putVersionInfo(serial: String, pkg: VerifiedPackage) {
        val list = JSONArray()
        for (p in pkg.parts) {
            list.put(JSONObject().put("type", p.type).put("version", p.version).put("size", p.size).put("crc32", p.crc32))
        }
        val body = JSONObject().put(P.KEY_VERSION_RES, JSONObject().put(P.KEY_VERSION_LIST, list)).toString()
        try {
            mds.put("suunto://$serial${P.RES_VERSION_INFO}", body)
        } catch (c: CancellationException) {
            throw c
        } catch (t: Throwable) {
            error("PUT Version/Info selhal: ${t.message ?: t}")
        }
    }

    private inner class Server(private val pkg: VerifiedPackage, private val onEvent: (TransportEvent) -> Unit) {
        private val byType = pkg.parts.associateBy { it.type }
        /** Bytes whose Data/Response PUT the watch confirmed (I7 coverage). */
        private val bits = pkg.parts.associate { it.type to BitSet(it.size) }

        /**
         * Bytes this run sent, confirmed or not. A PUT that fails when the link drops may still have
         * reached the watch, which then asks for the next block: those bytes were ours either way.
         */
        private val sent = pkg.parts.associate { it.type to BitSet(it.size) }
        private val reads = mutableMapOf<Int, Int>()
        private val served = mutableMapOf<Int, Long>()
        private val t0 = System.currentTimeMillis()
        private var firstLogged = false
        private var lastWatchProgress: Int? = null
        private var lastDfuPct = -1
        var dfuResult: String? = null
            private set
        var started = false
            private set
        var completed = false
            private set
        var dfuRunning = false
            private set

        fun dfuStarted() {
            dfuRunning = true
            started = true
            dfuResult = "running"
        }

        fun coverage(): List<PartCoverage> =
            pkg.parts.map { PartCoverage(it.component, it.size, reads[it.type] ?: 0, bits.getValue(it.type).cardinality(), served[it.type] ?: 0L) }

        suspend fun handle(raw: String, serial: String): Step {
            val req = parseRequest(raw) ?: run {
                commLog.note("unrecognised Nordic/Request notification: ${raw.take(300)}")
                return Step.Continue
            }
            val op = req.optInt("operation", Int.MIN_VALUE)
            if (!firstLogged) {
                firstLogged = true
                commLog.event("FIRST_REQUEST", "operation=$op po ${System.currentTimeMillis() - t0} ms")
            }
            return when (op) {
                P.OP_INFO -> {
                    onEvent(TransportEvent.Status("The watch asks for INFO, sending Version/Info again"))
                    putVersionInfo(serial, pkg)
                    Step.Continue
                }
                P.OP_READ -> read(req, serial)
                P.OP_DFU -> {
                    started = true
                    onEvent(TransportEvent.Status("The watch asks for the Bluetooth radio DFU"))
                    Step.StartDfu
                }
                P.OP_PROGRESS -> {
                    val pct = if (req.has("progress") && !req.isNull("progress")) req.optInt("progress") else 0
                    lastWatchProgress = pct
                    commLog.event("PROGRESS", "progress=$pct")
                    onEvent(TransportEvent.WatchProgress(pct.coerceIn(0, 100)))
                    if (pct == 100) {
                        completed = true
                        Step.Completed
                    } else {
                        Step.Continue
                    }
                }
                P.OP_FAIL_REASON -> {
                    val reason = req.opt("failReason")
                    commLog.event("FAIL_REASON", "failReason=$reason request=$req")
                    // [ZACHYTIT] mapping of failReason to the watch's error code is unknown: shown raw.
                    Step.Failed("The watch rejected the package: FAIL_REASON failReason=${reason ?: "null"} (the code's meaning is unknown). ${summary()}")
                }
                else -> {
                    commLog.note("unknown operation=$op request=$req")
                    Step.Continue
                }
            }
        }

        private suspend fun read(req: JSONObject, serial: String): Step {
            started = true
            val fr = req.optJSONObject("fileRequest") ?: return Step.Failed("READ bez fileRequest: $req")
            val type = fr.optInt("fileType", -1)
            val offset = fr.optLong("fileOffset", -1)
            val size = fr.optLong("fileSize", -1)
            val part = byType[type] ?: return Step.Failed("The watch asks for fileType=$type, which the package does not have.")
            if (offset < 0 || size < 0 || offset + size > part.size) {
                // Stock refuses such reads as well; the tool never pads or clamps.
                return Step.Failed("The watch asks for ${part.label} offset=$offset size=$size outside its ${part.size} B.")
            }
            ReadGuard.unservedBefore(sent.getValue(type), offset)?.let { gap ->
                commLog.event("READ_REFUSED", "type=$type ${part.label} offset=$offset size=$size: bytes $gap..$offset not served by this run")
                return Step.Failed(holeMessage(part, offset, gap))
            }
            val chunk = part.slice(offset.toInt(), size.toInt()) // exact bytes, nothing added or stripped (I4)
            val crc = CRC32().apply { update(chunk) }.value
            val data = JSONArray()
            for (b in chunk) data.put(b.toInt()) // stock Moshi List<Byte>: signed values
            val body =
                JSONObject().put(
                    P.KEY_DATA_RES,
                    JSONObject()
                        .put("result", 0)
                        .put("fileRequest", JSONObject().put("fileType", type).put("fileOffset", offset).put("fileSize", size))
                        .put("blockCrc", crc.toInt())
                        .put("blockData", data),
                ).toString()
            val n = (reads[type] ?: 0) + 1
            reads[type] = n
            served[type] = (served[type] ?: 0L) + size
            commLog.event("READ", "type=$type ${part.label} #$n offset=$offset size=$size crc=0x%08X".format(crc))
            if (size > 0) sent.getValue(type).set(offset.toInt(), (offset + size).toInt())
            mds.putQuiet("suunto://$serial${P.RES_DATA_RESPONSE}", body, timeoutMs = 30_000)
            val b = bits.getValue(type)
            if (size > 0) b.set(offset.toInt(), (offset + size).toInt())
            onEvent(TransportEvent.PartProgress(part.label, if (part.size > 0) (b.cardinality() * 100L / part.size).toInt() else 100))
            return Step.Continue
        }

        /** [ReadGuard] refused a READ: the watch holds bytes of this part that this run did not send. */
        private fun holeMessage(part: VerifiedPackage.Part, offset: Long, gap: Int): String {
            val head =
                if (gap == 0) {
                    "The watch asks for ${part.label} from $offset B on, but this run did not send it the bytes before that: it continues an earlier download."
                } else {
                    "After a dropout the watch continues ${part.label} at $offset B, but this run did not send it the bytes from $gap B: it got them from elsewhere."
                }
            return "$head They may come from another image or from the Suunto app, and the result would be made of two files, " +
                "so the transfer stops (fail-closed) and this block was not sent. Check that the Suunto app does not have the " +
                "Nearby devices permission, and offer a different version (e.g. ${pkg.offeredVersion.nextPatch()}) so the watch starts the download from zero. ${summary()}"
        }

        fun onDfu(e: BluetoothDfu.Event): Step? =
            when (e) {
                is BluetoothDfu.Event.StateChanged -> {
                    commLog.event("DFU_STATE", "${e.from} → ${e.to}")
                    onEvent(TransportEvent.Dfu(lastDfuPct.coerceAtLeast(0), e.to.lowercase()))
                    null
                }
                is BluetoothDfu.Event.Upload -> {
                    val pct = if (e.total > 0) (e.sent * 100L / e.total).toInt() else 0
                    if (pct != lastDfuPct) {
                        lastDfuPct = pct
                        if (pct % 10 == 0) commLog.event("DFU_UPLOAD", "${e.sent}/${e.total}")
                        onEvent(TransportEvent.Dfu(pct, "upload"))
                    }
                    null
                }
                BluetoothDfu.Event.Completed -> {
                    dfuRunning = false
                    dfuResult = "completed (test → swap → confirm)"
                    commLog.event("DFU_DONE", "completed")
                    onEvent(TransportEvent.Dfu(100, "done"))
                    Step.Continue
                }
                is BluetoothDfu.Event.Failed -> {
                    dfuRunning = false
                    dfuResult = "selhalo v ${e.state}: ${e.message}"
                    commLog.event("DFU_FAILED", dfuResult!!)
                    Step.Failed("The Bluetooth radio DFU failed in ${e.state}: ${e.message}. ${summary()}")
                }
                is BluetoothDfu.Event.Canceled -> {
                    dfuRunning = false
                    dfuResult = "cancelled in ${e.state}"
                    commLog.event("DFU_CANCELED", e.state)
                    Step.Failed("The Bluetooth radio DFU was cancelled (${e.state}). ${summary()}")
                }
            }

        fun summary(): String =
            buildString {
                append("Transferred: ")
                append(coverage().joinToString { "${it.component.label} ${it.reads} READ ${it.bytesServed} B (${it.uniqueBytes}/${it.size} B unique)" })
                append(". Watch progress: ${lastWatchProgress?.let { "$it %" } ?: "—"}.")
                append(" Radio DFU: ${dfuResult ?: "not requested"}.")
                append(" Time ${(System.currentTimeMillis() - t0) / 1000} s.")
            }
    }

    private fun parseRequest(raw: String): JSONObject? {
        val o = runCatching { JSONObject(raw) }.getOrNull() ?: return null
        if (o.has("operation")) return o
        for (key in listOf("Body", "body", "Content", "content")) {
            o.optJSONObject(key)?.let { inner ->
                if (inner.has("operation")) return inner
                inner.optJSONObject("TransferReq")?.let { return it }
            }
            o.optString(key).takeIf { it.startsWith("{") }?.let { s ->
                runCatching { JSONObject(s) }.getOrNull()?.takeIf { it.has("operation") }?.let { return it }
            }
        }
        return o.optJSONObject("TransferReq")
    }
}
