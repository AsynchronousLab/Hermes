package com.hermes.android.ui.chat

import com.hermes.android.core.model.OpenRequest
import kotlinx.coroutines.delay
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/** Read again if live state changed during the read; never join overlapping snapshots by text. */
internal suspend fun <T> readStableSnapshot(
    isCurrent: () -> Boolean,
    revision: () -> Long,
    quietMillis: Long = 250,
    canRead: () -> Boolean = { true },
    read: suspend () -> T,
): T? {
    while (isCurrent()) {
        val before = revision()
        delay(quietMillis)
        if (!isCurrent()) return null
        if (revision() != before || !canRead()) continue
        val result = read()
        // RPC replies bypass the push queue. Let already queued events run
        // before accepting the snapshot as stable.
        delay(quietMillis)
        if (!isCurrent()) return null
        if (revision() == before && canRead()) return result
    }
    return null
}

/** History owns delivered rows. Keep local-only drafts and commands, even across reconnects. */
internal fun mergeHistorySnapshot(history: List<ChatMessage>, current: List<ChatMessage>): List<ChatMessage> =
    history + current.filter { !it.delivered || it.isSlashInput || it.isSlashOutput }

internal fun requestCard(method: String, id: String, payload: JsonObject): ServerRequest? {
    if (id.isBlank()) return null
    fun field(name: String) = (payload[name] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
    // srq- ids are server→client requests: answer THAT id, never approval.received.
    val overSocket = id.startsWith("srq-")
    val choices = (payload["choices"] as? JsonArray)
        ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.takeIf(String::isNotBlank) }
        ?: emptyList()
    val questions = (payload["questions"] as? JsonArray)
        ?.mapNotNull { row ->
            val obj = row as? JsonObject ?: return@mapNotNull null
            val text = (obj["question"] as? JsonPrimitive)?.contentOrNull ?: return@mapNotNull null
            ServerRequest.Question((obj["qid"] as? JsonPrimitive)?.contentOrNull.orEmpty(), text)
        }
        ?: emptyList()
    return when (method) {
        "approval.request", "approval" -> ServerRequest(
            id, ServerRequest.Kind.APPROVAL,
            field("command") ?: field("description") ?: field("reason") ?: "工具请求执行操作",
            choices = choices, overSocket = overSocket,
        )
        "clarify.request", "clarify" -> ServerRequest(
            id, ServerRequest.Kind.CLARIFY,
            field("question") ?: field("message") ?: "Hermes 想确认一下",
            questions = questions, overSocket = overSocket,
        )
        "sudo", "secret" -> ServerRequest(
            id, ServerRequest.Kind.VALUE,
            field("command") ?: field("prompt") ?: field("env_var") ?: "需要一个密码 / 密钥",
            overSocket = overSocket,
        )
        else -> null
    }
}

internal fun recoverRequest(requests: List<OpenRequest>, sessionId: String, currentId: String?): ServerRequest? {
    val cards = requests.filter { it.session_id == sessionId }.mapNotNull {
        requestCard(it.method, it.id, it.payload as? JsonObject ?: JsonObject(emptyMap()))
    }
    return cards.firstOrNull { it.id == currentId } ?: cards.firstOrNull()
}
