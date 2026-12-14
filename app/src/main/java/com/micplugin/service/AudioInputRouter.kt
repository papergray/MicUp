package com.micplugin.service

import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.util.Log
import androidx.core.content.ContextCompat
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class AudioInputRouter @Inject constructor(
    @ApplicationContext context: Context,
) {
    private val audioManager = context.getSystemService(AudioManager::class.java)
    @Volatile private var routingActive = false
    private val _status = MutableStateFlow<String?>(null)
    val status: StateFlow<String?> = _status

    suspend fun prepareInputRouting(input: AudioDeviceInfo?): Boolean {
        val isBluetooth = input?.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
            input?.type == AudioDeviceInfo.TYPE_BLE_HEADSET

        if (!isBluetooth || input == null) {
            clearCommunicationRouting()
            _status.value = null
            return true
        }

        return try {
            audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
            routingActive = true
            val ready = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                routeWithCommunicationDevice(input)
            } else {
                @Suppress("DEPRECATION")
                audioManager.startBluetoothSco()
                delay(SCO_START_TIMEOUT_MS)
                true
            }
            routingActive = ready
            _status.value = if (ready) null else
                "Bluetooth communication routing did not become active. Check headset call support and Nearby devices permission."
            if (!ready) clearCommunicationRouting()
            ready
        } catch (e: SecurityException) {
            Log.e(TAG, "Bluetooth communication routing permission denied", e)
            _status.value = "Bluetooth routing needs Nearby devices permission."
            clearCommunicationRouting()
            false
        } catch (e: RuntimeException) {
            Log.e(TAG, "Unable to activate Bluetooth microphone routing", e)
            _status.value = "Unable to activate Bluetooth microphone routing."
            clearCommunicationRouting()
            false
        }
    }

    private suspend fun routeWithCommunicationDevice(input: AudioDeviceInfo): Boolean =
        withContext(Dispatchers.Main.immediate) {
            val matchingOutputs = audioManager.availableCommunicationDevices.filter {
                it.type == input.type
            }
            val output = matchingOutputs.firstOrNull {
                it.productName == input.productName
            } ?: matchingOutputs.firstOrNull()

            if (output == null) {
                Log.w(TAG, "No communication output matches selected Bluetooth input ${input.id}")
                return@withContext false
            }

            if (audioManager.communicationDevice?.id == output.id) return@withContext true

            val changed = CompletableDeferred<Boolean>()
            val listener = AudioManager.OnCommunicationDeviceChangedListener { device ->
                if (device?.id == output.id) changed.complete(true)
            }
            audioManager.addOnCommunicationDeviceChangedListener(
                contextMainExecutor,
                listener,
            )
            try {
                if (!audioManager.setCommunicationDevice(output)) {
                    return@withContext false
                }
                withTimeoutOrNull(COMMUNICATION_ROUTE_TIMEOUT_MS) { changed.await() } ?: false
            } finally {
                audioManager.removeOnCommunicationDeviceChangedListener(listener)
            }
        }

    fun clearCommunicationRouting() {
        if (!routingActive) return
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                audioManager.clearCommunicationDevice()
            }
        } catch (e: SecurityException) {
            Log.e(TAG, "Unable to clear communication device", e)
        } catch (e: RuntimeException) {
            Log.e(TAG, "Unable to clear communication device", e)
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
            try {
                @Suppress("DEPRECATION")
                audioManager.stopBluetoothSco()
            } catch (e: SecurityException) {
                Log.e(TAG, "Unable to stop Bluetooth SCO", e)
            } catch (e: RuntimeException) {
                Log.e(TAG, "Unable to stop Bluetooth SCO", e)
            }
        }
        try {
            audioManager.mode = AudioManager.MODE_NORMAL
        } catch (e: SecurityException) {
            Log.e(TAG, "Unable to restore normal audio mode", e)
        } catch (e: RuntimeException) {
            Log.e(TAG, "Unable to restore normal audio mode", e)
        } finally {
            routingActive = false
        }
    }

    private val contextMainExecutor = ContextCompat.getMainExecutor(context)

    private companion object {
        const val TAG = "AudioInputRouter"
        const val COMMUNICATION_ROUTE_TIMEOUT_MS = 1500L
        const val SCO_START_TIMEOUT_MS = 1000L
    }
}
