package com.jev.probe.evidence

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.File

/** Cross-module regression coverage for the synthetic emulator fixtures. */
class QaChatLabFixtureTest {
    @get:Rule val temp = TemporaryFolder()

    private fun source(name: String, text: String) = EvidenceSource(name) {
        ByteArrayInputStream(text.toByteArray(Charsets.UTF_8))
    }

    private fun fixture(name: String): String =
        requireNotNull(javaClass.classLoader?.getResource("qa/chatlab/$name")) {
            "test resource not found: qa/chatlab/$name"
        }.readText(Charsets.UTF_8)

    private fun store() = EvidenceStore(File(temp.newFolder(), "evidence"))

    @Test fun multiMemberFixtureKeepsIdsAndResolvesReplyReference() {
        val preview = store().stage(listOf(source(
            "multi_member_group.json",
            fixture("multi_member_group.json")
        )))

        assertFalse(preview.fatal)
        assertEquals(9, preview.messageCount)
        assertEquals(4, preview.members.size)
        assertEquals(2, preview.members.count { it.accountName == "小林" })
        assertEquals(0, preview.warningCount)
    }

    @Test fun differentGroupIdsCannotBeMerged() {
        val preview = store().stage(listOf(
            source("multi_member_group.json", fixture("multi_member_group.json")),
            source("mixed_conversation.json", fixture("mixed_conversation.json"))
        ))

        assertTrue(preview.fatal)
        assertTrue(preview.issues.any { it.code == "MIXED_CONVERSATION" })
    }
}
