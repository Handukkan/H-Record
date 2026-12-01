package com.hikkiv.hrecorder

import android.media.MediaCodec
import android.media.MediaFormat
import android.media.MediaMuxer
import java.io.File
import java.nio.ByteBuffer

/**
 * Thread-safe MediaMuxer wrapper. Samples that arrive before all expected tracks
 * are added are queued and flushed when the muxer starts.
 */
class MuxerSink(private val path: String, expectedTracks: Int) {

    private class Pending(val track: Int, val data: ByteArray, val pts: Long, val flags: Int)

    private val muxer = MediaMuxer(path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
    private var expected = expectedTracks
    private var added = 0
    private var started = false
    private var finished = false
    private var audioDropped = false
    private val pending = ArrayList<Pending>()
    private var pendingBytes = 0

    @Synchronized
    fun addTrack(format: MediaFormat): Int {
        if (started || finished) return -1
        val index = muxer.addTrack(format)
        added++
        maybeStart()
        return index
    }

    /** Called when audio cannot deliver a track; the file then becomes video-only. */
    @Synchronized
    fun dropAudioTrack() {
        if (audioDropped || started || finished) return
        audioDropped = true
        if (expected > 1) expected--
        maybeStart()
    }

    private fun maybeStart() {
        if (started || finished) return
        if (expected > 0 && added >= expected) {
            muxer.start()
            started = true
            for (p in pending) {
                writeNow(p.track, ByteBuffer.wrap(p.data), p.pts, p.flags, p.data.size)
            }
            pending.clear()
            pendingBytes = 0
        }
    }

    private fun writeNow(track: Int, data: ByteBuffer, pts: Long, flags: Int, size: Int) {
        try {
            val info = MediaCodec.BufferInfo()
            info.set(0, size, pts, flags)
            muxer.writeSampleData(track, data, info)
        } catch (_: Exception) {
        }
    }

    @Synchronized
    fun write(track: Int, buffer: ByteBuffer, info: MediaCodec.BufferInfo) {
        if (finished || track < 0) return
        if (started) {
            try {
                muxer.writeSampleData(track, buffer, info)
            } catch (_: Exception) {
            }
        } else if (pendingBytes < 24_000_000) {
            val dup = buffer.duplicate()
            dup.limit(info.offset + info.size)
            dup.position(info.offset)
            val bytes = ByteArray(info.size)
            dup.get(bytes)
            pending.add(Pending(track, bytes, info.presentationTimeUs, info.flags))
            pendingBytes += bytes.size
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
