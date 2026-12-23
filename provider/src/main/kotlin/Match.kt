package io.exempale.provider

import java.util.Locale

/**
 * Сопоставление записей между сервисами по мотивам spotDL: название, исполнитель, альбом,
 * продолжительность и версия композиции. ISRC в выдаче YouTube Music недоступен, поэтому
 * точное совпадение кода используется только когда обе стороны его сообщили.
 */
object TrackMatch {
    private val VERSION_WORDS =
        listOf(
            "remix", "extended", "live", "acoustic", "cover", "instrumental", "karaoke",
            "sped up", "slowed", "reverb", "nightcore", "demo", "radio edit", "version",
            "ремикс", "концерт", "акустика", "кавер",
        )

    private fun overlap(a: List<String>, b: List<String>): Double {
        if (a.isEmpty() || b.isEmpty()) return 0.0
        val sa = a.toSet()
        val sb = b.toSet()
        val common = sa.intersect(sb).size.toDouble()
        return common / maxOf(sa.size, sb.size)
    }

    // Версии ищем в сыром заголовке: matchText срезает скобки вместе с «(Remix)».
    private fun versionTags(title: String) = VERSION_WORDS.filter { title.lowercase(Locale.ROOT).contains(it) }

    /** Оценка соответствия записи кандидату: 1.0 — полное совпадение, < ~0.6 — не то. */
    fun score(origin: Remote, candidate: Remote): Double {
        val originCode = origin.isrc?.trim()?.takeIf { it.isNotEmpty() }
        val candidateCode = candidate.isrc?.trim()?.takeIf { it.isNotEmpty() }
        if (originCode != null && candidateCode != null)
            return if (originCode.equals(candidateCode, ignoreCase = true)) 1.0 else 0.0
        val titleTokens = matchTokens(origin.title)
        val candidateTokens = matchTokens(candidate.title)
        var value = overlap(titleTokens, candidateTokens)
        if (value == 0.0) return 0.0

        // Исполнитель: совпадение хотя бы одного значимого токена обязательно.
        val originArtists = origin.performers.map { it.name }.filter { it.isNotBlank() }.ifEmpty { listOf(origin.artist) }
        val candidateArtists = candidate.performers.map { it.name }.filter { it.isNotBlank() }.ifEmpty { listOf(candidate.artist) }
        val artistMatch = originArtists.any { o ->
            val tokens = matchTokens(o).filter { it.length > 2 }
            tokens.isEmpty() || candidateArtists.any { c -> overlap(tokens, matchTokens(c)) >= 0.5 }
        }
        if (!artistMatch) return 0.0
        value += 0.15

        // Альбом как мягкий бонус: в сборниках YouTube Music альбом часто отличается.
        if (origin.album.isNotBlank() && candidate.album.isNotBlank()) {
            val albumScore = overlap(matchTokens(origin.album), matchTokens(candidate.album))
            value += 0.1 * albumScore
        }

        // Продолжительность: расхождение сильнее двух секунд снижает оценку, сильнее
        // пятнадцати — совсем не тот вариант.
        val delta = kotlin.math.abs(origin.ms - candidate.ms)
        when {
            origin.ms <= 0 || candidate.ms <= 0 -> {}
            delta <= 2000 -> value += 0.1
            delta <= 15000 -> value -= 0.05 * (delta / 2000.0)
            else -> return 0.0
        }

        // Версия: ремикс не должен подменять оригинал и наоборот; потерянная версия
        // кандидата наказывается сильнее лишней.
        val originVersions = versionTags(origin.title)
        val candidateVersions = versionTags(candidate.title)
        value +=
            when {
                originVersions == candidateVersions -> 0.05
                candidateVersions.containsAll(originVersions) -> -0.45
                originVersions.containsAll(candidateVersions) -> -0.55
                else -> -0.5
            }

        return value.coerceIn(0.0, 1.0)
    }

    /** Лучший кандидат с порогом отсечения; null — совпадение не найдено. */
    fun best(origin: Remote, candidates: List<Remote>, threshold: Double = 0.7): Remote? =
        candidates.map { it to score(origin, it) }
            .filter { it.second >= threshold }
            .maxByOrNull { it.second }
            ?.first

    /** Полный текст для поиска записи в другом сервисе. */
    fun query(origin: Remote): String =
        (origin.performers.map { it.name }.filter { it.isNotBlank() }.firstOrNull() ?: origin.artist)
            .let { if (it.isBlank()) origin.title else "$it ${origin.title}" }
}
