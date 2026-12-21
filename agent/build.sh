#!/bin/bash
# Builds native libs + agent dex into the app's assets. Needs ANDROID_HOME with NDK 27 + build-tools 35.
set -e
cd "$(dirname "$0")"; A=../app/src/main/assets/agent; rm -rf "$A"; mkdir -p "$A"
SDK=${ANDROID_HOME:-/opt/android-sdk}; NDK=$(ls -d $SDK/ndk/*|tail -1); BT=$SDK/build-tools/35.0.0
CC=$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin
for t in aarch64:arm64-v8a:aarch64-linux-android24 armv7a:armeabi-v7a:armv7a-linux-androideabi24 x86_64:x86_64:x86_64-linux-android24; do
  IFS=: read _ abi tgt <<<"$t"; mkdir -p $A/$abi
  $CC/clang --target=$tgt -O2 -fPIC -shared -Wall -Wl,-z,max-page-size=16384 -Wl,--exclude-libs,ALL \
    -o $A/$abi/libspeedhack.so native/speedhack.c native/memscan.c -llog -ldl -lm
  $CC/llvm-strip $A/$abi/libspeedhack.so
done
rm -rf /tmp/agent_cls; mkdir -p /tmp/agent_cls
javac -nowarn -source 8 -target 8 -cp $SDK/platforms/android-35/android.jar -d /tmp/agent_cls java/sh/agent/*.java 2>&1 | grep -v warning || true
$BT/d8 --release --min-api 21 --output /tmp/agent_cls --lib $SDK/platforms/android-35/android.jar $(find /tmp/agent_cls -name '*.class')
cp /tmp/agent_cls/classes.dex $A/classes.dex
ls -R $A
