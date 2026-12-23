# MineReality 设计规划

目标：在小米 13（HyperOS 3 / Android 16，KernelSU Next）上，做一个**极低功耗 + 极致稳定**的 VLESS-Reality 客户端。

原则：能交给系统内核做的不在用户态做；不需要的功能不编译进去；没有任何周期性后台活动。

---

## 1. 内核

- 锁定 **sing-box 1.14.10**（`libbox.properties`，核对源码提交而不只是标签；Go 版本与上游发布一致），CI 从源码编译 libbox AAR，只升 1.14.x 补丁版本。
- 编译标签只保留 `with_utls`（Reality 必需）、`with_gvisor`（TUN mixed 栈的 UDP）以及上游要求的 `http2legacy` 与链接标签；QUIC、WireGuard、Clash API、naive、Tailscale 等全部不编译。
- 只出 `arm64-v8a`，`-androidapi 33`。
- 配置只使用 1.14 新写法，避开 1.16 将删除的字段：不用 DNS 规则旧地址过滤字段、`strategy` 动作选项、`independent_cache`、`store_rdrc`、`download_detour`。
- 待 1.15 正式版后单独评估：新 TUN TCP/IP 栈（官方称能效与内存更优）、Android root auto_redirect。
- 许可证 GPL-3.0-or-later；遵守 sing-box 条款，不使用其名称或暗示关联。

## 2. 架构

- **VpnService + libbox**，不用 root 透明代理。系统"始终开启的 VPN"、状态栏 VPN 图标、热点、双开等都依赖标准 VpnService 路径。
- 进程拆分：
  - `:vpn` 进程：VpnService、libbox、TileService。不加载 UI 代码。
  - 主进程：Compose 界面。界面不可见时可被系统回收，不影响 VPN。
  - 进程间通信：libbox CommandServer/CommandClient（unix socket），界面不可见时断开，零轮询。

## 3. 已定决策

| # | 问题 | 决定 |
|---|---|---|
| 1 | 白名单内是否分流 | **全部走代理**。白名单本身即分流；不加载规则集。私有/局域网地址在内核层排除 |
| 2 | 传输与 IPv6 | **只支持 TCP + `xtls-rprx-vision`**；其他 `type` 导入时明确报错。IPv6 进 TUN 后立即拒绝、DNS 仅返回 IPv4；设置项"服务端支持 IPv6"默认关 |
| 3 | 节点 | **多节点手动切换**，所有节点放在一个 selector 中，切换不重建 TUN、只中断旧连接；无 urltest/自动选择，延迟测试仅手动 |
| 4 | 磁贴与外部控制 | v1 只有自带磁贴；M6 再加 signature 级权限保护的开关接口（需与 Assistant 同签名，否则 Assistant 走 root `am`） |
| 5 | root 增强 | 可选。检测到 root 时在设置里显示"一键优化"：免 VPN 授权弹窗、deviceidle 白名单、待机分组 active。一次性命令，不常驻 root 进程 |

## 4. 功能

### 4.1 VLESS-Reality
- 组合：TCP + `flow: xtls-rprx-vision` + uTLS（只允许 chrome / firefox / safari / edge，其余含 `random` / `randomized` 一律回落 chrome）+ Reality（`pbk` / `sid` / `sni` / `spx`），UDP 用 `xudp`。
- vision 与 mux 互斥 → 不提供 mux。
- sing-box 不支持 Xray 的 XHTTP 传输。
- 导入：`vless://` 链接（逐字段报错）、手动表单；扫码为可选。
- 订阅：v1 不做；以后若做也只手动刷新。

### 4.2 分应用白名单
- 只用 `VpnService.Builder.addAllowedApplication()`，白名单外流量不进 TUN。
- sing-box 配置中不写 `package_name` 规则，`find_process` 关闭。
- 坑与对策：
  - 已卸载包名 → 逐个 try/catch 并自动清理。
  - 共享 UID（特别是 `android.uid.system`）→ 列表中标注并禁止选择。
  - HyperOS 双开（user 999）不受主用户 VPN 影响 → 界面说明。
  - 系统下载管理器 `com.android.providers.downloads`、FCM 的 `com.google.android.gms` → 提示可按需加入。
  - 修改白名单需重建 TUN → 合并连续修改（防抖），只重建 TUN，内核尽量不重启。
  - `QUERY_ALL_PACKAGES`；图标懒加载；搜索、隐藏系统应用、已选置顶。

