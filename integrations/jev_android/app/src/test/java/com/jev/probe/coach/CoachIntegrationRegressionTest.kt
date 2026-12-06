package com.jev.probe.coach

import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * Integration regression for the coach wiring: references the model actually
 * received, memory rows gated by the numbers actually sent, and transcript
 * restore that never re-searches the knowledge library.
 */
class CoachIntegrationRegressionTest {

    @get:Rule val temp = TemporaryFolder()

    // ------------------------------------------------------------- references

    @Test fun coachReferenceRoundTripsThroughJson() {
        val reference = CoachReference("references/knowledge/05.md#12", "标题", "references/knowledge/05.md", 12, 30)
        val decoded = CoachReference.decode(CoachReference.encode(listOf(reference))).single()
        assertEquals(reference, decoded)
    }

    @Test fun coachReferenceDecodeIgnoresBlankSectionIds() {
        val raw = JSONArray().put(org.json.JSONObject().put("title", "没有编号"))
        assertTrue(CoachReference.decode(raw).isEmpty())
    }

    @Test fun consultationStoreRestoresReferenceIdsWithoutSearch() {
        val store = ConsultationStore(temp.root)
        assertTrue(store.setEnabled(true))
        val turn = StoredTurn("问题", "回答", CoachTask.CONSULT, 7L,
            listOf("references/practical/a.md#3", "references/knowledge/b.md#9"))
        assertTrue(store.saveTurn("session", "obj-a", "标题", turn))
        val loaded = ConsultationStore(temp.root).get("session")!!.turns.single()
        assertEquals(listOf("references/practical/a.md#3", "references/knowledge/b.md#9"), loaded.referenceIds)
    }

    @Test fun legacyStoredTurnWithoutReferencesRestoresEmpty() {
        val store = ConsultationStore(temp.root)
        assertTrue(store.setEnabled(true))
        assertTrue(store.saveTurn("s", null, "标题", StoredTurn("q", "a", CoachTask.CONSULT, 1L)))
        val loaded = ConsultationStore(temp.root).get("s")!!.turns.single()
        assertTrue(loaded.referenceIds.isEmpty())
    }

    // -------------------------------------------------- verified-number wiring

    @Test fun conversationKeyPrefersTheEvidenceSessionOverTheContact() {
        assertEquals("ev-session", CoachMemoryPolicy.conversationKey("ev-session", "contact-1"))
        assertEquals("contact-1", CoachMemoryPolicy.conversationKey("", "contact-1"))
        assertEquals("", CoachMemoryPolicy.conversationKey("", null))
    }

    @Test fun modelRowIsCanonicalizedOntoThisTurnsNumbers() {
        val row = MemoryUpdate(MemoryScope.EVENT, "other", "事件", "主动道歉",
            sourceType = "model_inference", sourceRef = "msg:3")
        val prepared = CoachMemoryPolicy.prepareRow(row, "ev-session", "contact-1", sentCitations = setOf(3))
        assertEquals("msg:3@ev-session", prepared?.sourceRef)
        assertEquals("contact-1", prepared?.subjectId)
    }

    @Test fun citationsOutsideThisTurnsSentNumbersAreDropped() {
        val row = MemoryUpdate(MemoryScope.EVENT, "obj", "事件", "主动道歉", sourceRef = "msg:9")
        assertNull(CoachMemoryPolicy.prepareRow(row, "ev-session", "contact-1", setOf(3)))
        assertNull(CoachMemoryPolicy.prepareRow(row.copy(sourceRef = "msg:3-5"), "ev-session", "contact-1", setOf(3, 4, 5)))
        assertNull(CoachMemoryPolicy.prepareRow(row.copy(sourceRef = "msg:3@other-session"), "ev-session", "contact-1", setOf(3)))
    }

    @Test fun userScopeRowsStayOnTheReservedUserSubject() {
        val row = MemoryUpdate(MemoryScope.USER, "", "mbti", "INFP")
        val prepared = CoachMemoryPolicy.prepareRow(row, "", null, emptySet())
        assertEquals(MemoryGate.USER_SUBJECT_ID, prepared?.subjectId)
    }

