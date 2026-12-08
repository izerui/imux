#!/usr/bin/env bash
# 把 build/Imux Monitor.app 做成安装包 build/ImuxMonitor.dmg：打开后把应用拖到旁边的「应用程序」即装好。
# 先运行 ../build-app.sh。用法（在 desktop/macos 下）：scripts/make-dmg.sh
set -euo pipefail
cd "$(dirname "${BASH_SOURCE[0]}")/.."

app="build/Imux Monitor.app"
dmg="build/ImuxMonitor.dmg"
[[ -d "$app" ]] || { echo "找不到 $app，先运行 ./build-app.sh" >&2; exit 1; }

staging="$(mktemp -d)"
trap 'rm -rf "$staging"' EXIT
cp -R "$app" "$staging/"
ln -s /Applications "$staging/Applications"

rm -f "$dmg"
hdiutil create -volname "Imux Monitor" -srcfolder "$staging" -fs HFS+ -format UDZO -ov "$dmg" >/dev/null
(cd build && shasum -a 256 ImuxMonitor.dmg > ImuxMonitor.dmg.sha256)

echo "已生成：$PWD/$dmg"