### 4.3 磁贴
- TileService 普通模式（控制中心打开时绑定）；可见期间订阅进程内状态，变化立刻重画（v0.5.1 起，见 §8）。
- 未授权时 `startActivityAndCollapse(PendingIntent)` 打开透明 Activity 调用 `VpnService.prepare()`。
- 状态：开 / 关；无节点时显示"未导入节点"，点击打开应用；点击后的"连接中/断开中"在服务给出新状态或 15 秒后回到真实状态。点击发明确的开/关。
- 锁屏：连接直接执行，断开先 `unlockAndRun`（v0.9.0）。
- 单色矢量图标；长按通过 `ACTION_QS_TILE_PREFERENCES` 打开 App。

### 4.4 其他必要功能
- 支持系统"始终开启的 VPN"（处理 null intent 启动），不用 BOOT_COMPLETED。
- `onRevoke`：被其他 VPN（如 NekoBox）抢占时干净退出、同步磁贴，不自动抢回。
- 默认屏蔽 QUIC（UDP 443），应用回落 TCP。
- `route_exclude_address` 排除私有/局域网地址（libbox 转为 `excludeRoute`）。
- DNS：真实 IP 模式（不用 FakeIP，避免频繁开关后应用缓存假地址）；DNS 经代理以 TCP 查询远端；启用 1.14 乐观缓存 `optimistic`（纯内存，不开 `cache_file`，见 §13）。
- 与 bindhosts 共存：解析先查 hosts，白名单应用仍生效（需实测确认）。
- 前台通知：IMPORTANCE_MIN 渠道、内容静态，不显示实时网速；网速只在界面可见时统计。
- 日志：默认 warn，内存环形缓冲，一键导出。

## 5. HyperOS 适配要点

| 问题 | 对策 |
|---|---|
| 省电策略 / 神隐模式 / 后台清理 | 首次引导设置"无限制"、自启动、最近任务加锁；root 时一键处理 |
| Android 14+ 前台服务类型 | `foregroundServiceType="systemExempted"` |
| Doze 挂起网络 | deviceidle 白名单；不做任何应用层心跳 |
| Wi-Fi ↔ 5G 切换后连接僵死 | 实现 libbox 默认网络监听；不调用 `setUnderlyingNetworks`（系统默认即跟随当前网络，见 §16）；切换后重置连接；所有出站 socket `protect()` |
| 双通道网络加速 / Wi-Fi 助理导致网络抖动 | 网络变化去抖（300–500 ms）；只跟随系统默认网络；引导建议关闭双通道 |
| 私人 DNS 严格模式 | 可用但丢失域名信息，设置页提示关闭 |
| VPN 被判"无网络" | 底层网络由系统自动跟随；内核启动成功后再 `establish()` |
| 状态栏 VPN 图标 | 标准 VpnService，sbicons_hyperos 自动识别 |
| 与 NekoBox 互斥 | 迁移期不要同时设为"始终开启" |

## 6. 功耗预算

- 待机时 App 自身产生的唤醒、wakelock、定时任务均为 0。
- 默认关闭：urltest、Clash API、NTP、实时统计、订阅定时更新、详细日志。
- TCP keep-alive 作为可调参数，实测后定默认值（无 mux 时每个连接各自保活）。
- 不设 Go 内存上限：libbox 只在开启 OOM killer 时才设置，而 OOM killer 会定时轮询内存，违背"零周期活动"。默认 GC 策略下堆约为存活对象的 2 倍，以 M5 实测 RSS 为准。
- 协议栈：1.14 默认 mixed；MTU 默认，保留 1500 选项。
- 测量：`dumpsys batterystats --reset` 后与 NekoBox 对比（8 h 待机 + 1 h 视频），看 UID 的 CPU 时间、wakelock、基带活跃时间；`dumpsys deviceidle force-idle` 测 Doze。

## 7. 里程碑

