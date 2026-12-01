package com.taocrypt.micmask.ui2

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.taocrypt.micmask.MainViewModel
import com.taocrypt.micmask.UiState
import com.taocrypt.micmask.link.LinkHub
import com.taocrypt.micmask.link.LinkState
import com.taocrypt.micmask.link.MicYou
import com.taocrypt.micmask.link.MmLink
import com.taocrypt.micmask.link.MmNet
import com.taocrypt.micmask.link.SavedDevice
import com.taocrypt.micmask.link.LinkTailscale
import com.taocrypt.micmask.ts.TsLinkAdapter
import com.taocrypt.micmask.tr
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.IconButton
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.basic.TextField
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.extended.Copy
import top.yukonga.miuix.kmp.icon.extended.Edit
import top.yukonga.miuix.kmp.icon.extended.Paste
import top.yukonga.miuix.kmp.icon.extended.Phone
import top.yukonga.miuix.kmp.icon.extended.ScreenMirroring
import top.yukonga.miuix.kmp.preference.ArrowPreference
import top.yukonga.miuix.kmp.preference.SwitchPreference
import top.yukonga.miuix.kmp.preference.WindowDropdownPreference
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.window.WindowDialog

/*
 * 「传音」页（2.1.1-alpha.13 起重排）：发送 / 接收 / 高级 三组。
 *  - 正文 15–16 sp、说明 13–14 sp；长说明收进「高级 › 使用说明」弹窗。
 *  - 状态行：彩色圆点（灰 未连接 / 橙 连接中·重连中，闪烁 / 绿 已连接 / 红 出错）+ 标签（UDP/TCP · 编码 · 延迟 · 丢包）。
 *  - 设备：已保存设备（按设备 ID 认，可重命名/删除）+ 附近设备（mDNS），点一下直接连接，缺配对码才弹输入框；手填地址兜底。
 *  - 自动连接（默认开）：打开 App 时恢复接收、连上配对过的设备，断线退避重连；逻辑在 LinkHub。
 */

private val LinkPad = PaddingValues(horizontal = 12.dp)
private val Green = Color(0xFF2FB45A)
private val Amber = Color(0xFFF29A0C)

internal fun LazyListScope.linkPage(vm: MainViewModel, st: UiState) {
    // round7：顶部四选一模式；下面只显示这个模式要用的卡片（发送类 → 发送卡，接收类 → 接收卡）
    item(key = "link_mode_t") { SmallTitle(tr("模式")) }
    item(key = "link_mode") { LinkModeCard() }
    item(key = "link_main") { LinkMainCards(st) }
    item(key = "link_adv") { LinkAdvanced() }
    // 远程连接（Tailscale，实验）只在传音页（2.1.1-alpha.17 从设置挪来；第 6 轮删掉设置里的跳转）
    item(key = "link_ts") { LinkTailscaleSection() }
    item(key = "link_end") { Spacer(Modifier.height(24.dp)) }
}

// ------------------------------------------------------------------ 模式（round7）

private class ModeItem(val mode: Int, val title: String, val desc: String)

@Composable
private fun LinkModeCard() {
    val ls by LinkHub.state.collectAsStateWithLifecycle()
    val mm = ls.proto == LinkHub.PROTO_MM
    val primary = MiuixTheme.colorScheme.primary
    val summary = MiuixTheme.colorScheme.onSurfaceVariantSummary
    val items = listOf(
        // round10：显示顺序 发送变声 → 接收注入 → 为对方变声 → 请对方代为变声（模式编号不变）
        ModeItem(LinkHub.MODE_SEND, tr("发送变声"), tr("把本机的声音（变声中是变声后的）发到电脑或另一台手机")),
        ModeItem(LinkHub.MODE_RECV, tr("接收注入"), tr("收到的声音替代麦克风，送进本机的目标应用")),
        ModeItem(LinkHub.MODE_VC_NODE, tr("为对方变声"), tr("本机当推理节点：用当前音色替连过来的手机变声并传回")),
        ModeItem(LinkHub.MODE_VC_REQ, tr("请对方代为变声"), tr("本机太卡时：原声发给另一台手机，它变声后传回，本机注入目标应用")),
    )
    Card(Modifier.fillMaxWidth().padding(LinkPad)) {
        Column(Modifier.padding(horizontal = 10.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            items.forEach { it ->
                val i = it.mode
                val enabled = mm || i == LinkHub.MODE_SEND || i == LinkHub.MODE_RECV
                val on = ls.mode == i
                Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(if (on) primary.copy(alpha = 0.10f) else Color.Transparent)
                    .clickable(enabled = enabled && !on) { LinkHub.setMode(i) }.padding(horizontal = 8.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.size(20.dp).clip(CircleShape).background(if (on) primary else summary.copy(alpha = if (enabled) 0.35f else 0.15f)), contentAlignment = Alignment.Center) {
                        Box(Modifier.size(if (on) 8.dp else 14.dp).clip(CircleShape).background(if (on) MiuixTheme.colorScheme.onPrimary else MiuixTheme.colorScheme.surface))
                    }
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f)) {
                        Text(it.title, fontSize = 16.sp, fontWeight = if (on) FontWeight.SemiBold else FontWeight.Medium,
                            color = if (enabled) MiuixTheme.colorScheme.onSurface else summary)
                        Text(if (enabled) it.desc else tr("仅 MicMask 自有协议可用"), fontSize = 13.sp, color = summary)
                    }
                }
            }
        }
        if (ls.modeNote.isNotEmpty()) Text(ls.modeNote, fontSize = 13.sp, color = MiuixTheme.colorScheme.error,
            modifier = Modifier.padding(start = 18.dp, end = 18.dp, bottom = 10.dp))
    }
}

@Composable
private fun LinkMainCards(st: UiState) {
    val ls by LinkHub.state.collectAsStateWithLifecycle()
    Column {
        when (ls.mode) {
            LinkHub.MODE_RECV, LinkHub.MODE_VC_NODE -> { SmallTitle(tr("接收")); LinkRecvCard(st) }
            else -> { SmallTitle(tr("发送")); LinkSendCard(st) }
        }
    }
}

// ------------------------------------------------------------------ 小部件

private fun toast(ctx: Context, msg: String) = android.widget.Toast.makeText(ctx, msg, android.widget.Toast.LENGTH_SHORT).show()

private fun copyText(ctx: Context, text: String, done: String) {
    runCatching {
        (ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText("MicMask", text))
        toast(ctx, done)
    }
}

/** 剪贴板里的 6 位配对码（没有返回空）。只在用户打开输入框 / 点粘贴时读 */
private fun clipCode(ctx: Context): String = runCatching {
    val c = (ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).primaryClip
    LinkHub.findCode(c?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(ctx))
}.getOrDefault("")

