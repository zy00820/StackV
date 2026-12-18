#!/usr/bin/env bash
# macOS / Linux 一键抓取 Android 蓝牙 HCI 日志
set -e
export LC_ALL=C

if ! command -v adb >/dev/null 2>&1; then
  echo "未找到 adb。请先安装 Android platform-tools，并把 adb 所在目录加入 PATH。"
  echo "macOS: https://dl.google.com/android/repository/platform-tools-latest-darwin.zip"
  echo "Linux: https://dl.google.com/android/repository/platform-tools-latest-linux.zip"
  exit 1
fi

echo "== 已连接的设备 =="
adb devices
echo "如果设备显示 unauthorized，请在手机上点「允许 USB 调试」并重试。"
adb wait-for-device

TS=$(date +%Y%m%d-%H%M%S)
OUT="stackv-cap-$TS"
mkdir -p "$OUT"

echo "正在生成 bugreport（手机上弹出授权请点允许）..."
adb bugreport "$OUT/bugreport.zip"

echo "正在解压并查找 btsnoop 日志..."
unzip -q -o "$OUT/bugreport.zip" -d "$OUT/bugreport" || true
find "$OUT/bugreport" -iname 'btsnoop*' -type f -exec cp {} "$OUT/" \;

echo "== 抓取结果：$OUT =="
ls -lh "$OUT"
echo "把 $OUT 目录里的 btsnoop_hci.log（及 .last）发给我分析即可。"
