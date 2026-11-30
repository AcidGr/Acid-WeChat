package com.acid.wechat.agent

import android.util.Base64
import com.acid.wechat.agent.AgentToolRegistry.makeTool
import com.acid.wechat.agent.AgentToolRegistry.prop
import com.acid.wechat.core.AcidLogger
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * Image generation / editing tool supporting configurable OpenAI-compatible
 * `/v1/chat/completions` image models (e.g. `gemini-3.1-flash-image`),
 * `/v1/images/generations` models (e.g. `gpt-image-*`, `dall-e-*`, `hy-image-*`),
 * and `/v1/images/edits` multipart image-editing endpoints.
 */
object DrawImageTool : AgentTool {
    override val name = "drawimage"
    override val title = "AI 画图/改图 (drawimage)"
    override val summary = "文生图或基于原图改图"

    private const val TAG = "DrawImageTool"
    private const val IMAGE_API_READ_TIMEOUT_MS = 180_000
    private const val MAX_IMAGE_DOWNLOAD_BYTES = 20 * 1024 * 1024
    private val inlineDataUrlRegex = Regex("""data:(image/[a-zA-Z0-9.+-]+);base64,([A-Za-z0-9+/=_\r\n-]+)""")
    private val markdownImageUrlRegex = Regex("""!\[[^\]]*]\((https?://[^)\s]+)\)""")

    override fun buildOpenAiSchema(): JSONObject = buildOpenAiSchema(ToolPolicy())

    override fun buildOpenAiSchema(policy: ToolPolicy): JSONObject = makeTool(
        name = name,
        description = if (policy.isAdmin) {
            "Generate a new image from text prompt or edit an existing local image (`reference_image` from chat `[图片: path]` or workspace), and save it locally. Strict limit: you may call drawimage at most ONCE per user turn (only 1 image per turn); never generate multiple images in the same turn."
        } else {
            "Generate a new image from text prompt or edit an image from the CURRENT chat (`[图片: path]`) using `reference_image`. Strict limit: you may call drawimage at most ONCE per user turn (only 1 image per turn); never generate multiple images in the same turn."
        },
        properties = JSONObject().apply {
            put("prompt", prop("string", "Detailed visual description or editing instruction for the image."))
            put("reference_image", prop("string", "Optional local image path (e.g. from `[图片: /path/...]`) to edit or transform."))
        },
        required = listOf("prompt"),
    )

    override fun execute(args: JSONObject): ToolResult = execute(args, ToolPolicy())

