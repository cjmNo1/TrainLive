#!/usr/bin/env bash
# 逐阶段注入假票 → 抓通知内容 / 通知栏实况卡 / 状态栏胶囊
# 用法: ./tools/sweep.sh [kind] [phase...]
set -u
ADB="${ADB:-$HOME/Library/Android/sdk/platform-tools/adb}"
PKG=com.xiaoyu.trainlive
KIND="${1:-train}"
shift || true
PHASES=("$@")
[ ${#PHASES[@]} -eq 0 ] && PHASES=(before waiting checking running nearing arrived gone)

OUT="/tmp/tl-sweep/$KIND"
mkdir -p "$OUT"

echo "device: $($ADB shell getprop ro.product.model | tr -d '\r')  start $(date '+%H:%M:%S')"

for phase in "${PHASES[@]}"; do
  echo ""
  echo "===================== $KIND / $phase ====================="

  # 保前台，避免 12+ 禁止后台起前台服务
  $ADB shell am start -n $PKG/.MainActivity >/dev/null 2>&1
  sleep 0.6
  $ADB logcat -c >/dev/null 2>&1

  $ADB shell am broadcast -a $PKG.DEBUG_FIXTURE -p $PKG \
      --es cmd phase --es phase "$phase" --es kind "$KIND" >/dev/null 2>&1
  sleep 2.5

  echo "--- 通知内容 ---"
  $ADB shell dumpsys notification --noredact 2>&1 \
    | sed -n '/pkg=com.xiaoyu.trainlive user=UserHandle{0} id=3001/,/publicNotification/p' \
    | grep -E "android.title=|android.text=|is_live=|notification.live.type=|notification.live.capsule=|flags=" \
    | sed 's/^ *//' | head -8

  echo "--- Fixture ---"
  $ADB logcat -d -s Fixture:* 2>&1 | grep -E "注入阶段|Exception|失败" | tail -2

  # 收起 → 状态栏胶囊（BACK 比滑动手势可靠，不会误开快捷面板）
  $ADB shell input keyevent KEYCODE_BACK >/dev/null 2>&1
  $ADB shell input keyevent KEYCODE_HOME >/dev/null 2>&1
  sleep 1.4
  $ADB exec-out screencap -p > "$OUT/bar-$phase.png" 2>/dev/null
  # 展开通知栏 → 实况卡
  $ADB shell cmd statusbar expand-notifications >/dev/null 2>&1
  sleep 1.4
  $ADB exec-out screencap -p > "$OUT/shade-$phase.png" 2>/dev/null
  $ADB shell input keyevent KEYCODE_BACK >/dev/null 2>&1

  echo "--- shots --- $(ls -1 $OUT | grep -c "$phase") files"
done

echo ""
echo "done $(date '+%H:%M:%S')  → $OUT"
