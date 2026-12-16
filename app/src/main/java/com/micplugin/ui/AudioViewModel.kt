package com.micplugin.ui

import android.content.Context
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.micplugin.audio.AudioEngine
import com.micplugin.audio.AudioLevels
import com.micplugin.plugin.*
import com.micplugin.preset.EffectState
import com.micplugin.preset.Preset
import com.micplugin.preset.PresetManager
import com.micplugin.plugin.PluginPathPrefs
import com.micplugin.service.ShizukuManager
import com.micplugin.service.AudioInputRouter
import com.micplugin.service.SoftwareLoopback
import com.micplugin.service.ShizukuState
import com.micplugin.service.VirtualMicService
import com.micplugin.service.VirtualMicTier
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch
import java.util.UUID
import javax.inject.Inject

data class GateState(
    val enabled: Boolean = true,
    val thresholdDb: Float = -50f,
    val attackMs: Float = 5f,
    val releaseMs: Float = 150f,
)

data class EqState(
    val enabled: Boolean = true,
    val bands: List<Float> = List(10) { 0f },
)

data class CompState(
    val enabled: Boolean = true,
    val thresholdDb: Float = -18f,
    val ratio: Float = 4f,
    val attackMs: Float = 10f,
    val releaseMs: Float = 100f,
    val makeupDb: Float = 0f,
)

data class ReverbState(
    val enabled: Boolean = false,
    val mix: Float = 0f,
    val roomSize: Float = 0.5f,
    val damping: Float = 0.5f,
)

data class PitchState(
    val enabled: Boolean = false,
    val semitones: Float = 0f,
)

