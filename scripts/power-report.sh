#!/system/bin/sh
# MineReality 功耗测量脚本（需要 root，在 Termux 里 su 后运行）。
#
#   sh power-report.sh start                 重置电量统计，开始一轮测量
#   sh power-report.sh report [包名...]      输出本轮各应用的 CPU / 唤醒锁 / 基带 / 估算耗电
#   sh power-report.sh doze                  强制进入深度休眠（Doze），用于测试休眠行为
#   sh power-report.sh undoze                退出强制休眠
#
# 默认对比 MineReality 与 NekoBox。建议流程：
#   1. 充电线拔掉，start
#   2. 锁屏放置 N 小时（或按固定流程使用）
#   3. report，保存输出；换另一个 VPN 重复，对比两份报告
#
# 报告同时保存到 /sdcard/Download/minereality-power-<时间>.txt

DEFAULT_PKGS="com.capsopasme.minereality moe.nb4a"
STATE=/data/local/tmp/minereality-power
OUT_DIR=/sdcard/Download

if [ "$(id -u)" != "0" ]; then
  echo "需要 root：请先执行 su" >&2
  exit 1
fi

# 中间文件里有全机的应用与唤醒记录：只给 root 读，用完即删
umask 077
mkdir -p "$STATE"
chmod 700 "$STATE"

uid_of() {
  # Android 12 起 dumpsys 输出 appId=，旧版本是 userId=
  dumpsys package "$1" 2>/dev/null | grep -m1 -E '(appId|userId)=' | sed -E 's/.*(appId|userId)=([0-9]+).*/\2/'
}

# 10123 -> u0a123
uid_tag() {
  app=$(( $1 % 100000 - 10000 ))
  echo "u0a$app"
}

proc_info() {
  # 输出该包所有进程的 PID、RSS、累计 CPU 时间
  for pid in $(pidof "$1" "$1:vpn" 2>/dev/null); do
    name=$(tr '\0' ' ' < /proc/$pid/cmdline 2>/dev/null)
    rss=$(grep VmRSS /proc/$pid/status 2>/dev/null | awk '{print $2" "$3}')
    threads=$(grep Threads /proc/$pid/status 2>/dev/null | awk '{print $2}')
    # 第 14、15 字段：用户态 / 内核态 CPU 时间（时钟滴答，通常 100Hz）
    ticks=$(awk '{print $14+$15}' /proc/$pid/stat 2>/dev/null)
    secs=$(awk -v t="$ticks" 'BEGIN{printf "%.1f", t/100}')
    echo "    进程 $pid $name  RSS=$rss  线程=$threads  累计CPU=${secs}s"
  done
}

case "$1" in
  start)
    dumpsys batterystats --reset >/dev/null
    date +%s > "$STATE/start"
    echo "已重置电量统计，开始时间 $(date '+%F %T')"
    echo "请拔掉充电线后按计划使用 / 锁屏，结束时运行：sh $0 report"
    ;;

  report)
    shift
    pkgs="${*:-$DEFAULT_PKGS}"
    now=$(date +%s)
    start=$(cat "$STATE/start" 2>/dev/null || echo "$now")
    elapsed=$(( now - start ))
    out="$OUT_DIR/minereality-power-$(date +%Y%m%d-%H%M%S).txt"
    {
      echo "== MineReality 功耗报告 $(date '+%F %T') =="
      echo "测量时长：$(( elapsed / 3600 ))h$(( elapsed % 3600 / 60 ))m"
      echo "设备：$(getprop ro.product.model)  系统：$(getprop ro.mi.os.version.name) Android $(getprop ro.build.version.release)"
      echo "电量：$(dumpsys battery | grep -m1 level | awk '{print $2}')%"
      echo
      dumpsys batterystats > "$STATE/bs.txt" 2>/dev/null
      echo "-- 整机 --"
      grep -m1 -E 'Time on battery' "$STATE/bs.txt"
      grep -m1 -E 'Screen off discharge' "$STATE/bs.txt"
      grep -m1 -E 'Mobile radio active:' "$STATE/bs.txt"
      echo
      for pkg in $pkgs; do
        uid=$(uid_of "$pkg")
        if [ -z "$uid" ]; then
          echo "-- $pkg：未安装，跳过"
          echo
          continue
        fi
        tag=$(uid_tag "$uid")
        echo "-- $pkg（uid $uid / $tag）--"
        # 估算耗电（Estimated power use 段里的 UID 行）
        grep -m1 -E "^ *UID $tag:" "$STATE/bs.txt" | sed 's/^ */    估算耗电 /'
        # 该 UID 段落的关键行
        awk -v tag="$tag" '
          $0 ~ "^  "tag":" {inblk=1; next}
          inblk && $0 ~ "^  u[0-9]+a?[0-9]*:|^  [0-9]+:" {inblk=0}
          inblk && /Mobile network|Mobile radio active|Wi-Fi network|Wake lock|Total cpu time|Foreground services|Cpu times|Proc |Total running|Wakeup alarm|Background for/ {print "    " $0}
        ' "$STATE/bs.txt" | sed 's/^     */    /' | head -40
        proc_info "$pkg"
        echo
      done
    } | tee "$out"
    rm -f "$STATE/bs.txt"
    echo "报告已保存：$out"
    ;;

  doze)
    dumpsys deviceidle force-idle
    ;;

  undoze)
    dumpsys deviceidle unforce
    ;;

  *)
    sed -n '2,13p' "$0"
    ;;
esac
