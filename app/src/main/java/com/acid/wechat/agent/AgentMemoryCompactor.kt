package com.acid.wechat.agent

import com.acid.wechat.agent.AgentSessionModels.TimelineItem
import com.acid.wechat.agent.AgentSessionModels.formatContextTime
import org.json.JSONArray
import org.json.JSONObject

/**
 * Compresses older per-chat turns into `[长期记忆与系统状态快照]` while keeping the newest
 * window verbatim, mirroring the Huawei Cloud memory-compaction design locally on-device.
 */
object AgentMemoryCompactor {
    data class CompactOutcome(
        val ok: Boolean,
        val summary: String = "",
        val error: String = "",
        val compactedCount: Int = 0,
    )

    fun compact(
        cfg: AgentConfigStore.ModelConfig,
        priorSummary: String,
        itemsToCompact: List<TimelineItem>,
        talker: String = "",
        title: String = "",
    ): CompactOutcome {
        if (!cfg.hasApiKey) {
            return CompactOutcome(false, error = "未配置 API Key，无法调用模型压缩会话")
        }
        if (itemsToCompact.isEmpty()) {
            return CompactOutcome(false, error = "暂无足够历史记录可压缩（保留最近 ${AgentSessionModels.KEEP_RECENT_ON_COMPACT} 条活跃消息）")
        }

        val isGlobal = talker == AgentSessionModels.GLOBAL_TALKER
        val isGroup = talker.endsWith("@chatroom")
        val chatHeader = if (talker.isNotBlank() && !isGlobal) {
            "当前会话：${AgentContextBuilder.formatChatLabel(talker, title)}\n"
        } else {
            ""
        }
        val transcript = buildTranscript(itemsToCompact, cfg, isGlobal, isGroup)
        val systemPrompt = "你是一个精准的会话记忆压缩引擎，请把聊天记录整理为高信息密度、客观完整的中文状态快照，严格区分每位说话人的归属，不丢失关键事实与承诺。"
        val userPrompt = buildString {
            append(chatHeader)
            append("请将以下历史消息整理为「长期记忆与系统状态快照」，重点提取并保留：\n")
            append("1. 【时间跨度】：概括涉及的日期与时间范围；\n")
            if (isGlobal) {
                append("2. 【关键背景与既定事实】：涉及的联系人/群、重要数字、日期、路径、配置项与已确认结论；\n")
                append("3. 【机主诉求与任务进度】：归纳机主下达的目标、偏好、已完成事项与未完待办；\n")
                append("4. 【AI 关键结论与动作】：客观列出 AI 的核心答复与关键执行结果。\n")
            } else {
                append("2. 【关键背景与既定事实】：重要人名、关系、数字/金额、时间点、地点、链接/文件路径与已确认结论；\n")
                append("3. 【双方观点、表态与承诺（严禁混淆主语）】：必须严格依据 `<msg side=\"self|other\" speaker=\"...\">` 归属，分别归纳「我(机主)」的表态/承诺/观点，以及「对方/具体群成员」的诉求/观点/问题；正文中的「我/你」是该条 `speaker` 自身视角，严禁错配主语；\n")
                append("4. 【共识、进度与未完待办】：明确当前讨论进展、已达成共识、未决问题与后续待办；\n")
                append("5. 【AI 重要回复与私密边界】：记录 AI 给出的关键结论或发往聊天框的重要回复；`<panel_instruction>` 或 `visibility=\"仅面板私聊·未发到聊天框\"` 的内容在摘要中必须保留（面板私密）标记。\n")
            }
            append("整理原则：\n")
            append("- 去除纯寒暄、语气词和重复废话，但**不要为了强行凑短而丢弃具体事实、数据、时间点或承诺**，篇幅随有效信息量自然展开；\n")
            append("- 合并「既有记忆快照」时，保留仍有效的长期事实、约定与未完待办，仅精简已被后续进展覆盖的过程细节，严禁把既有关键信息越压越丢；\n")
            append("- 禁止空泛套话或杜撰。\n\n")
            if (priorSummary.isNotBlank()) {
                append("--- 既有记忆快照（请合并保留关键信息）---\n")
                append(priorSummary.trim()).append("\n\n")
            }
            append("--- 新增待压缩历史记录（共 ${itemsToCompact.size} 条）---\n")
            append(transcript)
        }

        val msgs = JSONArray().apply {
            put(JSONObject().put("role", "system").put("content", systemPrompt))
            put(JSONObject().put("role", "user").put("content", userPrompt))
        }
        val compactCfg = cfg.copy(temperature = 0.2, maxSteps = 1)
        val reply = runCatching {
            AcidLlmClient.streamChatCompletion(
                cfg = compactCfg,
                messages = msgs,
                toolsSchema = JSONArray(),
                step = 1,
                cb = AcidLlmClient.StreamCallbacks(
                    isCancelled = { false },
                    onConnectionOpened = {},
                    onReasoningDelta = {},
                    onContentDelta = {},
                    onUsage = { _, _, _ -> },
                ),
            )
        }.getOrElse { err ->
            return CompactOutcome(false, error = "压缩请求失败: ${err.message}")
        }

        val content = reply?.optString("content", "")?.trim().orEmpty()
        if (content.isEmpty() || content == "null") {
            return CompactOutcome(false, error = "模型未返回有效压缩内容")
        }
        val formatted = if (content.startsWith("[长期记忆与系统状态快照")) {
            content
        } else {
            "[长期记忆与系统状态快照 (已压缩)]\n$content"
        }
        return CompactOutcome(ok = true, summary = formatted, compactedCount = itemsToCompact.size)
    }