    override fun execute(args: JSONObject, policy: ToolPolicy): ToolResult {
        if (policy.drawImageUsedInTurn.get()) {
            return ToolResult("Error: 本轮对话已生成过一张图片（每轮限调用一次 drawimage），禁止重复生图，请直接发送或回复已生成的图片。", true)
        }
        val prompt = args.optString("prompt", "").trim()
        if (prompt.isEmpty()) return ToolResult("Error: Missing 'prompt' for drawimage.", true)
        val refPath = args.optString("reference_image", "").trim()

        val cfg = AgentConfigStore.getConfig()
        val base = cfg.imageBaseUrl.trim().trimEnd('/')
        val apiKey = cfg.imageApiKey.trim()
        val model = cfg.imageModel.trim().ifEmpty { AgentConfigStore.DEFAULT_IMAGE_MODEL }

        if (base.isEmpty()) return ToolResult("Error: 未配置画图接口地址，请先在设置中填写画图 Base URL。", true)
        if (apiKey.isEmpty() && !AgentConfigStore.isLoopbackBaseUrl(base)) {
            return ToolResult("Error: 未配置画图 API Key，请先在设置中填写。", true)
        }

        val refImage = if (refPath.isNotEmpty()) {
            ReadImageTool.encodeImageFile(refPath, policy).getOrElse { err ->
                return ToolResult("Error: reference_image rejected: ${err.message}", true)
            }
        } else {
            null
        }

        val t0 = System.currentTimeMillis()
        return runCatching {
            val preferImagesApi = shouldPreferImagesApi(base, model)
            val outcome = executeWithFallback(
                model = model,
                isEdit = refImage != null,
                primaryCall = {
                    if (refImage == null) {
                        if (preferImagesApi) {
                            callImagesGenerations(base, apiKey, model, prompt)
                        } else {
                            callChatCompletionsImage(base, apiKey, model, prompt, null)
                        }
                    } else {
                        if (preferImagesApi) {
                            callImagesEdits(base, apiKey, model, prompt, refImage)
                        } else {
                            callChatCompletionsImage(base, apiKey, model, prompt, refImage.dataUrl)
                        }
                    }
                },
                fallbackCall = {
                    if (refImage == null) {
                        if (preferImagesApi) {
                            callChatCompletionsImage(base, apiKey, model, prompt, null)
                        } else {
                            callImagesGenerations(base, apiKey, model, prompt)
                        }
                    } else {
                        if (preferImagesApi) {
                            callChatCompletionsImage(base, apiKey, model, prompt, refImage.dataUrl)
                        } else {
                            callImagesEdits(base, apiKey, model, prompt, refImage)
                        }
                    }
                },
            )

            val success = when (outcome) {
                is ApiCallOutcome.Success -> outcome
                is ApiCallOutcome.Failed -> return@runCatching ToolResult("Error: 画图失败 (${outcome.reason})", true)
                is ApiCallOutcome.Unsupported -> return@runCatching ToolResult("Error: 画图失败 (${outcome.reason})", true)
            }
            val rawImg = success.image

            val outDir = if (policy.isAdmin) {
                File(AgentConfigStore.workspaceDir(), "images")
            } else {
                AgentConfigStore.guestSandboxDir(policy.currentTalker ?: "guest")
            }
            if (!outDir.exists()) outDir.mkdirs()

            val ext = when {
                rawImg.mime.contains("png", ignoreCase = true) -> "png"
                rawImg.mime.contains("webp", ignoreCase = true) -> "webp"
                else -> "jpg"
            }
            val outFile = File(outDir, "draw_${System.currentTimeMillis()}.$ext")
            outFile.writeBytes(rawImg.bytes)
            policy.drawImageUsedInTurn.set(true)
            val elapsedMs = System.currentTimeMillis() - t0
            AcidLogger.i(
                TAG,
                "drawimage ok via ${success.endpoint} (model=$model, edit=${refImage != null}, bytes=${outFile.length()}, ${elapsedMs}ms)",
            )
            val kb = (outFile.length() / 1024L).coerceAtLeast(1L)
            val sendHint = if ("sendfile" in policy.enabledTools) {
                "（如需将该图片发到微信聊天，请调用 sendfile 工具发送此路径）"
            } else {
                ""
            }
            ToolResult("已生成图片并保存: [图片: ${outFile.absolutePath}] (${kb} KB)$sendHint")
        }.getOrElse { err ->
            AcidLogger.w(TAG, "drawimage threw (model=$model, edit=${refImage != null})", err)
            ToolResult("Error: drawimage failed: ${err.message ?: err.javaClass.simpleName}", true)
        }
    }

    private class DecodedImageBytes(val mime: String, val bytes: ByteArray)

    private sealed class ApiCallOutcome {
        class Success(val image: DecodedImageBytes, val endpoint: String) : ApiCallOutcome()
        class Unsupported(val endpoint: String, val reason: String) : ApiCallOutcome()
        class Failed(val endpoint: String, val reason: String) : ApiCallOutcome()
    }

    private fun shouldPreferImagesApi(base: String, model: String): Boolean {
        val lowerBase = base.lowercase()
        if (lowerBase.endsWith("/chat/completions")) return false
        return lowerBase.endsWith("/images/generations") ||
            lowerBase.endsWith("/images/edits") ||
            model.startsWith("gpt-image", ignoreCase = true) ||
            model.startsWith("dall-e", ignoreCase = true) ||
            model.startsWith("hy-image", ignoreCase = true) ||
            model.startsWith("imagen", ignoreCase = true)
    }

    private inline fun executeWithFallback(
        model: String,
        isEdit: Boolean,
        primaryCall: () -> ApiCallOutcome,
        fallbackCall: () -> ApiCallOutcome,
    ): ApiCallOutcome {
        val primary = primaryCall()
        if (primary is ApiCallOutcome.Success) return primary
        if (primary is ApiCallOutcome.Failed) {
            AcidLogger.w(TAG, "drawimage failed at ${primary.endpoint} (model=$model, edit=$isEdit): ${primary.reason}")
            return primary
        }
        val unsupported = primary as ApiCallOutcome.Unsupported
        AcidLogger.i(
            TAG,
            "drawimage endpoint unsupported (${unsupported.endpoint}, model=$model, edit=$isEdit), falling back: ${unsupported.reason}",
        )
        val fallback = fallbackCall()
        if (fallback is ApiCallOutcome.Success) return fallback
        val fbReason = when (fallback) {
            is ApiCallOutcome.Failed -> "${fallback.endpoint}: ${fallback.reason}"
            is ApiCallOutcome.Unsupported -> "${fallback.endpoint}: ${fallback.reason}"
            is ApiCallOutcome.Success -> ""
        }
        val combinedReason = "${unsupported.endpoint}: ${unsupported.reason}; $fbReason"
        AcidLogger.w(TAG, "drawimage failed after fallback (model=$model, edit=$isEdit): $combinedReason")
        return ApiCallOutcome.Failed(unsupported.endpoint, combinedReason)
    }

