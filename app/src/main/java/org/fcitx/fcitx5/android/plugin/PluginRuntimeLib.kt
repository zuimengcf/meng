/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Meng Input Method Contributors
 */
package org.fcitx.fcitx5.android.plugin

/**
 * 插件公共库：在插件脚本**之前**注入的 JS 预置代码。
 *
 * ===== 为什么要有这个东西 =====
 *
 * QJS 沙箱里没有 `require`，也没有任何模块机制。实测 17 个插件共 675 次顶层函数定义，
 * 去重后 634 个名字——意味着几乎每个插件都自带一份完整工具箱，其中 21 组名字
 * 在多个插件里重复出现。最刺眼的是 `weatherPanel`：dreamworks 与 telebox 各抄了一份
 * 完整的天气面板，连带 `weather`/`天气`/`汇率`/`壁纸`/`rate` 五条命令被两边同时声明。
 *
 * 而 CommandRouter 的设计是「重复声明 = 全部作废」，于是那五条命令一个都用不了。
 * 这不是命名习惯问题，是**没有共享手段**逼出来的重复实现。
 *
 * 所以宿主直接注入一份 `meng.*`。插件里写 `meng.ui.grid(3, cells)`，
 * 不必再自己实现 grid 拼装；哪天要改格子结构，改这里一处就全对了。
 *
 * ===== 为什么用 JS 字符串而不是注册原生函数 =====
 *
 * QJS 确实可以让 Kotlin 注册原生函数，但那样每个方法都要过一次 JNI 边界，
 * 而这些工具函数全是纯 JS 逻辑（拼对象、切字符串），在 JS 里实现最快。
 * 唯一的硬要求是：这段代码必须在插件源码之前被 load 进同一个全局作用域——
 * 那正是 [ScriptPlugin.buildSource] 拼装 `__RULES__` 等数据头的位置。
 *
 * ===== 命名约定 =====
 *
 * 全部挂在唯一的全局 `meng` 上，不污染其它全局名。插件若已自带同名函数
 * （如 `function grid(...)`），两者互不影响 —— 我们只提供 `meng.ui.grid`，
 * 从不覆盖插件的顶层名字。这是「纯增量」原则：旧插件一行不改，装上新版宿主
 * 也完全不会因为多出一个全局对象而行为变化。
 */
internal object PluginRuntimeLib {

    /** 注入版本：插件可读 `meng.version` 判断宿主是否支持某个方法 */
    const val VERSION = 1

