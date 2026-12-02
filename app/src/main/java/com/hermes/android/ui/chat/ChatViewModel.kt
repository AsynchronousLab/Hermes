package com.hermes.android.ui.chat

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.hermes.android.core.CommandEntry
import com.hermes.android.core.DeviceContext
import com.hermes.android.core.HermesRepository
import com.hermes.android.core.isStaleSession
import com.hermes.android.core.model.ModelProvider
import com.hermes.android.core.model.ReasoningLevel
import com.hermes.android.core.model.SessionCreated
import com.hermes.android.core.model.SessionInfoPayload
import com.hermes.android.core.model.SessionMessage
import com.hermes.android.core.model.Usage
import com.hermes.android.core.net.HermesHttp
import com.hermes.android.core.net.RpcConnectionState
import com.hermes.android.core.net.RpcEvent
import com.hermes.android.core.net.RpcFailure
import com.hermes.android.core.net.ServerRequestFrame
import com.hermes.android.core.store.SettingsStore
import kotlinx.coroutines.Job
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject

/** Drives one conversation.
 *
 * Stream contract (verified against the gateway and mirrored from the
 * `hermes-lan-chat` client):
 *
 * ```
 * message.start      → open a segment
 * reasoning.delta    → reasoning text for the current segment
 * tool.start         → seal the segment, open a tool row
 * tool.complete      → close the tool row (matched by tool_id)
 * message.interim    → tool boundary; later deltas open a NEW segment
 * message.delta      → append to the current segment
 * message.complete   → authoritative final text + usage
 * session.info       → live model / reasoning / tools
 * approval.request   → server is blocked on the user
 * ```
 */
/**
 * Marker the composer writes for a staged attachment.
 *
 * Matches what `send` appends. A forked history has no uploaded bytes behind
 * it, so the markers are stripped when seeding a branch.
 */
/**
 * Removes the `@file:` attachment markers `send` appends to user text.
 *
 * Markers live on their own lines, so only whole leading-marker lines go. Lines
 * inside a fenced code block are left alone — a message quoting one is
 * talking *about* the syntax, and rewriting it would be silent data loss.
 * Blank lines are preserved for the same reason.
 */
private fun stripAttachmentMarkers(text: String): String {
    val out = StringBuilder()
    var fence: String? = null
    for (line in text.lines()) {
        val tick = line.trimStart().takeWhile { it == '`' || it == '~' }
        if (fence == null && tick.length >= 3) {
            fence = tick
        } else if (fence != null && tick.length >= fence.length) {
            fence = null
        }
        val insideFence = fence != null && tick.length < 3
        if (insideFence || !line.trimStart().startsWith("@file:")) {
            out.append(line).append('\n')
        }
    }
    return out.toString().trimEnd('\n')
}

