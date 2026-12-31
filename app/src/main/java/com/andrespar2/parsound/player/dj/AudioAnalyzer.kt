package com.andrespar2.parsound.player.dj

import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.util.Log
import com.andrespar2.parsound.data.local.SongAnalysisEntity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.roundToLong
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Analizador musical local, sin dependencias externas ni red.
 *
 * Para ahorrar bateria y tiempo decodifica solo dos segmentos del archivo:
 * la cabecera (BPM, fase de beat, tonalidad, energia e intro) y la cola
 * (deteccion del outro). El PCM se obtiene con MediaCodec a ~11 kHz mono.
 */
object AudioAnalyzer {
    const val VERSION = 2
    const val ANALYSIS_RATE = 11025
    private const val TAG = "ParSoundDj"
    private const val HEAD_SECONDS = 55
    private const val TAIL_SECONDS = 30

    private val major = doubleArrayOf(6.35, 2.23, 3.48, 2.33, 4.38, 4.09, 2.52, 5.19, 2.39, 3.66, 2.29, 2.88)
    private val minor = doubleArrayOf(6.33, 2.68, 3.52, 5.38, 2.60, 3.53, 2.54, 4.75, 3.98, 2.69, 3.34, 3.17)

    data class RawAnalysis(
        val bpm: Float,
        val beatPhaseMs: Long,
        val keyRoot: Int,
        val keyMode: Int,
        val camelot: String,
        val energy: Float,
        val introMs: Long,
        val outroMs: Long,
        val mixInMs: Long,
        val mixOutMs: Long,
        val durationMs: Long
    )

    suspend fun analyze(
        context: Context,
        songId: Long,
        uri: String,
        fallbackDurationMs: Long
    ): SongAnalysisEntity? = withContext(Dispatchers.Default) {
        val started = System.currentTimeMillis()
        val decoded = decode(context, Uri.parse(uri), fallbackDurationMs) ?: return@withContext null
        val features = runCatching {
            analyzeParts(
                head = decoded.head,
                tail = decoded.tail ?: decoded.head,
                tailStartMs = decoded.tailStartMs,
                rate = decoded.sampleRate,
                durationMs = decoded.durationMs
            )
        }.getOrElse {
            Log.w(TAG, "No se pudo analizar $uri", it)
            null
        } ?: return@withContext null
        val entity = SongAnalysisEntity(
            songId = songId,
            bpm = features.bpm,
            beatPhaseMs = features.beatPhaseMs,
            keyRoot = features.keyRoot,
            keyMode = features.keyMode,
            camelot = features.camelot,
            energy = features.energy,
            introMs = features.introMs,
            outroMs = features.outroMs,
            mixInMs = features.mixInMs,
            mixOutMs = features.mixOutMs,
            analyzedAt = System.currentTimeMillis(),
            version = VERSION
        )
        Log.i(
            TAG,
            "Analisis ${entity.songId}: ${"%.1f".format(entity.bpm)} BPM fase=${entity.beatPhaseMs}ms " +
                "clave=${entity.camelot} energia=${"%.2f".format(entity.energy)} " +
                "intro=${entity.introMs} mixIn=${entity.mixInMs} mixOut=${entity.mixOutMs} " +
                "outro=${entity.outroMs} dur=${features.durationMs} en ${System.currentTimeMillis() - started}ms"
        )
        entity
    }

    /** Analisis puro de PCM completo: usado por las pruebas unitarias. */
    fun analyzePcm(pcm: ShortArray, rate: Int): RawAnalysis? {
        if (pcm.size < rate * 6) return null
        val durationMs = (pcm.size * 1000L) / rate
        val tailStartMs = max(0L, durationMs - TAIL_SECONDS * 1000L)
        val tailStartIndex = ((tailStartMs * rate) / 1000L).toInt().coerceIn(0, pcm.size)
        val tail = pcm.copyOfRange(tailStartIndex, pcm.size)
        return analyzeParts(pcm, tail, tailStartMs, rate, durationMs)
    }

