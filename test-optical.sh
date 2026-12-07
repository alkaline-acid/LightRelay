#!/usr/bin/env bash
set -euo pipefail
cd -- "$(dirname -- "${BASH_SOURCE[0]}")"
: "${ZXING_JAR:?Set ZXING_JAR to ZXing core 3.5.3}"
classes="$(mktemp -d)"
trap 'rm -rf -- "$classes"' EXIT
javac --release 11 -cp "$ZXING_JAR" -d "$classes" \
    app/src/main/java/net/lightrelay/qr/{Protocol,Optical,Inbox,Playback}.java tests/OpticalTest.java
java -cp "$classes:$ZXING_JAR" net.lightrelay.qr.OpticalTest
