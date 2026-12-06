package com.jev.probe.evidence

import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

internal data class EvidenceIndexRow(
    val evidenceNo: Int,
    val messageId: String,
    val sender: String,
    val timestamp: Long,
    val type: Int,
    val preview: String
) {
    fun toRef(session: EvidenceSession): EvidenceRef {
        val map = requireNotNull(session.lockedMap)
        return EvidenceRef(
            citation = evidenceNo,
            messageId = messageId,
            sender = sender,
            speaker = if (sender == map.selfMemberId) "我" else "对象",
            timestamp = timestamp,
            type = type,
            preview = preview
        )
    }
}

internal object EvidenceAnalysis {
    const val MIN_PROACTIVE_SAMPLE = 5
    const val MIN_REPLY_SAMPLE = 3
    const val PROACTIVE_GAP_SEC = 6L * 60L * 60L
    const val REPLY_WINDOW_SEC = 24L * 60L * 60L
    const val CHAPTER_GAP_SEC = 24L * 60L * 60L
    const val CHAPTER_MAX_MESSAGES = 50

    fun summary(session: EvidenceSession, range: EvidenceRange, rows: List<EvidenceIndexRow>): EvidenceSummary {
        val map = requireNotNull(session.lockedMap)
        val sorted = rows.sortedWith(compareBy<EvidenceIndexRow> { it.timestamp }.thenBy { it.evidenceNo })
        var targetCount = 0
        var selfCount = 0
        var targetInitiations = 0
        var selfInitiations = 0
        var previousAt: Long? = null
        val targetInitiativeRows = ArrayList<EvidenceIndexRow>()
        for (row in sorted) {
            val newChapter = previousAt == null || row.timestamp - previousAt >= PROACTIVE_GAP_SEC
            if (newChapter) {
                if (row.sender == map.targetMemberId) {
                    targetInitiations++
                    targetInitiativeRows += row
                } else selfInitiations++
            }
            if (row.sender == map.targetMemberId) targetCount++ else selfCount++
            previousAt = row.timestamp
        }

        val intervals = ArrayList<Long>()
        val replyRows = ArrayList<EvidenceIndexRow>()
        var pendingTarget: EvidenceIndexRow? = null
        for (row in sorted) {
            if (row.sender == map.targetMemberId) {
                pendingTarget = row
            } else {
                val target = pendingTarget
                val gap = target?.let { row.timestamp - it.timestamp }
                if (target != null && gap != null && gap in 0..REPLY_WINDOW_SEC) {
                    intervals += gap
                    replyRows += row
                }
                pendingTarget = null
            }
        }
        val median = intervals.sorted().takeIf { it.isNotEmpty() }?.let { values ->
            val mid = values.size / 2
            if (values.size % 2 == 1) values[mid]
            else (values[mid - 1] + values[mid]) / 2L
        }
        val trendReady = targetInitiations >= MIN_PROACTIVE_SAMPLE
        val replyReady = intervals.size >= MIN_REPLY_SAMPLE
        val stats = EvidenceStats(
            selfMessages = selfCount,
            targetMessages = targetCount,
            selfInitiations = selfInitiations,
            targetInitiations = targetInitiations,
            selfReplySamples = intervals.size,
            selfReplyMedianSec = median,
            minProactiveSample = MIN_PROACTIVE_SAMPLE,
            trendReady = trendReady,
            replyReady = replyReady
        )

        val sampleRows = ArrayList<EvidenceIndexRow>()
        sorted.firstOrNull()?.let(sampleRows::add)
        targetInitiativeRows.take(5).forEach { ref ->
            if (sampleRows.none { it.evidenceNo == ref.evidenceNo }) sampleRows += ref
        }
        replyRows.take(2).forEach { ref ->
            if (sampleRows.none { it.evidenceNo == ref.evidenceNo }) sampleRows += ref
        }
        sorted.lastOrNull()?.let { ref ->
            if (sampleRows.none { it.evidenceNo == ref.evidenceNo }) sampleRows += ref
        }
        val samples = sampleRows.take(12).map { it.toRef(session) }

        val lowSample = when {
            !trendReady && !replyReady -> "样本不足：对方主动 $targetInitiations 次（至少 $MIN_PROACTIVE_SAMPLE），" +
                "可计算回复间隔 ${intervals.size} 次（至少 $MIN_REPLY_SAMPLE），不生成趋势判断"
            !trendReady -> "对方的主动开场只有 $targetInitiations 次，少于 $MIN_PROACTIVE_SAMPLE 次，不据此判断主动性变化"
            !replyReady -> "可计算回复间隔只有 ${intervals.size} 次，少于 $MIN_REPLY_SAMPLE 次，不据此判断回复速度变化"
            else -> null
        }
        val days = day(range.startSec) + " 至 " + day(range.endSec)
        val initiativeRefs = targetInitiativeRows.take(5).joinToString("、") { "[#${it.evidenceNo}]" }
        val replyRefs = replyRows.take(2).joinToString("、") { "[#${it.evidenceNo}]" }
        val text = buildString {
            append("范围：").append(days).append('\n')
            append("已核对成员：我＝").append(map.selfMemberId)
                .append("；对象＝").append(map.targetMemberId).append('\n')
            append("消息：我 ").append(selfCount).append(" 条，对象 ").append(targetCount).append(" 条\n")
            append("主动开场：我 ").append(selfInitiations).append(" 次，对象 ")
                .append(targetInitiations).append(" 次")
            if (initiativeRefs.isNotBlank()) append("；对象主动样本 ").append(initiativeRefs)
            append('\n')
            append("我回复对象的间隔中位数：").append(median?.let(::duration) ?: "无可用样本")
                .append("（").append(intervals.size).append(" 个样本")
            if (replyRefs.isNotBlank()) append("；如 ").append(replyRefs)
            append("）\n")
            append(if (trendReady) "趋势样本达到最少主动数；这里只描述可观察频率，不判断爱意、忠诚或分手概率。"
                else "趋势样本未达到最少主动数；不把少量消息解释为关系变化。")
            lowSample?.let { append('\n').append(it) }
        }
        return EvidenceSummary(session.id, range, stats, text, samples, lowSample)
    }

