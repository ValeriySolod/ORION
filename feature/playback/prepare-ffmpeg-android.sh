#!/usr/bin/env bash
set -euo pipefail

playback="$(cd "$(dirname "$0")" && pwd)"
toolchain="${1:?Android NDK LLVM toolchain directory required}"
work="${2:?isolated build directory required}"
release="${3:?release directory required}"
abis=(arm64-v8a armeabi-v7a x86_64 x86)
export LC_ALL=C TZ=UTC

media3_version=1.11.2
media3_commit=c2ad13e8f34b72c4b4bf63bfa0af811e0f129e14
ffmpeg_commit=a44ab44236a99ae26594fb3e14fe0c956210673d

checkout() {
    git init -q "$3"
    git -C "$3" config core.autocrlf false
    git -C "$3" fetch -q --depth=1 "$1" "$2"
    git -C "$3" checkout -q --detach "$2"
}

media3="$work/media3"
decoder="$media3/libraries/decoder_ffmpeg/src/main/jni"
ffmpeg="$decoder/ffmpeg"
git init -q "$media3"
git -C "$media3" config core.autocrlf false
git -C "$media3" remote add origin https://github.com/androidx/media.git
printf '%s\n' '/LICENSE' '/libraries/decoder_ffmpeg/' |
    git -C "$media3" sparse-checkout set --no-cone --stdin
git -C "$media3" fetch -q --depth=1 --filter=blob:none origin "$media3_commit"
git -C "$media3" checkout -q --detach "$media3_commit"
checkout https://github.com/FFmpeg/FFmpeg.git "$ffmpeg_commit" "$ffmpeg"

ffmpeg_release="$work/ffmpeg-6.1.5-orion"
mkdir -p "$ffmpeg_release/ffmpeg" "$ffmpeg_release/src/main/cpp"
git -C "$ffmpeg" archive HEAD | tar -xf - -C "$ffmpeg_release/ffmpeg"
cp "$ffmpeg/COPYING.LGPLv2.1" "$ffmpeg_release/"
cp "$media3/LICENSE" "$ffmpeg_release/LICENSE-AndroidX-Media3.txt"
cp "$decoder/ffmpeg_jni.cc" "$ffmpeg_release/"
cp "$playback/src/main/cpp/vc1.cpp" "$ffmpeg_release/src/main/cpp/"
cp "$playback/"{build-ffmpeg,link-ffmpeg-android}.sh "$ffmpeg_release/"

for abi in "${abis[@]}"; do
    bash "$playback/build-ffmpeg.sh" "$ffmpeg" "$toolchain" "$abi"
    bash "$playback/link-ffmpeg-android.sh" "$decoder" "$toolchain" "$work/jni" "$abi"
    destination="$ffmpeg_release/objects/$abi"
    mkdir -p "$destination"
    cp "$ffmpeg/android-libs/$abi/orion-objects/"*.o "$destination/"
done

cat > "$ffmpeg_release/relink.sh" <<'SH'
#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")"
toolchain="$(cd "${1:?NDK r28c LLVM toolchain directory}/bin" && pwd)"
abi="${2:?Android ABI required}"
case "$abi" in
    arm64-v8a) target=aarch64-linux-android ;;
    armeabi-v7a) target=armv7a-linux-androideabi ;;
    x86_64) target=x86_64-linux-android ;;
    x86) target=i686-linux-android ;;
    *) exit 2 ;;
esac
bash build-ffmpeg.sh ffmpeg "${toolchain%/bin}" "$abi"
libraries="ffmpeg/android-libs/$abi"
mkdir -p "jni/$abi"
"$toolchain/clang++" --target="${target}31" -shared -static-libstdc++ \
    -Wl,-soname,libffmpegJNI.so -Wl,--gc-sections -Wl,--strip-debug -Wl,-Bsymbolic -Wl,-z,max-page-size=16384 \
    "objects/$abi/ffmpeg_jni.o" "objects/$abi/vc1.o" \
    "$libraries/libswscale.a" "$libraries/libswresample.a" "$libraries/libavcodec.a" "$libraries/libavutil.a" \
    -landroid -llog -o "jni/$abi/libffmpegJNI.so"
SH

ffmpeg_notice="$work/FFmpeg-SOURCE.txt"
cat > "$ffmpeg_notice" <<NOTICE
ORION uses FFmpeg 6.1.5 ($ffmpeg_commit) under LGPL version 2.1 or later.
The JNI adapter uses AndroidX Media3 $media3_version ($media3_commit) under Apache License 2.0.
The corresponding FFmpeg source, build scripts and application object files for relinking
are provided alongside the APK in ffmpeg-6.1.5-orion.tar.xz.
NOTICE
cp "$ffmpeg_notice" "$ffmpeg_release/"
tar -cJf "$release/ffmpeg-6.1.5-orion.tar.xz" -C "$work" "${ffmpeg_release##*/}"

