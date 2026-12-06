package com.jev.probe.evidence

object EvidenceDisplayFormat {
    fun stats(summary: EvidenceSummary): String {
        val value = summary.stats
        val interval = value.selfReplyMedianSec?.let { seconds(it) } ?: "无可用样本"
        return "对方主动 ${value.targetInitiations} 次 · 我主动 ${value.selfInitiations} 次\n" +
            "我回复对方的中位间隔：$interval（${value.selfReplySamples} 个样本）\n" +
            if (value.trendReady) "最少主动数已满足；仅作可观察频率。" else "少于 ${value.minProactiveSample} 次主动，不生成趋势判断。"
    }

    private fun seconds(value: Long): String = when {
        value < 60 -> "$value 秒"
        value < 3_600 -> "${value / 60} 分 ${value % 60} 秒"
        else -> "${value / 3_600} 小时 ${(value % 3_600) / 60} 分"
    }
}
