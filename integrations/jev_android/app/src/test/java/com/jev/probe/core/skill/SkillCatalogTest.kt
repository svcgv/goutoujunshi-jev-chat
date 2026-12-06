package com.jev.probe.core.skill

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Verifies the complete, verbatim skill package and its traced prompt injections. */
class SkillCatalogTest {
    private val dir = File("src/main/assets/skill")
    private val catalog by lazy { SkillCatalog.load { name -> File(dir, name).readText(Charsets.UTF_8) } }

    @Test fun completeSkillIsBundledVerbatim() {
        val manifest = org.json.JSONObject(File(dir, "library_manifest.json").readText())
        assertEquals(44, manifest.getJSONObject("counts").getInt("documents"))
        assertEquals(20, manifest.getJSONObject("counts").getInt("knowledge"))
        assertEquals(23, manifest.getJSONObject("counts").getInt("practical"))
        val rows = manifest.getJSONArray("files")
        assertEquals(44, rows.length())
        for (i in 0 until rows.length()) {
            val row = rows.getJSONObject(i)
            val bytes = File(dir, SkillCatalog.assetPath(row.getString("path"))).readBytes()
            assertEquals(row.getString("path"), row.getLong("bytes"), bytes.size.toLong())
            assertEquals(row.getString("path"), row.getString("sha256"),
                java.security.MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) })
        }
        assertEquals(44, catalog.documents.size)
        assertTrue(catalog.documents.any { it.path == "SKILL.md" })
        assertFalse(catalog.documents.any { it.path.endsWith("manifest.json") })
    }

    @Test fun legalFilesAreBundledAndHaveNoMachinePaths() {
        val manifest = File(dir, "library_manifest.json").readText()
        assertFalse(manifest.contains("/Users/"))
        assertFalse(manifest.contains("svcgv"))
        assertFalse(manifest.contains("CONTRIBUTING"))
        assertFalse(manifest.contains("SECURITY"))
        assertFalse(manifest.contains("CODE_OF_CONDUCT"))
        for (name in listOf("LICENSE", "LICENSE.zh-CN.md")) {
            assertTrue(File(dir, SkillCatalog.assetPath(name)).isFile)
        }
    }

    @Test fun allLocalMarkdownLinksResolveInsideTheBundledLibrary() {
        val pattern = Regex("\\[[^\\]]*\\]\\(([^)]+)\\)")
        for (doc in catalog.documents) {
            for (match in pattern.findAll(doc.text)) {
                val target = match.groupValues[1].substringBefore('#')
                if (target.isEmpty() || target.contains("://")) continue
                assertNotNull("${doc.path}: $target", resolveLinkedDocument(doc.path, target))
            }
        }
    }

    /** Same resolution rule as SkillLibraryActivity's in-app links. */
    private fun resolveLinkedDocument(currentPath: String, target: String): SkillCatalog.Document? {
        val base = if (currentPath == "SKILL.md") "references/" else currentPath.substringBeforeLast('/') + "/"
        val resolved = when {
            target.startsWith("../") -> "references/" + target.removePrefix("../")
            target.contains("/") -> target
            else -> base + target
        }
        val candidate = if (resolved.startsWith("references/")) resolved else "references/$resolved"
        return catalog.document(candidate)
    }

    @Test fun injectableSectionsTraceBackToOriginalText() {
        val hits = catalog.searchSections("对方一直威胁跟踪我，还说要报警", limit = 3,
            budget = SkillCatalog.PromptBudget)
        assertTrue(hits.isNotEmpty())
        val safety = hits.first { it.path.contains("17-中国法律") || it.path.contains("08-同意") }
        val ref = catalog.referenceFor(safety.sectionId)
        assertNotNull(ref)
        assertEquals(safety.line, ref!!.line)
        assertTrue(ref.text!!.contains(safety.title))
        val sourceLines = catalog.document(safety.path)!!.text.split('\n')
        assertTrue(ref.text!!.lines().all { sourceLines.contains(it) })
    }

    @Test fun everyInjectionStaysInsideTheStrictBudget() {
        val hits = catalog.searchSections("回复 邀约 安全 边界 冲突 情绪 MBTI 冷读", limit = 3,
            budget = SkillCatalog.PromptBudget)
        assertTrue(hits.isNotEmpty())
        val prompt = catalog.injectIntoPrompt("系统提示词足够长".repeat(40), hits)
        assertTrue(prompt.length <= 40 * 8 + SkillCatalog.PromptBudget + 200)
        for (hit in hits) assertTrue(hit.excerpt.length <= SkillCatalog.SectionBodyLimit)
    }

    @Test fun initialCatalogShowsAll44DocumentsWithoutTruncation() {
        assertEquals(44, catalog.search("", SkillCatalog.Category.ALL, limit = 44).size)
        assertEquals(44, catalog.documentsIn(SkillCatalog.Category.ALL).size)
        assertEquals(17, catalog.documentsIn(SkillCatalog.Category.KNOWLEDGE).size)
        assertEquals(23, catalog.documentsIn(SkillCatalog.Category.PRACTICAL).size)
        assertEquals(1, catalog.documentsIn(SkillCatalog.Category.SKILL).size)
        assertEquals(3, catalog.documentsIn(SkillCatalog.Category.SAFETY).size)
    }

    @Test fun searchIsBoundedAndReturnsUsefulCategories() {
        val general = catalog.search("边界", limit = 10)
        assertTrue(general.isNotEmpty())
        assertTrue(general.size <= 10)
        val safety = catalog.search("法律", category = SkillCatalog.Category.SAFETY)
        assertTrue(safety.all { it.category == SkillCatalog.Category.SAFETY })
        assertTrue(catalog.search("完全不存在的词xyzq", limit = 5).isEmpty())
    }

    @Test fun coachCompatibilityApiExposesStableSectionIds() {
        val hits = SkillDigest.forCoach(catalog, "她说有空，周末想见面", limit = 2)
        assertTrue(hits.isNotEmpty())
        for (hit in hits) {
            assertNotNull(catalog.referenceFor(hit.sectionId))
            assertEquals(hit.sectionId, catalog.sectionId(hit.path, hit.line))
        }
    }

    @Test fun uiStateInitialListContainsAll44AndSearchRefreshIsBounded() {
        val all = catalog.search("", SkillCatalog.Category.ALL, catalog.documents.size)
        assertEquals(44, all.size)
        val filtered = catalog.search("边界", SkillCatalog.Category.ALL, catalog.documents.size)
        assertTrue(filtered.isNotEmpty())
        assertTrue(filtered.size < 44)
    }

    @Test fun uiMarkdownLinksResolveToBundledDocuments() {
        val target = "17-中国法律安全与危机转介.md"
        val current = "references/knowledge/05-PUA操控与伦理替代.md"
        val resolved = current.substringBeforeLast('/') + "/" + target
        assertNotNull(catalog.document(resolved))
        assertFalse(catalog.document(resolved)!!.text.contains("[17-中国法律安全与危机转介.md]"))
    }

    @Test fun noDistilledDuplicateAssetsRemain() {
        assertFalse(File(dir, "reply_craft.md").exists())
        assertFalse(File(dir, "safety_crisis.md").exists())
    }
}
