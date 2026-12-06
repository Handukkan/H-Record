package com.hikkiv.hrecorder

import android.media.MediaCodec
import android.media.MediaFormat
import android.media.MediaMuxer
import java.io.File
import java.nio.ByteBuffer

/**
 * Thread-safe output for all tracks. Samples that arrive before every expected track exists are
 * queued and flushed when writing starts.
 *
 * With [wantFragmented] the file is written as crash-safe fragmented MP4. If anything about the
 * setup contradicts that (unsupported codec profile, missing codec config, ...), the fragmented
 * attempt is aborted before anything is written and a normal MP4 is produced instead.
 */
class MuxerSink(
    private val path: String,
    expectedTracks: Int,
    private val wantFragmented: Boolean = false,
    private val log: (String) -> Unit = {}
) {

    private interface Backend {
        fun write(track: Int, buffer: ByteBuffer, info: MediaCodec.BufferInfo)

        /** Returns false when the file is unusable and should be deleted. */
        fun finish(): Boolean
    }

    private class MuxerBackend(path: String, formats: List<MediaFormat>) : Backend {
        private val muxer = MediaMuxer(path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)

        init {
            for (f in formats) muxer.addTrack(f)
            muxer.start()
        }

        override fun write(track: Int, buffer: ByteBuffer, info: MediaCodec.BufferInfo) {
            try {
                muxer.writeSampleData(track, buffer, info)
            } catch (_: Exception) {
            }
        }

        override fun finish(): Boolean {
            var ok = false
            try {
                muxer.stop()
                ok = true
            } catch (_: Exception) {
            }
            try {
                muxer.release()
            } catch (_: Exception) {
            }
            return ok
        }
    }

    private class FragBackend(private val w: Fmp4Writer, private val log: (String) -> Unit) : Backend {
        private var failed = false

        override fun write(track: Int, buffer: ByteBuffer, info: MediaCodec.BufferInfo) {
            if (failed) return
            try {
                val d = buffer.duplicate()
                d.position(info.offset)
                d.limit(info.offset + info.size)
                val bytes = ByteArray(info.size)
                d.get(bytes)
                w.write(
                    track, bytes, info.presentationTimeUs,
                    (info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0
                )
            } catch (t: Throwable) {
                failed = true
                log("fragment writer error, no more data written: ${t.message}")
            }
        }

        override fun finish(): Boolean {
            if (!w.finish()) log("fragment finalize reported errors; file kept, playable up to the last fragment")
            return true
        }
    }

    private class Pending(val track: Int, val data: ByteArray, val pts: Long, val flags: Int)

    private val formats = ArrayList<MediaFormat>()
    private var expected = expectedTracks
    private var started = false
    private var finished = false
    private var audioDropped = false
    private var backend: Backend? = null
    private val pending = ArrayList<Pending>()
    private var pendingBytes = 0

    /** True when the file is really being written as fragmented MP4. */
    @Volatile
    var fragmented = false
        private set

    @Synchronized
    fun addTrack(format: MediaFormat): Int {
        if (started || finished) return -1
        formats.add(format)
        val index = formats.size - 1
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
        if (expected > 0 && formats.size >= expected) {
            val b = createBackend()
            if (b == null) {
                finished = true
                pending.clear()
                pendingBytes = 0
                return
            }
            backend = b
            started = true
            for (p in pending) {
                val info = MediaCodec.BufferInfo()
                info.set(0, p.data.size, p.pts, p.flags)
                b.write(p.track, ByteBuffer.wrap(p.data), info)
            }
            pending.clear()
            pendingBytes = 0
        }
    }

    private fun createBackend(): Backend? {
        if (wantFragmented) {
            var w: Fmp4Writer? = null
            try {
                val fw = Fmp4Writer(path)
                w = fw
                fw.start(formats.map { specOf(it) })
                fragmented = true
                log("crash-safe fragmented MP4 enabled")
                return FragBackend(fw, log)
            } catch (t: Throwable) {
                log("fragment aborted: ${t.message}; writing a normal MP4 instead")
                try {
                    w?.discard()
                } catch (_: Throwable) {
                }
                try {
                    File(path).delete()
                } catch (_: Throwable) {
                }
            }
        }
        return try {
            MuxerBackend(path, formats)
        } catch (t: Throwable) {
            log("MediaMuxer failed: ${t.message}")
            null
        }
    }

    private fun specOf(f: MediaFormat): Fmp4Writer.Spec {
        val mime = f.getString(MediaFormat.KEY_MIME)
            ?: throw IllegalArgumentException("track has no mime type")
        val csd = ArrayList<ByteArray>()
        for (key in listOf("csd-0", "csd-1")) {
            val bb = f.getByteBuffer(key) ?: continue
            val d = bb.duplicate()
            val a = ByteArray(d.remaining())
            d.get(a)
            csd.add(a)
        }
        return when (mime) {
            "video/hevc" -> Fmp4Writer.Spec(
                Fmp4Writer.HEVC,
                width = f.getInteger(MediaFormat.KEY_WIDTH),
                height = f.getInteger(MediaFormat.KEY_HEIGHT),
                csd = csd
            )
            "video/avc" -> Fmp4Writer.Spec(
                Fmp4Writer.AVC,
                width = f.getInteger(MediaFormat.KEY_WIDTH),
                height = f.getInteger(MediaFormat.KEY_HEIGHT),
                csd = csd
            )
            "audio/mp4a-latm" -> Fmp4Writer.Spec(
                Fmp4Writer.AAC,
                sampleRate = f.getInteger(MediaFormat.KEY_SAMPLE_RATE),
                channels = f.getInteger(MediaFormat.KEY_CHANNEL_COUNT),
                csd = csd
            )
            else -> throw IllegalArgumentException("unsupported codec $mime")
        }
    }

    @Synchronized
    fun write(track: Int, buffer: ByteBuffer, info: MediaCodec.BufferInfo) {
        if (finished || track < 0) return
        val b = backend
        if (started && b != null) {
            b.write(track, buffer, info)
        } else if (!started && pendingBytes < 24_000_000) {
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
        val ok = backend?.finish() ?: false
        if (!ok) {
            try {
                File(path).delete()
            } catch (_: Exception) {
            }
        }
    }
}
