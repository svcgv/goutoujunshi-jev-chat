package com.jev.probe.evidence

import android.content.Context

/**
 * Stable coach-facing facade. Activity/Intent extras contain only [EXTRA_HANDOFF_TOKEN];
 * callers materialize bounded excerpts here, in the app process, after consuming it.
 */
object EvidenceCoachApi {
    const val EXTRA_HANDOFF_TOKEN = "evidence_handoff_token"
    const val DEFAULT_HANDOFF_MAX_CHARS = 12_000
    const val DEFAULT_HANDOFF_MAX_MESSAGES = 60

    fun createHandoff(
        context: Context,
        sessionId: String,
        range: EvidenceRange,
        citations: List<Int>
    ): EvidenceHandoff = EvidenceStore.get(context).createHandoff(sessionId, range, citations)

    fun openHandoff(
        context: Context,
        token: String,
        maxExcerpts: Int = 24,
        maxCharsPerMessage: Int = 4_000
    ): EvidenceCoachPackage? = EvidenceStore.get(context).openHandoff(token, maxExcerpts, maxCharsPerMessage)

    fun page(
        context: Context,
        sessionId: String,
        range: EvidenceRange,
        offset: Int = 0,
        limit: Int = 40
    ): EvidencePage = EvidenceStore.get(context).page(sessionId, range, offset, limit)

    fun chapterBoundaries(
        context: Context,
        sessionId: String,
        range: EvidenceRange
    ): List<ChapterBoundary> = EvidenceStore.get(context).chapters(sessionId, range)

    fun openEvidence(
        context: Context,
        sessionId: String,
        citation: Int,
        range: EvidenceRange
    ): EvidenceDetail? = EvidenceStore.get(context).open(sessionId, citation, range)

    /**
     * Existing coach UI may retain only session/citation after receiving a handoff.
     * This overload succeeds only when a persisted handoff already authorized that
     * citation and carries the exact range.
     */
    fun openEvidence(context: Context, sessionId: String, citation: Int): EvidenceDetail? =
        EvidenceStore.get(context).openViaHandoff(sessionId, citation)

    fun openEvidenceContext(
        context: Context,
        sessionId: String,
        citation: Int,
        range: EvidenceRange,
        before: Int = 2,
        after: Int = 2
    ): List<EvidenceDetail> = EvidenceStore.get(context).openContext(sessionId, citation, range, before, after)

    /** Rendered transcript plus the citations actually emitted into [text]. */
    data class EvidenceTranscriptPayload(
        val text: String,
        /**
         * Registered only when an excerpt block was actually appended to
         * [text]. Numbers that merely appear inside a message body are never
         * treated as verified citations, and excerpts dropped by the budget
         * are absent here even though the handoff authorized them.
         */
        val emittedCitationIds: Set<Int> = emptySet()
    )

    /**
     * Render only the package already bounded by [openHandoff]. Citation numbers stay
     * beside each excerpt so the coach can call [openEvidence] for exact原文 later.
     * The returned payload is the single trusted source for "which numbers did
     * the model actually see" — never parse them back out of the text.
     */
    fun renderTranscript(
        value: EvidenceCoachPackage,
        maxTotalChars: Int = DEFAULT_HANDOFF_MAX_CHARS
    ): EvidenceTranscriptPayload {
        val cap = maxTotalChars.coerceAtLeast(500)
        val out = StringBuilder()
        val emitted = LinkedHashSet<Int>()
        val summaryBudget = (cap / 3).coerceAtLeast(200)
        val summary = value.summary.take(summaryBudget)
        summary.lines().forEach { line ->
            if (line.isNotBlank()) out.append(line).append('\n')
        }
        if (summary.length < value.summary.length) out.append("（摘要已截短，可按证据编号回看）\n")
        out.append("\n[证据原文摘录]\n")
        for (detail in value.excerpts) {
            val prefix = "[#${detail.citation}] ${detail.speaker}："
            val remaining = cap - out.length - 40
            if (remaining <= prefix.length) {
                out.append("（其余原文未装入本轮模型上下文，可用 openEvidence 按编号回看）\n")
                break
            }
            val body = detail.displayText.replace('\n', ' ').trim().take(remaining - prefix.length - 1)
            out.append(prefix).append(body).append('\n')
            // Registered only now: the excerpt truly entered the model context.
            emitted += detail.citation
        }
        if (value.truncated && out.length < cap - 30) {
            out.append("（部分长消息已在咨询上下文中截短；本机原文未改变）\n")
        }
        return EvidenceTranscriptPayload(out.toString().trim(), emitted)
    }
}
