/*
 * Copyright 2025-2026 AxionOS
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.android.axion.axionfx.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.AudioPlaybackConfiguration
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.util.Log
import com.android.axion.axionfx.AxionFxActivity
import com.android.axion.axionfx.R
import com.android.axion.axionfx.AxionFxController
import com.android.axion.axionfx.device.DeviceCategory
import com.android.axion.axionfx.device.DeviceProfile
import com.android.axion.axionfx.device.DeviceProfileManager
import com.android.axion.axionfx.domain.EffectDefaults
import com.android.axion.axionfx.domain.EffectKeys
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch

class AxionFxService : Service() {

    private lateinit var prefs: SharedPreferences

    private val routingThread = HandlerThread("AxionFxRouting").apply { start() }
    private val routingHandler = Handler(routingThread.looper)
    private val audioManager by lazy { getSystemService(AudioManager::class.java) }
    private var lastAppliedCategory: DeviceCategory? = null

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val heartbeatMonitor = EffectHeartbeatMonitor(
        readHeartbeat = { AxionFxController.getParameter(HEARTBEAT_PARAM) }
    )

    private var lastPlaybackActive = false

    private val evalRunnable = Runnable { evaluateRoutingChange() }

    private val deviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(added: Array<out AudioDeviceInfo>?) {
            scheduleRoutingEval()
        }

        override fun onAudioDevicesRemoved(removed: Array<out AudioDeviceInfo>?) {
            scheduleRoutingEval()
        }
    }

    private val audioPlaybackCallback = object : AudioManager.AudioPlaybackCallback() {
        override fun onPlaybackConfigChanged(configs: MutableList<AudioPlaybackConfiguration>?) {
            scheduleRoutingEval()
            val isActive = configs?.isNotEmpty() == true
            if (isActive != lastPlaybackActive) {
                lastPlaybackActive = isActive
                onPlaybackActivityChanged(isActive)
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        instance = this
        prefs = getPrefs(this)
        createNotificationChannel()
        startForeground(NOTIFICATION_ID, buildNotification(_masterEnabled.value, _chainHealthyFlow.value))
        _autoSwitchEnabled.value = prefs.getBoolean(KEY_AUTO_SWITCH, true)
        audioManager?.registerAudioDeviceCallback(deviceCallback, routingHandler)
        audioManager?.registerAudioPlaybackCallback(audioPlaybackCallback, Handler(Looper.getMainLooper()))
        lastPlaybackActive = audioManager?.activePlaybackConfigurations?.isNotEmpty() == true
        _mediaPlaying.value = lastPlaybackActive
        if (lastPlaybackActive) heartbeatMonitor.onPlaybackStarted()

        serviceScope.launch {
            combine(_masterEnabled, _chainHealthyFlow) { enabled, healthy -> enabled to healthy }
            .collect { (enabled, healthy) ->
                val suppressed = !enabled && !isNotificationActive()
                if (!suppressed) {
                    updateNotification()
                }
            }
        }

        serviceScope.launch {
            heartbeatMonitor.isHealthy.collect { healthy ->
                _chainHealthyFlow.value = healthy
            }
        }

        scheduleRoutingEval()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                AxionFxController.setMasterEnabled(false)
                AxionFxController.setServiceReady(false)
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
        }
        AxionFxController.attachSession(0)
        restoreSettings()
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        instance = null
        audioManager?.unregisterAudioDeviceCallback(deviceCallback)
        audioManager?.unregisterAudioPlaybackCallback(audioPlaybackCallback)
        routingHandler.removeCallbacks(evalRunnable)
        routingThread.quitSafely()
        heartbeatMonitor.stop()
        serviceScope.cancel()
        AxionFxController.releaseAll()
        super.onDestroy()
    }

    private fun onPlaybackActivityChanged(isActive: Boolean) {
        Log.d(TAG, "Playback activity changed: active=$isActive")
        _mediaPlaying.value = isActive
        if (isActive) {
            heartbeatMonitor.onPlaybackStarted()
        } else {
            heartbeatMonitor.onPlaybackStopped()
        }
    }

    fun setAutoSwitchEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_AUTO_SWITCH, enabled).apply()
        _autoSwitchEnabled.value = enabled
        if (enabled) scheduleRoutingEval()
    }

    private fun scheduleRoutingEval() {
        routingHandler.removeCallbacks(evalRunnable)
        routingHandler.postDelayed(evalRunnable, ROUTING_DEBOUNCE_MS)
    }

    private fun evaluateRoutingChange() {
        val routed = DeviceCategory.routedOutput(this)
        val categoryChanged = routed.category != lastAppliedCategory
        _currentDeviceCategory.value = routed.category
        _currentDeviceName.value = routed.deviceName
        if (!categoryChanged) return

        // Re-bind global session 0 to the newly active AudioFlinger output thread on route change.
        AxionFxController.reattachSession(0)

        if (!_autoSwitchEnabled.value) {
            lastAppliedCategory = routed.category
            restoreSettings()
            return
        }
        val profile = DeviceProfile.Fixed(routed.category)
        val token = DeviceProfileManager.getBinding(prefs, profile)
        if (token.isNullOrEmpty()) {
            lastAppliedCategory = routed.category
            _appliedPresetName.value = null
            restoreSettings()
            return
        }
        val applied = DeviceProfileManager.applyBinding(this, prefs, profile)
        if (applied) {
            lastAppliedCategory = routed.category
            _appliedPresetName.value = DeviceProfileManager.displayName(token)
            restoreSettings()
            Log.d(TAG, "Auto-switched profile for ${routed.category}")
        }
    }

    fun applyProfile(profile: DeviceProfile): Boolean {
        val token = DeviceProfileManager.getBinding(prefs, profile) ?: return false
        val ok = DeviceProfileManager.applyBinding(this, prefs, profile)
        if (ok) {
            AxionFxController.attachSession(0)
            restoreSettings()
            _appliedPresetName.value = DeviceProfileManager.displayName(token)
            if (profile is DeviceProfile.Fixed) lastAppliedCategory = profile.category
        }
        return ok
    }

    internal fun restoreSettings() {
        AxionFxController.attachSession(0)
        AxionFxController.setOutputGain(prefs.getInt(KEY_OUTPUT_GAIN, EffectDefaults.OUTPUT_GAIN))
        AxionFxController.setParameter(0x102, prefs.getInt(EffectKeys.OUTPUT_PAN, EffectDefaults.OUTPUT_PAN))

        for (i in 0..31) {
            AxionFxController.setArbitraryEqBandLevel(i, prefs.getInt("${KEY_ARBITRARY_EQ_BAND_PREFIX}$i", 0))
        }
        for (i in 0..9) {
            AxionFxController.setEqBandLevel(i, prefs.getInt("${KEY_EQ_BAND_PREFIX}$i", 0))
        }
        AxionFxController.setEqEnabled(prefs.getBoolean(KEY_EQ_ENABLED, EffectDefaults.EQ_ENABLED))

        AxionFxController.setBassMode(prefs.getInt(KEY_BASS_MODE, EffectDefaults.BASS_MODE))
        AxionFxController.setBassGain(prefs.getInt(KEY_BASS_GAIN, EffectDefaults.BASS_GAIN))
        AxionFxController.setBassEnabled(prefs.getBoolean(KEY_BASS_ENABLED, EffectDefaults.BASS_ENABLED))

        AxionFxController.setWidenerWidth(prefs.getInt(KEY_WIDENER_WIDTH, EffectDefaults.WIDENER_WIDTH))
        AxionFxController.setWidenerEnabled(prefs.getBoolean(KEY_WIDENER_ENABLED, EffectDefaults.WIDENER_ENABLED))

        AxionFxController.setParameter(0x501, prefs.getInt(EffectKeys.LIMITER_THRESHOLD, EffectDefaults.LIMITER_THRESHOLD))
        AxionFxController.setLimiterEnabled(prefs.getBoolean(KEY_LIMITER_ENABLED, EffectDefaults.LIMITER_ENABLED))

        AxionFxController.setReverbRoomSize(prefs.getInt(KEY_REVERB_ROOM, EffectDefaults.REVERB_ROOM))
        AxionFxController.setReverbWet(prefs.getInt(KEY_REVERB_WET, EffectDefaults.REVERB_WET))
        AxionFxController.setReverbEnabled(prefs.getBoolean(KEY_REVERB_ENABLED, EffectDefaults.REVERB_ENABLED))

        AxionFxController.setCompressorEnabled(prefs.getBoolean(KEY_COMPRESSOR_ENABLED, EffectDefaults.COMPRESSOR_ENABLED))

        AxionFxController.setTubeDrive(prefs.getInt(KEY_TUBE_DRIVE, EffectDefaults.TUBE_DRIVE))
        AxionFxController.setTubeMix(prefs.getInt(KEY_TUBE_MIX, EffectDefaults.TUBE_MIX))
        AxionFxController.setTubeEnabled(prefs.getBoolean(KEY_TUBE_ENABLED, EffectDefaults.TUBE_ENABLED))

        AxionFxController.setAgcEnabled(prefs.getBoolean(KEY_AGC_ENABLED, EffectDefaults.AGC_ENABLED))

        AxionFxController.setCrossfeedLevel(prefs.getInt(KEY_CROSSFEED_LEVEL, EffectDefaults.CROSSFEED_LEVEL))
        AxionFxController.setCrossfeedEnabled(prefs.getBoolean(KEY_CROSSFEED_ENABLED, EffectDefaults.CROSSFEED_ENABLED))

        AxionFxController.setParameter(0xB01, prefs.getInt(EffectKeys.SURROUND_DELAY, EffectDefaults.SURROUND_DELAY))
        AxionFxController.setParameter(0xB02, prefs.getInt(EffectKeys.SURROUND_WIDTH, EffectDefaults.SURROUND_WIDTH))
        AxionFxController.setSurroundEnabled(prefs.getBoolean(KEY_SURROUND_ENABLED, EffectDefaults.SURROUND_ENABLED))

        AxionFxController.setExciterDrive(prefs.getInt(EffectKeys.EXCITER_DRIVE, EffectDefaults.EXCITER_DRIVE))
        AxionFxController.setExciterBlend(prefs.getInt(EffectKeys.EXCITER_BLEND, EffectDefaults.EXCITER_BLEND))
        AxionFxController.setExciterFreq(prefs.getInt(EffectKeys.EXCITER_FREQ, EffectDefaults.EXCITER_FREQ))
        AxionFxController.setExciterEnabled(prefs.getBoolean(EffectKeys.EXCITER_ENABLED, EffectDefaults.EXCITER_ENABLED))

        for (i in 0..3) {
            AxionFxController.setMCompBandThreshold(i, prefs.getInt("${EffectKeys.MCOMP_THRESH_PREFIX}$i", EffectDefaults.MCOMP_THRESHOLD))
            AxionFxController.setMCompBandRatio(i, prefs.getInt("${EffectKeys.MCOMP_RATIO_PREFIX}$i", EffectDefaults.MCOMP_RATIO))
            AxionFxController.setMCompBandMakeup(i, prefs.getInt("${EffectKeys.MCOMP_MAKEUP_PREFIX}$i", EffectDefaults.MCOMP_MAKEUP))
        }
        AxionFxController.setMCompEnabled(prefs.getBoolean(EffectKeys.MCOMP_ENABLED, EffectDefaults.MCOMP_ENABLED))

        for (i in 0..127) {
            AxionFxController.setFirEqBandGain(i, prefs.getInt("${EffectKeys.FIR_EQ_BAND_PREFIX}$i", 0))
        }
        AxionFxController.setFirEqEnabled(prefs.getBoolean(EffectKeys.FIR_EQ_ENABLED, EffectDefaults.FIR_EQ_ENABLED))

        AxionFxController.setParameter(0xC01, prefs.getInt(EffectKeys.CONVOLVER_MIX, EffectDefaults.CONVOLVER_MIX))
        prefs.getString(EffectKeys.CONVOLVER_IR_PATH, null)?.let { path ->
            try {
                val wavBytes = java.io.File(path).readBytes()
                AxionFxController.loadConvolverIrData(wavBytes)
            } catch (_: Exception) {}
        }
        AxionFxController.setConvolverEnabled(prefs.getBoolean(EffectKeys.CONVOLVER_ENABLED, EffectDefaults.CONVOLVER_ENABLED))

        AxionFxController.setSpatialWidth(prefs.getInt(EffectKeys.SPATIAL_WIDTH, EffectDefaults.SPATIAL_WIDTH))
        AxionFxController.setSpatialBlend(prefs.getInt(EffectKeys.SPATIAL_BLEND, EffectDefaults.SPATIAL_BLEND))
        AxionFxController.setParameter(0x1004, prefs.getInt("spatial_hrtf_profile", 0))
        AxionFxController.setSpatialEnabled(prefs.getBoolean(EffectKeys.SPATIAL_ENABLED, EffectDefaults.SPATIAL_ENABLED))

        val masterEnabled = prefs.getBoolean(KEY_MASTER_ENABLED, true)
        _masterEnabled.value = masterEnabled
        AxionFxController.setServiceReady(masterEnabled)
        AxionFxController.setMasterEnabled(masterEnabled)
        _settingsRevision.value = _settingsRevision.value + 1
    }

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID, getString(R.string.notification_channel),
            NotificationManager.IMPORTANCE_LOW
        )
        channel.setShowBadge(false)
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
    }

    private fun buildNotification(masterEnabled: Boolean, chainHealthy: Boolean): Notification {
        val tapIntent = PendingIntent.getActivity(
            this, 0,
            Intent(this, AxionFxActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val title: String
        val text: String
        when {
            !masterEnabled && !chainHealthy -> {
                title = getString(R.string.notification_title_idle)
                text = getString(R.string.notification_text_not_processing)  
            }
            !masterEnabled -> {
                title = getString(R.string.notification_title_idle)
                text = getString(R.string.notification_text_not_processing)
            }
            !chainHealthy -> {
                title = getString(R.string.notification_title)
                text = getString(R.string.notification_text_idle)
            }
            else -> {
                title = getString(R.string.notification_title)
                text = getString(R.string.notification_text)
            }
        }
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle(title)
            .setContentText(text)
            .setContentIntent(tapIntent)
            .setOngoing(masterEnabled)
            .build()
    }

    private fun updateNotification() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.notify(NOTIFICATION_ID, buildNotification(_masterEnabled.value, _chainHealthyFlow.value))
    }

    private fun isNotificationActive(): Boolean {
        val nm = getSystemService(NotificationManager::class.java)
        return nm.activeNotifications.any { it.id == NOTIFICATION_ID }
    }

    companion object {
        private const val NOTIFICATION_ID = 1
        private const val CHANNEL_ID = "axionfx_processing"
        const val PREFS_NAME = "axionfx_settings"

        const val KEY_MASTER_ENABLED = "master_enabled"
        const val KEY_EQ_ENABLED = "eq_enabled"
        const val KEY_EQ_BAND_PREFIX = "eq_band_"
        const val KEY_ARBITRARY_EQ_BAND_PREFIX = "arbitrary_eq_band_"
        const val KEY_BASS_ENABLED = "bass_enabled"
        const val KEY_BASS_MODE = "bass_mode"
        const val KEY_BASS_GAIN = "bass_gain"
        const val KEY_WIDENER_ENABLED = "widener_enabled"
        const val KEY_WIDENER_WIDTH = "widener_width"
        const val KEY_LIMITER_ENABLED = "limiter_enabled"
        const val KEY_REVERB_ENABLED = "reverb_enabled"
        const val KEY_REVERB_ROOM = "reverb_room"
        const val KEY_REVERB_WET = "reverb_wet"
        const val KEY_COMPRESSOR_ENABLED = "compressor_enabled"
        const val KEY_TUBE_ENABLED = "tube_enabled"
        const val KEY_TUBE_DRIVE = "tube_drive"
        const val KEY_TUBE_MIX = "tube_mix"
        const val KEY_AGC_ENABLED = "agc_enabled"
        const val KEY_CROSSFEED_ENABLED = "crossfeed_enabled"
        const val KEY_CROSSFEED_LEVEL = "crossfeed_level"
        const val KEY_SURROUND_ENABLED = "surround_enabled"
        const val KEY_OUTPUT_GAIN = "output_gain"
        const val KEY_MEDIA_ONLY = "media_only_mode"
        const val KEY_AUTO_SWITCH = "device_profile_auto_switch"
        private const val TAG = "AxionFxService"
        private const val ROUTING_DEBOUNCE_MS = 250L
        private const val HEARTBEAT_PARAM = 0x103

        private const val ACTION_STOP = "com.android.axion.axionfx.STOP"
        internal var instance: AxionFxService? = null
        private val _mediaPlaying = MutableStateFlow(false)
        val mediaPlayingFlow: StateFlow<Boolean> = _mediaPlaying.asStateFlow()

        private val _currentDeviceCategory = MutableStateFlow(DeviceCategory.SPEAKER)
        val currentDeviceCategoryFlow: StateFlow<DeviceCategory> = _currentDeviceCategory.asStateFlow()

        private val _currentDeviceName = MutableStateFlow<String?>(null)
        val currentDeviceNameFlow: StateFlow<String?> = _currentDeviceName.asStateFlow()

        private val _appliedPresetName = MutableStateFlow<String?>(null)
        val appliedPresetNameFlow: StateFlow<String?> = _appliedPresetName.asStateFlow()

        private val _autoSwitchEnabled = MutableStateFlow(true)
        val autoSwitchEnabledFlow: StateFlow<Boolean> = _autoSwitchEnabled.asStateFlow()

        private val _masterEnabled = MutableStateFlow(true)
        val masterEnabledFlow: StateFlow<Boolean> = _masterEnabled.asStateFlow()

        private val _chainHealthyFlow = MutableStateFlow(true)
        val chainHealthyFlow: StateFlow<Boolean> = _chainHealthyFlow.asStateFlow()

        private val _settingsRevision = MutableStateFlow(0)
        val settingsRevisionFlow: StateFlow<Int> = _settingsRevision.asStateFlow()

        fun updateMasterEnabledFlow(enabled: Boolean) {
            _masterEnabled.value = enabled
            AxionFxController.setServiceReady(enabled);
        }

        fun primeFromContext(context: Context) {
            val routed = DeviceCategory.routedOutput(context)
            _currentDeviceCategory.value = routed.category
            _currentDeviceName.value = routed.deviceName
            val prefs = getPrefs(context)
            _autoSwitchEnabled.value = prefs.getBoolean(KEY_AUTO_SWITCH, true)
            _masterEnabled.value = prefs.getBoolean(KEY_MASTER_ENABLED, true)
        }

        fun start(context: Context) {
            context.startForegroundService(Intent(context, AxionFxService::class.java))
        }

        fun stop(context: Context) {
            val intent = Intent(context, AxionFxService::class.java)
            intent.action = ACTION_STOP
            context.startService(intent)
        }

        fun getPrefs(context: Context): SharedPreferences =
            context.createDeviceProtectedStorageContext()
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    }
}
