package dev.minios.ocremote.data.voice

import dev.minios.ocremote.domain.model.Session
import dev.minios.ocremote.domain.model.SessionReadMarker
import dev.minios.ocremote.domain.model.SessionStatus
import java.text.Normalizer
import java.util.Locale
import kotlin.math.abs
import kotlin.math.min

/** Absence, replacement and a stale remote snapshot must not manufacture an unread state. */
internal fun voiceSessionUnread(session: Session, marker: SessionReadMarker?): Boolean? {
    if (marker == null || marker.createdAt != session.time.created ||
        marker.createdAt < 0 || marker.readThroughUpdatedAt < marker.createdAt ||
        session.time.updated < marker.readThroughUpdatedAt) return null
    return session.time.updated > marker.readThroughUpdatedAt
}

/**
 * Search only the supplied verified server page. Its caller owns continuation; filtering must
 * neither consume a later server page nor imply that these matches are the complete catalogue.
 */
internal fun voiceAppSessionSearch(
    sessions: List<Session>,
    serverId: String,
    query: String?,
    filter: String?,
    statuses: Map<String, SessionStatus>,
    attention: Set<String>,
    pinned: List<String>,
    unread: Map<String, Boolean?> = emptyMap(),
): List<Session> {
    val normalized = normalizedSessionSearch(query.orEmpty().trim())
    val terms = sessionSearchTerms(normalized)
    val pinOrder = pinned.distinct().withIndex().associate { it.value to it.index }
    val ranked = sessions.asSequence().filter { session ->
        session.serverId == serverId && session.parentId == null &&
            !session.isArchived && !session.isVoiceReasoning
    }.filter { session ->
        val key = serverId + ":" + session.id
        when (filter) {
            "running" -> statuses[key] == SessionStatus.Busy
            "needs_input" -> key in attention
            "pinned" -> session.id in pinOrder
            "unread" -> unread[key] == true
            else -> true
        }
    }.mapNotNull { session ->
        val score = sessionSearchScore(session, normalized, terms)
        if (score < 0) null else session to score
    }
    // Empty pinned listing is exactly the app's drawer order. Search ranks exact matches first,
    // then keeps that same order between equally good pinned candidates.
    val ordering = compareByDescending<Pair<Session, Int>> { it.second }.thenBy {
        if (filter == "pinned") pinOrder[it.first.id] ?: Int.MAX_VALUE else 0
    }.thenByDescending { it.first.time.updated }.thenBy { it.first.id }
    return ranked.sortedWith(ordering).map { it.first }.toList()
}

private val sessionWordPattern = Regex("[\\p{L}\\p{N}]+")
private fun normalizedSessionSearch(value: String) =
    Normalizer.normalize(value, Normalizer.Form.NFKC).lowercase(Locale.ROOT).replace('ё', 'е')
private fun sessionSearchTerms(value: String) = sessionWordPattern.findAll(value).map { it.value }.toList()

private fun sessionSearchScore(session: Session, query: String, terms: List<String>): Int {
    if (terms.isEmpty()) return 0
    val id = normalizedSessionSearch(session.id)
    if (id == query) return 1_000
    // IDs are addresses, not natural speech. A mistyped exact ID must not resolve fuzzily.
    if (query.startsWith("ses_")) return if (id.startsWith(query)) 850 else -1
    val title = normalizedSessionSearch(session.title.orEmpty())
    if (title == query) return 900
    if (title.startsWith(query)) return 800
    if (terms.all(title::contains)) return 700
    val directory = normalizedSessionSearch(session.directory)
    val haystack = title + " " + directory + " " + id
    if (terms.all(haystack::contains)) return 600
    val titleWords = sessionSearchTerms(title)
    val directoryWords = sessionSearchTerms(directory)
    val compactQuery = terms.joinToString("")
    if (compactQuery.length >= 4 && titleWords.joinToString("").contains(compactQuery)) return 550
    if (compactQuery.length >= 4 && directoryWords.joinToString("").contains(compactQuery)) return 500

    // Fuzzy candidates can help recover a transcription error, but never outrank exact matches.
    // At most two edits are accepted for a long word; short words and identifiers stay exact.
    val words = (titleWords + directoryWords).distinct()
    var edits = 0
    for (term in terms) {
        if (term in haystack) continue
        val allowance = when (term.length) {
            in 4..7 -> 1
            in 8..48 -> 2
            else -> return -1
        }
        val distance = words.asSequence().filter { abs(it.length - term.length) <= allowance }
            .map { boundedWordDistance(term, it, allowance) }.minOrNull() ?: return -1
        if (distance > allowance) return -1
        edits += distance
        if (edits > 3) return -1
    }
    return 400 - edits
}

/** Banded Damerau-Levenshtein with early rejection; handles ordinary typing transpositions. */
private fun boundedWordDistance(left: String, right: String, limit: Int): Int {
    if (abs(left.length - right.length) > limit) return limit + 1
    if (left == right) return 0
    var previousPrevious: IntArray? = null
    var previous = IntArray(right.length + 1) { it }
    for (i in 1..left.length) {
        val row = IntArray(right.length + 1) { limit + 1 }
        row[0] = i
        val begin = maxOf(1, i - limit)
        val end = minOf(right.length, i + limit)
        var minimum = limit + 1
        for (j in begin..end) {
            row[j] = minOf(row[j - 1] + 1, previous[j] + 1,
                previous[j - 1] + if (left[i - 1] == right[j - 1]) 0 else 1)
            if (i > 1 && j > 1 && left[i - 1] == right[j - 2] && left[i - 2] == right[j - 1]) {
                row[j] = min(row[j], requireNotNull(previousPrevious)[j - 2] + 1)
            }
            minimum = min(minimum, row[j])
        }
        if (minimum > limit) return limit + 1
        previousPrevious = previous
        previous = row
    }
    return previous[right.length]
}
