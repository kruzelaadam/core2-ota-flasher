package cz.core2flash.ui

import android.app.Application
import android.bluetooth.BluetoothAdapter
import android.content.Intent
import android.net.Uri
import android.provider.OpenableColumns
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import cz.core2flash.catalog.FirmwareCatalog
import cz.core2flash.catalog.OfficialFirmware
import cz.core2flash.flash.FlashEvent
import cz.core2flash.flash.FlashService
import cz.core2flash.flash.FlashStateMachine
import cz.core2flash.flash.Outcome
import cz.core2flash.flash.Stage
import cz.core2flash.flash.StageState
import cz.core2flash.pkg.Component
import cz.core2flash.pkg.FwVersion
import cz.core2flash.pkg.OtaZip
import cz.core2flash.pkg.PackageBuilder
import cz.core2flash.pkg.PackageBuilder.AppForm
import cz.core2flash.pkg.PackageError
import cz.core2flash.pkg.VerifiedPackage
import cz.core2flash.pkg.sha256
import cz.core2flash.transport.SuuntoPullTransport
import cz.core2flash.transport.TransportEvent
import cz.core2flash.transport.ble.BondedCore2Devices
import cz.core2flash.transport.ble.Core2Device
import cz.core2flash.transport.ble.LinkGuard
import cz.core2flash.transport.mds.MdsEngine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit

class Picked(val name: String, val bytes: ByteArray) {
    val sha: String = sha256(bytes)
}

data class StageView(val state: StageState = StageState.PENDING, val detail: String? = null)

/** One row of the official firmware picker. */
data class FirmwareRow(val fw: OfficialFirmware, val downloaded: Boolean)

data class UiState(
    val btPermission: Boolean = false,
    val devices: List<Core2Device> = emptyList(),
    val selectedMac: String? = null,
    val engine: String = "",
    val suuntoApp: String? = null,
    /** Known Whiteboard clients that still hold Bluetooth: flashing is blocked until it is empty. */
    val linkBlockers: List<LinkGuard.ClientState> = emptyList(),
    val linkGuardText: String = "",
    // --- official firmware (BASE) ---
    val firmwares: List<FirmwareRow> = emptyList(),
    val catalogStatus: String = "Loading the official firmware list…",
    val selectedFw: FwVersion? = null,
    val base: Picked? = null,
    val baseInfo: String? = null,
    // --- modified Application ---
    /** Flash Suunto's own Application (re-sealed with 4 B padding) under the offered version. */
    val original: Boolean = false,
    /** Complete OTA ZIP from the user, sent as is after the pre-flight against the selected official firmware. */
    val custom: Picked? = null,
    val app: Picked? = null,
    val appForm: AppForm = AppForm.SEALED,
    val padIfSame: Boolean = false,
    val offered: String = "",
    // --- pre-flight / flash ---
    val busy: String? = null,
    val preflightText: String? = null,
    val preflightOk: Boolean = false,
    /** Version the verified package offers to the watch (shown in the confirmation). */
    val verifiedOffered: String? = null,
    val builtZip: Picked? = null,
    val flashing: Boolean = false,
    val stages: Map<Stage, StageView> = Stage.entries.associateWith { StageView() },
    val parts: Map<String, Int> = emptyMap(),
    val watchProgress: Int? = null,
    val dfu: String? = null,
    val log: List<String> = emptyList(),
    val outcome: Outcome? = null,
    val outcomeMessage: String? = null,
    val commLogPath: String? = null,
    val toast: String? = null,
) {
    val selectedRow: FirmwareRow? get() = firmwares.firstOrNull { it.fw.version == selectedFw }
}

class FlashViewModel(app: Application) : AndroidViewModel(app) {
    private val _state = MutableStateFlow(UiState())
    val state: StateFlow<UiState> = _state

    /** Set only by a successful pre-flight of exactly the current inputs. */
    private var verified: VerifiedPackage? = null
    private var flashJob: Job? = null

    private val http = OkHttpClient.Builder().connectTimeout(30, TimeUnit.SECONDS).readTimeout(60, TimeUnit.SECONDS).build()
    private val catalog = FirmwareCatalog(app, http)

    init {
        refreshEngine()
        showFirmwares(catalog.cached(), "Checking Suunto for the official firmware list…")
        refreshCatalog()
    }

