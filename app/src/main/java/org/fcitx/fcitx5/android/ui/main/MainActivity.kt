/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2021-2025 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.ui.main

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.view.ViewGroup
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.graphics.drawable.DrawerArrowDrawable
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updateLayoutParams
import androidx.navigation.NavController
import androidx.navigation.NavDestination.Companion.hasRoute
import androidx.navigation.fragment.NavHostFragment
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch
import org.fcitx.fcitx5.android.BuildConfig
import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.data.prefs.AppPrefs
import org.fcitx.fcitx5.android.databinding.ActivityMainBinding
import org.fcitx.fcitx5.android.ui.main.settings.SettingsRoute
import org.fcitx.fcitx5.android.ui.setup.SetupActivity
import org.fcitx.fcitx5.android.utils.navigateWithAnim
import org.fcitx.fcitx5.android.utils.parcelable
import org.fcitx.fcitx5.android.utils.startActivity
import splitties.dimensions.dp
import splitties.views.topPadding

class MainActivity : AppCompatActivity() {
    private val viewModel: MainViewModel by viewModels()
    private lateinit var navController: NavController

    /** 图片导入选择器（实验性）：输入法插件面板经 PICK_IMAGE 动作拉起本 Activity 代收结果 */
    private val pickImageLauncher = registerForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.GetContent()
    ) { uri ->
        if (uri != null) {
            lifecycleScope.launch {
                val ok = org.fcitx.fcitx5.android.data.clipboard.ClipboardManager
                    .importImageFromUri(uri) != null
                android.widget.Toast.makeText(
                    this@MainActivity,
                    if (ok) "图片已存入剪贴板库，回到识图面板即可使用"
                    else "图片导入失败（不是图片或读取失败）",
                    android.widget.Toast.LENGTH_SHORT
                ).show()
            }
        }
        // 选完（或取消）回到原应用：面板重开后即读到剪贴板库里这张图
        moveTaskToBack(false)
    }

    /**
     * 素材导入选择器：面板经 PICK_ASSET 动作拉起本 Activity 选图，
     * 选中后落进插件目录并把文件名写回指定的那批设置项（logo / 背景图 / 存档槽位）。
     *
     * 与 [pickImageLauncher] 的区别见 PluginPanelWindow.ASSET_PREFIX 注释：
     * 那条走剪贴板库供识图读，这条直接改插件设置，选完即生效。
     *
     * 待写回的 keys / pluginId 存在字段里而不是闭包里——launcher 的回调是本 Activity
     * 生命周期内复用的，不能每次重建闭包。
     */
    private var pendingAssetKeys: List<String> = emptyList()
    private var pendingAssetPlugin: String? = null
    private var pendingAssetName: String = ""

    private val pickAssetLauncher = registerForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.GetContent()
    ) { uri ->
        val keys = pendingAssetKeys
        val pluginId = pendingAssetPlugin
        pendingAssetKeys = emptyList()
        pendingAssetPlugin = null
        if (uri != null && keys.isNotEmpty() && pluginId != null) {
            lifecycleScope.launch {
                // IO 线程落盘：读图 + 写文件可能几 MB，不该占主线程
                val written = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    org.fcitx.fcitx5.android.plugin.PluginHost
                        .importAsset(pluginId, keys, uri, pendingAssetName)
                }
                pendingAssetName = ""
                android.widget.Toast.makeText(
                    this@MainActivity,
                    if (written != null) "已设为 $written，回到面板即可看到"
                    else "导入失败（不是图片或写入失败）",
                    android.widget.Toast.LENGTH_SHORT
                ).show()
            }
        } else {
            pendingAssetName = ""
        }
        // 回到原应用：面板重开后读到新设置值
        moveTaskToBack(false)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val binding = ActivityMainBinding.inflate(layoutInflater)
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { _, windowInsets ->
            val statusBars = windowInsets.getInsets(WindowInsetsCompat.Type.statusBars())
            val navBars = windowInsets.getInsets(WindowInsetsCompat.Type.navigationBars())
            binding.root.updateLayoutParams<ViewGroup.MarginLayoutParams> {
                leftMargin = navBars.left
                rightMargin = navBars.right
            }
            binding.toolbar.topPadding = statusBars.top
            windowInsets
        }
        setContentView(binding.root)
        setSupportActionBar(binding.toolbar)
        // always show toolbar back arrow icon
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        navController = binding.navHostFragment.getFragment<NavHostFragment>().navController
        navController.graph = SettingsRoute.createGraph(navController)
        viewModel.toolbarTitle.observe(this) {
            supportActionBar!!.title = it
        }
        viewModel.toolbarShadow.observe(this) {
            binding.toolbar.elevation = dp(if (it) 4f else 0f)
        }
        navController.addOnDestinationChangedListener { _, dest, _ ->
            dest.label?.let { viewModel.setToolbarTitle(it.toString()) }
            if (dest.hasRoute<SettingsRoute.Theme>()) {
                viewModel.disableToolbarShadow()
            } else {
                viewModel.enableToolbarShadow()
            }
        }
        processIntent(intent)
        checkNotificationPermission()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        processIntent(intent)
    }

    override fun onSupportNavigateUp(): Boolean {
        // prevent navigate up when child fragment has enabled `OnBackPressedCallback`
        if (onBackPressedDispatcher.hasEnabledCallbacks()) {
            onBackPressedDispatcher.onBackPressed()
            return true
        }
        // "minimize" the activity if we can't go back
        return navController.navigateUp() || super.onSupportNavigateUp() || moveTaskToBack(false)
    }

    private fun processIntent(intent: Intent?) {
        val action = intent?.action ?: return
        // 插件面板的图片导入指令：本 Activity 代收选择结果后入库（见 pickImageLauncher）
        if (action == org.fcitx.fcitx5.android.input.picker.PluginPanelWindow.INTENT_PICK_IMAGE) {
            pickImageLauncher.launch("image/*")
            return
        }
        // 插件面板的素材导入指令：选图后落进插件目录并写回设置项（见 pickAssetLauncher）
        if (action == org.fcitx.fcitx5.android.input.picker.PluginPanelWindow.INTENT_PICK_ASSET) {
            val keys = intent.getStringArrayExtra(
                org.fcitx.fcitx5.android.input.picker.PluginPanelWindow.EXTRA_ASSET_KEYS
            )?.filter { it.isNotEmpty() } ?: emptyList()
            val pluginId = intent.getStringExtra(
                org.fcitx.fcitx5.android.input.picker.PluginPanelWindow.EXTRA_ASSET_PLUGIN
            )
            // 跨进程边界拿到的是任意字符串，这里必须再校验一次（面板侧已校验，但 intent 可被伪造）
            if (keys.isNotEmpty() && !pluginId.isNullOrEmpty()) {
                val allowed = org.fcitx.fcitx5.android.plugin.PluginHost.settingKeysOf(pluginId)
                if (keys.all { it in allowed }) {
                    pendingAssetKeys = keys
                    pendingAssetPlugin = pluginId
                    pendingAssetName = intent.getStringExtra(
                        org.fcitx.fcitx5.android.input.picker.PluginPanelWindow.EXTRA_ASSET_NAME
                    ) ?: ""
                    pickAssetLauncher.launch("image/*")
                }
            }
            return
        }
        when (action) {
            Intent.ACTION_MAIN -> if (SetupActivity.shouldShowUp()) {
                startActivity<SetupActivity>()
            }
            Intent.ACTION_VIEW -> intent.data?.let {
                AlertDialog.Builder(this)
                    .setTitle(R.string.pinyin_dict)
                    .setMessage(R.string.whether_import_dict)
                    .setNegativeButton(android.R.string.cancel) { _, _ -> }
                    .setPositiveButton(android.R.string.ok) { _, _ ->
                        navController.popBackStack(SettingsRoute.Index, false)
                        navController.navigateWithAnim(SettingsRoute.PinyinDict(it))
                    }
                    .show()
            }
            Intent.ACTION_RUN -> {
                val route = intent.parcelable<SettingsRoute>(EXTRA_SETTINGS_ROUTE) ?: return
                navController.popBackStack(SettingsRoute.Index, false)
                navController.navigateWithAnim(route)
            }
        }
    }

    private var needNotifications by AppPrefs.getInstance().internal.needNotifications

    private fun checkNotificationPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) {
                needNotifications = true
                return
            }
            // do not ask again if user denied the request
            if (!needNotifications) return
            // always show a dialog to explain why we need notification permission,
            // regardless of `shouldShowRequestPermissionRationale(...)`
            AlertDialog.Builder(this)
                .setIconAttribute(android.R.attr.alertDialogIcon)
                .setTitle(R.string.notification_permission_title)
                .setMessage(R.string.notification_permission_message)
                .setNegativeButton(R.string.i_do_not_need_it) { _, _ ->
                    // do not ask again if user denied the request
                    needNotifications = false
                }
                .setPositiveButton(R.string.grant_permission) { _, _ ->
                    requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 0)
                }
                .show()
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != 0) return
        // do not ask again if user denied the request
        needNotifications = grantResults.getOrNull(0) == PackageManager.PERMISSION_GRANTED
    }

    override fun onStop() {
        // 只在「本次确实用过 fcitx」时才去 save。
        // 以前这里无条件 `viewModel.fcitx.runIfReady { save() }`——而 fcitx 的 getter
        // 会按需 connect，于是每个纯浏览页面（插件列表/主题/关于）在退出时
        // 反而把引擎拉起来跑一次 save + Rime 方案维护，跟「打开时别启动」正好抵消。
        if (viewModel.hasFcitx) {
            viewModel.fcitx.runIfReady {
                save()
            }
        }
        super.onStop()
    }

    companion object {
        const val EXTRA_SETTINGS_ROUTE = "${BuildConfig.APPLICATION_ID}.EXTRA_SETTINGS_ROUTE"
    }

}
