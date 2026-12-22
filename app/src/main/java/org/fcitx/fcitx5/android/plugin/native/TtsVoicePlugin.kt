/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Meng Input Method Contributors
 */
package org.fcitx.fcitx5.android.plugin.native

import org.fcitx.fcitx5.android.plugin.PluginHost
import org.fcitx.fcitx5.android.plugin.PluginManifest
import org.json.JSONArray
import org.json.JSONObject

/**
 * 语音参数（原生版）。
 *
 * ## 原插件
 *
 * id `tts-voice`，《语音参数》，`hooks=[]`。转写后 id / name / 图标 / 优先级 /
 * 设置项全部照旧，manifest 只把 `type` 从 `"script"` 改成 `"code"`。
 * 原 plugin.js 全文只有注释（宿主对 script 包要求 plugin.js 非空，它只能放
 * 说明文字凑数），所有行为都在宿主侧——`TtsAudioCommit` 与 `MttsTtsClient`
 * 直接 `PluginHost.settingOf("tts-voice", …)` 读这 12 个键。
 *
 * ## 1.11 新增：面板（快速切换合成三源）
 *
 * 原来它只有 `action=settings`：切一次合成通道要进 设置 → 插件详情 → 设置页
 * → 找到「合成通道」下拉。而「这段话用哪个引擎读」是高频切换——系统 TTS
 * 坏了就换 mtts，mtts 不好听就换第三方插件，来回试音是常态。
 *
 * 现在改成 `action=panel`（[NativePanelHook]），首屏就是三源切换：
 * 系统 TTS / mtts 服务 / 每个声明了 TTS 能力的插件一格，当前通道打 ✓，
 * 点按走宿主通用 SETTINGS 通道写回 `ttsEngine` 后重渲染，立刻看到新选中。
 * 语速 / 音调两排常用档同样一键切换。完整设置页（mtts 地址、发音人、
 * token、试听文本等）不受影响，仍从插件详情页进。
 *
 * ## 为什么这里仍然不实现「怎么合成」
 *
 * 合成永远在宿主（TtsAudioCommit / MttsTtsClient），插件的实现在各自
 * plugin.js 里。这里只是把「用户选哪个」从三层深的设置页提到面板首屏。
 */
