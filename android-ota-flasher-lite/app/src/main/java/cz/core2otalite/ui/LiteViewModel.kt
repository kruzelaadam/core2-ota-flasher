package cz.core2otalite.ui

import android.app.Application
import android.bluetooth.BluetoothAdapter
import android.content.Intent
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import cz.core2otalite.catalog.DriveMods
import cz.core2otalite.catalog.FirmwareCatalog
import cz.core2otalite.catalog.ModRelease
import cz.core2otalite.catalog.OfficialFirmware
import cz.core2otalite.flash.FlashEvent
import cz.core2otalite.flash.FlashService
import cz.core2otalite.flash.FlashStateMachine
import cz.core2otalite.flash.Outcome
import cz.core2otalite.flash.Stage
import cz.core2otalite.flash.StageState
import cz.core2otalite.pkg.Component
import cz.core2otalite.pkg.Epson
import cz.core2otalite.pkg.FwVersion
import cz.core2otalite.pkg.OtaZip
import cz.core2otalite.pkg.PackageBuilder
import cz.core2otalite.pkg.PackageBuilder.AppForm
import cz.core2otalite.pkg.VerifiedPackage
import cz.core2otalite.transport.SuuntoPullTransport
import cz.core2otalite.transport.TransportEvent
import cz.core2otalite.transport.ble.BondedCore2Devices
import cz.core2otalite.transport.ble.Core2Device
import cz.core2otalite.transport.ble.LinkGuard
import cz.core2otalite.transport.mds.MdsEngine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit

enum class Choice { MOD, ORIGINAL }

/** A package that passed every offline check and can be flashed as is. */
data class Ready(val title: String, val builtOn: FwVersion, val offered: FwVersion)

data class UiState(
    val btPermission: Boolean = false,
    val devices: List<Core2Device> = emptyList(),
    val selectedMac: String? = null,
    val suuntoInstalled: Boolean = true,
    val blockers: List<LinkGuard.ClientState> = emptyList(),
    val choice: Choice = Choice.MOD,
    val mods: List<ModRelease> = emptyList(),
    val modsLoading: Boolean = true,
    val modsError: String? = null,
    val selectedModId: String? = null,
    val officials: List<OfficialFirmware> = emptyList(),
    val preparing: String? = null,
    val ready: Ready? = null,
    val problem: String? = null,
    val flashing: Boolean = false,
    val stages: Map<Stage, StageState> = emptyMap(),
    val percent: Int? = null,
    val outcome: Outcome? = null,
    val outcomeMessage: String? = null,
    val toast: String? = null,
) {
    val latest: OfficialFirmware? get() = officials.firstOrNull()
    val selectedMod: ModRelease? get() = mods.firstOrNull { it.folderId == selectedModId }
    val watch: Core2Device? get() = devices.firstOrNull { it.address == selectedMac }
    val canFlash: Boolean get() = ready != null && watch != null && blockers.isEmpty() && suuntoInstalled && !flashing && preparing == null
}

class LiteViewModel(app: Application) : AndroidViewModel(app) {
    private val _state = MutableStateFlow(UiState())
    val state: StateFlow<UiState> = _state

    private var verified: VerifiedPackage? = null
    private var prepareJob: Job? = null
    private var flashJob: Job? = null
    private var appliedParts: Map<String, Int> = emptyMap()

    private val http = OkHttpClient.Builder().connectTimeout(30, TimeUnit.SECONDS).readTimeout(60, TimeUnit.SECONDS).build()
    private val catalog = FirmwareCatalog(app, http)
    private val drive = DriveMods(app, http)

    init {
        refreshApps()
        val cachedMods = drive.cached()
        _state.update { it.copy(officials = catalog.cached(), mods = cachedMods, selectedModId = cachedMods.firstOrNull()?.folderId) }
        loadLists()
    }

    fun consumeToast() = _state.update { it.copy(toast = null) }

