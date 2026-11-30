// Part of MicMask (GPL-3.0, see LICENSE at the repository root). Links tailscale.com (BSD-3-Clause).
package com.taocrypt.micmask.ts

import java.util.concurrent.ConcurrentHashMap

/*
 * 插件节点（TsNode）与传音协议（com.taocrypt.micmask.link.TsBridge）之间的桥：两端（手机、电脑）共用这一份适配层。
 * 文件名沿用 TsBridge.kt（以前这里是插件接口，已改名 TsNode，见 TsNode.kt）。
 * 方向：插件侧依赖协议接口（plugins → app/…/link），协议源码不依赖插件；编译时要把 app/…/link 的共享源码一起编进来
 *（电脑版、手机 App 本来就有；插件 CI 的 kotlinc 冒烟也一起编）。
 */

/**
 * 把 [node] 适配成共享协议的 [com.taocrypt.micmask.link.TsBridge]（快速返回、不抛异常，任意线程可调）：
 *  - [tailnetAddrs]：节点在线时本机 tailnet 地址（[ips]），并入「本机地址」与二维码；
 *  - [expose]：TCP + UDP 同号暴露到 tailnet（tailnet:port → 127.0.0.1:port），重复调用只暴露一次；
 *  - [route]：目标是 tailnet 地址（[isTailnet]）时用插件 dial 出本机代理端口（TCP 必须，UDP 失败则音频走 TCP），按 host:port 缓存；
 *  - [clear]：停用时撤掉全部 dial / expose。
 * 界面状态（下载、登录、轮询 peers）留在各端自己的代码里，通过 [running] / [ips] / [peers] 三个提供者告诉适配层。
 */
class TsLinkAdapter(
    val node: TsNode,
    private val running: () -> Boolean,
    private val ips: () -> List<String>,
    private val peers: () -> List<TsPeer>,
    private val log: (String) -> Unit = {},
) : com.taocrypt.micmask.link.TsBridge {
    private val routes = ConcurrentHashMap<String, com.taocrypt.micmask.link.TsBridge.Route>()
    private val exposed = ConcurrentHashMap.newKeySet<Int>()
    @Volatile private var cleared = false

    override val enabled: Boolean get() = !cleared && running()
    override fun tailnetAddrs(): List<String> = if (enabled) ips() else emptyList()

    override fun expose(port: Int): Boolean {
        if (cleared) return false
        if (!exposed.add(port)) return true
        return runCatching { node.expose(port, false); node.expose(port, true); true }
            .getOrElse { exposed.remove(port); log("暴露端口 $port 失败：${it.message}"); false }
    }

    override fun unexpose(port: Int) {
        if (exposed.remove(port)) { runCatching { node.unexpose(port, false) }; runCatching { node.unexpose(port, true) } }
    }

    override fun route(host: String, port: Int): com.taocrypt.micmask.link.TsBridge.Route? {
        if (!enabled || !isTailnet(host, peers())) return null
        val key = "$host:$port"
        routes[key]?.let { return it }
        return runCatching {
            val tcp = node.dial(host, port, false)
            val udp = runCatching { node.dial(host, port, true) }.getOrNull()
            com.taocrypt.micmask.link.TsBridge.Route("127.0.0.1", tcp, if (udp != null) "127.0.0.1" else null, udp ?: 0).also { routes[key] = it }
        }.onFailure { log("连 $host:$port 的本地代理建不起来：${it.message}") }.getOrNull()
    }

    /** 停用：撤掉所有 dial / expose；之后本适配器不再可用（重新上线时新建一个） */
    fun clear() {
        cleared = true
        routes.values.forEach { r -> runCatching { node.undial(r.tcpPort, false) }; if (r.udpHost != null) runCatching { node.undial(r.udpPort, true) } }
        exposed.forEach { runCatching { node.unexpose(it, false) }; runCatching { node.unexpose(it, true) } }
        routes.clear(); exposed.clear()
    }

    /** 已暴露的端口（日志 / 界面用） */
    fun exposedPorts(): Set<Int> = exposed.toSet()

    companion object {
        /** tailnet 地址或名字：CGNAT 100.64.0.0/10、Tailscale ULA fd7a:115c:a1e0::/48、*.ts.net、[peers] 里的名字 / MagicDNS 名 */
        fun isTailnet(host: String, peers: List<TsPeer> = emptyList()): Boolean {
            val h = host.trim().removePrefix("[").removeSuffix("]").lowercase()
            val v4 = h.split('.').mapNotNull { it.toIntOrNull() }
            if (v4.size == 4 && h.count { it == '.' } == 3 && v4[0] == 100 && v4[1] in 64..127) return true
            if (h.startsWith("fd7a:115c:a1e0:")) return true
            if (h.endsWith(".ts.net") || h.endsWith(".ts.net.")) return true
            return peers.any { p -> p.name.equals(h, true) || (p.dns.isNotEmpty() && p.dns.trimEnd('.').equals(h.trimEnd('.'), true)) }
        }

        /** tsnet 主机名：小写字母数字和连字符，≤ 63（tailnet 里显示、MagicDNS 名）；全是非 ASCII 时用 [fallback] */
        fun hostName(dev: String, fallback: String): String =
            dev.lowercase().map { if (it in 'a'..'z' || it in '0'..'9') it else '-' }.joinToString("").replace(Regex("-+"), "-").trim('-').take(63).ifEmpty { fallback }

        /** 发送端可选的 tailnet 设备（在线的排前面）：返回 (显示名, 连接地址)；地址优先 IPv4，其次 MagicDNS 名 */
        fun targets(peers: List<TsPeer>): List<Pair<String, String>> =
            peers.sortedWith(compareByDescending<TsPeer> { it.online }.thenBy { it.name })
                .mapNotNull { p -> val a = p.ips.firstOrNull { !it.contains(':') } ?: p.dns.trimEnd('.').ifEmpty { null } ?: p.ips.firstOrNull(); a?.let { p.name.ifEmpty { a } to it } }
    }
}
