#!/bin/bash
# usage: shot.sh <dir> <page> [agent]
cd "$(dirname "$0")"
"/Applications/Google Chrome.app/Contents/MacOS/Google Chrome" --headless=new --disable-gpu --hide-scrollbars --window-size=1440,900 --screenshot=design-demos/shot-dir-$1-p$2${3:+-$3}.png "file://$PWD/design-demos/dir-$1.html?p=$2&a=${3:-claude}" 2>/dev/null
