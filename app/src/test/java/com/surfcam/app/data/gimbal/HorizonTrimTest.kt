package com.surfcam.app.data.gimbal

import org.junit.Assert.assertEquals
import org.junit.Test

/** Messages relevés dans la capture Bluetooth de Mimo du 08/12/2026 : on doit les reproduire à l'octet près. */
class HorizonTrimTest {
    private fun hex(b: ByteArray) = b.joinToString(" ") { "%02x".format(it.toInt() and 0xFF) }

    @Test fun `un toucher de fleche, plus 0,1 degre`() {
        assertEquals("55 0f 04 a2 02 04 d2 81 40 04 07 01 00 ee 6d", hex(DjiPackets.horizonTrim(1, 0x81d2)))
        assertEquals("55 0f 04 a2 02 04 d6 81 40 04 07 01 00 98 02", hex(DjiPackets.horizonTrim(1, 0x81d6)))
    }

    @Test fun `restaurer, moins 10 degres`() {
        assertEquals("55 0f 04 a2 02 04 55 89 40 04 07 9c 00 96 a4", hex(DjiPackets.horizonTrim(-100, 0x8955)))
    }

    @Test fun `valeur actuelle lue dans la position du gimbal`() {
        val m = DumlMessage(4, 2, byteArrayOf(0x00, 0xf9.toByte(), 0xf8.toByte(), 0xda.toByte(), 0xff.toByte(), 0xef.toByte(), 0xff.toByte(), 0x80.toByte(), 0x00))
        assertEquals(3.8f, DumlParser.horizonTrim(m)!!, 0.001f)
    }

    @Test fun `horizon d'apres la gravite, telephone en paysage dans les deux sens`() {
        assertEquals(0f, rollFromGravity(9.8f, 0f), 0.01f)
        assertEquals(0f, rollFromGravity(-9.8f, 0f), 0.01f)
        assertEquals(-5.71f, rollFromGravity(9.8f, 0.98f), 0.05f)
        assertEquals(0f, rollFromGravity(0f, 9.8f), 0.01f)
    }
}
