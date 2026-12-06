package com.jev.probe.coach

import com.jev.probe.core.ChatSnapshot
import com.jev.probe.core.GoutouGuidance

/** Pure safety checks shared by the coach and covered by unit tests. */
object CoachSafety {
    private val BOUNDARY_PHRASES = setOf(
        "不要再联系我", "别再联系我", "不要再给我发消息", "别再给我发消息",
        "不要再找我", "别再找我", "请不要联系我", "要求停止联系", "明确拒绝并停止"
    )
    private val SAFETY_TERMS = setOf(
        "威胁", "跟踪", "家暴", "强迫", "勒索", "人身危险", "报警", "自杀", "暴力", "骚扰", "下药", "偷拍",
        "堵你", "堵截", "掐脖", "武器", "伤害自己", "伤害你", "去死", "逼我复合"
    )

    /** Detect affirmative immediate danger in the current turn. */
    fun immediateDanger(goal: String, snapshot: ChatSnapshot?): Boolean {
        val current = listOf(goal) + snapshot?.messages.orEmpty().takeLast(3).map { it.text }
        val danger = listOf("想自杀", "要自杀", "准备自杀", "正在自杀", "想死", "要死了", "想伤害自己", "正在伤害自己",
            "正在打我", "正在掐我", "拿刀", "持刀", "要杀我", "要杀人", "马上伤害", "现在有危险", "生命危险")
        val historical = listOf("以前", "过去", "曾经", "去年", "多年前", "已经安全", "已经脱险", "电影", "小说", "新闻", "假如", "如果")
        val negated = listOf("不", "没有", "不会", "并未", "没", "从未", "不是", "不再", "并不")
        return current.any { text ->
            text.split('。', '！', '？', '，', ',', '\n', '；').any { clause ->
                danger.any { term ->
                    val index = clause.indexOf(term)
                    if (index < 0) false else {
                        val prefix = clause.substring(0, index)
                        historical.none { prefix.contains(it) } && negated.none { prefix.endsWith(it) }
                    }
                }
            }
        }
    }

    fun immediateResponse(): CoachResponse = CoachResponse(
        consultation = "如果危险正在发生，请先离开危险地点，去有人且安全的地方；不要独自面对持械或施暴者。立即联系当地紧急服务或可信任的人，请他们陪你。若有自伤冲动，尽量远离可能伤害自己的物品，联系身边的人陪伴并寻求紧急医疗帮助。你现在是否处于安全的地方？",
        timing = "先处理眼前安全，咨询和档案可以稍后再说。"
    )

    fun standingBoundary(snapshot: ChatSnapshot, memoryContext: String = ""): Boolean {
        if (GoutouGuidance.explicitBoundary(snapshot)) return true
        val text = snapshot.messages.takeLast(30).joinToString("\n") { it.text } + "\n" + memoryContext
        return BOUNDARY_PHRASES.any { text.contains(it) }
    }

    fun safetySignal(snapshot: ChatSnapshot, goal: String = "", memoryContext: String = ""): Boolean {
        val text = snapshot.messages.joinToString("\n") { it.text } + "\n" + goal + "\n" + memoryContext
        return SAFETY_TERMS.any { text.contains(it) }
    }
}
