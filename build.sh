#!/bin/sh
# Compila MidiNewlineFixer.jar (bytecode Java 8, richiede JDK 9+ nel PATH)
set -e
cd "$(dirname "$0")"
rm -rf build
mkdir -p build/classes
javac -encoding UTF-8 --release 8 -d build/classes *.java
if [ -d assets ]; then
    mkdir -p build/classes/assets
    cp assets/icon-*.png build/classes/assets/ 2>/dev/null || true
fi
jar cfe MidiNewlineFixer.jar MidiNewlineFixer -C build/classes .
rm -rf build
echo "MidiNewlineFixer.jar compilato."
