#!/usr/bin/env bash
set -euo pipefail

source_dir="$(cd "${1:?FFmpeg source directory required}" && pwd)"
toolchain="$(cd "${2:?Android NDK LLVM toolchain directory required}/bin" && pwd)"
abi="${3:?Android ABI required}"
case "$abi" in
    arm64-v8a) arch=aarch64; target=aarch64-linux-android ;;
    armeabi-v7a) arch=arm; target=armv7a-linux-androideabi ;;
    x86_64) arch=x86_64; target=x86_64-linux-android ;;
    x86) arch=x86; target=i686-linux-android ;;
    *) exit 2 ;;
esac

library_dir="$source_dir/android-libs/$abi"
mkdir -p "$library_dir"
cd "$library_dir"
asm=()
if [[ "$abi" == x86 ]]; then
    asm+=(--disable-asm)
elif [[ "$arch" == x86* ]]; then
    asm+=(--disable-x86asm)
fi
"$source_dir/configure" \
    --target-os=android --arch="$arch" --enable-cross-compile \
    --cc="$toolchain/clang --target=${target}31" --ar="$toolchain/llvm-ar" \
    --ranlib="$toolchain/llvm-ranlib" --nm="$toolchain/llvm-nm" \
    --strip="$toolchain/llvm-strip" --libdir="$library_dir" \
    --disable-gpl --disable-nonfree --disable-version3 --disable-autodetect \
    --disable-everything --disable-programs --disable-doc --disable-network \
    --disable-avdevice --disable-avformat --disable-avfilter \
    --disable-postproc --disable-symver --disable-debug \
    --enable-static --disable-shared --enable-pic --enable-small \
    --enable-avcodec --enable-avutil --enable-swresample --enable-swscale \
    --enable-decoder=ac3,eac3,dca,truehd,vc1 "${asm[@]}"
make -j"${ORION_BUILD_JOBS:-2}"
make install-libs
