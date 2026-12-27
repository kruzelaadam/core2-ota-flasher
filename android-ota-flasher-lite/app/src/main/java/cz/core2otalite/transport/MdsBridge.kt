package cz.core2otalite.transport

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.movesense.mds.Logger
import com.movesense.mds.Mds
import com.movesense.mds.MdsConnectionListener
import com.movesense.mds.MdsException
import com.movesense.mds.MdsNotificationListener
import com.movesense.mds.MdsResponseListener
import com.movesense.mds.MdsSubscription
import cz.core2otalite.transport.ble.BleManagerGattHack
import cz.core2otalite.transport.ble.BleSerialInject
import cz.core2otalite.transport.ble.BondedCore2Devices
import cz.core2otalite.transport.mds.KompostiConfig
import cz.core2otalite.transport.mds.MdsEngine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Thin coroutine wrapper around MDS (libmds.so). Every Whiteboard call is written to [commLog]
 * in full. Cancel / timeout always disconnects so the UI is not stuck on BLE.
 *
 * Connecting works as in the stock Suunto app [REFERENCE: WatchConnector, MdsRx, NgBleManager]:
 * BleManager opens GATT and calls bypassConnect, libmds says HELLO, sets the watch up and
 * registers it itself, which arrives as a `MDS/ConnectedDevices` POST event (Status 201, with a
 * `Connection`). [connect] waits for that event, then checks that `/Info` answers. It never POSTs
 * ConnectedDevices itself: stock never does, and in the 2.0.0 log such a POST got in ahead of the
 * native registration after a reconnect, after which subscribing Nordic/Request failed locally
 * with 404 NOT_FOUND.
 *
 * Losing the watch is reported through [linkLostListener] as soon as libmds drops the route
 * (disconnectCb), BLE drops (MDS onDisconnect) or libmds unregisters the watch (DEL event).
 */
