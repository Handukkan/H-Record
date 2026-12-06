package com.hikkiv.hrecorder

import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Minimal fragmented-MP4 writer (HEVC / H.264 / AAC). The index (moov) is written first and
 * every fragment is complete on its own, so a file whose recording died suddenly still plays
 * up to its last finished fragment. start() throws if anything in the codec setup
 * contradicts what this writer supports, so the caller can fall back to a normal MP4.
 */
class Fmp4Writer(private val path: String) {

    companion object {
        const val HEVC = 0
        const val AVC = 1
        const val AAC = 2
    }

    class Spec(
        val kind: Int,
        val width: Int = 0,
        val height: Int = 0,
        val sampleRate: Int = 0,
        val channels: Int = 0,
        val csd: List<ByteArray> = emptyList()
    )

    private class Sample(val data: ByteArray, val dts: Long, val sync: Boolean) {
        var dur = 0L
    }

    private class Trk(val spec: Spec, val id: Int) {
        val video = spec.kind != Fmp4Writer.AAC
        val timescale = if (video) 90000 else spec.sampleRate
        val frag = ArrayList<Sample>()
        var pending: Sample? = null
        var lastTicks = -1L
        var lastDur = 0L
        var fragTicks = 0L
        var endTicks = 0L
    }

    private var raf: RandomAccessFile? = null
    private val tracks = ArrayList<Trk>()
    private var syncer: java.util.concurrent.ScheduledExecutorService? = null
    private var mvhdDurOffset = 0L
    private var mehdDurOffset = 0L
    private var seq = 1
    private var started = false
    private var finished = false

    @Volatile
    var fragmentsWritten = 0L
        private set

    // ------------------------------------------------------------------ start

    fun start(specs: List<Spec>) {
        require(specs.isNotEmpty()) { "no tracks" }
        var nextId = 1
        for (s in specs) {
            val t = Trk(s, nextId++)
            require(t.timescale > 0) { "bad sample rate" }
            tracks.add(t)
        }
        // Every sample entry is built first: this is where unsupported setups are rejected.
        val entries = ArrayList<ByteArray>()
        for (t in tracks) entries.add(mp4SampleEntry(t.spec))

        val ftyp = mp4Box(
            "ftyp",
            mp4Cat(mp4Ascii("isom"), mp4U32(512), mp4Ascii("isom"), mp4Ascii("iso5"), mp4Ascii("iso6"), mp4Ascii("mp41"))
        )
        val mvhd = mvhd(tracks.size + 1)
        val traks = ArrayList<ByteArray>()
        var trakTotal = 0
        for (i in tracks.indices) {
            val tr = trak(tracks[i], entries[i])
            traks.add(tr)
            trakTotal += tr.size
        }
        val mvexParts = ArrayList<ByteArray>()
        mvexParts.add(mp4Full("mehd", 0, 0, mp4U32(0)))
        for (t in tracks) {
            mvexParts.add(mp4Full("trex", 0, 0, mp4Cat(mp4U32(t.id), mp4U32(1), mp4U32(0), mp4U32(0), mp4U32(0))))
        }
        val mvex = mp4Box("mvex", mp4Cat(*mvexParts.toTypedArray()))
        val moovParts = ArrayList<ByteArray>()
        moovParts.add(mvhd)
        moovParts.addAll(traks)
        moovParts.add(mvex)
        val moov = mp4Box("moov", mp4Cat(*moovParts.toTypedArray()))

        mvhdDurOffset = (ftyp.size + 8 + 24).toLong()
        mehdDurOffset = (ftyp.size + 8 + mvhd.size + trakTotal + 8 + 8 + 4).toLong()

        val f = RandomAccessFile(path, "rw")
        f.setLength(0)
        f.write(mp4Cat(ftyp, moov))
        raf = f
        started = true

        // Push data to disk every few seconds without ever blocking the recording threads.
        val ex = Executors.newSingleThreadScheduledExecutor { r ->
            val th = Thread(r, "hrec-fsync")
            th.isDaemon = true
            th
        }
        ex.scheduleWithFixedDelay({
            try {
                raf?.fd?.sync()
            } catch (_: Throwable) {
            }
        }, 5, 5, TimeUnit.SECONDS)
        syncer = ex
    }

    // ------------------------------------------------------------------ write

    @Synchronized
    fun write(track: Int, data: ByteArray, ptsUs: Long, keyFrame: Boolean) {
        if (!started || finished) return
        val t = tracks[track]
        var ticks = (maxOf(ptsUs, 0L) * t.timescale + 500000L) / 1000000L
        if (ticks <= t.lastTicks) ticks = t.lastTicks + 1
        t.lastTicks = ticks
        val payload = if (t.video) toLengthPrefixed(data, t.spec.kind) else data
        if (payload.isEmpty()) return
        val s = Sample(payload, ticks, if (t.video) keyFrame else true)

        val p = t.pending
        if (p != null) {
            p.dur = ticks - p.dts
            t.lastDur = p.dur
            t.frag.add(p)
            t.fragTicks += p.dur
            t.endTicks = ticks
            t.pending = null
        }
        if (t.video) {
            if (s.sync && t.frag.isNotEmpty()) flush(t)
        } else if (t.fragTicks >= t.timescale) {
            flush(t)
        }
        t.pending = s
    }

    private fun flush(t: Trk) {
        if (t.frag.isEmpty()) return
        var payload = 0L
        for (s in t.frag) payload += s.data.size
        val base = t.frag[0].dts
        val sn = seq++
        val measure = moof(t, base, 0, sn)
        val moofBytes = moof(t, base, measure.size + 8, sn)
        val out = ByteBuffer.allocate((moofBytes.size + 8 + payload).toInt())
        out.put(moofBytes)
        out.putInt((8 + payload).toInt())
        out.put(mp4Ascii("mdat"))
        for (s in t.frag) out.put(s.data)
        raf?.write(out.array())
        fragmentsWritten++
        t.frag.clear()
        t.fragTicks = 0
    }

