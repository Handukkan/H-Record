package com.hikkiv.hrecorder

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer

/** Byte-level helpers for Fmp4Writer: Annex-B parsing and MP4 box building. */

// ---------------------------------------------------------------------- bitstream

/** NAL units without their start codes. */
internal fun splitAnnexB(d: ByteArray): List<ByteArray> {
    val out = ArrayList<ByteArray>()
    var i = 0
    val n = d.size
    var start = -1
    while (i + 2 < n) {
        if (d[i].toInt() == 0 && d[i + 1].toInt() == 0 && d[i + 2].toInt() == 1) {
            if (start >= 0) addNal(out, d, start, i)
            start = i + 3
            i += 3
        } else {
            i++
        }
    }
    if (start >= 0) addNal(out, d, start, n)
    return out
}

private fun addNal(out: MutableList<ByteArray>, d: ByteArray, s: Int, eIn: Int) {
    var e = eIn
    while (e > s && d[e - 1].toInt() == 0) e--
    if (e > s) out.add(d.copyOfRange(s, e))
}

/** Annex-B access unit -> 4-byte length prefixed NAL units, without in-band parameter sets. */
internal fun toLengthPrefixed(d: ByteArray, kind: Int): ByteArray {
    val nals = splitAnnexB(d)
    if (nals.isEmpty()) return d
    val o = ByteArrayOutputStream(d.size + 16)
    for (n in nals) {
        val type = if (kind == Fmp4Writer.HEVC) (n[0].toInt() shr 1) and 0x3f else n[0].toInt() and 0x1f
        if (kind == Fmp4Writer.HEVC && type in 32..34) continue
        if (kind == Fmp4Writer.AVC && (type == 7 || type == 8)) continue
        o.write(n.size ushr 24)
        o.write(n.size ushr 16)
        o.write(n.size ushr 8)
        o.write(n.size)
        o.write(n, 0, n.size)
    }
    return o.toByteArray()
}

/** Removes emulation prevention bytes from the NAL payload after its header. */
internal fun unescape(nal: ByteArray, headerLen: Int, want: Int): ByteArray {
    val o = ByteArrayOutputStream()
    var zeros = 0
    var i = headerLen
    while (i < nal.size && o.size() < want) {
        val v = nal[i].toInt() and 0xff
        i++
        if (zeros >= 2 && v == 3) {
            zeros = 0
            continue
        }
        o.write(v)
        zeros = if (v == 0) zeros + 1 else 0
    }
    val r = o.toByteArray()
    if (r.size < 13) throw IllegalArgumentException("SPS too short")
    return r
}

// ---------------------------------------------------------------------------- boxes

internal fun mp4Box(type: String, body: ByteArray): ByteArray {
    val b = ByteBuffer.allocate(8 + body.size)
    b.putInt(8 + body.size)
    b.put(mp4Ascii(type))
    b.put(body)
    return b.array()
}

internal fun mp4Full(type: String, version: Int, flags: Int, body: ByteArray): ByteArray =
    mp4Box(type, mp4Cat(mp4U32((version shl 24) or (flags and 0xffffff)), body))

internal fun mp4Cat(vararg parts: ByteArray): ByteArray {
    var n = 0
    for (p in parts) n += p.size
    val r = ByteArray(n)
    var o = 0
    for (p in parts) {
        System.arraycopy(p, 0, r, o, p.size)
        o += p.size
    }
    return r
}

internal fun mp4Ascii(s: String): ByteArray = s.toByteArray(Charsets.ISO_8859_1)

internal fun mp4U16(v: Int): ByteArray = byteArrayOf((v shr 8).toByte(), v.toByte())

internal fun mp4U32(v: Int): ByteArray =
    byteArrayOf((v shr 24).toByte(), (v shr 16).toByte(), (v shr 8).toByte(), v.toByte())

internal fun mp4U64(v: Long): ByteArray = mp4Cat(mp4U32((v ushr 32).toInt()), mp4U32(v.toInt()))

// ------------------------------------------------------------ codec configuration

