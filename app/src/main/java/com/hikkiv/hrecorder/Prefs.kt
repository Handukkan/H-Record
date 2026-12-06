package com.hikkiv.hrecorder

import android.content.Context
import android.content.SharedPreferences

/** Settings shared by the UI and the notification service. */
object Prefs {

    const val RES_CUSTOM = 3
    const val FPS_CUSTOM = 2
    const val DEFAULT_CUSTOM_W = 1088
    const val DEFAULT_CUSTOM_H = 2480
    const val DEFAULT_CUSTOM_FPS = 60
    const val MIN_SIZE = 64
    const val MAX_SIZE = 4096
    const val MAX_FPS = 120

    val resLabels = listOf("720 x 1632 (native, 16-aligned)", "576 x 1312", "480 x 1088", "Custom…")
    val resW = listOf(720, 576, 480, 0)
    val resH = listOf(1632, 1312, 1088, 0)
    val fpsLabels = listOf("60 fps", "30 fps", "Custom…")
    val fpsValues = listOf(60, 30, 0)
    val orientationLabels = listOf("Auto (match screen at start)", "Portrait", "Landscape")

    /** Rounds to the nearest multiple of 16 and keeps the result in a sane range. */
    fun alignSize(v: Int): Int = (((v + 8) / 16) * 16).coerceIn(MIN_SIZE, MAX_SIZE)

    fun clampFps(v: Int): Int = v.coerceIn(1, MAX_FPS)

    fun of(ctx: Context): SharedPreferences =
        ctx.getSharedPreferences("hrecord", Context.MODE_PRIVATE)

    fun loadConfig(ctx: Context): RecorderConfig {
        val p = of(ctx)
        val r = p.getInt("resIndex", 0).coerceIn(0, resLabels.size - 1)
        val f = p.getInt("fpsIndex", 0).coerceIn(0, fpsLabels.size - 1)
        val mbps = p.getFloat("bitrateMbps", 16f).coerceIn(2f, 40f)
        val w = if (r == RES_CUSTOM) alignSize(p.getInt("customW", DEFAULT_CUSTOM_W)) else resW[r]
        val h = if (r == RES_CUSTOM) alignSize(p.getInt("customH", DEFAULT_CUSTOM_H)) else resH[r]
        val fps = if (f == FPS_CUSTOM) clampFps(p.getInt("customFps", DEFAULT_CUSTOM_FPS)) else fpsValues[f]
        return RecorderConfig(
            width = w,
            height = h,
            fps = fps,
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
