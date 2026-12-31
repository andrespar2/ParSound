package com.andrespar2.parsound.player.dj

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.util.Log
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.random.Random

/**
 * Efectos de transicion 100 % sintetizados en tiempo real (sin recursos con
 * derechos de autor). Se reproducen a bajo volumen en el flujo multimedia para
 * no tapar las voces, con envolventes suaves que evitan cortes bruscos.
 */
@Singleton
class DjEffectPlayer @Inject constructor(
    @ApplicationContext private val context: Context
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val lock = Any()
    private var currentTrack: AudioTrack? = null
    private var lastType: DjEffectType = DjEffectType.NONE

    fun play(type: DjEffectType, intensity: Float = 0.6f, energy: Float = 0.5f) {
        if (type == DjEffectType.NONE) return
        // Variedad: nunca dos transiciones seguidas con el mismo efecto.
        val chosen = if (type == lastType) {
            when (type) {
                DjEffectType.RISER -> DjEffectType.FILTER_SWEEP
                DjEffectType.NOISE_SWEEP -> DjEffectType.RISER
                DjEffectType.IMPACT -> DjEffectType.NOISE_SWEEP
                DjEffectType.FILTER_SWEEP -> DjEffectType.IMPACT
                DjEffectType.NONE -> DjEffectType.NONE
            }
        } else type
        lastType = chosen
        android.util.Log.i(TAG, "Reproduciendo efecto $chosen (intensidad=$intensity)")
        scope.launch {
            runCatching { renderAndPlay(chosen, intensity, energy) }
                .onFailure { Log.w(TAG, "Efecto $chosen no disponible", it) }
        }
    }

    fun stop() {
        synchronized(lock) {
            runCatching {
                currentTrack?.pause()
                currentTrack?.flush()
                currentTrack?.release()
            }
            currentTrack = null
        }
    }

    private suspend fun renderAndPlay(type: DjEffectType, intensity: Float, energy: Float) {
        val samples = synthesize(type, intensity.coerceIn(0f, 1f), energy.coerceIn(0f, 1f))
        if (samples.isEmpty()) return
        val minBuffer = AudioTrack.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        val track = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(SAMPLE_RATE)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build()
            )
            .setBufferSizeInBytes(max(samples.size * 2, minBuffer.coerceAtLeast(4096)))
            .setTransferMode(AudioTrack.MODE_STATIC)
            .build()
        // En MODE_STATIC el estado inicial es STATE_NO_STATIC_DATA hasta escribir.
        if (track.state == AudioTrack.STATE_UNINITIALIZED) {
            Log.w(TAG, "AudioTrack del efecto no se pudo crear")
            track.release()
            return
        }
        synchronized(lock) {
            runCatching { currentTrack?.stop(); currentTrack?.release() }
            currentTrack = track
        }
        val written = track.write(samples, 0, samples.size)
        if (written < 0) {
            Log.w(TAG, "No se pudo escribir el efecto (error=$written)")
            runCatching { track.release() }
            return
        }
        track.setVolume(1f)
        track.play()
        Log.i(TAG, "Efecto $type (${samples.size * 1000 / SAMPLE_RATE} ms)")
        delay(samples.size * 1000L / SAMPLE_RATE + 120L)
        synchronized(lock) {
            if (currentTrack === track) currentTrack = null
        }
        runCatching { track.stop() }
        runCatching { track.release() }
    }

    private fun synthesize(type: DjEffectType, intensity: Float, energy: Float): ShortArray {
        val random = Random(System.nanoTime().toInt() xor type.ordinal)
        val durationSec: Double = when (type) {
            DjEffectType.RISER -> 2.4
            DjEffectType.NOISE_SWEEP -> 2.2
            DjEffectType.IMPACT -> 1.0
            DjEffectType.FILTER_SWEEP -> 2.0
            DjEffectType.NONE -> return ShortArray(0)
        }
        val count = (SAMPLE_RATE * durationSec).toInt()
        val out = ShortArray(count)
        val gain = (0.55f + 0.45f * intensity) * (0.9f + 0.2f * energy)
        var phase = 0.0
        var lowPass = 0.0
        for (i in 0 until count) {
            val t = i.toDouble() / SAMPLE_RATE
            val u = (i.toDouble() / count).coerceIn(0.0, 1.0)
            val sample: Double = when (type) {
                DjEffectType.RISER -> {
                    val freq = 160.0 * (1100.0 / 160.0).pow(u)
                    phase += 2.0 * PI * freq / SAMPLE_RATE
                    val noise = random.nextDouble() * 2.0 - 1.0
                    lowPass += 0.08 * (noise - lowPass)
                    val env = u.pow(1.8) * (1.0 - smoothEnd(u, 0.86))
                    (sin(phase) * 0.55 + lowPass * (0.35 + 0.65 * u)) * env
                }
                DjEffectType.NOISE_SWEEP -> {
                    val noise = random.nextDouble() * 2.0 - 1.0
                    val cutoff = 700.0 + 6500.0 * sin(PI * u).pow(2)
                    val alpha = 1.0 - exp(-2.0 * PI * cutoff / SAMPLE_RATE)
                    lowPass += alpha * (noise - lowPass)
                    val env = sin(PI * u).pow(1.35)
                    lowPass * env
                }
                DjEffectType.IMPACT -> {
                    val freq = 42.0 + 55.0 * exp(-t * 2.4)
                    phase += 2.0 * PI * freq / SAMPLE_RATE
                    val body = sin(phase) * exp(-t * 5.2)
                    val click = (random.nextDouble() * 2.0 - 1.0) * exp(-t * 38.0) * 0.30
                    (body + click) * (1.0 - smoothEnd(u, 0.9))
                }
                DjEffectType.FILTER_SWEEP -> {
                    val freq = 260.0 + 780.0 * sin(PI * u).pow(1.2)
                    phase += 2.0 * PI * freq / SAMPLE_RATE
                    val noise = random.nextDouble() * 2.0 - 1.0
                    val cutoff = 500.0 + 3000.0 * sin(PI * u).pow(2)
                    val alpha = 1.0 - exp(-2.0 * PI * cutoff / SAMPLE_RATE)
                    lowPass += alpha * (noise - lowPass)
                    (sin(phase) * 0.35 + lowPass * 0.55) * sin(PI * u).pow(1.2)
                }
                DjEffectType.NONE -> 0.0
            }
            val baseAmplitude = when (type) {
                DjEffectType.IMPACT -> 0.15
                DjEffectType.RISER -> 0.075
                DjEffectType.NOISE_SWEEP -> 0.065
                DjEffectType.FILTER_SWEEP -> 0.055
                DjEffectType.NONE -> 0.0
            }
            val value = sample * baseAmplitude * gain * 32767.0
            out[i] = value.roundToInt().coerceIn(-32768, 32767).toShort()
        }
        return out
    }

    /** 0 antes del inicio del fade, rampa suave a 1 hasta el final. */
    private fun smoothEnd(u: Double, start: Double): Double {
        if (u <= start) return 0.0
        val x = ((u - start) / (1.0 - start)).coerceIn(0.0, 1.0)
        return 0.5 - 0.5 * cos(PI * x)
    }

    companion object {
        private const val TAG = "ParSoundDj"
        private const val SAMPLE_RATE = 44100
    }
}
