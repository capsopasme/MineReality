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
 *   sniff 要等每个连接的首包（最多 300 毫秒），服务器先说话的协议（SSH、IMAP）每次都会等满；
 *   得到的域名也只用于本地规则匹配，不会传给节点。
 * - 不开 find_process：分应用由系统内核完成。
 * - 无 urltest / clash_api / ntp。唯一的规则集是国内 IP 列表（见 [route]）。
 */
object ConfigBuilder {

    /** TUN 地址刻意避开私有网段，否则排除局域网路由时会把 TUN 自己的 DNS 地址也排除掉。 */
    private const val TUN_INET4 = "198.18.0.1/30"
    private const val TUN_INET6 = "2001:2::1/126"
    /** TUN 自身网段（上面两个地址所在的网段）。断网保护也用它认出从本应用 TUN 发出的包。 */
    const val TUN_NET4 = "198.18.0.0/30"
    const val TUN_NET6 = "2001:2::/126"

    /**
     * 进了 TUN 也绝不该发到节点的地址，本地直接拒绝。共同点是都不是公网地址：发给节点，
     * 到达的只会是节点机器自己的内网，恶意网页可以借隧道去访问那里的服务。
     * - TUN 自身网段：除 53 端口（已被劫持）外没有意义，例如系统"自动"私人 DNS 对 853 的试探；
     * - 私有地址：节点上的 Docker、同机房的其他主机。「局域网不走代理」打开时已在路由层排除，
     *   这里管的是关闭之后；AWS 的 IPv6 元数据地址（fd00:ec2::254）也在 fc00::/7 里；
     * - 100.64.0.0/10：运营商级 NAT 与云厂商内网，包括阿里云元数据 100.100.100.200；
     * - 链路本地（含云主机元数据 169.254.169.254）、组播、保留地址与广播：离开本机所在链路就没有意义，
     *   应用的设备发现（mDNS / SSDP）还会不停地在节点上开 UDP 会话。
     */
    private val NEVER_PROXY = listOf(
        TUN_NET4, TUN_NET6,
        "10.0.0.0/8", "172.16.0.0/12", "192.168.0.0/16", "fc00::/7",
        "100.64.0.0/10",
        "169.254.0.0/16", "fe80::/10",
        "224.0.0.0/4", "240.0.0.0/4", "ff00::/8",
    )

    /** 只在家里的路由器上才有意义的域名：交给当前网络的 DNS，否则按域名打不开路由器后台。 */
    private val LAN_DOMAINS = listOf("lan", "home.arpa", "miwifi.com", "tplogin.cn")

    private const val REMOTE_DNS = "1.1.1.1"
    private const val CHINA_IP = "china-ip"

    // 不能包含回环地址：VpnService.Builder.excludeRoute 遇到回环直接抛 "Bad address"（回环本来也不走 TUN）。
    // 不含 100.64.0.0/10：运营商级 NAT 地址段不是局域网，排除它只会让发往运营商内网的流量绕过代理
    // （进 TUN 后由 NEVER_PROXY 拒绝）。
    private val PRIVATE_ROUTES = listOf(
        "10.0.0.0/8", "169.254.0.0/16",
        "172.16.0.0/12", "192.168.0.0/16", "224.0.0.0/4", "240.0.0.0/4",
        "fc00::/7", "fe80::/10", "ff00::/8",
    )

    /**
     * @param logFile 内核日志文件。默认只记 warn（极少写入），打开详细日志时记 debug。
     * @param chinaIpFile 国内 IP 列表（sing-box 二进制规则集）的绝对路径。
     */
    fun build(node: Node, settings: Settings, logFile: String, chinaIpFile: String): String {
        val log = JSONObject()
            .put("level", if (settings.debugLog) "debug" else "warn")
            .put("timestamp", true)
            .put("output", logFile)
        val outbounds = JSONArray().put(vless(node, settings))
        // 只有用户选了直连才存在这个出口；默认情况下配置里没有任何能绕开节点的路
        if (settings.chinaDirect) outbounds.put(JSONObject().put("type", "direct").put("tag", "direct"))
        val root = JSONObject()
            .put("log", log)
            .put("dns", dns(settings))
            .put("inbounds", JSONArray().put(tun(settings)))
            .put("outbounds", outbounds)
            .put("route", route(settings, chinaIpFile))
        // 不开 experimental.cache_file：开了 store_dns 后 DNS 缓存完全改走 bbolt 数据库（不再用内存 LRU），
        // 每条新响应一次写事务并 fsync 闪存，还会把全部查询过的域名明文落盘。
        // 本应用没有 selector / FakeIP / 远程规则集，用不到缓存文件；乐观缓存在纯内存下同样生效。
        return root.toString()
    }

