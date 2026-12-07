package com.surfcam.app.domain.video

import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.io.RandomAccessFile

/**
 * Recolle de vrais fichiers (variable SURFCAM_MP4S = chemins séparés par des virgules, SURFCAM_MERGED_OUT = fichier de sortie)
 * avec le même code que l'appli, pour vérifier le résultat avec ffprobe/ffmpeg. Ignoré sans fichiers.
 */
class Mp4MergeTest {

    private class FileSource(val f: RandomAccessFile) : ByteSource {
        override val size: Long get() = f.length()
        override fun read(pos: Long, len: Int): ByteArray {
            val n = len.toLong().coerceAtMost(size - pos).toInt().coerceAtLeast(0)
            val b = ByteArray(n); f.seek(pos); f.readFully(b); return b
        }
    }

    private class Sample(val offset: Long, val size: Int, val ptsUs: Long, val key: Boolean)

    /** Lecture des images d'un MP4 ordinaire (ce que fait MediaExtractor sur le téléphone). */
    private fun samples(src: ByteSource): List<Sample> {
        fun kids(b: Box) = Mp4.children(src, b.dataStart, b.end)
        val moov = Mp4.children(src, 0, src.size).first { it.type == "moov" }
        val trak = kids(moov).filter { it.type == "trak" }.first { t ->
            val mdia = kids(t).first { it.type == "mdia" }
            val h = kids(mdia).first { it.type == "hdlr" }
            String(src.read(h.dataStart + 8, 4)) == "vide"
        }
        val mdia = kids(trak).first { it.type == "mdia" }
        val mdhd = src.read(kids(mdia).first { it.type == "mdhd" }.start, 40)
        val ts = if (mdhd[8].toInt() == 1) be32(mdhd, 28) else be32(mdhd, 20)
        val stbl = kids(kids(kids(mdia).first { it.type == "minf" }).first { it.type == "stbl" })
        fun data(type: String) = stbl.firstOrNull { it.type == type }?.let { src.read(it.dataStart + 4, (it.size - it.headerSize - 4).toInt()) }
        val stsz = data("stsz")!!
        val n = be32(stsz, 4).toInt()
        val sizes = IntArray(n) { if (be32(stsz, 0) != 0L) be32(stsz, 0).toInt() else be32(stsz, 8 + 4 * it).toInt() }
        val chunks = data("co64")?.let { d -> LongArray(be32(d, 0).toInt()) { be64(d, 4 + 8 * it) } } ?: data("stco")!!.let { d -> LongArray(be32(d, 0).toInt()) { be32(d, 4 + 4 * it) } }
        val stsc = data("stsc")!!
        val entries = (0 until be32(stsc, 0).toInt()).map { be32(stsc, 4 + 12 * it).toInt() to be32(stsc, 8 + 12 * it).toInt() }
        val stts = data("stts")!!
        val durs = ArrayList<Long>()
        for (i in 0 until be32(stts, 0).toInt()) repeat(be32(stts, 4 + 8 * i).toInt()) { durs += be32(stts, 8 + 8 * i) }
        val ctts = data("ctts")?.let { d -> val o = ArrayList<Long>(); for (i in 0 until be32(d, 0).toInt()) repeat(be32(d, 4 + 8 * i).toInt()) { o += be32(d, 8 + 8 * i).toInt().toLong() }; o }
        val keys = data("stss")?.let { d -> (0 until be32(d, 0).toInt()).map { be32(d, 4 + 4 * it).toInt() - 1 }.toSet() }
        val out = ArrayList<Sample>()
        var s = 0
        var dts = 0L
        for (c in chunks.indices) {
            val per = entries.last { it.first <= c + 1 }.second
            var off = chunks[c]
            repeat(per) {
                if (s < n) {
                    val pts = dts + (ctts?.getOrNull(s) ?: 0L)
                    out += Sample(off, sizes[s], pts * 1_000_000 / ts, keys?.contains(s) ?: true)
                    off += sizes[s]; dts += durs.getOrElse(s) { durs.last() }; s++
                }
            }
        }
        return out
    }

    @Test
    fun mergeRealFiles() {
        val inputs = System.getenv("SURFCAM_MP4S")?.split(',')?.map { File(it) }
        val outPath = System.getenv("SURFCAM_MERGED_OUT")
        assumeTrue("pas de fichiers à recoller", inputs != null && outPath != null && inputs.all { it.exists() })
        val out = RandomAccessFile(File(outPath!!), "rw").apply { setLength(0) }
        val header = Mp4.header()
        out.write(header)
        val table = Mp4.SampleTable()
        var track: TrackBoxes? = null
        var offsetUs = 0L
        var frameUs = 33_333L
        for (f in inputs!!) {
            RandomAccessFile(f, "r").use { raf ->
                val src = FileSource(raf)
                if (track == null) track = Mp4.videoTrack(src)
                val ss = samples(src)
                table.startChunk(out.filePointer)
                val first = ss.first().ptsUs
                var last = 0L
                for ((i, smp) in ss.withIndex()) {
                    out.write(src.read(smp.offset, smp.size))
                    val rel = smp.ptsUs - first
                    table.add(smp.size, rel + offsetUs, smp.key)
                    if (i > 0 && rel > last) frameUs = rel - last
                    last = maxOf(last, rel)
                }
                offsetUs += last + frameUs
            }
        }
        val dataEnd = out.filePointer
        out.write(Mp4.moov(track!!, table, frameUs))
        out.seek(Mp4.MDAT_SIZE_AT)
        out.writeLong(dataEnd - (Mp4.DATA_START - 16))
        out.close()
        println("recollé : ${table.sizes.size} images, ${File(outPath).length()} octets")
    }
}