    fun consumeToast() = _state.update { it.copy(toast = null) }

    private fun toast(msg: String) = _state.update { it.copy(toast = msg) }

    fun refreshEngine() {
        val ctx = getApplication<Application>()
        val e = MdsEngine.current()
        val guard = LinkGuard.clientStates(ctx)
        _state.update {
            it.copy(
                engine = e?.let { l -> "${l.kind} — ${l.description}" + (l.note?.let { n -> " ($n)" } ?: "") } ?: "not loaded",
                suuntoApp = MdsEngine.suuntoAppVersion(ctx),
                linkBlockers = guard.filter { g -> g.blocks },
                linkGuardText = guard.filter { g -> g.installed }.joinToString("\n") { g -> g.toString() },
            )
        }
    }

    fun onPermissions(granted: Boolean) {
        _state.update { it.copy(btPermission = granted) }
        if (granted) refreshDevices()
    }

    fun bluetoothEnableIntent(): Intent? {
        val a = BondedCore2Devices.adapter(getApplication()) ?: return null
        return if (a.isEnabled) null else Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE)
    }

    fun refreshDevices() {
        val list = BondedCore2Devices.list(getApplication())
        _state.update { s -> s.copy(devices = list, selectedMac = s.selectedMac?.takeIf { m -> list.any { it.address == m } } ?: list.firstOrNull()?.address) }
    }

    fun selectDevice(mac: String) = _state.update { it.copy(selectedMac = mac) }

    // --- official firmware (BASE) ---------------------------------------------------------

    /** Reads Suunto's catalog once per app start; the cached or built-in list stays on failure. */
    fun refreshCatalog() {
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) { runCatching { catalog.refresh() } }
            result
                .onSuccess { showFirmwares(it, "Official list updated from Suunto (${it.size} versions).") }
                .onFailure { showFirmwares(catalog.cached(), "Could not reach Suunto (${it.message}). Showing the last known list.") }
        }
    }

    private fun showFirmwares(list: List<OfficialFirmware>, status: String) {
        val rows = list.map { FirmwareRow(it, catalog.isDownloaded(it)) }
        _state.update { s ->
            s.copy(firmwares = rows, catalogStatus = status, selectedFw = s.selectedFw?.takeIf { v -> rows.any { it.fw.version == v } } ?: rows.firstOrNull()?.fw?.version)
        }
        _state.value.selectedRow?.let { if (it.downloaded && _state.value.base == null) useDownloaded(it.fw) }
    }

    fun selectFirmware(v: FwVersion) {
        if (_state.value.flashing) return
        _state.update { invalidate(it).copy(selectedFw = v, base = null, baseInfo = null) }
        _state.value.selectedRow?.let { if (it.downloaded) useDownloaded(it.fw) }
    }

    private fun useDownloaded(fw: OfficialFirmware) {
        viewModelScope.launch {
            withContext(Dispatchers.IO) { runCatching { catalog.load(fw) } }
                .onSuccess { setBase(Picked(fw.fileName, it)) }
                .onFailure {
                    toast("${fw.version}: ${it.message}")
                    showFirmwares(_state.value.firmwares.map { r -> r.fw }, _state.value.catalogStatus)
                }
        }
    }

    fun downloadSelected() {
        val row = _state.value.selectedRow ?: return
        if (_state.value.busy != null) return
        if (row.downloaded) {
            toast("Official ${row.fw.version} is already downloaded and is used as the base.")
            useDownloaded(row.fw)
            return
        }
        _state.update { it.copy(busy = "Downloading official ${row.fw.version}…") }
        viewModelScope.launch {
            try {
                val bytes = withContext(Dispatchers.IO) { catalog.download(row.fw) }
                showFirmwares(_state.value.firmwares.map { it.fw }, _state.value.catalogStatus)
                if (_state.value.selectedFw == row.fw.version) setBase(Picked(row.fw.fileName, bytes))
                toast("Official ${row.fw.version} downloaded and verified.")
            } catch (t: Throwable) {
                toast("Download failed: ${t.message}")
            } finally {
                _state.update { it.copy(busy = null) }
            }
        }
    }

    private fun setBase(p: Picked) {
        val info =
            try {
                val z = OtaZip.open(p.bytes, "BASE")
                val app = z.part(Component.APPLICATION)
                buildString {
                    append(z.parts.joinToString(" · ") { "${it.component.label} ${it.desc.version}" })
                    append("\nApplication ${app.bytes.size} B · SHA-256 ${p.sha.take(16)}…")
                    if (FirmwareCatalog.KNOWN_SHA256.containsValue(p.sha)) append(" · known official package")
                }
            } catch (e: PackageError) {
                toast("The base package failed its check: ${e.message}")
                null
            }
        _state.update { s ->
            val baseV = info?.let { FwVersion.parse(OtaZip.open(p.bytes, "BASE").part(Component.APPLICATION).desc.version) }
            invalidate(s).copy(
                base = if (info != null) p else null,
                baseInfo = info,
                // Default: one patch above the official version (editable under Expert mode).
                offered = baseV?.nextPatch()?.toString() ?: s.offered,
            )
        }
    }

    // --- inputs (every change invalidates the pre-flight) ------------------------------

    private fun invalidate(s: UiState): UiState {
        verified = null
        return s.copy(preflightText = null, preflightOk = false, builtZip = null, verifiedOffered = null)
    }

    fun setOriginal(b: Boolean) = _state.update { invalidate(it).copy(original = b, custom = if (b) null else it.custom) }

    fun onCustomPicked(uri: Uri) =
        viewModelScope.launch {
            runCatching { read(uri) }
                .onSuccess { p -> _state.update { invalidate(it).copy(custom = p, original = false) } }
                .onFailure { toast("Custom ZIP: ${it.message}") }
        }

    fun clearCustom() = _state.update { invalidate(it).copy(custom = null) }

    fun setAppForm(f: AppForm) = _state.update { invalidate(it).copy(appForm = f) }

    fun setPad(b: Boolean) = _state.update { invalidate(it).copy(padIfSame = b) }

    fun setOffered(v: String) = _state.update { invalidate(it).copy(offered = v.trim()) }

    private suspend fun read(uri: Uri): Picked =
        withContext(Dispatchers.IO) {
            val cr = getApplication<Application>().contentResolver
            val name =
                cr.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                    if (c.moveToFirst()) c.getString(0) else null
                } ?: uri.lastPathSegment ?: "file"
            val bytes = cr.openInputStream(uri)?.use { it.readBytes() } ?: error("cannot open the file")
            require(bytes.size <= 32 * 1024 * 1024) { "the file is too large" }
            Picked(name, bytes)
        }

    fun onAppPicked(uri: Uri) =
        viewModelScope.launch {
            runCatching { read(uri) }.onSuccess { p -> _state.update { invalidate(it).copy(app = p) } }.onFailure { toast("Application: ${it.message}") }
        }

    // --- S0: build + pre-flight ---------------------------------------------------------

    fun runPreflight() {
        val s = _state.value
        if (s.busy != null || s.flashing) return
        val base = s.base ?: return toast("Download or pick the official firmware first.")
        s.custom?.let { return preflightCustom(base, it) }
        val app = if (s.original) null else s.app ?: return toast("Choose the modified Application .bin.")
        _state.update { invalidate(it).copy(busy = "Pre-flight…") }
        viewModelScope.launch {
            try {
                val (zip, text, report) =
                    withContext(Dispatchers.Default) {
                        val r =
                            if (app == null) {
                                PackageBuilder.buildOriginal(base.bytes, s.offered)
                            } else {
                                PackageBuilder.build(base.bytes, app.bytes, s.appForm, s.offered, s.padIfSame)
                            }
                        val kind = if (app == null) "original" else "built"
                        val name = "Explorer-fw_${s.offered}-$kind-${sha256(r.zip).take(8)}.zip"
                        Triple(Picked(name, r.zip), (r.log.map { "· $it" } + "" + r.preflight.text()).joinToString("\n"), r.preflight)
                    }
                verified = report.verified.takeIf { report.ok }
                _state.update {
                    it.copy(preflightText = text, preflightOk = report.ok, builtZip = if (report.ok) zip else null, verifiedOffered = verified?.offeredVersion?.toString())
                }
            } catch (t: Throwable) {
                verified = null
                _state.update { it.copy(preflightText = "PRE-FLIGHT FAILED — nothing will be sent:\n  ✗ ${t.message}", preflightOk = false, builtZip = null) }
            } finally {
                _state.update { it.copy(busy = null) }
            }
        }
    }

    /** A finished ZIP is never rebuilt: it must pass the pre-flight against the official base byte for byte. */
    private fun preflightCustom(base: Picked, custom: Picked) {
        _state.update { invalidate(it).copy(busy = "Pre-flight…") }
        viewModelScope.launch {
            try {
                val report = withContext(Dispatchers.Default) { cz.core2flash.pkg.Preflight.run(custom.bytes, base.bytes) }
                verified = report.verified.takeIf { report.ok }
                val text = "· custom ZIP ${custom.name}, ${custom.bytes.size} B, SHA-256 ${custom.sha.take(16)}… (sent unchanged)\n\n" + report.text()
                _state.update { it.copy(preflightText = text, preflightOk = report.ok, builtZip = null, verifiedOffered = verified?.offeredVersion?.toString()) }
            } catch (t: Throwable) {
                verified = null
                _state.update { it.copy(preflightText = "PRE-FLIGHT FAILED — nothing will be sent:\n  ✗ ${t.message}", preflightOk = false, builtZip = null) }
            } finally {
                _state.update { it.copy(busy = null) }
            }
        }
    }

    fun saveZip(uri: Uri) {
        val z = _state.value.builtZip ?: return
        viewModelScope.launch {
            runCatching {
                withContext(Dispatchers.IO) {
                    getApplication<Application>().contentResolver.openOutputStream(uri)?.use { it.write(z.bytes) } ?: error("cannot write")
                }
            }.onSuccess { toast("Saved: ${z.name}") }.onFailure { toast("Saving failed: ${it.message}") }
        }
    }

    // --- S1–S7 ----------------------------------------------------------------------------

    fun startFlash() {
        val s = _state.value
        val pkg = verified ?: return toast("The pre-flight has to pass first.")
        val mac = s.selectedMac ?: return toast("Pick the watch.")
        if (s.flashing) return
        val app = getApplication<Application>()
        refreshEngine()
        LinkGuard.blockerMessage(_state.value.linkBlockers)?.let { return toast(it) }
        _state.update {
            it.copy(
                flashing = true, outcome = null, outcomeMessage = null, log = emptyList(), parts = emptyMap(),
                watchProgress = null, dfu = null, stages = Stage.entries.associateWith { StageView() },
            )
        }
        flashJob =
            viewModelScope.launch(Dispatchers.IO) {
                val transport = SuuntoPullTransport(app)
                _state.update { it.copy(commLogPath = transport.commLogFile.absolutePath) }
                FlashService.start(app, "Core 2: flashing — keep the app open")
                try {
                    FlashStateMachine(transport).run(mac, pkg, ::onFlashEvent)
                } finally {
                    FlashService.stop(app)
                    _state.update { it.copy(flashing = false) }
                }
            }
    }

    fun cancelFlash() {
        flashJob?.cancel()
    }

    private fun onFlashEvent(e: FlashEvent) {
        when (e) {
            is FlashEvent.StageChanged -> _state.update { it.copy(stages = it.stages + (e.stage to StageView(e.state, e.detail))) }
            is FlashEvent.Log -> appendLog(e.line)
            is FlashEvent.Transport ->
                when (val t = e.event) {
                    is TransportEvent.PartProgress -> _state.update { it.copy(parts = it.parts + (t.label to t.percent)) }
                    is TransportEvent.WatchProgress -> _state.update { it.copy(watchProgress = t.percent) }
                    is TransportEvent.Dfu -> _state.update { it.copy(dfu = "${t.stage} ${t.percent} %") }
                    else -> Unit
                }
            is FlashEvent.Finished -> {
                appendLog("${e.outcome.title}: ${e.message}")
                _state.update { it.copy(outcome = e.outcome, outcomeMessage = e.message, commLogPath = e.commLog?.absolutePath ?: it.commLogPath) }
            }
        }
    }

    private fun appendLog(line: String) {
        val ts = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.ROOT).format(java.util.Date())
        _state.update { it.copy(log = (it.log + "$ts  $line").takeLast(300)) }
    }
}
