package com.nakamura.respaldousb

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream

class ManifestTest {
    private fun f(origin: String, snap: String, size: Long = 10) =
        Entry('F', Category.forFile(origin)!!, origin, snap, "x/$origin", size, 1_700_000_000_123)

    @Test
    fun roundTrip() {
        val entries = listOf(
            f("DCIM/Camera/IMG 1.jpg", "2026-11-27_15-30_Viaje"),
            Entry('A', Category.APKS, "com.whatsapp/base.apk", "2026-11-27_15-30_Viaje", "APKs/Apps/WhatsApp (com.whatsapp)/base.apk", 99, 5, "WhatsApp\t2.24"),
        )
        val out = ByteArrayOutputStream()
        Manifest.write(out, Manifest.Info("2026-11-27_15-30_Viaje", true, "27/11/2026 15:30", "Viaje", entries))
        val back = Manifest.read("2026-11-27_15-30_Viaje", ByteArrayInputStream(out.toByteArray()))
        assertTrue(back.complete)
        assertEquals("Viaje", back.name)
        assertEquals(entries[0], back.entries[0])
        assertEquals("WhatsApp 2.24", back.entries[1].extra) // el tabulador no rompe el índice
        assertEquals("com.whatsapp", back.entries[1].pkg)
    }

    @Test
    fun selectAllKeepsNewest() {
        val old = Manifest.Info("2026-01-01_10-00", true, "", "", listOf(f("a.jpg", "2026-01-01_10-00", 1), f("b.mp4", "2026-01-01_10-00")))
        val new = Manifest.Info("2026-02-01_10-00", true, "", "", listOf(f("a.jpg", "2026-02-01_10-00", 2)))
        val sel = Snapshots.select(listOf(old, new), null).associateBy { it.origin }
        assertEquals(2L, sel["a.jpg"]!!.size)
        assertEquals("2026-01-01_10-00", sel["b.mp4"]!!.snap)
        assertEquals(1, Snapshots.select(listOf(old, new), "2026-02-01_10-00").size)
    }

    @Test
    fun categoriesAndNames() {
        assertEquals(Category.IMAGENES, Category.forFile("IMG.HEIC"))
        assertEquals(Category.AUDIO, Category.forFile("PTT-2026.opus"))
        assertEquals(Category.APKS, Category.forFile("juego.apk"))
        assertEquals(null, Category.forFile("msgstore.db.crypt14"))
        assertEquals("Viaje_ Cancún", safeName(" Viaje: Cancún. "))
    }
}
