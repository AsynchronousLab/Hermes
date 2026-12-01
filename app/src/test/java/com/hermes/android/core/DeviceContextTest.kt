package com.hermes.android.core

import org.junit.Assert.assertEquals
import org.junit.Test

class DeviceContextTest {
    @Test fun stripsThePerTurnTag() {
        val text = "你好\n<<lanchat-ctx>>Android 14 · Pixel 8 · 400dp@2.75 · 富文本:md<</lanchat-ctx>>"
        assertEquals("你好", DeviceContext.strip(text))
    }

    @Test fun keepsTextAfterTheTag() {
        val text = "前\n<<lanchat-ctx>>tag<</lanchat-ctx>>\n后"
        assertEquals("前\n后", DeviceContext.strip(text))
    }

    @Test fun plainTextIsUntouched() {
        assertEquals("没有标记", DeviceContext.strip("没有标记"))
    }
}
