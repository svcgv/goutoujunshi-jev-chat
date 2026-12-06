package com.jev.probe.coach

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SessionProfilesTest {
    @Test fun questionnaireCanBeSkippedWithoutCreatingProfiles() {
        assertTrue(SessionProfilesFactory.skipped() is SessionProfileResult.Skipped)
    }

    @Test fun oneTargetCollectsAllOptionalFieldsAndNormalizesMbti() {
        val result = SessionProfilesFactory.fromDrafts(
            self = SessionProfileDraft(
                codeName = "  我 ",
                mbti = "infp",
                subjectiveScore = " 82 ",
                background = "最近沟通变少",
                goal = "确认关系"
            ),
            targets = listOf(SessionProfileDraft(
                codeName = " 小林 ",
                mbti = "Enfj",
                subjectiveScore = "76",
                background = "同事，认识三个月",
                goal = "先恢复稳定联系"
            ))
        )
        assertTrue(result.isSuccess)
        val profiles = requireNotNull(result.profiles)
        assertEquals("我", profiles.self.codeName)
        assertEquals("INFP", profiles.self.mbti)
        assertEquals(82, profiles.self.subjectiveScore)
        assertEquals("确认关系", profiles.self.goal)
        assertEquals("小林", profiles.targets.single().codeName)
        assertEquals("ENFJ", profiles.targets.single().mbti)
        assertEquals(76, profiles.targets.single().subjectiveScore)
    }

    @Test fun multipleTargetsRemainDistinctAndAreReturnedInEnteredOrder() {
        val result = SessionProfilesFactory.fromDrafts(
            SessionProfileDraft(codeName = "我"),
            listOf(
                SessionProfileDraft(codeName = "对象A", goal = "推进"),
                SessionProfileDraft(codeName = "对象B", goal = "退出")
            )
        )
        val profiles = requireNotNull(result.profiles)
        assertEquals(listOf("对象A", "对象B"), profiles.comparisonTargets().map { it.codeName })
        assertEquals(SessionProfileRole.TARGET, profiles.comparisonTargets()[1].role)
    }

    @Test fun blankRowsAreAllowedAndReceiveOnlyGenericDisplayFallbacks() {
        val result = SessionProfilesFactory.fromDrafts(
            SessionProfileDraft(),
            listOf(SessionProfileDraft())
        )
        assertTrue(result.isSuccess)
        val profiles = requireNotNull(result.profiles)
        assertEquals("本人", profiles.self.codeName)
        assertEquals("对象 1", profiles.targets.single().codeName)
        assertEquals("", profiles.self.mbti)
        assertEquals(null, profiles.self.subjectiveScore)
    }

    @Test fun invalidMbtiAndScoreReturnFieldIssuesInsteadOfPartialProfiles() {
        val result = SessionProfilesFactory.fromDrafts(
            SessionProfileDraft(codeName = "我", subjectiveScore = "101"),
            listOf(SessionProfileDraft(codeName = "对象", mbti = "ABCD", subjectiveScore = "不是数字"))
        )
        assertFalse(result.isSuccess)
        assertEquals(null, result.profiles)
        assertEquals(setOf("self.score", "targets[0].mbti", "targets[0].score"),
            result.issues.map { it.field }.toSet())
    }

    @Test fun completedProfilesRoundTripThroughDraftsWithoutStorage() {
        val built = SessionProfilesFactory.fromDrafts(
            SessionProfileDraft(codeName = "我", mbti = "ISFJ", subjectiveScore = "60", goal = "修复"),
            listOf(SessionProfileDraft(codeName = "阿青", mbti = "ENTP", subjectiveScore = "70", goal = "邀约"))
        )
        val original = requireNotNull(built.profiles)
        val drafts = original.toDrafts()
        val rebuilt = requireNotNull(SessionProfilesFactory.fromDrafts(drafts.first, drafts.second).profiles)
        assertEquals(original, rebuilt)
        assertNotNull(SessionProfileResult.Completed(rebuilt))
    }

    @Test fun noTargetsIsRejectedUnlessTheUserExplicitlySkips() {
        val result = SessionProfilesFactory.fromDrafts(SessionProfileDraft(codeName = "我"), emptyList())
        assertFalse(result.isSuccess)
        assertTrue(result.issues.any { it.field == "targets" })
        assertTrue(SessionProfilesFactory.skipped() is SessionProfileResult.Skipped)
    }
}
