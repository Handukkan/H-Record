package com.hikkiv.hrecorder

import android.media.MediaCodec
import android.media.MediaFormat
import android.media.MediaMuxer
import java.io.File
import java.nio.ByteBuffer

/**
 * Thread-safe wrapper around MediaMuxer. The muxer starts once all expected
 * tracks have been added (1 for video only, 2 once audio is added in Step 4).
 */
class MuxerSink(private val path: String, private val expectedTracks: Int) {

    private val muxer = MediaMuxer(path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
    private var added = 0
    private var started = false
    private var finished = false

    @Synchronized
    fun addTrack(format: MediaFormat): Int {
        val index = muxer.addTrack(format)
        added++
        if (added == expectedTracks) {
            muxer.start()
            started = true
        }
        return index
    }

    @Synchronized
    fun write(track: Int, buffer: ByteBuffer, info: MediaCodec.BufferInfo) {
        if (started && !finished) {
            muxer.writeSampleData(track, buffer, info)
        }
    }

    @Synchronized
    fun stop() {
        if (finished) return
        finished = true
        var ok = false
        try {
            if (started) {
                muxer.stop()
                ok = true
            }
        } catch (_: Exception) {
        }
        try {
            muxer.release()
        } catch (_: Exception) {
        }
        if (!ok) {
            try {
                File(path).delete()
            } catch (_: Exception) {
            }
        }
    }
}
