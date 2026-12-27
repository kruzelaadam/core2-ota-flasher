package cz.core2otalite.transport.ble

import android.Manifest
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager

/**
 * Keeps other Whiteboard clients off the watch while this app flashes it.
 *
 * Android shares one LE link between every app that connects to the watch, and the watch cannot
 * tell their Whiteboard clients apart. In the flasher 2.0.2 log (2026-12-16 13:59) a second
 * client was on the link:
 *  - the watch answered request ids this libmds never sent;
 *  - a HELLO_ACK nobody here asked for came about 4.8 s after every handshake, and libmds dropped
 *    its route on it;
 *  - while this app was reconnecting, the other client answered the watch's READ requests itself,
 *    and the watch went on at 8700 although this app had served only up to 8250.
 *
 * Force stop does not keep the Suunto app away. Its notification listener (AncsService) runs in
 * the `:suuntoconnectivity` process together with SuuntoConnectivityService, and it also has a
 * CompanionDeviceService. The system binds both on its own, which restarts the app [REFERENCE:
 * Suunto 6.16.6 AndroidManifest]. Without the Nearby devices permission (BLUETOOTH_CONNECT) no app
 * can open a GATT link, whoever starts it.
 */
object LinkGuard {
    class Client(val packageName: String, val label: String, val howToStop: String)

    /** Apps known to talk Whiteboard to a Core 2. */
    val KNOWN_CLIENTS =
        listOf(
            Client(
                "com.stt.android.suunto",
                "Suunto",
                "Settings → Apps → Suunto → Permissions → Nearby devices → Don't allow (allow it again after flashing). " +
                    "Force stop is not enough: the system restarts the app through its notification listener and CompanionDeviceService.",
            ),
            Client(
                "cz.core2ota",
                "Core 2 OTA flasher (older)",
                "uninstall it, or remove its Nearby devices permission (its service can connect to the watch by itself).",
            ),
            Client(
                "cz.core2ota.debug",
                "Core 2 OTA flasher debug (older)",
                "uninstall it, or remove its Nearby devices permission (its service can connect to the watch by itself).",
            ),
        )

    data class ClientState(
        val client: Client,
        val installed: Boolean,
        /** Holds BLUETOOTH_CONNECT, i.e. may open a GATT link at any moment. */
        val bluetoothGranted: Boolean,
        /** ApplicationInfo.FLAG_STOPPED: still force-stopped (false = something started it since). */
        val stopped: Boolean?,
    ) {
        val blocks: Boolean get() = installed && bluetoothGranted

        override fun toString(): String =
            if (!installed) {
                "${client.packageName}: not installed"
            } else {
                "${client.packageName}: Bluetooth ${if (bluetoothGranted) "ALLOWED" else "denied"}, " +
                    when (stopped) {
                        true -> "force-stopped"
                        false -> "not force-stopped (running or restarted)"
                        null -> "state unknown"
                    }
            }
    }

    @Suppress("DEPRECATION") // getApplicationInfo(String, ApplicationInfoFlags) needs API 33, minSdk is 31
    fun clientStates(ctx: Context): List<ClientState> {
        val pm = ctx.packageManager
        return KNOWN_CLIENTS.map { c ->
            val ai = runCatching { pm.getApplicationInfo(c.packageName, 0) }.getOrNull()
            if (ai == null) {
                ClientState(c, installed = false, bluetoothGranted = false, stopped = null)
            } else {
                ClientState(
                    c,
                    installed = true,
                    bluetoothGranted = pm.checkPermission(Manifest.permission.BLUETOOTH_CONNECT, c.packageName) == PackageManager.PERMISSION_GRANTED,
                    stopped = (ai.flags and ApplicationInfo.FLAG_STOPPED) != 0,
                )
            }
        }
    }

    /** Installed known clients that can still open a BLE link to the watch. */
    fun blockers(ctx: Context): List<ClientState> = clientStates(ctx).filter { it.blocks }

    /** Fail-closed message for [blockers], null when there are none. */
    fun blockerMessage(blockers: List<ClientState>): String? {
        if (blockers.isEmpty()) return null
        return "Another app has Bluetooth access and can connect to the watch over the same BLE link " +
            "(in the 2.0.2 log it dropped the flasher's link and answered the watch's firmware reads itself). " +
            blockers.joinToString(" ") { "${it.client.label}: ${it.client.howToStop}" } +
            " Then turn Bluetooth off and on and start the flash again."
    }

    /**
     * Whether any app on the phone has an LE link to [mac] now. getConnectedDevices(GATT) reports
     * the system-wide state (every app's GATT connections), not only this app's. Null = unknown.
     */
    fun linkUp(ctx: Context, mac: String): Boolean? =
        runCatching {
            val bm = ctx.getSystemService(BluetoothManager::class.java) ?: return null
            bm.getConnectedDevices(BluetoothProfile.GATT).any { it.address.equals(mac, ignoreCase = true) }
        }.getOrNull()
}
