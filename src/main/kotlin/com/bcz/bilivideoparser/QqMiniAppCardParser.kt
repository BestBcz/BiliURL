package com.bcz.bilivideoparser

/**
 * Parses plain-text QQ official bot mini-app / share cards (e.g. from adapter-qq / adapter-qq-crack)
 * and selects the best matching Bilibili video candidate by title.
 */
internal object QqMiniAppCardParser {
    data class Card(
        val cardType: String,
        val summary: String? = null,
        val source: String? = null,
        val sourceLogo: String? = null,
        val title: String? = null,
        val desc: String? = null,
        val url: String? = null,
        val preview: String? = null
    )

    data class VideoCandidate(
        val bvId: String,
        val title: String,
        val author: String = "",
        val pic: String = ""
    )

    private val CARD_HEADER_REGEX = Regex("""^\[卡片消息\](?:\s*(.*))?$""")
    private val FIELD_LINE_REGEX = Regex(
        """^(摘要|source|source_logo|title|desc|description|url|jumpurl|jump_url|qqdocurl|link|preview|appid|app_id)\s*[:：]\s*(.*)$""",
        RegexOption.IGNORE_CASE
    )
    private val SUMMARY_PREFIX_REGEX = Regex("""^\[(?:QQ小程序|小程序|分享|哔哩哔哩|bilibili)\]\s*""", RegexOption.IGNORE_CASE)
    private val HTML_TAG_REGEX = Regex("""<[^>]+>""")
    private val NUMERIC_ENTITY_REGEX = Regex("""&#(\d+);""")
    private val HEX_ENTITY_REGEX = Regex("""&#x([0-9a-fA-F]+);""")
    private val TRAILING_ELLIPSIS_REGEX = Regex("""(?:\.{2,}|…+)\s*$""")
    private val PUNCT_AND_SPACE_REGEX = Regex("""[\s\p{P}\p{S}]+""")

    private const val MIN_MATCH_SCORE = 0.55

    fun parse(rawText: String): Card? {
        val lines = rawText.replace("\r\n", "\n").replace('\r', '\n')
            .split('\n')
            .map { it.trimEnd() }
            .dropWhile { it.isBlank() }
            .dropLastWhile { it.isBlank() }
        if (lines.isEmpty()) return null

        val firstLine = lines.first().trim()
        val headerMatch = CARD_HEADER_REGEX.matchEntire(firstLine)
        val startIndex: Int
        val cardType: String

        if (headerMatch != null) {
            cardType = headerMatch.groupValues[1].trim()
            startIndex = 1
        } else if (firstLine.startsWith("摘要:") || firstLine.startsWith("摘要：")) {
            cardType = ""
            startIndex = 0
        } else {
            return null
        }

        val fields = LinkedHashMap<String, StringBuilder>()
        var lastKey: String? = null

        for (i in startIndex until lines.size) {
            val line = lines[i].trim()
            if (line.isEmpty()) continue
            val match = FIELD_LINE_REGEX.matchEntire(line)
            if (match != null) {
                val key = match.groupValues[1].lowercase()
                val value = match.groupValues[2].trim()
                fields[key] = StringBuilder(value)
                lastKey = key
            } else if (lastKey != null) {
                val builder = fields[lastKey]!!
                if (builder.isNotEmpty()) builder.append('\n')
                builder.append(line)
            }
        }

        if (fields.isEmpty()) return null

        fun field(vararg keys: String): String? {
            for (k in keys) {
                val v = fields[k]?.toString()?.trim()
                if (!v.isNullOrEmpty()) return v
            }
            return null
        }

        return Card(
            cardType = cardType,
            summary = field("摘要"),
            source = field("source"),
            sourceLogo = field("source_logo"),
            title = field("title"),
            desc = field("desc", "description"),
            url = field("url", "jumpurl", "jump_url", "qqdocurl", "link"),
            preview = field("preview")
        )
    }

    fun isBilibiliCard(card: Card): Boolean {
        val source = card.source?.trim()?.lowercase().orEmpty()
        if (source.contains("漫画") || source.contains("会员购")) {
            return false
        }
        if (source == "哔哩哔哩" || source == "哔哩哔哩动画" || source == "哔哩哔哩视频" ||
            source == "bilibili" || source == "b站" ||
            source.contains("哔哩哔哩") || source.contains("bilibili")
        ) {
            return true
        }

        val logo = card.sourceLogo?.lowercase().orEmpty()
        if (logo.contains("/100951776_") || logo.contains("bilibili") || logo.contains("hdslb.com")) {
            return true
        }

        val url = card.url?.lowercase().orEmpty()
        if (url.contains("bilibili.com") || url.contains("b23.tv")) {
            return true
        }

        return false
    }

    fun effectiveTitle(card: Card): String? {
        val fromTitle = card.title?.trim()?.takeIf { it.length >= 2 }
        if (fromTitle != null) return fromTitle

        val fromDesc = card.desc?.trim()?.takeIf { it.length >= 2 }
        if (fromDesc != null) return fromDesc

        val fromSummary = card.summary
            ?.trim()
            ?.replace(SUMMARY_PREFIX_REGEX, "")
            ?.trim()
            ?.takeIf { it.length >= 2 }
        return fromSummary
    }

