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
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

/**
 * Root submix capture -> queue -> optional gain -> AAC-LC 256 kbps -> MuxerSink.
 *
 * Two threads: the reader does nothing but AudioRecord.read (so the submix pipe is always
 * drained at real-time speed), the encoder thread does gain, metering and AAC.
 * PTS = originUs + totalFrames * 1e6 / sampleRate. If the encoder ever falls behind far enough
 * to overflow the queue, the lost span is replaced by silence so audio stays in sync.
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
        private const val QUEUE_CHUNKS = 512
    }

    private class Chunk(
        val data: FloatArray,
        val n: Int,
        val gapFrames: Int,
        val firstFrameNs: Long
    )

    private var record: AudioRecord? = null
    private var encoder: MediaCodec? = null
    private var useFloat = true
    private var readThread: Thread? = null
    private var encodeThread: Thread? = null
    private var sink: MuxerSink? = null
    private var stopped = false
    private var monitor: MonitorOutput? = null

    private val free = ArrayBlockingQueue<FloatArray>(QUEUE_CHUNKS)
    private val filled = ArrayBlockingQueue<Chunk>(QUEUE_CHUNKS)

    @Volatile private var running = false
    @Volatile private var readerDone = false
    @Volatile private var audioTrack = -1
    @Volatile private var framesQueued = 0L
    @Volatile private var clipped = 0L
    @Volatile private var droppedFrames = 0L
    @Volatile private var maxIntervalMs = 0L
    @Volatile private var originMethod = "estimate"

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
                // About 0.5 s of audio, so short scheduling hiccups never overflow the submix pipe.
                val bufSize = max(minBuf * 8, SAMPLE_RATE / 2 * CHANNELS * bytes)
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
        free.clear()
        filled.clear()
        for (i in 0 until QUEUE_CHUNKS) free.offer(FloatArray(CHUNK_FRAMES * CHANNELS))
        running = true
        readerDone = false
        encodeThread = Thread({ encodeLoop(enc, videoStartNs) }, "hrec-aenc").also { it.start() }
        readThread = Thread({ readLoop(rec) }, "hrec-aread").also { it.start() }
        return null
    }

    fun hasTrack(): Boolean = audioTrack >= 0

    fun stop() {
        if (stopped) return
        stopped = true
        running = false
        try { readThread?.join(1500) } catch (_: InterruptedException) {}
        if (readThread?.isAlive == true) {
            // A blocked read is released by stopping the record.
            try { record?.stop() } catch (_: Throwable) {}
            try { readThread?.join(2500) } catch (_: InterruptedException) {}
        }
        try { encodeThread?.join(6000) } catch (_: InterruptedException) {}
        try { monitor?.close() } catch (_: Throwable) {}
        try { record?.stop() } catch (_: Throwable) {}
        try { record?.release() } catch (_: Throwable) {}
        try { encoder?.stop() } catch (_: Throwable) {}
        try { encoder?.release() } catch (_: Throwable) {}
        log("audio stopped: frames=$framesQueued clipped=$clipped dropped=${droppedFrames * 1000L / SAMPLE_RATE} ms")
    }

    fun statusLine(): String {
        val p: Float
        synchronized(meterLock) {
            p = peak
            peak = 0f
        }
        val readMax = maxIntervalMs
        maxIntervalMs = 0L
        val db = if (p <= 0f) "silent" else String.format(Locale.US, "%.1f dBFS", 20.0 * log10(p.toDouble()))
        return String.format(
            Locale.US,
            "audio AAC %d kbps | peak %s | clipped %d%s\nread max %d ms | queue %d | dropped %d ms\n%s",
            BITRATE / 1000, db, clipped, if (audioTrack >= 0) "" else " | waiting",
            readMax, filled.size, droppedFrames * 1000L / SAMPLE_RATE,
            monitor?.status() ?: "monitor off"
        )
    }

    // ---------------------------------------------------------------- reader

    /** Only reads and hands off. Never encodes, never waits on the encoder. */
    private fun readLoop(rec: AudioRecord) {
        try {
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        } catch (_: Throwable) {
        }
        val scratch = FloatArray(CHUNK_FRAMES * CHANNELS)
        val shorts = ShortArray(CHUNK_FRAMES * CHANNELS)
        var first = true
        var pendingGap = 0
        var lastNs = 0L

        try {
            while (running) {
                val pooled = free.poll()
                val target = pooled ?: scratch
                val n = if (useFloat) {
                    rec.read(target, 0, target.size, AudioRecord.READ_BLOCKING)
                } else {
                    val r = rec.read(shorts, 0, shorts.size, AudioRecord.READ_BLOCKING)
                    if (r > 0) for (i in 0 until r) target[i] = shorts[i] / 32768f
                    r
                }
                val nowNs = System.nanoTime()
                if (n < 0) {
                    log("audio: read error $n")
                    if (pooled != null) free.offer(pooled)
                    break
                }
                if (n == 0) {
                    if (pooled != null) free.offer(pooled)
                    continue
                }
                if (lastNs != 0L) {
                    val ms = (nowNs - lastNs) / 1_000_000L
                    if (ms > maxIntervalMs) maxIntervalMs = ms
                }
                lastNs = nowNs

                // Live monitor gets the raw samples (before the recording gain). feed() never blocks.
                monitor?.feed(target, n)

                var firstNs = 0L
                if (first) {
                    first = false
                    firstNs = estimateFirstFrameNs(rec, n / CHANNELS, nowNs)
                }

                val frames = n / CHANNELS
                if (pooled == null) {
                    pendingGap += frames
                    droppedFrames += frames
                    continue
                }
                if (filled.offer(Chunk(pooled, n, pendingGap, firstNs))) {
                    pendingGap = 0
                } else {
                    free.offer(pooled)
                    pendingGap += frames
                    droppedFrames += frames
                }
            }
        } catch (t: Throwable) {
            log("audio read loop error: " + t.stackTraceToString())
        } finally {
            readerDone = true
        }
    }

    /** Capture time of the first sample on the System.nanoTime clock. */
    private fun estimateFirstFrameNs(rec: AudioRecord, framesRead: Int, nowNs: Long): Long {
        var firstFrameNs = nowNs - framesRead * 1_000_000_000L / SAMPLE_RATE
        originMethod = "estimate"
        try {
            val ts = AudioTimestamp()
            if (rec.getTimestamp(ts, AudioTimestamp.TIMEBASE_MONOTONIC) == AudioRecord.SUCCESS) {
                val fromTs = ts.nanoTime - ts.framePosition * 1_000_000_000L / SAMPLE_RATE
                log("audio: timestamp-derived start vs estimate differ by ${(fromTs - firstFrameNs) / 1_000_000} ms")
                if (abs(fromTs - firstFrameNs) < 500_000_000L) {
                    firstFrameNs = fromTs
                    originMethod = "timestamp"
                } else {
                    log("audio: timestamp rejected (off by ${(fromTs - firstFrameNs) / 1_000_000} ms)")
                }
            }
        } catch (_: Throwable) {
        }
        return firstFrameNs
    }

    // --------------------------------------------------------------- encoder

    private fun encodeLoop(enc: MediaCodec, videoStartNs: () -> Long) {
        try {
            Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
        } catch (_: Throwable) {
        }
        val pcm = ShortArray(CHUNK_FRAMES * CHANNELS)
        val silence = ShortArray(CHUNK_FRAMES * CHANNELS)
        val info = MediaCodec.BufferInfo()
        var originSet = false
        var skipFrames = 0L

        try {
            while (true) {
                val c = filled.poll(50, TimeUnit.MILLISECONDS)
                if (c == null) {
                    if (readerDone && filled.isEmpty()) break
                    continue
                }

                if (!originSet) {
                    originSet = true
                    skipFrames = computeOrigin(c.firstFrameNs, videoStartNs)
                }
                if (c.gapFrames > 0) {
                    log("audio: overrun, inserting ${c.gapFrames * 1000L / SAMPLE_RATE} ms of silence")
                    queueSilence(enc, silence, c.gapFrames, info)
                }

                val n = c.n
                val floats = c.data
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
                free.offer(floats)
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
            log("audio encode loop error: " + t.stackTraceToString())
        } finally {
            if (audioTrack < 0) {
                log("audio: no track was produced, file will be video-only")
                sink?.dropAudioTrack()
            }
        }
    }

    /** Sets originUs from the first captured sample time. Returns frames to skip (if origin < 0). */
    private fun computeOrigin(firstFrameNsIn: Long, videoStartNs: () -> Long): Long {
        val firstFrameNs = if (firstFrameNsIn != 0L) firstFrameNsIn else System.nanoTime()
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
        log("audio: origin=$origin us via $originMethod (first sample ${(firstFrameNs - vs) / 1_000_000} ms after video start, offset ${config.delayMs} ms, skipped $skip frames)")
        return skip
    }

    private fun queueSilence(enc: MediaCodec, silence: ShortArray, frames: Int, info: MediaCodec.BufferInfo) {
        var left = frames
        while (left > 0) {
            val f = min(left, CHUNK_FRAMES)
            queuePcm(enc, silence, 0, f * CHANNELS, info)
            left -= f
        }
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
