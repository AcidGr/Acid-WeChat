package com.acid.wechat.features

import android.content.ContentValues
import com.acid.wechat.agent.AcidAgentLoop
import com.acid.wechat.agent.AgentConfigStore
import com.acid.wechat.agent.AgentSentTracker
import com.acid.wechat.agent.AgentSessionModels
import com.acid.wechat.agent.AgentSessionStore
import com.acid.wechat.core.AcidFeature
import com.acid.wechat.core.AcidLogger
import com.acid.wechat.core.ConfigSchema
import com.acid.wechat.core.ConfigStore
import com.acid.wechat.core.FeatureOption
import com.acid.wechat.core.FeatureRegistry
import com.acid.wechat.core.MsgNoticeHelper
import com.acid.wechat.core.WcdbBridge
import com.acid.wechat.ui.ChatHeaderAiHook
import com.acid.wechat.wechat.ChatImageRepository
import com.acid.wechat.wechat.ChatQueryRepository
import com.acid.wechat.wechat.ChatRepository
import com.acid.wechat.wechat.VoiceTransBridge
import com.acid.wechat.wechat.WeChatMessageFormatter
import org.json.JSONObject
import java.lang.reflect.Field
import java.util.Collections
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs

/**
 * Per-chat on-device Agent integration:
 * 1) Adds the top-right "AI" entry in ChattingUI via [ChatHeaderAiHook].
 * 2) Syncs live WeChat messages into active per-chat sessions.
 * 3) Auto-triggers on-device replies based on configurable group `@me` and wake-word settings.
 */
object ChatAgentFeature : AcidFeature {
    private const val TAG = "ChatAgent"
    private const val LIVE_MSG_WINDOW_MS = 90_000L
    private const val MAX_TRIGGER_IDS = 400

    override val id = "chat_agent"
    override val spec = ConfigSchema.CHAT_AGENT_ENABLED

    override fun extraOptions(): List<FeatureOption> = listOf(
        FeatureOption.from(ConfigSchema.CHAT_AGENT_PASSIVE_AT),
        FeatureOption.from(ConfigSchema.GLOBAL_AGENT_ENTRY),
    )

    private val atUserListRegex = Regex("<atuserlist>(?:<!\\[CDATA\\[)?(.*?)(?:\\]\\]>)?</atuserlist>", RegexOption.IGNORE_CASE)
    private val ignoredTalkers = setOf("notifymessage", "weixin", "fmessage", "medianote", "floatbottle")