class ChatViewModel(
    private val repo: HermesRepository,
    private val settings: SettingsStore,
    private val sessionToOpen: String?,
    private val initialTitle: String? = null,
) : ViewModel() {

    private val _state = MutableStateFlow(ChatUiState(
        title = initialTitle?.takeIf { it.isNotBlank() }
            ?: if (sessionToOpen?.startsWith("resume:") == true) "未命名会话" else "新会话",
    ))
    val state: StateFlow<ChatUiState> = _state.asStateFlow()

    /**
     * Profile this conversation is bound to, when we opened it from a profile.
     *
     * `session.list` does not expose a profile field, so a resumed session's
     * profile cannot be recovered — forking one falls back to the gateway
     * default rather than guessing.
     */
    @Volatile private var boundProfile: String? = null

    private var nextKey = 1L
    private var nextAttachId = 1L
    private var eventJob: Job? = null
    private var serverRequestJob: Job? = null
    /** Initialize before init subscribes: Main.immediate can replay events inline. */
    private val preBindEvents = ArrayDeque<RpcEvent>()
    /** Shared by initial opening and connection recovery; never reset after subscriptions start. */
    private var openJob: Job? = null
    private var foregroundJob: Job? = null
    private val historyMutex = Mutex()
    private var transcriptRevision = 0L
    private var requestRevision = 0L
    private var requestRecoveryJob: Job? = null
    private var historyRecoveryJob: Job? = null
    private var refreshAfterTurn = false
    private val pendingSendKeys = mutableSetOf<Long>()
    private data class BufferedSend(
        val sessionId: String,
        val composed: String,
        val attachments: List<PendingAttachment>,
    )
    private val sendBuffer = mutableMapOf<Long, BufferedSend>()
    private val sendJobs = mutableMapOf<Long, Job>()

    /** True while a tool call means no text segment is open. */
    private var segmentOpen = false

    /**
     * 流式文本在 ViewModel 侧先攒后写：网关按 ~30fps 推 delta，逐条写进
     * state 会让整屏每秒重组 30 次（Markdown 全量重解析、长文本重排、滚动
     * 动画反复取消重启）。攒 100ms 落一次，肉眼仍是打字机，UI 压力降到 1/3。
     */
    private val pendingText = StringBuilder()
    private val pendingReasoning = StringBuilder()
    private var flushJob: Job? = null

    /**
     * Incremented on every session switch. Async results captured for an older
     * generation are discarded instead of being written into the new session.
     */
    @Volatile private var sessionGeneration = 0L

    /**
     * `profile:<name>` opens a chat bound to that Hermes profile — each profile
     * is a separate persona with its own model and skills.
     */
    private enum class Target { NEW, PROFILE, STORED, RUNTIME }

/**
 * Decides how to open the requested session.
 *
 * The three explicit prefixes are unambiguous. A bare value is a *runtime*
 * session id from a freshly created session — treating it as a profile name
 * made "new session" immediately create a second session instead of opening
 * the one that was just made.
 */
private fun parseTarget(raw: String?): Triple<Target, String?, String?> {
    if (raw.isNullOrBlank()) return Triple(Target.NEW, null, null)
    return when {
        raw.startsWith("resume:") -> Triple(Target.STORED, null, raw.removePrefix("resume:"))
        raw.startsWith("profile:") -> Triple(Target.PROFILE, raw.removePrefix("profile:"), null)
        else -> Triple(Target.RUNTIME, null, raw)
    }
}

    init {
        observeConnection()
        // Posted rather than called: `repo.events` replays buffered frames
        // synchronously inside `collect` on Main.immediate, so collecting from
        // the constructor ran `handleEvent` before every field declared below
        // this block was initialised — that is a NullPointerException on
        // `preBindEvents`, and it looked like "tapping any session crashes".
        // Dispatching without `immediate` guarantees the object is constructed.
        viewModelScope.launch(Dispatchers.Main) { observeEvents() }
        viewModelScope.launch(Dispatchers.Main) { observeServerRequests() }
        viewModelScope.launch {
            var seen = repo.rpc.eventLossVersion.value
            repo.rpc.eventLossVersion.collect { version ->
                if (version != seen) {
                    seen = version
                    onReconnected()
                }
            }
        }
        viewModelScope.launch {
            val reasoningWire = runCatching { settings.reasoningLevel.first() }.getOrNull()
            _state.update { it.copy(reasoning = ReasoningLevel.from(reasoningWire)) }
            openSessionWhenConnected()
        }
    }

    /**
     * Opens the session once a connection exists.
     *
     * A process-death restore lands here before anything has connected:
     * creating a session over a dead socket failed once and left the screen
     * dead for good, because the recovery path saw `sessionId == null` and
     * returned instead of retrying. Waiting for the link (and retrying on
     * every later recovery) keeps the screen alive.
     */
    private fun openSessionWhenConnected() {
        if (openJob?.isActive == true) return
        openJob = viewModelScope.launch {
            repo.connection.first { it == RpcConnectionState.Connected }
            // Per-connection advert: without it the gateway fails every approval
            // fast instead of sending a card.
            runCatching { repo.capabilities() }
            openSession()
            // Model/command inventories need a live socket. Loading them in the
            // same coroutine that waited for the link is what fixes a chat that
            // opened showing "无模型" and a picker with nothing to tap.
            refreshModels()
            loadCommands()
        }
    }

    private fun loadCommands() = viewModelScope.launch {
        runCatching { repo.commands() }
            .onSuccess { list -> _state.update { s -> s.copy(commands = list) } }
    }

    /** Called on resume and periodically while this chat is visible. */
    fun onForeground(wake: Boolean = false) {
        if (foregroundJob?.isActive == true) return
        foregroundJob = viewModelScope.launch {
            try {
                val cfg = settings.config.first()
                if (!cfg.isComplete) return@launch
                if (!repo.config.isComplete) repo.updateConfig(cfg)
                if (repo.isConnected) {
                    // A stale socket can keep the Connected flag indefinitely.
                    // The probe invalidates only the socket it checked, so a
                    // late timeout cannot close a replacement connection.
                    repo.rpc.probeAndRecover(timeoutMs = 8_000)
                } else if (wake && repo.connection.value == RpcConnectionState.Reconnecting) {
                    // A backoff timer from the sleeping period may be at 30s.
                    // Resume starts one fresh attempt immediately.
                    repo.rpc.reconnectNow(repo.config)
                } else if (repo.connection.value == RpcConnectionState.Reconnecting ||
                    repo.connection.value == RpcConnectionState.Connecting) {
                    repo.rpc.ensureReconnect(repo.config)
                } else {
                    repo.connect().onFailure { repo.rpc.ensureReconnect(repo.config) }
                }
            } catch (t: CancellationException) {
                throw t
            } catch (_: Throwable) {
                // The visible-screen watchdog will try again on its next tick.
            }
        }
    }

    /**
     * Loads the model inventory.
     *
     * Safe to call repeatedly: the picker triggers it when it opens, so an
     * inventory that failed while the socket was down is recoverable without
     * leaving the screen.
     */
    fun refreshModels() = viewModelScope.launch {
        if (_state.value.modelsLoading) return@launch
        _state.update { it.copy(modelsLoading = true, modelsError = null) }
        val gen = sessionGeneration
        val result = runCatching { repo.modelOptions() }
        if (gen != sessionGeneration) return@launch
        result.fold(
            onSuccess = { snap ->
                _state.update { s ->
                    s.copy(
                        models = snap.providers.ifEmpty { s.models },
                        modelsLoading = false,
                        // A profile pick beats "nothing selected": the header used
                        // to say 未选择模型 until the first session.info arrived.
                        model = s.model ?: snap.model,
                        provider = s.provider ?: snap.provider,
                        modelsError = if (snap.providers.isEmpty()) "服务端未返回模型列表" else null,
                    )
                }
            },
            onFailure = { t ->
                _state.update { it.copy(modelsLoading = false, modelsError = t.friendly()) }
            },
        )
    }

    /**
     * Serialises every re-registration of this conversation.
     *
     * A socket drop, a stale-id retry and the user's own "new session" can all
     * land at once; without the lock they raced and the loser overwrote the
     * winner's runtime id with one the gateway had already reaped.
     */
    private val repairMutex = Mutex()

    /**
     * Brings the conversation back under a fresh runtime id.
     *
     * Called after a socket drop and whenever a session-scoped RPC answers
     * 4001/4007 — the runtime id is detached on disconnect and orphan-reaped
     * about 20 seconds later, so the id we hold is simply gone while the stored
     * transcript is not. Resuming the durable id is the documented recovery.
     */
    private suspend fun repairSession(failedSid: String? = null): String? = repairMutex.withLock {
        val st = _state.value
        val current = st.sessionId
        // Someone else already repaired it while we waited for the lock.
        if (failedSid != null && current != null && current != failedSid) return@withLock current

        val stored = st.storedSessionId
        if (stored.isNullOrBlank()) {
            // Never persisted: the gateway creates the DB row on the first
            // prompt, so a session that was never spoken to has nothing to
            // resume. Re-mint one and keep whatever is on screen.
            if (st.messages.any { it.role == ChatMessage.Role.User && it.delivered }) {
                // Something WAS sent, so this is not an empty draft. Silently
                // minting a new session would look like the context survived
                // when it did not — say so instead.
                _state.update {
                    it.copy(streaming = false, error = "会话已在服务端结束且没有可恢复的记录，请新建会话")
                }
                return@withLock null
            }
            val gen = sessionGeneration
            val fresh = runCatching { repo.createSession() }.getOrElse { t ->
                _state.update { it.copy(error = "会话已失效，且无法新建：${t.friendly()}") }
                return@withLock null
            }
            if (gen != sessionGeneration) return@withLock null
            bindIdentity(fresh)
            return@withLock fresh.sessionId
        }

        val gen = sessionGeneration
        val r = runCatching { repo.resumeSession(stored) }.getOrElse { t ->
            _state.update {
                it.copy(
                    streaming = false,
                    error = if (t.isStaleSession()) {
                        "会话已在服务端结束（$stored 不存在），请返回列表重新打开或新建会话"
                    } else {
                        "恢复会话失败：${t.friendly()}"
                    },
                )
            }
            return@withLock null
        }
        if (gen != sessionGeneration) return@withLock null
        bindIdentity(r)
        applyResume(r)
        r.sessionId
    }

    /** Re-attach after a reconnect, keeping the transcript already on screen. */
    private suspend fun reattach(): Boolean = repairSession(failedSid = null) != null

    /**
     * Runs [block] against a live runtime id, repairing once when the gateway
     * says the id is stale.
     *
     * This is what stops a message typed after a drop from being rejected with
     * "session not found" — the prompt used to be lost and only a red banner
     * remained.
     */
    private suspend fun <T> onLiveSession(block: suspend (String) -> T): T {
        val sid = _state.value.sessionId
            ?: throw RpcFailure.NotConnected("*")
        return try {
            block(sid)
        } catch (t: Throwable) {
            if (!t.isStaleSession()) throw t
            val fresh = repairSession(failedSid = sid)
            if (fresh == null || fresh == sid) throw t
            block(fresh)
        }
    }

    /**
     * Applies a resume/reattach reply: transcript plus the still-running flag.
     *
     * Runs entirely in memory on purpose — a repair already holds [repairMutex],
     * and `loadHistory` may ask for another repair, which would deadlock.
     */
    private fun applyResume(r: SessionCreated) {
        val inline = r.messages
        if (inline != null && (inline.isNotEmpty() || (r.messageCount ?: 0) == 0)) {
            applyHistory(inline)
        }
        r.info?.model?.takeIf { it.isNotBlank() }?.let { m -> _state.update { it.copy(model = m) } }
        r.info?.provider?.takeIf { it.isNotBlank() }?.let { p -> _state.update { it.copy(provider = p) } }
        if (r.running == true) {
            // A turn survived the gap: keep the typing affordance instead of
            // showing an idle chat that will suddenly grow text.
            segmentOpen = true
            _state.update { s ->
                s.copy(
                    streaming = true,
                    messages = if (s.messages.any { it.streaming }) s.messages
                    else s.messages + ChatMessage(
                        key = nextKey++,
                        role = ChatMessage.Role.Assistant,
                        text = "",
                        streaming = true,
                    ),
                )
            }
        }
    }

    /** Replaces delivered rows with server rows, keeping local-only ones. */
    private fun applyHistory(rows: List<com.hermes.android.core.model.SessionMessage>) {
        val mapped = rows.map { m ->
            // 历史里的用户消息只剩 `@file:名称` 文本行，没有附件对象。
            // 拆出来变成卡片，否则历史回放里是一排裸标记。
            val (body, refs) = if (m.isUser) extractAttachmentMarkers(DeviceContext.strip(m.body))
            else m.body to emptyList()
            ChatMessage(
                key = nextKey++,
                role = when {
                    m.isUser -> ChatMessage.Role.User
                    m.isSystem -> ChatMessage.Role.System
                    else -> ChatMessage.Role.Assistant
                },
                text = body,
                reasoning = m.reasoning.orEmpty(),
                timestamp = ((m.timestamp ?: 0.0) * 1000).toLong(),
                attachments = refs,
            )
        }
        transcriptRevision++
        _state.update { s -> s.copy(messages = mergeHistorySnapshot(mapped, s.messages)) }
    }

    /**
     * Rebinds the identity of the *same* conversation after a resume.
     *
     * Deliberately does not touch [sessionGeneration] or the transcript: this is
     * the same chat on a new transport, not a session switch.
     */
    private fun bindIdentity(created: SessionCreated) {
        val previous = _state.value.sessionId
        val stored = created.durableId
        _state.update {
            it.copy(
                sessionId = created.sessionId,
                storedSessionId = stored ?: it.storedSessionId,
            )
        }
        // A staged send captured the old runtime id; leaving it behind made the
        // "retry" button a no-op after a repair.
        if (previous != null && previous != created.sessionId) {
            sendBuffer.replaceAll { _, item ->
                if (item.sessionId == previous) item.copy(sessionId = created.sessionId) else item
            }
        }
        rememberDurable(created)
    }

    private fun rememberDurable(created: SessionCreated) {
        val stored = created.durableId ?: return
        viewModelScope.launch { settings.rememberSession(created.sessionId, stored) }
    }

    /** Records the branch parent so the header can offer a jump to it. */
    private fun loadParentLink(stored: String?) {
        if (stored.isNullOrBlank()) return
        viewModelScope.launch {
            val parent = runCatching { repo.sessionDetail(stored).parentSessionId }.getOrNull()
            if (!parent.isNullOrBlank()) {
                _state.update { if (it.storedSessionId == stored) it.copy(parentSessionId = parent) else it }
            }
        }
    }

    private fun observeConnection() = viewModelScope.launch {
        // Seeded from the live value so the *first* Connected we observe is not
        // mistaken for a recovery and does not trigger a redundant history load.
        var wasConnected = repo.connection.value == RpcConnectionState.Connected
        repo.connection.collect { c ->
            transcriptRevision++
            requestRevision++
            val connected = c == RpcConnectionState.Connected
            val recovered = connected && !wasConnected
            wasConnected = connected
            _state.update { it.copy(connection = c) }
            if (recovered) onReconnected()
        }
    }

    /**
     * Repairs the transcript after the socket comes back.
     *
     * Everything the server produced while the link was down never arrived as
     * events, so the UI silently lost it. A turn that was mid-stream when the
     * socket dropped is worse: its `message.complete` is never delivered, so the
     * bubble would sit on "正在输入" for the rest of the process lifetime.
     */
    private fun onReconnected() {
        val sid = _state.value.sessionId
        if (sid == null) {
            // The initial open never landed — it ran while disconnected, or
            // the connection died underneath it. Retry now that the link is
            // back instead of leaving the screen dead for the process lifetime.
            openSessionWhenConnected()
            return
        }
        segmentOpen = false
        clearPendingDeltas()
        refreshAfterTurn = refreshAfterTurn || _state.value.streaming
        _state.update { s ->
            s.copy(
                streaming = false,
                messages = s.messages.map { if (it.streaming) it.copy(streaming = false) else it },
            )
        }
        // A new socket is a NEW transport: the gateway still holds the session
        // on the dead one, so a turn's events would be published into the void —
        // and its runtime id is orphan-reaped about 20 seconds after the drop.
        // Re-attach first, then recover against whatever id the resume returned.
        viewModelScope.launch {
            reattach()
            runCatching { repo.capabilities() }
            val live = _state.value.sessionId ?: return@launch
            recoverOpenRequests(live)
            scheduleHistoryRecovery(live)
        }
    }

    private fun scheduleHistoryRecovery(sid: String) {
        historyRecoveryJob?.cancel()
        historyRecoveryJob = viewModelScope.launch { loadHistory(sid) }
    }

    private fun recoverOpenRequests(sid: String) {
        requestRecoveryJob?.cancel()
        val gen = sessionGeneration
        requestRecoveryJob = viewModelScope.launch {
            try {
                val result = readStableSnapshot(
                    isCurrent = { gen == sessionGeneration && _state.value.sessionId == sid && repo.isConnected },
                    revision = { requestRevision },
                    read = { repo.sessionEvents() },
                ) ?: return@launch
                _state.update { s ->
                    s.copy(pendingRequest = recoverRequest(result.openRequests, sid, s.pendingRequest?.id))
                }
            } catch (t: CancellationException) {
                throw t
            } catch (t: Throwable) {
                if (gen == sessionGeneration) _state.update {
                    it.copy(error = "恢复待确认请求失败：${t.friendly()}")
                }
            }
        }
    }

    private fun observeEvents() {
        eventJob?.cancel()
        eventJob = viewModelScope.launch { repo.events.collect { handleEvent(it) } }
    }

    /**
     * Live `srq-` server requests (approval / clarify / masked value).
     *
     * The gateway only sends these to a client that advertised
     * `server_requests: true`; before that each approval was failed fast and the
     * user saw nothing. Requests still unanswered across a reconnect arrive as
     * `open_requests` from `session.events.since` and are rebuilt by
     * [recoverOpenRequests].
     */
    private fun observeServerRequests() {
        serverRequestJob?.cancel()
        // Test doubles stub only `events`; an unstubbed repository returns null
        // here and the collector would crash the constructor.
        val requests = runCatching { repo.serverRequests }.getOrNull() ?: return
        serverRequestJob = viewModelScope.launch {
            requests.collect { frame -> handleServerRequest(frame) }
        }
    }

    private fun handleServerRequest(frame: ServerRequestFrame) {
        val card = requestCard(frame.method, frame.id, frame.params)
        if (card == null) {
            // Unrenderable kinds (tour / preview bridges): answer at once so the
            // agent is not parked for the full deadline.
            viewModelScope.launch {
                runCatching { repo.failServerRequest(frame.id, "Android 客户端不支持该交互：${frame.method}") }
            }
            return
        }
        requestRevision++
        _state.update { it.copy(pendingRequest = card) }
    }

    // ------------------------------------------------------------- session ---

    private suspend fun openSession() {
        val (kind, profileName, id) = parseTarget(sessionToOpen)
        try {
            when (kind) {
                Target.PROFILE -> {
                    // Contacts: bind the new session to the chosen profile.
                    val name = profileName.orEmpty()
                    val c = repo.createSession(name)
                    boundProfile = name.takeIf { it.isNotBlank() }
                    bindSession(c, title = name.ifBlank { "会话" })
                    settings.rememberSession(c.sessionId, c.durableId)
                }

                Target.STORED -> {
                    val r = repo.resumeSession(id.orEmpty())
                    val title = initialTitle?.takeIf { it.isNotBlank() }
                        ?: r.info?.profileName?.takeIf { it.isNotBlank() }
                        ?: "未命名会话"
                    bindSession(r, title)
                    settings.rememberSession(r.sessionId, r.durableId)
                    if (initialTitle.isNullOrBlank()) refreshStoredTitle(id.orEmpty(), r.sessionId)
                    // Resume already carries the transcript; only fall back to a
                    // history read when the gateway sent none.
                    if (r.messages.isNullOrEmpty()) loadHistory(r.sessionId) else applyResume(r)
                }

                Target.RUNTIME -> {
                    // A live session id from a session we just created: bind to
                    // it directly rather than creating another one. It has no
                    // known durable id, so a reconnect must re-create it.
                    boundProfile = null
                    val runtime = id.orEmpty()
                    bindSession(
                        SessionCreated(sessionId = runtime),
                        title = "新会话",
                    )
                    loadHistory(runtime)
                }

                Target.NEW -> {
                    boundProfile = null
                    val c = repo.createSession()
                    bindSession(c, title = "新会话")
                    settings.rememberSession(c.sessionId, c.durableId)
                }
            }
        } catch (t: Throwable) {
            val reason = if (t.isStaleSession()) {
                "该会话不存在或已被服务端清理，请返回列表刷新后重试"
            } else {
                t.friendly()
            }
            _state.update { it.copy(loading = false, error = reason) }
            return
        }
        _state.update { it.copy(loading = false) }
    }

    /** Resolve a stored deep link that did not carry the list row's title. */
    private fun refreshStoredTitle(storedId: String, runtimeId: String) {
        val gen = sessionGeneration
        viewModelScope.launch {
            try {
                val title = repo.listSessions().firstOrNull { it.id == storedId }?.displayTitle
                    ?: return@launch
                if (gen == sessionGeneration) _state.update { s ->
                    if (s.sessionId == runtimeId && s.title == "未命名会话") s.copy(title = title) else s
                }
            } catch (t: CancellationException) {
                throw t
            } catch (_: Throwable) {
                // The session remains usable even if its optional title lookup fails.
            }
        }
    }

    private suspend fun loadHistory(sessionId: String): Boolean {
        val gen = sessionGeneration
        return historyMutex.withLock {
            if (gen != sessionGeneration || _state.value.sessionId != sessionId) return@withLock false
            _state.update { it.copy(historyLoading = true) }
            try {
                val res = readStableSnapshot(
                    isCurrent = { gen == sessionGeneration && _state.value.sessionId == sessionId && repo.isConnected },
                    revision = { transcriptRevision },
                    canRead = { pendingSendKeys.isEmpty() },
                    read = { onLiveSession { repo.history(it) } },
                ) ?: return@withLock false
                val rows = res.messages.map { m ->
                    ChatMessage(
                        key = nextKey++,
                        role = when {
                            m.isUser -> ChatMessage.Role.User
                            m.isSystem -> ChatMessage.Role.System
                            else -> ChatMessage.Role.Assistant
                        },
                        text = if (m.isUser) DeviceContext.strip(m.body) else m.body,
                        reasoning = m.reasoning.orEmpty(),
                        timestamp = ((m.timestamp ?: 0.0) * 1000).toLong(),
                    )
                }
                // A quiet snapshot replaces delivered rows; never concatenate the
                // overlapping history and live streams or deduplicate by wording.
                refreshAfterTurn = refreshAfterTurn || _state.value.streaming
                segmentOpen = false
                _state.update { s ->
                    s.copy(messages = mergeHistorySnapshot(rows, s.messages), streaming = false)
                }
                true
            } catch (t: CancellationException) {
                throw t
            } catch (t: Throwable) {
                if (gen == sessionGeneration) {
                    _state.update { it.copy(error = "读取历史失败：${t.friendly()}") }
                }
                false
            } finally {
                if (gen == sessionGeneration) _state.update { it.copy(historyLoading = false) }
            }
        }
    }

    private fun bindSession(created: SessionCreated, title: String) {
        sessionGeneration++
        historyRecoveryJob?.cancel()
        requestRecoveryJob?.cancel()
        refreshAfterTurn = false
        pendingSendKeys.clear()
        sendJobs.values.forEach { it.cancel() }
        sendJobs.clear()
        sendBuffer.clear()
        segmentOpen = false
        clearPendingDeltas()
        _state.update {
            // Reset every session-scoped field: carrying messages or a pending
            // approval across a switch showed the previous chat's content.
            ChatUiState(
                sessionId = created.sessionId,
                storedSessionId = created.durableId,
                title = title,
                loading = false,
                models = it.models,
                modelsLoading = it.modelsLoading,
                modelsError = it.modelsError,
                commands = it.commands,
                connection = it.connection,
                reasoning = it.reasoning,
                speakReplies = it.speakReplies,
                model = it.model,
                provider = it.provider,
            )
        }
        created.info?.model?.takeIf { it.isNotBlank() }?.let { m ->
            _state.update { it.copy(model = m) }
        }
        created.info?.provider?.takeIf { it.isNotBlank() }?.let { p ->
            _state.update { it.copy(provider = p) }
        }
        rememberDurable(created)
        // The binding now exists, so the held events can finally be filtered
        // and applied. Re-entrant safe: handleEvent no longer buffers once
        // `sessionId` is set.
        while (preBindEvents.isNotEmpty()) handleEvent(preBindEvents.removeFirst())
        recoverOpenRequests(created.sessionId)
        loadParentLink(created.durableId)
    }

    // ------------------------------------------------------------- streaming ---

    private fun handleEvent(ev: RpcEvent) {
        val sid = _state.value.sessionId
        if (ev.type.endsWith(".changed")) return

        // The subscription starts before create/resume returns, so the first
        // `session.info`, approval or streaming frame can beat the binding.
        // Consuming it here meant it was gone for good — hold it (bounded) and
        // replay once a session is bound, where the id filter below applies.
        if (sid == null) {
            if (preBindEvents.size < PRE_BIND_EVENT_LIMIT) preBindEvents.addLast(ev)
            return
        }
        if (ev.sessionId.isNotEmpty() && ev.sessionId != sid) return
        transcriptRevision++

        // 结构性事件先落盘，保证顺序：message.complete 的权威文本要覆盖
        // 它之前的所有 delta，而不能被一个迟到的 flush 再拼到后面。
        if (ev.type != "message.delta" &&
            ev.type != "reasoning.delta" &&
            ev.type != "thinking.delta"
        ) {
            flushDeltas()
        }

        when (ev.type) {
            "message.start" -> {
                segmentOpen = true
                _state.update { s ->
                    s.copy(
                        streaming = true,
                        messages = s.messages + ChatMessage(
                            key = nextKey++,
                            role = ChatMessage.Role.Assistant,
                            text = "",
                            streaming = true,
                        ),
                    )
                }
            }

            "message.delta" -> {
                val chunk = ev.payload.string("text")
                if (chunk.isNotEmpty()) appendToSegment(chunk)
            }

            // The gateway names live reasoning `reasoning.delta`;
            // `thinking.delta` was observed on an older build.
            "reasoning.delta", "thinking.delta" -> {
                val chunk = ev.payload.string("text").ifEmpty { ev.payload.string("delta") }
                if (chunk.isNotEmpty()) {
                    ensureSegment()
                    appendReasoning(chunk)
                }
            }

            "reasoning.available" -> {
                val text = ev.payload.string("text")
                if (text.isNotBlank()) {
                    _state.update { s -> s.copy(messages = s.messages.mapLastStreaming { it.copy(reasoning = text) }) }
                }
            }

            "tool.start" -> onToolStart(ev.payload)

            "tool.complete" -> onToolComplete(ev.payload)

            // Seals the current segment so post-tool deltas open a fresh one,
            // keeping the transcript in true chronological order.
            "message.interim" -> {
                val text = ev.payload.string("text")
                val alreadyStreamed = ev.payload.bool("already_streamed")
                if (text.isNotBlank() && !alreadyStreamed) {
                    _state.update { s ->
                        s.copy(messages = s.messages.mapLastStreaming { it.copy(text = text, streaming = false) })
                    }
                }
                // Always close, even when the text already arrived via deltas,
                // so the next delta opens a new segment instead of appending to
                // the sealed one.
                closeSegment()
            }

            "message.complete" -> {
                val text = ev.payload.string("text")
                val usage = ev.payload["usage"]?.let {
                    runCatching { HermesHttp.json.decodeFromJsonElement(Usage.serializer(), it) }.getOrNull()
                }
                val failed = ev.payload.string("error").isNotEmpty() ||
                    ev.payload.string("status") == "error"

                // Land the authoritative text on the open segment. If none is
                // open (a turn that only called tools), append a fresh message
                // rather than overwriting an earlier, already-finished one.
                segmentOpen = false
                _state.update { s ->
                    val hasOpen = s.messages.any { it.streaming }
                    val updated = when {
                        hasOpen -> s.messages.mapLastStreaming {
                            it.copy(
                                text = text.ifEmpty { it.text },
                                streaming = false,
                                usage = usage ?: it.usage,
                                failed = failed,
                            )
                        }

                        text.isNotBlank() -> s.messages + ChatMessage(
                            key = nextKey++,
                            role = ChatMessage.Role.Assistant,
                            text = text,
                            usage = usage,
                            failed = failed,
                        )

                        else -> s.messages.mapLastAssistant {
                            it.copy(usage = usage ?: it.usage, failed = failed)
                        }
                    }
                    s.copy(
                        streaming = false,
                        usage = usage ?: s.usage,
                        // Deliberately does NOT clear `pendingRequest`.
                        //
                        // An approval blocks its turn, so the server cannot send
                        // this turn's `message.complete` while the card is still
                        // open — anything pending at this point belongs to a
                        // later turn, and clearing it would dismiss a request
                        // the user can no longer answer. `respondToRequest`
                        // already clears the card, and only when it is still the
                        // same request.
                        messages = updated,
                    )
                }
            }

            "session.info" -> {
                val info = runCatching {
                    HermesHttp.json.decodeFromJsonElement(SessionInfoPayload.serializer(), ev.payload)
                }.getOrNull()
                _state.update { s ->
                    s.copy(
                        model = info?.model ?: s.model,
                        provider = info?.provider ?: s.provider,
                        reasoning = info?.reasoningEffort?.let { ReasoningLevel.from(it) } ?: s.reasoning,
                    )
                }
                info?.reasoningEffort?.let { e ->
                    viewModelScope.launch { settings.setReasoning(e) }
                }
            }

            "session.title" -> ev.payload.stringOrNull("title")?.let { t ->
                _state.update { s -> s.copy(title = t) }
            }

            "request.cancel" -> {
                val id = ev.payload.stringOrNull("id").orEmpty()
                if (id.isNotBlank()) {
                    requestRevision++
                    _state.update { s ->
                        if (s.pendingRequest?.id == id) s.copy(pendingRequest = null) else s
                    }
                }
            }

            "approval.request", "clarify.request" -> {
                requestRevision++
                val card = requestCard(ev.type,
                    ev.payload.stringOrNull("request_id") ?: ev.payload.stringOrNull("id").orEmpty(), ev.payload)
                if (card != null) _state.update { it.copy(pendingRequest = card) }
            }

            "error", "turn.error" -> {
                val msg = ev.payload.stringOrNull("message") ?: ev.payload.stringOrNull("error")
                    ?: "Hermes 执行出错"
                _state.update { s ->
                    s.copy(
                        error = msg,
                        streaming = false,
                        // A dead turn must not leave bubbles stuck "typing" or
                        // tools spinning forever — the same repair the
                        // reconnect path applies. A streaming row can never be
                        // forked and later merges treat it as a live message.
                        messages = s.messages.map { m ->
                            val tools = m.tools.map { t ->
                                if (t.status == ToolCall.Status.RUNNING) {
                                    t.copy(
                                        status = ToolCall.Status.FAILED,
                                        endedAt = System.currentTimeMillis(),
                                    )
                                } else t
                            }
                            if (m.streaming || tools != m.tools) {
                                m.copy(streaming = false, tools = tools)
                            } else m
                        },
                    )
                }
                segmentOpen = false
            }
        }
        if (refreshAfterTurn && ev.type in setOf("message.complete", "turn.error", "error")) {
            refreshAfterTurn = false
            scheduleHistoryRecovery(sid)
        }
    }

    private fun onToolStart(p: JsonObject) {
        // Seal any open text segment so later deltas appear after the tool rows.
        closeSegment()
        val call = ToolCall(
            id = p.stringOrNull("tool_id"),
            name = p.stringOrNull("name") ?: p.stringOrNull("tool") ?: "工具",
            context = p.stringOrNull("context").orEmpty(),
            args = p["args"]?.let { it.compact() },
        )
        _state.update { s ->
            s.copy(
                messages = s.messages.mapLastAssistant { it.copy(tools = it.tools + call) }
            )
        }
    }

    private fun onToolComplete(p: JsonObject) {
        val id = p.stringOrNull("tool_id")
        val err = p.stringOrNull("error")
        val output = p["result"]?.let { it.compact() }
            ?: p["output"]?.let { it.compact() }
            ?: p["text"]?.let { it.compact() }
            ?: p["preview"]?.let { it.compact() }

        _state.update { s ->
            // Search every assistant message of the current turn, not just the
            // last one: after a tool boundary a new segment exists, and the
            // matching row can live in the earlier message.
            val msgIdx = s.messages.indexOfLast { msg ->
                msg.role == ChatMessage.Role.Assistant && msg.tools.any { t ->
                    if (id != null) t.id == id
                    else t.id == null && t.status == ToolCall.Status.RUNNING
                }
            }
            if (msgIdx < 0) return@update s

            val msg = s.messages[msgIdx]
            // With an id, match exactly. Without one, settle the *oldest*
            // running tool — indexOfLast would have closed the newest instead.
            val toolIdx = if (id != null) msg.tools.indexOfLast { it.id == id }
            else msg.tools.indexOfFirst { it.id == null && it.status == ToolCall.Status.RUNNING }
            if (toolIdx < 0) return@update s

            val copy = msg.tools.toMutableList()
            copy[toolIdx] = copy[toolIdx].copy(
                status = if (!err.isNullOrBlank()) ToolCall.Status.FAILED else ToolCall.Status.DONE,
                endedAt = System.currentTimeMillis(),
                output = output,
            )
            val messages = s.messages.toMutableList()
            messages[msgIdx] = msg.copy(tools = copy)
            s.copy(messages = messages)
        }
    }

    /**
     * Ensures an open assistant segment exists.
     *
     * A tool boundary closes the current segment, so a later `message.delta`
     * must start a *new* message rather than hunting for the last streaming one
     * — otherwise post-tool text was silently dropped, and `message.complete`
     * had nowhere to write its authoritative final text.
     */
    private fun ensureSegment() {
        if (segmentOpen) return
        segmentOpen = true
        _state.update { s ->
            s.copy(
                streaming = true,
                messages = s.messages + ChatMessage(
                    key = nextKey++,
                    role = ChatMessage.Role.Assistant,
                    text = "",
                    streaming = true,
                ),
            )
        }
    }

    /** Closes the open segment so the next text event opens a new one. */
    private fun closeSegment() {
        if (!segmentOpen) return
        segmentOpen = false
        _state.update { s -> s.copy(messages = s.messages.mapLastStreaming { it.copy(streaming = false) }) }
    }

    private fun appendToSegment(chunk: String) {
        ensureSegment()
        queueText(chunk)
    }

    private fun appendReasoning(chunk: String) {
        ensureSegment()
        queueReasoning(chunk)
    }

    // ---- 流式 delta 聚合（100ms 落一次状态，见 pendingText 注释） ----

    private fun queueText(chunk: String) {
        pendingText.append(chunk)
        scheduleFlush()
    }

    private fun queueReasoning(chunk: String) {
        pendingReasoning.append(chunk)
        scheduleFlush()
    }

    private fun scheduleFlush() {
        if (flushJob?.isActive == true) return
        flushJob = viewModelScope.launch {
            delay(STREAM_FLUSH_MS)
            flushDeltas()
        }
    }

    /** 把攒下的文本一次性写进最后一条流式消息。 */
    private fun flushDeltas() {
        if (pendingText.isEmpty() && pendingReasoning.isEmpty()) return
        val text = pendingText.toString()
        val reasoning = pendingReasoning.toString()
        pendingText.setLength(0)
        pendingReasoning.setLength(0)
        _state.update { s ->
            s.copy(
                messages = s.messages.mapLastStreaming {
                    it.copy(
                        text = if (text.isEmpty()) it.text else it.text + text,
                        reasoning = if (reasoning.isEmpty()) it.reasoning else it.reasoning + reasoning,
                    )
                },
            )
        }
    }

    private fun clearPendingDeltas() {
        pendingText.setLength(0)
        pendingReasoning.setLength(0)
    }

    // ------------------------------------------------------------------ input ---

    /**
     * Accepts the draft, or reports false so the composer can keep it.
     *
     * Returning false matters when the session is not ready yet: the composer
     * used to clear the text unconditionally and the message was silently
     * dropped because there was no session id to submit against.
     */
    fun send(text: String): Boolean {
        if (pendingSendKeys.isNotEmpty()) return false
        val sid = _state.value.sessionId
        if (sid == null) {
            _state.update { it.copy(error = "会话尚未就绪，请稍候再发送") }
            return false
        }
        val trimmed = text.trim()
        val pending = _state.value.pending
        if (trimmed.startsWith("/")) {
            runSlash(trimmed)
            return true
        }
        if (trimmed.isEmpty() && pending.isEmpty()) return false

        val refs = pending.map { AttachmentRef(
            name = it.name,
            kind = it.kind,
            uploaded = true,
            sizeBytes = it.size,
            // 图片的预览字节已经在内存里（就是上传用的 base64），
            // 直接交给气泡渲染，省掉一次从 content:// 重新读盘。
            thumb = if (it.kind == AttachmentRef.Kind.IMAGE) {
                "data:${it.mime};base64,${it.base64}"
            } else null,
        ) }
        val composed = buildString {
            if (trimmed.isNotEmpty()) append(trimmed)
            if (pending.isNotEmpty()) {
                if (isNotEmpty()) append('\n')
                append(pending.joinToString("\n") { "@file:${it.name}" })
            }
        }

        // Rendered before the upload/submit round trip so the text appears
        // immediately. `delivered = false` until the gateway has it, so a failed
        // send reads as "未发送" instead of looking like a delivered message.
        val bubbleKey = nextKey++
        sendBuffer[bubbleKey] = BufferedSend(sid, composed, pending)
        pendingSendKeys.add(bubbleKey)
        transcriptRevision++
        _state.update {
            it.copy(
                messages = it.messages + ChatMessage(
                    key = bubbleKey,
                    role = ChatMessage.Role.User,
                    text = composed,
                    attachments = refs,
                    delivered = false,
                    sending = true,
                ),
                pending = it.pending.filterNot { item -> pending.any { it.id == item.id } },
                error = null,
            )
        }
        dispatchBufferedSend(bubbleKey)
        return true
    }

    /** Retry the same bubble with the bytes and words captured on first send. */
    fun retrySend(key: Long) {
        val item = sendBuffer[key] ?: return
        if (item.sessionId != _state.value.sessionId || pendingSendKeys.isNotEmpty()) return
        pendingSendKeys.add(key)
        _state.update { s -> s.copy(error = null, messages = s.messages.map { m ->
            if (m.key == key) m.copy(sending = true, deliveryUnknown = false) else m
        }) }
        dispatchBufferedSend(key)
    }

    private fun dispatchBufferedSend(key: Long) {
        val job = viewModelScope.launch(start = CoroutineStart.LAZY) {
            val gen = sessionGeneration
            try {
                val item = sendBuffer[key] ?: return@launch
                // Both calls are session-scoped. A runtime id that was reaped
                // while the message sat buffered failed here and the prompt was
                // lost, so repair first and then work against the fresh id.
                val failures = runCatching {
                    onLiveSession { sid -> uploadBuffered(key, item, sid) }
                }.getOrElse { t ->
                    if (t is CancellationException) throw t
                    _state.update { s -> s.copy(
                        error = t.friendly(),
                        streaming = false,
                        messages = s.messages.map { m ->
                            if (m.key == key) m.copy(sending = false) else m
                        },
                    ) }
                    return@launch
                }
                if (gen != sessionGeneration) return@launch
                if (failures.isNotEmpty()) {
                    _state.update { s -> s.copy(
                        error = "附件上传失败，可点消息重试：\n" + failures.joinToString("\n"),
                        messages = s.messages.map { m -> if (m.key == key) m.copy(sending = false) else m },
                    ) }
                    return@launch
                }
                runCatching { onLiveSession { sid -> repo.submitPrompt(sid, DeviceContext.withTag(item.composed)) } }.fold(
                    onSuccess = {
                        if (gen != sessionGeneration) return@fold
                        sendBuffer.remove(key)
                        markDelivered(key)
                    },
                    onFailure = { t ->
                        if (gen != sessionGeneration) return@fold
                        _state.update { s -> s.copy(
                            error = t.friendly(),
                            streaming = false,
                            messages = s.messages.map { m ->
                                if (m.key == key) m.copy(
                                    sending = false,
                                    deliveryUnknown = t is RpcFailure.Timeout ||
                                        t is RpcFailure.ConnectionClosed,
                                ) else m
                            },
                        ) }
                    },
                )
            } finally {
                pendingSendKeys.remove(key)
                sendJobs.remove(key)
                transcriptRevision++
            }
        }
        sendJobs[key] = job
        job.start()
    }

    /** Flips a user bubble to its delivered state once the gateway accepted it. */
    private fun markDelivered(key: Long) {
        transcriptRevision++
        _state.update { s ->
            s.copy(messages = s.messages.map { if (it.key == key) it.copy(delivered = true, sending = false) else it })
        }
    }

    private suspend fun uploadBuffered(
        key: Long,
        item: BufferedSend,
        sessionId: String = item.sessionId,
    ): List<String> {
        val pending = item.attachments
        if (pending.isEmpty()) return emptyList()
        _state.update { it.copy(uploading = true) }
        val errors = mutableListOf<String>()
        val uploadedIds = mutableSetOf<Long>()
        for (a in pending) {
            // Already landed in an earlier attempt of this same task: sending
            // the bytes again would duplicate the file server-side.
            if (a.uploaded) continue
            val kind = when (a.kind) {
                AttachmentRef.Kind.IMAGE -> com.hermes.android.core.AttachmentKind.IMAGE
                AttachmentRef.Kind.PDF -> com.hermes.android.core.AttachmentKind.PDF
                AttachmentRef.Kind.FILE -> com.hermes.android.core.AttachmentKind.FILE
            }
            val result = runCatching {
                repo.attach(sessionId, a.name, kind, a.mime, a.base64)
            }
            result.onSuccess { uploadedIds.add(a.id) }
                .onFailure { e ->
                    if (e is CancellationException) throw e
                    errors.add("${a.name}: ${e.friendly()}")
                }
        }
        // Keep the whole captured batch until the prompt is accepted. A retry
        // uploads only the files that did not land in earlier attempts.
        // Update by key, not by identity: a repair may have retargeted this
        // entry to a fresh runtime id while the bytes were uploading.
        sendBuffer[key]?.let { current ->
            sendBuffer[key] = current.copy(attachments = current.attachments.map { att ->
                if (att.id in uploadedIds) att.copy(uploaded = true) else att
            })
            _state.update { it.copy(uploading = false) }
        }
        return errors
    }

    /**
     * Stages attachments, enforcing the per-message count and total-size caps.
 *
     * The individual file limit is applied during the read; this guards the
     * aggregate, which previously had no limit at all.
 */
fun addAttachments(items: List<PendingAttachment>) {
        val current = _state.value.pending
        val errors = mutableListOf<String>()

        val room = MAX_ATTACHMENT_COUNT - current.size
        if (room <= 0) {
            errors.add("每条消息最多 $MAX_ATTACHMENT_COUNT 个附件")
        }
        val accepted = items.take(room.coerceAtLeast(0))
        if (accepted.size < items.size) {
            errors.add("超出数量上限，仅保留前 $room 个")
        }

        // Start from what is already staged and only add a file's size once it is
        // accepted. Seeding this with `accepted.sumOf { it.size }` made the
        // first attachment count twice, so a single 9 MiB file was rejected
        // against the 16 MiB total.
        var total = current.sumOf { it.size }
        val fitting = mutableListOf<PendingAttachment>()
        for (a in accepted) {
            if (total + a.size > MAX_TOTAL_ATTACHMENT_BYTES) {
                errors.add("${a.name}：附件总大小超过 ${MAX_TOTAL_ATTACHMENT_BYTES / 1024 / 1024} MB")
            } else {
                total += a.size
                fitting.add(a)
            }
        }

        _state.update { s ->
            s.copy(
                pending = s.pending + fitting,
                error = if (errors.isEmpty()) s.error else errors.joinToString("\n"),
            )
        }
    }

    fun showError(message: String) = _state.update { it.copy(error = message) }

    fun removeAttachment(id: Long) = _state.update { s ->
        s.copy(pending = s.pending.filterNot { it.id == id })
    }

    fun nextAttachmentId(): Long = nextAttachId++

    private fun runSlash(command: String) {
        _state.update {
            it.copy(
                messages = it.messages + ChatMessage(
                    key = nextKey++,
                    role = ChatMessage.Role.System,
                    text = command,
                    // The command line is UI chrome, not something the agent
                    // said. Only the output was marked before, so `/model` and
                    // friends were being seeded into a fork as real history.
                    isSlashInput = true,
                ),
                error = null,
            )
        }
        viewModelScope.launch {
            // Capture the generation: a slash command can still be in flight when
            // the user switches session, and its output must not land in the new one.
            val gen = sessionGeneration
            runCatching { onLiveSession { sid -> repo.slash(sid, command) } }.fold(
                onSuccess = { res ->
                    if (gen != sessionGeneration) return@fold
                    _state.update {
                        it.copy(
                            messages = it.messages + ChatMessage(
                                key = nextKey++,
                                role = ChatMessage.Role.Assistant,
                                text = res.output.ifBlank { "(无输出)" },
                                isSlashOutput = true,
                            )
                        )
                    }
                },
                onFailure = { t ->
                    if (gen == sessionGeneration) _state.update { it.copy(error = t.friendly()) }
                },
            )
        }
    }

    fun insertCommand(name: String) {
        if (_state.value.sessionId == null) return
        runSlash(name)
    }

    // ------------------------------------------------------------- controls ---

    fun selectModel(provider: ModelProvider, model: String) = viewModelScope.launch {
        val gen = sessionGeneration
        _state.update { it.copy(notice = "正在切换模型…") }
        runCatching { onLiveSession { sid -> repo.switchModel(sid, model, provider.slug) } }.fold(
            onSuccess = { res ->
                if (gen != sessionGeneration) return@fold
                _state.update {
                    it.copy(
                        model = model,
                        provider = provider.slug,
                        notice = res.output.ifBlank { "已切换到 $model" },
                    )
                }
            },
            onFailure = { t -> _state.update { it.copy(error = t.friendly()) } },
        )
    }

    fun selectReasoning(level: ReasoningLevel) = viewModelScope.launch {
        val gen = sessionGeneration
        settings.setReasoning(level.wire)
        _state.update { it.copy(reasoning = level) }
        runCatching { onLiveSession { sid -> repo.setReasoning(sid, level) } }.onFailure { t ->
            if (gen == sessionGeneration) _state.update { it.copy(error = t.friendly()) }
        }
    }

    /**
 * Answers an `approval.request` / `clarify.request`.
 *
 * Only clears the card on success, and only when it is still the same request —
 * a late reply for request A used to dismiss a newer request B, leaving the
 * user unable to retry.
 */
    fun respondToRequest(request: ServerRequest, choice: String) = viewModelScope.launch {
        val gen = sessionGeneration
        requestRevision++
        val answer = if (choice == "skip") "" else choice
        runCatching {
            if (request.overSocket) {
                val result = when (request.kind) {
                    ServerRequest.Kind.APPROVAL ->
                        buildJsonObject { put("choice", JsonPrimitive(answer)) }
                    ServerRequest.Kind.CLARIFY ->
                        if (request.questions.size > 1) {
                            // The card takes one input; answer the first question
                            // rather than inventing the rest.
                            buildJsonObject {
                                put("answers", buildJsonObject {
                                    put(request.questions.first().qid, JsonPrimitive(answer))
                                })
                            }
                        } else {
                            buildJsonObject { put("answer", JsonPrimitive(answer)) }
                        }
                    ServerRequest.Kind.VALUE ->
                        buildJsonObject { put("value", JsonPrimitive(answer)) }
                    else -> JsonObject(emptyMap())
                }
                repo.respondServerRequest(request.id, result)
            } else {
                repo.serverResponse(request.id, choice)
            }
        }.fold(
            onSuccess = {
                if (gen != sessionGeneration) return@fold
                requestRevision++
                _state.update { s ->
                    if (s.pendingRequest?.id == request.id) s.copy(pendingRequest = null)
                    else s
                }
                _state.value.sessionId?.let { recoverOpenRequests(it) }
            },
            onFailure = { t ->
                if (t is CancellationException) throw t
                if (gen != sessionGeneration) return@fold
                _state.update { it.copy(error = "回应失败：${t.friendly()}，请重试") }
            },
        )
    }


    /**
 * Forks the conversation from a single assistant reply.
 *
 * `session.branch` takes only `session_id` — the gateway has no message-level
 * fork (every candidate parameter is rejected as an extra input). The way to
 * branch at a point is to seed a *new* session with the history prefix, which
 * `session.create` supports via `messages` + `parent_session_id`.
 *
 * Two sharp edges, both verified live:
 *  - the text field is `content`; `body`/`text` are silently dropped
 *  - an unrecognised `role` is silently dropped too — no error, just fewer
 *    messages. Everything unrecognised is dropped before the call so the seed
 *    cannot silently come up short.
 */
    fun forkFrom(message: ChatMessage) = viewModelScope.launch {
        val sid = _state.value.sessionId ?: return@launch
        val cut = _state.value.messages.indexOfFirst { it.key == message.key }
        if (cut < 0) return@launch

        val prefix = _state.value.messages.take(cut + 1)
            .mapNotNull { m ->
                // Slash-command output, the command line itself, and streaming
                // placeholders are UI-only rows with no server-side counterpart;
                // seeding them would turn local chrome into fake history.
                if (m.isSlashOutput || m.isSlashInput || m.streaming) return@mapNotNull null
                val role = when (m.role) {
                    ChatMessage.Role.User -> "user"
                    ChatMessage.Role.Assistant -> "assistant"
                    ChatMessage.Role.System -> "system"
                }
                // A user bubble that never made it to the gateway must not
                // become real history in the branch.
                if (m.role == ChatMessage.Role.User && !m.delivered) return@mapNotNull null
                // Attachment markers are written by `send` into *user* text and
                // point at bytes uploaded to the original session, which the
                // branch has none of. Strip them from user bubbles only: an
                // assistant reply can legitimately contain a line starting with
                // `@file:` — inside a code block, for instance — and deleting
                // those would silently rewrite the model's own words. Fenced
                // blocks are skipped so even a user message quoting one keeps it.
                val text = if (m.role == ChatMessage.Role.User) {
                    stripAttachmentMarkers(m.text)
                } else {
                    m.text
                }.trim()
                if (text.isEmpty()) null else (role to text)
            }
        if (prefix.isEmpty()) {
            _state.update { it.copy(error = "这条消息之前没有可分叉的内容") }
            return@launch
        }

        _state.update { it.copy(notice = "正在创建分支…") }
        val gen = sessionGeneration
        // Link the branch to the DURABLE parent: a runtime id dies with the
        // socket, and the branch would then point at nothing.
        val parent = _state.value.storedSessionId ?: sid
        runCatching { repo.forkSessionFrom(parent, prefix, boundProfile) }.fold(
            onSuccess = { c ->
                if (gen != sessionGeneration) return@fold
                // Move to the branch rather than leaving the user in the old
                // one: the point of "继续从这里" is to work in the branch. It
                // also keeps `rememberSession` coherent — switching session and
                // pointing the resume pointer at it is self-consistent, whereas
                // not switching while rewriting the pointer made the next
                // launch resume a session the user had left.
                bindSession(c, title = "${_state.value.title} · 分支")
                // The branch exists either way, but claiming success over an
                // empty transcript hides a load failure behind a cheerful toast.
                val seeded = c.messages?.takeIf { it.isNotEmpty() }
                val loaded = if (seeded != null) {
                    applyHistory(seeded); true
                } else {
                    loadHistory(c.sessionId)
                }
                _state.update {
                    if (it.sessionId != c.sessionId) it
                    else if (loaded) it.copy(notice = "已从此处创建分支会话")
                    else it.copy(notice = "分支已创建，但历史加载失败")
                }
            },
            onFailure = { t ->
                if (gen == sessionGeneration) {
                    _state.update { it.copy(error = "创建分支失败：${t.friendly()}") }
                }
            },
        )
    }

    fun newSession() = viewModelScope.launch {
        val gen = sessionGeneration
        // A fresh session is unbound: leaving the previous chat's profile
        // attached meant a fork from here silently ran under that profile.
        boundProfile = null
        runCatching { repo.createSession() }.fold(
            onSuccess = { c ->
                // Same late-response race as fork(): a session switch that
                // started after this one must not be overwritten.
                if (gen != sessionGeneration) return@fold
                bindSession(c, title = "新会话")
            },
            onFailure = { t -> _state.update { it.copy(error = t.friendly()) } },
        )
    }

    fun clearNotice() = _state.update { it.copy(notice = null, error = null) }
    fun setSpeakReplies(v: Boolean) = _state.update { it.copy(speakReplies = v) }
    fun setListening(v: Boolean) = _state.update { it.copy(listening = v) }

    /** 展开/收起某一条思考+工具条；状态挂在整轮气泡的稳定锚点上。 */
    fun toggleStrip(anchor: Long) = _state.update { s ->
        s.copy(
            expandedStrips = if (anchor in s.expandedStrips) {
                s.expandedStrips - anchor
            } else {
                s.expandedStrips + anchor
            },
        )
    }

    /** The composer applied a restored draft; drop the hand-off copy. */
    fun consumeRestoreDraft() = _state.update { it.copy(restoreDraft = null) }

    override fun onCleared() {
        eventJob?.cancel()
        super.onCleared()
    }

    class Factory(
        private val repo: HermesRepository,
        private val settings: SettingsStore,
        private val sessionToOpen: String?,
        private val initialTitle: String? = null,
    ) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T =
            ChatViewModel(repo, settings, sessionToOpen, initialTitle) as T
    }
}