internal fun mp4SampleEntry(s: Fmp4Writer.Spec): ByteArray {
    if (s.kind == Fmp4Writer.AAC) {
        val asc = s.csd.firstOrNull()
        if (asc == null || asc.size < 2) throw IllegalArgumentException("AAC config (csd-0) missing")
        val dsi = mp4Cat(byteArrayOf(0x05, asc.size.toByte()), asc)
        val dec = mp4Cat(
            byteArrayOf(0x04, (13 + dsi.size).toByte(), 0x40, 0x15),
            ByteArray(3), mp4U32(0), mp4U32(0), dsi
        )
        val sl = byteArrayOf(0x06, 0x01, 0x02)
        val es = mp4Cat(byteArrayOf(0x03, (3 + dec.size + sl.size).toByte(), 0, 0, 0), dec, sl)
        val esds = mp4Full("esds", 0, 0, es)
        return mp4Box(
            "mp4a",
            mp4Cat(
                ByteArray(6), mp4U16(1), ByteArray(8), mp4U16(s.channels), mp4U16(16), mp4U16(0), mp4U16(0),
                mp4U16(s.sampleRate), mp4U16(0), esds
            )
        )
    }
    val nals = ArrayList<ByteArray>()
    for (c in s.csd) nals.addAll(splitAnnexB(c))
    val cfg: ByteArray
    val fourcc: String
    if (s.kind == Fmp4Writer.HEVC) {
        cfg = mp4Box("hvcC", hvcc(nals))
        fourcc = "hvc1"
    } else {
        cfg = mp4Box("avcC", avcc(nals))
        fourcc = "avc1"
    }
    return mp4Box(
        fourcc,
        mp4Cat(
            ByteArray(6), mp4U16(1), ByteArray(16), mp4U16(s.width), mp4U16(s.height), mp4U32(0x00480000),
            mp4U32(0x00480000), mp4U32(0), mp4U16(1), ByteArray(32), mp4U16(0x0018), mp4U16(0xFFFF), cfg
        )
    )
}

private fun hvcc(nals: List<ByteArray>): ByteArray {
    var vpsN: ByteArray? = null
    var spsN: ByteArray? = null
    var ppsN: ByteArray? = null
    for (n in nals) {
        val type = (n[0].toInt() shr 1) and 0x3f
        if (type == 32 && vpsN == null) vpsN = n
        else if (type == 33 && spsN == null) spsN = n
        else if (type == 34 && ppsN == null) ppsN = n
    }
    val vps = vpsN ?: throw IllegalArgumentException("HEVC VPS missing in codec config")
    val sps = spsN ?: throw IllegalArgumentException("HEVC SPS missing in codec config")
    val pps = ppsN ?: throw IllegalArgumentException("HEVC PPS missing in codec config")
    val r = unescape(sps, 2, 16)
    val sub = (r[0].toInt() shr 1) and 7
    val nesting = r[0].toInt() and 1
    val profileIdc = r[1].toInt() and 0x1f
    if (profileIdc != 1) throw IllegalArgumentException("HEVC profile $profileIdc is not Main")
    val b = ByteBuffer.allocate(23 + 15 + vps.size + sps.size + pps.size)
    b.put(1.toByte())
    b.put(r, 1, 1)
    b.put(r, 2, 4)
    b.put(r, 6, 6)
    b.put(r, 12, 1)
    b.putShort(0xF000.toShort())
    b.put(0xFC.toByte())
    b.put(0xFD.toByte())
    b.put(0xF8.toByte())
    b.put(0xF8.toByte())
    b.putShort(0.toShort())
    b.put((((sub + 1) shl 3) or (nesting shl 2) or 3).toByte())
    b.put(3.toByte())
    for (n in listOf(vps, sps, pps)) {
        b.put((0x80 or ((n[0].toInt() shr 1) and 0x3f)).toByte())
        b.putShort(1.toShort())
        b.putShort(n.size.toShort())
        b.put(n)
    }
    return b.array().copyOf(b.position())
}

private fun avcc(nals: List<ByteArray>): ByteArray {
    var spsN: ByteArray? = null
    var ppsN: ByteArray? = null
    for (n in nals) {
        val type = n[0].toInt() and 0x1f
        if (type == 7 && spsN == null) spsN = n
        else if (type == 8 && ppsN == null) ppsN = n
    }
    val sps = spsN ?: throw IllegalArgumentException("H.264 SPS missing in codec config")
    val pps = ppsN ?: throw IllegalArgumentException("H.264 PPS missing in codec config")
    if (sps.size < 4) throw IllegalArgumentException("H.264 SPS too short")
    val o = ByteArrayOutputStream()
    o.write(1)
    o.write(sps[1].toInt())
    o.write(sps[2].toInt())
    o.write(sps[3].toInt())
    o.write(0xFF)
    o.write(0xE1)
    o.write(sps.size shr 8)
    o.write(sps.size)
    o.write(sps, 0, sps.size)
    o.write(1)
    o.write(pps.size shr 8)
    o.write(pps.size)
    o.write(pps, 0, pps.size)
    val p = sps[1].toInt() and 0xff
    if (p == 100 || p == 110 || p == 122 || p == 144) {
        o.write(0xFD)
        o.write(0xF8)
        o.write(0xF8)
        o.write(0)
    }
    return o.toByteArray()
}