    private fun analyzeParts(
        head: ShortArray,
        tail: ShortArray,
        tailStartMs: Long,
        rate: Int,
        durationMs: Long
    ): RawAnalysis? {
        if (head.size < rate * 6) return null
        val hop = 256
        val frames = head.size / hop
        if (frames < 100) return null
        val frameRate = rate.toFloat() / hop

        // 1. Envolvente RMS y ataques.
        val env = FloatArray(frames)
        for (frame in 0 until frames) {
            var sum = 0.0
            val start = frame * hop
            for (i in 0 until hop) {
                val s = head[start + i].toDouble()
                sum += s * s
            }
            env[frame] = sqrt(sum / hop).toFloat()
        }
        val maxEnv = env.maxOrNull()?.coerceAtLeast(1e-4f) ?: 1e-4f
        var rmsSum = 0.0
        for (v in env) rmsSum += v.toDouble() * v
        val averageRms = sqrt(rmsSum / env.size) / 32768.0
        val norm = FloatArray(frames) { env[it] / maxEnv }
        val onset = FloatArray(frames)
        for (i in 1 until frames) {
            val diff = norm[i] - norm[i - 1]
            onset[i] = if (diff > 0f) diff else 0f
        }
        val smooth = FloatArray(frames)
        for (i in 0 until frames) {
            var acc = 0f
            var n = 0
            for (k in max(0, i - 4)..minOf(frames - 1, i + 4)) {
                acc += onset[k]
                n++
            }
            smooth[i] = max(0f, onset[i] - acc / n * 0.45f)
        }

        // 2. BPM por autocorrelacion en 65..185 BPM.
        val minLag = floor(frameRate * 60f / 185f).toInt().coerceAtLeast(2)
        val maxLag = (frameRate * 60f / 65f).toInt().coerceAtLeast(minLag + 2)
        val ac = FloatArray(maxLag + 2)
        for (lag in minLag - 1..minOf(maxLag + 1, frames - 1)) {
            var sum = 0.0
            for (t in lag until frames) sum += smooth[t] * smooth[t - lag]
            ac[lag] = (sum / (frames - lag)).toFloat()
        }
        var bestLag = minLag
        var bestScore = -1f
        for (lag in minLag..maxLag) {
            val score = ac[lag] + 0.5f * ac.getOrElse(lag * 2) { 0f }
            if (score > bestScore) {
                bestScore = score
                bestLag = lag
            }
        }
        val candidateBpm = 60f * frameRate / bestLag
        if (candidateBpm < 92f) {
            val doubleLag = bestLag / 2
            if (doubleLag >= minLag && ac[doubleLag] > ac[bestLag] * 0.88f) bestLag = doubleLag
        } else if (candidateBpm > 165f) {
            val halfLag = bestLag * 2
            if (halfLag <= maxLag && ac[halfLag] > ac[bestLag] * 0.88f) bestLag = halfLag
        }
        val left = ac.getOrElse(bestLag - 1) { ac[bestLag] }
        val center = ac[bestLag]
        val right = ac.getOrElse(bestLag + 1) { ac[bestLag] }
        val denom = left - 2f * center + right
        val delta = if (abs(denom) > 1e-9f) ((left - right) / (2f * denom)).coerceIn(-0.5f, 0.5f) else 0f
        val refinedLag = bestLag + delta
        var bpm = 60f * frameRate / refinedLag
        if (bpm !in 60f..200f) bpm = candidateBpm.coerceIn(60f, 200f)
        bpm = (bpm * 10f).roundToInt() / 10f

        // 3. Fase del beat.
        val beatFrames = frameRate * 60f / bpm
        val beatMs = 60_000f / bpm
        val phaseCount = beatFrames.roundToInt().coerceAtLeast(1)
        var bestPhase = 0
        var bestPhaseScore = -1f
        for (phase in 0 until phaseCount) {
            var sum = 0f
            var count = 0
            var position = phase.toFloat()
            while (position < frames - 1) {
                val idx = position.toInt()
                val frac = position - idx
                sum += smooth[idx] * (1f - frac) + smooth[idx + 1] * frac
                count++
                position += beatFrames
            }
            val score = if (count > 0) sum / count else 0f
            if (score > bestPhaseScore) {
                bestPhaseScore = score
                bestPhase = phase
            }
        }
        val beatMsRounded = beatMs.roundToLong().coerceAtLeast(1L)
        val beatPhaseMs = ((((bestPhase / frameRate) * 1000f).toLong() % beatMsRounded) + beatMsRounded) % beatMsRounded

        // 4. Energia global.
        val onsetMean = smooth.sum() / frames
        val rmsNorm = (averageRms / 0.15).coerceIn(0.0, 1.0).toFloat()
        val onsetNorm = (onsetMean * 12f).coerceIn(0f, 1f)
        val energy = (0.72f * rmsNorm + 0.28f * onsetNorm).coerceIn(0f, 1f)

        // 5. Tonalidad: croma + perfiles de Krumhansl.
        val chroma = computeChroma(head, rate)
        var bestRoot = 0
        var bestMode = 0
        var bestCorrelation = -1.0
        for (mode in 0..1) {
            val profile = if (mode == 0) major else minor
            for (root in 0 until 12) {
                val corr = correlation(chroma, profile, root)
                if (corr > bestCorrelation) {
                    bestCorrelation = corr
                    bestRoot = root
                    bestMode = mode
                }
            }
        }
        val camelot = Camelot.of(bestRoot, bestMode)

        // 6. Intro (cabecera) y outro (cola).
        val headDurationMs = (head.size * 1000L) / rate
        val introCoarse = coarseEnergies(head, rate)
        val introMax = introCoarse.maxOrNull()?.coerceAtLeast(1e-4f) ?: 1e-4f
        var introIdx = 0
        var run = 0
        val introSearchEnd = ((introCoarse.size * 0.8f).toInt()).coerceAtLeast(1)
        for (i in 0 until introSearchEnd) {
            if (introCoarse[i] >= introMax * 0.33f) {
                run++
                if (run >= 2) {
                    introIdx = i - 1
                    break
                }
            } else run = 0
        }
        val introMs = ((introIdx * 500L).coerceAtLeast(0L)).coerceAtMost((headDurationMs - 2000L).coerceAtLeast(0L))

        val tailCoarse = coarseEnergies(tail, rate)
        val tailMax = tailCoarse.maxOrNull()?.coerceAtLeast(1e-4f) ?: 1e-4f
        var lastHigh = tailCoarse.size - 1
        while (lastHigh > 0 && tailCoarse[lastHigh] < tailMax * 0.52f) lastHigh--
        var outroMs = tailStartMs + (lastHigh + 1) * 500L
        outroMs = outroMs.coerceIn((durationMs * 55L) / 100L, (durationMs - 5000L).coerceAtLeast(0L))

        val beatMsDouble = 60_000.0 / bpm
        val mixInMs = quantizeToBar(introMs, beatMsDouble, beatPhaseMs, 4)
            .coerceIn(0L, (durationMs * 0.4f).toLong().coerceAtLeast(0L))
        val mixOutMs = quantizeToBar(outroMs, beatMsDouble, beatPhaseMs, 4)
            .coerceIn((durationMs * 0.5f).toLong(), (durationMs - 3000L).coerceAtLeast(0L))

        return RawAnalysis(
            bpm = bpm,
            beatPhaseMs = beatPhaseMs,
            keyRoot = bestRoot,
            keyMode = bestMode,
            camelot = camelot,
            energy = energy,
            introMs = introMs,
            outroMs = outroMs,
            mixInMs = mixInMs,
            mixOutMs = mixOutMs,
            durationMs = durationMs
        )
    }