| 阶段 | 内容 |
|---|---|
| **M0** | CI 从 1.14.6 编译精简 libbox AAR（缓存）；APK 签名；arm64 单架构；占位界面验证内核可加载 |
| M1 | 单节点；`vless://` 导入；VpnService 连通；前台通知 |
| M2 | 白名单界面；内核分流；TUN 快速重建 |
| M3 | 磁贴（Active 模式、授权流程、锁屏） |
| M4 | 网络切换、始终开启 VPN、onRevoke、IPv6/DNS 泄漏测试、屏蔽 QUIC |
| M5 | 功耗测量与调优（keep-alive、内存上限、协议栈） |
| M6 | root 增强、多节点 UI 完善、延迟测试、扫码、Assistant 联动接口 |

## 8. 进展与实测修正

| 阶段 | 状态 |
|---|---|
| M0 | 完成：精简 libbox（arm64 AAR 约 19 MB），CI 缓存 + 正式签名 |
| M1 | 完成：真机连通 |
| M2 | 完成：白名单真机验证，重建 TUN 实测 0.22 s |
| M3 | 完成：磁贴真机验证 |
| M4 | 代码完成，待真机全项验证 |
| M5 | 进行中：TCP 保活可调 + 测量脚本 |
| v0.5.1 | 磁贴状态同步、服务生命周期、网络监听与本地 DNS 加固（见下） |
| v0.6.0 | 界面重做：扁平极简、森林绿、大开关居中（见 §10） |
| v0.7.0 | 遥控入口（Assistant 联动，见 §11） |
| v0.8.0 | 暴露风险审查后的加固：断网保护（见 §12）、指纹收紧、排除设备迁移、锁屏隐藏节点名等 |
| v0.9.0 | 全面审查后的修复：计费网络、DNS 缓存落盘、断网保护 DNS、界面状态同步等（见 §13） |
| v0.9.1 | 复查修复：配置损坏后无法写入、pbk 编码、启动失败残留快照、su 回滚、状态同步收尾（见 §14） |
| v0.9.2 | VPN 网络异步登记竞态、断网保护标记与回滚代际（见 §15） |
| v0.9.4 | 内核 1.14.10；第三份外部审查的逐条核对与修复（见 §16） |

实测后对原规划的修正：

- **本应用必须留在 VPN 内**：TUN system 栈由本进程的本地监听 socket 接管 TCP，回包需经 TUN 返回；排除本应用会导致所有 TCP 失败。内核出站 socket 都经 `protect()`，不受影响。
- **排除路由不能含回环地址**：`VpnService.Builder.excludeRoute(127.0.0.0/8)` 直接抛 `Bad address`。
- **TUN 地址避开私有网段**（198.18.0.1/30、2001:2::1/126），否则"局域网不走代理"会把 TUN 自身的 DNS 地址也排除掉。
- **不做 sniff**：DNS 按 53 端口劫持即可，省去每个连接的首包解析。
- **连接归属查询直接返回未知**：内核在安卓上默认对每个新连接做一次到 system_server 的 Binder 查询（仅用于连接列表展示）。
- **ANY 查询本地回 NOTIMP**：实测有应用每秒数十次 ANY 查询。
- **多节点切换先用整体重载**：实测 0.22 s 且不漏流量，暂不引入 selector + gRPC 客户端的复杂度。
- ~~不调用 `setMetered(false)`~~（v0.9.0 更正：targetSdk ≥ Q 时 VPN 默认按计费网络处理，必须调用 `setMetered(false)` 才跟随底层网络，见 §13）。
- **网络变化判定**：网络对象 / 网卡 / IPv4 地址任一变化才通知内核（换 Wi-Fi 热点时网卡名不变但网络对象变化；IPv6 临时地址轮换不触发重置）。

v0.5.1 修正：

- **磁贴改为普通模式**：Active 模式下控制中心开着时 `requestListeningState` 不再触发刷新（点了不变）；`:vpn` 进程意外退出时没人更新磁贴（一直显示已连接）；HyperOS 对 Active 磁贴支持也不稳定。普通模式每次打开控制中心都重新读真实状态，可见期间订阅状态变化；"已连接"再用系统中是否存在本应用的 VPN 网络校准。
- **开/关命令只在控制线程按序执行**，停止用 `stopSelfResult`，"关"排队时再来的"开"不会被吞掉；重复的开/关会重新报告当前状态。服务被系统直接销毁时也清理并回到"未连接"。
- **网络监听不处理 `onCapabilitiesChanged`**（移动网络下信号强度变化很频繁，与出站接口无关）；网卡未就绪时在监听线程延迟重试，不再在内核线程里睡眠等待。
- **本地 DNS 每次查询最多等 10 秒**，迟到的回调丢弃。
- **详细日志**：重载时超过 4 MB 重新开始。
- 已核对 1.14.6 源码：经代理的 TCP DNS 由内核复用同一条连接，无需改为 DoH。

