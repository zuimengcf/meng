/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Meng Input Method Contributors
 */
package org.fcitx.fcitx5.android.input.enhance

import org.fcitx.fcitx5.android.data.theme.EnhanceAnim
import org.fcitx.fcitx5.android.data.theme.EnhanceInteract
import org.fcitx.fcitx5.android.data.theme.Theme
import org.fcitx.fcitx5.android.data.theme.ThemeEnhance
import kotlinx.coroutines.launch
import org.fcitx.fcitx5.android.input.keysound.SfxSynth
import timber.log.Timber
import java.io.File

/**
 * 增强处理器总闸：把当前主题的 `enhance` 块翻译成三件处理器各自的「装/卸」。
 *
 * ## 三个功能、三个入口、各自独立开关、默认关闭
 *
 * `enhance` 里的三件（sfx / anim / interact）是**主题的内容**，所以各自的开关在
 * 主题设置页：`ThemePrefs.enhanceSfx / enhanceAnim / enhanceInteract`，默认全关。
 * 主题带了增强包只是「提供」——用户点开才启用；不给一个装上主题就自己动起来的东西。
 *
 * 三者互不干扰：只开 sfx 不显示桌宠，只开 interact 不播 anim 层。
 *
 * ## 为什么要这一层
 *
 * 三个处理器各有自己的状态与资源（声效的 SoundPool、桌宠的 manifest/台词/成长、
 * 动画的帧表），但**谁该被装上去**只有一个判断依据：当前主题的 `enhance` 里有没有
 * 那一件 + 用户有没有点开那个开关。
 * 三处判断若各写一份，换主题时一定会漏掉某一件（「换了主题声效还在响」这种）。
 * 所以统一在这里推：主题变 → [onTheme] → 三件逐个同步。
 *
 * ## 缺键 = 不提供
 *
 * `enhance == null` / 某子块为 null / `enabled == false` 都按「不装」处理。
 * 这正是主题包那边的约定：不带就是不用。
 */
object EnhanceHost {

    /** 当前装着的主题名（用于判断「同一个主题重进要不要重装」） */
    private var currentTheme: String? = null
    private var currentInteractOn: Boolean = false

    /**
     * 三个增强开关的当前值（一次性从 ThemePrefs 读）。
     *
     * 【为什么集中读】`onTheme` 的三个参数到处传容易写反顺序（sfx / anim / interact
     * 三个都是 Boolean）。这里定义成 data class，读一次、传一个对象，谁也不会串。
     */
    data class Toggles(
        val sfx: Boolean = false,
        val anim: Boolean = false,
        val interact: Boolean = false,
        /** 增强动画是否循环播放（用户设置，默认不循环） */
        val animLoop: Boolean = false,
    ) {
        companion object {
            /** 从主题设置页的 prefs 读开关（默认全关） */
            fun read(): Toggles {
                val p = org.fcitx.fcitx5.android.data.theme.ThemeManager.prefs
                return runCatching {
                    Toggles(
                        sfx = p.enhanceSfx.getValue(),
                        anim = p.enhanceAnim.getValue(),
                        interact = p.enhanceInteract.getValue(),
                        animLoop = p.enhanceAnimLoop.getValue(),
                    )
                }.getOrDefault(Toggles())
            }
        }
    }

    /**
     * 主题变化时调（键盘弹起 / 换主题都会走）。
     *
     * @param toggles 三个开关的当前值（见 [Toggles.read]）
     */
    fun onTheme(theme: Theme, toggles: Toggles) {
        val custom = theme as? Theme.Custom
        val enhance = custom?.enhance
        val files = custom?.enhanceFiles.orEmpty()
        enhanceSfx(theme.name, enhance, files, toggles.sfx)
        enhanceAnim(theme.name, enhance?.anim, files, toggles.anim, toggles.animLoop)
        enhancePet(theme.name, enhance?.interact, files, toggles.interact)
    }

    /** 只给主题的入口：自己读一遍三个开关 */
    fun onTheme(theme: Theme) = onTheme(theme, Toggles.read())

    // ── sfx ──

    private var sfxSig: String? = null