    private fun coarseEnergies(pcm: ShortArray, rate: Int): FloatArray {
        val coarseHop = rate / 2
        val count = (pcm.size / coarseHop).coerceAtLeast(1)
        val coarse = FloatArray(count)
        for (i in 0 until count) {
            var sum = 0.0
            val start = i * coarseHop
            val end = minOf(start + coarseHop, pcm.size)
            for (j in start until end) {
                val s = pcm[j].toDouble()
                sum += s * s
            }
            coarse[i] = sqrt(sum / (end - start).coerceAtLeast(1)).toFloat()
        }
        return coarse
    }

    private fun quantizeToBar(ms: Long, beatMs: Double, phaseMs: Long, beatsPerBar: Int): Long {
        val barMs = beatMs * beatsPerBar
        if (barMs <= 1.0) return ms
        val relative = ms - phaseMs
        val bars = Math.round(relative / barMs)
        return (phaseMs + bars * barMs).toLong().coerceAtLeast(0L)
    }

    private fun correlation(chroma: DoubleArray, profile: DoubleArray, root: Int): Double {
        val n = 12
        var meanC = 0.0
        var meanP = 0.0
        for (i in 0 until n) {
            meanC += chroma[i]
            meanP += profile[i]
        }
        meanC /= n
        meanP /= n
        var num = 0.0
        var denC = 0.0
        var denP = 0.0
        for (i in 0 until n) {
            val c = chroma[(i + root) % n] - meanC
            val p = profile[i] - meanP
            num += c * p
            denC += c * c
            denP += p * p
        }
        val den = sqrt(denC * denP)
        return if (den > 1e-12) num / den else 0.0
    }

