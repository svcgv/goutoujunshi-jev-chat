package com.jev.probe.coach

/**
 * Pure mapping from a model-proposed memory row to a row the unified memory
 * gate can verify. The model cites this turn's verified numbers as `msg:N`;
 * [MemoryGate] itself only accepts canonical refs (`msg:N@key`) built from the
 * numbers actually displayed to the model. Canonicalization, the conversation
 * key and subject binding live here so [CoachOrchestrator] and the integration
 * tests share one implementation.
 */
internal object CoachMemoryPolicy {

    /**
     * The conversation key for one turn: the ChatLab evidence session id when
     * the turn carries verified evidence, otherwise the bound contact id. Two
     * objects therefore never share a verified-ref space, so a citation number
     * captured for one object cannot satisfy another object's gate.
     */
    fun conversationKey(evidenceSessionId: String, contactId: String?): String =
        evidenceSessionId.ifBlank { contactId ?: "" }

    /**
     * Verified refs for exactly the numbers the model received this turn.
     * Empty when the turn carried no numbered evidence, which blocks every
     * `msg:` row — the model then has nothing verified to bind to.
     */
    fun verifiedRefs(evidenceSessionId: String, contactId: String?,
                     sentCitations: Collection<Int>): Set<String> =
        MemoryGate.verifiedRefs(conversationKey(evidenceSessionId, contactId), sentCitations)

    /**
     * Rewrites `msg:N` onto this turn's conversation key and binds the subject
     * to the current object. Returns null for rows that cannot be verified this
     * turn: no numbered evidence, an unverifiable range, or a citation outside
     * the numbers actually sent. Non-message rows pass through with the bound
     * subject; the memory gate still decides their fate by origin and scope.
     */
    fun prepareRow(update: MemoryUpdate, evidenceSessionId: String, contactId: String?,
                   sentCitations: Set<Int>): MemoryUpdate? {
        val boundSubject = when (update.scope) {
            MemoryScope.USER -> MemoryGate.USER_SUBJECT_ID
            else -> contactId ?: update.subjectId
        }
        val ref = update.sourceRef.trim()
        if (!MemoryGate.isMessageRef(ref)) return update.copy(subjectId = boundSubject)
        val key = conversationKey(evidenceSessionId, contactId)
        val citation = parseCitation(ref, key) ?: return null
        if (citation !in sentCitations) return null
        return update.copy(subjectId = boundSubject,
            sourceRef = MemoryGate.eventRef(citation, key))
    }

    private fun parseCitation(ref: String, conversationKey: String): Int? {
        val body = ref.removePrefix("msg:")
        val at = body.indexOf('@')
        // A row already bound to another session must never be re-bound here.
        if (at >= 0 && body.substring(at + 1) != conversationKey) return null
        val numbers = if (at >= 0) body.substring(0, at) else body
        if (numbers.contains('-')) return null
        return numbers.toIntOrNull()?.takeIf { it > 0 }
    }
}