    private fun buildTranscript(
        items: List<TimelineItem>,
        cfg: AgentConfigStore.ModelConfig,
        isGlobal: Boolean,
        isGroup: Boolean,
    ): String = buildString {
        for (it in items) {
            val t = formatContextTime(it.timestampMs)
            val cleanText = if (it.chatVisible) {
                AgentSessionModels.stripWakeWordForModel(it.text, cfg).ifEmpty { "(呼叫了 AI)" }
            } else {
                it.text.trim()
            }
            when (it.kind) {
                "master" -> {
                    val block = when {
                        isGlobal -> AgentContextBuilder.formatWeChatMsgBlock("self", "我(机主)", t, cleanText)
                        !it.chatVisible -> AgentContextBuilder.formatPanelInstructionBlock(t, cleanText)
                        AgentContextBuilder.isSystemBubble(it) ->
                            AgentContextBuilder.formatWeChatMsgBlock("system", "系统", t, it.text.trim())
                        else -> AgentContextBuilder.formatWeChatMsgBlock("self", "我(机主)", t, cleanText)
                    }
                    append(block).append('\n')
                }
                "peer" -> {
                    val block = if (AgentContextBuilder.isSystemBubble(it)) {
                        AgentContextBuilder.formatWeChatMsgBlock("system", "系统", t, it.text.trim())
                    } else {
                        val speaker = AgentContextBuilder.formatOtherSpeaker(it.senderName, isGroup)
                        AgentContextBuilder.formatWeChatMsgBlock("other", speaker, t, cleanText)
                    }
                    append(block).append('\n')
                }
                "agent" -> {
                    val visAttr = if (isGlobal) "" else {
                        val vis = if (it.chatVisible) "已发到聊天框" else "仅面板私聊·未发到聊天框"
                        " visibility=\"$vis\""
                    }
                    val body = AgentContextBuilder.sanitizeBlockBody(AgentContextBuilder.stripVisibilityTag(it.text))
                    append("<agent_reply").append(visAttr).append(" time=\"")
                        .append(AgentContextBuilder.escapeXmlAttr(t)).append("\">\n")
                        .append(body).append("\n</agent_reply>\n")
                }
            }
        }
    }
}
