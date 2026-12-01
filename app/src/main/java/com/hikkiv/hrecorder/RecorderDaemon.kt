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

    @Volatile
    private var stopping = false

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
        try {
            if (Process.myUid() != 0) {
                log("not running as root (uid=${Process.myUid()}), exiting")
                exitProcess(2)
            }

            val config = RecorderConfig.fromArgs(args)
            val pid = Process.myPid()
            val pidFile = File(DIR, "daemon.pid")
            val statusFile = File(DIR, "status")
            pidFile.writeText(pid.toString())

            log("daemon started, pid=$pid")
            log("config: ${config.describe()}")
            log("output dir: ${config.outputDir}")

            // Pin to Helio G85 big cores (CPU6 + CPU7 = mask 0xC0) and top priority
            log("taskset: " + sh("taskset -a -p c0 $pid"))
            log("renice: " + sh("renice -n -20 -p $pid"))

            File(config.outputDir).mkdirs()

            Runtime.getRuntime().addShutdownHook(Thread {
                stopping = true
                log("shutdown requested")
                pidFile.delete()
                statusFile.delete()
            })

            val startMs = SystemClock.elapsedRealtime()
            while (!stopping) {
                val seconds = (SystemClock.elapsedRealtime() - startMs) / 1000
                statusFile.writeText(
                    String.format(
                        Locale.US,
                        "Uptime %02d:%02d\n%s",
                        seconds / 60, seconds % 60, config.describe()
                    )
                )
                try {
                    Thread.sleep(1000)
                } catch (_: InterruptedException) {
                    break
                }
            }
        } catch (t: Throwable) {
            log("fatal: " + t.stackTraceToString())
            exitProcess(1)
        }
    }
}