class MdsBridge(
    context: Context,
    private val commLog: CommSessionLog? = null,
) {
    private val tag = "MdsBridge"
    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile
    private var activeMac: String? = null

    /** Serial whose registration [connect] returned; a DEL event for it is a link loss. */
    @Volatile
    private var connectedSerial: String? = null

    private var connectedDevicesSub: MdsSubscription? = null
    private var logcatMirror: MdsLogcatMirror? = null

    /** Set while [connect] waits: a native disconnect then ends the attempt at once. */
    @Volatile
    private var handshakeLost: ((String) -> Unit)? = null

    @Volatile
    private var registrationWaiter: RegistrationWaiter? = null

    private val connectAttempts = AtomicInteger(0)

    val mds: Mds

    /** Fires when BLE/Whiteboard drops after [connect] returned. Cleared on disconnect. */
    @Volatile
    var linkLostListener: ((String) -> Unit)? = null

    val engine: MdsEngine.Loaded

    init {
        // One bridge per flash run; the previous one stops mirroring into its finished log.
        current?.retire()
        current = this
        engine = MdsEngine.ensureLoaded(appContext)
        commLog?.note(
            "MDS engine=${engine.kind} ${engine.description} sha256=${engine.sha256 ?: "?"}" +
                (engine.note?.let { " NOTE: $it" } ?: ""),
        )
        // KompostiSettings.xml must exist before SDSInternalWrapper.startService().
        KompostiConfig.install(appContext) { commLog?.note(it) }
        runCatching { Logger.setPipeToOSLoggingEnabled(true) }
            .onFailure { Log.w(tag, "setPipeToOSLoggingEnabled failed: $it") }
        // Build MDS first — touching BleManager before startService broke 0.3.7.
        mds =
            Mds.builder()
                .validateJson(false)
                .operationTimeoutMs(120_000)
                .responseHandler(mainHandler)
                .logLevel(Logger.LogLevel.TRACE)
                .build(appContext)
        commLog?.note("MDS built with LogLevel.TRACE + pipeToOSLoggingEnabled")
        BleManagerGattHack.ensureSuuntoCustomMapped { commLog?.note(it) }
        BleManagerGattHack.dumpMappedServices { commLog?.note(it) }
        BleManagerGattHack.setAutoReconnect(false) { commLog?.note(it) }
        BleSerialInject.install { commLog?.note(it) }
        BleSerialInject.setWbDisconnectListener(::onNativeDisconnect)
        subscribeConnectedDevices()
        if (commLog != null) {
            logcatMirror = MdsLogcatMirror(commLog).also { it.start() }
        }
    }

    data class Connected(
        val macAddress: String,
        /** Host for `suunto://{host}/…` URIs: the 12-hex serial (numeric wbId is a local 404). */
        val serial: String,
        val via: String,
        /** DeviceInfo.Mode of the native registration (5 in application mode), null if absent. */
        val mode: Int? = null,
    )

    private class Registration(
        val serial: String,
        val mode: Int?,
        val sw: String?,
        val route: String?,
        val via: String,
    )

    private class RegistrationWaiter(
        val serial: String?,
        val deferred: CompletableDeferred<Registration>,
    )

    /**
     * Opens BLE and waits until libmds has registered the watch and `/Info` answers.
     * Fails fast when the link goes away during the handshake (BleManager no longer retries on
     * its own); the caller decides about the next attempt.
     *
     * @param serialHint serial from the BLE name `Suunto Core 2 {serial}`; it is injected into
     * the device triples before HELLO and must match the registration.
     */
    suspend fun connect(
        macAddress: String,
        serialHint: String?,
        timeoutMs: Long,
        onPhase: ((String) -> Unit)? = null,
    ): Connected {
        val t0 = System.currentTimeMillis()
        val attempt = connectAttempts.incrementAndGet()
        val serial = serialHint?.trim()?.takeIf { it.isNotEmpty() }
        val bleName =
            runCatching {
                BondedCore2Devices.list(appContext).firstOrNull { it.address.equals(macAddress, true) }?.name
            }.getOrNull()
        activeMac = macAddress
        connectedSerial = null
        commLog?.event(
            "CONNECT",
            "mac=$macAddress serial=${serial ?: "?"} name=${bleName ?: "?"} timeoutMs=$timeoutMs",
        )
        onPhase?.invoke("Connecting BLE $macAddress…")
        BleSerialInject.setPending(macAddress, serial, bleName) { commLog?.note(it) }
        BleManagerGattHack.resetAddressMapHandles { commLog?.note(it) }

        val failure = AtomicReference<Throwable?>(null)
        val bleUp = AtomicBoolean(false)
        val registered = CompletableDeferred<Registration>()
        registrationWaiter = RegistrationWaiter(serial, registered)
        handshakeLost = { why ->
            if (failure.compareAndSet(null, IllegalStateException("The link closed during the handshake ($why)."))) {
                commLog?.event("CONNECT_FAIL", "handshake: $why")
            }
        }

        mds.connect(
            macAddress,
            object : MdsConnectionListener {
                private fun stale() = connectAttempts.get() != attempt

                override fun onConnect(mac: String) {
                    if (stale()) return
                    bleUp.set(true)
                    commLog?.event(
                        "CONNECT_STATE",
                        "BLE up mac=$mac wb=${BleManagerGattHack.wbAddressFor(mac) ?: "—"}; " +
                            "waiting for libmds HELLO + its ConnectedDevices registration",
                    )
                    onPhase?.invoke("BLE connected, waiting for the Suunto library to register the watch…")
                }

                override fun onConnectionComplete(mac: String, serial: String) {
                    // Movesense Mds only reports POSTs whose addressInfo is an array with name "BLE";
                    // libmds registrations carry an object there. Informational only.
                    commLog?.note("Mds onConnectionComplete mac=$mac serial=$serial (informational)")
                }

                override fun onError(error: MdsException) {
                    if (stale()) return
                    Log.e(tag, "connect error", error)
                    commLog?.error("CONNECT", macAddress, error, System.currentTimeMillis() - t0)
                    failure.compareAndSet(null, error)
                }

                override fun onDisconnect(mac: String) {
                    if (stale()) return
                    Log.w(tag, "onDisconnect $mac")
                    commLog?.event("DISCONNECT", "mac=$mac")
                    if (connectedSerial != null) {
                        linkLostListener?.invoke("BLE link dropped (MDS onDisconnect $mac)")
                    } else {
                        handshakeLost?.invoke("MDS onDisconnect")
                    }
                }
            },
        )

        try {
            return withTimeout(timeoutMs) {
                val reg = awaitRegistration(macAddress, serial, t0, registered, failure, bleUp)
                onPhase?.invoke("Watch registered (${reg.serial}), checking /Info…")
                probeInfo(reg.serial, macAddress, failure)
                handshakeLost = null
                registrationWaiter = null
                connectedSerial = reg.serial
                commLog?.event(
                    "CONNECT_OK",
                    "mac=$macAddress uriHost=${reg.serial} mode=${reg.mode ?: "?"} sw=${reg.sw ?: "?"} " +
                        "route=${reg.route ?: "?"} via=${reg.via} elapsedMs=${System.currentTimeMillis() - t0}",
                )
                onPhase?.invoke("Watch ready (${reg.serial})")
                Connected(macAddress = macAddress, serial = reg.serial, via = reg.via, mode = reg.mode)
            }
        } catch (e: TimeoutCancellationException) {
            commLog?.error("CONNECT", macAddress, e, System.currentTimeMillis() - t0)
            val hint =
                if (bleUp.get()) {
                    "BLE was up, but the Suunto library did not register the watch."
                } else {
                    "No BLE link. Is the watch in range, paired and not used by another app?"
                }
            disconnect(macAddress)
            throw IllegalStateException("Connecting to $macAddress did not finish within ${timeoutMs / 1000} s. $hint", e)
        } catch (e: CancellationException) {
            commLog?.event("CONNECT_CANCELLED", "mac=$macAddress")
            disconnect(macAddress)
            throw e
        } catch (t: Throwable) {
            // Failure path: drop GATT so the caller can retry cleanly.
            disconnect(macAddress)
            throw t
        }
    }

    private suspend fun awaitRegistration(
        macAddress: String,
        serial: String?,
        t0: Long,
        registered: CompletableDeferred<Registration>,
        failure: AtomicReference<Throwable?>,
        bleUp: AtomicBoolean,
    ): Registration {
        var linkDownSince = 0L
        var lastPoll = 0L
        while (true) {
            failure.get()?.let { throw it }
            withTimeoutOrNull(250) { registered.await() }?.let { return it }
            if (!bleUp.get()) continue
            val now = System.currentTimeMillis()
            if (!BleManagerGattHack.isBleLinkUp(macAddress)) {
                // BleManager does not reconnect by itself any more: a link that is gone stays gone.
                if (linkDownSince == 0L) linkDownSince = now
                if (now - linkDownSince >= LINK_GONE_MS) {
                    throw IllegalStateException("The BLE link disappeared during the handshake.")
                }
                continue
            }
            linkDownSince = 0L
            // Backup in case the event was missed: libmds' own list of registered devices.
            if (serial != null && now - t0 >= POLL_AFTER_MS && now - lastPoll >= POLL_EVERY_MS) {
                lastPoll = now
                pollRegistration(serial)?.let { return it }
            }
        }
    }

    /** GET MDS/ConnectedDevices; a hit counts only if the watch then answers /Info. */
    private suspend fun pollRegistration(serial: String): Registration? {
        suspend fun tryGet(uri: String, timeoutMs: Long): String? =
            try {
                get(uri, "{}", timeoutMs)
            } catch (c: CancellationException) {
                throw c
            } catch (t: Throwable) {
                null
            }
        val raw = tryGet("suunto://MDS/ConnectedDevices", 5_000) ?: return null
        if (!mentionsSerial(raw, serial)) return null
        val answers = tryGet("suunto://$serial/Info", 8_000) != null
        commLog?.note("poll: $serial listed in MDS/ConnectedDevices, /Info ${if (answers) "answers" else "does not answer"}")
        return if (answers) Registration(serial, null, null, null, "poll MDS/ConnectedDevices + /Info") else null
    }

    private fun mentionsSerial(
        raw: String,
        serial: String,
    ): Boolean {
        fun walk(node: Any?, depth: Int): Boolean {
            if (depth > 8 || node == null) return false
            return when (node) {
                is JSONObject -> {
                    node.keys().asSequence().any { k ->
                        val v = node.opt(k)
                        (k.equals("Serial", ignoreCase = true) && v is String && v.equals(serial, ignoreCase = true)) ||
                            walk(v, depth + 1)
                    }
                }
                is JSONArray -> (0 until node.length()).any { walk(node.opt(it), depth + 1) }
                else -> false
            }
        }
        val trimmed = raw.trim()
        return runCatching {
            when {
                trimmed.startsWith("{") -> walk(JSONObject(trimmed), 0)
                trimmed.startsWith("[") -> walk(JSONArray(trimmed), 0)
                else -> false
            }
        }.getOrDefault(false)
    }

    private suspend fun probeInfo(
        host: String,
        macAddress: String,
        failure: AtomicReference<Throwable?>,
    ) {
        var last: Throwable? = null
        repeat(INFO_PROBES) {
            failure.get()?.let { throw it }
            if (!BleManagerGattHack.isBleLinkUp(macAddress)) {
                throw IllegalStateException("The BLE link dropped right after the watch registered.")
            }
            try {
                get("suunto://$host/Info", "{}", timeoutMs = 8_000)
                return
            } catch (c: CancellationException) {
                throw c
            } catch (t: Throwable) {
                last = t
            }
            delay(400)
        }
        throw IllegalStateException("The watch is registered, but /Info does not answer (${last?.message}).")
    }

    private fun onNativeDisconnect(
        wbAddress: String,
        macAddress: String?,
    ) {
        val active = activeMac
        if (macAddress != null && active != null && !macAddress.equals(active, ignoreCase = true)) return
        commLog?.event(
            "WB_DISCONNECT_CB",
            "wb=$wbAddress mac=${macAddress ?: "?"} — libmds dropped the route; GATT closed, " +
                "bypassDisconnect + disconnectCompleted sent like stock NgBleManager",
        )
        handshakeLost?.invoke("libmds disconnectCb wb=$wbAddress")
        linkLostListener?.invoke("the Suunto library closed the link to the watch (disconnectCb $wbAddress)")
    }

    private fun subscribeConnectedDevices() {
        runCatching {
            connectedDevicesSub?.unsubscribe()
            connectedDevicesSub =
                mds.subscribe(
                    Mds.URI_EVENTLISTENER,
                    """{"Uri":"suunto://MDS/ConnectedDevices"}""",
                    object : MdsNotificationListener {
                        override fun onNotification(data: String) {
                            Log.i(tag, "ConnectedDevices notify ${data.take(300)}")
                            onConnectedDevicesEvent(data)
                        }

                        override fun onError(error: MdsException) {
                            Log.w(tag, "ConnectedDevices sub error", error)
                            commLog?.error("SUBSCRIBE", "ConnectedDevices", error, 0)
                        }
                    },
                )
            commLog?.note("Subscribed MDS EventListener → ConnectedDevices (registrations of the watch)")
        }.onFailure {
            commLog?.note("ConnectedDevices subscribe failed: $it")
        }
    }

    private fun onConnectedDevicesEvent(data: String) {
        commLog?.notify("suunto://MDS/ConnectedDevices", data)
        val o = runCatching { JSONObject(data) }.getOrNull() ?: return
        val method = o.optString("Method")
        val status = o.optJSONObject("Response")?.optInt("Status", -1) ?: -1
        val body = o.optJSONObject("Body") ?: return
        val info = body.optJSONObject("DeviceInfo")
        val serial = body.optString("Serial").ifBlank { info?.optString("Serial").orEmpty() }.trim()
        when (method) {
            "POST" -> {
                // A registration made by libmds carries Connection {UUID, Type}; a client POST
                // (e.g. a 409 echo) only carries what the client sent.
                val connection = body.optJSONObject("Connection")
                if (status !in 200..299 || connection == null || serial.isEmpty()) return
                val reg =
                    Registration(
                        serial = serial,
                        mode = info?.takeIf { it.has("Mode") }?.optInt("Mode"),
                        sw = info?.optString("sw")?.ifBlank { info.optString("SwVersion") }?.ifBlank { null },
                        route = connection.optString("UUID").ifBlank { null },
                        via = "libmds ConnectedDevices POST $status",
                    )
                commLog?.event(
                    "MDS_REGISTERED",
                    "serial=$serial status=$status mode=${reg.mode ?: "?"} sw=${reg.sw ?: "?"} " +
                        "route=${reg.route ?: "?"} type=${connection.optString("Type")}",
                )
                val w = registrationWaiter
                if (w != null && (w.serial == null || w.serial.equals(serial, ignoreCase = true))) {
                    w.deferred.complete(reg)
                }
            }
            "DEL" -> {
                commLog?.event("MDS_UNREGISTERED", "serial=$serial status=$status")
                val mine = connectedSerial
                if (mine != null && mine.equals(serial, ignoreCase = true)) {
                    linkLostListener?.invoke("the Suunto library unregistered the watch (ConnectedDevices DEL)")
                }
            }
        }
    }

    fun isLinkUp(macAddress: String): Boolean = BleManagerGattHack.isBleLinkUp(macAddress)

    fun disconnect(macAddress: String? = activeMac) {
        val mac = macAddress ?: return
        linkLostListener = null
        handshakeLost = null
        registrationWaiter = null
        connectedSerial = null
        BleSerialInject.clearPending()
        commLog?.event("DISCONNECT_REQ", "mac=$mac")
        runCatching { mds.disconnect(mac) }
        if (activeMac.equals(mac, true)) activeMac = null
    }

    fun abort() {
        val mac = activeMac
        commLog?.event("ABORT", "activeMac=$mac")
        if (mac != null) disconnect(mac)
        // Keep mirroring for a moment so the disconnect itself is in the log.
        mainHandler.postDelayed({ logcatMirror?.stop() }, 1_500)
    }

    /** A newer bridge took over: stop writing into this run's log. */
    private fun retire() {
        linkLostListener = null
        handshakeLost = null
        registrationWaiter = null
        runCatching { connectedDevicesSub?.unsubscribe() }
        connectedDevicesSub = null
        logcatMirror?.stop()
        logcatMirror = null
    }

    /**
     * A call that got no answer in time. Deliberately not a CancellationException: callers treat
     * it as a failed call, and the flash state machine must not report it as a user cancel.
     */
    class CallTimeoutException(message: String) : Exception(message)

    private suspend fun call(
        method: String,
        uri: String,
        body: String,
        timeoutMs: Long,
        quiet: Boolean = false,
        invoke: (MdsResponseListener) -> Unit,
    ): String {
        val t0 = System.currentTimeMillis()
        if (!quiet) commLog?.request(method, uri, body)
        val result =
            try {
                withTimeoutOrNull(timeoutMs) {
                    suspendCancellableCoroutine<String> { cont ->
                        invoke(
                            object : MdsResponseListener {
                                override fun onSuccess(data: String) {
                                    val elapsed = System.currentTimeMillis() - t0
                                    if (!quiet) {
                                        Log.i(tag, "$method $uri ok (${data.length} chars)")
                                        commLog?.response(method, uri, data, elapsed)
                                    }
                                    if (cont.isActive) cont.resume(data)
                                }

                                override fun onError(error: MdsException) {
                                    val elapsed = System.currentTimeMillis() - t0
                                    Log.e(tag, "$method $uri error", error)
                                    commLog?.error(method, uri, error, elapsed)
                                    if (cont.isActive) cont.resumeWithException(error)
                                }
                            },
                        )
                        cont.invokeOnCancellation {
                            commLog?.event("CALL_CANCEL", "$method $uri")
                        }
                    }
                }
            } catch (t: Throwable) {
                if (t !is MdsException) {
                    commLog?.error(method, uri, t, System.currentTimeMillis() - t0)
                }
                throw t
            }
        if (result == null) {
            val e = CallTimeoutException("$method $uri: no answer within $timeoutMs ms")
            commLog?.error(method, uri, e, System.currentTimeMillis() - t0)
            throw e
        }
        return result
    }

    suspend fun put(uri: String, contract: String, timeoutMs: Long = 60_000): String =
        call("PUT", uri, contract, timeoutMs) { mds.put(uri, contract, it) }

    /** PUT without REQ/RSP transcript lines (bulk data); errors are still logged in full. */
    suspend fun putQuiet(uri: String, contract: String, timeoutMs: Long = 60_000): String =
        call("PUT", uri, contract, timeoutMs, quiet = true) { mds.put(uri, contract, it) }

    suspend fun get(uri: String, contract: String, timeoutMs: Long = 60_000): String =
        call("GET", uri, contract, timeoutMs) { mds.get(uri, contract, it) }

    class LiveSubscription internal constructor(
        val uri: String,
        val events: ReceiveChannel<Result<String>>,
        private val onClose: () -> Unit,
    ) {
        fun close() = onClose()
    }

    /**
     * Stock Suunto routes device subscriptions through `suunto://MDS/EventListener`
     * with `{"Uri":"<serial>/<path>"}` (MdsRx.subscribe). An error ACK means the engine
     * could not resolve the resource and MDS has already dropped the subscription, so
     * this throws instead of reporting it as armed. Later errors arrive on [LiveSubscription.events].
     */
    suspend fun openSubscription(
        uri: String,
        viaEventListener: Boolean,
        ackTimeoutMs: Long = 8_000,
    ): LiveSubscription {
        val channel = Channel<Result<String>>(Channel.UNLIMITED)
        val t0 = System.currentTimeMillis()
        val subUri = if (viaEventListener) Mds.URI_EVENTLISTENER else uri
        val subContract =
            if (viaEventListener) {
                JSONObject().put("Uri", uri.removePrefix("suunto://")).toString()
            } else {
                "{}"
            }
        commLog?.request("SUBSCRIBE", if (viaEventListener) "$subUri → $uri" else uri, subContract)
        val ack = CompletableDeferred<Unit>()
        val sub =
            mds.subscribe(
                subUri,
                subContract,
                object : MdsNotificationListener {
                    override fun onNotification(data: String) {
                        commLog?.notify(uri, data)
                        channel.trySend(Result.success(data))
                    }

                    override fun onError(error: MdsException) {
                        commLog?.error("SUBSCRIBE_NOTIFY", uri, error, System.currentTimeMillis() - t0)
                        if (!ack.isCompleted) ack.completeExceptionally(error)
                        channel.trySend(Result.failure(error))
                    }
                },
                object : MdsResponseListener {
                    override fun onSuccess(data: String) {
                        commLog?.response(
                            "SUBSCRIBE_OK",
                            uri,
                            data.ifBlank { "(empty)" },
                            System.currentTimeMillis() - t0,
                        )
                        if (!ack.isCompleted) ack.complete(Unit)
                    }

                    override fun onError(error: MdsException) {
                        commLog?.error("SUBSCRIBE", uri, error, System.currentTimeMillis() - t0)
                        if (!ack.isCompleted) ack.completeExceptionally(error)
                        channel.trySend(Result.failure(error))
                    }
                },
            )

        fun close() {
            runCatching { sub?.unsubscribe() }
            channel.close()
            commLog?.event("UNSUBSCRIBE", uri)
        }

        val acked =
            try {
                withTimeoutOrNull(ackTimeoutMs) { ack.await() }
            } catch (t: Throwable) {
                close()
                throw t
            }
        if (acked == null) {
            commLog?.note(
                "SUBSCRIBE no ACK within ${ackTimeoutMs}ms for $uri — keeping it; " +
                    "an error notification will still end it",
            )
        }
        return LiveSubscription(uri, channel, ::close)
    }

    private companion object {
        /** The previous run's bridge, retired when a new one is built. */
        @Volatile
        var current: MdsBridge? = null

        /** A down link is treated as gone after this long (BleManager auto-reconnect is off). */
        const val LINK_GONE_MS = 1_500L

        /** Look at MDS/ConnectedDevices only if no registration event came by then. */
        const val POLL_AFTER_MS = 12_000L
        const val POLL_EVERY_MS = 4_000L

        /** /Info attempts after the registration (400 ms apart, 8 s timeout each). */
        const val INFO_PROBES = 10
    }
}