    fun buildSearchKeywords(title: String): List<String> {
        val trimmed = title.trim().replace(Regex("\\s+"), " ")
        if (trimmed.isEmpty()) return emptyList()

        val result = LinkedHashSet<String>()

        val primary = trimmed.replace(TRAILING_ELLIPSIS_REGEX, "").trim()
        if (primary.isNotEmpty()) {
            result.add(primary.take(80))
        }

        // Secondary cleaned query if punctuation/ellipsis hurts Bilibili search tokenization
        val softened = primary
            .replace(Regex("""\.{2,}|…+"""), " ")
            .replace(Regex("""[【】《》\[\]()（）「」『』|｜/\\]+"""), " ")
            .replace(Regex("""\s+"""), " ")
            .trim()
        if (softened.length >= 2 && softened != primary) {
            result.add(softened.take(60))
        }

        return result.toList()
    }

    fun cleanSearchTitle(rawHtmlTitle: String): String {
        val stripped = HTML_TAG_REGEX.replace(rawHtmlTitle, "")
        return unescapeHtmlEntities(stripped).trim()
    }

    fun selectBestVideoMatch(targetTitle: String, candidates: List<VideoCandidate>): VideoCandidate? {
        if (candidates.isEmpty()) return null
        val targetNorm = normalizeForMatch(targetTitle)
        if (targetNorm.isEmpty()) return null

        val targetIsTruncated = TRAILING_ELLIPSIS_REGEX.containsMatchIn(targetTitle.trim())
        val targetPrefixNorm = if (targetIsTruncated) {
            normalizeForMatch(targetTitle.trim().replace(TRAILING_ELLIPSIS_REGEX, ""))
        } else {
            ""
        }

        var bestCandidate: VideoCandidate? = null
        var bestScore = 0.0

        for (candidate in candidates) {
            val cleanedTitle = cleanSearchTitle(candidate.title)
            val candNorm = normalizeForMatch(cleanedTitle)
            if (candNorm.isEmpty()) continue

            val score = scoreMatch(targetNorm, targetPrefixNorm, candNorm)
            if (score > bestScore) {
                bestScore = score
                bestCandidate = candidate
                if (bestScore >= 1.0) break
            }
        }

        return if (bestScore >= MIN_MATCH_SCORE) bestCandidate else null
    }

    private fun scoreMatch(targetNorm: String, targetPrefixNorm: String, candNorm: String): Double {
        if (candNorm == targetNorm) return 1.0

        if (targetPrefixNorm.length >= 6 && candNorm.startsWith(targetPrefixNorm)) {
            return 0.96
        }

        val targetCompact = compact(targetNorm)
        val candCompact = compact(candNorm)
        if (targetCompact.isNotEmpty() && candCompact == targetCompact) return 0.99

        if (targetPrefixNorm.isNotEmpty()) {
            val prefixCompact = compact(targetPrefixNorm)
            if (prefixCompact.length >= 6 && candCompact.startsWith(prefixCompact)) {
                return 0.95
            }
        }

        if (targetCompact.length >= 6 && candCompact.length >= 6) {
            if (candCompact.contains(targetCompact) || targetCompact.contains(candCompact)) {
                val shorter = minOf(targetCompact.length, candCompact.length).toDouble()
                val longer = maxOf(targetCompact.length, candCompact.length).toDouble()
                val ratio = shorter / longer
                return 0.72 + 0.23 * ratio
            }
        }

        return diceBigramSimilarity(targetCompact, candCompact)
    }

    private fun normalizeForMatch(text: String): String {
        val sb = StringBuilder(text.length)
        for (ch in text.trim()) {
            val mapped = when {
                ch == '\u3000' -> ' '
                ch in '\uFF01'..'\uFF5E' -> (ch.code - 0xFEE0).toChar()
                else -> ch
            }
            sb.append(mapped.lowercaseChar())
        }
        return sb.toString().replace(Regex("\\s+"), " ").trim()
    }

    private fun compact(normalized: String): String {
        return PUNCT_AND_SPACE_REGEX.replace(normalized, "")
    }

    private fun diceBigramSimilarity(a: String, b: String): Double {
        if (a.isEmpty() || b.isEmpty()) return 0.0
        if (a == b) return 1.0
        if (a.length < 2 || b.length < 2) {
            return if (a.contains(b) || b.contains(a)) 0.6 else 0.0
        }

        val counts = HashMap<String, Int>()
        for (i in 0 until a.length - 1) {
            val gram = a.substring(i, i + 2)
            counts[gram] = (counts[gram] ?: 0) + 1
        }

        var intersection = 0
        for (i in 0 until b.length - 1) {
            val gram = b.substring(i, i + 2)
            val remaining = counts[gram] ?: 0
            if (remaining > 0) {
                intersection++
                counts[gram] = remaining - 1
            }
        }

        return (2.0 * intersection) / ((a.length - 1) + (b.length - 1))
    }

    private fun unescapeHtmlEntities(text: String): String {
        var result = text
            .replace("&amp;", "&")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&quot;", "\"")
            .replace("&#39;", "'")
            .replace("&apos;", "'")
            .replace("&nbsp;", " ")
        result = NUMERIC_ENTITY_REGEX.replace(result) { match ->
            match.groupValues[1].toIntOrNull()?.toChar()?.toString() ?: match.value
        }
        result = HEX_ENTITY_REGEX.replace(result) { match ->
            match.groupValues[1].toIntOrNull(16)?.toChar()?.toString() ?: match.value
        }
        return result
    }
}