    private fun moof(t: Trk, base: Long, dataOffset: Int, sn: Int): ByteArray {
        val n = t.frag.size
        val run = ByteBuffer.allocate(8 + n * 12)
        run.putInt(n)
        run.putInt(dataOffset)
        for (s in t.frag) {
            run.putInt(s.dur.toInt())
            run.putInt(s.data.size)
            run.putInt(if (s.sync) 0x02000000 else 0x01010000)
        }
        val trun = mp4Full("trun", 0, 0x000701, run.array())
        val tfhd = mp4Full("tfhd", 0, 0x020000, mp4U32(t.id))
        val tfdt = mp4Full("tfdt", 1, 0, mp4U64(base))
        val traf = mp4Box("traf", mp4Cat(tfhd, tfdt, trun))
        val mfhd = mp4Full("mfhd", 0, 0, mp4U32(sn))
        return mp4Box("moof", mp4Cat(mfhd, traf))
    }

    // ----------------------------------------------------------------- finish

    /** Writes the last fragments and the final duration. Returns false if anything failed. */
    @Synchronized
    fun finish(): Boolean {
        if (!started || finished) return false
        finished = true
        var ok = true
        try {
            for (t in tracks) {
                val p = t.pending
                if (p != null) {
                    val d = if (t.lastDur > 0) t.lastDur else if (t.video) 3000L else 1024L
                    p.dur = d
                    t.frag.add(p)
                    t.endTicks = p.dts + d
                    t.pending = null
                }
                flush(t)
            }
            var ms = 0L
            for (t in tracks) ms = maxOf(ms, t.endTicks * 1000L / t.timescale)
            val f = raf
            if (f != null) {
                f.seek(mvhdDurOffset)
                f.write(mp4U32(ms.toInt()))
                f.seek(mehdDurOffset)
                f.write(mp4U32(ms.toInt()))
                f.fd.sync()
            }
        } catch (_: Throwable) {
            ok = false
        }
        syncer?.shutdownNow()
        try {
            raf?.close()
        } catch (_: Throwable) {
        }
        raf = null
        return ok
    }

    @Synchronized
    fun discard() {
        finished = true
        syncer?.shutdownNow()
        try {
            raf?.close()
        } catch (_: Throwable) {
        }
        raf = null
        try {
            File(path).delete()
        } catch (_: Throwable) {
        }
    }

    // -------------------------------------------------------------- init boxes

    private fun mvhd(nextTrackId: Int): ByteArray = mp4Full(
        "mvhd", 0, 0,
        mp4Cat(
            mp4U32(0), mp4U32(0), mp4U32(1000), mp4U32(0), mp4U32(0x00010000), mp4U16(0x0100), ByteArray(10),
            matrix(), ByteArray(24), mp4U32(nextTrackId)
        )
    )

    private fun matrix(): ByteArray = mp4Cat(
        mp4U32(0x00010000), mp4U32(0), mp4U32(0), mp4U32(0), mp4U32(0x00010000), mp4U32(0), mp4U32(0), mp4U32(0), mp4U32(0x40000000)
    )

    private fun trak(t: Trk, entry: ByteArray): ByteArray {
        val s = t.spec
        val tkhd = mp4Full(
            "tkhd", 0, 7,
            mp4Cat(
                mp4U32(0), mp4U32(0), mp4U32(t.id), mp4U32(0), mp4U32(0), ByteArray(8), mp4U16(0), mp4U16(0),
                mp4U16(if (t.video) 0 else 0x0100), mp4U16(0), matrix(),
                mp4U32(if (t.video) s.width shl 16 else 0), mp4U32(if (t.video) s.height shl 16 else 0)
            )
        )
        val mdhd = mp4Full("mdhd", 0, 0, mp4Cat(mp4U32(0), mp4U32(0), mp4U32(t.timescale), mp4U32(0), mp4U16(0x55C4), mp4U16(0)))
        val hdlr = mp4Full(
            "hdlr", 0, 0,
            mp4Cat(
                mp4U32(0), mp4Ascii(if (t.video) "vide" else "soun"), ByteArray(12),
                mp4Ascii(if (t.video) "VideoHandler" else "SoundHandler"), ByteArray(1)
            )
        )
        val xmhd = if (t.video) mp4Full("vmhd", 0, 1, ByteArray(8)) else mp4Full("smhd", 0, 0, ByteArray(4))
        val url = mp4Full("url ", 0, 1, ByteArray(0))
        val dinf = mp4Box("dinf", mp4Full("dref", 0, 0, mp4Cat(mp4U32(1), url)))
        val stsd = mp4Full("stsd", 0, 0, mp4Cat(mp4U32(1), entry))
        val stbl = mp4Box(
            "stbl",
            mp4Cat(
                stsd, mp4Full("stts", 0, 0, mp4U32(0)), mp4Full("stsc", 0, 0, mp4U32(0)),
                mp4Full("stsz", 0, 0, mp4Cat(mp4U32(0), mp4U32(0))), mp4Full("stco", 0, 0, mp4U32(0))
            )
        )
        val minf = mp4Box("minf", mp4Cat(xmhd, dinf, stbl))
        val mdia = mp4Box("mdia", mp4Cat(mdhd, hdlr, minf))
        return mp4Box("trak", mp4Cat(tkhd, mdia))
    }
}
