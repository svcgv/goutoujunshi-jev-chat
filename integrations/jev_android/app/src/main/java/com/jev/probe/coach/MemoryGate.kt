package com.jev.probe.coach

/**
 * Where a proposed memory row came from.
 *
 * USER rows come from explicit user input or confirmation and may state stable
 * facts. MODEL rows come from model output and may only add events bound to
 * verified message numbers and grounded hypotheses. A model row can never
 * upgrade personality, scores or intent into a stable fact. The origin is
 * assigned by the calling path — code persisting model output must pass
 * [MemoryOrigin.MODEL]; user dialogs pass USER (the store default).
 */
enum class MemoryOrigin { USER, MODEL }

/**
 * The single validation gate for memory writes. Every caller — user dialogs,
 * the orchestrator's persisted model output, future importers — must pass
 * through [check] (normally via CoachMemoryStore.apply) so the same rules
 * apply everywhere. Unknown scope strings are rejected here, never silently
 * coerced to a default scope.
 *
 * Verified refs: `msg:`-shaped sourceRefs are accepted only when every cited
 * number is a member of [check]'s verified set for the current turn — the
 * message numbers actually displayed to the model for the current subject.
 * Regexes only classify shapes; membership in the passed set is the real
 * check, so a stale `msg:3` captured in another session cannot pass.
 *
 * When the verified set was produced by [verifiedRefs] it embeds one session
 * key per ref (`msg:3@<conversationKey>`). Plain refs accepted against such a
 * set are rewritten to the scoped form before storage, so identical numbers
 * from different sessions never conflate in the archive. Refs that already
 * carry a key must use the turn's key.
 *
 * User-narrated rows never require transcript evidence: a USER-origin event
 * or hypothesis may cite this turn's user statement instead with a `user:`
 * ref such as `user:turn`.
 */
object MemoryGate {

    /** The reserved subject id holding the user's own profile rows. */
    const val USER_SUBJECT_ID = "user"

    private val CONFIDENCE_LEVELS = setOf("low", "medium", "high")

    private const val MESSAGE_REF_PREFIX = "msg:"
    private const val USER_STATEMENT_PREFIX = "user:"

    /** Non-null update exactly when the reason is blank. */
    data class Decision(val update: MemoryUpdate?, val reason: String)

    /**
     * Canonical verified ref for one message number in one conversation. The
     * conversation key (e.g. the evidence session id) keeps identical numbers
     * from different sessions apart.
     */
    fun eventRef(messageNumber: Int, conversationKey: String): String =
        "$MESSAGE_REF_PREFIX$messageNumber@$conversationKey"

    /**
     * The verified refs for one turn: call this with the message numbers that
     * were actually displayed to the model for the current subject and pass
     * the result into [check] / CoachMemoryStore.apply.
     */
    fun verifiedRefs(conversationKey: String, messageNumbers: Iterable<Int>): Set<String> =
        messageNumbers.mapTo(HashSet()) { eventRef(it, conversationKey) }

    /**
     * Shape check for a plain verified ref (`msg:3`, `msg:3-7`, or a
     * comma-separated list). Session-keyed refs are deliberately not accepted
     * here; this helper is for callers pre-filtering raw model output — the
     * gate itself re-checks membership against the displayed turn.
     */
    fun isVerifiedMessageRef(ref: String): Boolean =
        parseRefParts(ref)?.all { it.key == null } == true

    /** True when [ref] claims a verified message binding (`msg:` shape). */
    fun isMessageRef(ref: String): Boolean = ref.trim().startsWith(MESSAGE_REF_PREFIX)

    /** Strict wire parsing for scope strings. Unknown values return null. */
    fun scopeFromWire(wire: String?): MemoryScope? = when (wire?.trim()?.lowercase()) {
        "user" -> MemoryScope.USER
        "object" -> MemoryScope.OBJECT
        "relationship" -> MemoryScope.RELATIONSHIP
        "event" -> MemoryScope.EVENT
        "hypothesis" -> MemoryScope.HYPOTHESIS
        else -> null
    }

    private data class RefPart(val start: Int, val endInclusive: Int, val key: String?)

    /** Parses `msg:n[-m][@key][,...]`; null when any part is malformed. */
    private fun parseRefParts(ref: String): List<RefPart>? {
        val trimmed = ref.trim()
        if (trimmed.isBlank()) return null
        val parts = mutableListOf<RefPart>()
        trimmed.split(",").forEach { raw ->
            val part = raw.trim()
            if (!part.startsWith(MESSAGE_REF_PREFIX)) return null
            val body = part.removePrefix(MESSAGE_REF_PREFIX)
            val at = body.indexOf('@')
            val numbersPart: String
            val key: String?
            if (at >= 0) {
                numbersPart = body.substring(0, at)
                key = body.substring(at + 1).ifBlank { null }
                if (key == null) return null
            } else {
                numbersPart = body
                key = null
            }
            val bounds = numbersPart.split("-")
            val start = when (bounds.size) {
                1, 2 -> bounds[0].toIntOrNull() ?: return null
                else -> return null
            }
            val end = when (bounds.size) {
                1 -> start
                2 -> bounds[1].toIntOrNull() ?: return null
                else -> return null
            }
            if (start < 1 || end < start) return null
            parts.add(RefPart(start, end, key))
        }
        return parts
    }

