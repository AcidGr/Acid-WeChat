package com.acid.wechat.agent

import com.acid.wechat.agent.AcidAgentLoop.PendingIncoming
import com.acid.wechat.agent.AcidAgentLoop.RunState
import com.acid.wechat.agent.AgentContextBuilder.InvocationMode
import com.acid.wechat.agent.AgentSessionModels.TimelineItem
import com.acid.wechat.agent.AgentSessionModels.formatBubbleTime
import com.acid.wechat.agent.AgentSessionModels.formatContextTime
import com.acid.wechat.agent.AgentSessionStore.ChatSessionState
import com.acid.wechat.core.AcidLogger
import com.acid.wechat.wechat.ChatImageRepository
import com.acid.wechat.wechat.WeChatSender
import org.json.JSONArray
import org.json.JSONObject
import java.util.Collections

/**
 * Executes a single ReAct turn chain for one `talker`, streaming reasoning/reply chunks
 * and invoking tools under the caller's [ToolPolicy].
 */
internal object AgentLoopRunner {
    private const val TAG = "AgentLoopRunner"
    private const val MAX_FOLLOWUP_ROUNDS = 3

    fun execute(
        talker: String,
        session: ChatSessionState,
        rs: RunState,
        cfg: AgentConfigStore.ModelConfig,
        mode: InvocationMode,
        sendReplyToWeChat: Boolean,
        gen: Int,
        notifyTimeline: (String) -> Unit,
        notifyState: (String) -> Unit,
    ) {
        val isAdmin = mode != InvocationMode.CHAT_TRIGGER_GUEST
        var snapshot = AgentSessionStore.snapshotForPrompt(talker)
        val allowedImagesSet = Collections.synchronizedSet(LinkedHashSet<String>())
        val allowedImageHashesSet = Collections.synchronizedSet(LinkedHashSet<String>())
        if (!isAdmin) collectTimelineImageScope(snapshot.third, allowedImagesSet, allowedImageHashesSet)
        val policy = ToolPolicy(
            isAdmin = isAdmin,
            currentTalker = talker,
            allowedImagePaths = allowedImagesSet,
            allowedImageHashes = allowedImageHashesSet,
            enabledTools = cfg.enabledTools,
            allowGuestDrawImage = cfg.allowGuestDrawImage,
        )
        val toolsSchema = AgentToolRegistry.buildToolsSchema(policy)
        val inFlightToolMsgs = mutableListOf<JSONObject>()
        var finalReplyText = ""
        var followUpRounds = 0

        try {
            for (step in 1..cfg.maxSteps) {
                if (isCancelled(rs, gen)) break
                rs.currentStep = step
                notifyState(talker)

                if (step > 1 && inFlightToolMsgs.isNotEmpty()) {
                    val drained = drainPendingIncoming(rs)
                    if (drained.isNotEmpty()) {
                        if (!isAdmin) {
                            collectTimelineImageScope(
                                AgentSessionStore.snapshotForPrompt(talker).third,
                                allowedImagesSet,
                                allowedImageHashesSet,
                            )
                        }
                        appendPendingIncomingToInFlight(
                            inFlightToolMsgs,
                            formatPendingIncomingForLoop(talker, snapshot.first, drained, cfg),
                        )
                    }
                }

                val reqMessages = AgentContextBuilder.buildMessages(
                    talker = talker,
                    title = snapshot.first,
                    mode = mode,
                    memorySummary = snapshot.second,
                    timeline = snapshot.third,
                    inFlightToolMessages = inFlightToolMsgs,
                    cfg = cfg,
                )

                var thinkItem: TimelineItem? = null
                var replyItem: TimelineItem? = null
                var lastPushMs = 0L

                val assistantMsg = AcidLlmClient.streamChatCompletion(
                    cfg = cfg,
                    messages = reqMessages,
                    toolsSchema = toolsSchema,
                    step = step,
                    cb = AcidLlmClient.StreamCallbacks(
                        isCancelled = { isCancelled(rs, gen) },
                        onConnectionOpened = { rs.activeConn = it },
                        onReasoningDelta = { full ->
                            val (item, pushedAt) = upsertStreamItem(
                                talker, session, thinkItem, "thinking", full, lastPushMs, notifyTimeline,
                            )
                            thinkItem = item
                            lastPushMs = pushedAt
                        },
                        onContentDelta = { full ->
                            thinkItem?.takeIf { it.running }?.let { it.running = false }
                            val displayFull = AgentContextBuilder.stripVisibilityTag(full)
                            finalReplyText = displayFull
                            val (item, pushedAt) = upsertStreamItem(
                                talker, session, replyItem, "agent", displayFull, lastPushMs, notifyTimeline,
                                chatVisible = sendReplyToWeChat,
                            )
                            replyItem = item
                            lastPushMs = pushedAt
                        },
                        onUsage = { pt, _, tt ->
                            synchronized(session) {
                                // Measure baseline conversation prompt tokens (excluding transient tool/image steps).
                                if (inFlightToolMsgs.isEmpty() && pt > 0) session.lastPromptTokens = pt
                                if (tt > 0) session.lastTotalTokens = tt
                            }
                            notifyState(talker)
                        },
                    ),
                ) ?: break

                thinkItem?.running = false
                replyItem?.running = false
                val msgText = AgentContextBuilder.stripVisibilityTag(
                    assistantMsg.optString("content", "").let { if (it == "null") "" else it },
                )
                if (msgText.isNotBlank()) {
                    finalReplyText = msgText
                    replyItem?.text = msgText
                }

                val toolCalls = assistantMsg.optJSONArray("tool_calls")
                if (toolCalls == null || toolCalls.length() == 0) {
                    if (sendReplyToWeChat && replyItem != null && !isCancelled(rs, gen)) {
                        val cleaned = AgentContextBuilder.cleanForWeChat(finalReplyText, cfg)
                        if (cleaned.isNotEmpty()) {
                            replyItem!!.text = cleaned
                            AgentSentTracker.markSent(talker, cleaned)
                            val sendRes = WeChatSender.sendText(talker, cleaned)
                            if (sendRes.ok) {
                                replyItem!!.chatVisible = true
                            } else {
                                replyItem!!.chatVisible = false
                                AgentSentTracker.consumeIfSentByAgent(talker, cleaned)
                                appendError(session, "发送微信回复失败: ${sendRes.detail}")
                            }
                        } else {
                            replyItem!!.chatVisible = false
                        }
                    } else if (sendReplyToWeChat) {
                        replyItem?.chatVisible = false
                    }
                    notifyTimeline(talker)
                    AgentSessionStore.persist(session)
                    val shouldFollowUp = synchronized(rs.stateLock) {
                        val canFollowUp = rs.pendingIncoming.isNotEmpty() &&
                            !isCancelled(rs, gen) &&
                            sendReplyToWeChat &&
                            followUpRounds < MAX_FOLLOWUP_ROUNDS &&
                            step < cfg.maxSteps
                        if (canFollowUp) {
                            rs.pendingIncoming.clear()
                            followUpRounds++
                            true
                        } else {
                            if (rs.runGen.get() == gen) rs.isRunning = false
                            false
                        }
                    }
                    if (shouldFollowUp) {
                        snapshot = AgentSessionStore.snapshotForPrompt(talker)
                        if (!isAdmin) collectTimelineImageScope(snapshot.third, allowedImagesSet, allowedImageHashesSet)
                        inFlightToolMsgs.clear()
                        finalReplyText = ""
                        AcidLogger.i(TAG, "continuing same loop with queued messages ($talker, followUp=$followUpRounds)")
                        continue
                    }
                    break
                }

                replyItem?.chatVisible = false
                notifyTimeline(talker)
                inFlightToolMsgs += assistantMsg
                executeToolBatch(talker, session, rs, policy, toolCalls, step, gen, inFlightToolMsgs, notifyTimeline)
            }
        } catch (t: Throwable) {
            if (!isCancelled(rs, gen)) {
                AcidLogger.w(TAG, "agent loop failed ($talker)", t)
                appendError(session, "请求异常: ${t.message}")
            }
        } finally {
            rs.activeConn = null
            val (finishThisRun, shouldTriggerDeferred) = synchronized(rs.stateLock) {
                if (rs.runGen.get() == gen) {
                    rs.isRunning = false
                    rs.pendingIncoming.clear()
                    true to (rs.deferredGuestTrigger && !rs.stopRequested)
                } else {
                    false to false
                }
            }
            if (finishThisRun) {
                synchronized(session) {
                    session.timeline.forEach { if (it.running) it.running = false }
                }
                AgentSessionStore.persist(session)
                notifyTimeline(talker)
                notifyState(talker)
                if (AgentSessionStore.shouldAutoCompact(talker, cfg)) {
                    runCatching {
                        val cRes = AgentSessionStore.compactSession(talker, cfg)
                        if (cRes.ok) {
                            notifyTimeline(talker)
                            notifyState(talker)
                        }
                    }
                }
                if (shouldTriggerDeferred) {
                    AcidAgentLoop.maybeTriggerDeferredGuest(talker)
                }
            }
        }
    }

