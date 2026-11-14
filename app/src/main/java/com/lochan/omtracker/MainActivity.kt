package com.lochan.omtracker

import android.Manifest
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Bundle
import android.view.KeyEvent
import android.view.Surface
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.lochan.omtracker.ui.CameraScreen
import com.lochan.omtracker.ui.LabScreen
import com.lochan.omtracker.ui.MainViewModel
import com.lochan.omtracker.ui.OMTheme

class MainActivity : ComponentActivity() {
    private val vm: MainViewModel by viewModels()
    private var hasCamera by mutableStateOf(false)
    private val consumedKeys = HashSet<Int>()

    // A 180° flip (landscape to reverse landscape) does not trigger onConfigurationChanged, so listen to the display too.
    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) {}
        override fun onDisplayRemoved(displayId: Int) {}
        override fun onDisplayChanged(displayId: Int) { vm.onDisplayRotation(currentRotation()) }
    }

    private val permissionLauncher = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        refreshPermissions()
        vm.onPermissionsChanged()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        hideSystemBars()
        refreshPermissions()
        if (!hasCamera || !vm.hasBtPermissions()) askPermissions()
        vm.onDisplayRotation(currentRotation())

        setContent {
            OMTheme {
                var lab by rememberSaveable { mutableStateOf(false) }
                if (lab) {
                    LabScreen(vm, onBack = { lab = false })
                } else {
                    CameraScreen(vm, hasCamera, onRequestPermissions = { askPermissions() }, onOpenLab = { lab = true })
                }
            }
        }
    }

    private fun askPermissions() {
        val perms = buildList {
            add(Manifest.permission.CAMERA)
            add(Manifest.permission.RECORD_AUDIO)
            if (Build.VERSION.SDK_INT >= 31) {
                add(Manifest.permission.BLUETOOTH_SCAN)
                add(Manifest.permission.BLUETOOTH_CONNECT)
            } else {
                add(Manifest.permission.ACCESS_FINE_LOCATION)
            }
        }
        permissionLauncher.launch(perms.toTypedArray())
    }

    private fun refreshPermissions() {
        hasCamera = ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
    }

    override fun onStart() {
        super.onStart()
        getSystemService(DisplayManager::class.java)?.registerDisplayListener(displayListener, null)
    }

    override fun onStop() {
        getSystemService(DisplayManager::class.java)?.unregisterDisplayListener(displayListener)
        super.onStop()
    }

    override fun onResume() {
        super.onResume()
        refreshPermissions()
        hideSystemBars()
        vm.onDisplayRotation(currentRotation())
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        vm.onDisplayRotation(currentRotation())
        hideSystemBars()
    }

    @Suppress("DEPRECATION")
    private fun currentRotation(): Int =
        if (Build.VERSION.SDK_INT >= 30) display?.rotation ?: Surface.ROTATION_0 else windowManager.defaultDisplay.rotation

    /** Gimbal shutter buttons often arrive as volume/camera key presses. */
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val code = event.keyCode
        if (event.action == KeyEvent.ACTION_DOWN) {
            if (event.repeatCount == 0 && vm.onKeyDown(code)) {
                consumedKeys += code
                return true
            }
            if (code in consumedKeys) return true
        } else if (event.action == KeyEvent.ACTION_UP && consumedKeys.remove(code)) {
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    private fun hideSystemBars() {
        WindowCompat.getInsetsController(window, window.decorView).apply {
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            hide(WindowInsetsCompat.Type.systemBars())
        }
    }
}
