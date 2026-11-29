package com.capsopasme.minereality.ui

import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.os.Bundle
import android.util.LruCache
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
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
    private var initial: Set<String> = emptySet()
    private var apps by mutableStateOf<List<AppEntry>?>(null)
    private lateinit var client: VpnClient

    private val iconCache = object : LruCache<String, Bitmap>(4 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap) = value.byteCount
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        initial = Store.load(this).settings.allowedApps
        selected.addAll(initial)
        client = VpnClient(applicationContext) { _, _ -> }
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
        if (next == initial) return
        Store.update(this) { it.copy(settings = it.settings.copy(allowedApps = next)) }
        initial = next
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

    @OptIn(ExperimentalMaterial3Api::class)
    @Composable
    private fun AppsScreen() {
        val list by produceState<List<AppEntry>?>(initialValue = null) {
            value = loadApps().also { apps = it }
        }
        var query by remember { mutableStateOf("") }
        var showSystem by remember { mutableStateOf(false) }
        var onlySelected by remember { mutableStateOf(false) }

        Scaffold(
            topBar = {
                TopAppBar(
                    title = { Text("分应用代理（已选 ${selected.size}）") },
                    actions = {
                        TextButton(onClick = { selected.clear() }, enabled = selected.isNotEmpty()) { Text("清空") }
                    },
                )
            },
        ) { padding ->
            Column(Modifier.fillMaxSize().padding(padding)) {
                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it },
                    placeholder = { Text("搜索应用名或包名") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                )
                Row(Modifier.padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                    FilterChip(selected = onlySelected, onClick = { onlySelected = !onlySelected }, label = { Text("只看已选") })
                    Spacer(Modifier.width(8.dp))
                    FilterChip(selected = showSystem, onClick = { showSystem = !showSystem }, label = { Text("显示系统应用") })
                }
                Text(
                    "只有勾选的应用走代理，其余应用完全不经过 VPN。双开应用、系统下载管理器" +
                        "（com.android.providers.downloads）需单独处理；需要 Google 推送请勾选 Google Play 服务。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                )
                val all = list
                if (all == null) {
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
                    return@Column
                }
                val q = query.trim().lowercase()
                val chosen = selected.toSet()
                val visible = all.asSequence()
                    .filter { !onlySelected || it.packageName in chosen }
                    .filter { showSystem || !it.system || it.packageName in chosen }
                    .filter { q.isEmpty() || it.label.lowercase().contains(q) || it.packageName.contains(q) }
                    // 已选的排在前面
                    .sortedByDescending { it.packageName in chosen }
                    .toList()
                LazyColumn(Modifier.fillMaxSize()) {
                    items(visible, key = { it.packageName }) { app ->
                        AppRow(app, app.packageName in chosen) { checked ->
                            if (checked) {
                                if (app.packageName !in selected) selected.add(app.packageName)
                            } else {
                                selected.remove(app.packageName)
                            }
                        }
                    }
                }
            }
        }
    }

    @Composable
    private fun AppRow(app: AppEntry, checked: Boolean, onChange: (Boolean) -> Unit) {
        val icon by produceState<Bitmap?>(initialValue = iconCache.get(app.packageName), app.packageName) {
            if (value == null) value = loadIcon(app)
        }
        val enabled = !app.blocked
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(enabled = enabled) { onChange(!checked) }
                .padding(horizontal = 16.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(Modifier.size(40.dp)) {
                icon?.let { Image(it.asImageBitmap(), contentDescription = null, modifier = Modifier.size(40.dp)) }
            }
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(app.label, style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(
                    app.packageName,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                when {
                    app.blocked -> Text(
                        "系统共享 UID，不可选择",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                    app.sharedUserId != null -> Text(
                        "共享 UID：${app.sharedUserId}（同 UID 应用会一起走代理）",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.tertiary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            Checkbox(checked = checked, onCheckedChange = if (enabled) onChange else null, enabled = enabled)
        }
    }

    companion object {
        private val BLOCKED_SHARED_UIDS = setOf(
            "android.uid.system", "android.uid.phone", "android.uid.bluetooth",
            "android.uid.nfc", "android.uid.shell", "android.media", "android.uid.networkstack",
        )
    }
}
