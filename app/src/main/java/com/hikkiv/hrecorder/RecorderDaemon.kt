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

    @JvmStatic
    fun main(args: Array<String>) {
        File(DIR).mkdirs()
        var engine: VideoEngine? = null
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

            // Pin to Helio G85 big cores (CPU6 + CPU7 = mask 0xC0) and top priority.
            // Threads created afterwards inherit this affinity.
            log("taskset: " + sh("taskset -a -p c0 $pid"))
            log("renice: " + sh("renice -n -20 -p $pid"))

            File(config.outputDir).mkdirs()

            Runtime.getRuntime().addShutdownHook(Thread {
                pidFile.delete()
                statusFile.delete()
            })

            val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
            val outPath = "${config.outputDir}/H-Record_$stamp.mp4"
            log("output file: $outPath")

            val muxSink = MuxerSink(outPath, 1)
            sink = muxSink
            val video = VideoEngine(config, muxSink) { msg -> log(msg) }
            engine = video

            val error = video.start()
            if (error != null) {
                log("video start failed: $error")
                video.stop()
                muxSink.stop()
                exitProcess(3)
            }
            log("recording started ${video.outWidth}x${video.outHeight}")

            val startMs = SystemClock.elapsedRealtime()
            var lastRendered = 0L
            var lastMs = startMs
            var fpsNow = 0f
            while (!stopFile.exists()) {
                val nowMs = SystemClock.elapsedRealtime()
                if (nowMs - lastMs >= 1000) {
                    val rendered = video.framesRendered.get()
                    fpsNow = (rendered - lastRendered) * 1000f / (nowMs - lastMs)
                    lastRendered = rendered
                    lastMs = nowMs
                    val seconds = (nowMs - startMs) / 1000
                    statusFile.writeText(
                        String.format(
                            Locale.US,
                            "Recording %02d:%02d\n%dx%d HEVC CBR %.0f Mbps\nloop %.1f fps | slipped %d | encoded %d",
                            seconds / 60, seconds % 60,
                            video.outWidth, video.outHeight,
                            config.bitrateKbps / 1000f,
                            fpsNow, video.framesSlipped.get(), video.framesEncoded.get()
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
            try { engine?.stop() } catch (_: Throwable) {}
            try { sink?.stop() } catch (_: Throwable) {}
            pidFile.delete()
            exitProcess(1)
        }
    }
}