## 9. M5 功耗测量方法

脚本：`scripts/power-report.sh`（root，Termux 中 `su` 后运行）。

1. 拔掉充电线，`sh power-report.sh start`
2. 按固定场景使用（例如锁屏 8 小时；或亮屏 1 小时视频）
3. `sh power-report.sh report`，报告自动存到 `/sdcard/Download/`
4. 换 NekoBox 用同样场景重复，对比两份报告

重点看：UID 估算耗电、Total cpu time、Wake lock、Mobile radio active，以及 `:vpn` 进程的 RSS 与累计 CPU。

可调参数：

| 参数 | 默认 | 说明 |
|---|---|---|
| TCP 保活 | 5 分钟（上游默认） | 每条到节点的连接空闲满该时长发一次探测，对端应答即重新计时（75 秒间隔只用于无应答重试），锁屏时会唤醒基带。可选 10 / 15 / 30 分钟或关闭（`disable_tcp_keep_alive`），按实测结果定默认值 |

## 10. 界面规范（v0.6.0）

- **配色**：全部中性灰阶，唯一的颜色是"已连接"的森林绿（浅色 #1F6F4A / 深色 #5CC98F）。不用壁纸取色、阴影和色调抬升；Material 组件的主色映射为正文色。深浅色跟随系统。
- **字体**：系统字体（字体模块照常生效）。字号阶梯：大标题 28 / 状态 22 / 正文 16 / 说明 13 / 脚注 12。
- **主页**：中间 184dp 圆形开关（未连接细圆环、连接中转动的弧、已连接绿色实心），下方状态与"节点 · 连接时长"，底部"节点""分应用代理"两个入口。点按轻震，连上确认震动，失败拒绝震动。
- **二级页**：节点（点选、长按删除、导入时自动读取剪贴板中的 vless 链接）、分应用、设置，统一为"返回 + 大标题 + 细分隔线列表"。
- **图标**：线条绘制，不引入图标库。
- **省电**：界面不可见时连接时长停止计时、动画停止、与服务的绑定断开；计时对齐整秒，只在可见时每秒刷新。连接时长由服务提供（连上时刻），切换节点不重置。

## 11. 遥控入口（v0.7.0，Assistant 联动）

`ControlReceiver`（`:vpn` 进程），受 signature 权限 `com.capsopasme.minereality.permission.CONTROL` 保护；root 发送不受限制，所以 Assistant 以 root 调用，两个应用无需同签名。

```sh
am broadcast -n com.capsopasme.minereality/.vpn.ControlReceiver \
  -a com.capsopasme.minereality.action.CONTROL --es cmd on|off|status -f 0x10000000
# → Broadcast completed: result=<code>, data="{"state":"STARTED","node":"…","error":"","killSwitch":true}"
```

- 只有 on / off / status，不做"切换"。on/off 等到真正连上/断开（最多 8 / 5 秒）才返回，结果就是真实状态。
- 结果码：1 成功，2 没有节点，3 没有 VPN 授权，4 系统拒绝后台启动前台服务，5 失败（data.error 为原因），6 超时，7 未知命令。从 1 开始：旧版本没有接收者时 am 打印 result=0 且无 data。
- 3 / 4 由调用方用 root 修复后重试一次：`appops set com.capsopasme.minereality ACTIVATE_VPN allow`（等同于用户在授权弹窗里点了确定）、`dumpsys deviceidle whitelist +com.capsopasme.minereality`（等同于"忽略电池优化"）。
- off 同时解除断网保护（包括 VPN 意外退出后残留的规则）；data.killSwitch 为规则当前是否生效。

## 12. 暴露面加固（v0.8.0）

