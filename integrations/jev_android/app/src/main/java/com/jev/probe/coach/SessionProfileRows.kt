package com.jev.probe.coach

/**
 * Pure mapping from one questionnaire profile to consent-gated memory rows.
 * Only values the user explicitly filled become rows; MBTI and the subjective
 * score are optional, and no placeholder defaults are ever produced. Target
 * background/goal land in the relationship scope and self values in the user
 * scope, matching what the memory gate accepts for user-origin rows.
 */
internal object SessionProfileRows {

    fun rows(profile: SessionProfile, subjectId: String, self: Boolean): List<MemoryUpdate> {
        val stableScope = if (self) MemoryScope.USER else MemoryScope.OBJECT
        val detailScope = if (self) MemoryScope.USER else MemoryScope.RELATIONSHIP
        val updates = mutableListOf<MemoryUpdate>()
        fun add(scope: MemoryScope, field: String, value: String) {
            if (value.isNotBlank()) updates += MemoryUpdate(scope, subjectId, field, value)
        }
        // The display label is the one always-present row: it is what makes the
        // subject selectable from the long-term picker in a later session.
        add(stableScope, "代号", profile.codeName)
        add(stableScope, "mbti", profile.mbti)
        profile.subjectiveScore?.let { add(stableScope, "subjective_score", it.toString()) }
        add(detailScope, "背景", profile.background)
        add(detailScope, "本轮目标", profile.goal)
        return updates
    }
}
