#!/usr/bin/env bash
# 构建 imux 桌面监视器：swift build 后组装成 build/Imux Monitor.app，并做本机临时签名。
set -euo pipefail
cd "$(dirname "${BASH_SOURCE[0]}")"

swift build -c release
bin="$(swift build -c release --show-bin-path)/ImuxMonitor"
app="build/Imux Monitor.app"

rm -rf "$app"
mkdir -p "$app/Contents/MacOS" "$app/Contents/Resources"
cp "$bin" "$app/Contents/MacOS/ImuxMonitor"
cp Resources/Info.plist "$app/Contents/Info.plist"
cp -R Resources/*.lproj "$app/Contents/Resources/"

# 应用图标是 imux 插件自己的图标，由 scripts/make-app-icon.swift 生成
cp Resources/AppIcon.icns "$app/Contents/Resources/AppIcon.icns"
/usr/libexec/PlistBuddy -c "Add :CFBundleIconFile string AppIcon" "$app/Contents/Info.plist"
codesign --force --sign - "$app"

echo "已生成：$PWD/$app"
