#!/usr/bin/env bash
set -euo pipefail

playback="$(cd "$(dirname "$0")" && pwd)"
root="$(cd "$playback/../.." && pwd)"
ndk="$(cd "${1:?Android NDK r28c directory required}" && pwd)"
boot_jdk="$(cd "${2:?Linux x86_64 boot JDK 17 directory required}" && pwd)"
toolchain="$ndk/toolchains/llvm/prebuilt/linux-x86_64"
if ! grep -Eq '^Pkg.Revision[[:space:]]*=[[:space:]]*28\.2\.13676358[[:space:]]*$' "$ndk/source.properties" ||
    [ ! -x "$toolchain/bin/clang" ]; then
    printf '%s\n' 'Android NDK r28c for Linux x86_64 is required.' >&2
    exit 2
fi
if ! "$boot_jdk/bin/javac" -version 2>&1 | grep -Eq '^javac 17(\.|$)'; then
    printf '%s\n' 'Boot JDK 17 for Linux x86_64 is required.' >&2
    exit 2
fi
export LC_ALL=C TZ=UTC

media3_version=1.11.2
if ! grep -Fxq "media3 = \"$media3_version\"" "$root/gradle/libs.versions.toml"; then
    printf '%s\n' 'The Media3 catalog and the FFmpeg extension must use the same version.' >&2
    exit 2
fi
abis=(arm64-v8a armeabi-v7a x86_64 x86)
work_root="${ORION_NATIVE_BUILD_DIR:-$playback/build}"
mkdir -p "$work_root"
work_root="$(cd "$work_root" && pwd)"
work="$(mktemp -d "$work_root/orion-android.XXXXXXXX")"
bundle="$work/playback"
release="$work/release"
mkdir -p "$bundle" "$release"

bash "$playback/prepare-ffmpeg-android.sh" "$toolchain" "$work" "$release"

bash "$root/gradlew" -p "$playback/ffmpeg-aar" :assembleRelease \
    "-PorionMedia3Source=$work/media3" "-PorionMedia3Version=$media3_version" \
    "-PorionFfmpegJni=$work/jni" "-PorionFfmpegBuild=$work/ffmpeg-aar" \
    "-PorionFfmpegSourceNotice=$work/FFmpeg-SOURCE.txt"
cp "$work/ffmpeg-aar/outputs/aar/orion-ffmpeg-release.aar" "$bundle/"

for abi in "${abis[@]}"; do
    ORION_WORK="$work/openjdk" bash "$playback/bdj/build-openjdk-android.sh" "$abi" "$ndk" "$boot_jdk" "$bundle"
done
cp "$bundle/source/"*.tar.xz "$release/"
bash "$root/gradlew" -p "$root" :app:assembleRelease \
    "-PorionPlaybackBundle=$bundle" "-PorionApkBuildDirectory=$work/app" "-PorionAndroidNdk=$ndk"
shopt -s nullglob
apks=("$work/app/outputs/apk/release/"*.apk)
if [ "${#apks[@]}" -ne 1 ]; then
    printf '%s\n' 'The release build must produce exactly one APK.' >&2
    exit 1
fi
cp "${apks[0]}" "$release/"
printf '%s\n' "$release"