    /**
     * 预置源码：在插件源码**之前**注入，建立全局 `meng` 库对象。
     *
     * ===== 为什么入口是 meng.invoke 而不是 function meng =====
     *
     * 最初设计让插件导出 `function meng(payload)`，与库同名。这条路走不通，
     * 因为两种声明会互相残杀，且**顺序无法调和**：
     *
     *   - 插件要在**顶层**就能写 `meng.ui.cell(...)` → 库必须在源码前注入；
     *   - 但 `function meng(payload)` 是函数声明，会重新给全局 meng 赋值，
     *     把先前注入的库对象顶掉 → 顶层那几行立刻读不到 meng.ui。
     *
     * 反过来也不行：源码后挂载则顶层用不了库。
     *
     * 所以入口改成**给库对象挂一个属性**：
     *
     *     meng.invoke = function (payload) { ... }
     *
     * 属性赋值不会重新声明 meng，库对象始终是同一个，顶层调用与入口共存。
     * 宿主探测 `typeof meng.invoke === 'function'` 即可判断插件走没走新路径。
     *
     * ===== 其它注意 =====
     *
     *  - 只用 `var`：老 QJS 在同一作用域重复 load 时，`const` 重定义会抛错；
     *  - 内层包 IIFE，中间变量不泄漏；
     *  - 幂等：已存在 meng 时直接返回，不重建，也不冲掉插件挂在它上面的成员。
     */
    val SOURCE: String = """
        var __meng_global__ = (function () {
          'use strict';
          var VERSION = $VERSION;
          var lib = (function () {

            // ===== 文本 =====

            /** 去首尾空白；null/undefined 归一成空串（插件里最常见的崩溃源） */
            function trim(s) {
              return (s === null || s === undefined) ? '' : String(s).replace(/^\s+|\s+$/g, '');
            }

            /** 左侧补位：pad(7, 3) => '007'，pad('7', 3, '0')。用于序号、时间 */
            function pad(n, width, ch) {
              var s = String(n), c = ch || '0';
              while (s.length < (width || 2)) s = c + s;
              return s;
            }

            /**
             * 截断并加省略号：brief('一二三四五六', 3) => '一二三…'
             * 按字符数而非字节数——中文一格一个字，按字节算会截出半个字。
             */
            function brief(s, n, tail) {
              var t = String(s === null || s === undefined ? '' : s);
              var limit = n || 20;
              if (t.length <= limit) return t;
              return t.slice(0, limit) + (tail === undefined ? '…' : tail);
            }

            /**
             * 数字格式化：fmtNum(1234567.891, 2) => '1,234,567.89'
             * 【为什么自己写】各插件里的 fmtNum 对负数、小数位、千分位的处理各不一样，
             * 同一个汇率在两个插件里显示成不同格式，用户会以为数据不对。
             */
            function fmtNum(n, digits) {
              var v = Number(n);
              if (!isFinite(v)) return String(n);
              var d = (digits === undefined || digits === null) ? 2 : digits;
              var fixed = v.toFixed(d);
              var neg = fixed.charAt(0) === '-';
              if (neg) fixed = fixed.slice(1);
              var parts = fixed.split('.');
              parts[0] = parts[0].replace(/\B(?=(\d{3})+(?!\d))/g, ',');
              return (neg ? '-' : '') + parts.join('.');
            }

            // ===== 面板 =====

            /** 一个格子。commit 省略时该格子不可点（纯展示） */
            function cell(text, commit, extra) {
              var c = { text: text === undefined || text === null ? '' : String(text) };
              if (commit !== undefined && commit !== null && commit !== '') c.commit = commit;
              if (extra) for (var k in extra) if (extra.hasOwnProperty(k)) c[k] = extra[k];
              return c;
            }

            /**
             * 纯文字行。带 commit 时可点。
             * 【为什么需要】单条提示 + 一个动作的面板，画成 grid 会显得像按钮阵列，
             * 用户会犹豫「点它会不会干别的」。label 更符合「一句话说明」的语感。
             */
            function label(text, commit) {
              var n = { type: 'label', text: text === undefined || text === null ? '' : String(text) };
              if (commit) n.commit = commit;
              return n;
            }

            /** 网格节点：cols 会被宿主夹到 1..12，这里先兜一次默认值 */
            function grid(cols, cells) {
              return { type: 'grid', cols: cols || 1, cells: cells || [] };
            }

            /**
             * 图片格子。src 统一成 {kind, value} 一种形状。
             *
             * 【为什么要收口】以前图片有五种载体字段（imageRef / imageData /
             * imageUrl / share / webviewUrl），各自对应一个宿主 commit 前缀。
             * 插件作者要记住「用哪个字段名」，而这五种区别只在数据从哪来。
             * 现在只记 kind：
             *   ref   —— 插件目录里的文件名
             *   data  —— 内联 base64
             *   url   —— 远程地址
             *   share —— 分享意图
             */
            function image(kind, value, height) {
              var src = { kind: kind, value: value };
              var n = { type: 'image', src: src };
              if (height) n.imageHeight = height;
              return n;
            }

            /** 一组标签页。list 形如 [{title:'译文', body:节点}, ...] */
            function tabs(list, activeTitle) {
              var arr = list || [];
              var t = { type: 'tabs', tabs: arr };
              if (activeTitle) t.activeTab = activeTitle;
              else if (arr.length > 0 && arr[0].title) t.activeTab = arr[0].title;
              return t;
            }

            /** 「返回上一层」格子：三个插件各抄了一份，行为完全一样 */
            function back(commit) {
              return cell('← 返回', commit || 'back');
            }

            // ===== 网络 =====

            /**
             * 从 URL 取主机名。hostOf('https://a.b.com/x?y=1') => 'a.b.com'
             * 失败返回空串而不是抛异常——它几乎总用在「显示来源」这种非关键路径上。
             */
            function hostOf(url) {
              var m = /^[a-zA-Z][\w+.-]*:\/\/([^\/?#]+)/.exec(trim(url));
              if (m) return m[1].replace(/^.*@/, '').replace(/:\d+$/, '').toLowerCase();
              return '';
            }

            /**
             * 按序号或匹配器从 ctx.netResponses 取响应。
             *
             * 【为什么要封装】三个插件各自实现了 findResp，且对「未命中」的返回不一：
             * 有的返 null、有的返 undefined、有的返 {}。接下来的 `.body` 就会
             * 「Cannot read property of null」——面板整个白掉。统一返 null，
             * 调用方只需判一次。
             */
            function resp(ctx, matcher) {
              var list = (ctx && ctx.netResponses) || [];
              for (var i = 0; i < list.length; i++) {
                var r = list[i];
                if (typeof matcher === 'number') {
                  if (i === matcher) return r;
                } else if (typeof matcher === 'function') {
                  if (matcher(r, i)) return r;
                } else if (typeof matcher === 'string') {
                  if (r && (r.url === matcher || r.name === matcher)) return r;
                }
              }
              return null;
            }

            /** 安全解析 JSON 响应体；失败返 null（不抛） */
            function json(text) {
              try { return JSON.parse(text); } catch (e) { return null; }
            }

            // ===== 杂项 =====

            /**
             * 按 keys 列表从对象里挑出存在的键。
             * pick({a:1,b:2,c:3}, ['a','c','z']) => {a:1,c:3}
             */
            function pick(obj, keys) {
              var out = {};
              if (!obj || !keys) return out;
              for (var i = 0; i < keys.length; i++) {
                var k = keys[i];
                if (obj[k] !== undefined && obj[k] !== null) out[k] = obj[k];
              }
              return out;
            }

            /**
             * 短随机标识。用于一次性 token / 文件名后缀。
             * 不用 Date.now() 单值：同一毫秒内连调两次会撞号。
             */
            function newTok(len) {
              var n = len || 8, s = '';
              var alphabet = 'abcdefghijklmnopqrstuvwxyz0123456789';
              for (var i = 0; i < n; i++) {
                s += alphabet.charAt(Math.floor(Math.random() * alphabet.length));
              }
              return s + Date.now().toString(36).slice(-4);
            }

            return {
              version: VERSION,
              text: { trim: trim, pad: pad, brief: brief, fmtNum: fmtNum },
              ui: { cell: cell, label: label, grid: grid, image: image, tabs: tabs, back: back },
              net: { hostOf: hostOf, resp: resp, json: json },
              util: { pick: pick, newTok: newTok }
            };
          })();
          return lib;
        })();

        // 幂等挂载：已存在就沿用它，只补齐缺的成员。
        //
        // 【为什么不用 `var meng = ...` 直接建】重复 load（插件重扫、引擎重建）
        // 会走同一份 source。若每次都 `var meng = 新对象`，上一次插件挂在
        // meng 上的东西（比如它自己加的工具函数、或它定义的 meng.invoke）
        // 会在重载时**悄悄消失**——而重载往往发生在用户刚改完设置之后，
        // 于是表现为「改设置就失效」，极难归因。
        //
        // 【为什么必须先写一行 `var meng;`】宿主 load 脚本时带
        // `JS_EVAL_FLAG_STRICT`（见 tools/meng-qjs/.../qjs_jni.c 的 nativeLoad），
        // 而 strict mode 下给**未声明**的变量赋值会抛 ReferenceError。
        // 少了这行声明，下面那句 `meng = __meng_global__` 就是一次「给未声明变量
        // 赋值」，整个 load 直接失败——症状是所有插件的面板一起变成
        // 「面板渲染失败」，因为每个插件的源码前面都要拼这段库。
        //
        // 【为什么是裸 `var meng;` 而不是 `var meng = 新对象`】var 声明在重复
        // load 时不重置已有值（声明幂等、赋值才覆盖），所以它既满足 strict mode
        // 的声明要求，又保住了上面说的「不重建、只补缺」语义。
        var meng;
        if (typeof meng === 'undefined' || meng === null) {
          meng = __meng_global__;
        } else {
          for (var __mk in __meng_global__) {
            if (__meng_global__.hasOwnProperty(__mk) && !meng.hasOwnProperty(__mk)) {
              meng[__mk] = __meng_global__[__mk];
            }
          }
        }

        /**
         * 宿主调用的桥接函数。
         *
         * 【为什么必须有这一层】引擎的 `call(name)` 走的是
         * `JS_GetPropertyStr(global, name)` —— 取全局对象上**该名字的属性**，
         * 不做任何路径解析。所以传 "meng.invoke" 只会去找一个名字里带点的
         * 全局变量，永远返回 undefined。
         *
         * 因此导出成顶层函数 `__meng_dispatch__`，由它转发到 meng.invoke。
         * 插件看不到这个函数，也不需要知道它存在。
         *
         * 参数约定与旧入口一致：第一个参数是 action 之外的「首个实参」
         * （面板是 query、变换是 text），第二个是 ctx JSON 字符串。
         * 这里把两者组装成 payload.action/query/text/ctx，交给 meng.invoke。
         */
        /**
         * 入口探测函数：返回 '1' 表示插件导出了统一入口。
         *
         * 【为什么不能把 typeof 表达式当 call 的名字】引擎的 call(name) 走的是
         * JS_GetPropertyStr(global, name)——name 必须是全局作用域里一个**函数**的
         * 名字。传一段表达式只会去找「名字叫这段表达式的全局变量」，永远 undefined，
         * 于是探测恒为 false，17 个新式插件全部退化回旧路径且无人察觉。
         * 所以探测也得是一个真函数，放在这里。
         *
         * 返回字符串而非布尔：引擎收结果时要求 JS_IsString，返回 true/false 会让
         * call 抛 BAD_RESULT。
         */
        function __meng_probe__() {
          return (meng && typeof meng.invoke === 'function') ? '1' : '0';
        }

        function __meng_dispatch__(firstArg, ctxJson) {
          if (!meng || typeof meng.invoke !== 'function') return null;
          // 【第二个参数可能是对象，也可能是一串 JSON】
          // 引擎 JNI 侧是 JS_ParseJSON(ctx, cbuf, clen)，把 ctx 解析成**对象**再传进来，
          // 所以正常情况拿到的是对象。但只要有人（未来的宿主改动、或测试直接跑脚本）
          // 传字符串进来，对字符串不解析就会把整个 ctx 当字符串用——插件读
          // payload.ctx.settings 全是 undefined，而且 action 会退化成默认值，
          // 表现为「新插件所有设置丢失」。两种输入都接住，成本只有一次 typeof。
          var ctxObj;
          if (ctxJson === null || ctxJson === undefined || ctxJson === '') {
            ctxObj = {};
          } else if (typeof ctxJson === 'object') {
            ctxObj = ctxJson;
          } else {
            try { ctxObj = JSON.parse(String(ctxJson)); } catch (e) { ctxObj = {}; }
            if (!ctxObj || typeof ctxObj !== 'object') ctxObj = {};
          }
          var act = (typeof ctxObj.__action__ === 'string' && ctxObj.__action__) ? ctxObj.__action__ : 'panel';
          // 把 __action__ 从 ctx 里摘掉再交给插件：它是宿主与 dispatch 之间的
          // 私有约定，不属于插件该看到的 ctx 字段。不摘的话它会出现在
          // ctx 顶层与归类统计里，成为噪音。
          try { delete ctxObj.__action__; } catch (e) {}
          return meng.invoke({
            action: act,
            query: (firstArg === null || firstArg === undefined) ? '' : firstArg,
            text: (firstArg === null || firstArg === undefined) ? '' : firstArg,
            ctx: ctxObj
          });
        }
    """.trimIndent()

}
