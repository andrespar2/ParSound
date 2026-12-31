package com.andrespar2.parsound.player.dj

import android.content.Context
import com.andrespar2.parsound.data.local.AnalysisDao
import com.andrespar2.parsound.data.local.SongAnalysisEntity
import com.andrespar2.parsound.data.local.SongEntity
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.random.Random

data class DjSettings(
    val enabled: Boolean = false,
    val transitionMs: Int = 8000,
    val intensity: Float = 0.6f,
    val energetic: Boolean = false,
    val effectsEnabled: Boolean = true,
    val effectFrequency: Float = 0.35f
)

@Singleton
class DjEngine @Inject constructor(
    @ApplicationContext private val context: Context,
    private val analysisDao: AnalysisDao
) {
    private val analysisMutex = Mutex()
    private var lastEffect: DjEffectType = DjEffectType.NONE
    private var lastHadEffect: Boolean = false

    suspend fun getOrAnalyze(song: SongEntity): SongAnalysisEntity? {
        val cached = analysisDao.get(song.id)
        if (cached != null && cached.version == AudioAnalyzer.VERSION &&
            (song.modifiedAt <= 0L || cached.analyzedAt >= song.modifiedAt)
        ) {
            return cached
        }
        return analysisMutex.withLock {
            val again = analysisDao.get(song.id)
            if (again != null && again.version == AudioAnalyzer.VERSION &&
                (song.modifiedAt <= 0L || again.analyzedAt >= song.modifiedAt)
            ) {
                return@withLock again
            }
            if (song.uri.isBlank()) return@withLock null
            val fresh = AudioAnalyzer.analyze(context, song.id, song.uri, song.durationMs)
            if (fresh != null) {
                runCatching { analysisDao.upsert(fresh) }
            } else {
                android.util.Log.w("ParSoundDj", "Sin datos de analisis para ${song.title} (${song.uri})")
            }
            fresh
        }
    }

    suspend fun analyze(songs: List<SongEntity>): List<SongAnalysisEntity?> =
        songs.map { runCatching { getOrAnalyze(it) }.getOrNull() }

    suspend fun analysisFor(songId: Long): SongAnalysisEntity? = analysisDao.get(songId)

    suspend fun clearAnalysis() = analysisDao.clear()

    /**
     * Elige, entre las proximas canciones, la que mejor encaja con la actual.
     * Devuelve el indice en la cola solo si la mejora merece la pena; si no,
     * se respeta el orden elegido por el usuario.
     */
    fun pickBetterCandidate(
        currentIndex: Int,
        currentBpm: Float,
        currentCamelot: String,
        currentEnergy: Float,
        currentDurationMs: Long,
        candidates: List<Candidate>,
        settings: DjSettings
    ): Int? {
        if (candidates.size < 2) return null
        val first = candidates.first()
        if (abs(first.queueIndex - (currentIndex + 1)) > 0) return null
        fun score(candidate: Candidate): DjCompatibility.MixScore {
            val c = candidate.analysis
            return DjCompatibility.evaluate(
                bpmA = currentBpm,
                camelotA = currentCamelot,
                energyA = currentEnergy,
                bpmB = c?.validBpm ?: 0f,
                camelotB = c?.camelot.orEmpty(),
                energyB = c?.energy ?: 0.5f,
                energetic = settings.energetic
            )
        }
        val firstScore = score(first)
        var best = first
        var bestScore = firstScore
        for (candidate in candidates.drop(1)) {
            if (candidate.analysis == null) continue
            val s = score(candidate)
            // Solo se adelanta una cancion si es claramente mejor y compatible.
            val compatible = s.bpmCompatible || (s.keyScore >= 0.82f && s.energyScore >= 0.6f)
            if (compatible && s.total > bestScore.total + 0.10f) {
                best = candidate
                bestScore = s
            }
        }
        return if (best !== first) best.queueIndex else null
    }

    data class Candidate(
        val queueIndex: Int,
        val analysis: SongAnalysisEntity?
    )

    /**
     * Construye el plan de transicion entre dos canciones usando el analisis
     * disponible. Si faltan datos devuelve un plan seguro (fundido corto al
     * final, sin cambio de tempo ni EQ).
     */
    fun buildPlan(
        fromIndex: Int,
        incomingIndex: Int,
        fromSong: SongEntity,
        toSong: SongEntity,
        a: SongAnalysisEntity?,
        b: SongAnalysisEntity?,
        settings: DjSettings
    ): DjTransitionPlan {
        val durA = (fromSong.durationMs.takeIf { it > 0L } ?: a?.mixOutMs ?: 0L)
        val durB = (toSong.durationMs.takeIf { it > 0L } ?: 0L)
        val mix = DjCompatibility.evaluate(
            bpmA = a?.validBpm ?: 0f,
            camelotA = a?.camelot.orEmpty(),
            energyA = a?.energy ?: 0.45f,
            bpmB = b?.validBpm ?: 0f,
            camelotB = b?.camelot.orEmpty(),
            energyB = b?.energy ?: 0.45f,
            energetic = settings.energetic
        )
        val baseFade = settings.transitionMs.coerceIn(2000, 16000)
        val styleFactor = if (settings.energetic) 0.85f else 1.12f
        var fadeMs = (baseFade * styleFactor).roundToInt().coerceIn(2000, 16000)
        if (durA > 0L) fadeMs = min(fadeMs, (durA * 0.45f).toInt().coerceAtLeast(1500))
        if (durB > 0L) fadeMs = min(fadeMs, (durB * 0.55f).toInt().coerceAtLeast(1500))
        val fadeMsFinal = fadeMs.coerceAtLeast(1200)

        val hasAnalysisA = a != null && a.validBpm > 0f
        val hasAnalysisB = b != null && b.validBpm > 0f
        var outgoingStart: Long
        var incomingStart: Long
        if (hasAnalysisA && durA > 0L) {
            val beatMsA = 60_000.0 / a!!.validBpm
            val maxStart = (durA - fadeMsFinal - 400L).coerceAtLeast(0L)
            val preferred = min(a.mixOutMs, maxStart).coerceAtLeast((durA * 0.45f).toLong())
            outgoingStart = quantizeToBar(preferred, beatMsA, a.beatPhaseMs)
                .coerceIn(0L, maxStart.coerceAtLeast(0L))
            if (outgoingStart <= 0L) outgoingStart = maxStart
        } else {
            outgoingStart = if (durA > 0L) (durA - fadeMsFinal - 1200L).coerceAtLeast(0L) else 0L
        }
        if (hasAnalysisB) {
            val beatMsB = 60_000.0 / b!!.validBpm
            val maxStart = if (durB > 0L) (durB - fadeMsFinal - 800L).coerceAtLeast(0L) else Long.MAX_VALUE
            val preferred = b.mixInMs.coerceAtLeast(0L)
            incomingStart = quantizeToBar(preferred, beatMsB, b.beatPhaseMs)
                .coerceIn(0L, maxStart.coerceAtMost(durB.coerceAtLeast(0L)))
            if (durB > 0L && incomingStart > (durB * 0.35f).toLong()) incomingStart = 0L
        } else {
            incomingStart = 0L
        }

        val bothAnalyzed = hasAnalysisA && hasAnalysisB
        val goodMatch = bothAnalyzed && mix.bpmCompatible && mix.keyCompatible
        val eqDepth = when {
            !bothAnalyzed -> 0f
            goodMatch -> (settings.intensity * 0.95f).coerceIn(0.1f, 0.95f)
            mix.bpmCompatible -> (settings.intensity * 0.55f).coerceIn(0f, 0.6f)
            else -> 0f
        }
        val incomingSpeed = if (hasAnalysisA && hasAnalysisB && mix.bpmCompatible) mix.tempoSpeed else 1f

        // Efecto ocasional: nunca en todas las transiciones y solo si encajan.
        var effect = DjEffectType.NONE
        val effectThreshold = settings.effectFrequency.coerceIn(0f, 1f) *
            (if (settings.energetic) 0.62f else 0.5f)
        val eligible = settings.effectsEnabled && bothAnalyzed && goodMatch &&
            mix.total >= 0.55f && mix.energyScore >= 0.3f
        if (eligible) {
            val probability = effectThreshold * (if (lastHadEffect) 0.35f else 1f)
            if (Random.nextFloat() < probability) {
                effect = chooseEffect(mix, a?.energy ?: 0.5f, b?.energy ?: 0.5f)
            }
        }
        lastHadEffect = effect != DjEffectType.NONE

        return DjTransitionPlan(
            fromIndex = fromIndex,
            incomingIndex = incomingIndex,
            fromMediaId = fromSong.id.toString(),
            toMediaId = toSong.id.toString(),
            outgoingStartMs = outgoingStart,
            incomingStartMs = incomingStart,
            fadeMs = fadeMsFinal,
            incomingSpeed = incomingSpeed,
            eqDepth = eqDepth,
            effect = effect,
            score = mix.total
        )
    }

    private fun chooseEffect(
        mix: DjCompatibility.MixScore,
        energyA: Float,
        energyB: Float
    ): DjEffectType {
        val options = ArrayList<Pair<DjEffectType, Float>>()
        when {
            energyB > energyA + 0.06f -> options.add(DjEffectType.RISER to 1.6f)
            energyA > 0.58f -> options.add(DjEffectType.IMPACT to 1.2f)
            else -> options.add(DjEffectType.NOISE_SWEEP to 1.3f)
        }
        options.add(DjEffectType.NOISE_SWEEP to 1.0f)
        options.add(DjEffectType.FILTER_SWEEP to 1.0f)
        if (mix.keyScore >= 0.8f) options.add(DjEffectType.RISER to 0.6f)
        if (energyA > 0.45f) options.add(DjEffectType.IMPACT to 0.6f)
        // Evita repetir el efecto anterior.
        val filtered = options.filter { it.first != lastEffect }.ifEmpty { options }
        val total = filtered.sumOf { it.second.toDouble() }.toFloat()
        var roll = Random.nextFloat() * total
        for ((type, weight) in filtered) {
            roll -= weight
            if (roll <= 0f) {
                lastEffect = type
                return type
            }
        }
        val fallback = filtered.last().first
        lastEffect = fallback
        return fallback
    }

    private fun quantizeToBar(ms: Long, beatMs: Double, phaseMs: Long): Long {
        val barMs = beatMs * 4.0
        if (barMs <= 1.0 || ms <= 0L) return ms.coerceAtLeast(0L)
        val relative = ms - phaseMs
        val bars = Math.round(relative / barMs).toDouble()
        val quantized = (phaseMs + bars * barMs).toLong()
        return if (quantized < 0L) 0L else quantized
    }
}
