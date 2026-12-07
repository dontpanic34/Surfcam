package com.surfcam.app.domain.video

import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import kotlin.math.roundToLong

/** Accès en lecture à un fichier MP4 (fichier, descripteur Android…). */
interface ByteSource {
    val size: Long
    fun read(pos: Long, len: Int): ByteArray
}

/** Une boîte MP4 : type, position, taille de l'en-tête et taille totale. */
class Box(val type: String, val start: Long, val headerSize: Int, val size: Long) {
    val dataStart: Long get() = start + headerSize
    val end: Long get() = start + size
}

/** Les boîtes de la piste vidéo d'un morceau, recopiées telles quelles dans le film recollé (format, orientation…). */
class TrackBoxes(val tkhd: ByteArray, val mdhd: ByteArray, val hdlr: ByteArray, val vmhd: ByteArray, val dinf: ByteArray, val stsd: ByteArray) {
    /** Unité de temps de la piste (graduations par seconde), lue dans mdhd. */
    val timescale: Long
        get() {
            val v = mdhd[8].toInt()
            val at = if (v == 1) 8 + 4 + 16 else 8 + 4 + 8
            return be32(mdhd, at)
        }
}

internal fun be32(b: ByteArray, at: Int): Long =
    ((b[at].toLong() and 0xff) shl 24) or ((b[at + 1].toLong() and 0xff) shl 16) or ((b[at + 2].toLong() and 0xff) shl 8) or (b[at + 3].toLong() and 0xff)

internal fun be64(b: ByteArray, at: Int): Long = (be32(b, at) shl 32) or be32(b, at + 4)

/**
 * Lecture et écriture minimales du format MP4, sans rien d'Android : de quoi recoller les morceaux de 2 minutes d'une session
 * en un seul fichier ordinaire (lisible et navigable partout), sans réencoder.
 */
object Mp4 {

    fun children(src: ByteSource, from: Long, to: Long): List<Box> {
        val out = ArrayList<Box>()
        var p = from
        while (p + 8 <= to) {
            val h = src.read(p, 16.coerceAtMost((to - p).toInt()))
            var size = be32(h, 0)
            val type = String(h, 4, 4, Charsets.ISO_8859_1)
            var header = 8
            if (size == 1L && h.size >= 16) {
                size = be64(h, 8); header = 16
            } else if (size == 0L) {
                size = to - p
            }
            if (size < header) break
            out += Box(type, p, header, size)
            p += size
        }
        return out
    }

    private fun child(src: ByteSource, parent: Box, type: String): Box? = children(src, parent.dataStart, parent.end).firstOrNull { it.type == type }

    private fun bytes(src: ByteSource, b: Box): ByteArray = src.read(b.start, b.size.toInt())

    /** Les boîtes de la piste vidéo du fichier, ou null s'il n'en a pas. */
    fun videoTrack(src: ByteSource): TrackBoxes? {
        val moov = children(src, 0, src.size).firstOrNull { it.type == "moov" } ?: return null
        for (trak in children(src, moov.dataStart, moov.end).filter { it.type == "trak" }) {
            val mdia = child(src, trak, "mdia") ?: continue
            val hdlr = child(src, mdia, "hdlr") ?: continue
            val hb = bytes(src, hdlr)
            if (String(hb, hdlr.headerSize + 8, 4, Charsets.ISO_8859_1) != "vide") continue
            val minf = child(src, mdia, "minf") ?: continue
            val stbl = child(src, minf, "stbl") ?: continue
            return TrackBoxes(
                bytes(src, child(src, trak, "tkhd") ?: continue),
                bytes(src, child(src, mdia, "mdhd") ?: continue),
                hb,
                bytes(src, child(src, minf, "vmhd") ?: continue),
                bytes(src, child(src, minf, "dinf") ?: continue),
                bytes(src, child(src, stbl, "stsd") ?: continue),
            )
        }
        return null
    }

    /** Début du fichier recollé : ftyp, puis l'en-tête d'un mdat 64 bits dont la taille est écrite à la fin. */
    fun header(): ByteArray = box("ftyp") {
        writeBytes("isom"); writeInt(0x200); writeBytes("isom"); writeBytes("iso2"); writeBytes("mp41")
    } + byteArrayOf(0, 0, 0, 1, 'm'.code.toByte(), 'd'.code.toByte(), 'a'.code.toByte(), 't'.code.toByte(), 0, 0, 0, 0, 0, 0, 0, 0)

    /** Position, dans [header], du champ « taille » 64 bits du mdat. */
    val MDAT_SIZE_AT: Long get() = header().size - 8L

    /** Position du début des données (après ftyp et l'en-tête du mdat). */
    val DATA_START: Long get() = header().size.toLong()

    /** Table des images du film recollé, construite au fur et à mesure. */
    class SampleTable {
        val sizes = ArrayList<Int>()
        val ptsUs = ArrayList<Long>()
        val keys = ArrayList<Boolean>()
        /** Début de chaque bloc d'images contiguës (un par morceau) : position dans le fichier et indice de sa première image. */
        val chunkOffsets = ArrayList<Long>()
        val chunkFirstSample = ArrayList<Int>()

        fun startChunk(offset: Long) {
            chunkOffsets += offset; chunkFirstSample += sizes.size
        }

        fun add(size: Int, pts: Long, key: Boolean) {
            sizes += size; ptsUs += pts; keys += key
        }
    }

