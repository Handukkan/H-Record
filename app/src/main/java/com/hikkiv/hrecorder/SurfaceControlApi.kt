package com.hikkiv.hrecorder

import android.graphics.Rect
import android.os.IBinder
import android.view.Surface

/** Reflection wrapper for the hidden SurfaceControl display APIs (Android 12). */
object SurfaceControlApi {

    data class DisplayState(val width: Int, val height: Int, val layerStack: Int)

    private val intType: Class<*> = Int::class.javaPrimitiveType!!
    private val boolType: Class<*> = Boolean::class.javaPrimitiveType!!
    private val scClass: Class<*> by lazy { Class.forName("android.view.SurfaceControl") }

    /** Current logical (rotation-aware) size of the main display. */
    fun readDisplayState(): DisplayState {
        try {
            val dmgClass = Class.forName("android.hardware.display.DisplayManagerGlobal")
            val dmg = dmgClass.getMethod("getInstance").invoke(null)
            val info = dmgClass.getMethod("getDisplayInfo", intType).invoke(dmg, 0)
            if (info != null) {
                val c = info.javaClass
                val w = c.getField("logicalWidth").getInt(info)
                val h = c.getField("logicalHeight").getInt(info)
                val ls = c.getField("layerStack").getInt(info)
                if (w > 0 && h > 0) return DisplayState(w, h, ls)
            }
        } catch (_: Throwable) {
        }
        return fallbackDisplayState()
    }

    private fun fallbackDisplayState(): DisplayState {
        try {
            val p = ProcessBuilder("sh", "-c", "wm size").redirectErrorStream(true).start()
            val text = p.inputStream.bufferedReader().readText()
            p.waitFor()
            val matches = Regex("(\\d+)x(\\d+)").findAll(text).toList()
            if (matches.isNotEmpty()) {
                val m = matches.last()
                return DisplayState(m.groupValues[1].toInt(), m.groupValues[2].toInt(), 0)
            }
        } catch (_: Throwable) {
        }
        return DisplayState(720, 1640, 0)
    }

    fun createDisplay(): IBinder {
        val m = scClass.getMethod("createDisplay", String::class.java, boolType)
        return try {
            m.invoke(null, "hrecord", true) as IBinder
        } catch (_: Throwable) {
            m.invoke(null, "hrecord", false) as IBinder
        }
    }

    /**
     * Mirrors the display content (contentW x contentH) into [surface], scaled to
     * [outW] x [outH]. Nearly identical aspect ratios are cropped, others letterboxed.
     */
    fun configure(
        token: IBinder,
        surface: Surface,
        layerStack: Int,
        contentW: Int,
        contentH: Int,
        outW: Int,
        outH: Int
    ) {
        val scaleFit = minOf(outW.toFloat() / contentW, outH.toFloat() / contentH)
        val scaleFill = maxOf(outW.toFloat() / contentW, outH.toFloat() / contentH)
        val scale = if (scaleFill / scaleFit < 1.03f) scaleFill else scaleFit
        val dw = Math.round(contentW * scale)
        val dh = Math.round(contentH * scale)
        val left = (outW - dw) / 2
        val top = (outH - dh) / 2
        val displayRect = Rect(left, top, left + dw, top + dh)
        val contentRect = Rect(0, 0, contentW, contentH)

        val open = scClass.getMethod("openTransaction")
        val close = scClass.getMethod("closeTransaction")
        val setSurface = scClass.getMethod("setDisplaySurface", IBinder::class.java, Surface::class.java)
        val setProjection = scClass.getMethod(
            "setDisplayProjection", IBinder::class.java, intType, Rect::class.java, Rect::class.java
        )
        val setLayerStack = scClass.getMethod("setDisplayLayerStack", IBinder::class.java, intType)

        open.invoke(null)
        try {
            setSurface.invoke(null, token, surface)
            setProjection.invoke(null, token, 0, contentRect, displayRect)
            setLayerStack.invoke(null, token, layerStack)
        } finally {
            close.invoke(null)
        }
    }

    fun destroyDisplay(token: IBinder) {
        try {
            scClass.getMethod("destroyDisplay", IBinder::class.java).invoke(null, token)
        } catch (_: Throwable) {
        }
    }
}
