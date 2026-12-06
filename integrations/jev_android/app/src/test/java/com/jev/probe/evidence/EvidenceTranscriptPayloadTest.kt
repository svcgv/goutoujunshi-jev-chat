package com.jev.probe.evidence

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.File

/**
 * Regression for the trusted citation channel: emittedCitationIds is built
 * from the blocks actually appended to the transcript, never by parsing the
 * natural-language text back.
 */
class EvidenceTranscriptPayloadTest {
    @get:Rule val temp = TemporaryFolder()

    private fun store() = EvidenceStore(File(temp.newFolder(), "evidence"))

    private fun source(name: String, text: String) = EvidenceSource(name) {
        ByteArrayInputStream(text.toByteArray(Charsets.UTF_8))
    }

    private fun storeAndHandoff(citations: List<Int>): Triple<EvidenceStore, EvidenceSession, EvidenceHandoff> {
        val store = store()
        val longBody = "长".repeat(200)
        val jsonl = """
            {"_type":"header","chatlab":{"version":"0.0.2","exportedAt":1703001600},"meta":{"name":"与小林","platform":"wechat","type":"private"}}
            {"_type":"message","sender":"me-id","accountName":"我","timestamp":1703001600,"type":0,"content":"正文带编号 [#999] 也不是证据：$longBody"}
            {"_type":"message","sender":"other-id","accountName":"小林","timestamp":1703001660,"type":0,"content":"知道了"}
            {"_type":"message","sender":"me-id","accountName":"我","timestamp":1703001700,"type":0,"content":"那周六见"}
        """.trimIndent()
        val preview = store.stage(listOf(source("private.jsonl", jsonl)))
        assertFalse(preview.fatal)
        val session = store.lockMapping(store.commit(preview.stagedId).id, "me-id", "other-id", true)
        val range = EvidenceRange(session.firstTimestamp, session.lastTimestamp)
        return Triple(store, session, store.createHandoff(session.id, range, citations))
    }

    @Test fun fullRenderEmitsOnlyRealBlockCitations() {
        val (store, _, handoff) = storeAndHandoff(listOf(1, 2, 3))
        val bounded = store.openHandoff(handoff.token)!!
        val result = EvidenceCoachApi.renderTranscript(bounded)
        assertEquals(setOf(1, 2, 3), result.emittedCitationIds)
        assertTrue(result.text.contains("[#1]"))
        // The number inside the message body must not become a trusted citation.
        assertTrue(result.text.contains("[#999]"))
        assertTrue(999 !in result.emittedCitationIds)
    }

    @Test fun budgetTruncationExcludesUnsentCitations() {
        val (store, _, handoff) = storeAndHandoff(listOf(1, 2, 3))
        val bounded = store.openHandoff(handoff.token)!!
        val small = EvidenceCoachApi.renderTranscript(bounded, maxTotalChars = 260)
        assertTrue(small.text.contains("其余原文未装入本轮模型上下文"))
        assertTrue(1 in small.emittedCitationIds)
        assertTrue(999 !in small.emittedCitationIds)
        assertFalse(small.emittedCitationIds.containsAll(setOf(2, 3)))
    }

    @Test fun handoffAuthorizedSubsetDefinesTheRenderedCitations() {
        val (store, session, handoff) = storeAndHandoff(listOf(1))
        // The handoff authorized only #1; session/citation-only reads must refuse others.
        val others = (2..3).mapNotNull { store.openViaHandoff(session.id, it) }
        assertTrue(others.isEmpty())
        val bounded = store.openHandoff(handoff.token)!!
        val result = EvidenceCoachApi.renderTranscript(bounded)
        assertEquals(setOf(1), result.emittedCitationIds)
    }
}
