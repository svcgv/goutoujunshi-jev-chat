package com.jev.probe.core

/**
 * Applies only a speaker map the user explicitly checked. The helper never flips
 * an inferred side based on left/right position, nickname, tone, or gender.
 */
object SpeakerReview {
    fun lock(snapshot: ChatSnapshot, messages: List<Msg>, confirmedByUser: Boolean): ChatSnapshot {
        require(confirmedByUser) { "请明确确认我／对方的说话人映射" }
        require(messages.isNotEmpty()) { "没有可确认的消息" }
        require(messages.all { it.side == "me" || it.side == "other" }) {
            "每条消息都必须明确标成“我”或“对方”"
        }
        require(messages.all { it.text.isNotBlank() }) { "消息正文不能为空" }
        return snapshot.copy(
            messages = messages,
            note = (snapshot.note ?: "") + " · 原文与说话人已由用户确认并锁定",
            speakerMapping = SpeakerMapping(confirmedAt = System.currentTimeMillis())
        )
    }
}
