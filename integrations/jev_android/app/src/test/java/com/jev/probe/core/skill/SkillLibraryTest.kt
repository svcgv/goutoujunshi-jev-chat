package com.jev.probe.core.skill

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Legacy constructor tests keep the public contract covered. */
class SkillLibraryTest {

    private val replyDoc = """
        # 实战话术编排器

        ## 一句话的生成流程
        先定本轮目标，再决定怎么回复；一句话只做一个主动作。
        为每句话留后续分支，对方拒绝时也能体面退出。这里的正文要够长才能成为一个片段。
    """.trimIndent()

    private fun library() = SkillLibrary(listOf("reply_craft.md" to replyDoc))

    @Test fun legacyEmptyLibraryIsSafe() {
        val empty = SkillLibrary(emptyList())
        assertTrue(empty.isEmpty())
    }

    @Test fun legacyKeywordsStillResolveForKnownTopics() {
        val path = "references/practical/实战话术编排器：从一句回复到后续分支.md"
        assertTrue(SkillDigest.topicTerms(path).contains("回复"))
        assertFalse(SkillDigest.topicTerms("unknown.md").contains("回复"))
    }

    @Test fun titleKeywordsRemainStable() {
        assertEquals(true, SkillDigest.titleTerms("从泛聊转邀约").contains("邀约"))
        assertTrue(SkillDigest.titleTerms("").isEmpty())
    }
}