    fun refreshApps() {
        val ctx = getApplication<Application>()
        _state.update {
            it.copy(
                suuntoInstalled = MdsEngine.suuntoAppVersion(ctx) != null,
                blockers = LinkGuard.clientStates(ctx).filter { g -> g.blocks },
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

    /** Suunto's official list and the Drive folder, both refreshed on every start (cached lists stay on failure). */
    fun loadLists() {
        _state.update { it.copy(modsLoading = true, modsError = null) }
        viewModelScope.launch {
            val officials = withContext(Dispatchers.IO) { runCatching { catalog.refresh() } }
            officials.onSuccess { l -> _state.update { it.copy(officials = l) } }
            val mods = withContext(Dispatchers.IO) { runCatching { drive.refresh() } }
            mods
                .onSuccess { l ->
                    _state.update { s -> s.copy(mods = l, modsLoading = false, selectedModId = s.selectedModId?.takeIf { id -> l.any { it.folderId == id } } ?: l.firstOrNull()?.folderId) }
                }
                .onFailure { e ->
                    _state.update {
                        it.copy(modsLoading = false, modsError = if (it.mods.isEmpty()) "Could not load the firmware list (${e.message})." else "Offline: showing the last loaded list.")
                    }
                }
            prepare()
        }
    }

    fun setChoice(c: Choice) {
        if (_state.value.flashing || _state.value.choice == c) return
        _state.update { it.copy(choice = c) }
        prepare()
    }

    fun selectMod(id: String) {
        if (_state.value.flashing || _state.value.selectedModId == id) return
        _state.update { it.copy(selectedModId = id) }
        prepare()
    }

    /**
     * Downloads what the selection needs and builds the package. Fails closed: the modified
     * Application must be built on an official Suunto firmware (header word @0x34) and is only ever
     * packed with exactly that official firmware; the builder and the pre-flight check it again.
     */
    fun prepare() {
        prepareJob?.cancel()
        verified = null
        val s = _state.value
        _state.update { it.copy(ready = null, problem = null, preparing = "Preparing firmware…", outcome = null, outcomeMessage = null) }
        prepareJob =
            viewModelScope.launch {
                val result =
                    withContext(Dispatchers.IO) {
                        runCatching {
                            when (s.choice) {
                                Choice.ORIGINAL -> prepareOriginal(s)
                                Choice.MOD -> prepareMod(s)
                            }
                        }
                    }
                result
                    .onSuccess { (pkg, ready) ->
                        verified = pkg
                        _state.update { it.copy(preparing = null, ready = ready) }
                    }
                    .onFailure { e ->
                        if (e is kotlinx.coroutines.CancellationException) return@launch
                        _state.update { it.copy(preparing = null, problem = e.message ?: e.toString()) }
                    }
            }
    }

    private fun officialBytes(fw: OfficialFirmware): ByteArray {
        _state.update { it.copy(preparing = "Downloading Suunto ${fw.version}…") }
        return if (catalog.isDownloaded(fw)) runCatching { catalog.load(fw) }.getOrElse { catalog.download(fw) } else catalog.download(fw)
    }

    private fun prepareOriginal(s: UiState): Pair<VerifiedPackage, Ready> {
        val fw = s.latest ?: error("The official Suunto firmware list is not available. Check the internet connection.")
        val base = officialBytes(fw)
        val offered = fw.version.nextPatch()
        val r = PackageBuilder.buildOriginal(base, offered.toString())
        val pkg = r.preflight.verified?.takeIf { r.preflight.ok } ?: error("The firmware failed its check.")
        return pkg to Ready("Original Suunto ${fw.version}", fw.version, offered)
    }

    private fun prepareMod(s: UiState): Pair<VerifiedPackage, Ready> {
        val mod = s.selectedMod ?: error(if (s.modsLoading) "Loading the firmware list…" else "No modified firmware available.")
        _state.update { it.copy(preparing = "Downloading ${mod.title}…") }
        val app = drive.application(mod)
        val builtOn = DriveMods.builtFor(app)
        // A version in the file name (Application_v1.14.2-…) must agree with the header.
        Regex("""v(\d+\.\d+\.\d+)""").find(mod.binName)?.groupValues?.get(1)?.let(FwVersion::parse)?.let { named ->
            if (named != builtOn) error("${mod.binName} says $named in its name but is built on Suunto $builtOn. It cannot be installed.")
        }
        val fw =
            s.officials.firstOrNull { it.version == builtOn }
                ?: error("${mod.title} is built on Suunto $builtOn, which is not an official Core 2 firmware. It cannot be installed.")
        val base = officialBytes(fw)
        val baseApp = OtaZip.open(base, "BASE").part(Component.APPLICATION).bytes
        val baseWord = Epson.header(baseApp)?.versionWord
        val modWord = Epson.header(app)?.versionWord
        if (baseWord == null || baseWord != modWord) {
            error("${mod.title} is built on Suunto $builtOn, but the official package is ${baseWord?.let { FwVersion.fromWord(it) }}. Versions must match exactly.")
        }
        _state.update { it.copy(preparing = "Checking ${mod.title}…") }
        val offered = fw.version.nextPatch()
        val r =
            if (app.size == baseApp.size) {
                // Same length as the official image: the watch would not read it, so re-seal with 4 B padding.
                PackageBuilder.build(base, app.copyOfRange(0, app.size - 4), AppForm.BODY, offered.toString(), padBodyIfSameLength = true)
            } else {
                PackageBuilder.build(base, app, AppForm.SEALED, offered.toString())
            }
        val pkg = r.preflight.verified?.takeIf { r.preflight.ok } ?: error("${mod.title} failed its check.")
        if (pkg.baseApplicationVersion != builtOn) error("${mod.title} does not match Suunto $builtOn.")
        return pkg to Ready(mod.title, builtOn, offered)
    }

    // --- flashing --------------------------------------------------------------------------

    fun startFlash() {
        val s = _state.value
        val pkg = verified ?: return
        val mac = s.selectedMac ?: return
        if (s.flashing) return
        refreshApps()
        if (_state.value.blockers.isNotEmpty()) return
        val app = getApplication<Application>()
        appliedParts = emptyMap()
        _state.update { it.copy(flashing = true, outcome = null, outcomeMessage = null, stages = emptyMap(), percent = null) }
        flashJob =
            viewModelScope.launch(Dispatchers.IO) {
                val transport = SuuntoPullTransport(app)
                FlashService.start(app, "Updating your Suunto Core 2 — keep the app open")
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

    fun dismissResult() = _state.update { it.copy(outcome = null, outcomeMessage = null, stages = emptyMap(), percent = null) }

    private fun onFlashEvent(e: FlashEvent) {
        when (e) {
            is FlashEvent.StageChanged -> _state.update { it.copy(stages = it.stages + (e.stage to e.state)) }
            is FlashEvent.Log -> Unit
            is FlashEvent.Transport ->
                when (val t = e.event) {
                    is TransportEvent.WatchProgress -> _state.update { it.copy(percent = maxOf(it.percent ?: 0, t.percent)) }
                    is TransportEvent.PartProgress -> {
                        appliedParts = appliedParts + (t.label to t.percent)
                        val app = appliedParts.entries.firstOrNull { it.key.startsWith(Component.APPLICATION.label) }?.value
                        _state.update { it.copy(percent = maxOf(it.percent ?: 0, app ?: appliedParts.values.max())) }
                    }
                    else -> Unit
                }
            is FlashEvent.Finished -> _state.update { it.copy(outcome = e.outcome, outcomeMessage = e.message) }
        }
    }
}
