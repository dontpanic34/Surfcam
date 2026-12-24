package com.surfcam.app.data.engine

import com.surfcam.app.data.camera.selectTelephoto
import java.io.ByteArrayOutputStream
import java.io.ObjectInputStream
import java.io.ObjectOutputStream
import org.junit.Assert.assertEquals
import org.junit.Test

class SessionOptionsTest {
    private data class Tele(val id: String, val focal: Float, val width: Float)
    private val pixel = listOf(Tele("6", 17.9f, 2.82f), Tele("4", 17.9f, 5.64f))

    // Aller-retour du contenu Serializable transmis au service par l'Intent.
    private fun roundTrip(options: SessionOptions): SessionOptions {
        val bytes = ByteArrayOutputStream()
        ObjectOutputStream(bytes).use { it.writeObject(options) }
        return ObjectInputStream(bytes.toByteArray().inputStream()).use { it.readObject() as SessionOptions }
    }

    @Test fun fullSensorSurvivesTransferAndQualityFallback() {
        val preview = SessionOptions(trueFive = true, detector = DetectorMode.PRECISE, uhd = true, followGimbal = true)
        val recording = roundTrip(preview)
        assertEquals(preview, recording)
        for (options in listOf(SessionOptions(), recording, recording.copy(uhd = false))) {
            assertEquals("4", selectTelephoto(pixel, options.trueFive, Tele::focal, Tele::width)?.id)
        }
    }

    @Test fun explicitCropStillWorks() {
        val options = roundTrip(SessionOptions(trueFive = false, detector = DetectorMode.FAST))
        assertEquals(DetectorMode.FAST, options.detector)
        assertEquals("6", selectTelephoto(pixel.reversed(), options.trueFive, Tele::focal, Tele::width)?.id)
    }

    @Test fun presetKeepsTheFullSessionChoice() {
        val previous = SessionOptions(fullSession = true, wideWitness = true, tryDual = true,
            uhd = true, autoPeak = false, trueFive = false, detector = DetectorMode.FAST)
        val ready = roundTrip(previous.forAutoClips())
        assertEquals(true, ready.fullSession && !ready.wideWitness && ready.trueFive && ready.autoPeak && !ready.tryDual)
        assertEquals(false, previous.copy(fullSession = false).forAutoClips().fullSession)
        assertEquals(DetectorMode.FAST, ready.detector)
        assertEquals(true, ready.uhd)
        assertEquals(false, ready.clipsOnly)
        assertEquals(true, ready.copy(fullSession = false).clipsOnly)
    }
}
