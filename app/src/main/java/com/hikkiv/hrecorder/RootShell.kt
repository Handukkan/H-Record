package com.hikkiv.hrecorder

import java.util.concurrent.TimeUnit

object RootShell {

    data class Result(val code: Int, val out: String)

    private val SU_CANDIDATES = listOf(
        "su",
        "/system/bin/su",
        "/system/xbin/su",
        "/debug_ramdisk/su",
        "/sbin/su",
        "/data/adb/ksu/bin/su"
    )

    @Volatile
    private var suPath = "su"

    private fun runWith(su: String, command: String, timeoutMs: Long): Result {
        return try {
            val process = ProcessBuilder(su, "-c", command)
                .redirectErrorStream(true)
                .start()
            val buffer = StringBuilder()
            val reader = Thread {
                try {
                    buffer.append(process.inputStream.bufferedReader().readText())
                } catch (_: Exception) {
                }
            }
            reader.start()
            if (!process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)) {
                process.destroyForcibly()
                return Result(-1, "su timed out (prompt not answered?)")
            }
            reader.join(1000)
            Result(process.exitValue(), buffer.toString().trim())
        } catch (e: Exception) {
            Result(-1, e.message ?: "su failed")
        }
    }

    fun run(command: String, timeoutMs: Long = 10_000): Result =
        runWith(suPath, command, timeoutMs)

    /** Tries every known su location and returns the result of the first that gives uid=0. */
    fun probeRoot(): Result {
        val errors = StringBuilder()
        for (candidate in SU_CANDIDATES) {
            val r = runWith(candidate, "id", 30_000)
            if (r.code == 0 && r.out.contains("uid=0")) {
                suPath = candidate
                return Result(0, r.out)
            }
            errors.append("[").append(candidate).append("] code=")
                .append(r.code).append(" ").append(r.out.take(120)).append("\n")
            if (r.out.contains("timed out")) break
        }
        return Result(-1, errors.toString().trim())
    }

    fun isRootAvailable(): Boolean = probeRoot().code == 0
}