/** 状态：0 空闲 / 1 进行中（闪烁）/ 2 正常 / 3 出错 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun StatusLine(state: Int, text: String, chips: List<String> = emptyList(), detail: String = "") {
    val summary = MiuixTheme.colorScheme.onSurfaceVariantSummary
    val color = when (state) { 1 -> Amber; 2 -> Green; 3 -> MiuixTheme.colorScheme.error; else -> summary }
    val pulse = if (state == 1) rememberInfiniteTransition(label = "pulse").animateFloat(0.25f, 1f, infiniteRepeatable(tween(700), RepeatMode.Reverse), label = "a").value else 1f
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(color.copy(alpha = 0.12f)).padding(horizontal = 14.dp, vertical = 12.dp)
        .animateContentSize(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(10.dp).alpha(pulse).clip(CircleShape).background(color))
            Spacer(Modifier.width(10.dp))
            Text(text, fontSize = 15.sp, fontWeight = FontWeight.Medium, color = if (state == 3) color else MiuixTheme.colorScheme.onSurface)
        }
        if (chips.isNotEmpty()) FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            chips.forEach { c ->
                Text(c, fontSize = 13.sp, color = MiuixTheme.colorScheme.onSurface, maxLines = 1,
                    modifier = Modifier.clip(RoundedCornerShape(8.dp)).background(MiuixTheme.colorScheme.surface.copy(alpha = 0.7f)).padding(horizontal = 8.dp, vertical = 3.dp))
            }
        }
        if (detail.isNotEmpty()) Text(detail, fontSize = 13.sp, color = summary)
    }
}

@Composable
private fun SectionLabel(text: String, modifier: Modifier = Modifier) =
    Text(text, modifier, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, color = MiuixTheme.colorScheme.onSurfaceVariantSummary)

@Composable
private fun DeviceRow(phone: Boolean, title: String, sub: String, tag: String?, enabled: Boolean, active: Boolean, onClick: () -> Unit, onEdit: (() -> Unit)? = null) {
    val primary = MiuixTheme.colorScheme.primary
    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp))
        .background(if (active) primary.copy(alpha = 0.14f) else MiuixTheme.colorScheme.secondaryContainer)
        .clickable(enabled = enabled, onClick = onClick)
        .padding(start = 14.dp, end = if (onEdit != null) 2.dp else 14.dp, top = 11.dp, bottom = 11.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Icon(if (phone) MiuixIcons.Phone else MiuixIcons.ScreenMirroring, null, Modifier.size(24.dp), tint = if (active) primary else MiuixTheme.colorScheme.onSecondaryContainer)
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(title, fontSize = 16.sp, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(sub, fontSize = 13.sp, color = MiuixTheme.colorScheme.onSurfaceVariantSummary, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        if (tag != null) Text(tag, fontSize = 12.sp, color = Green, maxLines = 1,
            modifier = Modifier.padding(start = 6.dp).clip(RoundedCornerShape(8.dp)).background(Green.copy(alpha = 0.12f)).padding(horizontal = 7.dp, vertical = 2.dp))
        if (onEdit != null) IconButton(onClick = onEdit) { Icon(MiuixIcons.Edit, tr("编辑"), Modifier.size(20.dp), tint = MiuixTheme.colorScheme.onSurfaceVariantSummary) }
    }
}

private fun latencyChips(ls: LinkState): List<String> = buildList {
    if (ls.txTransport.isNotEmpty()) add(ls.txTransport)
    if (ls.txCodec.isNotEmpty() && ls.txCodec != "?") add(ls.txCodec)
    if (ls.txCrypto.isNotEmpty()) add(if (ls.txCrypto == tr("已加密")) tr("🔒 已加密") else tr("⚠ {0}", ls.txCrypto))
    // 第 6 轮：有端到端实测（代为变声打点 / 监听流往返）时优先显示它
    val lat = if (ls.e2eMs >= 0) ls.e2eMs else if (ls.txPeerLatency >= 0) ls.txPeerLatency else if (ls.txRtt >= 0) ls.txRtt / 2 + 10 else -1
    add(if (lat >= 0) tr("端到端 {0} ms", lat) else tr("延迟 —"))
    if (ls.txPeerLoss >= 0f) add(tr("丢包 {0}%", "%.1f".format(ls.txPeerLoss * 100)))
    if (ls.txKbps > 0) add("${ls.txKbps} kbps")
}

private data class PendingConn(val host: String, val port: Int, val label: String, val id: String)

// ------------------------------------------------------------------ 发送

@Composable
private fun LinkSendCard(st: UiState) {
    val ctx = LocalContext.current
    val ls by LinkHub.state.collectAsStateWithLifecycle()
    val sp = remember { com.taocrypt.micmask.Prefs.main(ctx) }
    var host by remember { mutableStateOf(sp.getString("link_host", "") ?: "") }
    var code by remember { mutableStateOf("") }
    var ask by remember { mutableStateOf<PendingConn?>(null) }
    var edit by remember { mutableStateOf<SavedDevice?>(null) }
    var pendingGo by remember { mutableStateOf<(() -> Unit)?>(null) }
    val mm = ls.proto == LinkHub.PROTO_MM
    val defPort = if (mm) MmLink.DEFAULT_PORT else MicYou.DEFAULT_PORT
    val summary = MiuixTheme.colorScheme.onSurfaceVariantSummary
    val primary = MiuixTheme.colorScheme.primary
    val perm = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        if (ok) pendingGo?.invoke() else toast(ctx, tr("需要录音权限才能发送原始麦克风"))
        pendingGo = null
    }
    LaunchedEffect(Unit) { LinkHub.onForeground() }
    fun withMic(go: () -> Unit) {
        if (!com.taocrypt.micmask.inject.MicInjector.liveOn && !LinkHub.hasMic()) { pendingGo = go; perm.launch(android.Manifest.permission.RECORD_AUDIO) } else go()
    }
    val scanner = rememberQrScanner(onText = { t ->
        if (com.taocrypt.micmask.link.MmPairUri.parse(t) == null) toast(ctx, tr("不是 MicMask 配对二维码"))
        else withMic { LinkHub.connectScanned(t) }
    }, onDenied = { toast(ctx, tr("没有相机权限：请在下面手填对方地址和配对码")) })
    fun connectTo(h: String, p: Int, label: String, id: String, known: String) {
        if (mm && known.length != 6) ask = PendingConn(h, p, label, id)
        else withMic { LinkHub.startSend(h, p, label, known, id) }
    }

    val tsu by LinkTailscale.state.collectAsStateWithLifecycle()
    Card(Modifier.fillMaxWidth().padding(LinkPad)) {
        val vcReq = mm && ls.mode == LinkHub.MODE_VC_REQ
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            // round7：「请对方代为变声」模式下对方节点的状态（开关已并入顶部模式选择，接收会自动打开）
            if (vcReq) Text(when {
                ls.txPhase == 2 && ls.vcPeerMissing -> tr("对方没选「为对方变声」模式或版本过旧：暂不发送原声")
                ls.txPhase == 2 && ls.vcPeer.isNotEmpty() -> ls.vcPeer
                else -> tr("连接一台选了「为对方变声」模式的手机，回传的变声声音会注入本机目标应用")
            }, fontSize = 14.sp, color = if (ls.txPhase == 2 && ls.vcPeerMissing) MiuixTheme.colorScheme.error else primary)
            // 状态
            when {
                ls.txPhase == 2 -> StatusLine(if (ls.vcRemote && ls.vcPeerMissing) 3 else 2, tr("已连接 {0}", ls.txTarget), latencyChips(ls),
                    listOfNotNull(if (ls.txSource.isNotEmpty()) tr("音源：{0}", ls.txSource) else null, ls.vcSegLine.ifEmpty { null },
                        if (ls.monSrc.isNotEmpty()) tr("耳返：{0}{1}", ls.monSrc, if (ls.monMs >= 0) tr(" · {0} ms", ls.monMs) else "") else null,
                        ls.tunnelHint.ifEmpty { null }).joinToString("\n"))
                ls.txPhase == 1 || ls.txPhase == 3 -> StatusLine(1, ls.txStatus.ifEmpty { tr("正在连接…") })
                ls.txError && ls.txStatus.isNotEmpty() -> StatusLine(3, ls.txStatus)
                else -> StatusLine(0, if (ls.txStatus.isNotEmpty() && ls.txStatus != tr("已停止")) ls.txStatus else tr("未连接"),
                    detail = if (mm) tr("把对方实际听到的声音发到电脑或另一台手机") else tr("发到 MicYou 电脑端或另一台手机（明文）"))
            }

            // 已保存设备
            val saved = ls.saved.filter { it.proto == ls.proto && (!vcReq || it.phone) }
            if (saved.isNotEmpty()) {
                SectionLabel(tr("已保存设备"))
                saved.forEach { d ->
                    val online = ls.devices.any { x -> LinkHub.savedFor(x)?.key == d.key && LinkHub.deviceFits(x, ls.mode) }
                    val sub = buildList {
                        add(if (d.host.isNotEmpty()) "${d.host}${if (d.port != defPort) ":${d.port}" else ""}" else tr("地址未知"))
                        if (!d.isTarget) add(tr("曾连到本机"))
                        if (mm && d.isTarget && d.code.length != 6) add(tr("需要配对码"))
                    }.joinToString(" · ")
                    DeviceRow(d.phone, d.label, sub, if (online) tr("在线") else null, enabled = !ls.txOn,
                        active = ls.txOn && ls.txTarget == d.label,
                        onClick = { connectTo(d.host, d.port, d.label, d.id, if (d.isTarget) d.code else "") }, onEdit = { edit = d })
                }
            }

            // 附近设备
            Row(verticalAlignment = Alignment.CenterVertically) {
                SectionLabel(tr("附近设备"), Modifier.weight(1f))
                Text(if (ls.discovering) tr("搜索中…") else tr("搜索"), fontSize = 15.sp, color = if (ls.discovering || ls.txOn) summary else primary,
                    modifier = Modifier.clip(RoundedCornerShape(8.dp)).clickable(enabled = !ls.discovering && !ls.txOn) { LinkHub.discoverFor(20_000) }.padding(horizontal = 8.dp, vertical = 4.dp))
            }
            // round7：按模式过滤（mDNS 能力位）：代为变声只列开着「为对方变声」的手机
            val nearby = ls.devices.filter { LinkHub.savedFor(it) == null && LinkHub.deviceFits(it, ls.mode) }
            if (nearby.isEmpty()) Text(when {
                ls.discovering -> if (vcReq) tr("正在查找选了「为对方变声」模式的手机…") else if (mm) tr("正在查找开着「接收」的 MicMask 电脑版或手机…") else tr("正在查找 MicYou 电脑端或开着「接收」的手机…")
                ls.searchEmpty -> tr("没有找到。两台设备要在同一个 Wi-Fi / 热点里；跨网段或用 EasyTier、Tailscale 组网时搜不到，请在下面手填对方 IP")
                ls.txOn -> tr("发送中，停止后可搜索其他设备")
                else -> tr("点「搜索」查找同一 Wi-Fi 里的设备")
            }, fontSize = 14.sp, color = summary)
            nearby.forEach { d ->
                DeviceRow(d.phone, d.name, "${d.host}:${d.port}", null, enabled = !ls.txOn, active = false,
                    onClick = { connectTo(d.host, d.port, d.name, "", LinkHub.codeFor(d)) })
            }

            // 远程连接（Tailscale，实验）：tailnet 里没有组播，搜不到 mDNS，改从节点的 peers 列表选
            if (mm && tsu.phase == LinkTailscale.RUNNING) {
                SectionLabel(tr("Tailscale 里的设备"))
                val peers = tsu.peers.filter { it.ips.isNotEmpty() }
                if (peers.isEmpty()) Text(tr("tailnet 里还没有别的设备：在另一台设备的 MicMask 里也打开「远程连接」并登录同一个账号"), fontSize = 14.sp, color = summary)
                peers.forEach { pe ->
                    val ip = pe.ips.firstOrNull { !it.contains(':') } ?: pe.ips.first()
                    val sv = ls.saved.firstOrNull { it.isTarget && it.host == ip && it.proto == LinkHub.PROTO_MM }
                    DeviceRow(!pe.os.contains("windows", true), sv?.label ?: pe.name, "$ip · ${pe.os.ifEmpty { "?" }}" + (if (pe.name.startsWith("micmask", true)) " · MicMask" else ""),
                        if (pe.online) tr("在线") else null, enabled = !ls.txOn && pe.online, active = ls.txOn && ls.txTarget == (sv?.label ?: pe.name),
                        onClick = { connectTo(ip, MmLink.DEFAULT_PORT, sv?.label ?: pe.name, sv?.id ?: "", sv?.code ?: "") })
                }
            }

            // 手动连接（自有协议可扫码）
            Row(verticalAlignment = Alignment.CenterVertically) {
                SectionLabel(tr("手动连接"), Modifier.weight(1f))
                if (mm) Text(tr("扫码"), fontSize = 15.sp, color = if (ls.txOn) summary else primary,
                    modifier = Modifier.clip(RoundedCornerShape(8.dp)).clickable(enabled = !ls.txOn) { scanner() }.padding(horizontal = 8.dp, vertical = 4.dp))
            }
            if (mm && !ls.txOn) Text(tr("点「扫码」扫接收端页面上的二维码，自动填好地址和配对码并记住设备"), fontSize = 13.sp, color = summary)
            TextField(value = host, onValueChange = { host = it.trim().take(64) }, label = tr("对方 IP（USB 填 127.0.0.1）"), singleLine = true,
                modifier = Modifier.fillMaxWidth(), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri))
            if (mm) Row(verticalAlignment = Alignment.CenterVertically) {
                TextField(value = code, onValueChange = { v -> code = v.filter(Char::isDigit).take(6) }, label = tr("配对码（6 位数字）"), singleLine = true,
                    modifier = Modifier.weight(1f), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword))
                IconButton(onClick = { val c = clipCode(ctx); if (c.isNotEmpty()) { code = c; toast(ctx, tr("已粘贴配对码")) } else toast(ctx, tr("剪贴板里没有 6 位数字")) }) {
                    Icon(MiuixIcons.Paste, tr("粘贴"), Modifier.size(22.dp), tint = primary)
                }
            }
            val parsed = MmNet.parseHostPort(host, defPort)
            val reason = when {
                ls.txOn -> null
                host.isBlank() -> tr("点上方设备直接连接，或填写对方 IP")
                parsed == null -> tr("地址格式不对，例如 192.168.1.8 或 10.144.144.2:47310")
                mm && code.length != 6 -> tr("还需要接收端显示的 6 位配对码")
                else -> null
            }
            TextButton(when (ls.txPhase) { 1 -> tr("取消连接"); 3 -> tr("停止重连"); 2 -> tr("停止发送"); else -> tr("连接并发送") },
                modifier = Modifier.fillMaxWidth(), enabled = ls.txOn || reason == null,
                colors = if (ls.txOn) ButtonDefaults.textButtonColors() else ButtonDefaults.textButtonColorsPrimary(),
                onClick = {
                    if (ls.txOn) LinkHub.stopSend()
                    else if (parsed != null) {
                        sp.edit().putString("link_host", host.trim()).apply()
                        withMic { LinkHub.startSend(parsed.first, parsed.second, "", code) }
                    }
                })
            if (reason != null && !(host.isBlank() && (saved.isNotEmpty() || nearby.isNotEmpty()))) Text(reason, Modifier.fillMaxWidth(), fontSize = 13.sp, color = summary, textAlign = TextAlign.Center)
        }
    }

    ask?.let { pc -> CodeDialog(pc, onDismiss = { ask = null }) { c -> ask = null; withMic { LinkHub.startSend(pc.host, pc.port, pc.label, c, pc.id) } } }
    edit?.let { d -> SavedEditDialog(d) { edit = null } }
}

@Composable
private fun CodeDialog(pc: PendingConn, onDismiss: () -> Unit, onOk: (String) -> Unit) {
    val ctx = LocalContext.current
    var v by remember(pc) { mutableStateOf("") }
    var fromClip by remember(pc) { mutableStateOf(false) }
    LaunchedEffect(pc) { clipCode(ctx).takeIf { it.isNotEmpty() }?.let { v = it; fromClip = true } }
    WindowDialog(show = true, title = tr("输入配对码"), summary = tr("「{0}」的接收页上显示的 6 位数字，连上后会记住", pc.label.ifEmpty { pc.host }), onDismissRequest = onDismiss) {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                TextField(value = v, onValueChange = { x -> v = x.filter(Char::isDigit).take(6); fromClip = false }, label = tr("配对码"), singleLine = true,
                    modifier = Modifier.weight(1f), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword))
                IconButton(onClick = { val c = clipCode(ctx); if (c.isNotEmpty()) { v = c; fromClip = true } else toast(ctx, tr("剪贴板里没有 6 位数字")) }) {
                    Icon(MiuixIcons.Paste, tr("粘贴"), Modifier.size(22.dp), tint = MiuixTheme.colorScheme.primary)
                }
            }
            if (fromClip) Text(tr("已从剪贴板填入"), fontSize = 13.sp, color = MiuixTheme.colorScheme.onSurfaceVariantSummary)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(tr("取消"), onClick = onDismiss, modifier = Modifier.weight(1f))
                TextButton(tr("连接"), onClick = { onOk(v) }, enabled = v.length == 6, modifier = Modifier.weight(1f), colors = ButtonDefaults.textButtonColorsPrimary())
            }
        }
    }
}

@Composable
private fun SavedEditDialog(d: SavedDevice, onDismiss: () -> Unit) {
    var name by remember(d.key) { mutableStateOf(d.label) }
    WindowDialog(show = true, title = d.label, summary = listOfNotNull(d.host.takeIf { it.isNotEmpty() }?.let { "$it:${d.port}" }, d.name.takeIf { it.isNotEmpty() && it != d.label },
        d.id.takeIf { it.isNotEmpty() }?.let { "ID ${it.take(8)}" }).joinToString(" · "), onDismissRequest = onDismiss) {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            TextField(value = name, onValueChange = { name = it.take(24) }, label = tr("显示名称"), singleLine = true, modifier = Modifier.fillMaxWidth())
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(tr("删除"), onClick = { LinkHub.deleteSaved(d.key); onDismiss() }, modifier = Modifier.weight(1f))
                TextButton(tr("取消"), onClick = onDismiss, modifier = Modifier.weight(1f))
                TextButton(tr("保存"), onClick = { LinkHub.renameSaved(d.key, name); onDismiss() }, modifier = Modifier.weight(1f), colors = ButtonDefaults.textButtonColorsPrimary())
            }
        }
    }
}

// ------------------------------------------------------------------ 接收


/** 网卡类型（不含接口名），给地址分块的标题用 */
private fun addrKind(a: MmNet.LocalAddr): String = when (a.kind) {
    "wifi" -> "Wi-Fi"; "hotspot" -> tr("热点"); "usb" -> "USB"; "ethernet" -> tr("有线"); "cellular" -> tr("移动数据")
    "vpn" -> if (a.vpn.isNotEmpty()) "VPN · ${a.vpn}" else "VPN"
    else -> tr("其他")
} + if (a.v6) " · IPv6" else ""

