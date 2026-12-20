package com.surfcam.app.data.library

import android.content.ContentValues
import android.content.Context
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.provider.MediaStore
import com.surfcam.app.data.engine.SessionLog
import com.surfcam.app.data.storage.StorageTarget
import com.surfcam.app.domain.naming.VideoNaming
import com.surfcam.app.domain.video.ByteSource
import com.surfcam.app.domain.video.Mp4
import com.surfcam.app.domain.video.TrackBoxes
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.ByteBuffer

/**
 * Recolle les morceaux de 2 minutes d'une session en un seul film, **sans place en plus** : chaque morceau est supprimé dès que
 * ses images sont recopiées dans le film. Rien n'est réencodé.
 *
 * Sûr en cas de coupure : après chaque morceau, le film et la liste de ses images sont forcés sur le disque et l'avancement est
 * noté, puis seulement le morceau est supprimé. Une coupure au milieu laisse le film (caché, « recollage en cours ») et les
 * morceaux non encore recollés ; le recollage reprend là où il s'était arrêté.
 */
class SessionMerger(private val context: Context) {

    @Volatile
    var cancelled = false

    private val resolver = context.contentResolver
    private val library = VideoLibrary(context)
    private val root = File(context.filesDir, "recollage").apply { mkdirs() }

    /** Recollage commencé et pas terminé (coupure, annulation). */
    class Pending(val dir: File, val filmBase: String, val planned: List<String>, val done: Set<String>)

    fun pending(): List<Pending> = root.listFiles()?.filter { File(it, "state.txt").exists() }?.mapNotNull { dir ->
        try {
            val s = readState(dir)
            Pending(dir, s.filmBase, s.planned, s.done)
        } catch (_: Exception) {
            null
        }
    } ?: emptyList()

    class Result(val error: String?, val filmName: String?, val notDeleted: Int)