    fun chapters(rows: List<EvidenceIndexRow>): List<ChapterBoundary> {
        if (rows.isEmpty()) return emptyList()
        val sorted = rows.sortedWith(compareBy<EvidenceIndexRow> { it.timestamp }.thenBy { it.evidenceNo })
        val out = ArrayList<ChapterBoundary>()
        var group = ArrayList<EvidenceIndexRow>()
        var reason = "开始"
        fun flush(nextReason: String) {
            if (group.isEmpty()) return
            out += ChapterBoundary(
                index = out.size + 1,
                startsAt = group.first().timestamp,
                endsAt = group.last().timestamp,
                firstCitation = group.first().evidenceNo,
                lastCitation = group.last().evidenceNo,
                messageCount = group.size,
                reason = reason
            )
            group = ArrayList()
            reason = nextReason
        }
        var previousAt: Long? = null
        for (row in sorted) {
            val prior = previousAt
            val gapBoundary = prior != null && row.timestamp - prior >= CHAPTER_GAP_SEC
            if (gapBoundary || group.size >= CHAPTER_MAX_MESSAGES) {
                flush(if (gapBoundary) "超过 24 小时无消息" else "每章 $CHAPTER_MAX_MESSAGES 条上限")
            }
            group += row
            previousAt = row.timestamp
        }
        flush("末尾")
        return out
    }

    private fun day(sec: Long): String = Instant.ofEpochSecond(sec)
        .atZone(ZoneId.systemDefault()).format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm"))

    private fun duration(sec: Long): String {
        if (sec < 60) return "$sec 秒"
        if (sec < 3_600) return "${sec / 60} 分 ${sec % 60} 秒"
        return "${sec / 3_600} 小时 ${(sec % 3_600) / 60} 分"
    }
}
