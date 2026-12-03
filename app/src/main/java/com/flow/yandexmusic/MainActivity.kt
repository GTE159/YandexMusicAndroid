package com.flow.yandexmusic

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color as AndroidColor
import android.media.AudioManager
import android.media.session.MediaController as PlatformMediaController
import android.os.Build
import android.os.Bundle
import android.view.KeyEvent
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.flow.yandexmusic.audio.state.PlaybackController
import com.flow.yandexmusic.data.auth.AuthService
import com.flow.yandexmusic.data.local.FlowUserSettings
import com.flow.yandexmusic.data.local.SettingsDataStore
import com.flow.yandexmusic.data.offline.OfflineStorageStore
import com.flow.yandexmusic.sync.AndroidBluetoothHandoffManager
import com.flow.yandexmusic.sync.FlowSyncCoordinator
import com.flow.yandexmusic.ui.auth.AuthScreen
import com.flow.yandexmusic.ui.components.FlowImagePipeline
import com.flow.yandexmusic.ui.components.LocalFlowImageLoader
import com.flow.yandexmusic.ui.components.LocalFlowImagePipeline
import com.flow.yandexmusic.ui.components.LocalOfflineStorageStore
import com.flow.yandexmusic.ui.navigation.FlowMainShell
import com.flow.yandexmusic.ui.theme.FlowPalette
import com.flow.yandexmusic.ui.theme.FlowTheme
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import javax.inject.Inject

@AndroidEntryPoint
class MainActivity : ComponentActivity() {

    @Inject
    lateinit var settingsDataStore: SettingsDataStore

    @Inject
    lateinit var authService: AuthService

    @Inject
    lateinit var imagePipeline: FlowImagePipeline

    @Inject
    lateinit var offlineStorageStore: OfflineStorageStore

    @Inject
    lateinit var bluetoothHandoffManager: AndroidBluetoothHandoffManager

    @Inject
    lateinit var flowSyncCoordinator: FlowSyncCoordinator

    @Inject
    lateinit var playbackController: PlaybackController

    private val permissionsLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        flowSyncCoordinator.onBluetoothPermissionsUpdated()
    }

    private val enableBluetoothLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        bluetoothHandoffManager.onBluetoothEnablePromptResult(
            result.resultCode == RESULT_OK || bluetoothHandoffManager.isBluetoothEnabled()
        )
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        requestStartupPermissionsIfNeeded()

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                combine(
                    flowSyncCoordinator.activeOwnerId,
                    playbackController.sessionPlatformToken
                ) { _, token ->
                    flowSyncCoordinator.isRemoteControlled to token
                }.collect { (isRemote, token) ->
                    if (isRemote && token != null) {
                        setMediaController(PlatformMediaController(this@MainActivity, token))
                    } else {
                        setMediaController(null)
                        volumeControlStream = AudioManager.STREAM_MUSIC
                    }
                }
            }
        }

        setContent {
            LaunchedEffect(Unit) {
                bluetoothHandoffManager.enableBluetoothRequests.collect {
                    if (!bluetoothHandoffManager.isBluetoothEnabled()) {
                        runCatching {
                            enableBluetoothLauncher.launch(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE))
                        }.onFailure {
                            bluetoothHandoffManager.onBluetoothEnablePromptResult(false)
                        }
                    } else {
                        bluetoothHandoffManager.onBluetoothEnablePromptResult(true)
                    }
                }
            }
            val settings by settingsDataStore.settingsFlow.collectAsStateWithLifecycle(
                initialValue = FlowUserSettings()
            )
            val isAuthenticated by authService.isAuthenticated.collectAsStateWithLifecycle()
            val imageLoader by imagePipeline.imageLoader.collectAsStateWithLifecycle()
            val systemDark = isSystemInDarkTheme()
            val resolvedPalette = FlowPalette.resolve(settings.theme, systemDark)

            SideEffect {
                val barStyle = if (resolvedPalette.isLight) {
                    SystemBarStyle.light(AndroidColor.TRANSPARENT, AndroidColor.TRANSPARENT)
                } else {
                    SystemBarStyle.dark(AndroidColor.TRANSPARENT)
                }
                enableEdgeToEdge(statusBarStyle = barStyle, navigationBarStyle = barStyle)
            }

            CompositionLocalProvider(
                LocalFlowImageLoader provides imageLoader,
                LocalFlowImagePipeline provides imagePipeline,
                LocalOfflineStorageStore provides offlineStorageStore
            ) {
                FlowTheme(appTheme = settings.theme) {
                    if (!isAuthenticated) {
                        AuthScreen()
                    } else {
                        FlowMainShell()
                    }
                }
            }
        }
    }

    private fun requestStartupPermissionsIfNeeded() {
        val needed = ArrayList<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED
            ) {
                needed.add(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT)
                != PackageManager.PERMISSION_GRANTED
            ) {
                needed.add(Manifest.permission.BLUETOOTH_CONNECT)
            }
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_SCAN)
                != PackageManager.PERMISSION_GRANTED
            ) {
                needed.add(Manifest.permission.BLUETOOTH_SCAN)
            }
        }
        if (needed.isNotEmpty()) {
            permissionsLauncher.launch(needed.toTypedArray())
        }
    }

    override fun onResume() {
        super.onResume()
        flowSyncCoordinator.onAppForegrounded()
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if ((keyCode == KeyEvent.KEYCODE_VOLUME_UP || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) &&
            flowSyncCoordinator.isRemoteControlled &&
            flowSyncCoordinator.connectedPeer.value != null
        ) {
            if (playbackController.isRemoteVolumeFixed.value) {
                // Фиксированная громкость Bit-Perfect на Mac — не трогаем системную громкость Android
                return true
            }
            val controller = mediaController
            val isPlatformRemoteReady = controller?.playbackInfo?.playbackType ==
                PlatformMediaController.PlaybackInfo.PLAYBACK_TYPE_REMOTE
            if (isPlatformRemoteReady) {
                val dir = if (keyCode == KeyEvent.KEYCODE_VOLUME_UP) {
                    AudioManager.ADJUST_RAISE
                } else {
                    AudioManager.ADJUST_LOWER
                }
                controller!!.adjustVolume(dir, AudioManager.FLAG_SHOW_UI)
            } else {
                // Fallback: если системная MediaSession ещё просыпается после разблокировки —
                // меняем громкость Mac напрямую без двойного срабатывания
                val delta = if (keyCode == KeyEvent.KEYCODE_VOLUME_UP) 0.05f else -0.05f
                playbackController.adjustVolumeNormalized(delta)
            }
            return true
        }
        return super.onKeyDown(keyCode, event)
    }
}
