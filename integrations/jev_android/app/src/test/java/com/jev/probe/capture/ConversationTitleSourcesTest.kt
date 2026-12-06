package com.jev.probe.capture

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ConversationTitleSourcesTest {
    @Test fun oneReliableSourceIsEnough() {
        assertEquals("小林", ConversationTitleSources.resolve("小林", null))
        assertEquals("小林", ConversationTitleSources.resolve(null, "小林"))
    }

    @Test fun matchingTreeAndOcrTitlesResolve() {
        assertEquals("小林", ConversationTitleSources.resolve(" 小林 ", "小林"))
    }

    @Test fun conflictingTitlesRequireConfirmation() {
        assertNull(ConversationTitleSources.resolve("小林", "小周"))
    }

    @Test fun missingTitlesDoNotInventAnObject() {
        assertNull(ConversationTitleSources.resolve(null, null))
        assertNull(ConversationTitleSources.resolve("  ", " "))
    }

    @Test fun aRememberedNameCannotOverrideANewReadableTitle() {
        assertFalse(ConversationBindingKey.mayUseConfirmedFallback("小周", "小林"))
        assertTrue(ConversationBindingKey.mayUseConfirmedFallback(null, "小林"))
        assertTrue(ConversationBindingKey.mayUseConfirmedFallback(" ", "小林"))
        assertFalse(ConversationBindingKey.mayUseConfirmedFallback(null, null))
    }
}
