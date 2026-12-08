package com.surfcam.app.domain.analysis

import com.surfcam.core.SurfBrain
import com.surfcam.core.clip.ClipAction
import com.surfcam.core.director.Subject
import com.surfcam.core.journal.FrameJournal
import java.io.BufferedReader

/**
 * Retrouve les vagues d'une session déjà filmée avec R7 : le journal de capteurs (toutes les détections et le cap, image par
 * image) repasse dans le cerveau actuel de SurfCam, exactement comme au banc. Aucune image n'est relue : quelques secondes
 * suffisent pour une heure de session.
 *
 * Les passages rendus sont comptés depuis la première image du journal, qui coïncide avec le début de la partie 01 de
 * l'enregistrement complet (à quelques dixièmes de seconde près, couverts par les 5 s de marge avant le take-off).
 */
object JournalReplay {

    class Result(
        /** Passages à découper, depuis le début de la session. */
        val ranges: List<ClipRange>,
        /** Nombre d'images analysées dans le journal. */
        val frames: Int,
        /** Durée couverte par le journal. */
        val durationUs: Long,
    )

    fun replay(reader: BufferedReader, isCancelled: () -> Boolean = { false }): Result {
        val brain = SurfBrain(Subject.EVERYONE, 0.0)
        val actions = ArrayList<Pair<Long, ClipAction>>()
        var firstUs: Long? = null
        var lastUs = 0L
        var frames = 0
        for (e in FrameJournal.read(reader)) {
            if (e !is FrameJournal.Entry.FrameEntry) continue
            if (isCancelled()) break
            val f = e.frame
            if (firstUs == null) firstUs = f.timeUs
            lastUs = f.timeUs
            frames++
            brain.onFrame(f).clipActions.forEach { actions += f.timeUs to it }
        }
        val t0 = firstUs ?: return Result(emptyList(), 0, 0L)
        brain.finish(lastUs).forEach { actions += lastUs to it }
        return Result(rangesOf(actions.map { it.second }).map { ClipRange((it.startUs - t0).coerceAtLeast(0L), it.endUs - t0) }.filter { it.endUs > it.startUs }, frames, lastUs - t0)
    }

    /**
     * Les ordres d'enregistrement du cerveau, mis bout à bout comme le ferait l'enregistreur : un clip va d'un Start à son Stop ;
     * un Hold fixe une fin provisoire qu'un Resume annule ; un Discard jette le clip ouvert (fausse vague).
     */
    fun rangesOf(actions: List<ClipAction>): List<ClipRange> {
        val out = ArrayList<ClipRange>()
        var start: Long? = null
        var held: Long? = null
        for (a in actions) when (a) {
            is ClipAction.Start -> if (start == null) { start = a.fromUs; held = null }
            is ClipAction.Hold -> held = a.atUs
            ClipAction.Resume -> held = null
            is ClipAction.Stop -> {
                val s = start
                if (s != null) out += ClipRange(s, held?.let { minOf(it, a.atUs) } ?: a.atUs)
                start = null
                held = null
            }
            is ClipAction.Discard -> { start = null; held = null }
        }
        return out
    }
}