class TtsVoicePlugin(
    override val manifest: PluginManifest,
) : NativePlugin, NativePanelHook {

    override fun panelModel(query: String?, ctxJson: String?): String {
        val current = PluginHost.settingOf(PLUGIN_ID, "ttsEngine", DEFAULT_ENGINE)
        val rate = PluginHost.settingOf(PLUGIN_ID, "rate", DEFAULT_RATE)
        val pitch = PluginHost.settingOf(PLUGIN_ID, "pitch", DEFAULT_PITCH)

        // 三源列表：两个内置通道 + 所有可作为合成源的插件（可用性门禁在
        // ttsSourceChoices 里做——停用/熔断/不兼容的不会出现，出现即可选）。
        val sources: List<Pair<String, String>> = listOf(
            "system" to "系统 TTS",
            "mtts" to "mtts 服务",
        ) + PluginHost.ttsSourceChoices()

        val cells = JSONArray()
        // 标题行：当前通道是什么，一眼可读（span 占满整行，渲染为不可点文字）
        val currentName = sources.firstOrNull { it.first == current }?.second ?: current
        cells.put(
            JSONObject()
                .put("text", "合成通道：$currentName（点下方切换）")
                .put("commit", "")
                .put("span", 5)
        )
        for ((value, name) in sources) {
            cells.put(
                JSONObject()
                    .put("text", if (value == current) "✓ $name" else name)
                    .put("commit", settingsCommit("ttsEngine", value))
            )
        }
        // 语速排
        cells.put(
            JSONObject()
                .put("text", "语速：$rate")
                .put("commit", "")
                .put("span", 5)
        )
        for ((value, name) in RATE_OPTIONS) {
            cells.put(
                JSONObject()
                    .put("text", if (value == rate) "✓$name" else name)
                    .put("commit", settingsCommit("rate", value))
            )
        }
        // 音调排
        cells.put(
            JSONObject()
                .put("text", "音调：$pitch")
                .put("commit", "")
                .put("span", 5)
        )
        for ((value, name) in PITCH_OPTIONS) {
            cells.put(
                JSONObject()
                    .put("text", if (value == pitch) "✓$name" else name)
                    .put("commit", settingsCommit("pitch", value))
            )
        }
        // 音色排：只对当前能生效的那条通道给格子——
        //   system → 系统音色（systemVoice）；mtts → 发音人（mttsVoice）。
        // 别的通道摆一串点了没反应的音色格只是噪音：系统音色在 mtts 下不生效，
        // 而 mtts 音色列表要联网拉，面板不该在这里发请求。
        when {
            current == "system" -> {
                cells.put(
                    JSONObject()
                        .put("text", "音色：系统 TTS")
                        .put("commit", "")
                        .put("span", 5)
                )
                val curVoice = PluginHost.settingOf(PLUGIN_ID, "systemVoice", "")
                cells.put(
                    JSONObject()
                        .put("text", if (curVoice.isEmpty()) "✓引擎默认" else "引擎默认")
                        .put("commit", settingsCommit("systemVoice", ""))
                )
                val appCtx = org.fcitx.fcitx5.android.utils.appContext
                // 面板在 Dispatchers.Default 上渲染：listSystemVoices 内部把 TextToSpeech
                // 初始化投回主线程再等，主线程没被占住，所以这里阻塞等待是安全的。
                val voices = runCatching {
                    org.fcitx.fcitx5.android.input.TtsAudioCommit.systemVoicesCached(appCtx)
                }.getOrDefault(emptyList())
                if (voices.isEmpty()) {
                    cells.put(
                        JSONObject()
                            .put("text", "（没读到系统音色，去插件设置页里看）")
                            .put("commit", "")
                            .put("span", 4)
                    )
                } else {
                    for (vn in voices) {
                        // 音色名可能很长（如 zh-cn-x-yyy#male_1-local），格子放不下就截短显示，
                        // 但 commit 里必须是完整名字，否则宿主的 setVoice 找不到这个音色。
                        val shown = if (vn.length > 16) vn.take(15) + "…" else vn
                        cells.put(
                            JSONObject()
                                .put("text", if (vn == curVoice) "✓$shown" else shown)
                                .put("commit", settingsCommit("systemVoice", vn))
                        )
                    }
                }
            }
            current == "mtts" -> {
                val curVoice = PluginHost.settingOf(PLUGIN_ID, "mttsVoice", "")
                cells.put(
                    JSONObject()
                        .put("text", if (curVoice.isEmpty()) "发音人：服务端默认" else "发音人：$curVoice")
                        .put("commit", "")
                        .put("span", 5)
                )
                cells.put(
                    JSONObject()
                        .put("text", if (curVoice.isEmpty()) "✓服务端默认" else "改回服务端默认")
                        .put("commit", settingsCommit("mttsVoice", ""))
                )
                cells.put(
                    JSONObject()
                        .put("text", "发音人列表在设置页拉（要联网）")
                        .put("commit", "")
                        .put("span", 4)
                )
            }
        }
        return JSONObject()
            .put("type", "grid")
            .put("cols", 5)
            .put("cells", cells)
            .toString()
    }

    /** 走宿主通用写设置通道：key 均为 manifest 声明项，白名单必然放行 */
    private fun settingsCommit(key: String, value: String): String =
        SETTINGS_PREFIX + JSONObject()
            .put("set", JSONArray().put(JSONObject().put("key", key).put("value", value)))
            .toString()

    companion object {
        private const val PLUGIN_ID = "tts-voice"
        private const val DEFAULT_ENGINE = "system"
        private const val DEFAULT_RATE = "0.7"
        private const val DEFAULT_PITCH = "1.0"

        /** 语速档位：与 manifest 里 rate 的 options 保持一致 */
        private val RATE_OPTIONS = listOf(
            "0.5" to "很慢", "0.6" to "慢", "0.7" to "较慢", "0.85" to "稍慢",
            "1.0" to "默认", "1.2" to "快", "1.5" to "很快",
        )
        /** 音调档位：与 manifest 里 pitch 的 options 保持一致 */
        private val PITCH_OPTIONS = listOf(
            "0.8" to "低沉", "0.9" to "略低", "1.0" to "默认", "1.1" to "略高", "1.2" to "清亮",
        )

        /** 宿主通用写设置通道前缀（PluginPanelWindow.SETTINGS_PREFIX，转写时按值复制） */
        private const val SETTINGS_PREFIX = "\uE003SETTING\uE003"

        /**
         * manifest 原文。与 1.10 的差异：
         *  - `action` settings → panel（新增快速切换面板，见类注释）
         *  - 新增 `"ui": "frame"`（面板型插件的标准声明，同 tuck-box）
         *  - version 1.10 → 1.11
         * 12 条设置项的 label/hint/defaultValue/options 一个字没动——
         * 完整设置页与面板写设置白名单（settingKeysOf）都依赖它们。
         *
         * ⚠️ 改设置项时记得同步 `plugin-packages/tools/check/check_settings.py`
         * 的 `HOST_CONSUMED['tts-voice']`。
         */
        private val MANIFEST_JSON = """
            {
              "id": "tts-voice",
              "name": "语音参数",
              "version": "1.13",
              "apiVersion": 1,
              "net": {
                "enabled": true,
                "timeoutMs": 15000
              },
              "type": "code",
              "action": "panel",
              "ui": "frame",
              "hooks": [],
              "icon": "record_voice_over",
              "priority": 10,
              "settings": [
                {
                  "key": "ttsEngine",
                  "label": "合成通道",
                  "type": "select",
                  "options": [
                    "system|系统 TTS（手机自带）",
                    "mtts|mtts 服务（HTTP 请求）"
                  ],
                  "defaultValue": "system",
                  "group": "合成通道",
                  "hint": "系统 TTS 用手机自带引擎；mtts 发给你自己填的服务地址；装了声明「语音合成」能力的插件时，它们也会出现在这份列表里，选中即走那个插件——它负责给地址，宿主负责下载与发送。"
                },
                {
                  "key": "mttsUrl",
                  "label": "mtts 服务地址",
                  "type": "text",
                  "defaultValue": "http://127.0.0.1:8080",
                  "group": "mtts 服务",
                  "hint": "填到端口即可，如 http://192.168.1.10:8080 ；宿主会自动补 /api/v1/synthesize。也可以直接贴完整接口地址 http://host:8080/api/v1/synthesize。mtts 与手机同一台机器时用 127.0.0.1。端口是 8080，不是 8000。"
                },
                {
                  "key": "mttsEngine",
                  "label": "引擎代码",
                  "type": "dynamic",
                  "defaultValue": "microsoft",
                  "group": "mtts 服务",
                  "hint": "点开向 mtts 拉取可用引擎列表后点选，不必手背引擎代码。若拉取失败可改「手动填写」。",
                  "optionsFrom": {
                    "url": "{mttsUrl}/api/v1/engines",
                    "headers": {
                      "X-Auth-Token": "{mttsToken}"
                    },
                    "list": "engines",
                    "valueField": "code",
                    "labelField": "name",
                    "labelFallbackField": "code",
                    "timeoutMs": 10000
                  }
                },
                {
                  "key": "mttsVoice",
                  "label": "发音人",
                  "type": "dynamic",
                  "defaultValue": "",
                  "group": "mtts 服务",
                  "hint": "点开向 mtts 拉取当前引擎的发音人列表后点选。留空则服务端取默认。列表为空（部分引擎无音色表）时用手动填写。**mtts 开了鉴权时，下面的「访问 token」必须先填好**，否则这里只会报「未授权」。",
                  "optionsFrom": {
                    "url": "{mttsUrl}/api/v1/voices?engine={mttsEngine}",
                    "headers": {
                      "X-Auth-Token": "{mttsToken}"
                    },
                    "list": "voices",
                    "valueField": "shortName",
                    "labelField": "name",
                    "labelFallbackField": "locale",
                    "timeoutMs": 15000
                  }
                },
                {
                  "key": "mttsToken",
                  "label": "访问 token",
                  "type": "text",
                  "defaultValue": "",
                  "group": "mtts 服务",
                  "hint": "服务端用 --token 或环境变量 MTTS_TOKEN 开了鉴权才需要填，会作为 X-Auth-Token 头发送。没开鉴权留空即可。"
                },
                {
                  "key": "systemVoice",
                  "label": "系统音色",
                  "type": "select",
                  "options": [
                    "|用引擎默认（自动）"
                  ],
                  "defaultValue": "",
                  "group": "合成通道",
                  "hint": "仅系统 TTS 通道生效。点开会向系统 TTS 引擎现拉音色列表，能列出多少个取决于你手机上装的 TTS 引擎与语音包。选「用引擎默认」= 不指定，沿用引擎按语言自动挑的发音人。"
                },
                {
                  "key": "rate",
                  "label": "语速",
                  "type": "select",
                  "options": [
                    "0.5|很慢",
                    "0.6|慢",
                    "0.7|较慢（推荐）",
                    "0.85|稍慢",
                    "1.0|默认",
                    "1.2|快",
                    "1.5|很快"
                  ],
                  "defaultValue": "0.7",
                  "group": "音调语速",
                  "hint": "系统 TTS 直接用作语音速率；mtts 作为 speed 参数（1.0 正常，0.7 较慢）。"
                },
                {
                  "key": "pitch",
                  "label": "音调",
                  "type": "select",
                  "options": [
                    "0.8|低沉",
                    "0.9|略低",
                    "1.0|默认（推荐）",
                    "1.1|略高",
                    "1.2|清亮"
                  ],
                  "defaultValue": "1.0",
                  "group": "音调语速",
                  "hint": "系统 TTS 直接用作音高；mtts 会把比例折算成 Hz 偏移（0.8→-10Hz，1.2→+10Hz）。"
                },
                {
                  "key": "oggExt",
                  "label": "输出为 .ogg 扩展名（伪装语音，内容仍为真实格式）",
                  "type": "switch",
                  "defaultValue": "false",
                  "group": "输出",
                  "hint": "两条通道都生效：合成结果改扩展名为 .ogg、MIME 报 audio/ogg，绕过某些应用对 wav/mp3 的拒收。内容仍是真实格式（系统 TTS 为 wav，mtts 为服务端返回的 mp3/wav），只改了文件名和 MIME——靠文件头识别格式的播放器照常能放，严格校验扩展名的会失败。"
                },
                {
                  "key": "shareFallback",
                  "label": "直插失败时分享兜底",
                  "type": "switch",
                  "defaultValue": "true",
                  "group": "发送",
                  "hint": "直插失败时，自动弹出系统分享面板把音频交出去。关掉则只提示失败，不弹面板。"
                },
                {
                  "key": "clearAfterSend",
                  "label": "发送后清空输入框",
                  "type": "switch",
                  "defaultValue": "false",
                  "group": "发送",
                  "hint": "音频真的发出去了之后，把输入框里被读的那段文字清掉。默认关：那段文字你可能还要再发一遍、或者改几个字再生成第二条，默认清掉很容易让人以为字被吞了。只在直插成功或分享面板弹出后才清，两头都失败时文字会留着给你重试。"
                },
                {
                  "key": "previewText",
                  "label": "试听用的文本",
                  "type": "text",
                  "defaultValue": "这是一段语音试听，用来确认音色和语速。",
                  "group": "试听",
                  "hint": "点下面的「试听」时念的就是这句话。留空则用这句内置示例。想听特定文本（比如你常发的那句话、或一串数字）就填进来——用自己真正要发的内容试听，比听通用示例更有意义。"
                },
                {
                  "key": "preview",
                  "label": "▶ 试听当前音色",
                  "type": "action",
                  "action": "ttsPreview",
                  "group": "试听",
                  "hint": "用上面「试听用的文本」合成一段并立即播放，参数与正式发送完全一致（同一套引擎、发音人、语速、音调、输出格式），所以听到的与实际发出去的一样。播完自动删掉临时文件；连点会打断上一段。"
                }
              ],
              "description": "语音合成参数与通道：面板首屏可一键在系统 TTS、mtts 服务、第三方语音插件三源间切换，快捷调语速音调与音色（系统通道直接列音色、点一下即换）；完整设置（mtts 地址、发音人、token、试听）在插件设置页。参数由宿主 TtsAudioCommit 读取生效。联网用途只有一处：在设置页拉取 mtts 的引擎/发音人列表（读的是你自己填的 mtts 地址，带你自己填的 token），不拉列表就手填也能用。"
            }
        """.trimIndent()

        val DEF = NativePlugins.Definition(MANIFEST_JSON) { m -> TtsVoicePlugin(m) }
    }
}
