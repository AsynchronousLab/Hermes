package com.hermes.android.ui.chat

/** One tool invocation inside a turn. */
data class ToolCall(
    val id: String?,
    val name: String,
    val context: String = "",
    val args: String? = null,
    val output: String? = null,
    val status: Status = Status.RUNNING,
    val startedAt: Long = System.currentTimeMillis(),
    val endedAt: Long? = null,
) {
    enum class Status { RUNNING, DONE, FAILED }

    val durationMs: Long? get() = endedAt?.let { it - startedAt }
}

/** One rendered row in the conversation. */
data class ChatMessage(
    val key: Long,
    val role: Role,
    val text: String,
    /**
     * 展开状态的稳定锚点。合并气泡的 `key` 会跟随最后一段变化，
     * 思考/工具折叠条若挂在 key 上，每多一段就会重置成折叠态；
     * 锚点取这一轮第一段的 key，整轮不变。
     */
    val anchor: Long = key,
    val reasoning: String = "",
    val tools: List<ToolCall> = emptyList(),
    val streaming: Boolean = false,
    val timestamp: Long = System.currentTimeMillis(),
    val usage: com.hermes.android.core.model.Usage? = null,
    val isSlashOutput: Boolean = false,
    /** The `/command` line itself, which is UI chrome rather than history. */
    val isSlashInput: Boolean = false,
    val attachments: List<AttachmentRef> = emptyList(),
    val failed: Boolean = false,
    /**
     * False while a user bubble's submission is still in flight, or when it
     * failed outright. The bubble is rendered before the upload/submit round
     * trip so the text is on screen immediately, which meant a failed send used
     * to look identical to a delivered one.
     */
    val delivered: Boolean = true,
    /** A local send attempt is in progress; an undelivered idle row can be retried. */
    val sending: Boolean = false,
    /** The socket died after submission, so the server may already have accepted it. */
    val deliveryUnknown: Boolean = false,
) {
    enum class Role { User, Assistant, System }

    /** One-line summary shown in the collapsed execution strip. */
    val toolSummary: String?
        get() = tools.takeIf { it.isNotEmpty() }?.let { list ->
            val failed = list.count { it.status == ToolCall.Status.FAILED }
            val totalMs = list.mapNotNull { it.durationMs }.sum()
            buildString {
                append("工具调用 ×${list.size}")
                if (failed > 0) append(" · $failed 失败")
                if (totalMs > 0) append(" · ${totalMs / 1000}s")
            }
        }

    val hasThinking: Boolean get() = reasoning.isNotBlank()
}

data class AttachmentRef(
    val name: String,
    val kind: Kind,
    val localUri: String? = null,
    val uploaded: Boolean = false,
    /** 原始字节数，用于文件卡片展示；0 = 未知。 */
    val sizeBytes: Long = 0,
    /**
     * 已读进内存的预览数据（图片用）。格式为 `data:<mime>;base64,<...>`
     * 或裸 base64；为空时回退到 [localUri]。历史消息拿不到字节就没有这一项。
     */
    val thumb: String? = null,
) {
    enum class Kind { IMAGE, PDF, FILE }
}

data class PendingAttachment(
    val id: Long,
    val name: String,
    val kind: AttachmentRef.Kind,
    val mime: String,
    val size: Long,
    val base64: String,
    val error: String? = null,
    /**
     * Bytes already accepted by the gateway in an earlier attempt of this same
     * send task. The staged task stays whole until the prompt itself is
     * submitted, so a partial-upload retry only re-sends what failed.
     */
    val uploaded: Boolean = false,
)

data class ChatUiState(
    /** Runtime id used by session-scoped RPCs; dies when the gateway reaps the session. */
    val sessionId: String? = null,
    /** Durable id `session.resume` needs to bring the conversation back. */
    val storedSessionId: String? = null,
    /** Set when this conversation is a branch: the session it was forked from. */
    val parentSessionId: String? = null,
    val title: String = "新会话",
    val messages: List<ChatMessage> = emptyList(),
    val streaming: Boolean = false,
    val connection: com.hermes.android.core.net.RpcConnectionState =
        com.hermes.android.core.net.RpcConnectionState.Disconnected,
    val model: String? = null,
    val provider: String? = null,
    val reasoning: com.hermes.android.core.model.ReasoningLevel =
        com.hermes.android.core.model.ReasoningLevel.MEDIUM,
    val usage: com.hermes.android.core.model.Usage? = null,
    val models: List<com.hermes.android.core.model.ModelProvider> = emptyList(),
    val modelsLoading: Boolean = false,
    val modelsError: String? = null,
    val commands: List<com.hermes.android.core.CommandEntry> = emptyList(),
    val notice: String? = null,
    val error: String? = null,
    val loading: Boolean = true,
    val historyLoading: Boolean = false,
    val pending: List<PendingAttachment> = emptyList(),
    val uploading: Boolean = false,
    val listening: Boolean = false,
    val speakReplies: Boolean = false,
    val pendingRequest: ServerRequest? = null,
    /**
     * 已展开的思考/工具折叠条，按 [ChatMessage.anchor] 记录。
     * 放在 state 里而不是 composable 的 remember：列表回收、流式更新、
     * 气泡合并都不会再把它折叠回去。
     */
    val expandedStrips: Set<Long> = emptySet(),
    /**
     * Text handed back to the composer after a failed send (upload or submit),
     * so a retry is one tap instead of a retype. Cleared once applied.
     */
    val restoreDraft: String? = null,
)

/** An interactive request the agent is blocked on (approval / clarify / value). */
data class ServerRequest(
    val id: String,
    val kind: Kind,
    val text: String,
    /** Approval choices offered by the server: once / session / always / deny. */
    val choices: List<String> = emptyList(),
    /** Clarify batch; a single-question request maps to one entry. */
    val questions: List<Question> = emptyList(),
    /**
     * True when the card came from a `srq-` server request and must be answered
     * with that SAME id (legacy `approval.received` RPC would not resolve it).
     */
    val overSocket: Boolean = false,
) {
    enum class Kind { APPROVAL, CLARIFY, VALUE, OTHER }

    data class Question(val qid: String, val question: String)
}
