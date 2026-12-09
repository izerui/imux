#!/bin/bash
# usage: shot.sh <dir> <name> <query>
cd "$(dirname "$0")"
"/Applications/Google Chrome.app/Contents/MacOS/Google Chrome" --headless=new --disable-gpu --hide-scrollbars --window-size=1440,900 --screenshot=design-demos/shot-dir-$1-$2.png "file://$PWD/design-demos/dir-$1.html?$3" 2>/dev/null
