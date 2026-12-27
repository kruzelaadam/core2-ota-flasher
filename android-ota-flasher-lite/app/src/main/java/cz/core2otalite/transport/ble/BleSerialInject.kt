package cz.core2otalite.transport.ble

import android.util.Log
import com.movesense.mds.BLEDelegate
import com.movesense.mds.BLEWrapper
import com.movesense.mds.internal.connectivity.BleManager
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Wraps the BLEDelegate of the Movesense [BleManager] (the Java half of the libmds BLE driver)
 * so that libmds gets the answers the stock Suunto app gives it
 * [REFERENCE: Suunto 6.16.6, com.suunto.connectivity.ngBleManager.NgBleManager].
 * Two callbacks differ between the two implementations:
 *
 * `getConnectedBleDevicesCb`: stock returns `[hexHandle, visibleSerial, peripheralName]` for each
 * connected watch, e.g. `[10000001, 2620C6005194, Suunto Core 2 2620C6005194]`. Movesense returns
 * `[wb, "", ""]`, and without a serial SDS never maps `suunto://{serial}/…`. Empty slots are
 * filled with the serial and BLE name of the watch being connected.
 *
 * `disconnectCb`: libmds calls it when it drops a route, e.g. when the watch says HELLO again
 * right after it accepted an OTA offer. Stock closes GATT; once the link is gone its deviceLost
 * posts `bypassDisconnect(handle)` and disconnectCb posts `disconnectCompleted(wb, true)`, both
 * 1 ms later on one handler thread. Movesense only disposes the GATT connection and never
 * confirms, so the native route stayed DISCONNECTING and the next `bypassConnect` with the same
 * handle was ignored: no connectCb, no HELLO, 20× 502 (flasher 2.0.0 log, 2026-12-14 22:30:39).
 * The wrapper sends both confirmations, in stock order.
 *
 * `suunto://{wbId}/…` is not an MDS REST host (SDS answers 404 locally); OTA uses the serial.
 */
object BleSerialInject {
    private const val TAG = "BleSerialInject"

    /** Logged under BleManager so the logcat mirror keeps these next to BleManager's own lines. */
    private const val LOG_TAG = "BleManager"

    /** NgBleManager.DEFAULT_RUNNABLE_DELAY_MS [REFERENCE]. */
    private const val STOCK_CALLBACK_DELAY_MS = 1L

    data class Pending(
        val macAddress: String,
        val serial: String,
        val bleName: String?,
    )

    private val pending = AtomicReference<Pending?>(null)

    /** Fired for every disconnectCb from libmds, with the MAC behind the handle (null if unknown). */
    @Volatile
    private var onWbDisconnect: ((wbAddress: String, macAddress: String?) -> Unit)? = null

    @Volatile
    private var installed = false

