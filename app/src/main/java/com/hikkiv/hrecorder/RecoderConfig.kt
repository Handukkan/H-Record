package com.hikkiv.hrecorder

import java.util.Locale

data class RecorderConfig(
    val width: Int,
    val height: Int,
    val fps: Int,
    val bitrateKbps: Int,
    val gainDb: Float,
    val delayMs: Int,
    val outputDir: String,
    val orientation: Int = 0,
    val monitor: Boolean = true,
    val monitorDb: Float = 0f,
    val codec: Int = 0,
    val bitrateMode: Int = 0,
    val keyframeSec: Int = 1,
    val bframes: Boolean = false,
    val fragment: Boolean = false,
    val audio: Boolean = true
) {
    fun toArgs(): List<String> = listOf(
        width.toString(),
        height.toString(),
        fps.toString(),
        bitrateKbps.toString(),
        gainDb.toString(),
        delayMs.toString(),
        outputDir,
        orientation.toString(),
        if (monitor) "1" else "0",
        monitorDb.toString(),
        codec.toString(),
        bitrateMode.toString(),
        keyframeSec.toString(),
        if (bframes) "1" else "0",
        if (fragment) "1" else "0",
        if (audio) "1" else "0"
    )

    fun codecName(): String = if (codec == 1) "H.264" else "HEVC"

    fun modeName(): String = if (bitrateMode == 1) "VBR" else "CBR"

    fun describe(): String = String.format(
        Locale.US,
        "%dx%d @ %dfps | %s %s %.1f Mbps | key %ds%s | gain %.1f dB | delay %+d ms | rotation %s | monitor %s | audio %s | crash-safe %s",
        width, height, fps, codecName(), modeName(), bitrateKbps / 1000f, keyframeSec,
        if (bframes) " +B" else "",
        gainDb, delayMs,
        when (orientation) {
            1 -> "portrait"
            2 -> "landscape"
            else -> "auto"
        },
        if (monitor) String.format(Locale.US, "on (%.1f dB)", monitorDb) else "off",
        if (audio) "on" else "off",
        if (fragment) "requested" else "off"
    )

    companion object {
        const val DEFAULT_OUTPUT_DIR = "/storage/emulated/0/Movies/H-Record"

        val DEFAULT = RecorderConfig(
            width = 720,
            height = 1632,
            fps = 60,
            bitrateKbps = 16000,
            gainDb = 0f,
            delayMs = 15,
            outputDir = DEFAULT_OUTPUT_DIR,
            orientation = 0,
            monitor = true,
            monitorDb = 0f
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
                outputDir = a[6],
                orientation = a.getOrNull(7)?.toIntOrNull() ?: 0,
                monitor = a.getOrNull(8) != "0",
                monitorDb = a.getOrNull(9)?.toFloatOrNull() ?: DEFAULT.monitorDb,
                codec = (a.getOrNull(10)?.toIntOrNull() ?: 0).coerceIn(0, 1),
                bitrateMode = (a.getOrNull(11)?.toIntOrNull() ?: 0).coerceIn(0, 1),
                keyframeSec = (a.getOrNull(12)?.toIntOrNull() ?: 1).coerceIn(1, 30),
                bframes = a.getOrNull(13) == "1",
                fragment = a.getOrNull(14) == "1",
                audio = a.getOrNull(15) != "0"
            )
        }
    }
}
