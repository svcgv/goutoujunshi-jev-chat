package com.jev.probe.capture

import com.jev.probe.coach.CoachTask
import com.jev.probe.core.ChatSnapshot
import com.jev.probe.core.Msg
import com.jev.probe.overlay.OverlayCoachTurn
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

class OverlayCoachRequestTest {
    private val snapshot = ChatSnapshot("小林", listOf(Msg("other", "周六看展吗？")))

    @Test fun openAndEndCarryTheEditableGoalAndSelectedContext() {
        listOf(CoachTask.OPEN, CoachTask.END).forEach { task ->
            val request = buildOverlayCoachRequest(
                task,
                OverlayCoachTurn("  帮我处理这一轮  ", true, true),
                snapshot,
                "contact-lin",
                "约会中"
            )
            assertEquals(task, request?.task)
            assertEquals("帮我处理这一轮", request?.userGoal)
            assertEquals(snapshot, request?.snapshot)
            assertEquals("contact-lin", request?.contactId)
            assertEquals("约会中", request?.relationship)
        }
    }

    @Test fun contextSwitchesCanRemoveTheChatAndStoredProfile() {
        val request = buildOverlayCoachRequest(
            CoachTask.OPEN,
            OverlayCoachTurn("发起一句自然的话", false, false),
            snapshot,
            "contact-lin",
            "约会中"
        )
        assertEquals(CoachTask.OPEN, request?.task)
        assertNull(request?.snapshot)
        assertNull(request?.contactId)
        assertEquals("", request?.relationship)
    }

    @Test fun replyAndConsultDoNotBypassTheirOwnEntryFlows() {
        val turn = OverlayCoachTurn("不能绕过人工核对", true, true)
        assertNull(buildOverlayCoachRequest(
            CoachTask.REPLY, turn, snapshot, "contact-lin", "约会中"))
        assertNull(buildOverlayCoachRequest(
            CoachTask.CONSULT, turn, snapshot, "contact-lin", "约会中"))
    }

    @Test fun onlyAnUnchangedReviewedTranscriptCanEnterTheNextTurn() {
        assertNull(reviewedOverlayCoachSnapshot(snapshot, null, "cn.chat"))
        assertNull(reviewedOverlayCoachSnapshot(
            snapshot, ChatSnapshot("小林", listOf(Msg("other", "改天吧"))), "cn.chat"))
        assertNull(reviewedOverlayCoachSnapshot(snapshot, snapshot, ""))
        assertSame(snapshot, reviewedOverlayCoachSnapshot(snapshot, snapshot, "cn.chat"))
    }

    @Test fun openAndEndCanOfferFillWithoutSendingAnUnreviewedSnapshotToTheModel() {
        val request = buildOverlayCoachRequest(
            CoachTask.OPEN,
            OverlayCoachTurn("发起一句自然的话", includeReviewedChat = false, includeStoredContext = true),
            snapshot,
            "contact-lin",
            "约会中"
        )
        assertNull(request?.snapshot)

        val fillTarget = overlayCoachFillTarget(snapshot, null, "cn.chat")
        assertNotNull(fillTarget)
        assertEquals("小林", fillTarget?.title)
        assertEquals(snapshot.messages, fillTarget?.messages)
    }

    @Test fun fillTargetCanCarryTheConfirmedNameWhenTheWindowTitleIsHidden() {
        val opaque = ChatSnapshot(null, listOf(Msg("other", "在吗")))
        val target = overlayCoachFillTarget(opaque, "小林", "com.tencent.mm")
        assertEquals("小林", target?.title)
        assertEquals(opaque.messages, target?.messages)
        assertNull(overlayCoachFillTarget(null, "小林", ""))
    }

    @Test fun replyFillFreezesTheReviewedConversationBeforeAChatSwitch() {
        val currentAtGeneration = ChatSnapshot("小林", listOf(
            Msg("other", "周六下午一起去看展吗？"),
            Msg("me", "我看下时间，晚点回你。")
        ))
        val reviewed = ChatSnapshot("小林", listOf(
            Msg("other", "周六下午一起去看展吗？"),
            Msg("me", "我看下时间，晚点回你。")
        ))
        val frozen = replyFillTarget(currentAtGeneration, reviewed, null, "com.tencent.mm")
        assertEquals(currentAtGeneration, frozen)

        // A later currentSnapshot must never replace the original fill target.
        val switchedCurrent = ChatSnapshot("小周", listOf(
            Msg("other", "下周有空吃个饭吗？"),
            Msg("me", "可以，周四晚上怎么样？")
        ))
        assertFalse(chatIdentityMatchesForWrite(frozen!!, switchedCurrent))
        // A mismatched generation-time current value must fall back to reviewed.
        assertEquals(reviewed,
            replyFillTarget(switchedCurrent, reviewed, null, "com.tencent.mm"))
    }

    @Test fun anOverlayWindowIsNeverSelectedAsTheChatRoot() {
        val candidates = listOf(
            ChatWindowCandidate(0, "com.goutoujunshi.chat", true, true, 9_000),
            ChatWindowCandidate(1, "com.tencent.mm", true, false, 7_000),
            ChatWindowCandidate(2, "com.tencent.mobileqq", true, true, 8_000)
        )
        assertEquals(1, selectChatWindowCandidate(
            candidates,
            preferredPackage = "com.tencent.mm",
            ownPackage = "com.goutoujunshi.chat",
            supportedPackages = setOf("com.tencent.mm", "com.tencent.mobileqq")
        )?.index)
        assertEquals(2, selectChatWindowCandidate(
            candidates,
            preferredPackage = null,
            ownPackage = "com.goutoujunshi.chat",
            supportedPackages = setOf("com.tencent.mm", "com.tencent.mobileqq")
        )?.index)
        assertNull(selectChatWindowCandidate(
            listOf(ChatWindowCandidate(0, "com.goutoujunshi.chat", true, true, 9_000),
                ChatWindowCandidate(1, "com.example.keyboard", true, true, 8_000)),
            preferredPackage = null,
            ownPackage = "com.goutoujunshi.chat",
            supportedPackages = setOf("com.tencent.mm")
        ))
    }
}
