package com.hikkiv.hrecorder

import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Process
import java.util.Locale
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Live monitor: plays the audio AudioEngine captured from REMOTE_SUBMIX back to a physical
 * output (headphones, else the built-in speaker).
 *
 * Safety design (a monitor that lands in the submix would be recorded and replayed forever):
 *  1. The capture thread only calls [feed], which copies samples into a ring buffer and
 *     never blocks. All AudioTrack work happens on the monitor's own thread.
 *  2. The monitor is silent until it passes two checks:
 *       a. getRoutedDevice() must not be REMOTE_SUBMIX (it may also be null, so ...)
 *       b. a loop probe: a short, quiet 17.5 kHz tone is played and the capture side listens
 *          for it. If the tone shows up in the capture, the track is feeding the submix.
 *  3. The checks run again whenever the output device changes.
 *  4. The track is pinned to a physical device with setPreferredDevice().
 *
 * [feed] is called from the capture thread only. [status] and [close] may be called from others.
 */
class MonitorOutput(
    private val log: (String) -> Unit,
    volumeDb: Float
) {

    companion object {
        private const val RATE = 48000
        private const val CH = 2
        private const val TYPE_BLE_HEADSET = 26 // API 31 constant, matched by value

        private const val RING_FLOATS = 1 shl 16                         // ~680 ms of stereo
        private const val RING_MASK = RING_FLOATS - 1
        private const val WRITE_FLOATS = 960                             // 10 ms per write
        private const val PREBUFFER_FLOATS = RATE * CH * 60 / 1000       // 60 ms cushion
        private const val MAX_LATENCY_FLOATS = RATE * CH * 200 / 1000    // trim above 200 ms

        private const val PROBE_HZ = 17500.0
        private const val PROBE_AMP = 0.06f
        private const val PROBE_MS = 150
        private const val BASELINE_MS = 500L
        private const val LISTEN_MS = 700L
        private const val PROBE_MIN_AMP = 0.0015f
        private const val PROBE_RATIO = 5f

        private const val PHASE_IDLE = 0
        private const val PHASE_BASELINE = 1
        private const val PHASE_PROBE = 2
        private const val PHASE_RUN = 3
        private const val PHASE_DEAD = 4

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
    private val goertzelCoeff = 2.0 * cos(2.0 * PI * PROBE_HZ / RATE)

    private val ring = FloatArray(RING_FLOATS)
    @Volatile private var wPos = 0L
    @Volatile private var rPos = 0L

    @Volatile private var phase = PHASE_IDLE
    @Volatile private var baselineAmp = 0f
    @Volatile private var probeAmp = 0f
    @Volatile private var running = false
    @Volatile private var info = "monitor off"
    @Volatile private var track: AudioTrack? = null
    @Volatile private var overrunFloats = 0L
    @Volatile private var trimmedFloats = 0L

    private var thread: Thread? = null
    private var deviceId = -1
    private var deviceName = "none"

    fun status(): String = info

    /** Creates the track (not started). Returns false when there is nothing to monitor on. */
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
            val bufBytes = max(minBuf * 3, 1920 * CH * 4)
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
            track = t
            deviceId = device.id
            deviceName = describe(device)
            info = "monitor -> $deviceName (not verified yet)"
            val db = 20.0 * log10(gain.toDouble())
            log(String.format(Locale.US, "monitor: AudioTrack float 48000 stereo -> %s, volume %.1f dB, buffer=%d", deviceName, db, bufBytes))
            return true
        } catch (t: Throwable) {
            log("monitor: open failed: ${t.javaClass.simpleName}: ${t.message}")
            info = "monitor off (open failed)"
            return false
        }
    }

    /**
     * Capture thread. [n] is the number of floats (not frames) in [src].
     * Never blocks: it either analyses the chunk (during checks) or copies it to the ring.
     */
    fun feed(src: FloatArray, n: Int) {
        if (n <= 0 || track == null) return
        if (thread == null) startThread()
        when (phase) {
            PHASE_BASELINE -> {
                val a = toneAmp(src, n)
                if (a > baselineAmp) baselineAmp = a
            }
            PHASE_PROBE -> {
                val a = toneAmp(src, n)
                if (a > probeAmp) probeAmp = a
            }
            PHASE_RUN -> push(src, n)
        }
    }

    fun close() {
        running = false
        val th = thread
        if (th != null) {
            try { th.join(2500) } catch (_: InterruptedException) {}
        }
        releaseTrack()
    }

    // ------------------------------------------------------------ capture side

    private fun push(src: FloatArray, n: Int) {
        val w = wPos
        if (w + n - rPos > RING_FLOATS) {
            overrunFloats += n
            return
        }
        var idx = (w and RING_MASK.toLong()).toInt()
        for (i in 0 until n) {
            ring[idx] = src[i]
            idx = (idx + 1) and RING_MASK
        }
        wPos = w + n
    }

    /** Amplitude of the probe frequency in this chunk (Goertzel on the L+R mix). */
    private fun toneAmp(src: FloatArray, n: Int): Float {
        val frames = n / CH
        if (frames <= 0) return 0f
        var s1 = 0.0
        var s2 = 0.0
        for (i in 0 until frames) {
            val x = (src[2 * i] + src[2 * i + 1]) * 0.5
            val s0 = x + goertzelCoeff * s1 - s2
            s2 = s1
            s1 = s0
        }
        val power = s1 * s1 + s2 * s2 - goertzelCoeff * s1 * s2
        return (2.0 * sqrt(max(power, 0.0)) / frames).toFloat()
    }

    // ----------------------------------------------------------- monitor thread

    private fun startThread() {
        running = true
        thread = Thread({ runLoop() }, "hrec-monitor").also { it.start() }
    }

    private fun runLoop() {
        val t = track ?: return
        try {
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        } catch (_: Throwable) {
        }
        try {
            t.play()
            val out = FloatArray(WRITE_FLOATS)
            while (running) {
                if (!verify(t)) break
                streamUntilChange(t, out)
            }
        } catch (e: Throwable) {
            log("monitor: thread error: " + e.stackTraceToString())
            info = "monitor off (error)"
        } finally {
            phase = PHASE_DEAD
            releaseTrack()
        }
    }

    /** Silent checks. Returns true when it is safe to start streaming. */
    private fun verify(t: AudioTrack): Boolean {
        phase = PHASE_IDLE
        info = "monitor -> $deviceName (checking, silent)"

        // a. reported route
        var routedType = -1
        for (i in 0 until 5) {
            if (!running) return false
            sleepMs(100)
            val r = try { t.routedDevice } catch (_: Throwable) { null }
            if (r != null) routedType = r.type
        }
        log("monitor: routed device type=$routedType (25 = REMOTE_SUBMIX, -1 = not reported)")
        if (routedType == AudioDeviceInfo.TYPE_REMOTE_SUBMIX) {
            log("monitor: track is routed into REMOTE_SUBMIX, monitor disabled")
            info = "monitor off (routed into recording)"
            return false
        }

        // b. loop probe, two attempts; a loop must show up in both
        var hits = 0
        for (attempt in 1..2) {
            if (!running) return false
            if (probeOnce(t, attempt)) hits++ else break
        }
        if (hits == 2) {
            log("monitor: LOOP DETECTED, the monitor output is being captured by the submix. Monitor disabled.")
            info = "monitor off (echo loop detected)"
            return false
        }

        rPos = wPos
        phase = PHASE_RUN
        info = "monitor -> $deviceName"
        log("monitor: verified, streaming to $deviceName")
        return true
    }

    private fun probeOnce(t: AudioTrack, attempt: Int): Boolean {
        baselineAmp = 0f
        probeAmp = 0f
        phase = PHASE_BASELINE
        sleepMs(BASELINE_MS)
        phase = PHASE_PROBE
        writeProbe(t)
        sleepMs(LISTEN_MS)
        phase = PHASE_IDLE
        val base = baselineAmp
        val hit = probeAmp
        val detected = hit > PROBE_MIN_AMP && hit > base * PROBE_RATIO
        log(String.format(Locale.US, "monitor: loop probe #%d baseline=%.5f probe=%.5f -> %s", attempt, base, hit, if (detected) "SEEN in capture" else "not seen"))
        return detected
    }

    private fun writeProbe(t: AudioTrack) {
        val frames = RATE * PROBE_MS / 1000
        val buf = FloatArray(frames * CH)
        val fade = (RATE / 100).toFloat() // 10 ms fades so the probe does not click
        for (i in 0 until frames) {
            val env = minOf(1f, i / fade, (frames - 1 - i) / fade)
            val v = (sin(2.0 * PI * PROBE_HZ * i / RATE) * PROBE_AMP * env).toFloat()
            buf[2 * i] = v
            buf[2 * i + 1] = v
        }
        t.write(buf, 0, buf.size, AudioTrack.WRITE_BLOCKING)
    }

    /** Streams ring -> track until the output device changes or the route looks wrong. */
    private fun streamUntilChange(t: AudioTrack, out: FloatArray) {
        var prebuffered = false
        var nextCheck = System.nanoTime() + 1_000_000_000L
        while (running) {
            val now = System.nanoTime()
            if (now >= nextCheck) {
                nextCheck = now + 1_000_000_000L
                val best = pickDevice()
                if (best != null && best.id != deviceId && t.setPreferredDevice(best)) {
                    deviceId = best.id
                    deviceName = describe(best)
                    log("monitor: output changed to $deviceName, re-verifying")
                    return
                }
                val r = try { t.routedDevice } catch (_: Throwable) { null }
                if (r != null && r.type == AudioDeviceInfo.TYPE_REMOTE_SUBMIX) {
                    log("monitor: route changed into REMOTE_SUBMIX, re-verifying")
                    return
                }
                val droppedMs = (overrunFloats + trimmedFloats) / CH * 1000L / RATE
                info = "monitor -> $deviceName" + if (droppedMs > 0) " | dropped $droppedMs ms" else ""
            }

            val w = wPos
            var r = rPos
            var avail = (w - r).toInt()
            if (avail > MAX_LATENCY_FLOATS) {
                val newR = w - PREBUFFER_FLOATS
                trimmedFloats += (newR - r)
                rPos = newR
                r = newR
                avail = PREBUFFER_FLOATS
            }
            if (!prebuffered) {
                if (avail >= PREBUFFER_FLOATS) prebuffered = true else { sleepMs(2); continue }
            }
            if (avail < WRITE_FLOATS) {
                sleepMs(2)
                continue
            }

            var idx = (r and RING_MASK.toLong()).toInt()
            for (i in 0 until WRITE_FLOATS) {
                val v = ring[idx] * gain
                out[i] = if (v > 1f) 1f else if (v < -1f) -1f else v
                idx = (idx + 1) and RING_MASK
            }
            rPos = r + WRITE_FLOATS
            val wr = t.write(out, 0, WRITE_FLOATS, AudioTrack.WRITE_BLOCKING)
            if (wr < 0) {
                log("monitor: write error $wr, monitor disabled")
                info = "monitor off (write error)"
                running = false
                return
            }
        }
    }

    private fun sleepMs(ms: Long) {
        var left = ms
        while (left > 0 && running) {
            val s = minOf(left, 50L)
            try { Thread.sleep(s) } catch (_: InterruptedException) { return }
            left -= s
        }
    }

    @Synchronized
    private fun releaseTrack() {
        val t = track ?: return
        track = null
        try { t.pause() } catch (_: Throwable) {}
        try { t.flush() } catch (_: Throwable) {}
        try { t.release() } catch (_: Throwable) {}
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
