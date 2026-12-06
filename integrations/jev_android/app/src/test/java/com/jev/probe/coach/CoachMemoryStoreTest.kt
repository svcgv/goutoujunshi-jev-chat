package com.jev.probe.coach

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class CoachMemoryStoreTest {
    @get:Rule val temp = TemporaryFolder()
    private fun store() = CoachMemoryStore(temp.root)

    private fun update(field: String = "stage", value: String = "互相了解",
                       scope: MemoryScope = MemoryScope.RELATIONSHIP,
                       subject: String = "obj-a", occurred: String = "",
                       sourceType: String = "user_report", sourceRef: String = "",
                       confidence: String = "medium") =
        MemoryUpdate(scope, subject, field, value, sourceType, sourceRef, occurred, confidence)

    private fun userNarration(field: String, value: String, occurred: String) =
        update(field, value, MemoryScope.EVENT, occurred = occurred, sourceRef = "user:turn")

    @Test fun disabledMemoryRejectsWrites() {
        val result = store().apply(listOf(update()))
        assertEquals(0, result.saved)
        assertTrue(result.reason.contains("尚未同意"))
    }

    @Test fun enabledMemoryPersistsAndLoads() {
        val s = store()
        assertTrue(s.enable())
        assertEquals(1, s.apply(listOf(update())).saved)
        assertEquals(1, CoachMemoryStore(temp.root).list("obj-a").size)
    }

    @Test fun sameStableFieldUpdatesInsteadOfAccumulating() {
        val s = store(); s.enable()
        s.apply(listOf(update(value = "刚认识")))
        s.apply(listOf(update(value = "互相了解")))
        val rows = s.list("obj-a")
        assertEquals(1, rows.size)
        assertEquals("互相了解", rows.single().value)
    }

    @Test fun pauseStopsAutomaticWritesAndResumeRestoresThem() {
        val s = store(); s.enable(); assertTrue(s.pause())
        assertEquals(0, s.apply(listOf(update())).saved)
        assertTrue(s.resume())
        assertEquals(1, s.apply(listOf(update())).saved)
    }

    @Test fun pauseStopsWritesAndRecallUntilResumedOrRevoked() {
        val s = store(); s.enable()
        s.apply(listOf(update("mbti", "INTJ", MemoryScope.USER, "user"), update()))
        assertTrue(s.pause())
        assertEquals(0, s.apply(listOf(update(field = "extra", value = "x"))).saved)
        assertEquals("", s.contextFor("obj-a"))
        assertTrue(s.resume())
        assertTrue(s.contextFor("obj-a").contains("互相了解"))
        assertTrue(s.revoke(false))
        assertEquals("", s.contextFor("obj-a"))
    }

    @Test fun undoRestoresPreviousValue() {
        val s = store(); s.enable()
        s.apply(listOf(update(value = "刚认识")))
        s.apply(listOf(update(value = "暧昧")))
        assertTrue(s.undo())
        assertEquals("刚认识", s.list("obj-a").single().value)
    }

    @Test fun eventAndHypothesisCapsAreEnforcedPerSubject() {
        val s = store(); s.enable()
        repeat(25) { i -> s.apply(listOf(userNarration("event_$i", "事件 $i",
            "2026-10-${(i % 9) + 1}"))) }
        repeat(8) { i -> s.apply(listOf(update("hyp_$i", "暂定 $i", MemoryScope.HYPOTHESIS,
            sourceRef = "user:turn", confidence = "low"))) }
        assertEquals(20, s.list("obj-a").count { it.scope == MemoryScope.EVENT })
        assertEquals(5, s.list("obj-a").count { it.scope == MemoryScope.HYPOTHESIS })
    }

    @Test fun valuesAreLimitedToTwoHundredCharacters() {
        val s = store(); s.enable()
        s.apply(listOf(update(value = "长".repeat(260))))
        assertEquals(200, s.list("obj-a").single().value.length)
    }

    @Test fun recallIncludesUserButNotAnotherObject() {
        val s = store(); s.enable()
        s.apply(listOf(update("mbti", "INTJ", MemoryScope.USER, "user"),
            update("stage", "暧昧", MemoryScope.RELATIONSHIP, "obj-a"),
            update("stage", "稳定", MemoryScope.RELATIONSHIP, "obj-b")))
        val text = s.contextFor("obj-a")
        assertTrue(text.contains("INTJ"))
        assertTrue(text.contains("暧昧"))
        assertFalse(text.contains("稳定"))
    }

    @Test fun disableKeepsDataButRevokeDeleteRemovesIt() {
        val s = store(); s.enable(); s.apply(listOf(update()))
        assertTrue(s.revoke(false))
        assertFalse(s.status().enabled)
        assertEquals(1, s.status().items.size)
        assertTrue(s.revoke(true))
        assertTrue(s.status().items.isEmpty())
    }

    @Test fun correctChangesValueAndRecordsSource() {
        val s = store(); s.enable(); s.apply(listOf(update()))
        val id = s.list("obj-a").single().id
        assertTrue(s.correct(id, "已确认恋爱"))
        assertEquals("已确认恋爱", s.list("obj-a").single().value)
        assertEquals("user_correction", s.list("obj-a").single().sourceType)
    }

    @Test fun modelOriginCannotWriteStableFacts() {
        val s = store(); s.enable()
        val result = s.apply(listOf(update()), MemoryOrigin.MODEL)
        assertEquals(0, result.saved)
        assertTrue(result.reason.contains("稳定事实"))
        assertTrue(s.list("obj-a").isEmpty())
    }

    @Test fun modelOriginAcceptsVerifiedEventsAndGroundedHypotheses() {
        val s = store(); s.enable()
        val refs = MemoryGate.verifiedRefs("conv-a", listOf(3, 5))
        val result = s.apply(listOf(
            update("repair", "主动道歉并约了时间", MemoryScope.EVENT,
                occurred = "2026-12-03", sourceRef = "msg:3@conv-a", confidence = "high"),
            update("intent", "可能在犹豫", MemoryScope.HYPOTHESIS,
                sourceType = "model_inference", sourceRef = "msg:5@conv-a", confidence = "low")
        ), MemoryOrigin.MODEL, refs)
        assertEquals(2, result.saved)
        assertEquals(2, s.list("obj-a").size)
    }

    @Test fun messageBindingsAreCheckedAgainstTheDisplayedTurn() {
        val s = store(); s.enable()
        val refs = MemoryGate.verifiedRefs("conv-a", listOf(3))
        val stale = s.apply(listOf(update("repair", "x", MemoryScope.EVENT,
            sourceRef = "msg:3@conv-b")), MemoryOrigin.USER, refs)
        assertEquals(0, stale.saved)
        assertTrue(stale.reason.contains("已核对"))
        val fresh = s.apply(listOf(update("repair", "x", MemoryScope.EVENT,
            sourceRef = "msg:3@conv-a")), MemoryOrigin.USER, refs)
        assertEquals(1, fresh.saved)
    }

    @Test fun writeFailureIsSurfacedNotSilentlyDropped() {
        val dir = temp.newFolder("mem")
        val s = CoachMemoryStore(dir)
        assertTrue(s.enable())
        assertEquals(1, s.apply(listOf(update(field = "first", value = "v1"))).saved)
        dir.setWritable(false)
        try {
            val result = s.apply(listOf(update()))
            assertEquals(0, result.saved)
            assertTrue(result.reason.contains("写入失败"))
            assertEquals(1, s.status().items.size)
        } finally {
            dir.setWritable(true)
        }
    }

    @Test fun legacyFileWithoutOptionalFieldsStillLoads() {
        val dir = temp.newFolder("legacy")
        File(dir, "coach_memory.json").writeText(JSONObject()
            .put("version", 1)
            .put("enabled", true)
            .put("items", JSONArray().put(JSONObject()
                .put("id", "m-old")
                .put("scope", "RELATIONSHIP")
                .put("subjectId", "obj-a")
                .put("field", "stage")
                .put("value", "刚认识")
                .put("sourceType", "user_report")
                .put("updatedAt", 123L)))
            .toString())
        val status = CoachMemoryStore(dir).status()
        assertTrue(status.enabled)
        assertEquals(1, status.items.size)
        assertEquals("刚认识", status.items.single().value)
    }

    @Test fun subjectsListUserFirstThenObjects() {
        val s = store(); s.enable()
        s.apply(listOf(
            update("mbti", "INTJ", MemoryScope.USER, "user"),
            update("stage", "暧昧", MemoryScope.RELATIONSHIP, "obj-b"),
            update("stage", "刚认识", MemoryScope.RELATIONSHIP, "obj-a")))
        assertEquals(listOf("user", "obj-b", "obj-a"), s.subjects())
    }

    @Test fun deleteSubjectOnlyAffectsThatSubject() {
        val s = store(); s.enable()
        s.apply(listOf(
            update("mbti", "INTJ", MemoryScope.USER, "user"),
            update("stage", "暧昧", MemoryScope.RELATIONSHIP, "obj-a"),
            update("stage", "稳定", MemoryScope.RELATIONSHIP, "obj-b")))
        assertTrue(s.deleteSubject("obj-a"))
        assertEquals(2, s.status().items.size)
        assertEquals(listOf("user", "obj-b"), s.subjects())
    }

    @Test fun deleteSubjectAlsoPurgesUndoSnapshots() {
        val s = store(); s.enable()
        s.apply(listOf(update(subject = "obj-a")))
        s.apply(listOf(update(subject = "obj-b", value = "另一段")))
        s.apply(listOf(update("goal", "想清楚", subject = "obj-b")))
        assertEquals(3, s.status().items.size)
        assertTrue(s.deleteSubject("obj-a"))
        // obj-b rows survive; obj-a cannot come back through any snapshot.
        assertEquals(listOf("obj-b", "obj-b"), s.status().items.map { it.subjectId })
        assertTrue(s.undo())
        assertEquals(listOf("obj-b"), s.status().items.map { it.subjectId })
        assertFalse(s.undo())
        assertEquals(listOf("obj-b"), s.status().items.map { it.subjectId })
    }

    @Test fun shortSingleFieldContextIsKeptWhole() {
        val s = store(); s.enable()
        s.apply(listOf(update(value = "刚认识")))
        assertTrue(s.contextFor("obj-a").contains("刚认识"))
    }

    @Test fun legacyRowsWithUnknownScopeAreSkippedNotCoerced() {
        val dir = temp.newFolder("legacy2")
        File(dir, "coach_memory.json").writeText(JSONObject()
            .put("version", 1)
            .put("enabled", true)
            .put("items", JSONArray()
                .put(JSONObject()
                    .put("id", "m-bad").put("scope", "SCORE")
                    .put("subjectId", "obj-a").put("field", "stage")
                    .put("value", "未知范围行").put("updatedAt", 1L))
                .put(JSONObject()
                    .put("id", "m-ok").put("scope", "RELATIONSHIP")
                    .put("subjectId", "obj-a").put("field", "stage")
                    .put("value", "刚认识").put("updatedAt", 2L)))
            .toString())
        val status = CoachMemoryStore(dir).status()
        assertTrue(status.enabled)
        assertEquals(1, status.items.size)
        assertEquals("刚认识", status.items.single().value)
    }

    @Test fun correctKeepsTheVerifiedEventBinding() {
        val s = store(); s.enable()
        val refs = MemoryGate.verifiedRefs("conv-a", listOf(3))
        s.apply(listOf(update("repair", "x", MemoryScope.EVENT,
            sourceRef = "msg:3@conv-a")), MemoryOrigin.USER, refs)
        val row = s.list("obj-a").single()
        assertTrue(s.correct(row.id, "主动道歉并约了时间"))
        val corrected = s.list("obj-a").single()
        assertEquals("主动道歉并约了时间", corrected.value)
        assertEquals("msg:3@conv-a", corrected.sourceRef)
        assertEquals("user_correction", corrected.sourceType)
    }
}
