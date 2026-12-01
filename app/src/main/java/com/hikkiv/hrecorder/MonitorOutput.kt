package com.hikkiv.hrecorder

import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import kotlin.math.max
import kotlin.math.pow

/**
 * Live monitor: plays the audio that AudioEngine captured from REMOTE_SUBMIX back to a
 * physical output (wired / USB / Bluetooth headphones, else the built-in speaker).
 *
 * Why this exists: while REMOTE_SUBMIX is being recorded the audio policy sends media
 * to the submix instead of the speaker, so the phone goes silent.
 *
 * Rules that keep the recording clean:
 *  - The monitor is fed the raw float samples BEFORE the recording gain, and has its own
 *    volume, so it never changes what is written to the file.
 *  - The track is pinned to a physical device with setPreferredDevice(). It is never
 *    allowed to land on REMOTE_SUBMIX (that would feed the monitor back into the
 *    recording as an echo). This is verified with getRoutedDevice() and the monitor
 *    shuts itself off if it ever ends up there.
 *  - Writes are WRITE_NON_BLOCKING: if the output stalls we drop monitor audio, we
 *    never stall the capture thread.
 *
 * All methods except [status] and [close] are called from the capture thread only.
 */
class MonitorOutput(
    private val log: (String) -> Unit,
    volumeDb: Float
) {

    companion object {
        private const val RATE = 48000
        private const val CHANNELS = 2

        private const val TYPE_BLE_HEADSET = 26 // API 31 constant, matched by value

        // Highest priority first. REMOTE_SUBMIX is deliberately not in this list.
        private val PRIORITY = intArrayOf(
            AudioDeviceInfo.TYPE_WIRED_HEADSET,
            AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
            AudioDeviceInfo.TYPE_USB_HEADSET,
            AudioDeviceInfo.TYPE_USB_DEVICE,
            TYPE_BLE_HEADSET,
            AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
            AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
        )
    }

    private val gain = 10.0.pow(volumeDb / 20.0).toFloat()

    private var track: AudioTrack? = null
    private var scratch = FloatArray(0)
    private var started = false
    private var dead = false
    private var deviceId = -1
    private var deviceName = "none"
    private var droppedFloats = 0L
    private var nextCheckNs = 0L

    @Volatile private var info = "monitor off"

    fun status(): String = info

    /** Returns true when the monitor is ready. On false the recording simply has no monitor. */
    fun open(): Boolean {
        val device = pickDevice()
        if (device == null) {
            log("monitor: no physical output device found, monitor disabled")
            info = "monitor off (no output device)"
            return false
        }
        try {
            val attrs = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                .setAllowedCapturePolicy(AudioAttributes.ALLOW_CAPTURE_BY_NONE)
                .build()
            val format = AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_FLOAT)
                .setSampleRate(RATE)
                .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                .build()
            val minBuf = AudioTrack.getMinBufferSize(
                RATE, AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_FLOAT
            )
            if (minBuf <= 0) throw RuntimeException("getMinBufferSize=$minBuf")
            // ~85 ms of headroom absorbs capture jitter without adding steady-state delay.
            val bufBytes = max(minBuf * 2, 4096 * CHANNELS * 4)
            val t = AudioTrack.Builder()
                .setAudioAttributes(attrs)
                .setAudioFormat(format)
                .setBufferSizeInBytes(bufBytes)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
                .build()
            if (t.state != AudioTrack.STATE_INITIALIZED) {
                t.release()
                throw RuntimeException("AudioTrack not initialized")
            }
            if (!t.setPreferredDevice(device)) {
                t.release()
                throw RuntimeException("setPreferredDevice rejected ${describe(device)}")
            }
            // ~21 ms of silence so the first real chunk does not start on an empty buffer.
            t.write(FloatArray(1024 * CHANNELS), 0, 1024 * CHANNELS, AudioTrack.WRITE_NON_BLOCKING)
            track = t
            deviceId = device.id
            deviceName = describe(device)
            info = "monitor -> $deviceName"
            log("monitor: AudioTrack float 48000 stereo -> $deviceName, volume ${"%.1f".format(20.0 * kotlin.math.log10(gain.toDouble()))} dB, buffer=$bufBytes")
            return true
        } catch (t: Throwable) {
            log("monitor: open failed: ${t.javaClass.simpleName}: ${t.message}")
            info = "monitor off (open failed)"
            return false
        }
    }

    /** [n] is the number of floats (not frames) in [src]. Non-blocking. */
    fun write(src: FloatArray, n: Int) {
        val t = track ?: return
        if (dead || n <= 0) return
        if (scratch.size < n) scratch = FloatArray(n)
        val g = gain
        for (i in 0 until n) {
            val v = src[i] * g
            scratch[i] = if (v > 1f) 1f else if (v < -1f) -1f else v
        }
        val w = t.write(scratch, 0, n, AudioTrack.WRITE_NON_BLOCKING)
        if (w < 0) {
            log("monitor: write error $w, monitor disabled")
            shutdown("monitor off (write error)")
            return
        }
        if (w < n) droppedFloats += (n - w)
        if (!started) {
            try {
                t.play()
            } catch (e: Throwable) {
                log("monitor: play failed: ${e.message}")
                shutdown("monitor off (play failed)")
                return
            }
            started = true
            nextCheckNs = System.nanoTime() + 300_000_000L // first route check right after start
        }
    }

    /** Cheap, rate-limited: verifies the route and follows headphones being plugged in/out. */
    fun maintain() {
        val t = track ?: return
        if (dead || !started) return
        val now = System.nanoTime()
        if (now < nextCheckNs) return
        nextCheckNs = now + 2_000_000_000L

        val routed = try { t.routedDevice } catch (_: Throwable) { null }
        if (routed != null && routed.type == AudioDeviceInfo.TYPE_REMOTE_SUBMIX) {
            log("monitor: track was routed into REMOTE_SUBMIX, shutting it down to avoid an echo loop")
            shutdown("monitor off (would echo into recording)")
            return
        }

        val best = pickDevice()
        if (best != null && best.id != deviceId) {
            if (t.setPreferredDevice(best)) {
                deviceId = best.id
                deviceName = describe(best)
                log("monitor: switched to $deviceName")
            }
        }
        val droppedMs = droppedFloats / CHANNELS * 1000L / RATE
        info = "monitor -> $deviceName" + if (droppedMs > 0) " | dropped $droppedMs ms" else ""
    }

    fun close() {
        shutdown(info)
    }

    private fun shutdown(finalInfo: String) {
        dead = true
        val t = track
        track = null
        if (t != null) {
            try { t.pause() } catch (_: Throwable) {}
            try { t.flush() } catch (_: Throwable) {}
            try { t.release() } catch (_: Throwable) {}
        }
        info = finalInfo
    }

    // ----------------------------------------------------------------- devices

    private fun outputDevices(): List<AudioDeviceInfo> {
        return try {
            // Hidden static helper: lists devices without needing a Context (we run in app_process).
            val m = AudioManager::class.java.getDeclaredMethod(
                "getDevicesStatic", Int::class.javaPrimitiveType
            )
            m.isAccessible = true
            @Suppress("UNCHECKED_CAST")
            (m.invoke(null, AudioManager.GET_DEVICES_OUTPUTS) as Array<AudioDeviceInfo>).toList()
        } catch (t: Throwable) {
            log("monitor: cannot list output devices: ${t.javaClass.simpleName}: ${t.message}")
            emptyList()
        }
    }

    private fun pickDevice(): AudioDeviceInfo? {
        val devices = outputDevices().filter { it.isSink }
        for (type in PRIORITY) {
            val hit = devices.firstOrNull { it.type == type }
            if (hit != null) return hit
        }
        return null
    }

    private fun describe(d: AudioDeviceInfo): String {
        val kind = when (d.type) {
            AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> "speaker"
            AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_WIRED_HEADPHONES -> "wired headphones"
            AudioDeviceInfo.TYPE_USB_HEADSET, AudioDeviceInfo.TYPE_USB_DEVICE -> "USB audio"
            AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, TYPE_BLE_HEADSET -> "Bluetooth"
            else -> "type ${d.type}"
        }
        val name = d.productName?.toString().orEmpty()
        return if (name.isBlank() || d.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER) kind else "$kind ($name)"
    }
}
