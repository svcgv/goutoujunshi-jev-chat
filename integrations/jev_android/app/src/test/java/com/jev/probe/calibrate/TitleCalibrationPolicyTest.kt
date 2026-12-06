package com.jev.probe.calibrate

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TitleCalibrationPolicyTest {

    @Test fun onlyQQAndWeChatAreValidCalibrationTargets() {
        assertTrue(TitleCalibrationTarget.isSupported("com.tencent.mm"))
        assertTrue(TitleCalibrationTarget.isSupported("com.tencent.mobileqq"))
        assertTrue(TitleCalibrationTarget.isSupported("  com.tencent.mobileqq  "))
        assertFalse(TitleCalibrationTarget.isSupported("com.goutoujunshi.chat"))
        assertFalse(TitleCalibrationTarget.isSupported("com.android.settings"))
        assertFalse(TitleCalibrationTarget.isSupported(""))
    }

    @Test fun packageAndScreenshotAreConsumedAsOneGeneration() {
        val slot = OneShotValueHandoff<String>()
        slot.put("synthetic-wechat-shot", " com.tencent.mm ")

        assertEquals("com.tencent.mm", slot.peekKey())
        assertEquals(
            "com.tencent.mm" to "synthetic-wechat-shot",
            slot.take()
        )
        assertNull(slot.take())
        assertEquals("", slot.peekKey())
    }

    @Test fun replacingAnUnconsumedScreenshotDisposesTheOldValue() {
        val disposed = mutableListOf<String>()
        val slot = OneShotValueHandoff<String> { disposed += it }

        slot.put("first", "com.tencent.mm")
        slot.put("second", "com.tencent.mobileqq")

        assertEquals(listOf("first"), disposed)
        assertEquals("com.tencent.mobileqq", slot.peekKey())
    }

    @Test fun clearingAndTakingNeverDisposeTheSameValueTwice() {
        val disposed = mutableListOf<String>()
        val slot = OneShotValueHandoff<String> { disposed += it }

        slot.put("synthetic-shot", "com.tencent.mm")
        assertEquals("com.tencent.mm" to "synthetic-shot", slot.take())
        slot.clear()

        assertEquals(emptyList<String>(), disposed)

        slot.put("next-shot", "com.tencent.mobileqq")
        slot.clear()
        slot.clear()

        assertEquals(listOf("next-shot"), disposed)
    }
}