    private fun callChatCompletionsImage(
        base: String,
        apiKey: String,
        model: String,
        prompt: String,
        refDataUrl: String?,
    ): ApiCallOutcome {
        val endpoint = AcidLlmClient.resolveOpenAiEndpoint(base, "/chat/completions")
        val content: Any = if (refDataUrl != null) {
            JSONArray().apply {
                put(JSONObject().put("type", "text").put("text", prompt))
                put(JSONObject().put("type", "image_url").put("image_url", JSONObject().put("url", refDataUrl)))
            }
        } else {
            prompt
        }
        val req = JSONObject().apply {
            put("model", model)
            put("stream", false)
            put("messages", JSONArray().put(JSONObject().put("role", "user").put("content", content)))
        }
        val resp = AcidLlmClient.postJson(endpoint, apiKey, req, readTimeoutMs = IMAGE_API_READ_TIMEOUT_MS)
        if (resp.code !in 200..299) {
            val lower = resp.body.lowercase()
            val errMsg = "HTTP ${resp.code}: ${resp.body.take(280)}"
            if (resp.code in setOf(404, 405) ||
                lower.contains("/images/generations") ||
                lower.contains("/images/edits") ||
                lower.contains("image-generation") ||
                lower.contains("unsupported endpoint") ||
                lower.contains("not a chat model") ||
                lower.contains("does not support chat")
            ) {
                return ApiCallOutcome.Unsupported(endpoint, errMsg)
            }
            return ApiCallOutcome.Failed(endpoint, errMsg)
        }
        val json = runCatching { JSONObject(resp.body) }.getOrNull()
            ?: return ApiCallOutcome.Failed(endpoint, "HTTP ${resp.code}: 响应非有效 JSON (${resp.body.take(200)})")
        val msg = json.optJSONArray("choices")?.optJSONObject(0)?.optJSONObject("message")
            ?: return ApiCallOutcome.Failed(endpoint, "HTTP ${resp.code}: 响应未包含有效图片数据 (${resp.body.take(200)})")

        msg.optJSONArray("images")?.let { imgs ->
            for (i in 0 until imgs.length()) {
                val url = imgs.optJSONObject(i)?.optJSONObject("image_url")?.optString("url", "")?.trim().orEmpty()
                if (url.isNotEmpty()) decodeImageRef(url)?.let { return ApiCallOutcome.Success(it, endpoint) }
            }
        }

        val rawContent = msg.opt("content")
        if (rawContent is JSONArray) {
            for (i in 0 until rawContent.length()) {
                val part = rawContent.optJSONObject(i) ?: continue
                val url = part.optJSONObject("image_url")?.optString("url", "")?.trim().orEmpty()
                if (url.isNotEmpty()) decodeImageRef(url)?.let { return ApiCallOutcome.Success(it, endpoint) }
            }
        } else if (rawContent is String) {
            decodeImageRef(rawContent)?.let { return ApiCallOutcome.Success(it, endpoint) }
        }
        return ApiCallOutcome.Failed(endpoint, "HTTP ${resp.code}: 响应未包含有效图片数据 (${resp.body.take(200)})")
    }

    private fun callImagesGenerations(
        base: String,
        apiKey: String,
        model: String,
        prompt: String,
    ): ApiCallOutcome {
        val endpoint = AcidLlmClient.resolveOpenAiEndpoint(base, "/images/generations")
        val req = JSONObject().apply {
            put("model", model)
            put("prompt", prompt)
            put("n", 1)
        }
        val resp = AcidLlmClient.postJson(endpoint, apiKey, req, readTimeoutMs = IMAGE_API_READ_TIMEOUT_MS)
        return parseImagesApiResponse(endpoint, resp)
    }

    private fun callImagesEdits(
        base: String,
        apiKey: String,
        model: String,
        prompt: String,
        refImage: ReadImageTool.EncodedImageResult,
    ): ApiCallOutcome {
        val endpoint = AcidLlmClient.resolveOpenAiEndpoint(base, "/images/edits")
        val fields = linkedMapOf(
            "model" to model,
            "prompt" to prompt,
        )
        val filePart = AcidLlmClient.MultipartFilePart(
            fieldName = "image",
            fileName = "reference.jpg",
            contentType = "image/jpeg",
            bytes = refImage.jpegBytes,
        )
        val resp = AcidLlmClient.postMultipart(
            endpoint = endpoint,
            apiKey = apiKey,
            fields = fields,
            files = listOf(filePart),
            readTimeoutMs = IMAGE_API_READ_TIMEOUT_MS,
        )
        return parseImagesApiResponse(endpoint, resp)
    }

