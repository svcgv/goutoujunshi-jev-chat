package com.jev.probe.coach

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MemoryGateTest {

    private fun update(
        scope: MemoryScope = MemoryScope.RELATIONSHIP,
        field: String = "stage",
        value: String = "互相了解",
        subject: String = "obj-a",
        sourceType: String = "user_report",
        sourceRef: String = "",
        occurredAt: String = "",
        confidence: String = "medium"
    ) = MemoryUpdate(scope, subject, field, value, sourceType, sourceRef, occurredAt, confidence)

    @Test fun unknownScopeWireIsRejectedInsteadOfCoerced() {
        assertNull(MemoryGate.scopeFromWire(null))
        assertNull(MemoryGate.scopeFromWire(""))
        assertNull(MemoryGate.scopeFromWire("score"))
        assertNull(MemoryGate.scopeFromWire("User Fact"))
        assertEquals(MemoryScope.USER, MemoryGate.scopeFromWire("USER"))
        assertEquals(MemoryScope.OBJECT, MemoryGate.scopeFromWire("object"))
        assertEquals(MemoryScope.EVENT, MemoryGate.scopeFromWire("event"))
        assertEquals(MemoryScope.HYPOTHESIS, MemoryGate.scopeFromWire("hypothesis"))
    }

    @Test fun modelOutputCannotWriteStableFacts() {
        val user = MemoryGate.check(update(MemoryScope.USER, field = "mbti", subject = MemoryGate.USER_SUBJECT_ID),
            MemoryOrigin.MODEL)
        assertNull(user.update)
        assertTrue(user.reason.contains("用户档案"))

        listOf(MemoryScope.OBJECT, MemoryScope.RELATIONSHIP).forEach { scope ->
            val fact = MemoryGate.check(update(scope), MemoryOrigin.MODEL)
            assertNull(fact.update)
            assertTrue(fact.reason.contains("稳定事实"))
        }
    }

    @Test fun verifiedRefsAreMembershipCheckedAgainstTheDisplayedTurn() {
        val refs = MemoryGate.verifiedRefs("conv-a", listOf(1, 2, 3))
        assertEquals(setOf("msg:1@conv-a", "msg:2@conv-a", "msg:3@conv-a"), refs)
        assertEquals("msg:3@conv-a", MemoryGate.eventRef(3, "conv-a"))

        val accepted = MemoryGate.check(
            update(MemoryScope.EVENT, field = "repair", value = "主动道歉",
                sourceRef = "msg:3@conv-a", occurredAt = "2026-12-03"),
            MemoryOrigin.MODEL, refs)
        assertEquals("msg:3@conv-a", accepted.update?.sourceRef)

        val plain = MemoryGate.check(
            update(MemoryScope.EVENT, field = "repair", value = "主动道歉",
                sourceRef = "msg:3", occurredAt = "2026-12-03"),
            MemoryOrigin.MODEL, refs)
        assertEquals("msg:3@conv-a", plain.update?.sourceRef)

        val range = MemoryGate.check(
            update(MemoryScope.EVENT, field = "exchange", value = "连续往来",
                sourceRef = "msg:2-4"),
            MemoryOrigin.MODEL, refs)
        assertNull(range.update)
        assertTrue(range.reason.contains("已核对"))

        val unverified = MemoryGate.check(
            update(MemoryScope.EVENT, field = "repair", value = "主动道歉", sourceRef = "msg:9@conv-a"),
            MemoryOrigin.MODEL, refs)
        assertNull(unverified.update)
        assertTrue(unverified.reason.contains("已核对"))
    }

    @Test fun sameMessageNumberInAnotherSessionCannotPass() {
        val refs = MemoryGate.verifiedRefs("conv-b", listOf(3))
        val stale = MemoryGate.check(
            update(MemoryScope.EVENT, sourceRef = "msg:3@conv-a"),
            MemoryOrigin.MODEL, refs)
        assertNull(stale.update)
        assertTrue(stale.reason.contains("已核对"))
    }

    @Test fun userNarrationEventsDoNotRequireTranscript() {
        val accepted = MemoryGate.check(
            update(MemoryScope.EVENT, field = "first_meeting", value = "线下见了一面",
                sourceRef = "user:turn"),
            MemoryOrigin.USER, verifiedRefs = emptySet())
        assertEquals("user:turn", accepted.update?.sourceRef)
    }

    @Test fun userCitedMessageNumbersMustAlsoBeVerified() {
        val refs = MemoryGate.verifiedRefs("conv-a", listOf(3))
        val ok = MemoryGate.check(update(MemoryScope.EVENT, sourceRef = "msg:3@conv-a"),
            MemoryOrigin.USER, refs)
        assertEquals("msg:3@conv-a", ok.update?.sourceRef)

        val stale = MemoryGate.check(update(MemoryScope.EVENT, sourceRef = "msg:3@conv-b"),
            MemoryOrigin.USER, refs)
        assertNull(stale.update)
    }

    @Test fun userNarrationMustCiteThisTurnStatementOrVerifiedMessages() {
        val rejected = MemoryGate.check(update(MemoryScope.EVENT, sourceRef = "settings"),
            MemoryOrigin.USER, emptySet())
        assertNull(rejected.update)
        assertTrue(rejected.reason.contains("user:turn"))
    }

    @Test fun eventOrHypothesisWithoutAnyRefIsRejected() {
        val event = MemoryGate.check(update(MemoryScope.EVENT, sourceRef = ""),
            MemoryOrigin.USER, emptySet())
        assertNull(event.update)
        val hypothesis = MemoryGate.check(update(MemoryScope.HYPOTHESIS, sourceRef = ""),
            MemoryOrigin.USER, emptySet())
        assertNull(hypothesis.update)
    }

    @Test fun modelHypothesesNeedVerifiedEvidenceAndConfidence() {
        val refs = MemoryGate.verifiedRefs("conv-a", listOf(3))
        val ok = MemoryGate.check(
            update(MemoryScope.HYPOTHESIS, field = "intent", value = "可能在犹豫",
                sourceType = "model_inference", sourceRef = "msg:3@conv-a", confidence = "low"),
            MemoryOrigin.MODEL, refs)
        assertEquals("low", ok.update?.confidence)

        val noConfidence = MemoryGate.check(
            update(MemoryScope.HYPOTHESIS, sourceRef = "msg:3@conv-a", confidence = ""),
            MemoryOrigin.MODEL, refs)
        assertNull(noConfidence.update)
        assertTrue(noConfidence.reason.contains("置信度"))
    }

    @Test fun invalidConfidenceIsRejectedForAnyOrigin() {
        val rejected = MemoryGate.check(update(confidence = "0.9"), MemoryOrigin.USER, emptySet())
        assertNull(rejected.update)
        assertTrue(rejected.reason.contains("置信度"))
    }

    @Test fun blankFieldSubjectOrValueIsRejected() {
        assertNull(MemoryGate.check(update(value = "  "), MemoryOrigin.USER, emptySet()).update)
        assertNull(MemoryGate.check(update(field = "  "), MemoryOrigin.USER, emptySet()).update)
        assertNull(MemoryGate.check(update(subject = " "), MemoryOrigin.USER, emptySet()).update)
    }

    @Test fun userFactsAreAcceptedAndNormalized() {
        val row = MemoryGate.check(
            update(MemoryScope.OBJECT, field = "  mbti  ", value = "\u0000 INTJ  ",
                subject = "  obj-a  "),
            MemoryOrigin.USER, emptySet())
        assertEquals("mbti", row.update?.field)
        assertEquals("INTJ", row.update?.value)
        assertEquals("obj-a", row.update?.subjectId)
        assertEquals("medium", row.update?.confidence)
    }

    @Test fun subjectiveScoreMustBeAnIntegerFromZeroToHundred() {
        val ok = MemoryGate.check(update(field = "subjective_score", value = "45"),
            MemoryOrigin.USER, emptySet())
        assertEquals("45", ok.update?.value)
        listOf("145", "-3", "85.5", "45分", "abc").forEach { bad ->
            val rejected = MemoryGate.check(update(field = "subjective_score", value = bad),
                MemoryOrigin.USER, emptySet())
            assertNull(rejected.update)
            assertTrue(rejected.reason.contains("0–100"))
        }
    }

    @Test fun messageShapeDetectionDoesNotTrustFormattingAlone() {
        assertTrue(MemoryGate.isMessageRef("msg:3@conv-a"))
        assertFalse(MemoryGate.isMessageRef("user:turn"))
        assertFalse(MemoryGate.isMessageRef(""))
    }

    @Test fun prefilterShapeCheckAcceptsPlainRefsOnly() {
        assertTrue(MemoryGate.isVerifiedMessageRef("msg:3"))
        assertTrue(MemoryGate.isVerifiedMessageRef("msg:3-7"))
        assertTrue(MemoryGate.isVerifiedMessageRef("msg:3,msg:5"))
        assertFalse(MemoryGate.isVerifiedMessageRef("msg:3@conv-a"))
        assertFalse(MemoryGate.isVerifiedMessageRef("msg:9-3"))
        assertFalse(MemoryGate.isVerifiedMessageRef("msg:0"))
        assertFalse(MemoryGate.isVerifiedMessageRef("user:turn"))
        assertFalse(MemoryGate.isVerifiedMessageRef(""))
    }
}
