#!/usr/bin/env bash
set -euo pipefail

extension="$(cd "${1:?Media3 decoder module JNI directory required}" && pwd)"
toolchain="$(cd "${2:?Android NDK LLVM toolchain directory required}/bin" && pwd)"
output="${3:?AAR JNI library destination required}"
abi="${4:?Android ABI required}"
case "$abi" in
    arm64-v8a) target=aarch64-linux-android ;;
    armeabi-v7a) target=armv7a-linux-androideabi ;;
    x86_64) target=x86_64-linux-android ;;
    x86) target=i686-linux-android ;;
    *) exit 2 ;;
esac

project="$(cd "$(dirname "$0")" && pwd)"
source="$extension/ffmpeg"
libraries="$source/android-libs/$abi"
mkdir -p "$output/$abi"
make -C "$libraries" install-headers INCDIR="$libraries/include" PKGCONFIGDIR="$libraries/pkgconfig"
objects="$libraries/orion-objects"
mkdir -p "$objects"
"$toolchain/clang++" --target="${target}31" -std=c++17 -O2 -fPIC -I"$libraries/include" \
    -c "$extension/ffmpeg_jni.cc" -o "$objects/ffmpeg_jni.o"
"$toolchain/clang++" --target="${target}31" -std=c++17 -O2 -fPIC -I"$libraries/include" \
    -c "$project/src/main/cpp/vc1.cpp" -o "$objects/vc1.o"
"$toolchain/clang++" --target="${target}31" -std=c++17 -O2 -fPIC -shared -static-libstdc++ \
    -Wl,-soname,libffmpegJNI.so -Wl,--gc-sections -Wl,--strip-debug -Wl,-Bsymbolic -Wl,-z,max-page-size=16384 \
    "$objects/ffmpeg_jni.o" "$objects/vc1.o" \
    "$libraries/libswscale.a" "$libraries/libswresample.a" "$libraries/libavcodec.a" "$libraries/libavutil.a" \
    -landroid -llog -o "$output/$abi/libffmpegJNI.so"