对照 NekoBox 常见暴露点的审查结论与处理：

| 项 | 处理 |
|---|---|
| 本地 socks/http 入站、clash API | 从未开启；内核控制接口是私有目录里的 unix socket |
| VPN 进程被杀后白名单应用直连 | 断网保护（root iptables，见下）+ `START_STICKY` 自动重连 |
| uTLS 指纹 | 只允许四种主流浏览器指纹 |
| 设备间迁移带走节点凭据 | `dataExtractionRules` 排除全部数据（`allowBackup=false` 挡不住 Android 12+ 的设备迁移） |
| 节点用域名 | 节点列表提示：连接前经运营商 DNS 明文解析 |
| 私人 DNS 严格模式 | 设置页提示：查询直接发给该解析器，不经过远端 DNS |
| 复制日志 | 抹掉服务器/UUID/公钥/short id，剪贴内容标为敏感 |
| 锁屏 | 通知 `VISIBILITY_SECRET`，磁贴锁屏时不显示节点名 |
| 「打开并连接」入口 | 改为不导出的 activity-alias，其他应用无法让 VPN 连上 |
| TUN 地址上的 system 栈监听端口 | 不改：换 gvisor 栈费电。本机任何应用都能连到该端口（可被扫描发现）；未知连接不会被转发，上游 sing-tun 不关闭它们的句柄泄漏已在 1.14.10 修复 |
| 局域网 DNS 绕过劫持 | 路由层排除无法按端口区分；开启断网保护时由 iptables 拦截白名单应用发往非 tun 的 53/853（v0.9.0） |

### 断网保护

- 不用系统「屏蔽未使用 VPN 的连接」：它封锁 uid 0–99999 整段，放行名单只能按包名，VPN 连着时 root 进程与 adb shell 也断网。
- 改用 iptables（`filter` 表，链 `mr_ks` / `mr_ks_b`，`OUTPUT` 首条跳转）：只匹配白名单应用 UID（全局模式为 10000–29999），放行 `lo`、`tun+`，「局域网不走代理」时先拒绝 53/853 再放行私有地址，其余 `REJECT`。本应用 UID 永不拦截。
- 已知不覆盖：系统私人 DNS 的 DoT 连接属于 `AID_DNS`（所有应用共用），无法按应用拦截；严格模式下 VPN 断开期间域名查询会直接发给该解析器，「自动」模式在当前网络 DNS 支持加密时同理（设置页都会提示改为「关闭」）。
- 白名单应用的 SDK Sandbox UID（uid + 10000）与应用本身同等对待；全局模式覆盖 10000–29999。
- 写入：连上后（tun 已建立）与每次重载；用 `iptables-restore --noflush` 把规则和 `OUTPUT` 跳转放在同一次提交里替换。
- 移除：手动断开（界面、磁贴、通知、遥控、系统设置断开、被其他 VPN 接管）、关闭开关。意外退出与重连失败时保留，界面显示「断网保护中」并可一键解除。
- 是否生效看 `files/killswitch` 标记（记录开机次数，重启后自动失效，与 iptables 规则一致）。
- 开机到 VPN 连上之前不受保护。
- 连接中直接卸载本应用：没有机会移除规则，白名单应用会断网到下次重启（设置页有提示）。

## 13. 全面审查修复（v0.9.0）

对照外部审查报告逐条核对源码（sing-box 1.14.6 源码、AOSP 文档）后的处理：

