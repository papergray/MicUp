package com.micplugin.service

import android.app.Activity
import android.content.Context
import android.os.Build
import android.util.Log
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

enum class VirtualMicTier {
    VOIP_STREAM, MEDIA_PROJECTION, SHIZUKU_ADB, ROOT_MAGISK;

    val displayName: String get() = when (this) {
        VOIP_STREAM      -> "VoIP Monitor"
        MEDIA_PROJECTION -> "Software Loopback (Monitor)"
        SHIZUKU_ADB      -> "Shizuku — ADB Level"
        ROOT_MAGISK      -> "Root — ALSA PCM Bridge (Experimental)"
    }
    val description: String get() = when (this) {
        VOIP_STREAM      -> "Plays processed audio locally through a communication-usage output stream; it is not a virtual microphone."
        MEDIA_PROJECTION -> "Plays processed audio locally through the Monitor output; it does not inject audio into other apps."
        SHIZUKU_ADB      -> "Checks for a writable ALSA loopback endpoint through Shizuku; it cannot create one on stock non-rooted Android."
        ROOT_MAGISK      -> "Streams processed PCM to a detected ALSA loopback playback node using tinyplay."
    }

    /**
     * Honest limitation text shown next to the description (#18, #21, #24). Previously the UI
     * promised that every app would hear the processed voice; Android still requires the
     * system audio policy to expose an ALSA loopback capture path to other apps.
     */
    val limitation: String get() = when (this) {
        VOIP_STREAM, MEDIA_PROJECTION ->
            "Other apps (Discord, Telegram, Instagram, imo, voice recorders) still get the raw " +
            "microphone or nothing: Android does not let a normal app create a virtual microphone."
        SHIZUKU_ADB ->
            "Experimental: this tier only prepares ALSA loopback. Processed audio is not yet " +
            "written into it, so for now it behaves like Software Loopback and other apps do not " +
            "receive the processed voice."
        ROOT_MAGISK ->
            "PCM is sent to ALSA loopback only. Discord will receive it only if this ROM's " +
            "Audio HAL and audio policy expose the loopback capture side as a microphone input."
    }
    val badgeColorHex: Long get() = when (this) {
        VOIP_STREAM      -> 0xFF3DFCACL
        MEDIA_PROJECTION -> 0xFF7C5CFCL
        SHIZUKU_ADB      -> 0xFF00B4D8L
        ROOT_MAGISK      -> 0xFFFFD700L
    }
}