// ------------------------------------------------------------------ helpers ---

/** 流式文本落 state 的间隔：100ms ≈ 10fps，打字机观感不变，重组压力降到 1/3。 */
private const val STREAM_FLUSH_MS = 100L

/**
 * 把历史用户消息里的 `@file:名称` 行拆成附件卡片。
 *
 * 服务端的历史只保留文本，没有附件对象，所以图片历史拿不到字节 —— 但至少
 * 不再把标记原样画出来。代码块里的同形文本不动：那是在讨论语法，不是附件。
 */
internal fun extractAttachmentMarkers(text: String): Pair<String, List<AttachmentRef>> {
    val kept = StringBuilder()
    val refs = mutableListOf<AttachmentRef>()
    var fence: String? = null
    for (line in text.lines()) {
        val tick = line.trimStart().takeWhile { it == '`' || it == '~' }
        if (fence == null && tick.length >= 3) {
            fence = tick
        } else if (fence != null && tick.length >= fence.length) {
            fence = null
        }
        val insideFence = fence != null && tick.length < 3
        val trimmed = line.trim()
        if (!insideFence && trimmed.startsWith("@file:")) {
            val name = trimmed.removePrefix("@file:").trim()
            if (name.isNotEmpty()) {
                refs += AttachmentRef(name = name, kind = attachmentKind(name), uploaded = true)
            }
        } else {
            kept.append(line).append('\n')
        }
    }
    return kept.toString().trimEnd('\n') to refs
}

