package com.micplugin.service

import android.app.*
import android.content.Context
import android.content.Intent
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import com.micplugin.MainActivity
import com.micplugin.R
import com.micplugin.audio.AudioEngine
import android.media.AudioDeviceInfo
import android.media.AudioManager
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.combine
import javax.inject.Inject

@AndroidEntryPoint
class AudioProcessingService : Service() {

    companion object {
        const val CHANNEL_ID   = "micplugin_audio"
        const val NOTIF_ID     = 1001
        const val ACTION_STOP  = "com.micplugin.STOP"

        fun start(context: Context) {
            val intent = Intent(context, AudioProcessingService::class.java)
            context.startForegroundService(intent)
        }
        fun stop(context: Context) {
            context.stopService(Intent(context, AudioProcessingService::class.java))
        }
    }

    @Inject lateinit var audioEngine: AudioEngine
    @Inject lateinit var audioInputRouter: AudioInputRouter
    @Inject lateinit var virtualMicService: VirtualMicService

    private var wakeLock: PowerManager.WakeLock? = null
    private val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())

    private fun startStatusUpdates() {
        scope.launch {
            var failCount = 0
            while (isActive) {
                try {
                    val status = audioEngine.status.value
                    val pluginCount = audioEngine.pluginChain.slots.value.size
                    updateNotification(
                        "Active · $pluginCount plugins",
                        pluginCount,
                        status.latencyMs,
                    )
                    failCount = 0
                } catch (e: Exception) {
                    failCount++
                    android.util.Log.e("MicUp.Service", "Status update failed #$failCount: $e")
                    // Re-pin notification so OEM can't kill it
                    try {
                        startForeground(NOTIF_ID, buildNotification("Active", 0, 0f))
                    } catch (_: Exception) {}
                }
                delay(5000)
            }
        }
    }

    private fun updateNotification(text: String, plugins: Int, latencyMs: Float) {
        val nm = getSystemService(NotificationManager::class.java)
        nm.notify(NOTIF_ID, buildNotification(text, plugins, latencyMs))
    }

    private fun buildNotification(text: String, plugins: Int, latencyMs: Float): Notification {
        val mainIntent  = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE)
        val stopIntent  = PendingIntent.getService(
            this, 1, Intent(this, AudioProcessingService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_IMMUTABLE)

        val latencyStr = if (latencyMs > 0f) " · ${latencyMs.toInt()}ms" else ""
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("MicUp Active")
            .setContentText("$text$latencyStr")
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentIntent(mainIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .addAction(android.R.drawable.ic_media_pause, "Stop", stopIntent)
            .build()
    }

    private fun createNotificationChannel() {
        val ch = NotificationChannel(
            CHANNEL_ID, "MicUp Audio",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Real-time audio processing service"
            setShowBadge(false)
        }
        getSystemService(NotificationManager::class.java).createNotificationChannel(ch)
    }

    private fun acquireWakeLock() {
        val pm = getSystemService(PowerManager::class.java)
        wakeLock = pm.newWakeLock(
            PowerManager.PARTIAL_WAKE_LOCK, "MicPlugin::AudioWakeLock"
        ).apply { acquire() } // No timeout — released explicitly in onDestroy
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        try {
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
                startForeground(NOTIF_ID, buildNotification("Starting…", 0, 0f),
                    android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
            } else {
                startForeground(NOTIF_ID, buildNotification("Starting…", 0, 0f))
            }
        } catch (e: Exception) {
            // Android 14+ throws SecurityException / ForegroundServiceStartNotAllowedException
            // when a microphone foreground service is started while the app is not in an
            // eligible (foreground) state. Fail gracefully instead of crashing the whole app;
            // MainActivity will (re)start the service from onResume() while in the foreground.
            android.util.Log.e("MicUp.Service", "startForeground(microphone) not allowed: $e")
            stopSelf()
            return
        }
        acquireWakeLock()
    }

    private var updatesStarted = false
    private var rootBridgeUpdatesStarted = false

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        audioEngine.setMonitorCallback { buf: FloatArray, size: Int ->
            SoftwareLoopback.writeProcessed(buf, size)
            if (virtualMicService.activeTier.value == VirtualMicTier.ROOT_MAGISK) {
                virtualMicService.writeRootPcm(buf, size)
            }
        }
        if (!rootBridgeUpdatesStarted) {
            rootBridgeUpdatesStarted = true
            scope.launch {
                combine(virtualMicService.activeTier, audioEngine.status) { tier, status ->
                    if (tier == VirtualMicTier.ROOT_MAGISK && status.isRunning) status.sampleRate else null
                }.collect { sampleRate ->
                    if (sampleRate == null) virtualMicService.stopRootPcmBridge()
                    else virtualMicService.startRootPcmBridge(sampleRate)
                }
            }
        }
        scope.launch {
            val selectedDeviceId = getSharedPreferences("micup_prefs", MODE_PRIVATE)
                .getInt("input_device_id", -1)
            val input = if (selectedDeviceId == -1) null else
                getSystemService(AudioManager::class.java)
                    .getDevices(AudioManager.GET_DEVICES_INPUTS)
                    .firstOrNull { it.id == selectedDeviceId }
            val resolvedDeviceId = if (selectedDeviceId != -1 && input == null) -1 else selectedDeviceId
            if (resolvedDeviceId != selectedDeviceId) {
                android.util.Log.w("MicUp.Service", "Saved input device disappeared; using system default")
                getSharedPreferences("micup_prefs", MODE_PRIVATE).edit()
                    .putInt("input_device_id", resolvedDeviceId).apply()
            }
            val isBluetoothComm = input?.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                input?.type == AudioDeviceInfo.TYPE_BLE_HEADSET
            val routingReady = audioInputRouter.prepareInputRouting(input)
            if (!routingReady) {
                android.util.Log.e("MicUp.Service", "Bluetooth input route was not activated")
            }
            audioEngine.setInputDevice(resolvedDeviceId, isBluetoothComm)
            if (!audioEngine.start()) {
                android.util.Log.e("MicUp.Service", "Audio engine failed to start")
            }
            startStatusUpdates()
        }
        if (!SoftwareLoopback.isRunning) SoftwareLoopback.start(this)
        return START_STICKY
    }

    override fun onDestroy() {
        updatesStarted = false
        rootBridgeUpdatesStarted = false
        scope.cancel()
        audioEngine.stop()
        virtualMicService.stopRootPcmBridge()
        audioInputRouter.clearCommunicationRouting()
        SoftwareLoopback.stop()
        wakeLock?.release()
        super.onDestroy()
    }


}
