package com.hikkiv.hrecorder

import android.content.Context
import android.content.SharedPreferences

/** Settings shared by the UI and the notification service. */
object Prefs {

    const val RES_CUSTOM = 3
    const val FPS_CUSTOM = 2
    const val ENC_CUSTOM = 2
    const val DEFAULT_CUSTOM_W = 1088
    const val DEFAULT_CUSTOM_H = 2480
    const val DEFAULT_CUSTOM_FPS = 60
    const val MIN_SIZE = 64
    const val MAX_SIZE = 4096
    const val MAX_FPS = 120
    const val MIN_MBPS = 0.5f

    val resLabels = listOf("720 x 1632 (native, 16-aligned)", "576 x 1312", "480 x 1088", "Custom…")
    val resW = listOf(720, 576, 480, 0)
    val resH = listOf(1632, 1312, 1088, 0)
    val fpsLabels = listOf("60 fps", "30 fps", "Custom…")
    val fpsValues = listOf(60, 30, 0)
    val orientationLabels = listOf("Auto (match screen at start)", "Portrait", "Landscape")

    val encLabels = listOf(
        "Gaming (HEVC, CBR, keyframe every 1 s)",
        "Ultra efficient (HEVC, VBR, keyframe every 5 s)",
        "Custom…"
    )
    val codecLabels = listOf("HEVC (H.265)", "H.264 (AVC)")
    val modeLabels = listOf("CBR (constant bitrate)", "VBR (variable, smaller files)")

    class Enc(val codec: Int, val mode: Int, val keySec: Int, val bframes: Boolean)

    /** Turns the encoder profile choice (plus the custom values) into the final settings. */
    fun resolveEnc(profile: Int, codec: Int, mode: Int, keySec: Int, bframes: Boolean): Enc =
        when (profile) {
            0 -> Enc(0, 0, 1, false)
            1 -> Enc(0, 1, 5, false)
            else -> Enc(codec.coerceIn(0, 1), mode.coerceIn(0, 1), keySec.coerceIn(1, 30), bframes)
        }

    /** Rounds to the nearest multiple of 16 and keeps the result in a sane range. */
    fun alignSize(v: Int): Int = (((v + 8) / 16) * 16).coerceIn(MIN_SIZE, MAX_SIZE)

    fun clampFps(v: Int): Int = v.coerceIn(1, MAX_FPS)

    fun of(ctx: Context): SharedPreferences =
        ctx.getSharedPreferences("hrecord", Context.MODE_PRIVATE)

    fun loadConfig(ctx: Context): RecorderConfig {
        val p = of(ctx)
        val r = p.getInt("resIndex", 0).coerceIn(0, resLabels.size - 1)
        val f = p.getInt("fpsIndex", 0).coerceIn(0, fpsLabels.size - 1)
        val mbps = p.getFloat("bitrateMbps", 16f).coerceIn(MIN_MBPS, 40f)
        val w = if (r == RES_CUSTOM) alignSize(p.getInt("customW", DEFAULT_CUSTOM_W)) else resW[r]
        val h = if (r == RES_CUSTOM) alignSize(p.getInt("customH", DEFAULT_CUSTOM_H)) else resH[r]
        val fps = if (f == FPS_CUSTOM) clampFps(p.getInt("customFps", DEFAULT_CUSTOM_FPS)) else fpsValues[f]
        val enc = resolveEnc(
            p.getInt("encIndex", 0).coerceIn(0, encLabels.size - 1),
            p.getInt("codec", 0), p.getInt("bmode", 0), p.getInt("keySec", 1),
            p.getBoolean("bframes", false)
        )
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
            monitorDb = p.getFloat("monitorDb", 0f).coerceIn(-30f, 0f),
            codec = enc.codec,
            bitrateMode = enc.mode,
            keyframeSec = enc.keySec,
            bframes = enc.bframes,
            fragment = p.getBoolean("fragment", false),
            audio = p.getBoolean("audio", true)
        )
    }
}
