#!/usr/bin/env bash
# TrainLive 实况阶段测试驱动（需 debug 包 + USB 调试）
#
#   ./tools/adb-phase-test.sh before            # 出发前 · 待发车
#   ./tools/adb-phase-test.sh waiting           # 出发前 · 候车中
#   ./tools/adb-phase-test.sh checking          # 检票 · 正在检票
#   ./tools/adb-phase-test.sh running           # 途中 · 运行中
#   ./tools/adb-phase-test.sh nearing           # 快到站 · 即将到站
#   ./tools/adb-phase-test.sh arrived           # 到站 · 已到站
#   ./tools/adb-phase-test.sh boarding flight   # 航班登机
#   ./tools/adb-phase-test.sh expire            # 真实时序：到站 → 15 分钟后自动撤下（约 11 分钟）
#   ./tools/adb-phase-test.sh all               # 火车 6 个阶段连拍
#   ./tools/adb-phase-test.sh dump              # 打印当前注入的行程与融合状态
#   ./tools/adb-phase-test.sh clear             # 清理注入数据与通知
#
# 产物：shots/<phase>-shade.png（通知栏展开）/ shots/<phase>-lock.png（锁屏）/ <phase>.log
set -uo pipefail

PKG=com.xiaoyu.trainlive
ACTION=$PKG.DEBUG_FIXTURE
SHOTS=${SHOTS:-shots}
ADB=${ADB:-adb}
[ -n "${ADB_SERIAL:-}" ] && ADB="$ADB -s $ADB_SERIAL"

mkdir -p "$SHOTS"

say() { printf '\n\033[1m== %s\033[0m\n' "$*"; }

require_device() {
  $ADB wait-for-device
  local manuf sdk
  manuf=$($ADB shell getprop ro.product.manufacturer | tr -d '\r')
  sdk=$($ADB shell getprop ro.build.version.sdk | tr -d '\r')
  say "设备：$manuf / SDK $sdk"
  case "$manuf" in
    *[Mm]eizu*) echo "✓ 魅族，走 Flyme 实况分支（胶囊 + 锁屏卡片）" ;;
    *)          echo "! 非魅族：只会走 showFallback 常驻通知，实况胶囊测不到" ;;
  esac
}

broadcast() { $ADB shell am broadcast -a "$ACTION" -p "$PKG" "$@" >/dev/null; }

# 关键：广播到达时 App 在后台，Android 12+ 不允许后台启动前台服务。
# 注入后把 App 拉到前台，让 MainActivity.onResume 的 startIfActive 合法拉起服务，
# 再按 Home 退到后台（前台服务不受影响），这样锁屏/通知栏都能看到。
foreground() {
  $ADB shell input keyevent KEYCODE_WAKEUP >/dev/null 2>&1
  $ADB shell svc power stayon true >/dev/null 2>&1
  $ADB shell am start -W -n "$PKG/.MainActivity" >/dev/null 2>&1
  sleep 2.5
  $ADB shell input keyevent KEYCODE_HOME >/dev/null 2>&1
  sleep 1
}

shot_shade() {
  $ADB shell cmd statusbar expand-notifications >/dev/null 2>&1
  sleep 1.2
  $ADB exec-out screencap -p > "$SHOTS/$1-shade.png"
  $ADB shell cmd statusbar collapse >/dev/null 2>&1
  echo "  → $SHOTS/$1-shade.png"
}

shot_lock() { # 锁屏需无密码/无图案
  $ADB shell input keyevent KEYCODE_SLEEP >/dev/null 2>&1
  sleep 1
  $ADB shell input keyevent KEYCODE_WAKEUP >/dev/null 2>&1
  sleep 1.5
  $ADB exec-out screencap -p > "$SHOTS/$1-lock.png"
  echo "  → $SHOTS/$1-lock.png"
  $ADB shell input keyevent KEYCODE_MENU >/dev/null 2>&1
}

dump_log() { $ADB logcat -d -s Fixture TripMonitor LiveCapsule > "$SHOTS/$1.log" 2>/dev/null; }

run_phase() { # $1=phase $2=kind
  local phase=$1 kind=${2:-train}
  say "阶段 $phase ($kind)"
  $ADB logcat -c
  broadcast --es cmd phase --es phase "$phase" --es kind "$kind"
  foreground
  dump_log "$phase"
  grep -E "注入阶段|刷新胶囊|撤下实况" "$SHOTS/$phase.log" | tail -4
  shot_shade "$phase"
  shot_lock "$phase"
}

# 真实时序验证「到站三阶段 + 自动撤下」：
# 注入一个 90 秒后到站的行程 → 立刻看「即将到站」→ 到点 +8s 看「已到站」
# → 之后每 30s 轮询通知是否消失（arr+15min 内应撤下）。
run_expire() {
  say "真实时序：到站 → 自动撤下"
  local now dep arr
  now=$(( $($ADB shell date +%s | tr -d '\r') ))
  dep=$(( (now - 6000) * 1000 ))
  arr=$(( (now + 90) * 1000 ))
  $ADB logcat -c
  broadcast --es cmd trip --es no G9999 --el dep "$dep" --el arr "$arr"
  foreground
  dump_log expire
  shot_shade expire-nearing
  echo "  等到点（90s）…"
  sleep 95
  shot_shade expire-arrived
  local i=0
  while [ $i -lt 26 ]; do
    if ! $ADB shell dumpsys notification --noredact 2>/dev/null | grep -q "G9999"; then
      echo "  ✓ 通知已撤下（到站后约 $(( i * 30 )) 秒）"
      shot_shade expire-gone
      return 0
    fi
    sleep 30
    i=$((i + 1))
  done
  echo "  ! 13 分钟后通知仍在，未自动撤下"
  shot_shade expire-stuck
}

case "${1:-}" in
  all)
    require_device
    for p in before waiting checking running nearing arrived; do run_phase "$p" train; done
    ;;
  expire)
    require_device
    run_expire
    ;;
  clear)
    require_device
    broadcast --es cmd clear
    say "已清理注入数据与通知"
    ;;
  dump)
    require_device
    $ADB logcat -c
    broadcast --es cmd dump
    sleep 1
    $ADB logcat -d -s Fixture
    ;;
  ""|-h|--help)
    sed -n '2,20p' "$0"
    ;;
  *)
    require_device
    run_phase "$1" "${2:-train}"
    ;;
esac
