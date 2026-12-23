# MineReality

极低功耗、极致稳定的 Android VPN 客户端，只做一件事：**VLESS + Reality**。

- 内核：sing-box 1.14.x（精简编译的 libbox，只含 Reality 所需功能）
- 目标设备：小米 13 / HyperOS 3（Android 16），arm64-v8a，minSdk 33
- 分应用白名单（系统内核分流，白名单外流量不进 VPN）
- 状态栏快捷开关磁贴
- 防回国流量：走代理的应用访问国内 IP 时默认拦截，可改为直连；只看目标 IP，不受 ECH / QUIC 分片影响（见 docs/PLAN.md §17）
- 断网保护（root）：VPN 意外断开时白名单应用断网，不会直连（见 docs/PLAN.md §12）
- 可被 [Assistant](https://github.com/capsopasme/Assistant) 用语音打开 / 关闭（root 遥控入口，见 docs/PLAN.md §11）

完整设计与 HyperOS 适配要点见 [docs/PLAN.md](docs/PLAN.md)。

## 构建

CI（GitHub Actions）会自动编译 libbox 并打包 APK，产物在每次运行的 Artifacts 里；推送 `v*` 标签会发布 Release。

发布签名需要在仓库 Settings → Secrets and variables → Actions 中设置：

| Secret | 内容 |
|---|---|
| `KEYSTORE_BASE64` | keystore 文件的 base64（`base64 -w0 release.jks`） |
| `KEYSTORE_PASSWORD` | keystore 密码 |
| `KEY_ALIAS` | 密钥别名 |
| `KEY_PASSWORD` | 密钥密码 |

未设置时 release 构建直接失败，不会退回 debug 签名（遥控接口靠签名鉴权，debug 签名人人都有）。

本地构建：

```sh
scripts/build-libbox.sh      # 需要 Go 1.21+、JDK 17+、Android SDK 与 NDK 28.0.13004108；Go 工具链会自动切到固定版本
./gradlew testReleaseUnitTest && scripts/check-config.sh   # 用同版本内核校验生成的配置
scripts/update-geoip.sh      # 发新版本前更新国内 IP 列表（App 自己不联网更新）
./gradlew assembleRelease    # 没有发布签名、只想本地试装时加 -PallowDebugSigning=true
```

## 许可证

GPL-3.0-or-later（与 sing-box 相同）。本项目与 sing-box 官方无关联。