/** 本机地址的一个分块：圆角浅底，标题行（类型 · 接口名），地址行（IP:端口，等宽），右侧复制按钮；点整块也复制 */
@Composable
private fun AddrBlock(a: MmNet.LocalAddr, port: Int) {
    val ctx = LocalContext.current
    val primary = MiuixTheme.colorScheme.primary
    val summary = MiuixTheme.colorScheme.onSurfaceVariantSummary
    val hostPort = if (a.v6) "[${a.ip}]:$port" else "${a.ip}:$port"
    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(MiuixTheme.colorScheme.secondaryContainer)
        .clickable { copyText(ctx, a.ip, tr("已复制 {0}", a.ip)) }
        .padding(start = 14.dp, end = 4.dp, top = 10.dp, bottom = 10.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(addrKind(a), fontSize = 13.sp, fontWeight = FontWeight.Medium, color = if (a.kind == "vpn") primary else MiuixTheme.colorScheme.onSecondaryContainer, maxLines = 1)
                if (a.iface.isNotEmpty()) Text("  ${a.iface}", fontSize = 12.sp, color = summary, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            Text(hostPort, fontSize = 15.sp, fontFamily = FontFamily.Monospace, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        IconButton(onClick = { copyText(ctx, a.ip, tr("已复制 {0}", a.ip)) }) { Icon(MiuixIcons.Copy, tr("复制"), Modifier.size(20.dp), tint = primary) }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun LinkRecvCard(st: UiState) {
    val ctx = LocalContext.current
    val ls by LinkHub.state.collectAsStateWithLifecycle()
    val summary = MiuixTheme.colorScheme.onSurfaceVariantSummary
    val primary = MiuixTheme.colorScheme.primary
    val mm = ls.proto == LinkHub.PROTO_MM
    LaunchedEffect(Unit) { LinkHub.refreshIps() }
    Card(Modifier.fillMaxWidth().padding(LinkPad)) {
        SwitchPreference(checked = ls.rxOn, onCheckedChange = { if (it) LinkHub.startReceive() else LinkHub.stopReceive() }, title = tr("接收"),
            summary = if (st.speakerMode) tr("普通模式只能外放播放，不能注入其他应用") else tr("收到的声音替代麦克风送进目标应用"))
        // 第 5 轮 推理节点（强机侧）：连到本机「接收」的手机请求代为变声时，用本机当前音色推理后在同一连接回传
        if (mm) {
            var load by remember { mutableStateOf("") }
            LaunchedEffect(ls.vcNode) { while (ls.vcNode) { load = LinkHub.loadText(); kotlinx.coroutines.delay(2000) } }
            // round7：开关并入顶部模式选择（选「为对方变声」自动打开它和接收），这里只显示节点状态
            if (ls.vcNode) Text(when {
                    ls.vcServing.isNotEmpty() -> tr("正在为「{0}」变声 · {1}", ls.vcServing, ls.vcNodeLine.ifEmpty { load })
                    else -> tr("等待对方请求") + (if (ls.vcNodeLine.isNotEmpty()) " · " + ls.vcNodeLine else "") + (if (load.isNotEmpty()) " · $load" else "")
                }, Modifier.padding(horizontal = 16.dp, vertical = 4.dp), fontSize = 14.sp, color = primary)
            // 第 6 轮：推理前处理（沿用本机的降噪 / 静音门限 / 声纹门限）
            if (ls.vcNode) {
                WindowDropdownPreference(items = listOf(tr("跟随本机设置"), tr("开"), tr("关")), selectedIndex = ls.vcNodeDn, title = tr("对方原声降噪"),
                    summary = tr("推理前先降噪（本机的输入降噪），避免把对方的环境噪声也变声"), onSelectedIndexChange = { LinkHub.setVcNodeCfg(dn = it) })
                SwitchPreference(checked = ls.vcNodeGate, onCheckedChange = { LinkHub.setVcNodeCfg(gate = it) }, title = tr("对方静音时不推理"),
                    summary = tr("沿用本机的静音门限：对方没说话的块直接回静音，省算力、底噪不会被唱出来"))
                SwitchPreference(checked = ls.vcNodeVp, onCheckedChange = { LinkHub.setVcNodeCfg(vp = it) }, title = tr("用对方的声纹过滤旁人"),
                    summary = tr("对方开了声纹门限时，它的声纹会发过来，本机推理前按它判断（需要本机已下载声纹模型）"))
            }
        }
        Column(Modifier.padding(start = 16.dp, end = 16.dp, bottom = 16.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            if (ls.rxOn) {
                if (ls.rxPeer != null) StatusLine(2, tr("已连接 {0}", ls.rxPeer!!), buildList {
                    if (ls.rxCrypto.isNotEmpty()) add(if (ls.rxCrypto == tr("已加密")) tr("🔒 已加密") else tr("⚠ {0}", ls.rxCrypto))
                    add(if (ls.rxLatency >= 0) tr("延迟 {0} ms", ls.rxLatency) else tr("延迟 —"))
                    add(tr("丢包 {0}", ls.rxLost))
                    add(tr("缓冲 {0} ms", ls.rxBufMs))
                    add(if (ls.rxInjecting) tr("注入中") else if (ls.rxPlayback) tr("外放中") else tr("未出声"))
                }, if (!ls.rxInjecting && !ls.rxPlayback) ls.rxStatus else "")
                else StatusLine(1, tr("等待发送端连接…"), detail = ls.rxStatus.takeIf { it.isNotEmpty() && !it.startsWith(tr("等待发送端连接…")) } ?: "")
            } else if (ls.rxStatus.isNotEmpty() && ls.rxStatus != tr("已关闭")) StatusLine(3, ls.rxStatus)
            if (ls.rxOn && st.liveOn && !ls.rxInjecting) Text(tr("变声正在运行：接收的声音改为外放（停止变声后自动改回注入）"), fontSize = 14.sp, color = primary)
            if (ls.rxOn && ls.txOn && ls.biDir) Text(tr("双向会开本机麦，部分 App 可能被系统静音"), fontSize = 14.sp, color = primary)
            if (ls.rxOn && ls.txOn && ls.txHold) Text(tr("自动连接的发送已暂停（接收注入时不开本机麦）；需要双向请手动点一下发送的设备"), fontSize = 13.sp, color = summary)
            else if (ls.rxOn && ls.txOn) Text(tr("同时在发送：接收注入时发送取的是真麦，不会把收到的声音发回去；外放播放时请戴耳机，否则对方会听到回声"), fontSize = 13.sp, color = summary)

            if (mm) Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                SectionLabel(tr("配对码"))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(ls.code.chunked(3).joinToString(" "), fontSize = 34.sp, fontWeight = FontWeight.Bold, color = primary, fontFamily = FontFamily.Monospace,
                        modifier = Modifier.clip(RoundedCornerShape(10.dp))
                            .combinedClickable(onClick = { copyText(ctx, ls.code, tr("配对码已复制")) }, onLongClick = { copyText(ctx, ls.code, tr("配对码已复制")) })
                            .padding(horizontal = 4.dp, vertical = 2.dp))
                    IconButton(onClick = { copyText(ctx, ls.code, tr("配对码已复制")) }) { Icon(MiuixIcons.Copy, tr("复制"), Modifier.size(22.dp), tint = primary) }
                    Spacer(Modifier.weight(1f))
                    Text(tr("换一个"), fontSize = 15.sp, color = if (ls.rxPeer == null) primary else summary,
                        modifier = Modifier.clip(RoundedCornerShape(8.dp)).clickable {
                            if (ls.rxPeer == null) LinkHub.regenCode() else toast(ctx, tr("有设备连着时不能换配对码，先让对方断开"))
                        }.padding(horizontal = 8.dp, vertical = 6.dp))
                }
                Text(tr("在发送端输入这 6 位数字，点数字可复制"), fontSize = 13.sp, color = summary)
                if (ls.rxOn) {
                    val qr = remember(ls.addrs, ls.code, ls.name) { LinkHub.pairUri() }
                    Spacer(Modifier.height(6.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        QrImage(qr, Modifier.size(176.dp))
                        Spacer(Modifier.width(12.dp))
                        Text(tr("或在发送端点「扫码」扫这个二维码：自动填好本机地址和配对码，连上后记住本机"), Modifier.weight(1f), fontSize = 13.sp, color = summary)
                    }
                }
            }

            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                SectionLabel(tr("本机地址"))
                if (ls.addrs.isEmpty()) Text(tr("没有可用网络：请连接 Wi-Fi、热点或 VPN"), fontSize = 14.sp, color = summary)
                val port = if (mm) MmLink.DEFAULT_PORT else MicYou.DEFAULT_PORT
                // 每个地址一个圆角分块：上行网卡类型 + 名称，下行 IP:端口（等宽），右侧复制
                ls.addrs.forEach { a -> AddrBlock(a, port) }
                Text(if (mm) tr("端口 {0}（TCP/UDP）· 本机名称「{1}」· 点地址可复制", MmLink.DEFAULT_PORT, ls.name)
                     else tr("端口 {0}（TCP）/ {1}（UDP）· 本机名称「{2}」", MicYou.DEFAULT_PORT, MicYou.DEFAULT_PORT + 1, ls.name), fontSize = 13.sp, color = summary)
            }
        }
    }
}

// ------------------------------------------------------------------ 远程连接（Tailscale，实验）

@Composable
private fun LinkTailscaleSection() {
    val ts by LinkTailscale.state.collectAsStateWithLifecycle()
    // round10：每次进入页面默认收起（不跨页面保留展开状态）
    var open by remember { mutableStateOf(false) }
    val summary = MiuixTheme.colorScheme.onSurfaceVariantSummary
    Column {
        Row(Modifier.fillMaxWidth().clickable { open = !open }, verticalAlignment = Alignment.CenterVertically) {
            SmallTitle(tr("远程连接"), Modifier.weight(1f))
            if (!open) Text((if (!ts.enabled) tr("已关") else if (ts.phase == LinkTailscale.RUNNING) tr("在线") else tr("已开")) + "  ", fontSize = 13.sp, color = summary, maxLines = 1)
            Text(if (open) tr("收起 ▴") else tr("展开 ▾"), Modifier.padding(end = 28.dp), fontSize = 13.sp, color = summary)
        }
        if (open) TailscaleSetting()
        else if (ts.notice.isNotEmpty()) Text(ts.notice, Modifier.padding(horizontal = 28.dp), fontSize = 13.sp, color = MiuixTheme.colorScheme.error)
    }
}

// ------------------------------------------------------------------ 高级

@Composable
private fun LinkAdvanced() {
    val ls by LinkHub.state.collectAsStateWithLifecycle()
    // round10：每次进入页面默认收起（不跨页面保留展开状态）
    var open by remember { mutableStateOf(false) }
    var help by remember { mutableStateOf(false) }
    var rename by remember { mutableStateOf(false) }
    var codec by remember { mutableStateOf(LinkHub.codecPref()) }
    val busy = ls.txOn || ls.rxOn
    val summary = MiuixTheme.colorScheme.onSurfaceVariantSummary
    Column {
        Row(Modifier.fillMaxWidth().clickable { open = !open }, verticalAlignment = Alignment.CenterVertically) {
            SmallTitle(tr("高级"), Modifier.weight(1f))
            if (!open) Text(listOf(if (ls.auto) tr("自动连接开") else tr("自动连接关"), if (ls.proto == LinkHub.PROTO_MM) "MicMask" else "MicYou").joinToString(" · ") + "  ",
                fontSize = 13.sp, color = summary, maxLines = 1)
            Text(if (open) tr("收起 ▴") else tr("展开 ▾"), Modifier.padding(end = 28.dp), fontSize = 13.sp, color = summary)
        }
        if (open) Card(Modifier.fillMaxWidth().padding(LinkPad)) {
            SwitchPreference(checked = ls.auto, onCheckedChange = { LinkHub.setAuto(it) }, title = tr("自动连接"),
                summary = tr("打开 App 时恢复接收、连上配对过的设备；断线后自动重连"))
            ArrowPreference(title = tr("本机名称"), summary = ls.name, onClick = { rename = true })
            WindowDropdownPreference(items = listOf(tr("MicMask 自有（加密，推荐）"), tr("兼容 MicYou")), selectedIndex = ls.proto, title = tr("传输协议"),
                summary = if (busy) tr("收发进行中不能切换，先停止") else if (ls.proto == LinkHub.PROTO_MM) tr("与 MicMask 电脑版或另一台 MicMask 互传，加密") else tr("与 MicYou 电脑端互通，明文、只发 PCM"),
                enabled = !busy, onSelectedIndexChange = { LinkHub.setProto(it) })
            if (ls.proto == LinkHub.PROTO_MM) WindowDropdownPreference(items = listOf(tr("Opus（省流量、抗丢包）"), tr("PCM（USB / 热点直连）")), selectedIndex = codec, title = tr("编码偏好"),
                summary = if (busy) tr("收发进行中不能切换，先停止") else (if (codec == 0) tr("约 45 kbps，丢包时能补回") else tr("约 800 kbps，无压缩，丢包只能跳过")) + tr("。接收方的偏好优先：本机接收时对方按这里发，本机发送时跟随对方"),
                enabled = !busy, onSelectedIndexChange = { codec = it; LinkHub.setCodecPref(it) })
            if (ls.proto == LinkHub.PROTO_MM) {
                WindowDropdownPreference(items = listOf(tr("关"), tr("自动（远端回传优先，没有时听原声）"), tr("只听远端回传")), selectedIndex = ls.monMode, title = tr("传音耳返"),
                    summary = tr("远程时本机没有变声结果：代为变声时放对方传回的变声声音；普通发送时请对方回传它收到的声音（低码率）；都没有时可放本地原声（会标明是原声）。请戴耳机") +
                        if (ls.monSrc.isNotEmpty()) "\n" + tr("当前：{0}{1}", ls.monSrc, if (ls.monMs >= 0) tr(" · 延迟 {0} ms", ls.monMs) else "") else "",
                    onSelectedIndexChange = { LinkHub.setMonMode(it) })
            }
            val ctxA = LocalContext.current
            // round8：从系统授权页回来（ON_RESUME）时重新检查，已允许就直接打开，不用再点一次
            var overlayPending by remember { mutableStateOf(false) }
            val lifeOwner = androidx.lifecycle.compose.LocalLifecycleOwner.current
            androidx.compose.runtime.DisposableEffect(lifeOwner) {
                val obs = androidx.lifecycle.LifecycleEventObserver { _, e ->
                    if (e == androidx.lifecycle.Lifecycle.Event.ON_RESUME && overlayPending) {
                        overlayPending = false
                        if (com.taocrypt.micmask.link.OverlayPerm.granted(ctxA, "从授权页返回")) { LinkHub.setOverlay(true); com.taocrypt.micmask.link.LinkOverlayService.sync(ctxA) }
                        else toast(ctxA, tr("仍未检测到悬浮窗权限：请在系统设置里允许 MicMask「显示在其他应用上层」"))
                    }
                }
                lifeOwner.lifecycle.addObserver(obs)
                onDispose { lifeOwner.lifecycle.removeObserver(obs) }
            }
            SwitchPreference(checked = ls.overlay, onCheckedChange = { on ->
                if (on && !com.taocrypt.micmask.link.OverlayPerm.granted(ctxA, "打开性能悬浮窗")) {
                    toast(ctxA, tr("请允许 MicMask 显示在其他应用上层，然后再打开"))
                    overlayPending = true
                    runCatching { ctxA.startActivity(android.content.Intent(android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION, android.net.Uri.parse("package:" + ctxA.packageName)).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)) }
                        .onFailure { com.taocrypt.micmask.L.w("打开悬浮窗授权页失败：${it.message}") }
                } else { LinkHub.setOverlay(on); com.taocrypt.micmask.link.LinkOverlayService.sync(ctxA) }
            }, title = tr("性能悬浮窗"), summary = tr("屏幕顶部状态栏下方一个小胶囊：端到端延迟、抖动 / 缓冲、丢包、码率、对方推理耗时、CPU。单击切换完整 / 精简，长按后拖动"))
            // round10：隧道内不加密排在最后（顺序：自动连接 → 本机名称 → 传输协议 → 编码偏好 → 传音耳返 → 性能悬浮窗 → 隧道内不加密）
            if (ls.proto == LinkHub.PROTO_MM) {
                var warnPlain by remember { mutableStateOf(false) }
                SwitchPreference(checked = ls.plainOn, onCheckedChange = { if (it) warnPlain = true else LinkHub.setPlain(false) }, title = tr("隧道内不加密"),
                    summary = tr("只对经 Tailscale / WireGuard / ZeroTier / EasyTier 等 VPN 隧道的连接生效（隧道本身已加密），省去音频加解密；局域网 / 公网直连始终加密。双方都打开才生效，下次连接起作用"))
                if (warnPlain) WindowDialog(show = true, title = tr("隧道内不加密"), onDismissRequest = { warnPlain = false }) {
                    Text(tr("打开后，经 VPN 隧道的连接里音频不再由 MicMask 加密，只靠隧道（如 Tailscale 的 WireGuard）保护；配对码认证和控制消息仍加密。\n\n局域网、热点、公网直连不经隧道，仍会加密——这一点无法关闭。确定打开？"), fontSize = 14.sp)
                    Row(Modifier.fillMaxWidth().padding(top = 16.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        TextButton(tr("取消"), onClick = { warnPlain = false }, modifier = Modifier.weight(1f))
                        TextButton(tr("打开"), onClick = { warnPlain = false; LinkHub.setPlain(true) }, modifier = Modifier.weight(1f), colors = ButtonDefaults.textButtonColorsPrimary())
                    }
                }
            }
            ArrowPreference(title = tr("使用说明"), summary = tr("电脑端、USB、跨网络（EasyTier / Tailscale）"), onClick = { help = true })
        }
    }
    if (rename) DeviceNameDialog { rename = false }
    if (help) WindowDialog(show = true, title = tr("使用说明"), onDismissRequest = { help = false }) {
        // 说明很长：正文放进限高的滚动区（不定高，最多屏高 55%），「知道了」固定在下面，不会被弹窗裁掉
        val maxH = (androidx.compose.ui.platform.LocalConfiguration.current.screenHeightDp * 0.55f).dp
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(modifier = Modifier.fillMaxWidth().heightIn(max = maxH).verticalScroll(rememberScrollState()), text = (if (ls.proto == LinkHub.PROTO_MM) listOf(
                tr("· 加密：配对码换算出密钥（SPAKE2 + AES-GCM），不知道配对码的人连不上、也听不到。"),
                tr("· 电脑：装 MicMask 电脑版并打开「接收」，这里点它、输入电脑上的配对码。USB 连接时在电脑上执行 adb reverse tcp:47310 tcp:47310，再手填 127.0.0.1。"),
                tr("· 手机之间：一台选「接收注入」模式（注入需要 Shizuku / ROOT / 系统权限），另一台选「发送变声」后点它；建议同一个 5 GHz Wi-Fi 或一台开热点。"),
                tr("· 跨网络：两台设备用 EasyTier、Tailscale、ZeroTier 组网后，手填对方「本机地址」里标着 VPN 的那个 IP（局域网搜索跨不了网段）。连接超时多半是电脑防火墙没放行 TCP/UDP 47310，Windows 常把虚拟网卡当成「公用网络」。"),
                tr("· 自动连接：连上过的设备会被记住（按设备 ID，换了 IP 也认得），打开 App 时自动连上，断线后自动重连。"),
                tr("· 远程连接：在传音页最下方（默认收起）。两台设备不在同一网络时，打开后下载插件并登录同一个 Tailscale 账号，再从列表里选对方。"),
                tr("· 扫码：接收端打开「接收」后页面上有二维码，发送端点「扫码」即可连上，不用手填地址和配对码。"),
                tr("· 模式：页面顶部四选一——发送变声、接收注入、为对方变声（本机当推理节点）、请对方代为变声（本机太卡时把原声发给另一台手机，它变声后传回，本机注入目标应用）。后两种只在 MicMask 自有协议下可用。选发送会停掉接收，选接收会停掉发送；变声运行时接收的声音改为外放。"),
                tr("· 跨网络很卡：UDP 不通时声音走 TCP，延迟和断流都会多一些，接收缓冲会自动加大；Windows 防火墙放行 UDP 47310 后通常能切到 UDP。"),
            ) else listOf(
                tr("· 不加密：只在自己的 Wi-Fi 或手机热点里使用，公共网络下别人可能截获声音。"),
                tr("· 电脑端：装 MicYou 电脑端并打开，选它或填电脑 IP 即可；USB 连接时在电脑上执行 adb reverse tcp:8554 tcp:8554，再填 127.0.0.1。"),
                tr("· 手机之间：一台选「接收注入」模式（需要 Shizuku/ROOT/系统权限才能注入），另一台选「发送变声」后选它；建议连同一个 5 GHz Wi-Fi 或一台开热点。"),
                tr("· 暂不支持电脑 → 手机（MicYou 电脑端只收不发），后续版本提供。接收只支持 PCM，MicYou 安卓端（Opus）暂不能当发送端。"),
            )).joinToString("\n\n"), fontSize = 14.sp, lineHeight = 21.sp)
            TextButton(tr("知道了"), onClick = { help = false }, modifier = Modifier.fillMaxWidth(), colors = ButtonDefaults.textButtonColorsPrimary())
        }
    }
}

/* phone15：设置 › 其他 › 设备名称 入口已删除，改名只在传音页「高级 › 本机名称」（同一个对话框，功能不变） */

@Composable
private fun DeviceNameDialog(onDismiss: () -> Unit) {
    val ctx = LocalContext.current
    val ls by LinkHub.state.collectAsStateWithLifecycle()
    var v by remember { mutableStateOf(ls.name) }
    val clean = LinkHub.sanitizeName(v)
    WindowDialog(show = true, title = tr("设备名称"), summary = tr("局域网搜索和连接时对方看到的名字，最多 24 个字"), onDismissRequest = onDismiss) {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            TextField(value = v, onValueChange = { v = it.take(32) }, label = tr("设备名称"), singleLine = true, modifier = Modifier.fillMaxWidth())
            Text(if (clean.isEmpty()) tr("留空则用默认名称「{0}」", LinkHub.defaultDeviceName()) else if (clean != v.trim()) tr("将显示为「{0}」（已去掉不支持的符号）", clean) else tr("支持中英文、数字、空格和 _ . -"),
                fontSize = 13.sp, color = MiuixTheme.colorScheme.onSurfaceVariantSummary)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(tr("恢复默认"), onClick = { LinkHub.setDeviceName(""); toast(ctx, tr("已恢复默认名称")); onDismiss() }, modifier = Modifier.weight(1f))
                TextButton(tr("取消"), onClick = onDismiss, modifier = Modifier.weight(1f))
                TextButton(tr("保存"), onClick = {
                    val n = LinkHub.setDeviceName(clean)
                    toast(ctx, if (ls.rxOn && ls.rxPeer != null) tr("已保存，下次打开接收时生效") else tr("设备名称已改为「{0}」", n)); onDismiss()
                }, modifier = Modifier.weight(1f), colors = ButtonDefaults.textButtonColorsPrimary())
            }
        }
    }
}



