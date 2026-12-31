package com.andrespar2.parsound.data.lyrics

data class LyricLine(val timeMs: Long, val text: String)

data class Lyrics(
    val lines: List<LyricLine>,
    val synced: Boolean
) {
    fun currentIndex(positionMs: Long): Int {
        if (lines.isEmpty() || !synced) return 0
        var result = -1
        for (index in lines.indices) {
            if (lines[index].timeMs <= positionMs) result = index else break
        }
        return result.coerceAtLeast(0)
    }

    /** Texto plano ya limpio, util para compartir o mostrar sin tiempos. */
    fun plainText(): String = lines.joinToString("\n") { it.text }
}

/**
 * Parser LRC tolerante. Conserva los tiempos para la sincronizacion, pero la
 * capa de presentacion solo recibe el texto limpio: sin etiquetas de tiempo,
 * sin etiquetas LRC enriquecidas y sin metadatos tecnicos.
 */
object LrcParser {
    // [mm:ss], [mm:ss.xx], [mm:ss.xxx], [mm:ss:xx] y horas [hh:mm:ss.xx].
    // Las horas solo se reconocen si la fraccion usa punto o coma para no
    // confundir [mm:ss:cc] (centesimas) con horas.
    private val lineTimeTag = Regex(
        "\\[(?:(\\d{1,2}):(?=\\d{2}:\\d{2}[.,]\\d))?(\\d{1,3}):(\\d{2})(?:[.,:](\\d{1,3}))?]"
    )
    private val inlineTimeTag = Regex(
        "<(?:\\d{1,2}:)?\\d{1,3}:\\d{2}(?:[.,:]\\d{1,3})?>"
    )
    private val metadataTag = Regex(
        "^\\[[a-zA-Z]{1,20}:[^\\]]*]$"
    )
    private val offsetTag = Regex("\\[offset:([+-]?\\d+)]", RegexOption.IGNORE_CASE)
    private val controlChars = Regex("[\\u0000\\uFEFF\\u200B\\u200E\\u200F]")

    fun parse(raw: String?): Lyrics {
        if (raw.isNullOrBlank()) return Lyrics(emptyList(), false)
        val normalized = raw.replace("\r\n", "\n").replace('\r', '\n')
        val offset = offsetTag.find(normalized)?.groupValues?.getOrNull(1)?.toLongOrNull() ?: 0L
        val parsed = ArrayList<LyricLine>()
        var hasTimestamps = false

        normalized.lineSequence().forEach { rawLine ->
            val line = controlChars.replace(rawLine, "").trim()
            if (line.isEmpty()) return@forEach
            val matches = lineTimeTag.findAll(line).toList()
            if (matches.isEmpty()) {
                if (metadataTag.matches(line)) return@forEach
                val text = cleanText(inlineTimeTag.replace(line, ""))
                if (text.isNotEmpty()) parsed.add(LyricLine(0L, text))
            } else {
                hasTimestamps = true
                parseTimedLine(line, matches, offset, parsed)
            }
        }

        val lines = if (hasTimestamps) {
            // Los tiempos que preceden a los metadatos o a lineas sueltas sin
            // tiempo se descartan para no mostrar texto sin sincronizar.
            parsed.filter { it.timeMs != Long.MIN_VALUE }.sortedBy { it.timeMs }
        } else {
            parsed.mapIndexed { index, line -> line.copy(timeMs = index.toLong()) }
        }
        return Lyrics(lines, hasTimestamps)
    }

    private fun parseTimedLine(
        line: String,
        matches: List<MatchResult>,
        offset: Long,
        out: MutableList<LyricLine>
    ) {
        val prefixIsEmpty = matches.first().range.first == 0
        val consecutivePrefix = prefixIsEmpty && matches.zipWithNext().all { (a, b) ->
            b.range.first == a.range.last + 1
        }
        if (consecutivePrefix) {
            // Formato clasico [t1][t2]texto: todos los tiempos comparten el texto.
            val text = cleanText(inlineTimeTag.replace(line.substring(matches.last().range.last + 1), ""))
            if (text.isNotEmpty()) {
                matches.forEach { match ->
                    out.add(LyricLine(timeOf(match, offset), text))
                }
            }
            return
        }
        // Formato roto con varias lineas pegadas: [t1]texto1[t2]texto2...
        if (!prefixIsEmpty) {
            val leading = cleanText(inlineTimeTag.replace(line.substring(0, matches.first().range.first), ""))
            if (leading.isNotEmpty()) {
                out.add(LyricLine(timeOf(matches.first(), offset), leading))
            }
        }
        matches.forEachIndexed { index, match ->
            val start = match.range.last + 1
            val end = matches.getOrNull(index + 1)?.range?.first ?: line.length
            if (end > start) {
                val text = cleanText(inlineTimeTag.replace(line.substring(start, end), ""))
                if (text.isNotEmpty()) {
                    out.add(LyricLine(timeOf(match, offset), text))
                }
            }
        }
    }

    private fun timeOf(match: MatchResult, offset: Long): Long {
        val hours = match.groupValues[1].toLongOrNull() ?: 0L
        val minutes = match.groupValues[2].toLongOrNull() ?: 0L
        val seconds = match.groupValues[3].toLongOrNull() ?: 0L
        val fractionRaw = match.groupValues[4]
        val fraction = when (fractionRaw.length) {
            0 -> 0L
            1 -> fractionRaw.toLongOrNull()?.times(100) ?: 0L
            2 -> fractionRaw.toLongOrNull()?.times(10) ?: 0L
            else -> fractionRaw.take(3).toLongOrNull() ?: 0L
        }
        val total = hours * 3_600_000L + minutes * 60_000L + seconds * 1_000L + fraction
        return (total - offset).coerceAtLeast(0L)
    }

    private fun cleanText(value: String): String {
        var text = inlineTimeTag.replace(value, "")
        // Etiquetas de tiempo residuales con espacios intermedios.
        text = lineTimeTag.replace(text, "")
        // Etiquetas tecnicas que algunos archivos incrustan como texto.
        text = metadataTag.replace(text, "")
        text = controlChars.replace(text, "")
        // Un LRC puede traer el prefijo de idioma "es: texto" de algunas fuentes.
        return text.replace(Regex("\\s+"), " ").trim()
    }
}
