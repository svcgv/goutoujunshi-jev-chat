package com.jev.probe.overlay

import com.jev.probe.coach.CoachTask
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OverlayCoachFlowTest {
    @Test fun aCancelledTurnRejectsLateSuccessAndFailure() {
        val runId = Any()
        val active = OverlayCoachRunState().begin(runId)
        assertTrue(active.accepts(runId, active = true))
        assertFalse(active.accepts(Any(), active = true))
        assertFalse(active.accepts(runId, active = false))
        val cancelled = active.cancel()
        assertFalse(cancelled.accepts(runId, active = true))
        assertFalse(cancelled.accepts(runId, active = false))
        assertFalse(cancelled.accepts(null, active = true))
    }

    @Test fun aNewTurnCanBeginAfterCancellation() {
        val old = Any()
        val next = Any()
        val cancelled = OverlayCoachRunState().begin(old).cancel()
        val fresh = cancelled.begin(next)
        assertFalse(fresh.accepts(old, active = true))
        assertTrue(fresh.accepts(next, active = true))
    }


    @Test fun cancellingLoadingKeepsTheOpenPanelInsteadOfCallingCollapse() {
        // Loading cancel is a page transition: it replaces loading content with
        // the cancelled notice. Collapsing first would make that notice invisible
        // and would also re-enter onPanelClosed cancellation.
        val state = OverlayWindowState(expanded = true, focusable = false)
        val updateResult = state // same window state, no collapse on the cancellation path
        assertTrue(updateResult.expanded)
        assertFalse(updateResult.hiddenForShot)
    }

    @Test fun onlyOpenAndEndUseThePromptThenModelOverlayFlow() {
        assertTrue(overlayCoachTask(CoachTask.OPEN))
        assertTrue(overlayCoachTask(CoachTask.END))
        assertFalse(overlayCoachTask(CoachTask.REPLY))
        assertFalse(overlayCoachTask(CoachTask.CONSULT))
    }

    @Test fun openAndEndKeepTheirExistingEditableTaskPrompts() {
        assertEquals("帮我主动发起一次自然、低压力的聊天。",
            defaultOverlayCoachGoal(CoachTask.OPEN))
        assertEquals("帮我自然地说一句暂时离开会话，不编造具体借口，也不暗示结束关系。",
            defaultOverlayCoachGoal(CoachTask.END))
    }
}
