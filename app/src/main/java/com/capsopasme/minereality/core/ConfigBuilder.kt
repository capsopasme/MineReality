package com.capsopasme.minereality.core

import com.capsopasme.minereality.data.Node
import com.capsopasme.minereality.data.Settings
import com.capsopasme.minereality.data.VlessLink
import org.json.JSONArray
import org.json.JSONObject

/**
 * 生成 sing-box 1.14 配置。只用 1.14 新写法，避开 1.16 计划删除的字段。
 *
 * 省电相关的刻意取舍：
 * - 不做 sniff：所有流量都走代理，不需要按域名分流；DNS 按 53 端口劫持即可。
 * - 不开 find_process：分应用由系统内核完成。
 * - 无 urltest / clash_api / ntp / 规则集。
 */
object ConfigBuilder {

    /** TUN 地址刻意避开私有网段，否则排除局域网路由时会把 TUN 自己的 DNS 地址也排除掉。 */
    private const val TUN_INET4 = "198.18.0.1/30"
    private const val TUN_INET6 = "2001:2::1/126"
    /** TUN 自身所在网段：除 53 端口（已被劫持）外，发往这里的流量没有意义，不该经代理发到节点。 */
    private val TUN_SUBNETS = listOf("198.18.0.0/30", "2001:2::/126")

    private const val REMOTE_DNS = "1.1.1.1"

    // 不能包含回环地址：VpnService.Builder.excludeRoute 遇到回环直接抛 "Bad address"（回环本来也不走 TUN）。
    // 不含 100.64.0.0/10：运营商级 NAT 地址段不是局域网，排除它只会让发往运营商内网的流量绕过代理。
    private val PRIVATE_ROUTES = listOf(
        "10.0.0.0/8", "169.254.0.0/16",
        "172.16.0.0/12", "192.168.0.0/16", "224.0.0.0/4", "240.0.0.0/4",
        "fc00::/7", "fe80::/10", "ff00::/8",
    )

    /**
     * @param logFile 内核日志文件。默认只记 warn（极少写入），打开详细日志时记 debug。
     */
    fun build(node: Node, settings: Settings, logFile: String): String {
        val log = JSONObject()
            .put("level", if (settings.debugLog) "debug" else "warn")
            .put("timestamp", true)
            .put("output", logFile)
        val root = JSONObject()
            .put("log", log)
            .put("dns", dns(settings))
            .put("inbounds", JSONArray().put(tun(settings)))
            .put("outbounds", JSONArray().put(vless(node, settings)))
            .put("route", route(settings))
        // 不开 experimental.cache_file：开了 store_dns 后 DNS 缓存完全改走 bbolt 数据库（不再用内存 LRU），
        // 每条新响应一次写事务并 fsync 闪存，还会把全部查询过的域名明文落盘。
        // 本应用没有 selector / FakeIP / 规则集，用不到缓存文件；乐观缓存在纯内存下同样生效。
        return root.toString()
    }

    private fun dns(settings: Settings): JSONObject {
        val servers = JSONArray()
            // 应用的 DNS 查询经代理发往远端解析器（隧道已加密，用 TCP 即可，比 DoT/DoH 省一次 TLS）。
            .put(JSONObject().put("type", "tcp").put("tag", "remote").put("server", REMOTE_DNS).put("detour", "proxy"))
            // 只用来解析节点自身的域名，走系统解析器和真实网络。
            .put(JSONObject().put("type", "local").put("tag", "local"))
        val rules = JSONArray()
            // 部分应用反复发 ANY 查询，上游只会回 NOTIMP：本地直接回答，省掉经代理的往返。
            .put(JSONObject().put("query_type", JSONArray().put("ANY")).put("action", "predefined").put("rcode", "NOTIMP"))
        if (!settings.ipv6) {
            rules.put(
                JSONObject().put("query_type", JSONArray().put("AAAA")).put("action", "predefined").put("rcode", "NOERROR"),
            )
        }
        return JSONObject()
            .put("servers", servers)
            .put("rules", rules)
            .put("final", "remote")
            .put("strategy", if (settings.ipv6) "prefer_ipv4" else "ipv4_only")
            .put("optimistic", JSONObject().put("enabled", true))
    }

    private fun tun(settings: Settings): JSONObject {
        val tun = JSONObject()
            .put("type", "tun")
            .put("tag", "tun-in")
            // IPv6 地址始终加上：即使不代理 IPv6，也要让它进 TUN 被拒绝，防止绕过代理直连。
            .put("address", JSONArray().put(TUN_INET4).put(TUN_INET6))
            .put("auto_route", true)
            .put("stack", "mixed")
            // 每个 UDP 会话（xudp）各占一条到节点的连接；上游默认空闲 5 分钟才释放，缩短可少维持空闲连接。
            .put("udp_timeout", "1m")
        if (settings.bypassLan) {
            tun.put("route_exclude_address", JSONArray(PRIVATE_ROUTES))
        }
        return tun
    }

    private fun vless(node: Node, settings: Settings): JSONObject {
        // 旧版本导入时可能存成了标准 Base64：生成配置时也统一一次，已导入的节点不必重新导入
        val reality = JSONObject().put("enabled", true).put("public_key", VlessLink.normalizePublicKey(node.publicKey))
        if (node.shortId.isNotEmpty()) reality.put("short_id", node.shortId)
        val tls = JSONObject()
            .put("enabled", true)
            .put("server_name", node.sni)
            .put("utls", JSONObject().put("enabled", true).put("fingerprint", Node.normalizeFingerprint(node.fingerprint)))
            .put("reality", reality)
        return JSONObject()
            .put("type", "vless")
            .put("tag", "proxy")
            .put("server", node.server)
            .put("server_port", node.port)
            .put("uuid", node.uuid)
            .put("flow", Node.FLOW)
            .put("packet_encoding", "xudp")
            .put("tls", tls)
            .put("domain_resolver", "local")
            .apply {
                // 0 = 关闭内核层 TCP 保活：空闲连接不再发探测包，失效连接靠应用自己的超时/心跳发现
                if (settings.keepAliveMinutes <= 0) {
                    put("disable_tcp_keep_alive", true)
                } else {
                    put("tcp_keep_alive", "${settings.keepAliveMinutes}m")
                }
            }
    }

    private fun route(settings: Settings): JSONObject {
        val rules = JSONArray()
            .put(JSONObject().put("port", 53).put("action", "hijack-dns"))
            // 例如系统"自动"私人 DNS 会对 TUN 的 DNS 地址试探 853 端口：本地直接拒绝，不让它变成一次到节点的连接。
            .put(JSONObject().put("ip_cidr", JSONArray(TUN_SUBNETS)).put("action", "reject"))
        if (!settings.ipv6) {
            rules.put(JSONObject().put("ip_version", 6).put("action", "reject"))
        }
        if (settings.blockQuic) {
            rules.put(JSONObject().put("network", "udp").put("port", 443).put("action", "reject"))
        }
        return JSONObject()
            .put("rules", rules)
            .put("final", "proxy")
            .put("auto_detect_interface", true)
            .put("default_domain_resolver", "local")
    }
}