@HiltViewModel
class AudioViewModel @Inject constructor(
    @ApplicationContext private val appContext: Context,
    private val audioEngine: AudioEngine,
    private val pluginManager: PluginManager,
    private val presetManager: PresetManager,
    private val virtualMicService: VirtualMicService,
    private val shizukuManager: ShizukuManager,
    private val audioInputRouter: AudioInputRouter,
    private val pluginPathPrefs: PluginPathPrefs,
) : ViewModel() {

    val levels:      StateFlow<AudioLevels>    = audioEngine.levels
    val engineStatus = audioEngine.status
    val pluginSlots: StateFlow<List<PluginSlot>> = audioEngine.pluginChain.slots
    val discovered:  StateFlow<List<PluginDescriptor>> = pluginManager.discovered
    val presets:     StateFlow<List<Preset>>   = presetManager.presets
    val virtualMicTier: StateFlow<VirtualMicTier> = virtualMicService.activeTier
    val shizukuRoutingWarning: StateFlow<String?> = virtualMicService.shizukuRoutingWarning
    val rootRoutingWarning: StateFlow<String?> = virtualMicService.rootRoutingWarning
    val inputRoutingStatus: StateFlow<String?> = audioInputRouter.status
    val shizukuState: StateFlow<ShizukuState> = shizukuManager.state

    private val _gateState   = MutableStateFlow(GateState())
    private val _eqState     = MutableStateFlow(EqState())
    private val _compState   = MutableStateFlow(CompState())
    private val _reverbState = MutableStateFlow(ReverbState())
    private val _pitchState  = MutableStateFlow(PitchState())
    private val _masterBypass = MutableStateFlow(false)

    val gateState:    StateFlow<GateState>    = _gateState
    val eqState:      StateFlow<EqState>      = _eqState
    val compState:    StateFlow<CompState>    = _compState
    val reverbState:  StateFlow<ReverbState>  = _reverbState
    val pitchState:   StateFlow<PitchState>   = _pitchState
    val masterBypass: StateFlow<Boolean>      = _masterBypass

    private val _selectedPreset = MutableStateFlow<Preset?>(null)
    val selectedPreset: StateFlow<Preset?> = _selectedPreset

    private val inputDeviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) {
            refreshInputDevices()
        }

        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) {
            refreshInputDevices()
        }
    }

    init {
        appContext.getSystemService(AudioManager::class.java).registerAudioDeviceCallback(
            inputDeviceCallback,
            Handler(Looper.getMainLooper()),
        )
        viewModelScope.launch { presetManager.loadAll() }
        viewModelScope.launch { pluginManager.scanAll() }
    }

    // ── Engine control ─────────────────────────────────────────────────────────
    fun toggleEngine(context: android.content.Context) {
        if (engineStatus.value.isRunning) {
            com.micplugin.service.AudioProcessingService.stop(context)
        } else {
            com.micplugin.service.AudioProcessingService.start(context)
        }
    }

    fun setMasterBypass(bypass: Boolean) {
        _masterBypass.value = bypass
        audioEngine.setMasterBypass(bypass)
    }

    // ── Gate ──────────────────────────────────────────────────────────────────
    fun setGateEnabled(on: Boolean) {
        _gateState.value = _gateState.value.copy(enabled = on)
        audioEngine.setGateEnabled(on)
    }
    fun setGateThreshold(db: Float) {
        _gateState.value = _gateState.value.copy(thresholdDb = db)
        audioEngine.setGateThreshold(db)
    }
    fun setGateAttack(ms: Float) {
        _gateState.value = _gateState.value.copy(attackMs = ms)
        audioEngine.setGateAttack(ms)
    }
    fun setGateRelease(ms: Float) {
        _gateState.value = _gateState.value.copy(releaseMs = ms)
        audioEngine.setGateRelease(ms)
    }

    // ── EQ ────────────────────────────────────────────────────────────────────
    fun setEqEnabled(on: Boolean) {
        _eqState.value = _eqState.value.copy(enabled = on)
        audioEngine.setEqEnabled(on)
    }
    fun setEqBand(band: Int, db: Float) {
        val bands = _eqState.value.bands.toMutableList()
        bands[band] = db
        _eqState.value = _eqState.value.copy(bands = bands)
        audioEngine.setEqBand(band, db)
    }

    // ── Compressor ────────────────────────────────────────────────────────────
    fun setCompEnabled(on: Boolean) {
        _compState.value = _compState.value.copy(enabled = on)
        audioEngine.setCompEnabled(on)
    }
    fun setCompThreshold(db: Float) {
        _compState.value = _compState.value.copy(thresholdDb = db)
        audioEngine.setCompThreshold(db)
    }
    fun setCompRatio(ratio: Float) {
        _compState.value = _compState.value.copy(ratio = ratio)
        audioEngine.setCompRatio(ratio)
    }
    fun setCompAttack(ms: Float) {
        _compState.value = _compState.value.copy(attackMs = ms)
        audioEngine.setCompAttack(ms)
    }
    fun setCompRelease(ms: Float) {
        _compState.value = _compState.value.copy(releaseMs = ms)
        audioEngine.setCompRelease(ms)
    }
    fun setCompMakeup(db: Float) {
        _compState.value = _compState.value.copy(makeupDb = db)
        audioEngine.setCompMakeup(db)
    }

    // ── Reverb ────────────────────────────────────────────────────────────────
    fun setReverbEnabled(on: Boolean) {
        _reverbState.value = _reverbState.value.copy(enabled = on)
        audioEngine.setReverbEnabled(on)
    }
    fun setReverbMix(mix: Float) {
        _reverbState.value = _reverbState.value.copy(mix = mix)
        audioEngine.setReverbMix(mix)
    }
    fun setReverbRoom(size: Float) {
        _reverbState.value = _reverbState.value.copy(roomSize = size)
        audioEngine.setReverbRoom(size)
    }
    fun setReverbDamp(d: Float) {
        _reverbState.value = _reverbState.value.copy(damping = d)
        audioEngine.setReverbDamp(d)
    }

    // ── Pitch ─────────────────────────────────────────────────────────────────
    fun setPitchEnabled(on: Boolean) {
        _pitchState.value = _pitchState.value.copy(enabled = on)
        audioEngine.setPitchEnabled(on)
    }
    fun setPitchSemitones(st: Float) {
        _pitchState.value = _pitchState.value.copy(semitones = st)
        audioEngine.setPitchSemitones(st)
    }

    // ── Plugin chain ──────────────────────────────────────────────────────────
    /** One-shot messages for the UI (plugin failed to load, etc.). */
    private val _pluginError = MutableSharedFlow<String>(extraBufferCapacity = 4)
    val pluginError: SharedFlow<String> = _pluginError

    fun addPlugin(descriptor: PluginDescriptor) {
        viewModelScope.launch {
            if (descriptor.format == PluginFormat.APK) {
                audioEngine.pluginChain.addPlugin(PluginSlot(descriptor = descriptor, nativeHandle = 0L))
                return@launch
            }
            // File copy + dlopen can be slow: keep them off the main thread.
            val (handle, loadedPath) = withContext(Dispatchers.IO) {
                val internalPath = PluginImporter.ensureInternal(appContext, descriptor.path, descriptor.format)
                audioEngine.loadNativePlugin(internalPath, descriptor.format) to internalPath
            }
            if (handle == 0L) {
                // Previously a slot with handle 0 was added anyway: it looked loaded but never
                // touched the audio. Say so instead (#20).
                _pluginError.tryEmit("Could not load ${descriptor.name}. Check it matches this " +
                    "device's CPU (arm64) and is a valid ${descriptor.format.name} plugin.")
                return@launch
            }
            val slot = PluginSlot(descriptor = descriptor.copy(path = loadedPath), nativeHandle = handle)
            audioEngine.pluginChain.addPlugin(slot)
        }
    }

    fun removePlugin(id: UUID) {
        val slot = audioEngine.pluginChain.getSlot(id) ?: return
        if (slot.nativeHandle != 0L) audioEngine.unloadNativePlugin(slot.nativeHandle)
        audioEngine.pluginChain.removePlugin(id)
    }

    fun togglePlugin(id: UUID) {
        audioEngine.pluginChain.toggleEnabled(id)
        // Bypass switch used to flip only the UI state; the native chain never heard about it.
        audioEngine.pluginChain.getSlot(id)?.let { s ->
            if (s.nativeHandle != 0L) audioEngine.setNativePluginEnabled(s.nativeHandle, s.enabled)
        }
    }

    fun reorderPlugin(from: Int, to: Int) {
        val moved = audioEngine.pluginChain.slots.value.getOrNull(from)
        audioEngine.pluginChain.reorder(from, to)
        // Native chain only holds native plugins, so translate to an index among those.
        if (moved != null && moved.nativeHandle != 0L) {
            val nativePos = audioEngine.pluginChain.slots.value
                .filter { it.nativeHandle != 0L }
                .indexOfFirst { it.nativeHandle == moved.nativeHandle }
            if (nativePos >= 0) audioEngine.reorderNativePlugin(moved.nativeHandle, nativePos)
        }
    }

    fun setPluginParam(slotId: UUID, paramId: Int, value: Float) {
        val slot = audioEngine.pluginChain.getSlot(slotId) ?: return
        if (slot.nativeHandle != 0L)
            audioEngine.setNativePluginParam(slot.nativeHandle, paramId, value)
        audioEngine.pluginChain.updateParam(slotId, paramId, value)
    }

    // ── Presets ───────────────────────────────────────────────────────────────
    fun applyPreset(preset: Preset) {
        _selectedPreset.value = preset
        val e = preset.effects
        setGateEnabled(e.gateEnabled);     setGateThreshold(e.gateThreshold)
        setGateAttack(e.gateAttack);       setGateRelease(e.gateRelease)
        setEqEnabled(e.eqEnabled);         e.eqBands.forEachIndexed { i, db -> setEqBand(i, db) }
        setCompEnabled(e.compEnabled);     setCompThreshold(e.compThreshold)
        setCompRatio(e.compRatio);         setCompAttack(e.compAttack)
        setCompRelease(e.compRelease);     setCompMakeup(e.compMakeup)
        setReverbEnabled(e.reverbEnabled); setReverbMix(e.reverbMix)
        setReverbRoom(e.reverbRoom);       setReverbDamp(e.reverbDamp)
        setPitchEnabled(e.pitchEnabled);   setPitchSemitones(e.pitchSemitones)
        _gateState.value   = GateState(e.gateEnabled, e.gateThreshold, e.gateAttack, e.gateRelease)
        _eqState.value     = EqState(e.eqEnabled, e.eqBands)
        _compState.value   = CompState(e.compEnabled, e.compThreshold, e.compRatio, e.compAttack, e.compRelease, e.compMakeup)
        _reverbState.value = ReverbState(e.reverbEnabled, e.reverbMix, e.reverbRoom, e.reverbDamp)
        _pitchState.value  = PitchState(e.pitchEnabled, e.pitchSemitones)
    }

    fun savePreset(name: String) {
        val preset = Preset(
            name    = name,
            effects = EffectState(
                gateEnabled   = _gateState.value.enabled,
                gateThreshold = _gateState.value.thresholdDb,
                gateAttack    = _gateState.value.attackMs,
                gateRelease   = _gateState.value.releaseMs,
                eqEnabled     = _eqState.value.enabled,
                eqBands       = _eqState.value.bands,
                compEnabled   = _compState.value.enabled,
                compThreshold = _compState.value.thresholdDb,
                compRatio     = _compState.value.ratio,
                compAttack    = _compState.value.attackMs,
                compRelease   = _compState.value.releaseMs,
                compMakeup    = _compState.value.makeupDb,
                reverbEnabled = _reverbState.value.enabled,
                reverbMix     = _reverbState.value.mix,
                reverbRoom    = _reverbState.value.roomSize,
                reverbDamp    = _reverbState.value.damping,
                pitchEnabled  = _pitchState.value.enabled,
                pitchSemitones = _pitchState.value.semitones,
            ),
        )
        viewModelScope.launch { presetManager.save(preset) }
    }

    fun rescan() { viewModelScope.launch { pluginManager.scanAll() } }

    fun requestShizukuPermission() { shizukuManager.requestPermission() }

    /** Returns null if available, or a reason string if not. */
    fun checkTierAvailability(tier: com.micplugin.service.VirtualMicTier): String? =
        virtualMicService.checkTierAvailability(tier)

    /** Manually switch to a tier. Returns unavailability reason or null on success. */
    fun setTier(tier: com.micplugin.service.VirtualMicTier): String? =
        virtualMicService.setTier(tier)

    val lv2Paths  = pluginPathPrefs.lv2Paths
    val clapPaths = pluginPathPrefs.clapPaths
    val vst3Paths = pluginPathPrefs.vst3Paths

    fun addPluginPath(context: android.content.Context, format: com.micplugin.plugin.PluginFormat, path: String) {
        pluginPathPrefs.addPath(context, format, path)
    }
    fun removePluginPath(context: android.content.Context, format: com.micplugin.plugin.PluginFormat, path: String) {
        pluginPathPrefs.removePath(context, format, path)
    }
    fun allPluginPaths(context: android.content.Context, format: com.micplugin.plugin.PluginFormat) =
        pluginPathPrefs.allPaths(context, format)


    private val _monitoringEnabled = MutableStateFlow(true)
    val monitoringEnabled: kotlinx.coroutines.flow.StateFlow<Boolean> = _monitoringEnabled

    fun setMonitoring(context: android.content.Context, enabled: Boolean) {
        _monitoringEnabled.value = enabled
        SoftwareLoopback.setMonitorEnabled(enabled)
        // Remember the choice so it survives app/process restarts.
        context.getSharedPreferences("micup_prefs", android.content.Context.MODE_PRIVATE)
            .edit().putBoolean("monitor_enabled", enabled).apply()
    }

    fun loadMonitoring(context: android.content.Context) {
        val saved = context.getSharedPreferences("micup_prefs", android.content.Context.MODE_PRIVATE)
            .getBoolean("monitor_enabled", true)
        _monitoringEnabled.value = saved
        SoftwareLoopback.setMonitorEnabled(saved)
    }


    fun getPluginParamsJson(nativeHandle: Long): String =
        audioEngine.getPluginParamsJson(nativeHandle)


    private val _outputDevices = MutableStateFlow<List<com.micplugin.service.OutputDevice>>(emptyList())
    val outputDevices: kotlinx.coroutines.flow.StateFlow<List<com.micplugin.service.OutputDevice>> = _outputDevices

    private val _selectedOutputDeviceId = MutableStateFlow(-1)
    val selectedOutputDeviceId: kotlinx.coroutines.flow.StateFlow<Int> = _selectedOutputDeviceId

    fun loadOutputDevices(context: android.content.Context) {
        _outputDevices.value = SoftwareLoopback.getOutputDevices(context)
        // Restore saved selection
        val saved = context.getSharedPreferences("micup_prefs", android.content.Context.MODE_PRIVATE)
            .getInt("output_device_id", -1)
        _selectedOutputDeviceId.value = saved
        SoftwareLoopback.setOutputDevice(context, saved)
    }

    fun setOutputDevice(context: android.content.Context, deviceId: Int) {
        _selectedOutputDeviceId.value = deviceId
        SoftwareLoopback.setOutputDevice(context, deviceId)
        // Persist selection
        context.getSharedPreferences("micup_prefs", android.content.Context.MODE_PRIVATE)
            .edit().putInt("output_device_id", deviceId).apply()
    }

    // ── Input device (fixes #5 — external sound cards were stuck on the built-in mic) ──

    private val _inputDevices = MutableStateFlow<List<com.micplugin.service.OutputDevice>>(emptyList())
    val inputDevices: kotlinx.coroutines.flow.StateFlow<List<com.micplugin.service.OutputDevice>> = _inputDevices

    private val _selectedInputDeviceId = MutableStateFlow(-1)
    val selectedInputDeviceId: kotlinx.coroutines.flow.StateFlow<Int> = _selectedInputDeviceId

    fun loadInputDevices(context: android.content.Context) {
        val devices = SoftwareLoopback.getInputDevices(context)
        _inputDevices.value = devices
        val saved = context.getSharedPreferences("micup_prefs", android.content.Context.MODE_PRIVATE)
            .getInt("input_device_id", -1)
        val selected = if (devices.any { it.id == saved }) saved else -1
        _selectedInputDeviceId.value = selected
        if (selected != saved) {
            context.getSharedPreferences("micup_prefs", android.content.Context.MODE_PRIVATE)
                .edit().putInt("input_device_id", selected).apply()
        }
        viewModelScope.launch { applyInputDevice(selected) }
    }

    fun setInputDevice(context: android.content.Context, deviceId: Int) {
        _selectedInputDeviceId.value = deviceId
        context.getSharedPreferences("micup_prefs", android.content.Context.MODE_PRIVATE)
            .edit().putInt("input_device_id", deviceId).apply()
        viewModelScope.launch { applyInputDevice(deviceId) }
    }

    private fun refreshInputDevices() {
        val devices = SoftwareLoopback.getInputDevices(appContext)
        _inputDevices.value = devices
        val selected = _selectedInputDeviceId.value
        if (selected != -1 && devices.none { it.id == selected }) {
            _selectedInputDeviceId.value = -1
            appContext.getSharedPreferences("micup_prefs", Context.MODE_PRIVATE)
                .edit().putInt("input_device_id", -1).apply()
            viewModelScope.launch { applyInputDevice(-1) }
        }
    }

    private suspend fun applyInputDevice(deviceId: Int) {
        val device = if (deviceId == -1) null else appContext
            .getSystemService(AudioManager::class.java)
            .getDevices(AudioManager.GET_DEVICES_INPUTS)
            .firstOrNull { it.id == deviceId }
        val isBluetoothComm = device?.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
            device?.type == AudioDeviceInfo.TYPE_BLE_HEADSET
        if (!audioEngine.status.value.isRunning) {
            audioInputRouter.clearCommunicationRouting()
            withContext(Dispatchers.IO) {
                audioEngine.setInputDevice(deviceId, isBluetoothComm)
            }
            return
        }
        if (audioInputRouter.prepareInputRouting(device)) {
            withContext(Dispatchers.IO) {
                audioEngine.setInputDevice(deviceId, isBluetoothComm)
            }
        } else {
            android.util.Log.e("AudioViewModel", "Failed to activate routing for input device $deviceId")
        }
    }

    override fun onCleared() {
        appContext.getSystemService(AudioManager::class.java)
            .unregisterAudioDeviceCallback(inputDeviceCallback)
        super.onCleared()
    }

}