@Singleton
class VirtualMicService @Inject constructor(
    @ApplicationContext private val context: Context,
    private val shizukuManager: ShizukuManager,
    private val rootAlsaPcmBridge: RootAlsaPcmBridge,
) {
    companion object {
        private const val TAG = "VirtualMicService"

        fun isRooted(): Boolean {
            val candidates = listOf(
                "/system/bin/su", "/system/xbin/su", "/sbin/su", "/su/bin/su",
                "/magisk/.core/bin/su", "/data/local/xbin/su", "/data/adb/magisk/su",
                "/data/adb/ksu/bin/su", "/data/adb/ap/bin/su",
            )
            if (candidates.any { File(it).canExecute() }) return true
            return System.getenv("PATH").orEmpty().split(":")
                .any { File(it, "su").canExecute() }
        }

        /** Returns a working su binary path; shell utility binaries are not root binaries. */
        fun findSuBinary(): String? {
            val candidates = listOf(
                "/system/xbin/su",
                "/system/bin/su",
                "/sbin/su",
                "/su/bin/su",
                "/magisk/.core/bin/su",
                "/data/local/xbin/su",
                "/data/adb/magisk/su",
                "/data/adb/ksu/bin/su",
                "/data/adb/ap/bin/su",
                "su",
            )
            return candidates.firstOrNull { path ->
                try {
                    if (path != "su" && !File(path).exists()) return@firstOrNull false
                    val p = Runtime.getRuntime().exec(arrayOf(path, "-c", "id"))
                    if (!p.waitFor(3, java.util.concurrent.TimeUnit.SECONDS)) {
                        p.destroy()
                        return@firstOrNull false
                    }
                    p.exitValue() == 0 &&
                        p.inputStream.bufferedReader().readText().contains("uid=0")
                } catch (_: Exception) { false }
            }
        }

        fun execRoot(cmd: String): String? {
            val su = findSuBinary() ?: return null
            return try {
                val p = ProcessBuilder(su, "-c", cmd).redirectErrorStream(true).start()
                if (!p.waitFor(10, java.util.concurrent.TimeUnit.SECONDS)) {
                    p.destroy()
                    Log.e(TAG, "Root command timed out")
                    return null
                }
                val out = p.inputStream.bufferedReader().readText()
                if (p.exitValue() == 0) out else {
                    Log.e(TAG, "Root command failed (exit=${p.exitValue()}): ${out.take(160)}")
                    null
                }
            } catch (e: Exception) {
                Log.e(TAG, "Root command failed", e)
                null
            }
        }
    }

    private val _activeTier = MutableStateFlow(VirtualMicTier.VOIP_STREAM)
    val activeTier: StateFlow<VirtualMicTier> = _activeTier
    private val _shizukuRoutingWarning = MutableStateFlow<String?>(null)
    val shizukuRoutingWarning: StateFlow<String?> = _shizukuRoutingWarning
    val rootRoutingWarning: StateFlow<String?> = rootAlsaPcmBridge.warning

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    init {
        // Initial best-effort detection (Shizuku may not be ready yet — see collector below)
        detectAndSetBestTier()
        // React whenever Shizuku state changes (fixes race: init runs before shizukuManager.init())
        scope.launch {
            shizukuManager.state.collect { state ->
                if (state == ShizukuState.READY &&
                    _activeTier.value != VirtualMicTier.ROOT_MAGISK &&
                    _activeTier.value != VirtualMicTier.SHIZUKU_ADB
                ) {
                    Log.i(TAG, "Shizuku became READY — upgrading tier to SHIZUKU_ADB")
                    onShizukuReady()
                }
            }
        }
    }

    private fun detectAndSetBestTier() {
        val rootTierWasEnabled = context.getSharedPreferences("micup_prefs", Context.MODE_PRIVATE)
            .getBoolean("root_alsa_enabled", false)
        val detectedTier = when {
            rootTierWasEnabled && isRooted() -> VirtualMicTier.ROOT_MAGISK
            shizukuManager.isReady           -> VirtualMicTier.SHIZUKU_ADB
            Build.VERSION.SDK_INT >= 34      -> VirtualMicTier.MEDIA_PROJECTION
            else                             -> VirtualMicTier.VOIP_STREAM
        }
        _activeTier.value = detectedTier
        if (detectedTier == VirtualMicTier.SHIZUKU_ADB) activateShizukuRouting()
        Log.i(TAG, "Virtual mic tier: ${_activeTier.value}")
    }

    /** Called after Shizuku permission is granted so we re-evaluate tier */
    fun onShizukuReady() {
        if (_activeTier.value == VirtualMicTier.VOIP_STREAM ||
            _activeTier.value == VirtualMicTier.MEDIA_PROJECTION) {
            _activeTier.value = VirtualMicTier.SHIZUKU_ADB
            activateShizukuRouting()
        }
    }

    /**
     * Returns true if Shizuku-level ALSA loopback routing is actually working, false if this
     * device's kernel doesn't support it — in which case the tier is dropped back to
     * MEDIA_PROJECTION (Software Loopback), which works on every device. See #2: previously
     * this always "succeeded" from the app's point of view — the monitor kept working, so the
     * user had no way to know other apps were still hearing dry/unprocessed audio.
     */
    private fun activateShizukuRouting(): Boolean {
        // hasAlsaLoopbackSupport() attempts modprobe/insmod itself and verifies against
        // /proc/asound/cards — the actual ground truth, rather than trusting the modprobe
        // command's exit text the way the old code did.
        val working = shizukuManager.hasAlsaLoopbackSupport(forceRecheck = true)
        val writablePair = working && shizukuManager.hasWritableAlsaLoopbackPair(forceRecheck = true)
        val routed = writablePair && shizukuManager.routeToLoopback()
        if (routed) {
            _shizukuRoutingWarning.value = null
            shizukuManager.setAppOpsMicDefault(context.packageName)
        } else {
            _shizukuRoutingWarning.value = if (!writablePair) {
                "No writable ALSA loopback device found—Shizuku cannot create a virtual mic on non-rooted Android."
            } else {
                "ALSA loopback exists, but MicUp could not configure its routing; virtual-mic output is unavailable."
            }
            Log.w(TAG, _shizukuRoutingWarning.value.orEmpty())
            _activeTier.value = VirtualMicTier.MEDIA_PROJECTION
        }
        return working && routed
    }

    fun getActiveTier(): VirtualMicTier = _activeTier.value
    fun getStatusDescription(): String = _activeTier.value.description
    fun startRootPcmBridge(sampleRate: Int) {
        rootAlsaPcmBridge.start(sampleRate)
    }
    fun stopRootPcmBridge() = rootAlsaPcmBridge.stop()
    fun writeRootPcm(samples: FloatArray, size: Int) = rootAlsaPcmBridge.writeProcessed(samples, size)

    /**
     * Returns null if the tier is available, or a human-readable reason string if not.
     */
    fun checkTierAvailability(tier: VirtualMicTier): String? = when (tier) {
        VirtualMicTier.VOIP_STREAM      -> null
        VirtualMicTier.MEDIA_PROJECTION -> if (Build.VERSION.SDK_INT >= 29) null
                                           else "Requires Android 10+"
        VirtualMicTier.SHIZUKU_ADB      -> when (shizukuManager.state.value) {
            ShizukuState.READY       -> if (shizukuManager.hasAlsaLoopbackSupport() &&
                shizukuManager.hasWritableAlsaLoopbackPair()) null
                                         else "No writable ALSA loopback device found—Shizuku cannot create a virtual mic on non-rooted Android."
            ShizukuState.NEED_GRANT  -> "Shizuku is running but permission hasn't been granted — tap Grant in Settings"
            ShizukuState.UNAVAILABLE -> "Shizuku is not running — start it via Wireless Debugging or ADB"
        }
        VirtualMicTier.ROOT_MAGISK      -> if (isRooted()) null else "Root access is required"
    }

    /**
     * Manually select a tier. No-ops silently if the tier isn't available.
     * Returns the unavailability reason if blocked, null on success.
     */
    fun setTier(tier: VirtualMicTier): String? {
        val reason = checkTierAvailability(tier)
        if (reason != null) return reason
        _activeTier.value = tier
        context.getSharedPreferences("micup_prefs", Context.MODE_PRIVATE).edit()
            .putBoolean("root_alsa_enabled", tier == VirtualMicTier.ROOT_MAGISK)
            .apply()
        if (tier != VirtualMicTier.ROOT_MAGISK) stopRootPcmBridge()
        if (tier == VirtualMicTier.SHIZUKU_ADB) activateShizukuRouting()
        Log.i(TAG, "Tier manually set to $tier")
        return null
    }

    fun requestUpgrade(activity: Activity) {
        when (_activeTier.value) {
            VirtualMicTier.VOIP_STREAM -> {
                when {
                    shizukuManager.state.value == ShizukuState.NEED_GRANT -> {
                        shizukuManager.requestPermission()
                    }
                    shizukuManager.isReady -> {
                        _activeTier.value = VirtualMicTier.SHIZUKU_ADB
                        activateShizukuRouting()
                    }
                    Build.VERSION.SDK_INT >= 34 -> {
                        _activeTier.value = VirtualMicTier.MEDIA_PROJECTION
                    }
                }
            }
            VirtualMicTier.MEDIA_PROJECTION -> {
                if (shizukuManager.isReady) {
                    _activeTier.value = VirtualMicTier.SHIZUKU_ADB
                    activateShizukuRouting()
                } else if (shizukuManager.state.value == ShizukuState.NEED_GRANT) {
                    shizukuManager.requestPermission()
                }
            }
            VirtualMicTier.SHIZUKU_ADB -> {
                if (isRooted()) {
                    _activeTier.value = VirtualMicTier.ROOT_MAGISK
                    context.getSharedPreferences("micup_prefs", Context.MODE_PRIVATE).edit()
                        .putBoolean("root_alsa_enabled", true)
                        .apply()
                }
            }
            VirtualMicTier.ROOT_MAGISK -> {}
        }
    }
}
