#!/bin/bash
# Installs KevinTV.apk on a Fire TV Stick over Wi-Fi.
#   ./install.sh <fire-stick-ip>        e.g. ./install.sh 192.168.1.42
# On the stick first: Settings > My Fire TV > Developer Options > ADB Debugging = ON
# (if Developer Options is missing: Settings > My Fire TV > About, click the device name 7 times).
# The IP is under Settings > My Fire TV > About > Network. Accept the "Allow USB debugging?" prompt on the TV.
set -euo pipefail
cd "$(dirname "$0")"
source .toolchain/env.sh
[ $# -ge 1 ] || { echo "Usage: ./install.sh <fire-stick-ip>"; exit 1; }
[ -f KevinTV.apk ] || ./build.sh
adb connect "$1:5555"
sleep 2
adb -s "$1:5555" install -r KevinTV.apk
echo "Installed. On the stick: Home > Apps (the three squares) > Kevin TV."