| 项 | 处理 |
|---|---|
| 计费网络 | 补 `setMetered(false)`：此前 Wi-Fi 下白名单应用也被当成按流量计费 |
| `cache_file` + `store_dns` | 关闭。开启时 DNS 缓存完全走 bbolt（每条新响应一次写事务 + fsync），并把全部域名明文落盘；乐观缓存改为纯内存。旧 `cache.db` 启动时删除 |
| 内核配置快照 | libbox 每次启动/重载写 `files/configuration.json`（含完整凭据），用完即删 |
| gRPC 监听 | 不再调用 `CommandServer.start()`（本应用不用 CommandClient） |
| `udp_timeout` | 1 分钟（上游 5 分钟），每个 UDP 会话各占一条到节点的连接 |
| 发往 TUN 自身网段 | 除 53（已劫持）外直接拒绝，例如"自动"私人 DNS 对 853 的试探 |
| 断网保护 DNS | 局域网放行前先拒绝 53/853（v0.9.1 补 udp/853），VPN 断开后不再经路由器明文泄漏域名 |
| 白名单隔离 | 见下：白名单外的应用绑定 tun 经代理发出（真机复现），由断网保护的 iptables 一并拦截 |
| 主页状态 | 绑定前查服务是否在运行，不在就显示未连接（此前在后台被磁贴断开后回到主页仍显示已连接）；停止广播在已绑定时不覆盖 AIDL 状态 |
| 磁贴 | "已连接但系统没有 VPN 网络"时点击由服务原地重连（此前点不动）；过渡态超时在重新展开时重新安排；锁屏断开先解锁；删除无效的 `requestListeningState` |
| 二级页 | 未绑定时的重载改发 `ACTION_RELOAD`，不再静默丢失；切换/删除节点不再依赖未就绪的状态 |
| 配置读写 | 读-改-写同一把锁；读不出时不写入（此前一次读失败会清空全部节点），损坏文件另存为 `profile.json.bad` |
| 日志 | 换节点或关闭详细日志时重新开始；复制时也抹掉 SNI |
| 其他 | 未授权分支先进入前台再停止；遥控在连接失败时立即返回、解除残留断网保护时有超时；su 输出并发读取；链接备注宽松解析、`pbk`/`sid` 格式校验；下载管理器可勾选；功耗脚本兼容 `appId=`；主页时长只重组一行 |

审查中判断为不成立或不采纳的：logcat 泄漏（release 下 libbox 不写 logcat）；按 Light Doze 暂停（会关闭空闲连接、影响推送，上游也只处理深度休眠）；拦截 `AID_DNS`（会让所有应用断 DNS）；`exitForeground` 竞态（`startInternal` 会重新进入前台）。
`SO_BINDTODEVICE("tun0")` 绕过白名单：**真机已复现**（白名单外的 Termux 执行 `curl --interface tun0 https://ifconfig.me` 返回节点出口 IP）。
处理：断网保护开启且使用白名单时，iptables 增加链 `mr_ks_t`，`OUTPUT -o tun+` 只放行白名单 UID、本应用、`AID_DNS`(1051) 和无所属 socket 的内核包，其余 `REJECT`。
未开断网保护（无 root）时无法拦截，这是安卓内核行为，非 root 客户端普遍存在；全局模式下所有应用本就走 VPN，不涉及。

## 14. 复查修复（v0.9.1）

| 项 | 处理 |
|---|---|
| 配置文件损坏 | v0.9.0 读不出就拒绝写入，损坏后导入、改设置永远静默失效。改为另存 `profile.json.<时间>.bad` 后在空配置上写入 |
| 读配置 I/O 错误 | 重试一次，仍失败时 `Store.update` 返回 null；各页面保持原样并提示"保存失败"（不再拿空配置误判"节点删光"或重置开关） |
| Reality 公钥 | sing-box 只认无填充 base64url：导入时把标准 Base64 统一转换后校验，生成配置时也转换一次（兼容已导入的节点）。UUID 不校验：sing-vmess 会把非 UUID 字符串转成 UUIDv5 |
| 配置快照 | `configuration.json` 在内核解析配置前写入，删除改到 `finally`，启动/重载失败也不残留 |
| su 回滚 | 只有脚本跑了一半（退出码 3/4）才同步回滚；超时则先记标记、后台回滚（同进程 su 串行），不再把控制线程堵 20 秒；Broken pipe 不再误判为没有 root |
| 重载与 STICKY | 待执行的"开"也视为运行中，重载不会覆盖它的 `START_STICKY` |
| 停止广播 | 带上发生时刻，早于最近一次"开"的停止广播一律丢弃 |
| 冷启动连接 | 刚发出"开"的 3 秒内不把界面打回未连接，到时再确认一次 |
| 无 VPN 网络 | 主界面与遥控也按"已连接但系统无本应用 VPN 网络"处理：主页显示未连接，遥控 `on` 触发原地重连 |
| 其他 | AIDL 首个快照与广播同锁发送；`tunFd` 加 `@Volatile`；`VpnClient.start()` 捕获系统拒绝；设置页说明私人 DNS 不受断网保护；未连接或删光节点时删除节点会一并删除日志；删去节点页无用状态 |