    @Test fun userNarrationAndMessageNumbersBothPersistThroughTheGate() {
        val store = CoachMemoryStore(temp.root)
        assertTrue(store.enable())
        val refs = CoachMemoryPolicy.verifiedRefs("ev-session", "contact-1", setOf(3))
        val fromUser = MemoryUpdate(MemoryScope.EVENT, "contact-1", "见面", "线下见了一面",
            sourceRef = "user:turn")
        val fromTranscript = MemoryUpdate(MemoryScope.EVENT, "contact-1", "道歉", "对方主动道歉",
            sourceType = "model_inference", sourceRef = "msg:3", confidence = "medium")
        val prepared = listOf(fromUser, fromTranscript).mapNotNull {
            CoachMemoryPolicy.prepareRow(it, "ev-session", "contact-1", setOf(3))
        }
        val result = store.apply(prepared, MemoryOrigin.USER, refs)
        assertEquals(2, result.saved)
        assertTrue(store.list("contact-1").any { it.sourceRef == "user:turn" })
        // The real pipeline canonicalizes the wire ref before the gate sees it.
        val modelPrepared = CoachMemoryPolicy.prepareRow(MemoryUpdate(MemoryScope.EVENT, "contact-1",
            "道歉", "对方主动道歉", sourceType = "model_inference", sourceRef = "msg:3"),
            "ev-session", "contact-1", setOf(3))!!
        val modelResult = store.apply(listOf(modelPrepared), MemoryOrigin.MODEL, refs)
        assertEquals(1, modelResult.saved)
    }

    @Test fun sameCitationNumberInAnotherSessionCannotBind() {
        val refsA = CoachMemoryPolicy.verifiedRefs("session-a", "contact-1", setOf(3))
        val store = CoachMemoryStore(temp.root)
        assertTrue(store.enable())
        val row = MemoryUpdate(MemoryScope.EVENT, "contact-1", "道歉", "对方主动道歉",
            sourceType = "model_inference", sourceRef = "msg:3", confidence = "medium")
        val preparedA = CoachMemoryPolicy.prepareRow(row, "session-a", "contact-1", setOf(3))!!
        val saved = store.apply(listOf(preparedA), MemoryOrigin.MODEL, refsA)
        assertEquals(1, saved.saved)

        // A stored row bound to session-a replayed under session-b's gate is stale.
        val refsB = CoachMemoryPolicy.verifiedRefs("session-b", "contact-2", setOf(3))
        val staleRow = preparedA.copy(subjectId = "contact-2")
        val rejected = store.apply(listOf(staleRow), MemoryOrigin.MODEL, refsB)
        assertEquals(0, rejected.saved)
        assertTrue(rejected.reason.contains("已核对"))
        assertEquals(1, store.list().size)
    }

    @Test fun pausedConsentBlocksWritesUntilResumed() {
        val store = CoachMemoryStore(temp.root)
        assertTrue(store.enable())
        val refs = CoachMemoryPolicy.verifiedRefs("ev", "contact-1", setOf(3))
        fun prepared(field: String) = CoachMemoryPolicy.prepareRow(
            MemoryUpdate(MemoryScope.EVENT, "contact-1", field, "发生了一件事",
                sourceRef = "msg:3", confidence = "medium"),
            "ev", "contact-1", setOf(3))!!
        assertTrue(store.apply(listOf(prepared("事件")), MemoryOrigin.MODEL, refs).saved == 1)
        assertTrue(store.pause())
        val paused = store.apply(listOf(prepared("第二件事")), MemoryOrigin.MODEL, refs)
        assertEquals(0, paused.saved)
        assertTrue(paused.reason.contains("暂停"))
        assertTrue(store.resume())
        assertTrue(store.apply(listOf(prepared("第三件事")), MemoryOrigin.MODEL, refs).saved == 1)
    }

    @Test fun responseKeepsReferencesThroughCopy() {
        val base = CoachResponse("建议")
        val withRefs = base.copy(references = listOf(
            CoachReference("a.md#1", "标题", "a.md", 1, 5)))
        assertEquals(1, withRefs.references.size)
        assertFalse(base.hasSendableCopy)
    }
    // ------------------------------------------------ session questionnaire save