    private fun computeChroma(pcm: ShortArray, rate: Int): DoubleArray {
        val chroma = DoubleArray(12)
        val n = 4096
        if (pcm.size < n * 2) return chroma
        val window = DoubleArray(n) { 0.5 - 0.5 * cos(2.0 * PI * it / (n - 1)) }
        val usable = minOf(pcm.size, rate * 45)
        val step = max(n, usable / 50)
        val re = DoubleArray(n)
        val im = DoubleArray(n)
        var pos = 0
        var frameCount = 0
        while (pos + n <= usable && frameCount < 50) {
            var energy = 0.0
            for (i in 0 until n) {
                val v = pcm[pos + i].toDouble()
                energy += v * v
            }
            if (sqrt(energy / n) > 220.0) {
                for (i in 0 until n) {
                    re[i] = pcm[pos + i] * window[i]
                    im[i] = 0.0
                }
                fft(re, im)
                for (midi in 45..88) {
                    val freq = 440.0 * 2.0.pow((midi - 69) / 12.0)
                    val center = (freq * n / rate).roundToInt()
                    if (center <= 1 || center >= n / 2 - 1) continue
                    var mag = 0.0
                    for (k in (center - 1)..(center + 1)) {
                        mag += sqrt(re[k] * re[k] + im[k] * im[k])
                    }
                    chroma[midi % 12] += mag
                }
                frameCount++
            }
            pos += step
        }
        var maxChroma = 0.0
        for (v in chroma) maxChroma = max(maxChroma, v)
        if (maxChroma > 0.0) for (i in 0 until 12) chroma[i] /= maxChroma
        return chroma
    }

    private fun fft(re: DoubleArray, im: DoubleArray) {
        val n = re.size
        var j = 0
        for (i in 1 until n) {
            var bit = n shr 1
            while (j and bit != 0) {
                j = j xor bit
                bit = bit shr 1
            }
            j = j xor bit
            if (i < j) {
                val tr = re[i]; re[i] = re[j]; re[j] = tr
                val ti = im[i]; im[i] = im[j]; im[j] = ti
            }
        }
        var len = 2
        while (len <= n) {
            val angle = -2.0 * PI / len
            val wLenRe = cos(angle)
            val wLenIm = sin(angle)
            var i = 0
            while (i < n) {
                var wRe = 1.0
                var wIm = 0.0
                for (k in 0 until len / 2) {
                    val uRe = re[i + k]
                    val uIm = im[i + k]
                    val vRe = re[i + k + len / 2] * wRe - im[i + k + len / 2] * wIm
                    val vIm = re[i + k + len / 2] * wIm + im[i + k + len / 2] * wRe
                    re[i + k] = uRe + vRe
                    im[i + k] = uIm + vIm
                    re[i + k + len / 2] = uRe - vRe
                    im[i + k + len / 2] = uIm - vIm
                    val nextRe = wRe * wLenRe - wIm * wLenIm
                    wIm = wRe * wLenIm + wIm * wLenRe
                    wRe = nextRe
                }
                i += len
            }
            len = len shl 1
        }
    }