    private fun enhanceSfx(
        themeName: String,
        enhance: ThemeEnhance?,
        files: Map<String, String>,
        sfxOn: Boolean,
    ) {
        val sfx = enhance?.sfx
        // 门控：开关关 / 主题没配 / 配了但既无采样也无合成配方 → 一律不装
        val noSfx = sfx == null || !sfx.enabled || (sfx.files.isEmpty() && sfx.synth == null)
        if (!sfxOn || noSfx) {
            if (sfxSig != null) {
                EnhanceSfxBridge.detach()
                sfxSig = null
            }
            return
        }
        // 合成模式优先：配方随包，端上现场渲染四动作 PCM
        val synth = sfx.synth
        if (synth != null) {
            val sig = "$themeName|synth|${sfx.minIntervalMs}|" + synth.hashCode()
            if (sig != sfxSig) {
                sfxSig = sig
                runCatching {
                    kotlinx.coroutines.MainScope().launch {
                        val set = SfxSynth.renderSet(synth)
                        if (set != null) EnhanceSfxBridge.attachSynth(set, sfx.minIntervalMs)
                        else Timber.w("enhance: sfx synth render failed for %s", themeName)
                    }
                }.onFailure { Timber.w(it, "enhance: sfx synth launch failed") }
            }
            return
        }
        // 动作名 → 绝对路径（enhanceFiles 是文件名 → 绝对路径）
        val resolved = LinkedHashMap<String, String>()
        for ((action, name) in sfx.files) {
            val path = files[name] ?: continue
            if (File(path).isFile) resolved[action] = path
        }
        if (resolved.isEmpty()) {
            if (sfxSig != null) {
                EnhanceSfxBridge.detach()
                sfxSig = null
            }
            return
        }
        val sig = "$themeName|${sfx.minIntervalMs}|" +
            resolved.entries.sortedBy { it.key }.joinToString(",") { "${it.key}=${it.value}" }
        if (sig == sfxSig) return
        sfxSig = sig
        runCatching {
            EnhanceSfxBridge.attach(
                org.fcitx.fcitx5.android.utils.appContext,
                resolved,
                sfx.minIntervalMs,
            )
        }.onFailure { Timber.w(it, "enhance: sfx attach failed") }
    }

    // ── anim（独立动画层） ──

    private var animSig: String? = null

    /**
     * 装 `anim` 件：主题自带的一张图集 + 一份帧表，在键盘上循环播。
     *
     * 【与桌宠里的帧动画的区别】桌宠的帧动画属于 `interact`（有动作表、状态机、
     * 可被打断、优先级），由 [EnhancePet] 自己管；`anim` 是**纯展示层**——
     * 只播一个循环动画（manifest 的默认动作 = pri 最低那条），不响应输入、不跑状态机。
     * 两者共用同一套「图集 + 帧表」格式和 [EnhanceFrames.Player]，但不共用状态。
     */
    private fun enhanceAnim(
        themeName: String,
        anim: EnhanceAnim?,
        files: Map<String, String>,
        animOn: Boolean,
        animLoop: Boolean,
    ) {
        if (!animOn || anim == null || !anim.enabled) {
            if (animSig != null) {
                EnhanceAnimLayer.detach()
                animSig = null
            }
            return
        }
        val manifestPath = files[anim.manifest]
        val manifestText = manifestPath?.let { runCatching { File(it).readText() }.getOrNull() }
        val manifest = manifestText?.let { EnhanceFrames.parseManifest(it) }
        if (manifest == null || manifest.animations.isEmpty()) {
            if (animSig != null) {
                EnhanceAnimLayer.detach()
                animSig = null
            }
            Timber.w("enhance: anim manifest unusable (theme=%s)", themeName)
            return
        }
        // 图集：manifest.imagePath 优先，否则包里第一个 webp
        val atlasName = anim.atlas.ifEmpty { manifest.imagePath }
        val atlasPath = files[atlasName]
            ?: files.entries.firstOrNull { it.key.endsWith(".webp") }?.value
        if (atlasPath == null || !File(atlasPath).isFile) {
            if (animSig != null) {
                EnhanceAnimLayer.detach()
                animSig = null
            }
            Timber.w("enhance: anim atlas missing (theme=%s)", themeName)
            return
        }
        // sig 里带上循环开关：拨了开关要重新 attach 才会换 loop 值（View 那侧
// 每次取播放器也会再同步一次，双保险）。
        val sig = "$themeName|$atlasPath|$manifestPath|${anim.interpolate}|${anim.kind}|${anim.scale}|$animLoop"
        if (sig == animSig) return
        animSig = sig
        runCatching {
            EnhanceAnimLayer.attach(
                EnhanceAnimLayer.Config(
                    manifest = manifest,
                    atlasPath = atlasPath,
                    kind = anim.kind,
                    interpolate = anim.interpolate,
                    scale = anim.scale,
                    loop = animLoop,
                )
            )
        }.onFailure { Timber.w(it, "enhance: anim attach failed") }
    }

