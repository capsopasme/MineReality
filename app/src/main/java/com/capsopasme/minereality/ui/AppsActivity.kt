package com.capsopasme.minereality.ui

import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.os.Bundle
import android.widget.Toast
import android.util.LruCache
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.graphics.drawable.toBitmap
import com.capsopasme.minereality.data.Store
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.text.Collator
import java.util.Locale

/**
 * 分应用白名单。
 *
 * 只在离开页面时保存一次：连续勾选多次只触发一次 TUN 重建。
 */
class AppsActivity : ComponentActivity() {

    data class AppEntry(
        val packageName: String,
        val label: String,
        val system: Boolean,
        /** 非空表示共享 UID：勾选一个等于勾选同 UID 的全部应用。 */
        val sharedUserId: String?,
        val info: ApplicationInfo,
    ) {
        /** 系统级共享 UID，勾选会把大量系统组件一起放进 VPN，禁止选择。 */
        val blocked: Boolean get() = sharedUserId in BLOCKED_SHARED_UIDS
    }

    private val selected = mutableStateListOf<String>()
    private var globalProxy by mutableStateOf(false)
    private var initial: Set<String> = emptySet()
    private var initialGlobal = false
    private var chinaDirect = false
    private var apps by mutableStateOf<List<AppEntry>?>(null)
    private lateinit var client: VpnClient

