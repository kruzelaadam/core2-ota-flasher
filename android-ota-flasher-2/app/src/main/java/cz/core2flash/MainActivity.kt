package cz.core2flash

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.graphics.Color
import androidx.core.content.ContextCompat
import cz.core2flash.transport.mds.MdsEngine
import cz.core2flash.ui.FlashScreen
import cz.core2flash.ui.FlashViewModel
import cz.core2flash.ui.ScreenActions
import java.io.File

class MainActivity : ComponentActivity() {
    private val vm: FlashViewModel by viewModels()

    private val permissions =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { vm.onPermissions(hasBt()); ensureBt() }
    private val enableBt = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { vm.refreshDevices() }
    private val pickApp = registerForActivityResult(ActivityResultContracts.OpenDocument()) { it?.let(vm::onAppPicked) }
    private val pickCustom = registerForActivityResult(ActivityResultContracts.OpenDocument()) { it?.let(vm::onCustomPicked) }
    private val saveZip = registerForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { it?.let(vm::saveZip) }

    override fun onCreate(savedInstanceState: Bundle?) {
        MdsEngine.ensureLoaded(applicationContext)
        super.onCreate(savedInstanceState)
        // Light icons on the dark header band, dark icons on the light navigation bar, in light and dark system mode.
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.light(android.graphics.Color.TRANSPARENT, android.graphics.Color.TRANSPARENT),
        )
        requestPermissions()
        val actions =
            ScreenActions(
                selectDevice = vm::selectDevice,
                refreshDevices = vm::refreshDevices,
                selectFirmware = vm::selectFirmware,
                downloadFirmware = vm::downloadSelected,
                refreshCatalog = vm::refreshCatalog,
                pickApp = { pickApp.launch(arrayOf("application/octet-stream", "*/*")) },
                pickCustom = { pickCustom.launch(arrayOf("application/zip", "*/*")) },
                clearCustom = vm::clearCustom,
                setOriginal = vm::setOriginal,
                setAppForm = vm::setAppForm,
                setPad = vm::setPad,
                setOffered = vm::setOffered,
                preflight = vm::runPreflight,
                saveZip = { vm.state.value.builtZip?.let { saveZip.launch(it.name) } },
                flash = vm::startFlash,
                cancel = vm::cancelFlash,
                copyLog = ::copyCommLog,
                openSuuntoApp = ::openSuuntoAppInfo,
                openAppInfo = ::openAppInfo,
            )
        setContent {
            MaterialTheme(
                colorScheme =
                    lightColorScheme(
                        primary = Color(0xFF1A4A5C),
                        onPrimary = Color.White,
                        background = Color(0xFFF3EEE4),
                        onBackground = Color(0xFF0B1C24),
                        surface = Color(0xFFFFFBF5),
                        onSurface = Color(0xFF0B1C24),
                    ),
            ) {
                val state by vm.state.collectAsState()
                LaunchedEffect(state.toast) {
                    state.toast?.let {
                        Toast.makeText(this@MainActivity, it, Toast.LENGTH_LONG).show()
                        vm.consumeToast()
                    }
                }
                FlashScreen(state, actions)
            }
        }
    }

    override fun onResume() {
        super.onResume()
        vm.refreshEngine()
        if (hasBt()) {
            vm.onPermissions(true)
        }
    }

    private fun hasBt(): Boolean =
        listOf(Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_SCAN).all {
            ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED
        }

    private fun requestPermissions() {
        val missing =
            buildList {
                if (!hasBt()) {
                    add(Manifest.permission.BLUETOOTH_CONNECT)
                    add(Manifest.permission.BLUETOOTH_SCAN)
                }
                if (Build.VERSION.SDK_INT >= 33 &&
                    ContextCompat.checkSelfPermission(this@MainActivity, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
                ) {
                    add(Manifest.permission.POST_NOTIFICATIONS)
                }
            }
        if (missing.isEmpty()) {
            vm.onPermissions(true)
            ensureBt()
        } else {
            permissions.launch(missing.toTypedArray())
        }
    }

    private fun ensureBt() {
        if (!hasBt()) return
        val intent = vm.bluetoothEnableIntent()
        if (intent != null) enableBt.launch(intent) else vm.refreshDevices()
    }

    private fun copyCommLog() {
        val path = vm.state.value.commLogPath ?: return
        val f = File(path)
        if (!f.isFile) {
            Toast.makeText(this, "No log yet: $path", Toast.LENGTH_LONG).show()
            return
        }
        var text = f.readText()
        if (text.length > 200_000) text = text.take(20_000) + "\n…\n" + text.takeLast(180_000)
        val cm = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
        runCatching { cm.setPrimaryClip(ClipData.newPlainText("Core2 comm log", text)) }
            .onSuccess { Toast.makeText(this, "Comm log copied (${text.length} characters). File: ${f.name}", Toast.LENGTH_LONG).show() }
            .onFailure { Toast.makeText(this, "The log is too large for the clipboard: $path", Toast.LENGTH_LONG).show() }
    }

    private fun openSuuntoAppInfo() = openAppInfo(MdsEngine.SUUNTO_PACKAGE)

    private fun openAppInfo(packageName: String) {
        runCatching {
            startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).setData(Uri.fromParts("package", packageName, null)))
        }.onFailure { Toast.makeText(this, "Cannot open the settings of $packageName: ${it.message}", Toast.LENGTH_LONG).show() }
    }
}