    /** Stock posts these callbacks on one handler thread; this is its counterpart. */
    private val callbackThread: ScheduledExecutorService =
        Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "wb-ble-callbacks").apply { isDaemon = true }
        }

    fun setPending(
        macAddress: String,
        serial: String?,
        bleName: String?,
        log: ((String) -> Unit)? = null,
    ) {
        val s = serial?.trim().orEmpty()
        if (s.isEmpty()) {
            pending.set(null)
            log?.invoke("BleSerialInject pending cleared (no serial)")
            return
        }
        val name = bleName?.trim()?.takeIf { it.isNotEmpty() }
        pending.set(Pending(macAddress = macAddress, serial = s, bleName = name))
        log?.invoke("BleSerialInject pending mac=$macAddress serial=$s name=${name ?: "—"}")
    }

    fun clearPending() {
        pending.set(null)
    }

    fun setWbDisconnectListener(listener: ((wbAddress: String, macAddress: String?) -> Unit)?) {
        onWbDisconnect = listener
    }

    fun install(log: ((String) -> Unit)? = null) {
        if (installed) {
            log?.invoke("BleSerialInject already installed")
            return
        }
        runCatching {
            val bm = BleManager.INSTANCE
            val wrapperField =
                BleManager::class.java.getDeclaredField("bleWrapper").apply {
                    isAccessible = true
                }
            val wrapper = wrapperField.get(bm) as BLEWrapper
            val forwarding =
                object : BLEDelegate {
                    override fun connectCb(wbAddress: String): Boolean = bm.connectCb(wbAddress)

                    override fun cancelConnectCb(wbAddress: String): Boolean =
                        bm.cancelConnectCb(wbAddress)

                    override fun disconnectCb(wbAddress: String): Boolean =
                        onDisconnectCb(bm, wrapper, wbAddress)

                    override fun sendCb(
                        wbAddress: String,
                        data: ByteArray,
                        length: Int,
                        requestId: Long,
                    ): Boolean = bm.sendCb(wbAddress, data, length, requestId)

                    override fun cancelSendCb(requestId: Long): Boolean = bm.cancelSendCb(requestId)

                    override fun deviceToWhiteboardCb(deviceId: Int): BLEWrapper.WbAddress =
                        bm.deviceToWhiteboardCb(deviceId)

                    override fun whiteboardToDevice(wbAddress: String): Int =
                        bm.whiteboardToDevice(wbAddress)

                    override fun getConnectedBleDevicesCb(): BLEWrapper.ConnectedDevices =
                        patchConnected(bm.getConnectedBleDevicesCb())
                }
            wrapper.setDelegate(forwarding)
            installed = true
            val msg =
                "BleSerialInject installed — stock-format device triples, and disconnectCb " +
                    "confirmed with bypassDisconnect + disconnectCompleted like NgBleManager"
            Log.i(TAG, msg)
            log?.invoke(msg)
        }.onFailure {
            Log.w(TAG, "BleSerialInject install failed", it)
            log?.invoke("BleSerialInject install failed: ${it.message}")
        }
    }

    private fun onDisconnectCb(
        bm: BleManager,
        wrapper: BLEWrapper,
        wbAddress: String,
    ): Boolean {
        val mac = BleManagerGattHack.macForWb(wbAddress) // read before BleManager forgets it
        val dropped = bm.disconnectCb(wbAddress) // disposes GATT, like stock bleCentral.disconnect
        if (dropped) {
            Log.i(
                LOG_TAG,
                "BleSerialInject disconnectCb($wbAddress) mac=${mac ?: "?"}: GATT closed; " +
                    "bypassDisconnect + disconnectCompleted(true) in ${STOCK_CALLBACK_DELAY_MS} ms (stock)",
            )
            callbackThread.schedule(
                { confirmDisconnect(wrapper, wbAddress, mac) },
                STOCK_CALLBACK_DELAY_MS,
                TimeUnit.MILLISECONDS,
            )
        } else {
            // Stock returns false without a completion as well.
            Log.w(LOG_TAG, "BleSerialInject disconnectCb($wbAddress): no BLE device for this handle")
        }
        runCatching { onWbDisconnect?.invoke(wbAddress, mac) }
            .onFailure { Log.w(TAG, "disconnect listener failed", it) }
        return dropped
    }

    /** Stock order: deviceLost's bypassDisconnect is posted before disconnectCb's completion. */
    private fun confirmDisconnect(
        wrapper: BLEWrapper,
        wbAddress: String,
        mac: String?,
    ) {
        if (mac != null && BleManagerGattHack.isBleLinkUp(mac)) {
            // Never for a link that is up again: it would tear down the new route.
            Log.w(LOG_TAG, "BleSerialInject bypassDisconnect($wbAddress) skipped — $mac is connected again")
        } else {
            runCatching { wrapper.bypassDisconnect(wbAddress) }
                .onSuccess { Log.i(LOG_TAG, "BleSerialInject bypassDisconnect($wbAddress)") }
                .onFailure { Log.w(LOG_TAG, "BleSerialInject bypassDisconnect($wbAddress) failed: $it") }
        }
        runCatching { wrapper.disconnectCompleted(wbAddress, true) }
            .onSuccess { Log.i(LOG_TAG, "BleSerialInject disconnectCompleted($wbAddress, true)") }
            .onFailure { Log.w(LOG_TAG, "BleSerialInject disconnectCompleted($wbAddress) failed: $it") }
    }

    private fun patchConnected(raw: BLEWrapper.ConnectedDevices): BLEWrapper.ConnectedDevices {
        val p = pending.get() ?: return raw
        val arr = raw.connectedDevices ?: return raw
        if (arr.isEmpty()) return raw
        val out = arr.copyOf()
        var patched = 0
        var i = 0
        while (i + 2 < out.size) {
            val wb = out[i]
            val slot1 = out[i + 1]
            val slot2 = out[i + 2]
            val mac = wb?.let { BleManagerGattHack.macForWb(it) }
            if (mac != null && !mac.equals(p.macAddress, ignoreCase = true)) {
                i += 3
                continue // another device: leave it alone
            }
            // Only empty slots are filled, so a real serial or name is never overwritten.
            if (slot1.isNullOrBlank()) {
                out[i + 1] = p.serial
                patched++
            }
            if (slot2.isNullOrBlank()) {
                // Stock: the peripheral name. Fallback: the serial, as flasher 2.0.0/2.0.1 sent.
                out[i + 2] = p.bleName ?: p.serial
                patched++
            }
            Log.i(
                LOG_TAG,
                "BleSerialInject patched wb=$wb serial='${out[i + 1]}' name='${out[i + 2]}' " +
                    "(was '$slot1'/'$slot2')",
            )
            i += 3
        }
        if (patched == 0) return raw
        return BLEWrapper.ConnectedDevices(out)
    }
}