    // ── interact（桌宠） ──

    private fun enhancePet(
        themeName: String,
        it: EnhanceInteract?,
        files: Map<String, String>,
        interactOn: Boolean,
    ) {
        // 门控：互动开关关 → 一律不装
        if (!interactOn || it == null || !it.enabled || it.kind != "pet") {
            if (currentInteractOn) detachPet()
            return
        }
        // 同一主题已经装着：键盘每弹一次都会走到这里，绝不能重装
        //（重装会 reset 掉心情/好感，等于每次弹键盘桌宠都「失忆」）
        if (currentInteractOn && currentTheme == themeName) return
        val manifestPath = files[it.manifest]
        val manifestText = manifestPath?.let { runCatching { File(it).readText() }.getOrNull() }
        val manifest = manifestText?.let { EnhanceFrames.parseManifest(it) }
        if (manifest == null || manifest.animations.isEmpty()) {
            if (currentInteractOn) detachPet()
            Timber.w("enhance: interact manifest unusable (theme=%s)", themeName)
            return
        }
        val speechText = files[it.speech]?.let { runCatching { File(it).readText() }.getOrNull() }
        val growthText = files[it.growth]?.let { runCatching { File(it).readText() }.getOrNull() }
        val cfg = EnhancePet.Config(
            manifest = manifest,
            speech = EnhanceSpeech.parse(speechText),
            growth = EnhanceGrowth.parseConfig(growthText),
            personalities = it.personalities,
            anchor = it.anchor,
            scale = it.scale,
            interpolate = it.interpolate,
        )
        currentInteractOn = true
        currentTheme = themeName
        runCatching { EnhancePet.attach(cfg) }
            .onFailure { Timber.w(it, "enhance: pet attach failed") }
        // 互动背景：包带了 backgrounds 才能换（「有什么用什么」，没带就整块不出现）
        runCatching { EnhanceBackdrop.install(themeName, it.backgrounds, files) }
            .onFailure { Timber.w(it, "enhance: backdrop install failed") }
    }

    private fun detachPet() {
        currentInteractOn = false
        currentTheme = null
        runCatching { EnhancePet.detach() }.onFailure { Timber.w(it, "enhance: pet detach failed") }
        // 桌宠走了，临时背景也得还回去（否则键盘会留着一张没有主人的底图）
        runCatching { EnhanceBackdrop.detach() }.onFailure { Timber.w(it, "enhance: backdrop detach failed") }
    }

    /** 三个开关变了（设置页里拨动）→ 立刻按新值同步，不用重弹键盘 */
    fun onTogglesChanged(theme: Theme) {
        onTheme(theme, Toggles.read())
    }

    /**
     * 卸载全部三件（混搭/主题预览页的模拟模式退出时用）。
     *
     * 【为什么单独给一个】预览页用「三件强制开」的模拟模式挂载了增强单例，
     * 离开时若直接调 [onTheme] 会被 sig 去重挡住（sig 与预览挂载时相同），
     * 恢复不了真实主题的真实开关状态。所以先把 sig 全部清掉再让调用方重建。
     */
    fun detachAll() {
        if (sfxSig != null) {
            runCatching { EnhanceSfxBridge.detach() }
                .onFailure { Timber.w(it, "enhance: sfx detach failed") }
            sfxSig = null
        }
        if (animSig != null) {
            runCatching { EnhanceAnimLayer.detach() }
                .onFailure { Timber.w(it, "enhance: anim detach failed") }
            animSig = null
        }
        if (currentInteractOn) detachPet()
    }
}