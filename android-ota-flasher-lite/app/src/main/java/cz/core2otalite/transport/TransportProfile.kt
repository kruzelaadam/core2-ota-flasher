package cz.core2otalite.transport

/**
 * Every wire-level value the transport engine uses, in one place (HowToFlash §12: filling
 * in captured values must only touch this file and the transport handlers, never the
 * package engine).
 *
 * Provenance tags:
 *  [REFERENCE]  taken from the stock Suunto Android app (NordicOtaModel,
 *               FirmwareUpdateManager, NordicDfu / mcumgr), see docs/OTA_PROTOCOL.md of
 *               flasher 0.4.x, and exercised on a real Core 2 by flasher 0.4.x
 *               (Version/Info accepted, READ requests served).
 *  [FLASHER]    a choice of this app (timeouts, retries), not part of the protocol.
 *  [ZACHYTIT]   still unknown. The app does not invent a value; it logs raw data and
 *               refuses to interpret it.
 */
object TransportProfile {
    // --- MDS resources (Whiteboard over BLE via the Suunto libmds) ------------- [REFERENCE]
    const val RES_REQUEST = "/Update/Transfer/Nordic/Request"
    const val RES_VERSION_INFO = "/Update/Transfer/Nordic/Version/Info"
    const val RES_DATA_RESPONSE = "/Update/Transfer/Nordic/Data/Response"
    const val RES_INFO = "/Info"

    /**
     * Where the installed firmware version is read from. [ZACHYTIT] the exact field: the
     * response is searched for X.Y.Z values under version/firmware/sw keys and the HIGHEST
     * candidate is taken. Taking the highest is conservative for the "offered must be
     * strictly newer" gate. No candidate = unknown = fail-closed.
     */
    val VERSION_RESOURCES = listOf("/Info", "/Update/Info", "/Device/Info")

    // --- TransferReq.operation (stock NordicOtaOperationType) ------------------ [REFERENCE]
    const val OP_INFO = 0
    const val OP_READ = 1
    const val OP_DFU = 2
    const val OP_PROGRESS = 3
    const val OP_FAIL_REASON = 4

    // --- JSON contracts ------------------------------------------------------- [REFERENCE]
    // Version/Info:  {"TransferVersionRes":{"versionList":[{"type","version","size","crc32"},…]}}
    // Data/Response: {"TransferDataRes":{"result":0,"fileRequest":{fileType,fileOffset,fileSize},
    //                 "blockCrc":<crc32(block) as signed int32>,"blockData":[signed bytes]}}
    const val KEY_VERSION_RES = "TransferVersionRes"
    const val KEY_VERSION_LIST = "versionList"
    const val KEY_DATA_RES = "TransferDataRes"

    // --- Bluetooth radio DFU (type 3) via mcumgr/SMP ---------------------------- [REFERENCE]
    // Stock: FirmwareUpgradeManager mode TEST_AND_CONFIRM, estimated swap 10 s, keep app
    // settings, NOT_SUPPORTED in CONFIRM = success. mcumgr confirms after the radio has
    // rebooted into the new image; without the confirm MCUboot reverts (§6 rollback).
    const val DFU_SWAP_TIME_MS = 10_000

    // --- Connection life cycle, as the stock app runs it ---------------------- [REFERENCE]
    // ReconnectState.RECONNECT_DELAY_MS: reconnect 4 s after the link was lost. WatchConnector:
    // once BLE is up, wait up to 45 s for libmds to register the watch (MDS/ConnectedDevices POST);
    // stock never POSTs ConnectedDevices itself. NordicOtaModel: on every (re)connect subscribe
    // Nordic/Request and PUT Version/Info again. NgBleManager.disconnectCb: close GATT, then
    // bypassDisconnect + disconnectCompleted(wb, true) 1 ms later (see BleSerialInject).
    const val RECONNECT_DELAY_MS = 4_000L
    const val REGISTRATION_TIMEOUT_MS = 45_000L

    // --- Not known ------------------------------------------------------------- [ZACHYTIT]
    // * failReason → device error code (e.g. 002C.03): raw value is shown and logged only.
    // * A per-part "verify" or "activate" opcode: none exists in the stock pull flow. The
    //   watch checks blockCrc/size/crc32 itself, activates and reboots on its own and
    //   reports PROGRESS 100. The phone verifies what it can: every block it served is an
    //   exact slice of the pre-flighted bytes, and every part the watch read was read whole.
    // * Relay of Epson parts from the nRF54L10 to the Epson MCU: done inside the watch.

    // --- Timeouts --------------------------------------------------------------- [FLASHER]
    const val CONNECT_TIMEOUT_MS = 55_000L
    const val CONNECT_ATTEMPTS = 3
    const val FIRST_REQUEST_MS = 10 * 60_000L
    const val TRANSFER_IDLE_MS = 3 * 60_000L
    const val DFU_IDLE_MS = 6 * 60_000L
    const val RECONNECT_WINDOW_MS = 4 * 60_000L
    const val READBACK_WINDOW_MS = 5 * 60_000L
    const val MAX_DROPS_BEFORE_DATA = 8

    /**
     * Once this app is off the watch, the LE link must be down within this time (after the stock
     * reconnect delay), or another app holds it and the run stops (LinkGuard).
     */
    const val FOREIGN_LINK_GRACE_MS = 6_000L
}
