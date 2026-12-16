/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Meng Input Method Contributors
 */
package org.fcitx.fcitx5.android.plugin.native

import org.fcitx.fcitx5.android.plugin.PluginManifest

/**
 * 语音参数（原生版）。
 *
 * ## 原插件
 *
 * id `tts-voice`，《语音参数》v1.10，`action=settings`，`hooks=[]`。
 * 转写后 id / name / version / 图标 / 优先级 / 设置项全部照旧，
 * manifest 只把 `type` 从 `"script"` 改成 `"code"`。
 *
 * ## 它为什么值得内置（也是三个里最没争议的一个）
 *
 * 原插件**没有一个字符是逻辑**：`plugin.js` 全文只有注释，因为宿主
 * `MengPackage` 对 `type=script` 的包强制要求 `plugin.js` 非空，它只能放一段
 * 说明文字进去凑数。所有行为都在宿主侧——
 * `TtsAudioCommit` 与 `MttsTtsClient` 直接 `PluginHost.settingOf("tts-voice", …)`
 * 读这 12 个键，`PluginSettingPrefs.runAction` 直接处理 `preview` 这个 action 项。
 *
 * 换句话说：**宿主早就把它当成自己的配置面板在用，只是还挂着「插件」的壳**。
 * 内置后删掉的是 QuickJS 加载、脚本文件校验、以及一次纯为凑非空而存在的文件读取。
 *
 * ## 为什么这里没有 renderPanel / onPaste
 *
 * `action=settings` 的插件永远进不到面板路径：`PluginHost.panelModelOf` 先判
 * `plugin is NativePanelHook`，再判 `plugin is ScriptPlugin`，两者都不是就返回 null。
 * 也不会进粘贴管线（`hooks=[]`）。所以这个类只需要承载 manifest。
 *
 * 这正是「它本来就该是宿主配置」的又一个证据：作为插件，它连一个 hook 都没有。
 */
class TtsVoicePlugin(
    override val manifest: PluginManifest,
) : NativePlugin {

    companion object {
        /**
         * manifest 原文。对照 `plugin-packages/src/tts-voice/plugin/manifest.json`：
         * 除了 `type` 从 script 改成 code，其余字段（含 12 条设置项的 label/hint/
         * defaultValue/options）一个字都没动。
         *
         * 【为什么整段照抄 JSON 而不在 Kotlin 里构造】见 [NativePlugins.Definition]：
         * 原生插件的 manifest 和 .meng 包里那份走**同一个解析器**。一旦这里改用
         * data class 直接构造，两条路径就会分叉——插件加字段时外部能读到、内置读不到。
         *
         * ⚠️ 改这里时记得同步 `plugin-packages/tools/check/check_settings.py` 的
         * `HOST_CONSUMED['tts-voice']`：那 12 个键全部由宿主直读，插件脚本不参与校验。
         */
        private val MANIFEST_JSON = """
            {
              "id": "tts-voice",
              "name": "语音参数",
              "version": "1.10",
              "apiVersion": 1,
              "net": {
                "enabled": true,
                "timeoutMs": 15000
              },
              "type": "code",
              "action": "settings",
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
                  "hint": "选「mtts 服务」后，输入框文字会发给下面的 mtts 地址合成，再把音频直插输入框。选系统 TTS 则用手机自带语音引擎，下面的 mtts 设置全部忽略。"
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
              "description": "语音合成参数与通道：可选系统 TTS 或 mtts 服务（HTTP 合成），并设置语速、音调、发音人、输出格式与发送兜底。参数由宿主 TtsAudioCommit 读取生效。联网用途只有一处：在设置页拉取 mtts 的引擎/发音人列表（读的是你自己填的 mtts 地址，带你自己填的 token），不拉列表就手填也能用。"
            }
        """.trimIndent()

        val DEF = NativePlugins.Definition(MANIFEST_JSON) { m -> TtsVoicePlugin(m) }
    }
}
