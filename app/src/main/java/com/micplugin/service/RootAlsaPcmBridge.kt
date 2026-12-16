package com.micplugin.service

import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.io.IOException
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class RootAlsaPcmBridge @Inject constructor() {

    private data class Target(val executable: String, val card: Int, val device: Int)
    private data class ProbeResult(val target: Target?, val error: String?)

    private class Chunk {
        val bytes = ByteArray(MAX_FRAMES * BYTES_PER_SAMPLE)
        var size = 0
    }

    companion object {
        private const val TAG = "RootAlsaPcmBridge"
        private const val MAX_FRAMES = 2048
        private const val BYTES_PER_SAMPLE = 2
        private const val QUEUE_CAPACITY = 16
        private const val TARGET_CACHE_MS = 5000L
        private val EXECUTABLE_PATTERN = Regex("^/[A-Za-z0-9_./-]+$")
        private val DEVICE_PATTERN = Regex("pcmC\\d+D(\\d+)p$")
    }

    private val lock = Any()
    private val queue = ArrayBlockingQueue<Chunk>(QUEUE_CAPACITY)
    private val pool = ConcurrentLinkedQueue<Chunk>()
    private val _warning = MutableStateFlow<String?>(null)
    val warning: StateFlow<String?> = _warning

    @Volatile private var running = false
    private var process: Process? = null
    private var worker: Thread? = null
    private var probeCache: ProbeResult? = null
    private var probeCacheAt = 0L

    init {
        repeat(QUEUE_CAPACITY) { pool.offer(Chunk()) }
    }

    fun start(sampleRate: Int): String? = synchronized(lock) {
        stopLocked()

        if (sampleRate <= 0) {
            return@synchronized "Invalid audio sample rate for ALSA loopback."
                .also { _warning.value = it }
        }

        val result = resolveTarget(force = true)
        val target = result.target ?: return@synchronized result.error
            .also { _warning.value = it }

        val su = VirtualMicService.findSuBinary()
            ?: return@synchronized "Root access is unavailable or was not granted."
                .also { _warning.value = it }

        val command = "${target.executable} -i raw -D ${target.card} -d ${target.device} " +
            "-r $sampleRate -b 16 -c 1 -"
        val child = try {
            Runtime.getRuntime().exec(arrayOf(su, "-c", command))
        } catch (e: IOException) {
            Log.e(TAG, "Failed to start tinyplay", e)
            return@synchronized "Could not start the rooted ALSA playback process: ${e.message}"
                .also { _warning.value = it }
        }

        process = child
        queue.clear()
        running = true
        startOutputDrainer(child)
        startOutputDrainer(child, errorStream = true)
        worker = Thread({ writeLoop(child) }, "MicUp-ALSA-Writer").apply {
            priority = Thread.NORM_PRIORITY
            isDaemon = true
            start()
        }
        Thread({
            val exitCode = child.waitFor()
            if (running && child === process) {
                val warning = "tinyplay stopped unexpectedly (exit $exitCode)."
                Log.e(TAG, warning)
                _warning.value = warning
                running = false
            }
        }, "MicUp-ALSA-Watcher").apply {
            isDaemon = true
            start()
        }

        val exited = try {
            child.waitFor(250, TimeUnit.MILLISECONDS)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
        if (exited) {
            val exitCode = child.exitValue()
            stopLocked()
            return@synchronized "tinyplay could not open the ALSA loopback output (exit $exitCode)."
                .also { _warning.value = it }
        }

        _warning.value = null
        Log.i(TAG, "Streaming processed mono PCM16 to ALSA loopback ${target.card},${target.device} at ${sampleRate}Hz")
        null
    }

    fun writeProcessed(samples: FloatArray, size: Int) {
        if (!running || size <= 0 || size > MAX_FRAMES || size > samples.size) return
        val chunk = pool.poll() ?: return
        chunk.size = size * BYTES_PER_SAMPLE
        for (i in 0 until size) {
            val sample = (samples[i].coerceIn(-1f, 1f) * Short.MAX_VALUE).toInt()
            chunk.bytes[i * 2] = sample.toByte()
            chunk.bytes[i * 2 + 1] = (sample shr 8).toByte()
        }
        if (!queue.offer(chunk)) {
            queue.poll()?.let { pool.offer(it) }
            if (!queue.offer(chunk)) pool.offer(chunk)
        }
    }

    fun stop() = synchronized(lock) {
        stopLocked()
    }

    private fun stopLocked() {
        running = false
        while (true) {
            val queued = queue.poll() ?: break
            queued.size = 0
            pool.offer(queued)
        }
        val child = process
        process = null
        try {
            child?.outputStream?.close()
        } catch (e: IOException) {
            Log.w(TAG, "Closing ALSA input stream failed", e)
        }
        child?.destroy()
        try {
            child?.waitFor(300, TimeUnit.MILLISECONDS)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        if (child?.isAlive == true) child.destroyForcibly()
        worker?.interrupt()
        try {
            worker?.join(300)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        worker = null
        _warning.value = null
    }

    private fun writeLoop(child: Process) {
        try {
            while (running && child === process) {
                val chunk = queue.poll(100, TimeUnit.MILLISECONDS) ?: continue
                try {
                    child.outputStream.write(chunk.bytes, 0, chunk.size)
                } finally {
                    chunk.size = 0
                    pool.offer(chunk)
                }
            }
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
        } catch (e: IOException) {
            if (running && child === process) {
                val warning = "ALSA loopback PCM streaming stopped: ${e.message ?: "tinyplay closed its input"}."
                Log.e(TAG, warning, e)
                _warning.value = warning
                running = false
            }
        }
    }

    private fun startOutputDrainer(child: Process, errorStream: Boolean = false) {
        val stream = if (errorStream) child.errorStream else child.inputStream
        Thread({
            try {
                stream.bufferedReader().useLines { lines ->
                    lines.forEach { line ->
                        if (line.isNotBlank()) Log.i(TAG, "tinyplay: $line")
                    }
                }
            } catch (e: IOException) {
                if (running && child === process) Log.w(TAG, "Reading tinyplay output failed", e)
            }
        }, if (errorStream) "MicUp-ALSA-Stderr" else "MicUp-ALSA-Stdout").apply {
            isDaemon = true
            start()
        }
    }

    @Synchronized
    private fun resolveTarget(force: Boolean): ProbeResult {
        val now = System.currentTimeMillis()
        if (!force && now - probeCacheAt < TARGET_CACHE_MS) {
            probeCache?.let { return it }
        }

        val result = if (VirtualMicService.findSuBinary() == null) {
            ProbeResult(null, "Root access is unavailable or was not granted.")
        } else {
            val cards = VirtualMicService.execRoot(
                "awk '/Loopback/ {print \$1; exit}' /proc/asound/cards 2>/dev/null"
            )
            val card = cards?.trim()?.toIntOrNull()
            if (card == null) {
                ProbeResult(null, "No loaded ALSA snd-aloop card found. Load a kernel-matched loopback module first.")
            } else {
                val executable = VirtualMicService.execRoot("command -v tinyplay 2>/dev/null")
                    ?.trim()
                    ?.takeIf { EXECUTABLE_PATTERN.matches(it) }
                if (executable == null) {
                    ProbeResult(null, "tinyplay was not found in the rooted shell PATH.")
                } else {
                    val devices = VirtualMicService.execRoot(
                        "for pcm in /dev/snd/pcmC${card}D*p; do [ -e \"\$pcm\" ] && echo \"\$pcm\"; done"
                    ).orEmpty()
                    val device = devices.lineSequence()
                        .mapNotNull { DEVICE_PATTERN.find(it.trim())?.groupValues?.getOrNull(1)?.toIntOrNull() }
                        .minOrNull()
                    if (device == null) {
                        ProbeResult(null, "No ALSA loopback playback node is exposed for card $card.")
                    } else {
                        ProbeResult(Target(executable, card, device), null)
                    }
                }
            }
        }

        probeCache = result
        probeCacheAt = now
        return result
    }
}