    private fun executeToolBatch(
        talker: String,
        session: ChatSessionState,
        rs: RunState,
        policy: ToolPolicy,
        toolCalls: JSONArray,
        step: Int,
        gen: Int,
        inFlightToolMsgs: MutableList<JSONObject>,
        notifyTimeline: (String) -> Unit,
    ) {
        val pendingImages = mutableListOf<ImageAttachment>()
        for (i in 0 until toolCalls.length()) {
            if (isCancelled(rs, gen)) break
            val tc = toolCalls.optJSONObject(i) ?: continue
            val callId = tc.optString("id", "call_${step}_$i")
            val fn = tc.optJSONObject("function")
            val toolName = fn?.optString("name", "") ?: ""
            val rawArgs = fn?.optString("arguments", "{}") ?: "{}"

            val parsedArgs = runCatching { if (rawArgs.isBlank()) JSONObject() else JSONObject(rawArgs) }
            val summary = parsedArgs.getOrNull()?.let { summarizeTool(toolName, it) } ?: "$toolName · invalid JSON"
            val now = System.currentTimeMillis()
            val toolItem = TimelineItem(
                id = session.nextId(),
                kind = "tool",
                senderName = "AI",
                timestampMs = now,
                timeText = formatBubbleTime(now),
                toolName = toolName,
                toolSummary = summary,
                toolArgs = parsedArgs.getOrNull()?.toString(2) ?: rawArgs,
                toolResult = "执行中...",
                running = true,
            )
            synchronized(session) { session.timeline += toolItem }
            notifyTimeline(talker)

            val result = parsedArgs.getOrNull()?.let { AgentToolRegistry.execute(toolName, it, policy) }
                ?: ToolResult("Error: Malformed JSON arguments: ${parsedArgs.exceptionOrNull()?.message}", true)
            if (isCancelled(rs, gen)) break

            toolItem.running = false
            toolItem.toolResult = result.output
            toolItem.isError = result.isError
            notifyTimeline(talker)

            inFlightToolMsgs += JSONObject().apply {
                put("role", "tool")
                put("tool_call_id", callId)
                put("name", toolName)
                put("content", result.output)
            }
            result.imageAttachment?.let { pendingImages += it }
        }
        if (pendingImages.isNotEmpty() && !isCancelled(rs, gen)) {
            val parts = JSONArray().apply {
                val names = pendingImages.joinToString(", ") { it.displayPath.substringAfterLast('/') }
                put(JSONObject().put("type", "text").put("text", "[readimage 视觉输入: $names]"))
                for (img in pendingImages) {
                    put(JSONObject().apply {
                        put("type", "image_url")
                        put("image_url", JSONObject().put("url", img.dataUrl))
                    })
                }
            }
            inFlightToolMsgs += JSONObject().put("role", "user").put("content", parts)
        }
    }