    private data class Decoded(
        val head: ShortArray,
        val tail: ShortArray?,
        val tailStartMs: Long,
        val sampleRate: Int,
        val durationMs: Long
    )

    private fun decode(context: Context, uri: Uri, fallbackDurationMs: Long): Decoded? {
        val probe = MediaMetadataProbe.read(context, uri)
        val durationMs = probe.durationMs.takeIf { it > 0L } ?: fallbackDurationMs
        val outRate = minOf(probe.sampleRate.takeIf { it > 0 } ?: ANALYSIS_RATE, ANALYSIS_RATE)
        if (durationMs in 1..((HEAD_SECONDS + TAIL_SECONDS + 8) * 1000L)) {
            val full = decodeSegment(context, uri, 0L, durationMs + 1000L, outRate, maxSeconds = 420) ?: return null
            if (full.size < outRate * 6) return null
            val realDuration = if (durationMs > 0) durationMs else (full.size * 1000L) / outRate
            val tailStartMs = max(0L, realDuration - TAIL_SECONDS * 1000L)
            val tailStartIndex = ((tailStartMs * outRate) / 1000L).toInt().coerceIn(0, full.size)
            return Decoded(full, full.copyOfRange(tailStartIndex, full.size), tailStartMs, outRate, realDuration)
        }
        if (durationMs <= 0L) {
            val full = decodeSegment(context, uri, 0L, 0L, outRate, maxSeconds = 420) ?: return null
            if (full.size < outRate * 6) return null
            val realDuration = (full.size * 1000L) / outRate
            val tailStartMs = max(0L, realDuration - TAIL_SECONDS * 1000L)
            val tailStartIndex = ((tailStartMs * outRate) / 1000L).toInt().coerceIn(0, full.size)
            return Decoded(full, full.copyOfRange(tailStartIndex, full.size), tailStartMs, outRate, realDuration)
        }
        val headSamples = decodeSegment(context, uri, 0L, HEAD_SECONDS * 1000L, outRate, HEAD_SECONDS + 2)
            ?: return null
        if (headSamples.size < outRate * 6) return null
        val tailStartMs = max(0L, durationMs - TAIL_SECONDS * 1000L)
        val tailStartUs = tailStartMs * 1000L
        val tailSamples = decodeSegment(context, uri, tailStartUs, durationMs - tailStartMs, outRate, TAIL_SECONDS + 3)
            ?: headSamples.copyOfRange(
                max(0, headSamples.size - TAIL_SECONDS * outRate),
                headSamples.size
            )
        return Decoded(headSamples, tailSamples, tailStartMs, outRate, durationMs)
    }

    private data class Probe(val durationMs: Long, val sampleRate: Int)

    private object MediaMetadataProbe {
        fun read(context: Context, uri: Uri): Probe {
            val extractor = MediaExtractor()
            return try {
                extractor.setDataSource(context, uri, null)
                for (i in 0 until extractor.trackCount) {
                    val format = extractor.getTrackFormat(i)
                    val mime = format.getString(MediaFormat.KEY_MIME) ?: continue
                    if (mime.startsWith("audio/")) {
                        val duration = if (format.containsKey(MediaFormat.KEY_DURATION)) {
                            format.getLong(MediaFormat.KEY_DURATION) / 1000L
                        } else 0L
                        val rate = if (format.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                            format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                        } else 0
                        return Probe(duration, rate)
                    }
                }
                Probe(0L, 0)
            } catch (_: Exception) {
                Probe(0L, 0)
            } finally {
                runCatching { extractor.release() }
            }
        }
    }

