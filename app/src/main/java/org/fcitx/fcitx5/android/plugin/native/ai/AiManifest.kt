/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Meng Input Method Contributors
 */
package org.fcitx.fcitx5.android.plugin.native.ai

/**
 * AI 助手的 manifest 原文（原生版）。
 *
 * 【为什么是“生成”而不是手敲】这 48 个设置项的 key / defaultValue / options 是
 * 用户已存配置的钥匙：写错一个字母，那项设置就“丢”了（宿主按 key 读 SharedPreferences）
 * ——不报错、不提示，表现为“设置里改了不生效”。所以这份 JSON 由原 script 版
 * manifest.json 逐字节转换生成，只改四处：type=code、version=3.0、description、菜单。
 *
 * ⚠️ 不要手改键名；要改走 plugin-packages/src/ai-assistant/plugin/manifest.json（真源仍是它）。
 */
internal const val AiManifestJson: String = """
{
  "id": "ai-assistant",
  "name": "AI 助手",
  "version": "3.1",
  "apiVersion": 5,
  "icon": "smart_toy",
  "priority": 5,
  "type": "code",
  "action": "panel",
  "ui": "frame",
  "hooks": [],
  "net": {
    "enabled": true,
    "timeoutMs": 120000
  },
  "menus": [
    {
      "id": "probe",
      "title": "连通性测试",
      "type": "probe",
      "hint": "按当前配置真实发一次请求，显示实际发往的地址与返回"
    }
  ],
  "settings": [
    {
      "key": "aiProvider",
      "label": "AI 模型提供商",
      "type": "select",
      "defaultValue": "deepseek",
      "group": "① 模型与密钥",
      "hint": "选择服务商；换成「自定义」时必须在下面填完整接口地址。",
      "options": [
        "deepseek|DeepSeek",
        "zhipu|智谱 GLM",
        "doubao|豆包（火山方舟）",
        "moonshot|Kimi",
        "ollama|Ollama（本地/局域网）",
        "openai|OpenAI",
        "claude|Claude（需兼容网关）",
        "gemini|Gemini（需兼容网关）",
        "grok|Grok",
        "mistral|Mistral",
        "groq|Groq",
        "openrouter|OpenRouter",
        "together|Together",
        "custom|自定义（OpenAI 兼容）"
      ]
    },
    {
      "key": "aiUrl",
      "label": "AI 接口地址",
      "type": "text",
      "defaultValue": "",
      "group": "① 模型与密钥",
      "hint": "可只填到 /api/v1，会自动补 /chat/completions。「自定义」与「Ollama」必填；Ollama 要填电脑的局域网 IP。",
      "multiline": false
    },
    {
      "key": "aiKey",
      "label": "AI 密钥（API Key）",
      "type": "text",
      "defaultValue": "",
      "group": "① 模型与密钥",
      "secret": true,
      "hint": "粘贴密钥即可，带不带 Bearer 前缀都行。留空保存 = 清除。Ollama 本地可留空。"
    },
    {
      "key": "aiModel",
      "label": "AI 模型名",
      "type": "dynamic",
      "defaultValue": "",
      "group": "① 模型与密钥",
      "hint": "点开自动拉取该服务的模型列表（OpenAI 兼容 GET {接口地址}/models）。需先把「AI 接口地址」填到 /v1 这一级（内置商也请填，如 https://api.deepseek.com/v1）；拉取失败可退回手动填写。",
      "optionsFrom": {
        "url": "{aiUrl}/models",
        "headers": {
          "Authorization": "Bearer {aiKey}"
        },
        "list": "data",
        "valueField": "id",
        "labelField": "id",
        "timeoutMs": 20000
      }
    },
    {
      "key": "aiMaxTokens",
      "label": "最大回复 token",
      "type": "text",
      "defaultValue": "15000",
      "group": "① 模型与密钥",
      "hint": "回复长度上限。推理型模型建议 3000 以上（思维链会吃掉一部分）；长文润色、政策全文这类任务直接拉到 8000~15000。低于 2000 容易出现「只有思考过程、没有正文」。允许值夹在 2000~15000。"
    },
    {
      "key": "aiProfiles",
      "label": "多配置",
      "type": "profiles",
      "defaultValue": "",
      "group": "② 多配置与托底",
      "hint": "备用配置：主力被限流/余额用尽时自动或手动切过去。每套含提供商、地址、密钥、模型。",
      "fields": [
        {
          "key": "name",
          "label": "名称",
          "type": "text",
          "defaultValue": ""
        },
        {
          "key": "provider",
          "label": "提供商",
          "type": "select",
          "defaultValue": "deepseek",
          "options": [
            "deepseek|DeepSeek",
            "zhipu|智谱 GLM",
            "doubao|豆包",
            "moonshot|Kimi",
            "ollama|Ollama",
            "custom|自定义"
          ]
        },
        {
          "key": "url",
          "label": "接口地址",
          "type": "text",
          "defaultValue": "",
          "hint": "留空用该提供商默认地址"
        },
        {
          "key": "key",
          "label": "API 密钥",
          "type": "secret",
          "defaultValue": ""
        },
        {
          "key": "model",
          "label": "模型名",
          "type": "text",
          "defaultValue": "",
          "hint": "留空用该提供商默认模型"
        }
      ]
    },
    {
      "key": "fallbackSlot",
      "label": "托底配置序号",
      "type": "select",
      "defaultValue": "0",
      "group": "② 多配置与托底",
      "hint": "主动失败时只切到用户指定的这一套，绝不自动顺序往后降。要改托底对象：在面板「托底」里点选。",
      "options": [
        "0|不启用（失败直接报错）",
        "1|第 1 套",
        "2|第 2 套",
        "3|第 3 套",
        "4|第 4 套",
        "5|第 5 套"
      ]
    },
    {
      "key": "useSearch",
      "label": "联网搜索",
      "type": "switch",
      "defaultValue": "false",
      "group": "③ 联网搜索",
      "hint": "开启后模型可以用搜索工具（web_search 搜网页、read_page 读正文），自己决定搜不搜、搜几次。关着则不给搜索工具（时效性问题可能过时），对话仍是智能体，插件工具照常可用。"
    },
    {
      "key": "searchProvider",
      "label": "搜索提供商",
      "type": "select",
      "defaultValue": "anysearch",
      "group": "③ 联网搜索",
      "hint": "AnySearch 免密钥可用（匿名共享额度）。自定义 = 填地址与密钥的 AnySearch 兼容接口（镜像站/自建均可）。SearXNG 必须自己填实例地址。配了搜索池时优先用池。",
      "options": [
        "anysearch|AnySearch（免密钥，默认）",
        "bocha|博查",
        "zhipu|智谱搜索",
        "metaso|秘塔",
        "deepseek|DeepSeek 搜索",
        "searxng|SearXNG（自建）",
        "tavily|Tavily",
        "brave|Brave Search",
        "serper|Serper（Google）",
        "exa|Exa",
        "firecrawl|Firecrawl",
        "jina|Jina 搜索",
        "custom|自定义（AnySearch 兼容）",
        "none|不联网"
      ]
    },
    {
      "key": "searchPool",
      "label": "搜索池",
      "type": "profiles",
      "defaultValue": "",
      "group": "③ 联网搜索",
      "hint": "多家搜索接口分摊额度：主选被限流/额度用尽时，按策略自动换家。每套含提供商、地址、密钥。填了它就不再用上面单选的那家。",
      "fields": [
        {
          "key": "name",
          "label": "名称",
          "type": "text",
          "defaultValue": "",
          "hint": "随便起个名，如「镜像1」"
        },
        {
          "key": "provider",
          "label": "提供商",
          "type": "select",
          "defaultValue": "anysearch",
          "options": [
            "anysearch|AnySearch（免密钥，默认）",
            "bocha|博查",
            "zhipu|智谱搜索",
            "metaso|秘塔",
            "deepseek|DeepSeek 搜索",
            "searxng|SearXNG（自建）",
            "tavily|Tavily",
            "brave|Brave Search",
            "serper|Serper（Google）",
            "exa|Exa",
            "firecrawl|Firecrawl",
            "jina|Jina 搜索",
            "custom|自定义（AnySearch 兼容）",
            "none|不联网"
          ]
        },
        {
          "key": "url",
          "label": "接口地址",
          "type": "text",
          "defaultValue": "",
          "hint": "留空用该提供商默认地址；镜像站填完整端点"
        },
        {
          "key": "key",
          "label": "API 密钥",
          "type": "secret",
          "defaultValue": "",
          "hint": "AnySearch 可留空（匿名额度）"
        }
      ]
    },
    {
      "key": "searchStrategy",
      "label": "搜索池策略",
      "type": "select",
      "options": [
        "random|随机分摊（负载均衡，默认）",
        "order|按顺序（失败换下一家）"
      ],
      "defaultValue": "random",
      "group": "③ 联网搜索",
      "hint": "随机分摊 = 每次随机挑一家，把额度分摊到多家（负载均衡）；按顺序 = 用第一顺位，失败自动换下一家重试一次。只在填了搜索池时生效。"
    },
    {
      "key": "searchKey",
      "label": "搜索密钥",
      "type": "text",
      "defaultValue": "",
      "group": "③ 联网搜索",
      "secret": true,
      "hint": "AnySearch 可留空（匿名额度）；填了则提到独立日额度。SearXNG 一般不需要。"
    },
    {
      "key": "searchUrl",
      "label": "搜索地址",
      "type": "text",
      "defaultValue": "",
      "group": "③ 联网搜索",
      "hint": "仅 SearXNG（自建实例）或想换镜像时填。AnySearch 留空即用 api.anysearch.com。"
    },
    {
      "key": "refineQuery",
      "label": "AI 优化搜索词（已废弃）",
      "type": "switch",
      "defaultValue": "false",
      "group": "③ 联网搜索",
      "hint": "已废弃：旧版是「先改写查询再搜索」的固定管道，现在由模型自己决定搜索词（搜索是工具，不是必经流程），这一项不再影响任何行为。保留只为不丢老配置。"
    },
    {
      "key": "extractContent",
      "label": "抽取网页正文",
      "type": "switch",
      "defaultValue": "true",
      "group": "③ 联网搜索",
      "hint": "搜索后对最相关的一条结果再取一次页面正文（仅 AnySearch 支持）。正文比摘要详细得多，时效性与条件限定类问题更准；代价是多一轮网络请求。输入里带了链接时，跳过搜索直接用同一接口抓那一篇。"
    },
    {
      "key": "mdSyntax",
      "label": "保留 Markdown 语法",
      "type": "switch",
      "defaultValue": "true",
      "group": "④ 回答增强",
      "hint": "关 = 纯文本：自动剥掉 **加粗**、标题、列表符号，适合直接粘进聊天框。"
    },
    {
      "key": "withCitations",
      "label": "联网引用编号",
      "type": "switch",
      "defaultValue": "false",
      "group": "④ 回答增强",
      "hint": "开启后回答里标注 [1][2] 来源编号，结果页多一个「来源」页可核对原始链接。"
    },
    {
      "key": "showTokens",
      "label": "token 计数",
      "type": "switch",
      "defaultValue": "false",
      "group": "④ 回答增强",
      "hint": "结果页显示本次消耗（输入/输出/其中思考）。推理模型的思维链很贵，开这个才看得见花在哪。"
    },
    {
      "key": "aiPriceIn",
      "label": "输入单价（元 / 百万 token）",
      "type": "text",
      "defaultValue": "",
      "group": "④ 回答增强",
      "hint": "API 只返回 token 数、不返回价格，费用需要本地自己算。填该模型的输入单价（如 DeepSeek 缓存未命中 2 元/百万），用量页就能给出金额。留空则只显示 token 不报价——绝不编一个假价格。阶梯价/缓存价/汇率差异会让金额与账单有出入，所以一律标「估算」。"
    },
    {
      "key": "aiPriceOut",
      "label": "输出单价（元 / 百万 token）",
      "type": "text",
      "defaultValue": "",
      "group": "④ 回答增强",
      "hint": "输出单价通常比输入费几倍（如 DeepSeek 输出 8 元/百万）。推理模型的思考 token 也按输出价计，开「token 计数」时会在用量页单列出来。留空则不计算输出部分。"
    },
    {
      "key": "polishStyle",
      "label": "润色风格",
      "type": "select",
      "defaultValue": "通用",
      "group": "⑤ 润色与提示词",
      "hint": "润色功能使用的文风；选「自定义」则用下面的自定义提示词。",
      "options": [
        "通用|通用",
        "正式|正式",
        "商务|商务",
        "口语|口语",
        "文雅|文雅",
        "文艺|文艺",
        "简洁|简洁",
        "营销|营销",
        "学术|学术",
        "custom|自定义"
      ]
    },
    {
      "key": "polishCustomPrompt",
      "label": "自定义润色提示词",
      "type": "text",
      "defaultValue": "",
      "group": "⑤ 润色与提示词",
      "multiline": true,
      "hint": "风格选「自定义」时生效。留空则用内置基础提示词。"
    },
    {
      "key": "chatPrompt",
      "label": "对话提示词",
      "type": "text",
      "defaultValue": "",
      "group": "⑤ 润色与提示词",
      "multiline": true,
      "hint": "对话功能的 system 提示词。留空用内置默认；当前时间与联网状态规则会自动附在前面，不用手写。"
    },
    {
      "key": "dictPrompt",
      "label": "词典提示词",
      "type": "text",
      "defaultValue": "",
      "group": "⑤ 润色与提示词",
      "multiline": true,
      "hint": "词典功能的提示词。要求「只输出释义、不加开场白」，否则上屏会带上客套话。"
    },
    {
      "key": "replyPrompt",
      "label": "回复提示词",
      "type": "text",
      "defaultValue": "",
      "group": "⑤ 润色与提示词",
      "multiline": true,
      "hint": "「回复」功能的角色设定。留空则只用内置的「多段输入说明」规则。"
    },
    {
      "key": "personaDoc",
      "label": "人设（persona.md）",
      "type": "text",
      "defaultValue": "",
      "group": "⑤ 润色与提示词",
      "multiline": true,
      "hint": "留空即不使用。优先读文件：Android/data/<包名>/files/ai-assistant/persona.md，其次 files/plugins/ai-assistant/persona.md（存在且非空就以文件为准，改文件即生效、不用重装）。这里填的内容是「文件不存在」时的兜底；两处都空则用 APK 自带的默认人设。"
    },
    {
      "key": "enhancePrompt",
      "label": "回答增强提示词",
      "type": "text",
      "defaultValue": "",
      "group": "⑤ 润色与提示词",
      "multiline": true,
      "hint": "注入所有功能（对话/词典/回复/润色/识图）的 system 末尾。用来固化个人偏好：「先给结论再解释」「多用具体例子」「只输出列表」「用日文回答」。与「④ 回答增强」的三个格式开关互为两端：那边管格式，这里管内容基调。"
    },
    {
      "key": "clipboardImage",
      "label": "识图读剪贴板图片",
      "type": "switch",
      "defaultValue": "true",
      "group": "⑥ 图片（实验性）",
      "hint": "开=面板打开时读取剪贴板里最新 2 张图片（压缩后发给 AI 识图）。关=不读图，识图功能提示无图。"
    },
    {
      "key": "visionMaxImages",
      "label": "识图张数",
      "type": "select",
      "defaultValue": "2",
      "group": "⑥ 图片（实验性）",
      "hint": "两张图一起发时模型会去对比（找不同、比价很有用），但按张计费、也容易被无关的旧图带偏。只发最新一张更便宜更专注。",
      "options": [
        "2|2 张（可对比，默认）",
        "1|1 张（只发最新）"
      ]
    },
    {
      "key": "visionPrompt",
      "label": "识图提示词",
      "type": "text",
      "defaultValue": "",
      "group": "⑥ 图片（实验性）",
      "multiline": true,
      "hint": "识图功能的 system 提示词。留空用内置「看准细节、看不清就说看不清、不要编造」。想固定输出格式（如只报品牌型号/按表格列出）就写在这里，不用每次在输入框重复。"
    },
    {
      "key": "imageGenProvider",
      "label": "生图提供商",
      "type": "select",
      "defaultValue": "reuse",
      "group": "⑥ 图片（实验性）",
      "hint": "「复用 AI 配置」= 用对话那套的地址与密钥，只把 /chat/completions 换成 /images/generations。生图模型在多数商属于另一条产品线（豆包 seedream、智谱 cogview、硅基 Kolors），需要用对应商。",
      "options": [
        "reuse|复用 AI 配置",
        "zhipu|智谱 CogView",
        "doubao|豆包 Seedream（方舟）",
        "siliconflow|硅基流动",
        "custom|自定义（OpenAI 兼容）"
      ]
    },
    {
      "key": "imageGenUrl",
      "label": "生图接口地址",
      "type": "text",
      "defaultValue": "",
      "group": "⑥ 图片（实验性）",
      "hint": "留空 = 用所选提供商默认端点（复用 AI 配置时由 AI 地址推导）。可只填到 /v1 或 /api/v3，会自动补 /images/generations。",
      "multiline": false
    },
    {
      "key": "imageGenKey",
      "label": "生图 API 密钥",
      "type": "text",
      "defaultValue": "",
      "group": "⑥ 图片（实验性）",
      "secret": true,
      "hint": "留空 = 复用上面的 AI 密钥。只有「对话用 A 家、画图用 B 家」时才需要单独填。"
    },
    {
      "key": "imageGenModel",
      "label": "生图模型名",
      "type": "text",
      "defaultValue": "",
      "group": "⑥ 图片（实验性）",
      "hint": "留空 = 用当前 AI 模型名。生图通常要用专用模型（如 doubao-seedream / cogview / flux）。"
    },
    {
      "key": "imageGenSize",
      "label": "生图尺寸",
      "type": "select",
      "options": [
        "1024x1024|1024×1024　1:1 方形（默认）",
        "768x768|768×768　1:1 小方图（省额度）",
        "1024x1792|1024×1792　9:16 竖屏手机",
        "1792x1024|1792×1024　16:9 横屏",
        "768x1024|768×1024　3:4 竖版",
        "1024x768|1024×768　4:3 横版",
        "1328x1328|1328×1328　智谱常用方图"
      ],
      "defaultValue": "1024x1024",
      "group": "⑥ 图片（实验性）",
      "hint": "按比例选，不用背像素。各家支持的尺寸范围不同，报错优先换回 1024×1024 试。"
    },
    {
      "key": "imageGenN",
      "label": "生图张数",
      "type": "select",
      "options": [
        "1|1 张（默认）",
        "2|2 张",
        "4|4 张（部分商不支持）"
      ],
      "defaultValue": "1",
      "group": "⑥ 图片（实验性）",
      "hint": "一次生成几张。按张计费，不支持多家会报错或只回一张。"
    },
    {
      "key": "imageGenQuality",
      "label": "画质（quality）",
      "type": "select",
      "options": [
        "unset|不发送（默认，兼容性最好）",
        "standard|standard 标准",
        "hd|hd 高清（更贵）"
      ],
      "defaultValue": "unset",
      "group": "⑥ 图片（实验性）",
      "hint": "OpenAI 系（含部分网关）认这个字段；豆包、智谱不认，选「不发送」即可。"
    },
    {
      "key": "imageGenStyle",
      "label": "风格（style）",
      "type": "select",
      "options": [
        "unset|不发送（默认）",
        "vivid|vivid 鲜艳",
        "natural|natural 自然"
      ],
      "defaultValue": "unset",
      "group": "⑥ 图片（实验性）",
      "hint": "仅部分商支持 style（如 OpenAI 的 vivid/natural）。"
    },
    {
      "key": "imageGenWatermark",
      "label": "水印（watermark）",
      "type": "select",
      "options": [
        "unset|不发送（默认）",
        "false|关（不要水印）",
        "true|开（带水印）"
      ],
      "defaultValue": "unset",
      "group": "⑥ 图片（实验性）",
      "hint": "只有部分商支持：智谱、豆包认这个字段。选了就会真的写进请求体。"
    },
    {
      "key": "imageGenPromptExtend",
      "label": "提示词扩写（prompt_extend）",
      "type": "select",
      "options": [
        "unset|不发送（默认）",
        "false|关（严格按我写的画）",
        "true|开（让模型帮你补全描述）"
      ],
      "defaultValue": "unset",
      "group": "⑥ 图片（实验性）",
      "hint": "智谱、豆包支持的参数。开 = 模型自动把短提示词扩展成详细描述，画面更丰富但可能跑题。"
    },
    {
      "key": "imageGenSeed",
      "label": "随机种子（seed）",
      "type": "text",
      "defaultValue": "",
      "group": "⑥ 图片（实验性）",
      "hint": "留空 = 每次都不一样。填同一个数字（如 12345）+ 同一提示词 = 可复现同一张图。只能填数字。"
    },
    {
      "key": "imageGenOptimizePrompt",
      "label": "生图前用 AI 优化提示词",
      "type": "select",
      "options": [
        "on|开（默认，先把一句话补成画面描述）",
        "off|关（原样发给生图模型）"
      ],
      "defaultValue": "on",
      "group": "⑥ 图片（实验性）",
      "hint": "开：先让对话模型把一句话补成可见的画面描述（主体外观、环境、构图、光线、色调），再交给生图模型。超过 80 字的详细提示词自动跳过，不会被改写。优化失败一律回落原文，不会因此画不出图。注意这一步会多消耗一次对话额度。"
    },
    {
      "key": "clearAfterGen",
      "label": "生图成功后清空输入框",
      "type": "switch",
      "defaultValue": "false",
      "group": "⑥ 图片（实验性）",
      "hint": "生图真的拿到图之后，把输入框里那句提示词清掉。默认关：生图多半要反复微调同一句话，一次不满意改两个词再来，清空了得重新打一遍反而更麻烦。想“生成完就腾地方”再打开。只在拿到图时清——网络失败、HTTP 报错、只回链接的情况都不清，那句提示词留着给你重试。"
    },
    {
      "key": "imageGenNegative",
      "label": "反向提示词（negative_prompt）",
      "type": "text",
      "defaultValue": "",
      "group": "⑥ 图片（实验性）",
      "multiline": true,
      "hint": "不想出现的东西，如「模糊、多手指、文字」。留空 = 不发送这个字段（部分商不支持）。"
    },
    {
      "key": "imageGenSizeCustom",
      "label": "旧版自定义尺寸",
      "type": "text",
      "defaultValue": "",
      "group": "⑥ 图片（实验性）",
      "hint": "已弃用，不要填。只为升级用户保留原有配置，新配置请直接用上面的「生图尺寸」。"
    },
    {
      "key": "imageGenExtra",
      "label": "旧版额外参数（已弃用）",
      "type": "text",
      "defaultValue": "",
      "group": "⑥ 图片（实验性）",
      "multiline": true,
      "hint": "已弃用，不要填。只为升级用户保留原有参数；新配置请用上面的画质/风格/水印/种子/反向提示词。旧值仍会并入请求体并覆盖同名字段。"
    },
    {
      "key": "historyLimit",
      "label": "历史记录留存条数",
      "type": "select",
      "defaultValue": "100",
      "group": "⑦ 历史记录",
      "hint": "每次拿到 AI 回答自动存一条（问题/回答/模型/功能/时间）。存进插件目录 store.json，随插件升级不丢。0=关闭留存；上限只影响自动留存，查看历史时不受限。",
      "options": [
        "0|关闭（不存）",
        "20|最近 20 条",
        "50|最近 50 条",
        "100|最近 100 条（默认）",
        "200|最近 200 条",
        "500|最近 500 条"
      ]
    },
    {
      "key": "kwSS",
      "label": "关键词「ss 」直接搜索",
      "type": "switch",
      "defaultValue": "true",
      "group": "⑧ 关键词前缀",
      "hint": "开：输入框以「ss 内容」开头（ss 后面跟一个空格）直接联网搜索，无视「联网搜索」开关。关：ss 当普通文字，一切照旧走首屏。"
    },
    {
      "key": "kwAI",
      "label": "关键词「ai 」直接问 AI",
      "type": "switch",
      "defaultValue": "true",
      "group": "⑧ 关键词前缀",
      "hint": "开：输入框以「ai 内容」开头直接问模型，强制不联网。关：ai 当普通文字，不再触发。"
    },
    {
      "key": "agentMaxRounds",
      "label": "智能体最大推理轮次",
      "type": "select",
      "defaultValue": "12",
      "group": "⑨ 智能体",
      "hint": "模型自主调工具（联网搜索/网页抓取/插件工具）直到给出答案的轮次上限。越高越能深入检索，但一次提问的请求数与费用也越高；超过上限会以已有结果收尾。",
      "options": [
        "6|6 轮（省请求）",
        "8|8 轮（均衡）",
        "12|12 轮（默认，可深入检索）"
      ]
    },
    {
      "key": "agentTools",
      "label": "智能体允许调工具",
      "type": "switch",
      "defaultValue": "true",
      "group": "⑨ 智能体",
      "hint": "开＝模型可自主调用插件工具（call_plugin），联网搜索工具（web_search / read_page）另由「联网搜索」开关单独控制。关＝模型不做任何工具调用，只用自身知识回答（与联网开关无关）。"
    },
    {
      "key": "agentRetry",
      "label": "失败自动重试一次",
      "type": "switch",
      "defaultValue": "true",
      "group": "⑨ 智能体",
      "hint": "开：模型报错且一个字没答出来时，自动重跑一轮智能体（只重一次，两次都失败才报错）。网络闪断、限流瞬时故障常能靠这一次救回；成功重试会在检索页注明。"
    },
    {
      "key": "memSession",
      "label": "会话记忆",
      "type": "switch",
      "defaultValue": "true",
      "group": "⑩ 记忆（实验性）",
      "hint": "开：同一功能关面板再开，模型记得上一轮聊过什么。存 session.json（插件目录），随升级不丢；超过 16 条自动把最旧的一批压缩成摘要（用模型总结），避免上下文烧光。"
    },
    {
      "key": "memLong",
      "label": "长期事实记忆",
      "type": "switch",
      "defaultValue": "true",
      "group": "⑩ 记忆（实验性）",
      "hint": "开：从对话里沉淀用户偏好/事实（如「喜欢日文歌」），下次问相关话题时作为关于用户的信息注入 system。存 memory.json；只记短问短答（≤60 字问、≤200 字答），宁少勿错。"
    }
  ],
  "description": "AI 助手（原生智能体版）：对话/词典/回复/润色/识图/生图，全部由宿主 Kotlin 实现。对话功能升级为多轮智能体——模型可自主调用联网搜索与网页抓取工具，循环直到给出答案。新增「⑨ 智能体」设置分组（最大推理轮次 6/8/12、允许调工具开关）。识图改读图片剪贴板（clip-images 插件），与系统复制图/导入图/分享图同源。保留原插件的全部设置项，升级后配置不丢。"
}
"""
