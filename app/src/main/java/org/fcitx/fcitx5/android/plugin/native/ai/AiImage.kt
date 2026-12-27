/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Meng Input Method Contributors
 */
package org.fcitx.fcitx5.android.plugin.native.ai
import org.json.JSONArray
import org.json.JSONObject
/**
 * 图片链路：识图（vision）与生图（imagegen）的常量与参数推导。
 *
 * ## 为什么生图要一套独立配置
 *
 * 对话模型和生图模型是两个不同的模型名，在多数商那里属于不同产品线：
 * 豆包对话用 doubao-*、生图必须 seedream-*；智谱对话 glm-*、生图 cogview-*。
 * 所以给生图单独一套 商/地址/密钥/模型，每项都留「空 = 复用 AI 配置」的回落。
 * 老用户什么都不填，行为与旧版完全一致。
 */
internal data class ImgProviderDef(val label: String, val url: String, val model: String)
internal val IMG_PROVIDER: Map<String, ImgProviderDef> = linkedMapOf(
    "reuse" to ImgProviderDef("复用 AI 配置", "", ""),
    "zhipu" to ImgProviderDef("智谱 CogView", "https://open.bigmodel.cn/api/paas/v4/images/generations", "cogview-3-flash"),
    "doubao" to ImgProviderDef("豆包 Seedream（方舟）", "https://ark.cn-beijing.volces.com/api/v3/images/generations", "doubao-seedream-3-0-t2i-250415"),
    "siliconflow" to ImgProviderDef("硅基流动", "https://api.siliconflow.cn/v1/images/generations", "Kwai-Kolors/Kolors"),
    "custom" to ImgProviderDef("自定义（OpenAI 兼容）", "", ""),
)
/** 各家常用的生图模型名（面板「生图模型」屏用；不用 /models 拉——它只列对话模型） */
internal val IMG_PRESET_MODELS: Map<String, List<String>> = mapOf(
    "reuse" to emptyList(),
    "zhipu" to listOf("cogview-3-flash", "cogview-3-plus", "cogview-4", "cogview-4-250304"),
    "doubao" to listOf("doubao-seedream-3-0-t2i-250415", "doubao-seedream-4-0-250828"),
    "siliconflow" to listOf("Kwai-Kolors/Kolors", "Qwen/Qwen-Image", "black-forest-labs/FLUX.1-schnell"),
    "custom" to emptyList(),
)
internal data class ImgValue(val v: String, val t: String)
internal data class ImgParamDef(val label: String, val values: List<ImgValue>)
/**
 * 面板内可点的生图参数。
 *
 * values 里第一项「不发送」是这些参数能安全存在的关键：不是每家都认
 * quality / style / watermark / prompt_extend，默认不发就不会被服务端拒绝。
 */