    /** Decodifica un segmento concreto (startUs..startUs+maxDurationMs) a PCM mono. */
    private fun decodeSegment(
        context: Context,
        uri: Uri,
        startUs: Long,
        maxDurationMs: Long,
        outRate: Int,
        maxSeconds: Int
    ): ShortArray? {
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        try {
            extractor.setDataSource(context, uri, null)
            var trackIndex = -1
            var format: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val candidate = extractor.getTrackFormat(i)
                val mime = candidate.getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("audio/")) {
                    trackIndex = i
                    format = candidate
                    break
                }
            }
            if (trackIndex < 0 || format == null) return null
            extractor.selectTrack(trackIndex)
            if (startUs > 0L) extractor.seekTo(startUs, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
            val mime = format.getString(MediaFormat.KEY_MIME) ?: return null
            val initialRate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE).takeIf { it > 0 } ?: outRate
            var channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT).takeIf { it > 0 } ?: 1
            var ratio = initialRate.toDouble() / outRate
            val maxOut = maxSeconds * outRate
            val output = ShortArray(maxOut)
            var outCount = 0
            var acc = 0.0
            var accCount = 0
            val stopAtUs = if (maxDurationMs > 0L) startUs + maxDurationMs * 1000L else Long.MAX_VALUE
            codec = MediaCodec.createDecoderByType(mime)
            codec.configure(format, null, null, 0)
            codec.start()
            var inputDone = false
            var outputDone = false
            val info = MediaCodec.BufferInfo()
            while (!outputDone && outCount < maxOut) {
                if (!inputDone) {
                    val inIndex = codec.dequeueInputBuffer(10_000L)
                    if (inIndex >= 0) {
                        val input = codec.getInputBuffer(inIndex)
                        if (input != null) {
                            val size = extractor.readSampleData(input, 0)
                            val sampleTime = extractor.sampleTime
                            if (size < 0 || sampleTime > stopAtUs) {
                                codec.queueInputBuffer(
                                    inIndex, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM
                                )
                                inputDone = true
                            } else {
                                codec.queueInputBuffer(inIndex, 0, size, sampleTime, 0)
                                extractor.advance()
                            }
                        }
                    }
                }
                when (val outIndex = codec.dequeueOutputBuffer(info, 10_000L)) {
                    MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val outFormat = codec.outputFormat
                        val newRate = outFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                        val newChannels = outFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                        if (newRate > 0) ratio = newRate.toDouble() / outRate
                        if (newChannels > 0) channels = newChannels
                    }
                    MediaCodec.INFO_TRY_AGAIN_LATER -> Unit
                    else -> if (outIndex >= 0) {
                        if (info.size > 0) {
                            val buffer = codec.getOutputBuffer(outIndex)
                            if (buffer != null) {
                                buffer.position(info.offset)
                                buffer.limit(info.offset + info.size)
                                val shorts = buffer.order(ByteOrder.nativeOrder()).asShortBuffer()
                                val total = shorts.remaining()
                                val sampleFrames = total / channels
                                var index = 0
                                for (f in 0 until sampleFrames) {
                                    var sum = 0
                                    for (c in 0 until channels) {
                                        sum += shorts.get(index++).toInt()
                                    }
                                    val sample = sum.toDouble() / channels
                                    if (ratio <= 1.0001) {
                                        if (outCount < maxOut) {
                                            output[outCount++] = sample.roundToInt()
                                                .coerceIn(-32768, 32767).toShort()
                                        }
                                    } else {
                                        acc += sample
                                        accCount++
                                        if (accCount >= ratio) {
                                            if (outCount < maxOut) {
                                                output[outCount++] = (acc / accCount).roundToInt()
                                                    .coerceIn(-32768, 32767).toShort()
                                            }
                                            acc = 0.0
                                            accCount = 0
                                        }
                                    }
                                }
                            }
                        }
                        codec.releaseOutputBuffer(outIndex, false)
                        if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) {
                            outputDone = true
                        }
                    }
                }
            }
            if (outCount < outRate * 6) {
                Log.w(TAG, "Segmento demasiado corto ($outCount muestras) en $uri")
                return null
            }
            return output.copyOf(outCount)
        } catch (error: Exception) {
            Log.w(TAG, "No se pudo decodificar $uri: ${error.message}")
            return null
        } finally {
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
            runCatching { extractor.release() }
        }
    }

    internal fun normalizedBpm(bpm: Float): Float = bpm.coerceIn(60f, 200f)
}
