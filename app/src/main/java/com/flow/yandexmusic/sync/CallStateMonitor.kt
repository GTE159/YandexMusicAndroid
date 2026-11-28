package com.flow.yandexmusic.sync

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioManager
import android.os.Build
import android.telephony.TelephonyCallback
import android.telephony.TelephonyManager
import androidx.annotation.RequiresApi
import androidx.core.content.ContextCompat
import dagger.hilt.android.qualifiers.ApplicationContext
import java.util.concurrent.Executors
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Monitors incoming/active phone calls safely:
 * - Uses zero-permission `AudioManager.OnModeChangedListener` on API 31+ (`MODE_RINGTONE` / `MODE_IN_CALL`)
 * - Enhances with `TelephonyCallback.CallStateListener` on API 31+ only when `READ_PHONE_STATE` is granted
 *   (never requests invasive permissions unless the user explicitly enables "Pause Mac on call").
 */
@Singleton
class CallStateMonitor @Inject constructor(
    @ApplicationContext private val context: Context
) {
    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
    private val telephonyManager = context.getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager
    private val executor = Executors.newSingleThreadExecutor()

    private var isMonitoring: Boolean = false
    private var inCallActive: Boolean = false
    private var onCallStarted: (() -> Unit)? = null
    private var onCallEnded: (() -> Unit)? = null

    private var audioModeListener: Any? = null
    private var telephonyCallback: Any? = null

    fun hasReadPhoneStatePermission(): Boolean =
        ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.READ_PHONE_STATE
        ) == PackageManager.PERMISSION_GRANTED

    @Synchronized
    fun startMonitoring(
        onCallStarted: () -> Unit,
        onCallEnded: () -> Unit
    ) {
        this.onCallStarted = onCallStarted
        this.onCallEnded = onCallEnded
        if (isMonitoring) return
        isMonitoring = true

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            registerAudioModeListenerApi31()
            if (hasReadPhoneStatePermission()) {
                registerTelephonyCallbackApi31()
            }
        }
    }

    @Synchronized
    fun stopMonitoring() {
        if (!isMonitoring) return
        isMonitoring = false
        inCallActive = false
        onCallStarted = null
        onCallEnded = null

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            unregisterAudioModeListenerApi31()
            unregisterTelephonyCallbackApi31()
        }
    }

    @RequiresApi(Build.VERSION_CODES.S)
    private fun registerAudioModeListenerApi31() {
        val am = audioManager ?: return
        val listener = AudioManager.OnModeChangedListener { mode ->
            val active = mode == AudioManager.MODE_RINGTONE || mode == AudioManager.MODE_IN_CALL
            handleCallStateTransition(active)
        }
        runCatching {
            am.addOnModeChangedListener(executor, listener)
            audioModeListener = listener
        }
    }

    @RequiresApi(Build.VERSION_CODES.S)
    private fun unregisterAudioModeListenerApi31() {
        val am = audioManager ?: return
        val listener = audioModeListener as? AudioManager.OnModeChangedListener ?: return
        runCatching { am.removeOnModeChangedListener(listener) }
        audioModeListener = null
    }

    @SuppressLint("MissingPermission")
    @RequiresApi(Build.VERSION_CODES.S)
    private fun registerTelephonyCallbackApi31() {
        val tm = telephonyManager ?: return
        val callback = object : TelephonyCallback(), TelephonyCallback.CallStateListener {
            override fun onCallStateChanged(state: Int) {
                val active = state == TelephonyManager.CALL_STATE_RINGING ||
                    state == TelephonyManager.CALL_STATE_OFFHOOK
                handleCallStateTransition(active)
            }
        }
        runCatching {
            tm.registerTelephonyCallback(executor, callback)
            telephonyCallback = callback
        }
    }

    @RequiresApi(Build.VERSION_CODES.S)
    private fun unregisterTelephonyCallbackApi31() {
        val tm = telephonyManager ?: return
        val cb = telephonyCallback as? TelephonyCallback ?: return
        runCatching { tm.unregisterTelephonyCallback(cb) }
        telephonyCallback = null
    }

    @Synchronized
    private fun handleCallStateTransition(isActive: Boolean) {
        if (!isMonitoring) return
        if (isActive && !inCallActive) {
            inCallActive = true
            onCallStarted?.invoke()
        } else if (!isActive && inCallActive) {
            inCallActive = false
            onCallEnded?.invoke()
        }
    }
}
