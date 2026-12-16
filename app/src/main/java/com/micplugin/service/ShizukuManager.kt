package com.micplugin.service

import android.content.pm.PackageManager
import android.os.Parcel
import android.util.Log
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import moe.shizuku.server.IRemoteProcess
import moe.shizuku.server.IShizukuService
import rikka.shizuku.Shizuku
import javax.inject.Inject
import javax.inject.Singleton

enum class ShizukuState {
    UNAVAILABLE,   // Shizuku not installed / not running
    NEED_GRANT,    // Installed but permission not granted yet
    READY,         // Permission granted, good to go
}

@Singleton
class ShizukuManager @Inject constructor() {

    companion object {
        private const val TAG = "ShizukuManager"
        private const val REQUEST_CODE = 42
    }

    private val _state = MutableStateFlow(ShizukuState.UNAVAILABLE)
    val state: StateFlow<ShizukuState> = _state

    // Called once from App.onCreate
    fun init() {
        try {
            // Always register listeners first so we catch Shizuku starting later
            Shizuku.addBinderReceivedListener {
                Log.i(TAG, "Shizuku binder received")
                refreshState()
            }
            Shizuku.addBinderDeadListener {
                Log.w(TAG, "Shizuku binder died")
                _state.value = ShizukuState.UNAVAILABLE
            }
            Shizuku.addRequestPermissionResultListener { _, result ->
                _state.value = if (result == PackageManager.PERMISSION_GRANTED)
                    ShizukuState.READY else ShizukuState.NEED_GRANT
            }

            // Now check current state (binder may or may not be up yet)
            if (Shizuku.pingBinder()) {
                refreshState()
            } else {
                _state.value = ShizukuState.UNAVAILABLE
                Log.i(TAG, "Shizuku binder not available yet — waiting for callback")
            }
        } catch (e: Exception) {
            Log.e(TAG, "Shizuku init failed: $e")
            _state.value = ShizukuState.UNAVAILABLE
        }
    }

    private fun refreshState() {
        _state.value = try {
            when {
                Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED -> ShizukuState.READY
                else -> ShizukuState.NEED_GRANT
            }
        } catch (e: Exception) {
            ShizukuState.UNAVAILABLE
        }
    }

    /** Call from Activity to trigger the Shizuku permission dialog */
    fun requestPermission() {
        try {
            if (_state.value == ShizukuState.NEED_GRANT)
                Shizuku.requestPermission(REQUEST_CODE)
        } catch (e: Exception) {
            Log.e(TAG, "requestPermission failed: $e")
        }
    }

    /**
     * Run a shell command via Shizuku (adb-level).
     * Returns stdout, or null on failure.
     */
    fun exec(cmd: String): String? {
        if (_state.value != ShizukuState.READY) return null
        return execInternal(cmd)
    }

    private fun execInternal(cmd: String): String? {
        return try {
            val process = newProcess(arrayOf("sh", "-c", "$cmd 2>&1"))
            val out = process.inputStream.bufferedReader().readText()
            val exitCode = process.waitFor()
            if (exitCode != 0) {
                Log.e(TAG, "Shizuku command failed (exit=$exitCode): ${out.take(120)}")
                null
            } else {
                Log.d(TAG, "exec[$cmd] => ${out.take(120)}")
                out
            }
        } catch (e: Exception) {
            Log.e(TAG, "exec failed: $e")
            null
        }
    }

    private fun newProcess(cmd: Array<String>): java.lang.Process {
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        try {
            data.writeInterfaceToken(IShizukuService.DESCRIPTOR)
            data.writeStringArray(cmd)
            data.writeStringArray(null)
            data.writeString(null)
            val binder = Shizuku.getBinder()
                ?: throw IllegalStateException("Shizuku binder is unavailable")
            binder.transact(7, data, reply, 0)
            reply.readException()
            val processBinder = reply.readStrongBinder()
                ?: throw IllegalStateException("Shizuku returned no remote process")
            val remote = IRemoteProcess.Stub.asInterface(processBinder)
                ?: throw IllegalStateException("Invalid Shizuku remote process")
            return ShizukuProcess(remote)
        } finally {
            reply.recycle()
            data.recycle()
        }
    }

    private class ShizukuProcess(private val remote: IRemoteProcess) : java.lang.Process() {
        override fun getOutputStream(): OutputStream =
            FileOutputStream(remote.outputStream.fileDescriptor)

