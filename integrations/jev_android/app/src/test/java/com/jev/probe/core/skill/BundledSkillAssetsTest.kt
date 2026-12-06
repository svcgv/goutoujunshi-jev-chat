package com.jev.probe.core.skill

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** The real asset directory must stay readable and retrievable. */
class BundledSkillAssetsTest {
    private val dir = File("src/main/assets/skill")
    private val catalog by lazy { SkillCatalog.load { name -> File(dir, name).readText(Charsets.UTF_8) } }

    @Test fun fullLibraryIsPresentAndBounded() {
        assertEquals(44, catalog.documents.size)
        val total = catalog.documents.sumOf { it.text.length }
        assertTrue("unexpected asset size: $total", total in 100_000..400_000)
    }

    @Test fun realDocumentsProduceRetrievableSections() {
        assertTrue(catalog.searchSections("她问周末有没有空，我想约她出来见一面").isNotEmpty())
        val hits = catalog.searchSections("对方一直威胁我，还说要到我单位堵我", limit = 3)
        assertTrue(hits.any { it.path.contains("17-中国法律") || it.path.contains("08-同意") })
    }

    @Test fun everyDocumentContributesAtLeastOneSection() {
        for (doc in catalog.documents) {
            assertTrue("no section parsed from ${doc.path}", catalog.sections.any { it.path == doc.path })
        }
    }
}