    private val iconCache = object : LruCache<String, Bitmap>(4 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap) = value.byteCount
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        val settings = Store.load(this).settings
        initial = settings.allowedApps
        initialGlobal = settings.globalProxy
        chinaDirect = settings.chinaDirect
        selected.addAll(initial)
        globalProxy = initialGlobal
        client = VpnClient(applicationContext) { }
        setContent {
            AppTheme {
                AppsScreen()
            }
        }
    }

    override fun onStart() {
        super.onStart()
        client.bind()
    }

    override fun onPause() {
        super.onPause()
        save()
    }

    override fun onStop() {
        client.unbind()
        super.onStop()
    }

    private fun save() {
        val installed = apps?.mapTo(HashSet()) { it.packageName }
        // 顺便清理已卸载的应用
        val next = selected.filter { installed == null || it in installed }.toSet()
        if (next == initial && globalProxy == initialGlobal) return
        if (Store.update(this) { it.copy(settings = it.settings.copy(allowedApps = next, globalProxy = globalProxy)) } == null) {
            // 读写配置失败：不更新 initial，下次离开页面会再试
            Toast.makeText(this, "保存失败，请重试", Toast.LENGTH_SHORT).show()
            return
        }
        initial = next
        initialGlobal = globalProxy
        client.reload()
    }

    private suspend fun loadApps(): List<AppEntry> = withContext(Dispatchers.IO) {
        val pm = packageManager
        val collator = Collator.getInstance(Locale.CHINA)
        pm.getInstalledPackages(PackageManager.PackageInfoFlags.of(0))
            .asSequence()
            .filter { it.packageName != packageName }
            .mapNotNull { pkg: PackageInfo ->
                val info = pkg.applicationInfo ?: return@mapNotNull null
                @Suppress("DEPRECATION")
                AppEntry(
                    packageName = pkg.packageName,
                    label = info.loadLabel(pm).toString(),
                    system = info.flags and ApplicationInfo.FLAG_SYSTEM != 0 &&
                        info.flags and ApplicationInfo.FLAG_UPDATED_SYSTEM_APP == 0,
                    sharedUserId = pkg.sharedUserId,
                    info = info,
                )
            }
            .sortedWith(compareBy(collator) { it.label })
            .toList()
    }

    private suspend fun loadIcon(app: AppEntry): Bitmap? {
        iconCache.get(app.packageName)?.let { return it }
        return withContext(Dispatchers.IO) {
            runCatching {
                val px = (40 * resources.displayMetrics.density).toInt()
                app.info.loadIcon(packageManager).toBitmap(px, px).also { iconCache.put(app.packageName, it) }
            }.getOrNull()
        }
    }

    @Composable
    private fun AppsScreen() {
        val p = LocalPalette.current
        val list by produceState<List<AppEntry>?>(initialValue = null) {
            value = loadApps().also { apps = it }
        }
        var query by remember { mutableStateOf("") }
        var showSystem by remember { mutableStateOf(false) }
        var onlySelected by remember { mutableStateOf(false) }
        var showHelp by remember { mutableStateOf(false) }
        var confirmClear by remember { mutableStateOf(false) }
        var confirmGlobal by remember { mutableStateOf(false) }

        Page(
            title = "分应用代理",
            onBack = ::finish,
            subtitle = when {
                globalProxy -> "全部应用都走代理"
                selected.isEmpty() -> "还没有选择应用，选了才能连接"
                else -> "已选 ${selected.size} 个 · 其余应用不经过 VPN"
            },
            actions = {
                TextAction("说明") { showHelp = true }
                TextAction("清空", enabled = selected.isNotEmpty() && !globalProxy) { confirmClear = true }
            },
        ) {
            SwitchRow(
                "代理全部应用",
                if (chinaDirect) "国内 IP 直连，其余都从节点访问" else "国内 IP 会被拦截，国内应用大多连不上网",
                globalProxy,
            ) { on ->
                if (on) confirmGlobal = true else globalProxy = false
            }
            if (globalProxy) {
                Hairline(inset = 0.dp)
                return@Page
            }
            FlatField(
                value = query,
                onChange = { query = it },
                placeholder = "搜索应用名或包名",
                modifier = Modifier.fillMaxWidth().padding(start = 20.dp, end = 20.dp, top = 6.dp),
            )
            Row(
                Modifier.padding(start = 20.dp, end = 20.dp, top = 10.dp, bottom = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Pill("只看已选", onlySelected) { onlySelected = !onlySelected }
                Pill("系统应用", showSystem) { showSystem = !showSystem }
            }
            val all = list
            if (all == null) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator(color = p.text3, strokeWidth = 2.dp, modifier = Modifier.size(28.dp))
                }
                return@Page
            }
            val q = query.trim().lowercase()
            val chosen = selected.toSet()
            val visible = all.asSequence()
                .filter { !onlySelected || it.packageName in chosen }
                .filter { showSystem || !it.system || it.packageName in chosen }
                .filter { q.isEmpty() || it.label.lowercase().contains(q) || it.packageName.contains(q, ignoreCase = true) }
                // 已选的排在前面
                .sortedByDescending { it.packageName in chosen }
                .toList()
            Hairline(inset = 0.dp)
            LazyColumn(Modifier.fillMaxSize(), contentPadding = WindowInsets.navigationBars.asPaddingValues()) {
                items(visible, key = { it.packageName }) { app ->
                    AppRow(app, app.packageName in chosen) { checked ->
                        if (checked) {
                            if (app.packageName !in selected) selected.add(app.packageName)
                        } else {
                            selected.remove(app.packageName)
                        }
                    }
                }
                if (visible.isEmpty()) {
                    item {
                        Text(
                            "没有匹配的应用",
                            style = Type.caption,
                            color = p.text3,
                            textAlign = TextAlign.Center,
                            modifier = Modifier.fillMaxWidth().padding(top = 48.dp),
                        )
                    }
                }
            }
        }

        if (confirmClear) {
            FlatDialog(
                title = "清空已选应用",
                onDismiss = { confirmClear = false },
                confirm = "清空",
                destructive = true,
                onConfirm = {
                    selected.clear()
                    confirmClear = false
                },
            ) {
                Text("取消全部 ${selected.size} 个应用。没有选择应用时不能连接，正在连接的 VPN 会断开。", style = Type.body, color = p.text2)
            }
        }

        if (confirmGlobal) {
            FlatDialog(
                title = "代理全部应用",
                onDismiss = { confirmGlobal = false },
                confirm = "仍要打开",
                destructive = true,
                onConfirm = {
                    globalProxy = true
                    confirmGlobal = false
                },
            ) {
                val effect = if (chinaDirect) {
                    "手机上所有应用都走代理：国内 IP 直连，其余从节点的境外 IP 访问。银行、支付等应用用到境外线路时，可能触发风控。"
                } else {
                    "「国内 IP」现在设为拦截：微信、支付宝、银行等国内应用大多会连不上网。需要的话，先到「设置」里改成直连。"
                }
                Text(
                    "$effect\n\n已勾选的应用会保留，关闭后恢复。",
                    style = Type.body,
                    color = p.text2,
                )
            }
        }

        if (showHelp) {
            FlatDialog(
                title = "分应用代理",
                onDismiss = { showHelp = false },
                confirm = "知道了",
                onConfirm = { showHelp = false },
                dismiss = null,
            ) {
                Text(
                    "只有勾选的应用走代理，其余应用完全不经过 VPN，由系统内核直接分流。\n\n" +
                        "· 已选应用里的国内网站打不开或显示不全是正常的：默认拦截国内 IP，防止流量经节点绕回国内，可在设置里改成直连\n" +
                        "· 双开应用不受影响，需要的话在双开空间里单独处理\n" +
                        "· 系统下载管理器需单独勾选（与媒体存储共用 UID，会一起走代理；勾选后国内的下载也会被拦截）\n" +
                        "· 需要 Google 推送请勾选 Google Play 服务\n" +
                        "· 系统共享 UID 的组件不可选择",
                    style = Type.caption,
                    color = p.text2,
                )
            }
        }
    }

    @Composable
    private fun AppRow(app: AppEntry, checked: Boolean, onChange: (Boolean) -> Unit) {
        val p = LocalPalette.current
        val icon by produceState<Bitmap?>(initialValue = iconCache.get(app.packageName), app.packageName) {
            if (value == null) value = loadIcon(app)
        }
        val enabled = !app.blocked
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(enabled = enabled, role = Role.Checkbox) { onChange(!checked) }
                .padding(horizontal = 20.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(Modifier.size(38.dp)) {
                icon?.let {
                    Image(
                        it.asImageBitmap(),
                        contentDescription = null,
                        modifier = Modifier.size(38.dp),
                        alpha = if (enabled) 1f else 0.4f,
                    )
                }
            }
            Spacer(Modifier.width(14.dp))
            Column(Modifier.weight(1f).padding(end = 12.dp)) {
                Text(
                    app.label,
                    style = Type.body,
                    color = if (enabled) p.text else p.text3,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    when {
                        app.blocked -> "系统共享 UID，不可选择"
                        app.sharedUserId != null -> "共享 UID · 同 UID 应用会一起走代理"
                        else -> app.packageName
                    },
                    style = Type.footnote,
                    color = p.text3,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            CheckMark(checked, enabled)
        }
    }

    companion object {
        private val BLOCKED_SHARED_UIDS = setOf(
            "android.uid.system", "android.uid.phone", "android.uid.bluetooth",
            "android.uid.nfc", "android.uid.shell", "android.uid.networkstack",
        )
        // 不屏蔽 android.media：系统下载管理器（com.android.providers.downloads）就在这个共享 UID 里，
        // 用户可能需要它走代理；同 UID 的媒体存储会一起进 VPN，列表里已标注"共享 UID"。
    }
}
