package com.hermes.android.ui.chat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 合并气泡与历史附件标记的行为契约：
 *  - 合并后的 key 必须跟着最后一段走（fork 要在这里切分）；
 *  - 但展开状态挂的锚点必须留在第一段（否则每多一段都折叠回去）；
 *  - 历史用户消息里的 @file 行要变成附件，代码块里的同形文本不能被误删。
 */
class ChatMergeAnchorTest {

    @Test fun mergedAssistantBubbleKeepsTheFirstSegmentAnchor() {
        val first = ChatMessage(key = 10, role = ChatMessage.Role.Assistant, text = "a")
        val second = ChatMessage(key = 11, role = ChatMessage.Role.Assistant, text = "b")
        val out = visibleTranscript(listOf(first, second))

        assertEquals(1, out.size)
        // fork 从可见气泡的最后一段切
        assertEquals(11, out[0].key)
        // 展开状态仍挂在整轮的第一段上
        assertEquals(10, out[0].anchor)
    }

    @Test fun userAndAssistantRowsAreNeverMerged() {
        val user = ChatMessage(key = 1, role = ChatMessage.Role.User, text = "q")
        val reply = ChatMessage(key = 2, role = ChatMessage.Role.Assistant, text = "a")
        val out = visibleTranscript(listOf(user, reply))

        assertEquals(2, out.size)
        assertEquals(listOf(1L, 2L), out.map { it.anchor })
    }

    @Test fun attachmentMarkersBecomeCardsAndFencedExamplesSurvive() {
        val text = """
            看这个图
            @file:cat.png
            @file:report.pdf
            ```
            @file:not-an-attachment.txt
            ```
        """.trimIndent()

        val (body, refs) = extractAttachmentMarkers(text)

        assertEquals(listOf("cat.png", "report.pdf"), refs.map { it.name })
        assertTrue(refs.first().kind == AttachmentRef.Kind.IMAGE)
        assertTrue(refs.last().kind == AttachmentRef.Kind.PDF)
        // 正文里不再保留裸标记，但代码块里的示例原样保留
        assertTrue("@file:cat.png" !in body)
        assertTrue("@file:not-an-attachment.txt" in body)
    }
}