未改：纯 IPv6 网络下临时地址轮换触发连接重置（改 IPv6 判定风险大于收益）。

## 15. 二次复查修复（v0.9.2）

| 项 | 处理 |
|---|---|
| VPN 网络异步登记 | `establish()` 返回时网络尚未进入系统网络列表（ConnectivityService 等 NetworkStack 异步建好 NetworkMonitor 后才登记）。服务在报告已连接/重载完成前等它出现（最多 1.5 秒）；主页、磁贴、遥控判断"已连接却无 VPN 网络"时，状态变化后 1.5 秒内不下结论，到时再核对。v0.9.1 在关闭断网保护时可能把刚连上误判为"VPN 网络已丢失" |
| 遥控 status | 与磁贴一致，按"已连接却无 VPN 网络"报告未连接 |
| 断网保护标记 | 拆成两个：「规则可能存在」（保守，只在确认移除成功后删；决定断开时是否移除、停止时是否显示断网保护中）和「确认已生效」（只在写入成功时创建；决定连接中是否提示未生效）。失败路径不再误删前者，不会留下孤儿规则；超时后也会立刻提示未生效 |
| 超时后台回滚 | 写入/移除各自递增代际；后台回滚拿到 su 锁后发现代际已变（之后已有新的写入或移除）就放弃，不会删掉新规则 |

## 16. 内核 1.14.10 与第三份外部审查（v0.9.4）

### 1.14.6 → 1.14.10

逐个提交核对，配置写法不需要改（`ccm` / `ocm` 服务被删除，我们没用；路由和 DNS 规则动作里的未知字段从忽略变成报错，我们没有）。需要跟着改的：

| 项 | 处理 |
|---|---|
| `PlatformInterface` 新增 `underAppStore()`（1.14.9） | 实现为 false，不实现无法编译 |
| 构建标签新增 `http2legacy`（1.14.10） | 跟随上游 |
| 上游用 Go 1.26.12 发布 | 此前 CI 按 `go.mod` 的最低要求装的是 **1.26.0**，没有任何补丁。改为在 `libbox.properties` 固定 |

直接受益的上游修复：

- system 栈不关闭未知 TCP 连接（句柄泄漏，§12 里记的那条）、TCP NAT 与流表在连接高峰后不释放内存；
- TCP DNS 复用到已经断掉的连接会卡住：空闲超过 10 秒（或服务器通告的时长）就换新连接。代价是空闲后的第一次查询多一次握手，应用随后的连接本来也要新建，不改用 DoH；
- Reality 校验失败时的伪装请求改为后台执行，不再拖住连接；uTLS 的 ALPS 扩展与 ALPN 不一致（可被识别）已修正；
- UDP 突发丢包。

另外：DNS 查询失败现在会以 error 级写进日志（含域名）。默认日志级别下也会出现，所以日志加了大小上限，见下表。

### 防止以后再踩

- `scripts/check-config.sh`：单元测试把全部开关组合下的配置写出来，CI 用**同版本、同标签**的 sing-box 逐份 `check`，弃用提示也算失败。升级内核时写法变了会直接在 CI 失败。
- `build-libbox.sh` 核对源码提交。以前只看 `build/sing-box` 目录在不在，改了版本号之后本地会把旧源码编成"新版本"。

### 采纳

