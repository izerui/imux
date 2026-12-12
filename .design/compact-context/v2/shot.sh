#!/bin/bash
cd "$(dirname "$0")"
name=$1; [[ $1 =~ ^[0-9]+$ ]] && name=dir-$1
"/Applications/Google Chrome.app/Contents/MacOS/Google Chrome" --headless=new --user-data-dir=$(mktemp -d) --disable-gpu --hide-scrollbars --virtual-time-budget=2500 --force-device-scale-factor=2 --window-size=1440,900 --screenshot=shots/$1-$2.png "file://$PWD/$name.html?$3" >/dev/null 2>&1
