package com.hikkiv.hrecorder

import java.util.Locale

data class RecorderConfig(
    val width: Int,
    val height: Int,
    val fps: Int,
    val bitrateKbps: Int,
    val gainDb: Float,
    val delayMs: Int,
    val outputDir: String
) {
    fun toArgs(): List<String> = listOf(
        width.toString(),
        height.toString(),
        fps.toString(),
        bitrateKbps.toString(),
        gainDb.toString(),
        delayMs.toString(),
        outputDir
    )

    fun describe(): String = String.format(
        Locale.US,
        "%dx%d @ %dfps | %.1f Mbps | gain %.1f dB | delay %+d ms",
        width, height, fps, bitrateKbps / 1000f, gainDb, delayMs
    )

    companion object {
        const val DEFAULT_OUTPUT_DIR = "/storage/emulated/0/Movies/H-Record"

        val DEFAULT = RecorderConfig(
            width = 720,
            height = 1632,
            fps = 60,
            bitrateKbps = 16000,
            gainDb = -6f,
            delayMs = 15,
            outputDir = DEFAULT_OUTPUT_DIR
        )

        fun fromArgs(a: Array<String>): RecorderConfig {
            if (a.size < 7) return DEFAULT
            return RecorderConfig(
                width = a[0].toIntOrNull() ?: DEFAULT.width,
                height = a[1].toIntOrNull() ?: DEFAULT.height,
                fps = a[2].toIntOrNull() ?: DEFAULT.fps,
                bitrateKbps = a[3].toIntOrNull() ?: DEFAULT.bitrateKbps,
                gainDb = a[4].toFloatOrNull() ?: DEFAULT.gainDb,
                delayMs = a[5].toIntOrNull() ?: DEFAULT.delayMs,
                outputDir = a[6]
            )
        }
    }
}
