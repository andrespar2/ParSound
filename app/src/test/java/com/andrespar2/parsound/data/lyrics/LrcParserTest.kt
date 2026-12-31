package com.andrespar2.parsound.data.lyrics

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LrcParserTest {
    @Test
    fun limpiaMarcasDeTiempoEstandar() {
        val lyrics = LrcParser.parse(
            """
            [ti:Cancion de prueba]
            [ar:Artista]
            [00:12.50] Primera linea
            [00:16.20] Segunda linea
            [00:20.10] Tercera linea
            """.trimIndent()
        )
        assertTrue(lyrics.synced)
        assertEquals(listOf("Primera linea", "Segunda linea", "Tercera linea"), lyrics.lines.map { it.text })
        assertEquals(12_500L, lyrics.lines[0].timeMs)
        assertEquals(16_200L, lyrics.lines[1].timeMs)
        assertEquals(20_100L, lyrics.lines[2].timeMs)
    }

    @Test
    fun soportaFormatosDeTiempoVariados() {
        val lyrics = LrcParser.parse(
            "[00:01]\n[00:02.5] Dos y medio\n[00:03.250] Tres\n[00:04:75] Cuatro\n[1:02:03.50] Una hora"
        )
        // La primera linea solo contiene una marca de tiempo: no debe mostrarse.
        assertEquals(listOf("Dos y medio", "Tres", "Cuatro", "Una hora"), lyrics.lines.map { it.text })
        assertEquals(2_500L, lyrics.lines[0].timeMs)
        assertEquals(3_250L, lyrics.lines[1].timeMs)
        assertEquals(4_750L, lyrics.lines[2].timeMs)
        assertEquals(3_723_500L, lyrics.lines[3].timeMs)
    }

    @Test
    fun variosTiemposEnUnaLineaCompartenTexto() {
        val lyrics = LrcParser.parse("[00:05.00][00:10.00][00:15.00] Estribillo")
        assertEquals(3, lyrics.lines.size)
        assertTrue(lyrics.lines.all { it.text == "Estribillo" })
        assertEquals(listOf(5_000L, 10_000L, 15_000L), lyrics.lines.map { it.timeMs })
    }

    @Test
    fun separaLineasPegadasConVariasMarcas() {
        val lyrics = LrcParser.parse("[00:12.50] Primera [00:16.20] Segunda [00:20.10] Tercera")
        assertEquals(listOf("Primera", "Segunda", "Tercera"), lyrics.lines.map { it.text })
        assertEquals(listOf(12_500L, 16_200L, 20_100L), lyrics.lines.map { it.timeMs })
    }

    @Test
    fun eliminaTiemposEnriquecidosYMetadatos() {
        val lyrics = LrcParser.parse(
            """
            [length: 03:20]
            [00:01.00] <00:01.00>Hola <00:01.60>mundo
            [00:02.00] [Coro]
            [00:03.00] Sin etiquetas tecnicas
            """.trimIndent()
        )
        assertEquals(listOf("Hola mundo", "[Coro]", "Sin etiquetas tecnicas"), lyrics.lines.map { it.text })
    }

    @Test
    fun letraSinTiemposSeConserva() {
        val lyrics = LrcParser.parse("[Coro]\nLinea uno\nLinea dos")
        assertFalse(lyrics.synced)
        assertEquals(listOf("[Coro]", "Linea uno", "Linea dos"), lyrics.lines.map { it.text })
        assertEquals(listOf(0L, 1L, 2L), lyrics.lines.map { it.timeMs })
    }

    @Test
    fun respetaOffsetYOtrasBanderas() {
        val lyrics = LrcParser.parse("[offset:500]\n[00:02.00] Desplazada")
        assertEquals(1_500L, lyrics.lines.single().timeMs)
        assertEquals("Desplazada", lyrics.lines.single().text)
    }
}