    private fun dns(settings: Settings): JSONObject {
        val servers = JSONArray()
            // 应用的 DNS 查询经代理发往远端解析器（隧道已加密，用 TCP 即可，比 DoT/DoH 省一次 TLS）。
            .put(JSONObject().put("type", "tcp").put("tag", "remote").put("server", REMOTE_DNS).put("detour", "proxy"))
            // 走系统解析器和真实网络：只用于节点自身的域名，以及 LAN_DOMAINS。
            .put(JSONObject().put("type", "local").put("tag", "local"))
        val rules = JSONArray()
            // 部分应用反复发 ANY 查询，上游只会回 NOTIMP：本地直接回答，省掉经代理的往返。
            .put(JSONObject().put("query_type", JSONArray().put("ANY")).put("action", "predefined").put("rcode", "NOTIMP"))
        if (!settings.ipv6) {
            rules.put(
                JSONObject().put("query_type", JSONArray().put("AAAA")).put("action", "predefined").put("rcode", "NOERROR"),
            )
        }
        if (settings.bypassLan) {
            rules.put(JSONObject().put("domain_suffix", JSONArray(LAN_DOMAINS)).put("action", "route").put("server", "local"))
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
            .put(
                "domain_resolver",
                JSONObject()
                    .put("server", "local")
                    // 不写就继承全局的 ipv4_only（那是给应用用的）：只有 AAAA 记录的节点域名会永远连不上
                    .put("strategy", "prefer_ipv4")
                    // 节点换了 IP 之后，乐观缓存会先拿过期地址去连一次
                    .put("disable_optimistic_cache", true),
            )
            .apply {
                // 0 = 关闭内核层 TCP 保活：空闲连接不再发探测包，失效连接靠应用自己的超时/心跳发现
                if (settings.keepAliveMinutes <= 0) {
                    put("disable_tcp_keep_alive", true)
                } else {
                    put("tcp_keep_alive", "${settings.keepAliveMinutes}m")
                }
            }
    }

    /**
     * 国内 IP 不经节点（防回国流量）：从国内连到节点、节点再连回国内，两段流量在边境上能互相对应，
     * 会增加节点被识别的风险。
     *
     * 只看目标 IP，不做 sniff：本应用用真实 IP 模式，每个连接本来就带着目标地址，
     * ECH、QUIC 分片、自定义协议都不影响判断。每个新连接只多一次内存里的二分查找。
     */
    private fun route(settings: Settings, chinaIpFile: String): JSONObject {
        val rules = JSONArray()
            .put(JSONObject().put("port", 53).put("action", "hijack-dns"))
            .put(JSONObject().put("ip_cidr", JSONArray(NEVER_PROXY)).put("action", "reject"))
        if (!settings.ipv6) {
            rules.put(JSONObject().put("ip_version", 6).put("action", "reject"))
        }
        if (settings.blockQuic) {
            rules.put(JSONObject().put("network", "udp").put("port", 443).put("action", "reject"))
        }
        // 放在 DNS 劫持之后：应用写死 223.5.5.5 之类的国内 DNS 时照样劫持、照常解析，而不是被拦掉
        rules.put(
            JSONObject().put("rule_set", CHINA_IP).apply {
                if (settings.chinaDirect) put("action", "route").put("outbound", "direct") else put("action", "reject")
            },
        )
        return JSONObject()
            .put(
                "rule_set",
                JSONArray().put(JSONObject().put("type", "local").put("tag", CHINA_IP).put("format", "binary").put("path", chinaIpFile)),
            )
            .put("rules", rules)
            .put("final", "proxy")
            .put("auto_detect_interface", true)
            // 目前没有用到它的地方（节点单独指定了解析器，远端 DNS 是 IP）。
            // 设成 remote：以后加了域名型的服务器又忘了指定时，走隧道解析，而不是悄悄发给运营商。
            .put("default_domain_resolver", "remote")
    }
}
