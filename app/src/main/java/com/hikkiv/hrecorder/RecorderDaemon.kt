package com.hikkiv.hrecorder

import android.os.Process
import android.os.SystemClock
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.system.exitProcess

object RecorderDaemon {

    private const val DIR = DaemonController.DIR

    private fun log(message: String) {
        try {
            val stamp = SimpleDateFormat("HH:mm:ss.SSS", Locale.US).format(Date())
            File(DIR, "daemon.log").appendText("[$stamp] $message\n")
        } catch (_: Exception) {
        }
    }

    private fun sh(command: String): String {
        return try {
            val p = ProcessBuilder("sh", "-c", command).redirectErrorStream(true).start()
            val out = p.inputStream.bufferedReader().readText()
            p.waitFor()
            if (out.isBlank()) "ok" else out.trim()
        } catch (e: Exception) {
            "error: ${e.message}"
        }
    }

    /**
     * Hex affinity mask of every core slower than the fastest one, or null when the CPU
     * is homogeneous or cpufreq info is unavailable.
     */
    private fun nonPrimeCoreMask(): String? {
        return try {
            val freqs = ArrayList<Long>()
            var i = 0
            while (File("/sys/devices/system/cpu/cpu$i").exists()) {
                val f = File("/sys/devices/system/cpu/cpu$i/cpufreq/cpuinfo_max_freq")
                freqs.add(if (f.exists()) f.readText().trim().toLongOrNull() ?: 0L else 0L)
                i++
            }
            val top = freqs.maxOrNull() ?: return null
            if (top <= 0L) return null
            val slow = freqs.indices.filter { freqs[it] in 1 until top }
            if (slow.isEmpty() || slow.size == freqs.size) return null
            val mask = slow.fold(0L) { m, c -> m or (1L shl c) }
            java.lang.Long.toHexString(mask)
        } catch (_: Throwable) {
            null
        }
    }

    @JvmStatic
    fun main(args: Array<String>) {
        File(DIR).mkdirs()
        var engine: VideoEngine? = null
        var audio: AudioEngine? = null
        var sink: MuxerSink? = null
        val pidFile = File(DIR, "daemon.pid")
        val statusFile = File(DIR, "status")
        val stopFile = File(DIR, "stop")

        try {
            if (Process.myUid() != 0) {
                log("not running as root (uid=${Process.myUid()}), exiting")
                exitProcess(2)
            }

            val config = RecorderConfig.fromArgs(args)
            val pid = Process.myPid()
            pidFile.writeText(pid.toString())

            log("daemon started, pid=$pid")
            log("config: ${config.describe()}")
            // Keep the recorder off the fastest cluster so it does not fight the game for its cores.
            val mask = nonPrimeCoreMask()
            log("cpu mask: " + (mask ?: "none (homogeneous or unknown topology), not pinning"))
            if (mask != null) log("taskset: " + sh("taskset -a -p $mask $pid"))
            log("renice: " + sh("renice -n -20 -p $pid"))

            File(config.outputDir).mkdirs()

            Runtime.getRuntime().addShutdownHook(Thread {
                pidFile.delete()
                statusFile.delete()
            })

            val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
            val outPath = "${config.outputDir}/H-Record_$stamp.mp4"
            log("output file: $outPath")

            // Audio is opened first so the muxer knows how many tracks to expect.
            val aud = AudioEngine(config) { msg -> log(msg) }
            audio = aud
            val audioError = if (config.audio) aud.open() else "audio recording is switched off"
            if (audioError != null) log("audio unavailable, video only: $audioError")

            if (config.fragment && config.bframes) {
                log("fragment aborted: B-frames are on (fragments need in-order timestamps), writing a normal MP4")
            }
            val muxSink = MuxerSink(
                outPath, if (audioError == null) 2 else 1,
                config.fragment && !config.bframes
            ) { msg -> log(msg) }
            sink = muxSink
            val video = VideoEngine(config, muxSink) { msg -> log(msg) }
            engine = video

            val error = video.start()
            if (error != null) {
                log("video start failed: $error")
                aud.stop()
                video.stop()
                muxSink.stop()
                exitProcess(3)
            }
            log("recording started ${video.outWidth}x${video.outHeight}")

            var audioActive = false
            if (audioError == null) {
                val e = aud.start(muxSink) { video.startNanoTime }
                if (e != null) {
                    log("audio start failed, video only: $e")
                    muxSink.dropAudioTrack()
                } else {
                    audioActive = true
                    log("audio capture started")
                }
            }

            val startMs = SystemClock.elapsedRealtime()
            var lastRendered = 0L
            var lastMs = startMs
            var fpsNow = 0f
            var audioWatchdogDone = false
            while (!stopFile.exists()) {
                val nowMs = SystemClock.elapsedRealtime()

                // If audio never delivers a track, don't let it block the video forever.
                if (audioActive && !audioWatchdogDone && nowMs - startMs > 5000) {
                    audioWatchdogDone = true
                    if (!aud.hasTrack()) {
                        log("audio watchdog: no audio data after 5 s, continuing video-only")
                        muxSink.dropAudioTrack()
                    }
                }

                if (nowMs - lastMs >= 1000) {
                    val rendered = video.framesRendered.get()
                    fpsNow = (rendered - lastRendered) * 1000f / (nowMs - lastMs)
                    lastRendered = rendered
                    lastMs = nowMs
                    val seconds = (nowMs - startMs) / 1000
                    val audioLine = if (audioActive) aud.statusLine() else "audio off"
                    statusFile.writeText(
                        String.format(
                            Locale.US,
                            "Recording %02d:%02d\n%dx%d %s %s %.1f Mbps%s\nloop %.1f fps | slipped %d | encoded %d\n%s",
                            seconds / 60, seconds % 60,
                            video.outWidth, video.outHeight,
                            config.codecName(), config.modeName(), config.bitrateKbps / 1000f,
                            if (muxSink.fragmented) " | crash-safe" else "",
                            fpsNow, video.framesSlipped.get(), video.framesEncoded.get(),
                            audioLine
                        )
                    )
                }
                try {
                    Thread.sleep(100)
                } catch (_: InterruptedException) {
                    break
                }
            }

            log("stop requested, finalizing")
            statusFile.writeText("Finalizing file…")
            aud.stop()
            video.stop()
            muxSink.stop()
            log("media scan: " + sh(
                "chmod 666 '$outPath'; " +
                    "am broadcast -a android.intent.action.MEDIA_SCANNER_SCAN_FILE -d file://$outPath"
            ))
            stopFile.delete()
            pidFile.delete()
            statusFile.delete()
            log("daemon exit")
            exitProcess(0)
        } catch (t: Throwable) {
            log("fatal: " + t.stackTraceToString())
            try { audio?.stop() } catch (_: Throwable) {}
            try { engine?.stop() } catch (_: Throwable) {}
            try { sink?.stop() } catch (_: Throwable) {}
            pidFile.delete()
            exitProcess(1)
        }
    }
}
