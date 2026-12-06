package com.jev.probe.core.skill

import android.content.Context

/**
 * Backwards-compatible façade over the complete bundled skill catalog.
 *
 * New code should use [SkillCatalog] directly. Existing callers of `FILES`,
 * `search`, `splitSections` and `keywordsFor` keep working, now backed by the
 * full original documents instead of twelve distilled duplicates.
 */
class SkillLibrary internal constructor(
    private val documents: List<Pair<String, String>>,
    private val catalog: SkillCatalog? = null
) {

    internal data class Section(
        val file: String,
        val title: String,
        val body: String,
        val keywords: Set<String>
    )

    fun isEmpty(): Boolean = sections.isEmpty()

    fun search(query: String, limit: Int = 2, budget: Int = 1200,
               requiredFiles: Set<String> = emptySet(), forceSafety: Boolean = false): List<String> {
        val scoped = catalog?.searchSections(query, limit, budget, requiredFiles, forceSafety)
        if (scoped != null) return scoped.map { it.formatted }
        val haystack = query.lowercase()
        if (haystack.isBlank() && requiredFiles.isEmpty()) return emptyList()
        val risk = forceSafety || RISK_TERMS.any { haystack.contains(it) }
        val scored = sections.mapNotNull { section ->
            var score = 0
            for (kw in section.keywords) if (haystack.contains(kw.lowercase())) score += kw.length
            for (kw in titleKeywords(section.title)) if (haystack.contains(kw)) score += kw.length + 2
            if (section.file in requiredFiles) score += 80
            if (risk && section.file in SAFETY_FILES) score += 120
            if (score > 0) section to score else null
        }.sortedByDescending { it.second }
        val out = ArrayList<String>()
        var used = 0
        val seen = HashSet<String>()
        for ((section, _) in scored) {
            if (out.size >= limit) break
            if (!seen.add(section.file)) continue
            val text = "[军师知识·${section.title}]" + "\n" + section.body.take(600).trim()
            if (used + text.length > budget && out.isNotEmpty()) continue
            out.add(text); used += text.length
            if (used >= budget) break
        }
        return out
    }

    internal fun titleKeywords(title: String): Set<String> = SkillDigest.titleTerms(title)

    private val sections: List<Section> by lazy {
        catalog?.sections?.map {
            Section(it.path, it.title, it.body, SkillDigest.topicTerms(it.path))
        } ?: documents.flatMap { (name, raw) -> splitSections(name, raw) }
    }

    internal fun splitSections(file: String, raw: String): List<Section> {
        val chunks = ArrayList<Section>()
        var title = file.removeSuffix(".md")
        val body = StringBuilder()
        fun flush() {
            val text = body.toString().trim()
            if (text.length >= 40) chunks.add(Section(file, title, text, SkillDigest.topicTerms(file)))
            body.setLength(0)
        }
        raw.lineSequence().forEach { line ->
            if (line.startsWith("## ")) { flush(); title = line.removePrefix("## ").trim() }
            else if (!line.startsWith("# ")) body.append(line).append('\n')
        }
        flush()
        return chunks
    }

    internal fun keywordsFor(file: String): Set<String> = SkillDigest.topicTerms(file)

    companion object {
        /** Kept for older callers. These paths now resolve inside the full catalog. */
        val FILES: List<String> = listOf(
            "references/practical/实战话术编排器：从一句回复到后续分支.md",
            "references/practical/场景感、松弛感与社交校准：从接话到关系推进.md",
            "references/knowledge/09-在线约会与数字关系.md",
            "references/practical/关系投入失衡：互惠判断、降级投入与退出决策.md",
            "references/knowledge/03-依恋理论与情绪调节.md",
            "references/knowledge/07-沟通冲突与修复.md",
            "references/knowledge/08-同意边界性与亲密.md",
            "references/knowledge/17-中国法律安全与危机转介.md",
            "references/knowledge/05-PUA操控与伦理替代.md",
            "references/practical/主动表达、第一次见面与自然接触.md",
            "references/practical/为他人提供情绪价值：温暖且有效的回应指南.md",
            "references/knowledge/20-经典社交体系的机制、证据与风险边界.md"
        )

        internal val RISK_TERMS = SkillDigest.RISK_TERMS
        internal val SAFETY_FILES = SkillCatalog.SAFETY_PATHS

        @Volatile private var instance: SkillLibrary? = null

        fun get(context: Context): SkillLibrary = instance ?: synchronized(this) {
            instance ?: SkillLibrary(loadBundled(context), SkillCatalog.get(context)).also { instance = it }
        }

        /** Kept for older callers: returns the full catalog's documents in asset order. */
        fun loadBundled(context: Context): List<Pair<String, String>> =
            SkillCatalog.get(context).documents.map { it.path to it.text }
    }
}