private fun attachmentKind(name: String): AttachmentRef.Kind = when (
    name.substringAfterLast('.', "").lowercase()
) {
    "png", "jpg", "jpeg", "gif", "webp", "bmp", "heic" -> AttachmentRef.Kind.IMAGE
    "pdf" -> AttachmentRef.Kind.PDF
    else -> AttachmentRef.Kind.FILE
}

/** Maps the currently streaming assistant message, if any. */
private fun List<ChatMessage>.mapLastStreaming(block: (ChatMessage) -> ChatMessage): List<ChatMessage> {
    val idx = indexOfLast { it.streaming }
    if (idx < 0) return this
    return toMutableList().also { it[idx] = block(it[idx]) }
}

/** Maps the most recent assistant message, whether or not it is streaming. */
private fun List<ChatMessage>.mapLastAssistant(block: (ChatMessage) -> ChatMessage): List<ChatMessage> {
    val idx = indexOfLast { it.role == ChatMessage.Role.Assistant }
    if (idx < 0) return this
    return toMutableList().also { it[idx] = block(it[idx]) }
}

private fun JsonObject.string(key: String): String = (this[key] as? JsonPrimitive)?.content.orEmpty()

private fun JsonObject.stringOrNull(key: String): String? =
    (this[key] as? JsonPrimitive)?.content?.takeIf { it.isNotEmpty() && it != "null" }

private fun JsonObject.bool(key: String): Boolean =
    (this[key] as? JsonPrimitive)?.content?.toBooleanStrictOrNull() ?: false

private fun kotlinx.serialization.json.JsonElement.compact(): String? = when (this) {
    is kotlinx.serialization.json.JsonPrimitive -> content
    else -> toString().takeIf { it != "{}" && it != "null" }
}

internal fun Throwable.friendly(): String = when (this) {
    is RpcFailure.Rpc -> message
    is RpcFailure.NotConnected -> "尚未连接到后端，请先在设置中测试连接"
    is RpcFailure.Timeout -> "请求超时：$message"
    else -> message?.takeIf { it.isNotBlank() } ?: "未知错误"
}