// ------------------------------------------------------------------ 传音 › 远程连接（Tailscale，实验）（第 5 轮，同电脑版；alpha.17 起从设置挪到传音页）

/** 设置页：开关 → 首次说明（条款 / 隐私 / 商标）→ 下载插件（进度）→ 浏览器登录 → 显示 tailnet 地址；登出并删除插件 */
@Composable
internal fun TailscaleSetting() {
    val ctx = LocalContext.current
    val ts by LinkTailscale.state.collectAsStateWithLifecycle()
    var asking by remember { mutableStateOf(false) }
    val summary = MiuixTheme.colorScheme.onSurfaceVariantSummary
    val primary = MiuixTheme.colorScheme.primary
    fun open(u: String) = runCatching { ctx.startActivity(android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse(u)).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)) }
        .onFailure { toast(ctx, tr("没有可用的浏览器")) }
    Card(Modifier.fillMaxWidth().padding(LinkPad)) {
        SwitchPreference(checked = ts.enabled || asking, onCheckedChange = { on ->
            if (on) { if (!LinkTailscale.supported()) toast(ctx, tr("这台手机不是 64 位 arm64，插件没有对应版本")) else if (LinkTailscale.consented) LinkTailscale.enable() else asking = true }
            else { asking = false; LinkTailscale.disable() }
        }, title = tr("通过 Tailscale 远程连接"),
            summary = tr("两台设备不在同一网络（4G ↔ 家里 Wi-Fi）时也能传音。需要下载插件（不随安装包附带）并登录 Tailscale 账号或自建 Headscale；同一 Wi-Fi 下仍走直连。"))
        Column(Modifier.padding(start = 16.dp, end = 16.dp, bottom = 14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (asking) {
                Text(tr("开启前请了解"), fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                listOf(
                    tr("· 插件从 GitHub 发布页在线下载（大小以清单为准，下载时显示；国内会自动测速选镜像），按清单里的 SHA-256 校验后加载；不开就不下载、不联网。"),
                    tr("· 控制服务器（Tailscale 公司或你的 Headscale）会知道账号、设备名、系统、tailnet 地址、公网地址和在线状态；声音内容端到端加密（WireGuard + MicMask 自身加密），中继也看不到。"),
                    tr("· 遥测默认关闭：不向 log.tailscale.com 上传日志。节点在 App 进程里运行，App 被系统冻结或关掉时远程连接会断开。"),
                    tr("· 使用 Tailscale 托管服务即表示同意其服务条款与隐私政策。Tailscale 是 Tailscale Inc. 的商标，本功能不是 Tailscale 官方产品。"),
                ).forEach { Text(it, fontSize = 13.sp, color = summary) }
                Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                    Text(tr("服务条款"), fontSize = 14.sp, color = primary, modifier = Modifier.clickable { open(LinkTailscale.TERMS) })
                    Text(tr("隐私政策"), fontSize = 14.sp, color = primary, modifier = Modifier.clickable { open(LinkTailscale.PRIVACY) })
                }
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    TextButton(tr("取消"), onClick = { asking = false }, modifier = Modifier.weight(1f))
                    TextButton(tr("同意并开启"), onClick = { asking = false; LinkTailscale.setConsented(true); LinkTailscale.enable() }, modifier = Modifier.weight(1f), colors = ButtonDefaults.textButtonColorsPrimary())
                }
            }
            if (ts.enabled) {
                val c = when (ts.phase) { LinkTailscale.ERROR -> MiuixTheme.colorScheme.error; LinkTailscale.RUNNING -> primary; else -> summary }
                Text(when (ts.phase) {
                    LinkTailscale.RUNNING -> tr("在线 · tailnet {0}", ts.tailnet.ifEmpty { "?" })
                    LinkTailscale.ERROR -> tr("出错：{0}", ts.message)
                    else -> ts.message.ifEmpty { tr("准备中…") }
                }, fontSize = 14.sp, color = c)
                if (ts.phase == LinkTailscale.DOWNLOADING && ts.progress >= 0f) Text(tr("已下载 {0}%", (ts.progress * 100).toInt()), fontSize = 13.sp, color = summary)
                ts.loginUrl?.let { u ->
                    TextButton(tr("在浏览器中登录"), onClick = { open(u) }, modifier = Modifier.fillMaxWidth(), colors = ButtonDefaults.textButtonColorsPrimary())
                    Text(tr("登录完成后这里会自动变成「在线」。也可以复制网址到别的设备上登录（点这里复制）"), fontSize = 13.sp, color = summary,
                        modifier = Modifier.clickable { copyText(ctx, u, tr("登录网址已复制")) })
                }
                if (ts.phase == LinkTailscale.RUNNING) {
                    ts.ips.forEach { ip -> Text("$ip  ·  Tailscale", fontSize = 13.sp, color = summary, fontFamily = FontFamily.Monospace, modifier = Modifier.clickable { copyText(ctx, ip, tr("地址已复制")) }) }
                    if (ts.selfName.isNotEmpty()) Text(ts.selfName, fontSize = 13.sp, color = summary, fontFamily = FontFamily.Monospace)
                    Text(tr("tailnet 地址已并入传音页的「本机地址」和二维码；发送时可在「Tailscale 里的设备」里直接选。"), fontSize = 13.sp, color = summary)
                    if (ts.health.isNotEmpty()) Text(tr("提示：{0}", ts.health.joinToString("；")), fontSize = 13.sp, color = summary)
                }
                if (ts.phase == LinkTailscale.ERROR || ts.phase == LinkTailscale.NOT_PUBLISHED)
                    Text(tr("重试"), fontSize = 14.sp, color = primary, modifier = Modifier.clickable { LinkTailscale.enable() })
                if (ts.phase == LinkTailscale.PAUSED)
                    Text(tr("启动"), fontSize = 14.sp, color = primary, modifier = Modifier.clickable { LinkTailscale.enable() })
            }
            if (ts.notice.isNotEmpty()) Text(ts.notice, fontSize = 13.sp, color = MiuixTheme.colorScheme.error)
            var ctl by remember { mutableStateOf(LinkTailscale.controlUrl) }
            TextField(value = ctl, onValueChange = { ctl = it.trim().take(200) }, label = tr("控制服务器（留空 = Tailscale；自建 Headscale 填 https://…）"), singleLine = true, modifier = Modifier.fillMaxWidth(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri))
            if (ctl != LinkTailscale.controlUrl) Text(tr("保存（重新打开开关后生效）"), fontSize = 14.sp, color = primary, modifier = Modifier.clickable { LinkTailscale.setControlUrl(ctl); toast(ctx, tr("已保存")) })
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (ts.pluginVersion.isNotEmpty()) Text(tr("插件 {0} · 遥测上传：关", ts.pluginVersion), fontSize = 13.sp, color = summary)
                Spacer(Modifier.weight(1f))
                Text(tr("登出并删除插件"), fontSize = 14.sp, color = primary, modifier = Modifier.clickable { LinkTailscale.logoutAndRemove(); asking = false })
            }
        }
    }
}
