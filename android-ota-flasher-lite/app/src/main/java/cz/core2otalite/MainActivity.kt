package cz.core2otalite

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.WindowManager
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
import cz.core2otalite.transport.mds.MdsEngine
import cz.core2otalite.ui.LiteScreen
import cz.core2otalite.ui.LiteViewModel
import cz.core2otalite.ui.ScreenActions

class MainActivity : ComponentActivity() {
    private val vm: LiteViewModel by viewModels()

    private val permissions =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { vm.onPermissions(hasBt()); ensureBt() }
    private val enableBt = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { vm.refreshDevices() }

    override fun onCreate(savedInstanceState: Bundle?) {
        MdsEngine.ensureLoaded(applicationContext)
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.light(android.graphics.Color.TRANSPARENT, android.graphics.Color.TRANSPARENT),
        )
        requestPermissions()
        val actions =
            ScreenActions(
                selectDevice = vm::selectDevice,
                refreshDevices = vm::refreshDevices,
                setChoice = vm::setChoice,
                selectMod = vm::selectMod,
                retry = { if (vm.state.value.mods.isEmpty()) vm.loadLists() else vm.prepare() },
                flash = vm::startFlash,
                cancel = vm::cancelFlash,
                dismissResult = vm::dismissResult,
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
                // The screen stays on while the watch is being updated.
                LaunchedEffect(state.flashing) {
                    if (state.flashing) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                }
                LiteScreen(state, actions)
            }
        }
    }

    override fun onResume() {
        super.onResume()
        vm.refreshApps()
        if (hasBt()) vm.onPermissions(true)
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

    private fun openAppInfo(packageName: String) {
        runCatching {
            startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).setData(Uri.fromParts("package", packageName, null)))
        }.onFailure { Toast.makeText(this, "Cannot open the settings: ${it.message}", Toast.LENGTH_LONG).show() }
    }
}
