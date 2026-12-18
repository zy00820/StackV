@echo off
chcp 65001 >nul
setlocal EnableDelayedExpansion

where adb >nul 2>nul
if errorlevel 1 (
  echo 未找到 adb。请先下载 Android platform-tools，并把解压目录加入 PATH。
  echo 下载: https://dl.google.com/android/repository/platform-tools-latest-windows.zip
  pause
  exit /b 1
)

echo == 已连接的设备 ==
adb devices
echo 如果设备显示 unauthorized，请在手机上点「允许 USB 调试」并重试。
adb wait-for-device

for /f %%i in ('powershell -NoProfile -Command "Get-Date -Format yyyyMMdd-HHmmss"') do set TS=%%i
set OUT=stackv-cap-%TS%
mkdir "%OUT%"

echo 正在生成 bugreport（手机上弹出授权请点允许）...
adb bugreport "%OUT%\bugreport.zip"

echo 正在解压并查找 btsnoop 日志...
powershell -NoProfile -Command "Expand-Archive -Force -LiteralPath '%OUT%\bugreport.zip' -DestinationPath '%OUT%\bugreport'"
powershell -NoProfile -Command "Get-ChildItem -Path '%OUT%\bugreport' -Recurse -Filter 'btsnoop*' -File | Copy-Item -Destination '%OUT%'"

echo == 抓取结果：%OUT% ==
dir /b "%OUT%"
echo 把 %OUT% 目录里的 btsnoop_hci.log（及 .last）发给我分析即可。
pause