    private val triggeredMsgIds = Collections.synchronizedSet(object : LinkedHashSet<Long>() {
        override fun add(element: Long): Boolean {
            if (size >= MAX_TRIGGER_IDS) iterator().let { if (it.hasNext()) { it.next(); it.remove() } }
            return super.add(element)
        }
    })
    private val triggerCount = AtomicInteger(0)
    @Volatile private var msgSourceFields: List<Field>? = null
    private val imgRowIdWhereRegex = Regex("\\bid\\s*=", RegexOption.IGNORE_CASE)
    private val imgSyncExecutor = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "AcidImgSync").apply { isDaemon = true }
    }

    override fun registerDexRules() {
        ChatHeaderAiHook.registerDexRules()
    }

    override fun onInit() {
        ChatHeaderAiHook.init { FeatureRegistry.isEnabled(this@ChatAgentFeature) }
        MsgNoticeHelper.addInsertObserver(::onMessageInserted)
        VoiceTransBridge.addTranscriptObserver { msgId, talker, text ->
            handleVoiceTranscribed(talker, msgId, text)
        }
        WcdbBridge.addInsertListener { table, values, _ ->
            when (table) {
                "VoiceTransText" -> handleVoiceTransInsert(values)
                "ImgInfo2" -> handleImgInfoInsert(values)
            }
        }
        WcdbBridge.addUpdateListener { table, values, whereClause, whereArgs, _ ->
            if (table == "ImgInfo2") {
                handleImgInfoUpdate(values, whereClause, whereArgs)
            }
        }
    }

    private fun handleVoiceTransInsert(values: ContentValues) {
        runCatching {
            val msgId = values.getAsLong("msgId")
                ?: values.getAsString("msgId")?.toLongOrNull()
                ?: return
            val text = values.getAsString("content")?.trim().orEmpty()
            if (msgId <= 0L || text.isEmpty()) return
            val row = ChatRepository.queryVoiceMessageByMsgId(msgId) ?: return
            handleVoiceTranscribed(row.talker, msgId, text)
        }
    }

    private fun handleVoiceTranscribed(talker: String, msgId: Long, rawText: String) {
        runCatching {
            val cleanText = rawText.trim()
            if (talker.isBlank() || msgId <= 0L || cleanText.isEmpty()) return
            val body = "[语音: $cleanText]"
            val alreadyUpdated = AgentSessionStore.updateVoiceTranscript(talker, msgId, cleanText)
            if (alreadyUpdated) {
                AcidAgentLoop.notifyExternalTimelineUpdate(talker)
            }

            if (!FeatureRegistry.isEnabled(this)) return
            if (!ConfigStore.isEffective(ConfigSchema.CHAT_AGENT_PASSIVE_AT)) return
            if (talker.startsWith("gh_") || talker in ignoredTalkers) return

            val msgRow = ChatRepository.queryMessageById(msgId) ?: return
            if ((msgRow.getAsInteger("isSend") ?: 0) != 0) return
            if ((msgRow.getAsInteger("type") ?: 0) != VoiceTransBridge.MSG_TYPE_VOICE) return
            val msgSvrId = msgRow.getAsLong("msgSvrId") ?: 0L
            val createTimeMs = msgRow.getAsLong("createTime")?.takeIf { it > 0L } ?: return
            if (abs(System.currentTimeMillis() - createTimeMs) > LIVE_MSG_WINDOW_MS) return

            val takeover = AgentConfigStore.isTakeoverEnabled(talker)
            val isGroup = talker.endsWith("@chatroom")
            val agentCfg = AgentConfigStore.getConfig()
            val wakeWordMatched = agentCfg.wakeWordEnabled &&
                AgentSessionModels.containsWakeWord(cleanText, agentCfg.wakeWord)
            if (!(takeover && !isGroup) && !wakeWordMatched) return

            synchronized(triggeredMsgIds) {
                if (!triggeredMsgIds.add(msgId)) return
            }

            val rawContent = msgRow.getAsString("content").orEmpty()
            val senderName = ChatRepository.resolveSenderDisplayName(talker, rawContent, null)
            AgentSessionStore.getOrLoad(talker)
            if (!alreadyUpdated && !AgentSessionStore.updateVoiceTranscript(talker, msgId, cleanText)) {
                AgentSessionStore.ingestLiveMessageIfSessionActive(
                    talker = talker,
                    msgId = msgId,
                    msgSvrId = msgSvrId,
                    isSend = false,
                    senderName = senderName,
                    body = body,
                    timestampMs = createTimeMs,
                )
            }
            AcidAgentLoop.notifyExternalTimelineUpdate(talker)

            triggerCount.incrementAndGet()
            FeatureRegistry.recordHit(id)
            AcidLogger.i(
                TAG,
                "triggered chat agent by voice in $talker (msgId=$msgId, takeover=$takeover, wakeWord=$wakeWordMatched)",
            )
            AcidAgentLoop.submitChatTrigger(
                talker = talker,
                isMaster = false,
                incomingSender = senderName,
                incomingText = body,
                incomingTimestampMs = createTimeMs,
            )
        }.onFailure {
            FeatureRegistry.recordError(id, it)
            AcidLogger.w(TAG, "handleVoiceTranscribed failed", it)
        }
    }

    private fun handleImgInfoInsert(values: ContentValues) {
        runCatching {
            val msgId = values.getAsLong("msglocalid") ?: 0L
            val msgSvrId = values.getAsLong("msgSvrId") ?: 0L
            refreshSessionImageFromIds(msgId, msgSvrId)
        }
    }

    private fun handleImgInfoUpdate(
        values: ContentValues,
        whereClause: String?,
        whereArgs: Array<String>?,
    ) {
        runCatching {
            val big = values.getAsString("bigImgPath").orEmpty()
            val mid = values.getAsString("midImgPath").orEmpty()
            val hevc = values.getAsString("hevcPath").orEmpty()
            val thumb = values.getAsString("thumbImgPath").orEmpty()
            if (big.isBlank() && mid.isBlank() && hevc.isBlank() && thumb.isBlank()) return
            val hash = listOf(big, mid, hevc, thumb).firstNotNullOfOrNull { ChatImageRepository.extractImageHash(it) }
            val msgId = values.getAsLong("msglocalid") ?: 0L
            val msgSvrId = values.getAsLong("msgSvrId") ?: 0L
            val whereId = if (whereArgs != null && whereArgs.isNotEmpty() && whereClause != null) {
                whereArgs[0].toLongOrNull() ?: 0L
            } else {
                0L
            }
            val effMsgId = if (msgId > 0L) msgId else if (whereClause?.contains("msglocalid", true) == true) whereId else 0L
            val effSvrId = if (msgSvrId > 0L) msgSvrId else if (whereClause?.contains("msgSvrId", true) == true) whereId else 0L
            val imgRowId = if (whereClause != null && imgRowIdWhereRegex.containsMatchIn(whereClause)) whereId else 0L
            if (effMsgId <= 0L && effSvrId <= 0L && imgRowId <= 0L && hash == null) return

            // Delay slightly because updateWithOnConflict fires before SQLite commits / file write flushes.
            imgSyncExecutor.schedule({
                runCatching { refreshSessionImageFromIds(effMsgId, effSvrId, imgRowId, hash) }
            }, 400L, TimeUnit.MILLISECONDS)
        }
    }

    private fun refreshSessionImageFromIds(msgId: Long, msgSvrId: Long, imgRowId: Long = 0L, hash: String? = null) {
        val record = when {
            msgId > 0L || msgSvrId > 0L -> null
            imgRowId > 0L -> ChatImageRepository.queryImageRecordById(imgRowId)
            hash != null -> ChatImageRepository.queryBaseImageRecordByHash(hash)
            else -> null
        }
        val qMsgId = if (msgId > 0L) msgId else (record?.msgLocalId ?: 0L)
        val qSvrId = if (msgSvrId > 0L) msgSvrId else (record?.msgSvrId ?: 0L)
        if (qMsgId <= 0L && qSvrId <= 0L) return

        val row = (if (qMsgId > 0L) ChatRepository.queryMessageById(qMsgId) else null)
            ?: (if (qSvrId > 0L) ChatRepository.queryMessageBySvrId(qSvrId) else null)
            ?: return
        val talker = row.getAsString("talker")?.trim().orEmpty()
        if (talker.isEmpty() || !AgentSessionStore.hasExistingSession(talker)) return
        val resolvedMsgId = row.getAsLong("msgId") ?: qMsgId
        val resolvedSvrId = row.getAsLong("msgSvrId") ?: qSvrId
        val imgPath = row.getAsString("imgPath").orEmpty()
        val path = ChatImageRepository.resolveMessageImagePath(resolvedMsgId, resolvedSvrId, imgPath) ?: return
        if (AgentSessionStore.updateImagePath(talker, resolvedMsgId, resolvedSvrId, path)) {
            AcidAgentLoop.notifyExternalTimelineUpdate(talker)
        }
    }

    private fun onMessageInserted(msgObj: Any, insertedMsgId: Long, values: ContentValues) {
        runCatching {
            val type = values.getAsInteger("type") ?: return
            if (type == MsgNoticeHelper.TYPE_SYSTEM) return

            val talker = values.getAsString("talker")?.trim().orEmpty()
            if (talker.isEmpty() || talker.startsWith("gh_") || talker in ignoredTalkers) return

            val isSystem = WeChatMessageFormatter.isSystemType(type)
            val isSend = !isSystem && (values.getAsInteger("isSend") ?: 0) == 1
            val msgSvrId = values.getAsLong("msgSvrId") ?: 0L
            val createTimeMs = values.getAsLong("createTime")?.takeIf { it > 0L } ?: System.currentTimeMillis()
            val rawContent = values.getAsString("content").orEmpty()
            val imgPath = values.getAsString("imgPath").orEmpty()
            val body = ChatQueryRepository.formatMessageBody(talker, isSend, type, rawContent, insertedMsgId, imgPath, msgSvrId)
            if (body.isBlank()) return

            if (isSend && AgentSentTracker.consumeIfSentByAgent(talker, body)) {
                return
            }
            val sentByAgentMedia = isSend && AgentSentTracker.consumeMediaSentByAgent(talker, type, body)
            val senderName = when {
                sentByAgentMedia -> "AI"
                isSystem -> "系统"
                isSend -> "master"
                else -> ChatRepository.resolveSenderDisplayName(talker, rawContent, null)
            }

            if (AgentSessionStore.hasExistingSession(talker)) {
                AgentSessionStore.ingestLiveMessageIfSessionActive(
                    talker = talker,
                    msgId = insertedMsgId,
                    msgSvrId = msgSvrId,
                    isSend = isSend,
                    senderName = senderName,
                    body = body,
                    timestampMs = createTimeMs,
                    sentByAgent = sentByAgentMedia,
                )
                AcidAgentLoop.notifyExternalTimelineUpdate(talker)
            }
            if (sentByAgentMedia) return

            if (!FeatureRegistry.isEnabled(this)) return
            if (!WeChatMessageFormatter.isTextOrAppMsgType(type)) return
            if (abs(System.currentTimeMillis() - createTimeMs) > LIVE_MSG_WINDOW_MS) return

            val triggerText = WeChatMessageFormatter.extractTriggerText(rawContent, body)
            val agentCfg = AgentConfigStore.getConfig()
            val takeover = AgentConfigStore.isTakeoverEnabled(talker)
            val isGroup = talker.endsWith("@chatroom")
            val wakeWordMatched = agentCfg.wakeWordEnabled &&
                AgentSessionModels.containsWakeWord(triggerText, agentCfg.wakeWord)
            val groupAtMatched = isGroup &&
                takeover &&
                agentCfg.wakeOnGroupAt &&
                isMentioningSelf(msgObj, values)
            val privateTakeoverMatched = !isGroup && takeover
            val shouldTrigger = if (isSend) {
                wakeWordMatched
            } else {
                ConfigStore.isEffective(ConfigSchema.CHAT_AGENT_PASSIVE_AT) &&
                    (wakeWordMatched || groupAtMatched || privateTakeoverMatched)
            }
            if (!shouldTrigger) return

            synchronized(triggeredMsgIds) {
                if (!triggeredMsgIds.add(insertedMsgId)) return
            }

            // Ensure session is bootstrapped (including latest 15 DB messages) before firing the loop.
            AgentSessionStore.getOrLoad(talker)
            AgentSessionStore.ingestLiveMessageIfSessionActive(
                talker = talker,
                msgId = insertedMsgId,
                msgSvrId = msgSvrId,
                isSend = isSend,
                senderName = senderName,
                body = body,
                timestampMs = createTimeMs,
            )

            triggerCount.incrementAndGet()
            FeatureRegistry.recordHit(id)
            AcidLogger.i(
                TAG,
                "triggered chat agent in $talker (isSend=$isSend, msgId=$insertedMsgId, takeover=$takeover, wakeWord=$wakeWordMatched, groupAt=$groupAtMatched)",
            )
            AcidAgentLoop.submitChatTrigger(
                talker = talker,
                isMaster = isSend,
                incomingSender = senderName,
                incomingText = body,
                incomingTimestampMs = createTimeMs,
            )
        }.onFailure {
            FeatureRegistry.recordError(id, it)
            AcidLogger.w(TAG, "onMessageInserted failed", it)
        }
    }

    private fun isMentioningSelf(msgObj: Any, values: ContentValues): Boolean {
        val selfWxid = ChatRepository.querySelfWxid() ?: return false
        val lvBytes = runCatching { values.getAsByteArray("lvbuffer") }.getOrNull()
        if (lvBytes != null && lvBytes.isNotEmpty()) {
            val lvStr = String(lvBytes, Charsets.UTF_8)
            if (matchesAtUserList(lvStr, selfWxid)) return true
        }
        val fields = resolveStringFields(msgObj.javaClass)
        for (f in fields) {
            val v = runCatching { f.get(msgObj) as? String }.getOrNull() ?: continue
            if (v.contains("<atuserlist", ignoreCase = true) && matchesAtUserList(v, selfWxid)) {
                return true
            }
        }
        return false
    }

    private fun matchesAtUserList(xml: String, selfWxid: String): Boolean {
        val rawList = atUserListRegex.find(xml)?.groupValues?.getOrNull(1) ?: return false
        return rawList.split(',').any { it.trim() == selfWxid }
    }

    private fun resolveStringFields(cls: Class<*>): List<Field> {
        msgSourceFields?.let { return it }
        val collected = mutableListOf<Field>()
        var cur: Class<*>? = cls
        while (cur != null && cur != Any::class.java) {
            for (f in cur.declaredFields) {
                if (f.type == String::class.java) {
                    f.isAccessible = true
                    collected += f
                }
            }
            cur = cur.superclass
        }
        msgSourceFields = collected
        return collected
    }

    override fun statusJson(): JSONObject = super.statusJson().apply {
        val cfg = AgentConfigStore.getConfig()
        put("triggerCount", triggerCount.get())
        put("wakeOnGroupAt", cfg.wakeOnGroupAt)
        put("wakeWordEnabled", cfg.wakeWordEnabled)
        put("wakeWord", cfg.wakeWord)
    }
}
