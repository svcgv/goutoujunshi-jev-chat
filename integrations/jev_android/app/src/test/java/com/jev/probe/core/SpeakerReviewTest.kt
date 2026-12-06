package com.jev.probe.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertThrows
import org.junit.Test

class SpeakerReviewTest {
    private val snapshot = ChatSnapshot("对象", listOf(Msg("me", "原识别"), Msg("other", "待确认")))

    @Test fun reviewedSidesStayExactlyAsTheUserMarkedThem() {
        val locked = SpeakerReview.lock(
            snapshot,
            listOf(Msg("other", "我改成了对方"), Msg("me", "这条是我")),
            confirmedByUser = true
        )
        assertEquals(listOf("other", "me"), locked.messages.map { it.side })
        assertNotNull(locked.speakerMapping)
    }

    @Test fun missingExplicitConfirmationIsRejected() {
        assertThrows(IllegalArgumentException::class.java) {
            SpeakerReview.lock(snapshot, snapshot.messages, confirmedByUser = false)
        }
    }

    @Test fun unresolvedSpeakerCannotBeLocked() {
        assertThrows(IllegalArgumentException::class.java) {
            SpeakerReview.lock(snapshot, listOf(Msg("unknown", "待确认")), confirmedByUser = true)
        }
    }
}
