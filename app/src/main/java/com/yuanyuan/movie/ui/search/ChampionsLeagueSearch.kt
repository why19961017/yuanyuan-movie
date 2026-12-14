package com.yuanyuan.movie.ui.search

import java.text.Normalizer

internal class ChampionsLeagueSearch private constructor(
    private val year: Int?,
    val keywords: List<String>,
    private val qualifiers: List<String>
) {
    val season: String? get() = year?.let { "$it/${(it + 1).toString().takeLast(2)}" }

    fun accepts(title: String): Boolean {
        val text = normalize(title)
        val ranges = seasons.findAll(dates.replace(text, " ")).mapNotNull(::startingYear).toList()
        val inSeason = year == null || year in ranges || ranges.isEmpty() && dates.findAll(text).any {
            val eventYear = it.groupValues[1].toInt()
            val month = it.groupValues[2].toInt()
            val day = it.groupValues[3].toInt()
            day in 1..31 && month in 1..12 && month != 6 && (if (month >= 7) eventYear else eventYear - 1) == year
        }
        return competition.containsMatchIn(text) && !otherCompetition.containsMatchIn(text) &&
            inSeason &&
            qualifiers.all { text.contains(it, ignoreCase = true) }
    }

    companion object {
        private val competition = Regex(
            """欧洲冠军(?:联赛|杯)|歐洲冠軍(?:聯賽|盃)|欧冠(?:杯)?|歐冠(?:盃)?|\b(?:UEFA\s+)?Champions\s+League\b|\bUCL\b""",
            RegexOption.IGNORE_CASE
        )
        private val otherCompetition = Regex(
            """女足|女欧冠|女歐冠|女子|青年|五人制|\b(?:women'?s|futsal|u19|u21)\b""",
            RegexOption.IGNORE_CASE
        )
        private val seasons = Regex("""(?<!\d)((?:19|20)?\d{2})(?:\s*年)?\s*[-–—−/至~]\s*((?:19|20)?\d{2})(?!\d)(?:\s*年)?""")
        private val dates = Regex("""(?<!\d)((?:19|20)\d{2})[-/.年](\d{1,2})[-/.月](\d{1,2})(?!\d)日?""")
        private val commonWords = Regex("""联赛阶段|赛季|联赛|直播|回放|录像|全场|比赛|最新|season""", RegexOption.IGNORE_CASE)
        private val separators = Regex("""[\s\p{Z}\p{P}]+""")

        fun parse(input: String): ChampionsLeagueSearch? {
            val text = normalize(input)
            val name = competition.find(text)?.value ?: return null
            if (otherCompetition.containsMatchIn(text)) return null
            val range = seasons.findAll(dates.replace(text) { " ".repeat(it.value.length) })
                .firstOrNull { startingYear(it) != null }
            val shortName = if (name == "欧冠杯") "欧冠" else name
            val keywords = if (shortName == "欧冠") listOf(shortName, "欧洲冠军联赛") else listOf(shortName, "欧冠")
            val remaining = if (range == null) text else text.replaceRange(range.range, " ")
            val qualifiers = remaining.replace(competition, " ")
                .replace(commonWords, " ").split(separators).filter { it.isNotBlank() }
            return ChampionsLeagueSearch(range?.let(::startingYear), keywords, qualifiers)
        }

        private fun startingYear(match: MatchResult): Int? {
            val raw = match.groupValues[1].toInt()
            val start = if (raw < 100) raw + if (raw >= 90) 1900 else 2000 else raw
            val end = match.groupValues[2].toInt()
            val following = if (match.groupValues[2].length == 2) (start + 1) % 100 else start + 1
            return start.takeIf { end == following }
        }

        private fun normalize(text: String): String = Normalizer.normalize(text, Normalizer.Form.NFKC)
    }
}
