#!/usr/bin/env bash
# 构建 imux 桌面监视器：swift build 后组装成 build/Imux Monitor.app，并做本机临时签名。
#
# 可选环境变量（GitHub Actions 打包时用，本机直接跑可以都不设）：
#   UNIVERSAL=1     同时编 Apple 芯片（arm64）与 Intel（x86_64），打成一个两边都能跑的通用版
#   APP_VERSION     写进应用的版本号（CFBundleShortVersionString），如 1.0
#   APP_BUILD       写进应用的构建号（CFBundleVersion），如流水线的运行序号
#   SIGN_IDENTITY   签名身份；不设为临时签名（-）。以后有了苹果开发者证书，填「Developer ID Application: …」即可
set -euo pipefail
cd "$(dirname "${BASH_SOURCE[0]}")"

if [[ "${UNIVERSAL:-}" == "1" ]]; then
  arch_flags=(--arch arm64 --arch x86_64)
else
  arch_flags=()
fi
swift build -c release ${arch_flags[@]+"${arch_flags[@]}"}
bin="$(swift build -c release ${arch_flags[@]+"${arch_flags[@]}"} --show-bin-path)/ImuxMonitor"
app="build/Imux Monitor.app"

rm -rf "$app"
mkdir -p "$app/Contents/MacOS" "$app/Contents/Resources"
cp "$bin" "$app/Contents/MacOS/ImuxMonitor"
cp Resources/Info.plist "$app/Contents/Info.plist"
cp -R Resources/*.lproj "$app/Contents/Resources/"

# 应用图标是 imux 插件自己的图标，由 scripts/make-app-icon.swift 生成
cp Resources/AppIcon.icns "$app/Contents/Resources/AppIcon.icns"
/usr/libexec/PlistBuddy -c "Add :CFBundleIconFile string AppIcon" "$app/Contents/Info.plist"
if [[ -n "${APP_VERSION:-}" ]]; then
  /usr/libexec/PlistBuddy -c "Set :CFBundleShortVersionString $APP_VERSION" "$app/Contents/Info.plist"
fi
if [[ -n "${APP_BUILD:-}" ]]; then
  /usr/libexec/PlistBuddy -c "Set :CFBundleVersion $APP_BUILD" "$app/Contents/Info.plist"
fi

codesign --force --options runtime --sign "${SIGN_IDENTITY:--}" "$app"

echo "已生成：$PWD/$app"
