#!/bin/sh
# Builds libmc_eos_bridge.dylib (universal arm64 + x86_64). Run on macOS from the repo root.
set -e
SDK=third_party/eos/SDK
OUT=out/mac
mkdir -p "$OUT"
[ -f "$SDK/Include/eos_sdk.h" ] || { echo "EOS SDK missing: unzip the EOS C SDK so that $SDK/Include exists"; exit 1; }

# jni.h: from a JDK if one is installed, else a copy placed in native/jni (not in git)
JNI_INC=native/jni
if [ -z "$JAVA_HOME" ] && /usr/libexec/java_home >/dev/null 2>&1; then JAVA_HOME=$(/usr/libexec/java_home); fi
if [ -n "$JAVA_HOME" ] && [ -f "$JAVA_HOME/include/jni.h" ]; then JNI_INC="$JAVA_HOME/include"; fi
[ -f "$JNI_INC/jni.h" ] || { echo "jni.h not found: install a JDK or copy any JDK's include/jni.h to native/jni/"; exit 1; }

# the SDK's dylib carries an @rpath install name; ship it next to ours and load from @loader_path
clang++ -std=c++17 -O2 -dynamiclib -arch arm64 -arch x86_64 -mmacosx-version-min=11.0 \
  -fvisibility=hidden -Wall -Wno-unused-function -Wno-deprecated-declarations \
  -I"$SDK/Include" -I"$JNI_INC" -Inative/jni/darwin \
  native/src/bridge_eos.cpp -o "$OUT/libmc_eos_bridge.dylib" \
  "$SDK/Bin/libEOSSDK-Mac-Shipping.dylib" \
  -Wl,-rpath,@loader_path -install_name @rpath/libmc_eos_bridge.dylib
codesign --force -s - "$OUT/libmc_eos_bridge.dylib"
lipo -info "$OUT/libmc_eos_bridge.dylib"
otool -L "$OUT/libmc_eos_bridge.dylib"