    private fun parseImagesApiResponse(endpoint: String, resp: AcidLlmClient.HttpJsonResponse): ApiCallOutcome {
        if (resp.code !in 200..299) {
            val errMsg = "HTTP ${resp.code}: ${resp.body.take(280)}"
            if (resp.code in setOf(404, 405) || resp.body.lowercase().contains("/chat/completions")) {
                return ApiCallOutcome.Unsupported(endpoint, errMsg)
            }
            return ApiCallOutcome.Failed(endpoint, errMsg)
        }
        val json = runCatching { JSONObject(resp.body) }.getOrNull()
            ?: return ApiCallOutcome.Failed(endpoint, "HTTP ${resp.code}: 响应非有效 JSON (${resp.body.take(200)})")
        val first = json.optJSONArray("data")?.optJSONObject(0)
            ?: return ApiCallOutcome.Failed(endpoint, "HTTP ${resp.code}: 响应中未包含有效图片数据 (${resp.body.take(200)})")
        val b64 = first.optString("b64_json", "").trim()
        if (b64.isNotEmpty()) {
            val bytes = Base64.decode(b64, Base64.DEFAULT)
            if (bytes.isNotEmpty()) {
                return ApiCallOutcome.Success(DecodedImageBytes(sniffImageMime(bytes, "image/png"), bytes), endpoint)
            }
        }
        val url = first.optString("url", "").trim()
        if (url.isNotEmpty()) {
            decodeImageRef(url)?.let { return ApiCallOutcome.Success(it, endpoint) }
        }
        return ApiCallOutcome.Failed(endpoint, "HTTP ${resp.code}: 响应中未包含有效图片数据 (${resp.body.take(200)})")
    }

    private fun decodeImageRef(ref: String): DecodedImageBytes? {
        val m = inlineDataUrlRegex.find(ref)
        if (m != null) {
            val cleaned = m.groupValues[2].replace("\n", "").replace("\r", "")
            val bytes = Base64.decode(cleaned, Base64.DEFAULT)
            if (bytes.isNotEmpty()) return DecodedImageBytes(sniffImageMime(bytes, m.groupValues[1]), bytes)
        }
        val trimmed = ref.trim()
        if ((trimmed.startsWith("http://", ignoreCase = true) || trimmed.startsWith("https://", ignoreCase = true)) &&
            !trimmed.any { it.isWhitespace() }
        ) {
            return downloadBytes(trimmed)
        }
        markdownImageUrlRegex.find(ref)?.groupValues?.getOrNull(1)?.let { mdUrl ->
            return downloadBytes(mdUrl)
        }
        return null
    }

    private fun downloadBytes(url: String): DecodedImageBytes? {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            instanceFollowRedirects = true
            connectTimeout = 15_000
            readTimeout = 60_000
            setRequestProperty("Accept", "image/*, */*;q=0.8")
        }
        return try {
            val code = conn.responseCode
            if (code !in 200..299) {
                throw IllegalStateException("下载生成图片失败: HTTP $code")
            }
            val bytes = conn.inputStream.use { ins ->
                val baos = ByteArrayOutputStream()
                val buf = ByteArray(8192)
                var total = 0
                while (true) {
                    val n = ins.read(buf)
                    if (n <= 0) break
                    total += n
                    if (total > MAX_IMAGE_DOWNLOAD_BYTES) {
                        throw IllegalStateException("Image exceeds ${MAX_IMAGE_DOWNLOAD_BYTES / (1024 * 1024)} MB limit")
                    }
                    baos.write(buf, 0, n)
                }
                baos.toByteArray()
            }
            if (bytes.isEmpty()) null else DecodedImageBytes(sniffImageMime(bytes, conn.contentType ?: "image/jpeg"), bytes)
        } finally {
            runCatching { conn.disconnect() }
        }
    }

    private fun sniffImageMime(bytes: ByteArray, fallbackMime: String): String {
        if (bytes.size >= 8 &&
            bytes[0] == 0x89.toByte() &&
            bytes[1] == 0x50.toByte() &&
            bytes[2] == 0x4E.toByte() &&
            bytes[3] == 0x47.toByte()
        ) {
            return "image/png"
        }
        if (bytes.size >= 3 &&
            bytes[0] == 0xFF.toByte() &&
            bytes[1] == 0xD8.toByte() &&
            bytes[2] == 0xFF.toByte()
        ) {
            return "image/jpeg"
        }
        if (bytes.size >= 12 &&
            bytes[0] == 'R'.code.toByte() &&
            bytes[1] == 'I'.code.toByte() &&
            bytes[2] == 'F'.code.toByte() &&
            bytes[3] == 'F'.code.toByte() &&
            bytes[8] == 'W'.code.toByte() &&
            bytes[9] == 'E'.code.toByte() &&
            bytes[10] == 'B'.code.toByte() &&
            bytes[11] == 'P'.code.toByte()
        ) {
            return "image/webp"
        }
        return fallbackMime
    }
}