        override fun getInputStream(): InputStream =
            FileInputStream(remote.inputStream.fileDescriptor)

        override fun getErrorStream(): InputStream =
            FileInputStream(remote.errorStream.fileDescriptor)

        override fun waitFor(): Int = remote.waitFor()

        override fun waitFor(timeout: Long, unit: TimeUnit): Boolean =
            remote.waitForTimeout(unit.toMillis(timeout), "MILLISECONDS")

        override fun exitValue(): Int = remote.exitValue()

        override fun destroy() = remote.destroy()
    }

    // ── Helpers used by VirtualMicService ────────────────────────────────────

    /** Ask the Shizuku shell to load snd-aloop; this may be denied by Android/kernel policy. */
    fun loadAlsaLoopback(): Boolean {
        val out = exec("modprobe snd-aloop pcm_substreams=2 2>&1 || insmod /system/lib/modules/snd-aloop.ko pcm_substreams=2 2>&1")
        return out != null && !out.contains("error", ignoreCase = true)
    }

    /** Enable the mixer route only after verifying a shell-writable loopback pair exists. */
    fun routeToLoopback(sampleRate: Int = 48000): Boolean {
        if (!hasWritableAlsaLoopbackPair()) return false
        val tinymix = exec("which tinymix") ?: return false
        if (tinymix.isBlank()) return false
        return exec("tinymix 'Loopback Mixer' 1") != null
    }

    /** Set microphone as default input (adb-level appops) */
    fun setAppOpsMicDefault(packageName: String): Boolean {
        val out = exec("appops set $packageName RECORD_AUDIO allow")
        return out != null
    }

    val isReady: Boolean get() = _state.value == ShizukuState.READY

    // ── ALSA loopback support probe (fixes #2) ──────────────────────────────────
    // On some kernels (seen on MediaTek MT6789 e.g. Infinix Note 30) snd-aloop can't be
    // loaded at all — modprobe/insmod "succeed" in the sense of not throwing, but no
    // loopback card ever shows up, so processed audio never actually reaches other apps
    // even though everything looks fine locally (the on-device monitor still works, since
    // that path doesn't depend on the kernel module at all). Previously this failure was
    // invisible: loadAlsaLoopback()'s return value was logged but never acted on. This
    // probes /proc/asound/cards directly, which is the ground truth for whether the
    // loopback device actually exists.
    private var loopbackSupportCache: Boolean? = null
    private var loopbackSupportCacheAt: Long = 0L
    private var writableLoopbackCache: Boolean? = null
    private var writableLoopbackCacheAt: Long = 0L

    fun hasAlsaLoopbackSupport(forceRecheck: Boolean = false): Boolean {
        val now = System.currentTimeMillis()
        if (!forceRecheck) {
            loopbackSupportCache?.let { if (now - loopbackSupportCacheAt < 5000) return it }
        }
        // Attempt the load first — on most devices the card only appears in
        // /proc/asound/cards *after* modprobe/insmod has run at least once, so checking
        // before that would falsely read as "unsupported" even on capable hardware.
        // This is idempotent: harmless to call again if already loaded.
        loadAlsaLoopback()
        val out = exec("cat /proc/asound/cards 2>/dev/null")
        val supported = out?.contains("Loopback", ignoreCase = true) == true
        loopbackSupportCache = supported
        loopbackSupportCacheAt = now
        return supported
    }

    fun hasWritableAlsaLoopbackPair(forceRecheck: Boolean = false): Boolean {
        val now = System.currentTimeMillis()
        if (!forceRecheck) {
            writableLoopbackCache?.let { if (now - writableLoopbackCacheAt < 5000) return it }
        }
        val result = exec(
            "for card in `awk '/Loopback/ {print \$1}' /proc/asound/cards 2>/dev/null`; do " +
                "for playback in /dev/snd/pcmC\${card}D*p; do " +
                "[ -e \"\$playback\" ] && [ -w \"\$playback\" ] || continue; " +
                "for capture in /dev/snd/pcmC\${card}D*c; do " +
                "[ -e \"\$capture\" ] && [ -w \"\$capture\" ] && " +
                "echo \"\$playback \$capture\"; done; done; done"
        )
        val writable = !result.isNullOrBlank()
        writableLoopbackCache = writable
        writableLoopbackCacheAt = now
        return writable
    }
}
