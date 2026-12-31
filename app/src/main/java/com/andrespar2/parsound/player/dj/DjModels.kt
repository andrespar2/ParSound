package com.andrespar2.parsound.player.dj

import kotlin.math.abs
import kotlin.math.roundToInt

enum class DjEffectType { NONE, RISER, NOISE_SWEEP, IMPACT, FILTER_SWEEP }

object DjStyle {
    const val SMOOTH = 0
    const val ENERGETIC = 1
}

/** Plan de transicion calculado por el DJ virtual para la pareja actual -> siguiente. */
data class DjTransitionPlan(
    val fromIndex: Int,
    val incomingIndex: Int,
    val fromMediaId: String,
    val toMediaId: String,
    val outgoingStartMs: Long,
    val incomingStartMs: Long,
    val fadeMs: Int,
    val incomingSpeed: Float,
    val eqDepth: Float,
    val effect: DjEffectType,
    val score: Float
)

/** Rueda Camelot/Open Key para mezcla armonica. */
object Camelot {
    private val majorNumbers = intArrayOf(8, 3, 10, 5, 12, 7, 2, 9, 4, 11, 6, 1)
    private val minorNumbers = intArrayOf(5, 12, 7, 2, 9, 4, 11, 6, 1, 8, 3, 10)

    fun of(root: Int, mode: Int): String {
        val pitch = ((root % 12) + 12) % 12
        return if (mode == 1) "${minorNumbers[pitch]}A" else "${majorNumbers[pitch]}B"
    }

    private fun parse(code: String): Pair<Int, Char>? {
        if (code.length < 2) return null
        val number = code.dropLast(1).toIntOrNull() ?: return null
        val letter = code.last().uppercaseChar()
        if (number !in 1..12 || letter !in listOf('A', 'B')) return null
        return number to letter
    }

    /** Compatibilidad armonica de 0 a 1. */
    fun compatibility(a: String, b: String): Float {
        val first = parse(a) ?: return 0.5f
        val second = parse(b) ?: return 0.5f
        val diff = abs(first.first - second.first)
        val circular = minOf(diff, 12 - diff)
        val sameLetter = first.second == second.second
        return when {
            circular == 0 && sameLetter -> 1.0f
            circular == 0 -> 0.92f
            circular == 1 && sameLetter -> 0.82f
            circular == 1 -> 0.55f
            circular == 2 && sameLetter -> 0.45f
            circular == 2 -> 0.25f
            else -> 0.15f
        }
    }
}

object DjCompatibility {
    data class MixScore(
        val total: Float,
        val bpmScore: Float,
        val keyScore: Float,
        val energyScore: Float,
        val tempoSpeed: Float,
        val keyCompatible: Boolean,
        val bpmCompatible: Boolean
    )

    /**
     * Evalua si dos canciones encajan bien. No se limita a buscar el BPM mas
     * parecido: combina tempo, tonalidad y energia, y solo propone ajuste de
     * velocidad cuando es pequeno (<= 6,5 %, aproximadamente un semitono).
     */
    fun evaluate(
        bpmA: Float,
        camelotA: String,
        energyA: Float,
        bpmB: Float,
        camelotB: String,
        energyB: Float,
        energetic: Boolean
    ): MixScore {
        val validA = bpmA in 50f..220f
        val validB = bpmB in 50f..220f
        var tempoSpeed = 1f
        val bpmScore: Float
        val bpmCompatible: Boolean
        if (validA && validB) {
            val ratio = bpmB / bpmA
            val rawSpeed = 1f / ratio
            val diff = abs(rawSpeed - 1f)
            bpmCompatible = diff <= 0.065f
            bpmScore = when {
                diff <= 0.02f -> 1f - diff / 0.02f * 0.12f
                diff <= 0.065f -> 0.88f - ((diff - 0.02f) / 0.045f) * 0.43f
                diff <= 0.12f -> 0.20f
                else -> 0.05f
            }
            tempoSpeed = if (bpmCompatible) rawSpeed.coerceIn(0.935f, 1.065f) else 1f
        } else {
            bpmScore = 0.45f
            bpmCompatible = false
        }

        val keyScore = if (camelotA.isNotBlank() && camelotB.isNotBlank()) {
            Camelot.compatibility(camelotA, camelotB)
        } else 0.45f
        val keyCompatible = keyScore >= 0.5f

        val targetEnergy = (energyA + if (energetic) 0.08f else -0.02f).coerceIn(0f, 1f)
        val energyScore = (1f - abs(energyB - targetEnergy) / 0.55f).coerceIn(0.1f, 1f)

        val total = (bpmScore * 0.38f + keyScore * 0.32f + energyScore * 0.30f)
            .coerceIn(0f, 1f)
        return MixScore(
            total = total,
            bpmScore = bpmScore,
            keyScore = keyScore,
            energyScore = energyScore,
            tempoSpeed = tempoSpeed,
            keyCompatible = keyCompatible,
            bpmCompatible = bpmCompatible
        )
    }

    fun bpmRounded(bpm: Float): Float = (bpm * 10f).roundToInt() / 10f
}
