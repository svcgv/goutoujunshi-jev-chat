package com.jev.probe.evidence

import java.io.InputStream

/** One selected document. [open] must return a fresh stream each time it is called. */
data class EvidenceSource(
    val name: String,
    val declaredBytes: Long? = null,
    val open: () -> InputStream
)

enum class ChatLabFileFormat { JSON, JSONL }

data class ChatLabMeta(
    val name: String,
    val platform: String,
    val type: String,
    val groupId: String? = null,
    val ownerId: String? = null
) {
    val isPrivate: Boolean get() = type == "private"
}

data class ChatLabMember(
    val platformId: String,
    val accountName: String,
    val groupNickname: String? = null,
    val aliases: List<String> = emptyList(),
    val roles: List<String> = emptyList(),
    val inferredFromMessage: Boolean = false
)

data class ChatLabMessage(
    val sourceName: String,
    val sourceRecord: Int,
    val platformMessageId: String?,
    val sender: String,
    val accountName: String,
    val groupNickname: String?,
    val timestamp: Long,
    val type: Int,
    val content: String?,
    val replyToMessageId: String?
) {
    /** A non-text record stays visible and countable without pretending its card copy is speech. */
    val displayText: String
        get() {
            val body = content?.trim().orEmpty()
            return when (type) {
                0 -> body.ifBlank { "[空文本消息]" }
                1 -> body.ifBlank { "[图片]" }
                2 -> body.ifBlank { "[语音]" }
                3 -> body.ifBlank { "[视频]" }
                4 -> body.ifBlank { "[文件]" }
                5 -> body.ifBlank { "[表情包]" }
                7 -> body.ifBlank { "[链接]" }
                8 -> body.ifBlank { "[位置]" }
                20 -> "[红包]"
                21 -> "[转账]"
                22 -> "[拍一拍]"
                23 -> "[通话]"
                24 -> "[分享]"
                25 -> body.ifBlank { "[回复]" }
                26 -> "[转发]"
                27 -> "[名片]"
                80 -> body.ifBlank { "[系统消息]" }
                81 -> body.ifBlank { "[撤回消息]" }
                else -> body.ifBlank { "[其他消息]" }
            }
        }
}

enum class ChatLabIssueLevel { WARNING, ERROR }

data class ChatLabIssue(
    val level: ChatLabIssueLevel,
    val sourceName: String,
    val record: Int?,
    val code: String,
    val message: String
)

data class ChatLabFileStats(
    val sourceName: String,
    val format: ChatLabFileFormat,
    val bytes: Long,
    val records: Int,
    val validMessages: Int,
    val duplicates: Int,
    val errors: Int,
    val warnings: Int
)

data class ChatLabImportPreview(
    val stagedId: String,
    val createdAt: Long,
    val meta: ChatLabMeta?,
    val members: List<ChatLabMember>,
    val files: List<ChatLabFileStats>,
    val messageCount: Int,
    val duplicateCount: Int,
    val errorCount: Int,
    val warningCount: Int,
    val firstTimestamp: Long?,
    val lastTimestamp: Long?,
    val fatal: Boolean,
    val issues: List<ChatLabIssue>
) {
    val canCommit: Boolean get() = !fatal && messageCount > 0
}

data class LockedSpeakerMap(
    val selfMemberId: String,
    val targetMemberId: String,
    val confirmedAt: Long
)

data class EvidenceSession(
    val id: String,
    val createdAt: Long,
    val meta: ChatLabMeta,
    val members: List<ChatLabMember>,
    val messageCount: Int,
    val duplicateCount: Int,
    val errorCount: Int,
    val warningCount: Int,
    val firstTimestamp: Long,
    val lastTimestamp: Long,
    val lockedMap: LockedSpeakerMap?
)

data class EvidenceRange(val startSec: Long, val endSec: Long) {
    init {
        require(startSec <= endSec) { "开始时间不能晚于结束时间" }
    }

    fun contains(timestamp: Long): Boolean = timestamp in startSec..endSec
}

/** Small enough for repeated API calls and, when necessary, an Intent extra. */
data class EvidenceRef(
    val citation: Int,
    val messageId: String,
    val sender: String,
    val speaker: String,
    val timestamp: Long,
    val type: Int,
    val preview: String
) {
    val citationLabel: String get() = "#$citation"
}

data class EvidencePage(
    val sessionId: String,
    val range: EvidenceRange,
    val offset: Int,
    val limit: Int,
    val total: Int,
    val refs: List<EvidenceRef>
) {
    val hasPrevious: Boolean get() = offset > 0
    val hasNext: Boolean get() = offset + refs.size < total
}

data class EvidenceStats(
    val selfMessages: Int,
    val targetMessages: Int,
    val selfInitiations: Int,
    val targetInitiations: Int,
    val selfReplySamples: Int,
    val selfReplyMedianSec: Long?,
    val minProactiveSample: Int,
    val trendReady: Boolean,
    val replyReady: Boolean
)

data class EvidenceSummary(
    val sessionId: String,
    val range: EvidenceRange,
    val stats: EvidenceStats,
    val text: String,
    val samples: List<EvidenceRef>,
    val lowSampleNotice: String?
)

data class ChapterBoundary(
    val index: Int,
    val startsAt: Long,
    val endsAt: Long,
    val firstCitation: Int,
    val lastCitation: Int,
    val messageCount: Int,
    val reason: String
)

data class EvidenceDetail(
    val citation: Int,
    val messageId: String,
    val sender: String,
    val speaker: String,
    val accountName: String,
    val groupNickname: String?,
    val timestamp: Long,
    val type: Int,
    val content: String?,
    val displayText: String,
    val platformMessageId: String?,
    val sourceName: String,
    val sourceRecord: Int
)

/** Only this short token crosses Activity/Intent boundaries. */
data class EvidenceHandoff(
    val token: String,
    val sessionId: String,
    val range: EvidenceRange,
    val citations: List<Int>,
    val createdAt: Long
)

data class EvidenceCoachPackage(
    val handoff: EvidenceHandoff,
    val title: String,
    val mapping: LockedSpeakerMap,
    val summary: String,
    val excerpts: List<EvidenceDetail>,
    val chapters: List<ChapterBoundary>,
    val truncated: Boolean
)
