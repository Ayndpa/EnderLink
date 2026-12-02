#!/bin/sh
# Builds libmc_steam_bridge.dylib (universal arm64 + x86_64). Run on macOS from the repo root.
set -e
SDK=third_party/steamworks/sdk
OUT=out/mac
mkdir -p "$OUT"
[ -f "$SDK/public/steam/steam_api.h" ] || { echo "Steamworks SDK missing: unzip it to $SDK"; exit 1; }

# jni.h: from a JDK if one is installed, else a copy placed in native/jni (not in git)
JNI_INC=native/jni
if [ -z "$JAVA_HOME" ] && /usr/libexec/java_home >/dev/null 2>&1; then JAVA_HOME=$(/usr/libexec/java_home); fi
if [ -n "$JAVA_HOME" ] && [ -f "$JAVA_HOME/include/jni.h" ]; then JNI_INC="$JAVA_HOME/include"; fi
[ -f "$JNI_INC/jni.h" ] || { echo "jni.h not found: install a JDK or copy any JDK's include/jni.h to native/jni/"; exit 1; }
clang++ -std=c++17 -O2 -dynamiclib -arch arm64 -arch x86_64 -mmacosx-version-min=11.0 \
  -fvisibility=hidden -Wall -Wno-unused-function -Wno-deprecated-declarations \
  -I"$SDK/public" -I"$JNI_INC" -Inative/jni/darwin \
  native/src/bridge.cpp -o "$OUT/libmc_steam_bridge.dylib" \
  -L"$SDK/redistributable_bin/osx" -lsteam_api \
  -Wl,-rpath,@loader_path -install_name @rpath/libmc_steam_bridge.dylib
cp "$SDK/redistributable_bin/osx/libsteam_api.dylib" "$OUT/"
codesign --force -s - "$OUT/libmc_steam_bridge.dylib"
lipo -info "$OUT/libmc_steam_bridge.dylib"
otool -L "$OUT/libmc_steam_bridge.dylib"
