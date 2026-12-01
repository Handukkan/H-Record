package com.hikkiv.hrecorder

import android.content.Context
import android.content.SharedPreferences

/** Settings shared by the UI and the notification service. */
object Prefs {

    val resLabels = listOf("720 x 1632 (native, 16-aligned)", "576 x 1312", "480 x 1088")
    val resW = listOf(720, 576, 480)
    val resH = listOf(1632, 1312, 1088)
    val fpsOptions = listOf(60, 30)
    val orientationLabels = listOf("Auto (match screen at start)", "Portrait", "Landscape")

    fun of(ctx: Context): SharedPreferences =
        ctx.getSharedPreferences("hrecord", Context.MODE_PRIVATE)

    fun loadConfig(ctx: Context): RecorderConfig {
        val p = of(ctx)
        val r = p.getInt("resIndex", 0).coerceIn(0, resLabels.size - 1)
        val f = p.getInt("fpsIndex", 0).coerceIn(0, fpsOptions.size - 1)
        val mbps = p.getFloat("bitrateMbps", 16f).coerceIn(2f, 40f)
        return RecorderConfig(
            width = resW[r],
            height = resH[r],
            fps = fpsOptions[f],
            bitrateKbps = (mbps * 1000f).toInt(),
            gainDb = p.getFloat("gainDb", 0f).coerceIn(-30f, 6f),
            delayMs = p.getInt("delayMs", 15).coerceIn(-2000, 2000),
            outputDir = RecorderConfig.DEFAULT_OUTPUT_DIR,
            orientation = p.getInt("orientation", 0).coerceIn(0, 2),
            monitor = p.getBoolean("monitor", true),
            monitorDb = p.getFloat("monitorDb", 0f).coerceIn(-30f, 0f)
        )
    }
}