    /**
     * Recolle [parts] (morceaux d'une même session, dans l'ordre). Si un recollage de cette session était en cours, il reprend.
     * [onProgress] reçoit le nombre de morceaux recollés et le total.
     */
    fun merge(parts: List<LibraryVideo>, resumeOf: Pending? = null, onProgress: (Int, Int) -> Unit): Result {
        val names = parts.map { it.name.removeSuffix(".mp4") }
        val resume = resumeOf ?: pending().firstOrNull { p -> p.planned.any { it in names } }
        val dir: File
        val state: State
        if (resume != null) {
            dir = resume.dir
            state = readState(dir)
        } else {
            if (parts.size < 2) return Result("Il faut au moins deux morceaux", null, 0)
            val start = VideoNaming.parse(parts.first().name)?.dateTime?.toInstant()?.toEpochMilli() ?: parts.first().modifiedMs
            val filmBase = VideoNaming.filmName(start)
            dir = File(root, filmBase).apply { mkdirs() }
            val uri = createFilm("$filmBase$IN_PROGRESS.mp4") ?: return Result("Création du film impossible", null, 0)
            state = State(filmBase, uri.toString(), names, emptySet(), -1L, 0, 0L, 33_333L)
            writeState(dir, state)
        }
        val uri = Uri.parse(state.uri)
        val todo = parts.filter { it.name.removeSuffix(".mp4") in state.planned && it.name.removeSuffix(".mp4") !in state.done }
        var notDeleted = 0
        var done = state.done
        var end = state.end
        var samples = state.samples
        var offsetUs = state.offsetUs
        var frameUs = state.frameUs
        val trackFile = File(dir, "track.bin")
        try {
            val pfd = resolver.openFileDescriptor(uri, "rw") ?: return Result("Film illisible", null, 0)
            pfd.use { fd ->
                val channel = FileOutputStream(fd.fileDescriptor).channel
                if (end < 0) {
                    channel.truncate(0)
                    channel.write(ByteBuffer.wrap(Mp4.header()), 0)
                    end = Mp4.DATA_START
                } else {
                    channel.truncate(end)
                }
                val table = loadTable(dir, samples)
                var track = if (trackFile.exists()) readTrack(trackFile) else null
                val buffer = ByteBuffer.allocateDirect(8 * 1024 * 1024)
                for (part in todo) {
                    if (cancelled) return Result("Recollage mis en pause : il reprendra où il s'est arrêté.", null, notDeleted)
                    if (track == null) {
                        track = readTrackOf(part.uri) ?: return Result("Format du morceau illisible : ${part.name}", null, notDeleted)
                        writeTrack(trackFile, track)
                    }
                    val extractor = MediaExtractor()
                    val tableOut = DataOutputStream(FileOutputStream(File(dir, "table.bin"), true).buffered())
                    try {
                        extractor.setDataSource(context, part.uri, null)
                        val video = (0 until extractor.trackCount).firstOrNull {
                            extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true
                        } ?: return Result("Pas d'image dans ${part.name}", null, notDeleted)
                        extractor.selectTrack(video)
                        table.startChunk(end)
                        File(dir, "chunks.txt").appendText("$end;${table.sizes.size}\n")
                        var first = -1L
                        var last = 0L
                        var previous = -1L
                        while (true) {
                            buffer.clear()
                            val size = extractor.readSampleData(buffer, 0)
                            if (size < 0) break
                            val pts = extractor.sampleTime
                            if (first < 0) first = pts
                            val rel = pts - first
                            val key = extractor.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0
                            buffer.position(0).limit(size)
                            while (buffer.hasRemaining()) end += channel.write(buffer, end)
                            table.add(size, rel + offsetUs, key)
                            tableOut.writeInt(size); tableOut.writeLong(rel + offsetUs); tableOut.writeBoolean(key)
                            if (previous >= 0 && rel > previous) frameUs = rel - previous
                            previous = rel
                            last = maxOf(last, rel)
                            extractor.advance()
                        }
                        offsetUs += last + frameUs
                    } finally {
                        extractor.release()
                        tableOut.flush()
                        tableOut.close()
                    }
                    // Tout est sur le disque avant de supprimer le morceau.
                    channel.force(true)
                    done = done + part.name.removeSuffix(".mp4")
                    samples = table.sizes.size
                    writeState(dir, State(state.filmBase, state.uri, state.planned, done, end, samples, offsetUs, frameUs))
                    if (!library.delete(part)) notDeleted++
                    onProgress(done.size, state.planned.size)
                }
                // Fin : la table des images (moov) à la fin, puis la taille du bloc de données.
                val t = track ?: return Result("Aucun morceau recollé", null, notDeleted)
                channel.write(ByteBuffer.wrap(Mp4.moov(t, table, frameUs)), end)
                val size = ByteBuffer.allocate(8).putLong(end - (Mp4.DATA_START - 16)).also { it.flip() }
                channel.write(size, Mp4.MDAT_SIZE_AT)
                channel.force(true)
            }
            val finalName = state.filmBase
            resolver.update(uri, ContentValues().apply { put(MediaStore.Video.Media.DISPLAY_NAME, "$finalName.mp4") }, null, null)
            dir.deleteRecursively()
            SessionLog.ev("recollage", "$finalName : ${state.planned.size} morceaux recollés, $notDeleted morceau(x) non supprimé(s)")
            return Result(null, finalName, notDeleted)
        } catch (e: Exception) {
            return Result("Recollage interrompu (${e.message}) : il reprendra où il s'est arrêté.", null, notDeleted)
        }
    }

