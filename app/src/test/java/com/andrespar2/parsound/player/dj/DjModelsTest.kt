package com.andrespar2.parsound.player.dj

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.sin
import kotlin.random.Random

class DjModelsTest {
    @Test
    fun camelotConoceLosDoceMayoresYMenores() {
        assertEquals("8B", Camelot.of(0, 0))   // Do mayor
        assertEquals("5A", Camelot.of(0, 1))   // Do menor
        assertEquals("8A", Camelot.of(9, 1))   // La menor
        assertEquals("11B", Camelot.of(9, 0))  // La mayor
        assertEquals("1B", Camelot.of(11, 0))  // Si mayor
        assertEquals("1A", Camelot.of(8, 1))   // Sol sostenido menor
    }

    @Test
    fun compatibilidadArmonicaOrdenaRelativasYVecinas() {
        assertEquals(1f, Camelot.compatibility("8B", "8B"))
        assertTrue(Camelot.compatibility("8B", "8A") > 0.9f)
        assertTrue(Camelot.compatibility("8B", "9B") > 0.8f)
        assertTrue(Camelot.compatibility("8B", "8B") > Camelot.compatibility("8B", "11A"))
    }

    @Test
    fun tempoSoloSeAjustaDentroDeUnSemitono() {
        val compatible = DjCompatibility.evaluate(120f, "8B", 0.5f, 124f, "8B", 0.55f, energetic = false)
        assertTrue(compatible.bpmCompatible)
        assertEquals(120f / 124f, compatible.tempoSpeed, 0.0001f)
        val incompatible = DjCompatibility.evaluate(90f, "8B", 0.5f, 150f, "8B", 0.5f, energetic = false)
        assertFalse(incompatible.bpmCompatible)
        assertEquals(1f, incompatible.tempoSpeed, 0.0001f)
        assertTrue(compatible.total > incompatible.total)
    }
}

class AudioAnalyzerTest {
    private fun clickTrack(bpm: Float, seconds: Int, rate: Int = AudioAnalyzer.ANALYSIS_RATE): ShortArray {
        val samples = ShortArray(rate * seconds)
        val random = Random(7)
        val beat = 60.0 / bpm
        var beatIndex = 0
        while (beatIndex * beat < seconds) {
            val start = (beatIndex * beat * rate).toInt()
            val clickLen = (rate * 0.045).toInt()
            for (i in 0 until clickLen) {
                val pos = start + i
                if (pos >= samples.size) break
                val env = exp(-i / (rate * 0.012))
                val noise = random.nextDouble() * 2 - 1
                val value = (sin(2 * PI * 90.0 * i / rate) * 0.6 + noise * 0.6) * env * 14000
                samples[pos] = (samples[pos].toInt() + value.toInt()).coerceIn(-32768, 32767).toShort()
            }
            beatIndex++
        }
        // Ruido de fondo suave para que no sea silencio digital.
        for (i in samples.indices) {
            samples[i] = (samples[i].toInt() + (random.nextDouble() * 200 - 100).toInt()).toShort()
        }
        return samples
    }

    @Test
    fun detectaBpmDePistaDeClicks() {
        for (expected in listOf(95f, 120f, 128f, 150f)) {
            val pcm = clickTrack(expected, 40)
            val result = AudioAnalyzer.analyzePcm(pcm, AudioAnalyzer.ANALYSIS_RATE)
            assertTrue("sin resultado para $expected", result != null)
            val bpm = result!!.bpm
            assertTrue("BPM $bpm lejos de $expected", abs(bpm - expected) < 2.5f)
            assertTrue(result.energy > 0.05f)
            assertTrue(result.camelot.endsWith("A") || result.camelot.endsWith("B"))
        }
    }

    @Test
    fun detectaTonalidadDeUnAcordeDeDoMayor() {
        val rate = AudioAnalyzer.ANALYSIS_RATE
        val seconds = 30
        val pcm = ShortArray(rate * seconds)
        val freqs = listOf(130.81, 164.81, 196.00, 261.63, 329.63) // Do mayor
        for (i in pcm.indices) {
            val t = i.toDouble() / rate
            var value = 0.0
            for (f in freqs) value += sin(2 * PI * f * t)
            value = value / freqs.size * 0.55 * 32767
            pcm[i] = value.toInt().coerceIn(-32768, 32767).toShort()
        }
        val result = AudioAnalyzer.analyzePcm(pcm, rate)
        assertTrue(result != null)
        assertEquals(0, result!!.keyRoot)
        assertEquals(0, result.keyMode)
        assertEquals("8B", result.camelot)
    }
}