internal val IMG_PARAM_DEFS: Map<String, ImgParamDef> = linkedMapOf(
    "imageGenSize" to ImgParamDef("尺寸", listOf(
        ImgValue("1024x1024", "1024×1024　1:1 方形（默认）"),
        ImgValue("768x768", "768×768　1:1 小方图（省额度）"),
        ImgValue("1024x1792", "1024×1792　9:16 竖屏手机"),
        ImgValue("1792x1024", "1792×1024　16:9 横屏"),
        ImgValue("768x1024", "768×1024　3:4 竖版"),
        ImgValue("1024x768", "1024×768　4:3 横版"),
        ImgValue("1328x1328", "1328×1328　智谱常用方图"),
    )),
    "imageGenN" to ImgParamDef("张数", listOf(
        ImgValue("1", "1 张（默认）"), ImgValue("2", "2 张"), ImgValue("4", "4 张（部分商不支持）"),
    )),
    "imageGenQuality" to ImgParamDef("画质", listOf(
        ImgValue("unset", "不发送（兼容性最好，默认）"),
        ImgValue("standard", "standard 标准"), ImgValue("hd", "hd 高清（更贵）"),
    )),
    "imageGenStyle" to ImgParamDef("风格", listOf(
        ImgValue("unset", "不发送（默认）"), ImgValue("vivid", "vivid 鲜艳"), ImgValue("natural", "natural 自然"),
    )),
    "imageGenWatermark" to ImgParamDef("水印", listOf(
        ImgValue("unset", "不发送（默认）"), ImgValue("false", "关（不要水印）"), ImgValue("true", "开（带水印）"),
    )),
    "imageGenPromptExtend" to ImgParamDef("提示词扩写", listOf(
        ImgValue("unset", "不发送（默认）"),
        ImgValue("false", "关（严格按我写的画）"), ImgValue("true", "开（模型帮你补全描述）"),
    )),
)
internal object AiImage {
    /** 某一项参数的当前值（未设时取第一项，即「默认」那一条） */
    fun imgParamValue(key: String, cfg: AiSettings): String {
        val def = IMG_PARAM_DEFS[key] ?: return ""
        val raw = cfg[key].trim()
        return raw.ifEmpty { def.values[0].v }
    }
    /** 某一项参数的当前值（面板屏里调用，与上方同源） */
    fun imgParamRowText(key: String, cfg: AiSettings): String {
        val def = IMG_PARAM_DEFS[key] ?: return key
        val cur = imgParamValue(key, cfg)
        val t = def.values.firstOrNull { it.v == cur }?.t ?: cur
        return "${def.label}：$t"
    }
    /** 生图提供商 key（未知值按 reuse 处理，老配置没有这个键） */
    fun imgProviderKey(cfg: AiSettings): String {
        val p = cfg["imageGenProvider"].trim().ifEmpty { "reuse" }
        return if (IMG_PROVIDER.containsKey(p)) p else "reuse"
    }
    /**
     * 生图端点：
     *   ① 用户填了「生图接口地址」→ 用它（只填到 /v1 自动补 /images/generations）；
     *   ② 选了具体商 → 用该商默认地址；
     *   ③ 都没填（reuse）→ 拿 AI 地址把 /chat/completions 换成 /images/generations。
     */
    fun imageGenEndpoint(cfg: AiSettings): String? {
        val raw = cfg["imageGenUrl"].trim()
        if (raw.isNotEmpty()) {
            val u = raw.replace(Regex("[?#].*$"), "").trimEnd('/')
            if (Regex("/images/generations$", RegexOption.IGNORE_CASE).containsMatchIn(u)) return u
            if (Regex("/v\\d+[a-z]*$", RegexOption.IGNORE_CASE).containsMatchIn(u) ||
                Regex("/api/v\\d+$", RegexOption.IGNORE_CASE).containsMatchIn(u)
            ) return "$u/images/generations"
            return u
        }
        val def = IMG_PROVIDER[imgProviderKey(cfg)]
        if (def != null && def.url.isNotEmpty()) return def.url
        val ai = cfg.aiEndpoint()
        if (ai.isEmpty()) return null
        return ai.replace(Regex("/chat/completions$", RegexOption.IGNORE_CASE), "") + "/images/generations"
    }
    /** 生图鉴权头：生图密钥留空则复用 AI 密钥 */
    fun imageGenHeaders(cfg: AiSettings): Map<String, String> {
        var key = cfg["imageGenKey"].trim()
        if (key.isEmpty()) return AiModel.authHeaders(cfg)
        key = key.replace(Regex("^Bearer\\s+", RegexOption.IGNORE_CASE), "")
        return linkedMapOf("Content-Type" to "application/json", "Authorization" to "Bearer $key")
    }
    /** 生图模型名：用户填的 > 该商默认 > 回落 AI 模型名 */
    fun resolveImageGenModel(cfg: AiSettings): String {
        val m = cfg["imageGenModel"].trim()
        if (m.isNotEmpty()) return m
        val def = IMG_PROVIDER[imgProviderKey(cfg)]
        if (def != null && def.model.isNotEmpty()) return def.model
        return cfg.model()
    }
    /** 生图尺寸（兼容老的 custom + imageGenSizeCustom 两个已下线键） */
    fun resolveImageGenSize(cfg: AiSettings): String {
        val s = cfg["imageGenSize"].trim().ifEmpty { "1024x1024" }
        if (s == "custom") {
            val c = cfg["imageGenSizeCustom"].trim()
            return c.ifEmpty { "1024x1024" }
        }
        return s
    }
    /** 三态参数：返回 null 表示「不发送」 */
    fun imgTri(cfg: AiSettings, key: String): String? {
        val v = cfg[key].trim()
        if (v.isEmpty() || v == "unset") return null
        return v
    }
    /** 三态参数 → 布尔（用于 watermark / prompt_extend） */
    fun imgBool(cfg: AiSettings, key: String): Boolean? {
        val v = imgTri(cfg, key) ?: return null
        return v == "true" || v == "1" || v == "on"
    }
    /** 老配置的一行 JSON 额外参数（设置页已下线，升级上来的用户还带着） */
    fun parseImageGenExtra(cfg: AiSettings): JSONObject? {
        val raw = cfg["imageGenExtra"].trim()
        if (raw.isEmpty()) return null
        return runCatching { JSONObject(raw) }.getOrNull()
    }
    /** 生图张数：限 1~4 */
    fun resolveImageGenN(cfg: AiSettings): Int {
        val n = cfg["imageGenN"].trim().toIntOrNull() ?: return 1
        if (n < 1) return 1
        return minOf(4, n)
    }
    /** 生图前优化提示词的开关（默认开；历史配置没这个键时按开处理） */
    fun imgPromptRefineEnabled(cfg: AiSettings): Boolean =
        cfg["imageGenOptimizePrompt"].ifEmpty { "on" } != "off"
    /** 提示词是否值得再优化一轮（长稿直接放过，否则引入偏差） */
    fun shouldOptimizeImagePrompt(text: String): Boolean {
        val t = text.trim()
        if (t.isEmpty()) return false
        return t.length <= 80
    }
    /** 识图张数上限（1 或 2） */
    fun visionMaxImages(cfg: AiSettings): Int {
        val n = cfg["visionMaxImages"].trim().toIntOrNull() ?: return 2
        if (n < 1) return 2
        return n.coerceIn(1, 2)
    }
    internal const val DEFAULT_VISION_PROMPT =
        "你是图片识别助手。看准图里的细节再回答，看不清就说看不清，不要编造。"
    /** 识图 system：自定义识图提示词 + 回答增强 + 当前时间 */
    fun visionSystem(cfg: AiSettings): String {
        var sys = cfg["visionPrompt"].trim().ifEmpty { DEFAULT_VISION_PROMPT }
        val ep = cfg["enhancePrompt"].trim()
        if (ep.isNotEmpty()) sys = sys + "\n【回答增强】" + ep
        return sys + "\n当前时间：" + AiSettings.formatNow()
    }
    /**
     * 识图请求体：OpenAI vision 兼容格式（content 数组：text part + image_url part）。
     * 图片从第二段开始，每张一个 image_url。
     */
    fun buildVisionBody(cfg: AiSettings, images: List<String>, userText: String): JSONObject {
        val content = JSONArray()
        content.put(JSONObject().put("type", "text").put("text", userText.ifEmpty { "请描述这张图片的内容" }))
        for (u in images) {
            content.put(
                JSONObject().put("type", "image_url")
                    .put("image_url", JSONObject().put("url", u))
            )
        }
        val messages = JSONArray()
            .put(JSONObject().put("role", "system").put("content", visionSystem(cfg)))
            .put(JSONObject().put("role", "user").put("content", content))
        return JSONObject()
            .put("model", cfg.model())
            .put("messages", messages)
            .put("max_tokens", cfg.maxTokens())
    }
    /**
     * 生图请求体。
     *
     * 结构化参数（quality/style/watermark/prompt_extend）只在「不发送」以外的三态下才写进
     * 请求体；老配置的 JSON 口袋最后并入（它当初就是「覆盖同名字段」的语义）。
     */
    fun buildImageGenBody(cfg: AiSettings, prompt: String): JSONObject {
        val body = JSONObject()
            .put("model", resolveImageGenModel(cfg))
            .put("prompt", prompt)
            .put("n", resolveImageGenN(cfg))
            .put("size", resolveImageGenSize(cfg))
            .put("response_format", "b64_json")
        imgTri(cfg, "imageGenQuality")?.let { body.put("quality", it) }
        imgTri(cfg, "imageGenStyle")?.let { body.put("style", it) }
        imgBool(cfg, "imageGenWatermark")?.let { body.put("watermark", it) }
        imgBool(cfg, "imageGenPromptExtend")?.let { body.put("prompt_extend", it) }
        val seed = cfg["imageGenSeed"].trim()
        if (seed.isNotEmpty()) {
            // 种子必须是数字：填了字就当没填，别把 "abc" 发过去换一个 400
            seed.toIntOrNull()?.let { body.put("seed", it) }
        }
        val neg = cfg["imageGenNegative"].trim()
        if (neg.isNotEmpty()) body.put("negative_prompt", neg)
        parseImageGenExtra(cfg)?.let { extra ->
            for (k in extra.keys()) body.put(k, extra.opt(k))
        }
        return body
    }
    /** 生图前优化提示词的 system（逐字照搬旧版） */
    const val IMG_PROMPT_REFINE_SYSTEM =
        "你是文生图提示词优化器。把用户的一句话扩写成适合图像生成模型的一段提示词：" +
            "① 必须保住用户原本要的主体与场景，不许换主题、不许凭空增加人物或关键物件；" +
            "② 补上画面里真正看得见的信息：主体外观与材质、动作姿态、所处环境、构图与视角、光线、色调、画风与画质；" +
            "③ 只写视觉上能看见的内容，不要写评价词（如「很好看」「有氛围」），也不要写画面之外的前因后果；" +
            "④ 不要堆砌「8K、masterpiece、best quality、超高细节」这类各家支持不一的套话；" +
            "⑤ 输出一段连续的描述性文字，不要编号、不要分段标题、不要引号、不要解释你做了什么；" +
            "⑥ 语言与用户原话保持一致：用户写中文就用中文输出。"
    /**
     * 取最终要交给生图的提示词。
     *
     * 任何一步不理想都回落原文——优化的语义是「锦上添花」，不是「前置条件」：
     * 优化请求失败、模型回空、回的是一段解释，都用原话去画。
     */
    fun refinedImagePrompt(resp: AiNet.Resp?, original: String): String {
        val src = original.trim()
        if (src.isEmpty()) return src
        if (resp == null || resp.status != 200) return src
        var t = AiModel.parseReply(resp.body).text.trim()
        if (t.isEmpty()) return src
        t = t.replace(Regex("^```[a-z]*\\s*", RegexOption.IGNORE_CASE), "")
            .replace(Regex("\\s*```$"), "")
            .replace(Regex("^[\"'“「『]+|[\"'”」』]+$"), "")
            .replace(Regex("^(优化后的?提示词|提示词|prompt)\\s*[:：]\\s*", RegexOption.IGNORE_CASE), "")
            .replace(Regex("^\\*\\*|\\*\\*$"), "")
            .trim()
        if (t.length < 8 || t.length > 600) return src
        if (AiUi.looksLikeThinking(t)) return src
        return t
    }
    /** 生图响应 → (b64 or url) 或错误信息 */
    data class GenResult(val b64: String = "", val ext: String = "", val url: String = "", val error: String = "")
    fun parseImageGen(body: String): GenResult {
        val d = runCatching { JSONObject(body) }.getOrNull()
            ?: return GenResult(error = "生图响应无法解析")
        d.optJSONObject("error")?.let { e ->
            val m = e.optString("message", "").ifEmpty { e.optString("msg", "") }
            return GenResult(error = m.ifEmpty { "生图接口报错" })
        }
        val item = d.optJSONArray("data")?.optJSONObject(0)
            ?: return GenResult(error = "生图响应没有 data")
        val b64 = item.optString("b64_json", "")
        if (b64.isNotEmpty()) return GenResult(b64 = b64, ext = "png")
        val url = item.optString("url", "")
        if (url.isNotEmpty()) return GenResult(url = url)
        return GenResult(error = "生图响应既没有 b64_json 也没有 url")
    }
}
// 供 AiScreens 里不带前缀直接用的薄代理（与旧 JS 同名函数对齐）
internal fun imgProviderKey(cfg: AiSettings): String = AiImage.imgProviderKey(cfg)
internal fun imageGenEndpoint(cfg: AiSettings): String? = AiImage.imageGenEndpoint(cfg)
internal fun resolveImageGenModel(cfg: AiSettings): String = AiImage.resolveImageGenModel(cfg)
internal fun imgPromptRefineEnabled(cfg: AiSettings): Boolean = AiImage.imgPromptRefineEnabled(cfg)
internal fun visionMaxImages(cfg: AiSettings): Int = AiImage.visionMaxImages(cfg)
internal fun imgParamValue(key: String, cfg: AiSettings): String = AiImage.imgParamValue(key, cfg)
internal fun imgParamRowText(key: String, cfg: AiSettings): String = AiImage.imgParamRowText(key, cfg)