    /**
     * Validates one proposed row. [verifiedRefs] is the set produced for the
     * current turn by [verifiedRefs]; empty means this turn showed no verified
     * transcript (user dialogs), which only blocks `msg:` citations. The
     * reason is written in user-facing Chinese so write failures can be
     * surfaced as-is; callers must not rewrite it into a claim that the row
     * was saved.
     */
    fun check(
        update: MemoryUpdate,
        origin: MemoryOrigin,
        verifiedRefs: Set<String> = emptySet()
    ): Decision {
        val field = update.field.trim().take(80)
        val value = clean(update.value) ?: return Decision(null, "记忆内容为空")
        if (field.isBlank()) return Decision(null, "记忆字段为空")
        val subjectId = update.subjectId.trim().take(100)
        if (subjectId.isBlank()) return Decision(null, "记忆对象为空")
        val sourceRef = update.sourceRef.trim().take(200)

        if (origin == MemoryOrigin.MODEL) {
            if (update.scope == MemoryScope.USER)
                return Decision(null, "用户档案只能由用户确认后写入")
            if (update.scope != MemoryScope.EVENT && update.scope != MemoryScope.HYPOTHESIS)
                return Decision(null, "模型输出不能写成稳定事实，请改为暂定解释并注明依据")
        }

        // A subjective score is the user's own rating of one person on a
        // 0-100 integer scale; anything else would later read as a fact.
        if (field == "subjective_score") {
            val score = value.toIntOrNull()
            if (score == null || score !in 0..100)
                return Decision(null, "主观评分必须是 0–100 的整数")
        }

        val storedRef: String
        val citedParts = parseRefParts(sourceRef)
        if (citedParts != null) {
            if (verifiedRefs.isEmpty())
                return Decision(null, "事件编号不在本次已核对的消息里")
            val verified = verifiedRefs.mapNotNull { parseRefParts(it) }.flatten()
            val verifiedNumbers = verified.flatMap { (it.start..it.endInclusive).toList() }.toSet()
            val verifiedKeys = verified.mapNotNull { it.key }.toSet()
            if (verifiedNumbers.isEmpty())
                return Decision(null, "事件编号不在本次已核对的消息里")
            val citedNumbers = citedParts.flatMap { (it.start..it.endInclusive).toList() }
            if (!citedNumbers.all { it in verifiedNumbers })
                return Decision(null, "事件编号不在本次已核对的消息里")
            val citedKeys = citedParts.mapNotNull { it.key }.toSet()
            if (citedKeys.size > 1)
                return Decision(null, "事件编号必须属于同一会话")
            if (citedKeys.isNotEmpty() && verifiedKeys.isNotEmpty() && citedKeys.first() !in verifiedKeys)
                return Decision(null, "事件编号不在本次已核对的消息里")
            // Plain refs accepted against a keyed turn set are stored with that
            // turn's key so the same number from another session stays distinct.
            val turnKey = verifiedKeys.singleOrNull()
            storedRef = sourceRef.split(",").joinToString(",") { raw ->
                val part = raw.trim()
                if (turnKey != null && !part.contains('@')) "$part@$turnKey" else part
            }
        } else when {
            sourceRef.isBlank() && origin == MemoryOrigin.MODEL ->
                return Decision(null, "模型提出的事件必须绑定本次已核对的消息编号")
            sourceRef.isBlank() && (update.scope == MemoryScope.EVENT ||
                update.scope == MemoryScope.HYPOTHESIS) ->
                return Decision(null, "需要注明来源：用户陈述用 user:turn，聊天原文用已核对消息编号")
            sourceRef.isNotBlank() && origin == MemoryOrigin.MODEL ->
                return Decision(null, "模型提出的事件必须绑定本次已核对的消息编号")
            sourceRef.isNotBlank() && !sourceRef.startsWith(USER_STATEMENT_PREFIX) ->
                return Decision(null, "用户叙述必须关联本次陈述（user:turn）或已核对消息编号")
            else -> storedRef = sourceRef
        }

        val confidence = update.confidence.trim().lowercase()
        if (confidence.isNotBlank() && confidence !in CONFIDENCE_LEVELS)
            return Decision(null, "置信度必须是 low、medium 或 high")
        val resolvedConfidence = confidence.ifBlank {
            if (update.scope == MemoryScope.HYPOTHESIS) "" else "medium"
        }
        if (update.scope == MemoryScope.HYPOTHESIS) {
            if (resolvedConfidence.isBlank()) return Decision(null, "暂定解释必须带置信度")
        }

        return Decision(update.copy(
            subjectId = subjectId,
            field = field,
            value = value,
            sourceType = update.sourceType.trim().ifBlank { "user_report" },
            sourceRef = storedRef,
            occurredAt = update.occurredAt.trim().take(32),
            confidence = resolvedConfidence
        ), "")
    }

    private fun clean(value: String): String? = value.replace('\u0000', ' ')
        .trim().take(200).takeIf { it.isNotBlank() }
}