| 审查项 | 处理 |
|---|---|
| 白名单为空 = 全局代理 | 改为必须明确打开「代理全部应用」。没选应用时界面、磁贴、遥控、始终开启都不连接并给出原因；「清空」要确认；运行中清空则断开。**从旧版本升级且一直没选应用的，需要重新选择一次** |
| 节点域名继承了 `ipv4_only` | 节点单独用 `prefer_ipv4` 并关闭乐观缓存。实测：只有 AAAA 记录的节点，旧配置解析为空，新配置能拿到地址 |
| `default_domain_resolver: local` | 改为 `remote`。当前没有用到它的地方，只防以后漏写 |
| 云元数据、链路本地、组播 | 路由规则始终拒绝，不发到节点 |
| 白名单浏览器按域名打不开路由器后台 | 「局域网不走代理」打开时，`lan`、`home.arpa`、`miwifi.com`、`tplogin.cn` 交给当前网络的 DNS |
| 断网保护重载有空窗 | 规则与跳转同一次提交。实测（高频重载时采样 `OUTPUT`）：旧写法 975 次里 219 次没挂上，新写法 612 次里 0 次 |
| 私人 DNS 只在设置页提示 | 主页也提示；设置页可用 root 一键关闭 |
| 复制日志漏掉域名节点的真实 IP | 公网 IP 一律换成编号（同一地址编号相同）；logcat 与遥控返回的错误同样处理 |
| 日志无上限、断开时关闭详细日志不删除 | 超过 4 MB 原地清空：平时搭休眠切换的便车检查，只有详细日志打开时每 5 分钟看一次；断开状态下关闭详细日志立即删除 |
| 启动途中被强杀会留下配置快照 | 服务创建时先清一次 |
| 切网空窗内解析节点域名立即报错 | 最多等 1 秒 |
| 同网卡换 IPv6 前缀不重置连接 | 原来的 /64 前缀全部消失才重置；临时地址轮换不触发 |
| 恢复 Doze 豁免阻塞控制线程 | 放到单独线程 |
| 无密钥时退回 debug 签名 | 构建失败；本地试装显式加参数 |
| 最近任务缩略图 | 节点页、设置页不进缩略图。不用 `FLAG_SECURE`：会连主动截屏和 Assistant 看屏幕一起禁掉 |
| 功耗脚本残留 | `umask 077`，用完删除中间文件 |

### 不采纳

| 审查项 | 原因 |
|---|---|
| 内置 `geosite-cn` / `geoip-cn` 国内直连 | 与"白名单即分流"的决定冲突（§3）。需要 sniff、规则集常驻内存与定期更新，费电且多一处会出错；直连流量还要先进用户态再出去 |
| 全局模式内置银行 / 政务黑名单 | 名单不可能完整，给人虚假的安全感。需要排除就用白名单 |
| 加 `sniff` | TCP 每个连接要等首包，服务器先说话的协议每次等满 300 毫秒。"不 sniff 节点就拿不到域名"不成立：1.14 里 sniff 的结果只用于本地规则匹配，不改写目标 |
| 局域网改由 sing-box 直连以拦 53/853 | 投屏、传文件都要过用户态；组播发现失效；白名单应用收不到局域网设备主动发来的连接。断网保护已经用 iptables 拦住 |
| 拦截隧道内的 853 | 应用自带的 DoT 是加密的、也从节点出去，不是泄漏 |
| 拦截 STUN / HTTPDNS | 都经隧道从节点发出，不暴露真实 IP |
| 调用 `setUnderlyingNetworks` | AOSP 文档：只有把 socket 绑定到指定 Network 时才需要。我们只做 `protect`，不调用时系统即时跟随默认网络；自己调用反而带上去抖的延迟。上游客户端也不调用 |
| Keystore 加密 `profile.json` | 文件在应用私有目录且随锁屏加密。防不住 root（root 能以本应用身份调用 Keystore），却多出密钥失效后节点全部丢失的可能 |
| 按网卡名精确匹配代替 `tun+` | 重建 TUN 时系统会在 tun0 / tun1 之间切换，写死名字会误断 |
| 被其他 VPN 接管时保留断网保护 | 既定设计：接管属于用户操作 |
| 改用 gvisor 栈 | 费电；促使改动的句柄泄漏已由上游修复 |
| 自定义远端 DNS、链式代理 | 超出"只做一件事"的范围。需要落地分离在服务端做 |
| 移除 `CHANGE_NETWORK_STATE` | 按 AOSP 源码确实用不到，但它是无感的普通权限；厂商系统若多做一次检查，去掉会让 VPN 完全无法启动，不值得 |
| 导入后清空剪贴板 | 那是用户自己的剪贴板内容 |

审查中的两处事实错误：KernelSU 按应用授权、没有"每次询问"的弹窗，所以 L-04 的二次弹窗不会出现；AOSP 的 `excludeRoute` 只拒绝回环地址和错误的前缀长度，组播与 `240.0.0.0/4` 不会抛异常。