    private fun createFilm(displayName: String): Uri? = try {
        resolver.insert(StorageTarget.videoUri(StorageTarget.PHONE), ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, displayName)
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            put(MediaStore.Video.Media.RELATIVE_PATH, "Movies/CodexSurfCam")
        })
    } catch (_: Exception) {
        null
    }

    private fun readTrackOf(uri: Uri): TrackBoxes? = try {
        resolver.openFileDescriptor(uri, "r")?.use { fd ->
            val ch = FileInputStream(fd.fileDescriptor).channel
            Mp4.videoTrack(object : ByteSource {
                override val size: Long = ch.size()
                override fun read(pos: Long, len: Int): ByteArray {
                    val n = len.toLong().coerceAtMost(size - pos).toInt().coerceAtLeast(0)
                    val b = ByteBuffer.allocate(n)
                    while (b.hasRemaining() && ch.read(b, pos + b.position()) > 0) Unit
                    return b.array()
                }
            })
        }
    } catch (_: Exception) {
        null
    }

    private fun writeTrack(f: File, t: TrackBoxes) = DataOutputStream(f.outputStream()).use { o ->
        listOf(t.tkhd, t.mdhd, t.hdlr, t.vmhd, t.dinf, t.stsd).forEach { o.writeInt(it.size); o.write(it) }
    }

    private fun readTrack(f: File): TrackBoxes = DataInputStream(f.inputStream()).use { i ->
        val b = List(6) { ByteArray(i.readInt()).also { a -> i.readFully(a) } }
        TrackBoxes(b[0], b[1], b[2], b[3], b[4], b[5])
    }

    private fun loadTable(dir: File, count: Int): Mp4.SampleTable {
        val t = Mp4.SampleTable()
        val tf = File(dir, "table.bin")
        if (count > 0 && tf.exists()) {
            DataInputStream(tf.inputStream().buffered()).use { i -> repeat(count) { t.add(i.readInt(), i.readLong(), i.readBoolean()) } }
        }
        // La table sur disque peut contenir un morceau à moitié recopié (coupure) : on la ramène au dernier morceau terminé.
        if (tf.exists()) {
            java.io.RandomAccessFile(tf, "rw").use { it.setLength(count * 13L) }
        }
        File(dir, "chunks.txt").takeIf { it.exists() }?.readLines()?.mapNotNull { l ->
            l.split(';').takeIf { it.size == 2 }?.let { it[0].toLong() to it[1].toInt() }
        }?.filter { it.second < count }?.forEach { (off, firstSample) -> t.chunkOffsets += off; t.chunkFirstSample += firstSample }
        File(dir, "chunks.txt").takeIf { it.exists() }?.writeText(t.chunkOffsets.indices.joinToString("") { "${t.chunkOffsets[it]};${t.chunkFirstSample[it]}\n" })
        return t
    }

    private class State(
        val filmBase: String, val uri: String, val planned: List<String>, val done: Set<String>,
        val end: Long, val samples: Int, val offsetUs: Long, val frameUs: Long,
    )

    private fun writeState(dir: File, s: State) {
        val tmp = File(dir, "state.tmp")
        tmp.writeText(
            listOf(
                "film=${s.filmBase}", "uri=${s.uri}", "prevus=${s.planned.joinToString("|")}", "faits=${s.done.joinToString("|")}",
                "fin=${s.end}", "images=${s.samples}", "decalage=${s.offsetUs}", "image_us=${s.frameUs}",
            ).joinToString("\n"),
        )
        tmp.renameTo(File(dir, "state.txt"))
    }

    private fun readState(dir: File): State {
        val m = File(dir, "state.txt").readLines().mapNotNull { l -> l.indexOf('=').takeIf { it > 0 }?.let { l.substring(0, it) to l.substring(it + 1) } }.toMap()
        return State(
            m.getValue("film"), m.getValue("uri"), m.getValue("prevus").split('|').filter { it.isNotEmpty() },
            m.getValue("faits").split('|').filter { it.isNotEmpty() }.toSet(), m.getValue("fin").toLong(), m.getValue("images").toInt(),
            m.getValue("decalage").toLong(), m.getValue("image_us").toLong(),
        )
    }

    companion object {
        /** Suffixe du film tant que le recollage n'est pas fini : il n'apparaît pas dans la bibliothèque. */
        const val IN_PROGRESS = " (recollage en cours)"
    }
}
