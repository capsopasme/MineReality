package com.capsopasme.minereal.ui

import android.content.ClipboardManager
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.capsopasme.minereal.data.Node
import com.capsopasme.minereal.data.Profile
import com.capsopasme.minereal.data.Store
import com.capsopasme.minereal.data.VlessLink
import com.capsopasme.minereal.vpn.BoxFiles

/**
 * 节点管理：点一下选用（已连接时立即切换），长按删除，右上角导入 vless:// 链接。
 */
class NodesActivity : ComponentActivity() {

    private var profile by mutableStateOf(Profile())
    private lateinit var client: VpnClient

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        setRecentsScreenshotEnabled(false) // 节点地址不进最近任务的缩略图，主动截屏不受影响
        profile = Store.load(this)
        // 只用来通知服务重载/断开，本页不显示连接状态
        client = VpnClient(applicationContext) { }
        setContent { AppTheme { NodesScreen() } }
    }

    override fun onStart() {
        super.onStart()
        profile = Store.load(this)
        client.bind()
    }

    override fun onStop() {
        client.unbind()
        super.onStop()
    }

    /*
     * 不按连接状态判断要不要通知服务：刚进入页面时绑定还没完成，拿不到真实状态，
     * 这时切换/删除会被漏掉。服务在没连接时会忽略重载，所以直接发。
     */
    private fun select(node: Node) {
        if (node.id == profile.selected?.id) return
        profile = Store.update(this) { it.copy(selectedId = node.id) } ?: return saveFailed()
        client.reload()
    }

    private fun delete(node: Node) {
        val wasSelected = node.id == profile.selected?.id
        profile = Store.update(this) { p ->
            val rest = p.nodes.filterNot { it.id == node.id }
            p.copy(nodes = rest, selectedId = if (wasSelected) rest.firstOrNull()?.id else p.selectedId)
        } ?: return saveFailed()
        val running = client.serviceRunning()
        if (wasSelected) {
            if (profile.selected != null) {
                client.reload() // 换了节点，服务会重新开始日志
            } else {
                // 节点删光了：服务在运行就断开（没运行时不发，免得顺带解除残留的断网保护）
                client.stopIfRunning()
            }
        }
        // 复制日志时只能按现存节点脱敏：日志里可能还有被删节点的地址时，直接删掉日志。
        // 连接中的日志只含当前节点（换节点会重新开始），所以只有"没在运行"或"删光后断开"两种情况要删。
        if (!running || profile.selected == null) runCatching { BoxFiles.logFile(this).delete() }
    }

    /** 导入之后对话框的样子。[message] 为 null 表示全部成功；[text] 是留在输入框里的内容。 */
    private class ImportResult(val message: String?, val text: String)

    /** @param onNotice 已导入、但有需要用户知道的事。 */
    private fun importLinks(text: String, onNotice: (String) -> Unit): ImportResult {
        val r = VlessLink.parseAll(text)
        if (r.nodes.isNotEmpty()) {
            profile = Store.update(this) { p ->
                p.copy(nodes = p.nodes + r.nodes, selectedId = p.selectedId ?: r.nodes.first().id)
            } ?: return ImportResult("保存失败，节点没有导入，请重试", text)
        }
        if (r.notices.isNotEmpty()) onNotice(r.notices.joinToString("\n"))
        return when {
            r.errors.isEmpty() -> ImportResult(null, "")
            r.nodes.isEmpty() -> ImportResult(r.errors.joinToString("\n"), text)
            // 输入框里只留没成功的行：再点一次「导入」不会把已经成功的重复添加
            else -> ImportResult(
                "已导入 ${r.nodes.size} 个，剩下的没有成功：\n" + r.errors.joinToString("\n"),
                r.failed.joinToString("\n"),
            )
        }
    }

    private fun saveFailed() {
        Toast.makeText(this, "保存失败，请重试", Toast.LENGTH_SHORT).show()
    }

    private fun clipboardText(): String =
        getSystemService(ClipboardManager::class.java).primaryClip
            ?.takeIf { it.itemCount > 0 }
            ?.getItemAt(0)?.coerceToText(this)?.toString().orEmpty()

    private fun hasLink(text: String) = text.contains("vless://", ignoreCase = true)

    @Composable
    private fun NodesScreen() {
        val p = LocalPalette.current
        var showImport by remember { mutableStateOf(profile.nodes.isEmpty()) }
        var pendingDelete by remember { mutableStateOf<Node?>(null) }
        var notice by remember { mutableStateOf<String?>(null) }

        Page(
            title = "节点",
            onBack = ::finish,
            subtitle = if (profile.nodes.isEmpty()) null else "点一下选用，长按删除",
            actions = { TextAction("导入") { showImport = true } },
        ) {
            if (profile.nodes.isEmpty()) {
                Column(
                    Modifier.fillMaxSize().padding(horizontal = 40.dp),
                    verticalArrangement = Arrangement.Center,
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Text("还没有节点", style = Type.bodyMedium, color = p.text)
                    Spacer(Modifier.height(6.dp))
                    Text(
                        "复制 vless:// 链接后点右上角「导入」\n仅支持 TCP + Reality + xtls-rprx-vision",
                        style = Type.caption,
                        color = p.text2,
                        textAlign = TextAlign.Center,
                    )
                    Spacer(Modifier.height(120.dp))
                }
            } else {
                val selectedId = profile.selected?.id
                LazyColumn(
                    Modifier.fillMaxSize(),
                    contentPadding = WindowInsets.navigationBars.asPaddingValues(),
                ) {
                    item { Hairline(inset = 0.dp) }
                    items(profile.nodes, key = { it.id }) { node ->
                        NodeRow(
                            node = node,
                            selected = node.id == selectedId,
                            onClick = { select(node) },
                            onLongClick = { pendingDelete = node },
                        )
                        Hairline()
                    }
                }
            }
        }

        if (showImport) {
            ImportDialog(onDismiss = { showImport = false }, onNotice = { notice = it })
        }

        notice?.let { text ->
            FlatDialog(
                title = "已导入，请留意",
                onDismiss = { notice = null },
                confirm = "知道了",
                onConfirm = { notice = null },
                dismiss = null,
            ) {
                Text(text, style = Type.caption, color = p.text2)
            }
        }

        pendingDelete?.let { node ->
            FlatDialog(
                title = "删除节点",
                onDismiss = { pendingDelete = null },
                confirm = "删除",
                destructive = true,
                onConfirm = {
                    delete(node)
                    pendingDelete = null
                },
            ) {
                Text("确定删除「${node.name}」？", style = Type.body, color = p.text2)
            }
        }
    }

    @OptIn(ExperimentalFoundationApi::class)
    @Composable
    private fun NodeRow(node: Node, selected: Boolean, onClick: () -> Unit, onLongClick: () -> Unit) {
        val p = LocalPalette.current
        Row(
            Modifier
                .fillMaxWidth()
                .heightIn(min = 64.dp)
                .combinedClickable(onClick = onClick, onLongClick = onLongClick, onLongClickLabel = "删除")
                .padding(start = 20.dp, end = 16.dp, top = 10.dp, bottom = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f).padding(end = 12.dp)) {
                Text(
                    node.name,
                    style = if (selected) Type.bodyMedium else Type.body,
                    color = p.text,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    "${node.address} · ${node.sni}",
                    style = Type.caption,
                    color = p.text2,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (node.usesDomain) {
                    // 连接前经运营商 DNS 明文解析，运营商能看到这个域名
                    Text(
                        "服务器是域名，会被运营商 DNS 看到；建议改用 IP",
                        style = Type.caption,
                        color = p.danger,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            Box(Modifier.size(24.dp), contentAlignment = Alignment.Center) {
                if (selected) GlyphIcon(Glyph.Check, p.text)
            }
        }
    }

    @Composable
    private fun ImportDialog(onDismiss: () -> Unit, onNotice: (String) -> Unit) {
        val p = LocalPalette.current
        // 打开时如果剪贴板里就是 vless 链接，直接填好
        var text by remember { mutableStateOf(clipboardText().takeIf(::hasLink).orEmpty()) }
        var message by remember { mutableStateOf<String?>(null) }
        FlatDialog(
            title = "导入节点",
            onDismiss = onDismiss,
            confirm = "导入",
            confirmEnabled = text.isNotBlank(),
            onConfirm = {
                val result = importLinks(text, onNotice)
                if (result.message == null) {
                    onDismiss()
                } else {
                    text = result.text
                    message = result.message
                }
            },
            extra = {
                // 主动点粘贴时总要有反应：不是链接也照样填进去，并说明原因
                TextAction("粘贴") {
                    val clip = clipboardText()
                    if (clip.isNotBlank()) text = clip
                    message = when {
                        clip.isBlank() -> "剪贴板里没有文字"
                        !hasLink(clip) -> "剪贴板里没有 vless:// 链接，不支持订阅地址"
                        else -> null
                    }
                }
            },
        ) {
            Column {
                FlatField(
                    value = text,
                    onChange = {
                        text = it
                        message = null
                    },
                    placeholder = "vless://…（可多行）",
                    singleLine = false,
                    minLines = 3,
                    maxLines = 6,
                    modifier = Modifier.fillMaxWidth(),
                )
                message?.let {
                    Spacer(Modifier.height(8.dp))
                    Text(it, style = Type.caption, color = p.danger)
                }
            }
        }
    }
}