    /** La boîte moov (à écrire à la fin du fichier) décrivant toutes les images de [t]. */
    fun moov(track: TrackBoxes, t: SampleTable, lastDurationUs: Long): ByteArray {
        val n = t.sizes.size
        val ts = track.timescale
        val monotonic = (1 until n).all { t.ptsUs[it] >= t.ptsUs[it - 1] }
        val dtsUs = if (monotonic) t.ptsUs else t.ptsUs.sorted()
        val dts = LongArray(n + 1)
        for (i in 0 until n) dts[i] = (dtsUs[i] * ts / 1e6).roundToLong()
        dts[n] = ((dtsUs.lastOrNull() ?: 0L) + lastDurationUs).let { (it * ts / 1e6).roundToLong() }
        val durations = LongArray(n) { (dts[it + 1] - dts[it]).coerceAtLeast(1) }
        val offsets = LongArray(n) { (t.ptsUs[it] * ts / 1e6).roundToLong() - dts[it] }
        val mediaDuration = durations.sum()
        val movieDuration = mediaDuration * 1000 / ts

        val stbl = box("stbl") {
            write(track.stsd)
            write(fullBox("stts", 0) {
                val runs = runs(durations.toList())
                writeInt(runs.size); runs.forEach { (count, d) -> writeInt(count); writeInt(d.toInt()) }
            })
            if (offsets.any { it != 0L }) {
                write(fullBox("ctts", if (offsets.any { it < 0 }) 1 else 0) {
                    val runs = runs(offsets.toList())
                    writeInt(runs.size); runs.forEach { (count, o) -> writeInt(count); writeInt(o.toInt()) }
                })
            }
            write(fullBox("stss", 0) {
                val idx = t.keys.indices.filter { t.keys[it] }
                writeInt(idx.size); idx.forEach { writeInt(it + 1) }
            })
            write(fullBox("stsz", 0) { writeInt(0); writeInt(n); t.sizes.forEach { writeInt(it) } })
            write(fullBox("stsc", 0) {
                val per = t.chunkFirstSample.indices.map { i -> (if (i + 1 < t.chunkFirstSample.size) t.chunkFirstSample[i + 1] else n) - t.chunkFirstSample[i] }
                val entries = ArrayList<Pair<Int, Int>>()
                per.forEachIndexed { i, c -> if (entries.isEmpty() || entries.last().second != c) entries += (i + 1) to c }
                writeInt(entries.size); entries.forEach { (first, c) -> writeInt(first); writeInt(c); writeInt(1) }
            })
            write(fullBox("co64", 0) { writeInt(t.chunkOffsets.size); t.chunkOffsets.forEach { writeLong(it) } })
        }
        val trak = box("trak") {
            write(patchDuration(track.tkhd, movieDuration, tkhd = true))
            write(box("mdia") {
                write(patchDuration(track.mdhd, mediaDuration, tkhd = false))
                write(track.hdlr)
                write(box("minf") { write(track.vmhd); write(track.dinf); write(stbl) })
            })
        }
        val trackId = be32(track.tkhd, 8 + 4 + if (track.tkhd[8].toInt() == 1) 16 else 8)
        val mvhd = fullBox("mvhd", 0) {
            writeInt(0); writeInt(0); writeInt(1000); writeInt(movieDuration.toInt())
            writeInt(0x00010000); writeShort(0x0100); writeShort(0); writeInt(0); writeInt(0)
            intArrayOf(0x00010000, 0, 0, 0, 0x00010000, 0, 0, 0, 0x40000000).forEach { writeInt(it) }
            repeat(6) { writeInt(0) }
            writeInt((trackId + 1).toInt())
        }
        return box("moov") { write(mvhd); write(trak) }
    }

    private fun runs(values: List<Long>): List<Pair<Int, Long>> {
        val out = ArrayList<Pair<Int, Long>>()
        for (v in values) if (out.isNotEmpty() && out.last().second == v) out[out.size - 1] = (out.last().first + 1) to v else out += 1 to v
        return out
    }

    /** Remplace la durée d'un tkhd (en unité du film) ou d'un mdhd (en unité de la piste). */
    private fun patchDuration(src: ByteArray, duration: Long, tkhd: Boolean): ByteArray {
        val b = src.copyOf()
        val v1 = b[8].toInt() == 1
        val at = if (tkhd) (if (v1) 8 + 4 + 8 + 8 + 4 + 4 else 8 + 4 + 4 + 4 + 4 + 4) else (if (v1) 8 + 4 + 8 + 8 + 4 else 8 + 4 + 4 + 4 + 4)
        if (v1) {
            for (i in 0 until 8) b[at + i] = (duration ushr (56 - 8 * i)).toByte()
        } else {
            val d = duration.coerceAtMost(0xffffffffL)
            for (i in 0 until 4) b[at + i] = (d ushr (24 - 8 * i)).toByte()
        }
        return b
    }

    private fun box(type: String, body: DataOutputStream.() -> Unit): ByteArray {
        val bytes = ByteArrayOutputStream().also { DataOutputStream(it).body() }.toByteArray()
        return ByteArrayOutputStream().also { o ->
            DataOutputStream(o).apply { writeInt(bytes.size + 8); writeBytes(type); write(bytes) }
        }.toByteArray()
    }

    private fun fullBox(type: String, version: Int, body: DataOutputStream.() -> Unit): ByteArray = box(type) { writeInt(version shl 24); body() }
}