    private fun collectTimelineImageScope(
        timeline: List<TimelineItem>,
        outPaths: MutableSet<String>,
        outHashes: MutableSet<String>,
    ) {
        val imgTagRegex = Regex("\\[图片:\\s*([^\\]\n]+)\\]")
        for (it in timeline) {
            for (m in imgTagRegex.findAll(it.text)) {
                val raw = m.groupValues.getOrNull(1)?.trim().orEmpty()
                if (raw.isEmpty()) continue
                runCatching { java.io.File(raw).canonicalPath }.getOrNull()?.let { outPaths += it }
                ChatImageRepository.extractImageHash(raw)?.let { outHashes += it }
            }
        }
    }

    fun appendError(session: ChatSessionState, msg: String) {
        val now = System.currentTimeMillis()
        synchronized(session) {
            session.timeline += TimelineItem(
                id = session.nextId(),
                kind = "error",
                senderName = "系统",
                timestampMs = now,
                timeText = formatBubbleTime(now),
                text = msg,
                isError = true,
            )
        }
    }

    private fun summarizeTool(name: String, args: JSONObject): String = when (name) {
        "wechat" -> {
            val act = args.optString("action", "?")
            val target = args.optString("talker", args.optString("query", ""))
            if (target.isNotEmpty()) "$act · $target" else act
        }
        "read", "write", "edit" -> args.optString("file_path", name)
        "sendfile" -> args.optString("path", "sendfile").substringAfterLast('/')
        "readimage" -> args.optString("file_path", "readimage").substringAfterLast('/')
        "websearch" -> args.optString("query", "").replace('\n', ' ').take(42)
        "drawimage" -> args.optString("prompt", "").replace('\n', ' ').take(42)
        "webfetch" -> args.optString("url", "").take(48)
        "bash" -> args.optString("command", "").replace('\n', ' ').take(48)
        else -> name
    }

