package com.hikkiv.hrecorder

import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTimestamp
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.Process
import java.nio.ByteOrder
import java.util.Locale
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

/**
 * Root submix capture -> optional gain -> AAC-LC 256 kbps -> MuxerSink.
 * PTS = originUs + totalFrames * 1e6 / sampleRate, where originUs is the first captured
 * sample's time on the video clock plus the user delay offset.
 */
class AudioEngine(
    private val config: RecorderConfig,
    private val log: (String) -> Unit
) {

    companion object {
        const val SAMPLE_RATE = 48000
        const val CHANNELS = 2
        const val BITRATE = 256_000
        private const val SOURCE_REMOTE_SUBMIX = 8
        private const val CHUNK_FRAMES = 1024
    }

    private var record: AudioRecord? = null
    private var encoder: MediaCodec? = null
    private var useFloat = true
    private var thread: Thread? = null
    private var sink: MuxerSink? = null
    private var stopped = false
    private var monitor: MonitorOutput? = null

    @Volatile private var running = false
    @Volatile private var audioTrack = -1
    @Volatile private var framesQueued = 0L
    @Volatile private var clipped = 0L

    private val linearGain = 10.0.pow(config.gainDb / 20.0).toFloat()
    private val offsetUs = config.delayMs * 1000L

    private var originUs = 0L
    private var totalFrames = 0L

    private val meterLock = Any()
    private var peak = 0f

    /** Creates the submix AudioRecord and the AAC encoder. Returns null on success. */
    fun open(): String? {
        var lastError = "unknown"
        for (float in listOf(true, false)) {
            try {
                val enc = if (float) AudioFormat.ENCODING_PCM_FLOAT else AudioFormat.ENCODING_PCM_16BIT
                val bytes = if (float) 4 else 2
                val minBuf = AudioRecord.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_IN_STEREO, enc)
                if (minBuf <= 0) throw RuntimeException("getMinBufferSize=$minBuf")
                val bufSize = max(minBuf * 4, CHUNK_FRAMES * CHANNELS * bytes * 8)
                val rec = AudioRecord.Builder()
                    .setAudioSource(SOURCE_REMOTE_SUBMIX)
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setEncoding(enc)
                            .setSampleRate(SAMPLE_RATE)
                            .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
                            .build()
                    )
                    .setBufferSizeInBytes(bufSize)
                    .build()
                if (rec.state != AudioRecord.STATE_INITIALIZED) {
                    rec.release()
                    throw RuntimeException("AudioRecord not initialized")
                }
                record = rec
                useFloat = float
                log("audio: REMOTE_SUBMIX ${if (float) "PCM_FLOAT" else "PCM_16BIT"} 48000 stereo, buffer=$bufSize")
                break
            } catch (t: Throwable) {
                lastError = t.javaClass.simpleName + ": " + t.message
                log("audio: ${if (float) "float" else "16-bit"} submix open failed: $lastError")
            }
        }
        if (record == null) return "Submix capture failed: $lastError"

        try {
            val fmt = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, SAMPLE_RATE, CHANNELS)
            fmt.setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            fmt.setInteger(MediaFormat.KEY_BIT_RATE, BITRATE)
            fmt.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384)
            val enc = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
            enc.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            encoder = enc
            log("audio: AAC encoder ${enc.name} $BITRATE bps, gain=${config.gainDb} dB, offset=${config.delayMs} ms")
        } catch (t: Throwable) {
            try { record?.release() } catch (_: Throwable) {}
            record = null
            return "AAC encoder failed: ${t.message}"
        }

        // Optional live monitor (speaker / headphones). Failure here never affects the recording.
        if (config.monitor) {
            val m = MonitorOutput(log, config.monitorDb)
            if (m.open()) monitor = m
        }
        return null
    }

    /** Starts capture. [videoStartNs] returns the video clock origin (System.nanoTime) or 0 if unknown. */
    fun start(muxSink: MuxerSink, videoStartNs: () -> Long): String? {
        val rec = record ?: return "audio not opened"
        val enc = encoder ?: return "audio not opened"
        sink = muxSink
        try {
            enc.start()
        } catch (t: Throwable) {
            return "AAC start failed: ${t.message}"
        }
        try {
            rec.startRecording()
        } catch (t: Throwable) {
            return "startRecording failed: ${t.message}"
        }
        if (rec.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
            return "AudioRecord refused to start (recordingState=${rec.recordingState})"
        }
        running = true
        thread = Thread({ loop(rec, enc, videoStartNs) }, "hrec-audio").also { it.start() }
        return null
    }

    fun hasTrack(): Boolean = audioTrack >= 0

    fun stop() {
        if (stopped) return
        stopped = true
        running = false
        try { thread?.join(4000) } catch (_: InterruptedException) {}
        try { monitor?.close() } catch (_: Throwable) {}
        try { record?.stop() } catch (_: Throwable) {}
        try { record?.release() } catch (_: Throwable) {}
        try { encoder?.stop() } catch (_: Throwable) {}
        try { encoder?.release() } catch (_: Throwable) {}
        log("audio stopped: frames=$framesQueued clipped=$clipped")
    }

    fun statusLine(): String {
        val p: Float
        synchronized(meterLock) {
            p = peak
            peak = 0f
        }
        val db = if (p <= 0f) "silent" else String.format(Locale.US, "%.1f dBFS", 20.0 * log10(p.toDouble()))
        return String.format(
            Locale.US, "audio AAC %d kbps | peak %s | clipped %d%s\n%s",
            BITRATE / 1000, db, clipped, if (audioTrack >= 0) "" else " | waiting",
            monitor?.status() ?: "monitor off"
        )
    }

    // ------------------------------------------------------------------ loop

    private fun loop(rec: AudioRecord, enc: MediaCodec, videoStartNs: () -> Long) {
        try {
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        } catch (_: Throwable) {
        }
        val floats = FloatArray(CHUNK_FRAMES * CHANNELS)
        val shorts = ShortArray(CHUNK_FRAMES * CHANNELS)
        val pcm = ShortArray(CHUNK_FRAMES * CHANNELS)
        val info = MediaCodec.BufferInfo()
        var first = true
        var skipFrames = 0L

        try {
            while (running) {
                val n = if (useFloat) {
                    rec.read(floats, 0, floats.size, AudioRecord.READ_BLOCKING)
                } else {
                    rec.read(shorts, 0, shorts.size, AudioRecord.READ_BLOCKING)
                }
                if (n < 0) {
                    log("audio: read error $n")
                    break
                }
                if (n == 0) continue
                if (!useFloat) {
                    for (i in 0 until n) floats[i] = shorts[i] / 32768f
                }

                // Live monitor gets the raw samples (before the recording gain) and never blocks.
                monitor?.let {
                    it.write(floats, n)
                    it.maintain()
                }

                if (first) {
                    first = false
                    skipFrames = computeOrigin(rec, n / CHANNELS, videoStartNs)
                }

                // gain, metering, float -> 16-bit
                var chunkPeak = 0f
                var clip = 0L
                for (i in 0 until n) {
                    var v = floats[i] * linearGain
                    val a = abs(v)
                    if (a > chunkPeak) chunkPeak = a
                    if (a >= 1f) {
                        clip++
                        v = if (v > 0f) 1f else -1f
                    }
                    pcm[i] = (v * 32767f).toInt().toShort()
                }
                synchronized(meterLock) { if (chunkPeak > peak) peak = chunkPeak }
                if (clip > 0) clipped += clip

                var startSample = 0
                if (skipFrames > 0) {
                    val s = min(skipFrames, (n / CHANNELS).toLong())
                    skipFrames -= s
                    startSample = (s * CHANNELS).toInt()
                }
                if (startSample < n) queuePcm(enc, pcm, startSample, n, info)
            }

            // finish: end-of-stream and flush
            var idx = -1
            var tries = 0
            while (idx < 0 && tries < 20) {
                idx = enc.dequeueInputBuffer(50_000)
                if (idx < 0) drain(enc, info)
                tries++
            }
            if (idx >= 0) {
                val pts = originUs + totalFrames * 1_000_000L / SAMPLE_RATE
                enc.queueInputBuffer(idx, 0, 0, pts, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                val deadline = System.nanoTime() + 2_000_000_000L
                while (System.nanoTime() < deadline) {
                    if (drain(enc, info)) break
                    try { Thread.sleep(5) } catch (_: InterruptedException) { break }
                }
            }
        } catch (t: Throwable) {
            log("audio loop error: " + t.stackTraceToString())
        } finally {
            if (audioTrack < 0) {
                log("audio: no track was produced, file will be video-only")
                sink?.dropAudioTrack()
            }
        }
    }

    /** Sets originUs from the first captured sample time. Returns frames to skip (if origin < 0). */
    private fun computeOrigin(rec: AudioRecord, framesRead: Int, videoStartNs: () -> Long): Long {
        val nowNs = System.nanoTime()
        var firstFrameNs = nowNs - framesRead * 1_000_000_000L / SAMPLE_RATE
        var method = "estimate"
        try {
            val ts = AudioTimestamp()
            if (rec.getTimestamp(ts, AudioTimestamp.TIMEBASE_MONOTONIC) == AudioRecord.SUCCESS) {
                val fromTs = ts.nanoTime - ts.framePosition * 1_000_000_000L / SAMPLE_RATE
                log("audio: timestamp-derived start vs estimate differ by ${(fromTs - firstFrameNs) / 1_000_000} ms")
                if (abs(fromTs - firstFrameNs) < 500_000_000L) {
                    firstFrameNs = fromTs
                    method = "timestamp"
                } else {
                    log("audio: timestamp rejected (off by ${(fromTs - firstFrameNs) / 1_000_000} ms)")
                }
            }
        } catch (_: Throwable) {
        }
        var vs = videoStartNs()
        var tries = 0
        while (vs == 0L && tries < 100) {
            try { Thread.sleep(10) } catch (_: InterruptedException) { break }
            vs = videoStartNs()
            tries++
        }
        if (vs == 0L) vs = firstFrameNs

        var origin = (firstFrameNs - vs) / 1000L + offsetUs
        var skip = 0L
        if (origin < 0) {
            skip = (-origin * SAMPLE_RATE + 999_999L) / 1_000_000L
            origin += skip * 1_000_000L / SAMPLE_RATE
        }
        originUs = origin
        log("audio: origin=${origin} us via $method (first sample ${(firstFrameNs - vs) / 1_000_000} ms after video start, offset ${config.delayMs} ms, skipped $skip frames)")
        return skip
    }

    private fun queuePcm(enc: MediaCodec, pcm: ShortArray, startSample: Int, endSample: Int, info: MediaCodec.BufferInfo) {
        var pos = startSample
        var fails = 0
        while (pos < endSample) {
            val idx = enc.dequeueInputBuffer(20_000)
            if (idx < 0) {
                drain(enc, info)
                if (++fails > 200) {
                    log("audio: encoder input stalled")
                    return
                }
                continue
            }
            val buf = enc.getInputBuffer(idx) ?: return
            buf.clear()
            buf.order(ByteOrder.nativeOrder())
            val maxSamples = (buf.capacity() / 2) / CHANNELS * CHANNELS
            val count = min(endSample - pos, maxSamples)
            buf.asShortBuffer().put(pcm, pos, count)
            val ptsUs = originUs + totalFrames * 1_000_000L / SAMPLE_RATE
            enc.queueInputBuffer(idx, 0, count * 2, ptsUs, 0)
            val frames = (count / CHANNELS).toLong()
            totalFrames += frames
            framesQueued = totalFrames
            pos += count
            drain(enc, info)
        }
    }

    /** Pulls all available encoder output. Returns true when end-of-stream was seen. */
    private fun drain(enc: MediaCodec, info: MediaCodec.BufferInfo): Boolean {
        while (true) {
            val i = enc.dequeueOutputBuffer(info, 0)
            if (i == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                audioTrack = sink?.addTrack(enc.outputFormat) ?: -1
                log("audio track added: ${enc.outputFormat}")
            } else if (i >= 0) {
                val out = enc.getOutputBuffer(i)
                val isConfig = (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                if (out != null && info.size > 0 && !isConfig && audioTrack >= 0) {
                    out.position(info.offset)
                    out.limit(info.offset + info.size)
                    sink?.write(audioTrack, out, info)
                }
                enc.releaseOutputBuffer(i, false)
                if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) return true
            } else {
                return false
            }
        }
    }
}