    @Test fun sessionProfileIdsStayStableThroughDraftRoundTrip() {
        val built = requireNotNull(SessionProfilesFactory.fromDrafts(
            SessionProfileDraft(codeName = "我"),
            listOf(
                SessionProfileDraft(codeName = "小林", mbti = "ENFJ"),
                SessionProfileDraft(codeName = "小林", goal = "先冷静")
            )
        ).profiles)
        val targets = built.comparisonTargets()
        assertTrue(targets.all { it.id.isNotBlank() })
        assertTrue(targets[0].id != targets[1].id)

        val drafts = built.toDrafts()
        val rebuilt = requireNotNull(SessionProfilesFactory.fromDrafts(drafts.first, drafts.second).profiles)
        assertEquals(built, rebuilt)
        assertEquals(targets.map { it.id }, rebuilt.comparisonTargets().map { it.id })
    }

    @Test fun sessionProfileRowsWriteOnlyExplicitlyFilledValues() {
        // The display label row is the one always-present row; nothing else is
        // written for a blank questionnaire profile.
        val blank = SessionProfile(SessionProfileRole.TARGET, "对象 1")
        val blankRows = SessionProfileRows.rows(blank, "sp-a", self = false)
        assertEquals(listOf("代号" to "对象 1"), blankRows.map { it.field to it.value })

        val narrated = SessionProfile(SessionProfileRole.TARGET, "小林",
            background = "同事，认识三个月", goal = "先恢复稳定联系")
        val rows = SessionProfileRows.rows(narrated, "sp-a", self = false)
        assertEquals(listOf("代号" to "小林", "背景" to "同事，认识三个月", "本轮目标" to "先恢复稳定联系"),
            rows.map { it.field to it.value })
        assertEquals(MemoryScope.OBJECT, rows.single { it.field == "代号" }.scope)
        assertTrue(rows.filter { it.field != "代号" }
            .all { it.scope == MemoryScope.RELATIONSHIP && it.subjectId == "sp-a" })

        val selfMbti = SessionProfile(SessionProfileRole.SELF, "我", mbti = "INFP")
        val selfRows = SessionProfileRows.rows(selfMbti, MemoryGate.USER_SUBJECT_ID, self = true)
        assertEquals(listOf("代号" to "我", "mbti" to "INFP"), selfRows.map { it.field to it.value })
        assertTrue(selfRows.all { it.scope == MemoryScope.USER })

        // Consent gate accepts every row without transcript evidence (user origin).
        val store = CoachMemoryStore(temp.root)
        assertTrue(store.enable())
        val result = store.apply(rows + selfRows, MemoryOrigin.USER)
        assertEquals(rows.size + selfRows.size, result.saved)
        assertTrue(store.list("sp-a").none { it.field == "mbti" || it.field == "subjective_score" })
    }

    @Test fun savedQuestionnaireSubjectsAreSelectableInLaterSessions() {
        val store = CoachMemoryStore(temp.root)
        assertTrue(store.enable())
        val profile = SessionProfile(SessionProfileRole.TARGET, "小林", mbti = "ENFJ",
            background = "同事，认识三个月", goal = "先恢复稳定联系", id = "sp-stable")
        val rows = SessionProfileRows.rows(profile, profile.id, self = false)
        assertTrue(store.apply(rows, MemoryOrigin.USER).saved == rows.size)

        // A later session (fresh instance over the same file) lists the subject
        // through subjects()/list() with its saved label and recalls its rows.
        val later = CoachMemoryStore(temp.root)
        assertTrue(later.status().enabled)
        assertTrue(later.subjects().contains("sp-stable"))
        assertEquals("小林", later.list("sp-stable").first { it.field == "代号" }.value)
        val context = later.contextFor("sp-stable")
        assertTrue(context.contains("小林"))
        assertTrue(context.contains("同事，认识三个月"))
        assertTrue(context.contains("先恢复稳定联系"))
        assertTrue(context.contains("ENFJ"))

        // While paused or revoked the subject is neither selectable nor recalled.
        assertTrue(later.pause())
        assertTrue(later.status().paused)
        assertEquals("", later.contextFor("sp-stable"))
        assertTrue(later.resume())
        assertTrue(later.contextFor("sp-stable").contains("小林"))
        assertTrue(later.revoke(false))
        assertTrue(!later.status().enabled)
        assertEquals("", later.contextFor("sp-stable"))
        assertTrue(later.revoke(true))
        assertFalse(later.subjects().contains("sp-stable"))
    }
}