    private fun upsertStreamItem(
        talker: String,
        session: ChatSessionState,
        existing: TimelineItem?,
        kind: String,
        fullText: String,
        lastPushMs: Long,
        notifyTimeline: (String) -> Unit,
        chatVisible: Boolean = false,
    ): Pair<TimelineItem, Long> {
        if (existing == null) {
            val now = System.currentTimeMillis()
            val item = TimelineItem(
                id = session.nextId(),
                kind = kind,
                senderName = "AI",
                timestampMs = now,
                timeText = formatBubbleTime(now),
                text = fullText,
                chatVisible = chatVisible,
                running = true,
            )
            synchronized(session) { session.timeline += item }
            notifyTimeline(talker)
            return item to now
        }
        existing.text = fullText
        val now = System.currentTimeMillis()
        if (now - lastPushMs >= 70L) {
            notifyTimeline(talker)
            return existing to now
        }
        return existing to lastPushMs
    }

    private fun drainPendingIncoming(rs: RunState): List<PendingIncoming> = synchronized(rs.stateLock) {
        if (rs.pendingIncoming.isEmpty()) return emptyList()
        val out = rs.pendingIncoming.toList()
        rs.pendingIncoming.clear()
        out
    }

    private fun formatPendingIncomingForLoop(
        talker: String,
        title: String,
        items: List<PendingIncoming>,
        cfg: AgentConfigStore.ModelConfig,
    ): String {
        val isGroup = talker.endsWith("@chatroom")
        val blocks = ArrayList<String>(items.size)
        for (it in items) {
            val speaker = AgentContextBuilder.formatOtherSpeaker(it.senderName, isGroup)
            val cleanText = AgentSessionModels.stripWakeWordForModel(it.text, cfg)
                .ifEmpty { "(在聊天中呼叫了你，请结合最近对话简短回应)" }
            blocks += AgentContextBuilder.formatWeChatMsgBlock("other", speaker, formatContextTime(it.timestampMs), cleanText)
        }
        if (blocks.isEmpty()) return ""
        val chatAttr = AgentContextBuilder.escapeXmlAttr(AgentContextBuilder.formatChatLabel(talker, title))
        return "对话进行中对方补充的新消息（请结合此最新消息调整后续决策或回复）：\n" +
            "<wechat_chat_history chat=\"$chatAttr\">\n" +
            blocks.joinToString("\n") +
            "\n</wechat_chat_history>"
    }

    private fun appendPendingIncomingToInFlight(inFlightToolMsgs: MutableList<JSONObject>, formatted: String) {
        if (formatted.isBlank()) return
        val last = inFlightToolMsgs.lastOrNull()
        if (last != null && last.optString("role") == "user") {
            when (val existingContent = last.opt("content")) {
                is JSONArray -> existingContent.put(JSONObject().put("type", "text").put("text", formatted))
                is String -> last.put("content", if (existingContent.isBlank()) formatted else "$existingContent\n$formatted")
                else -> inFlightToolMsgs += JSONObject().put("role", "user").put("content", formatted)
            }
        } else {
            inFlightToolMsgs += JSONObject().put("role", "user").put("content", formatted)
        }
    }

    private fun isCancelled(rs: RunState, gen: Int): Boolean = rs.stopRequested || rs.runGen.get() != gen
}
