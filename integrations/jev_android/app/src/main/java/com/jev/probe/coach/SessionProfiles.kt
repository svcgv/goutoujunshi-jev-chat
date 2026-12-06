package com.jev.probe.coach

/** A questionnaire value that lives only for the current in-memory flow. */
enum class SessionProfileRole { SELF, TARGET }

data class SessionProfile(
    val role: SessionProfileRole,
    val codeName: String,
    val mbti: String = "",
    val subjectiveScore: Int? = null,
    val background: String = "",
    val goal: String = "",
    /**
     * Stable in-session identity. Generated once when a draft is first
     * completed and preserved through every draft round-trip, so two targets
     * that share a code name never merge and re-saving updates the same rows.
     */
    val id: String = ""
) {
    fun toDraft(): SessionProfileDraft = SessionProfileDraft(
        codeName = codeName,
        mbti = mbti,
        subjectiveScore = subjectiveScore?.toString().orEmpty(),
        background = background,
        goal = goal,
        id = id
    )
}

/** Editable form row. Blank values are allowed because the whole questionnaire can be skipped. */
data class SessionProfileDraft(
    val codeName: String = "",
    val mbti: String = "",
    val subjectiveScore: String = "",
    val background: String = "",
    val goal: String = "",
    /** Carried so editing an existing profile keeps its stable identity. */
    val id: String = ""
)

data class SessionProfiles(
    val self: SessionProfile,
    val targets: List<SessionProfile>
) {
    init {
        require(self.role == SessionProfileRole.SELF) { "self must use SELF role" }
        require(targets.isNotEmpty()) { "at least one target is required" }
        require(targets.all { it.role == SessionProfileRole.TARGET }) { "targets must use TARGET role" }
    }

    /** Stable in-memory list for side-by-side comparison; no name-based merging occurs. */
    fun comparisonTargets(): List<SessionProfile> = targets.toList()

    fun toDrafts(): Pair<SessionProfileDraft, List<SessionProfileDraft>> =
        self.toDraft() to targets.map { it.toDraft() }
}

data class SessionProfileIssue(val field: String, val message: String)

data class SessionProfileBuildResult(
    val profiles: SessionProfiles? = null,
    val issues: List<SessionProfileIssue> = emptyList()
) {
    val isSuccess: Boolean get() = profiles != null && issues.isEmpty()
}

sealed class SessionProfileResult {
    data class Completed(val profiles: SessionProfiles) : SessionProfileResult()
    data object Skipped : SessionProfileResult()
}

object SessionProfilesFactory {
    fun initialDrafts(targetCount: Int = 1): Pair<SessionProfileDraft, List<SessionProfileDraft>> =
        SessionProfileDraft() to List(targetCount.coerceAtLeast(1)) { SessionProfileDraft() }

    fun fromDrafts(
        self: SessionProfileDraft,
        targets: List<SessionProfileDraft>
    ): SessionProfileBuildResult {
        val issues = ArrayList<SessionProfileIssue>()
        val selfProfile = buildProfile(SessionProfileRole.SELF, 0, self, issues)
        val targetProfiles = targets.mapIndexed { index, draft ->
            buildProfile(SessionProfileRole.TARGET, index, draft, issues)
        }
        if (targets.isEmpty()) issues += SessionProfileIssue("targets", "至少填写一位目标，或选择跳过")
        return if (issues.isEmpty()) {
            SessionProfileBuildResult(SessionProfiles(selfProfile, targetProfiles))
        } else {
            SessionProfileBuildResult(issues = issues)
        }
    }

    fun skipped(): SessionProfileResult = SessionProfileResult.Skipped

    private fun buildProfile(
        role: SessionProfileRole,
        index: Int,
        draft: SessionProfileDraft,
        issues: MutableList<SessionProfileIssue>
    ): SessionProfile {
        val prefix = if (role == SessionProfileRole.SELF) "self" else "targets[$index]"
        val codeName = clean(draft.codeName).ifBlank {
            if (role == SessionProfileRole.SELF) "本人" else "对象 ${index + 1}"
        }
        val mbti = clean(draft.mbti).uppercase()
        if (mbti.isNotEmpty() && !MBTI.matches(mbti)) {
            issues += SessionProfileIssue("$prefix.mbti", "MBTI 必须是四位字母，例如 INFP；不知道可留空")
        }
        val scoreText = clean(draft.subjectiveScore)
        val score = if (scoreText.isBlank()) null else scoreText.toIntOrNull()
        if (scoreText.isNotBlank() && (score == null || score !in 0..100)) {
            issues += SessionProfileIssue("$prefix.score", "主观评分必须是 0–100 的整数；不知道可留空")
        }
        val id = clean(draft.id).ifBlank { newId() }
        return SessionProfile(
            role = role,
            codeName = codeName,
            mbti = mbti,
            subjectiveScore = score,
            background = clean(draft.background),
            goal = clean(draft.goal),
            id = id
        )
    }

    private fun newId(): String =
        "sp-" + java.util.UUID.randomUUID().toString().replace("-", "").take(16)

    private fun clean(value: String): String = value.replace('\u0000', ' ').trim()

    private val MBTI = Regex("[EI][NS][TF][JP]")
}
