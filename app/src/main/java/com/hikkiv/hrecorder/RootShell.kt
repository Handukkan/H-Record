package com.hikkiv.hrecorder

import java.util.concurrent.TimeUnit

object RootShell {

    data class Result(val code: Int, val out: String)

    fun run(command: String, timeoutMs: Long = 10_000): Result {
        return try {
            val process = ProcessBuilder("su", "-c", command)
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
                return Result(-1, "su command timed out")
            }
            reader.join(1000)
            Result(process.exitValue(), buffer.toString().trim())
        } catch (e: Exception) {
            Result(-1, e.message ?: "su failed")
        }
    }

    fun isRootAvailable(): Boolean {
        val r = run("id")
        return r.code == 0 && r.out.contains("uid=0")
    }
}
