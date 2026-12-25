#!/usr/bin/env bash
# Builds the BD-J runtime of ORION: a minimal OpenJDK 17 (GPLv2 with Classpath Exception) for one
# Android ABI, packaged as assets/bdj/<abi>/runtime.zip under the output prefix, with license notices
# and the complete corresponding source for the release.
#
# Host: Linux x86_64 with git, make, autoconf, zip, unzip, python3, curl, xz and a boot JDK 17.
# Usage: build-openjdk-android.sh <abi> <android-ndk> <boot-jdk-17> <prefix>
#   abi: arm64-v8a | armeabi-v7a | x86_64 | x86     prefix: e.g. feature/playback/third-party/openjdk
set -euo pipefail

abi="${1:?abi}"; ndk="$(cd "${2:?android ndk}" && pwd)"; boot_jdk="$(cd "${3:?boot jdk 17}" && pwd)"
mkdir -p "${4:?prefix}"; prefix="$(cd "$4" && pwd)"
here="$(cd "$(dirname "$0")" && pwd)"
jdk_tag=jdk-17.0.13+11
jdk_commit=eed263c8077e066a32d746fd188f2dee8c47b9ab
port_repo=https://github.com/PojavLauncherTeam/android-openjdk-build-multiarch
port_commit=f3936fba6fcf14f45202c5dd8d2d8179dde051b2
port_patches=patches/jre_17/android
variant=minimal
work="${ORION_WORK:?fresh OpenJDK workspace required}"
api=31
cups_version=2.4.11
fontconfig_version=2.15.0

case "$abi" in
    arm64-v8a)   target=aarch64-linux-android ;;
    armeabi-v7a) target=armv7a-linux-androideabi ;;
    x86_64)      target=x86_64-linux-android ;;
    x86)         target=i686-linux-android ;;
    *) echo "unsupported abi $abi" >&2; exit 2 ;;
esac
toolchain="$ndk/toolchains/llvm/prebuilt/linux-x86_64"
sysroot="$toolchain/sysroot"
mkdir -p "$work"; cd "$work"
work="$PWD"
exec {abi_lock}>"$work/$abi.lock"
flock "$abi_lock"
exec {source_lock}>"$work/sources.lock"
flock "$source_lock"

# 1. Sources: OpenJDK 17 at the pinned tag, the Android port patches, ORION's own change.
if [ ! -f jdk17u/.orion-patched ]; then
    git init -q jdk17u
    git -C jdk17u config core.autocrlf false
    git -C jdk17u fetch -q --depth=1 https://github.com/openjdk/jdk17u.git "$jdk_commit"
    git -C jdk17u checkout -q --detach "$jdk_commit"
    git init -q android-port
    git -C android-port config core.autocrlf false
    git -C android-port fetch -q --depth=1 "$port_repo" "$port_commit"
    git -C android-port checkout -q --detach "$port_commit"
    while IFS= read -r -d '' patch; do
        sed 's/\r$//' "$patch" | git -C jdk17u apply --whitespace=nowarn -
    done < <(find "android-port/$port_patches" -name '*.diff' -print0 | sort -zV)
    touch jdk17u/.orion-patched
fi
python3 "$here/orion-openjdk-android.py" jdk17u

# 2. Build-time compatibility libraries and CUPS headers.
deps="$work/deps-$abi"; mkdir -p "$deps"
fetch() {
    if [ ! -f "$2" ]; then
        curl -fsSL "$1" -o "$2.tmp"
        printf '%s  %s\n' "$3" "$2.tmp" | sha256sum -c -
        mv "$2.tmp" "$2"
    fi
    printf '%s  %s\n' "$3" "$2" | sha256sum -c -
}
fetch "https://github.com/OpenPrinting/cups/releases/download/v$cups_version/cups-$cups_version-source.tar.gz" cups.tar.gz \
    9a88fe1da3a29a917c3fc67ce6eb3178399d68e1a548c6d86c70d9b13651fd71
fetch "https://www.freedesktop.org/software/fontconfig/release/fontconfig-$fontconfig_version.tar.xz" fontconfig.tar.xz \
    63a0658d0e06e0fa886106452b58ef04f21f58202ea02a94c39de0d3335d7c0e
flock -u "$source_lock"
[ -d "$deps/cups" ] || { mkdir -p "$deps/cups"; tar -xzf cups.tar.gz -C "$deps/cups" --strip-components 1; }
[ -d "$deps/fontconfig" ] || { mkdir -p "$deps/fontconfig"; tar -xJf fontconfig.tar.xz -C "$deps/fontconfig" --strip-components 1; }
mkdir -p "$deps/dummy"
for archive in pthread rt thread_db; do
    "$toolchain/bin/llvm-ar" cr "$deps/dummy/lib$archive.a"
done

# 3. Configure and build the images.
conf="android-$abi-$variant"
cd jdk17u
if [ ! -f "build/$conf/spec.gmk" ] || ! grep -Fxq "BUILD_JDK:=$boot_jdk" "build/$conf/spec.gmk"; then
    bash configure --build=x86_64-pc-linux-gnu --host="$target" --target="$target" --with-conf-name="$conf" \
        --with-jvm-variants="$variant" --with-debug-level=release --with-native-debug-symbols=none \
        --with-boot-jdk="$boot_jdk" --with-build-jdk="$boot_jdk" \
        --with-toolchain-type=clang --with-sysroot="$sysroot" \
        --with-extra-cflags="-fPIC -DANDROID" --with-extra-cxxflags="-fPIC -DANDROID" \
        --with-extra-ldflags="-L$deps/dummy -static-libstdc++ -Wl,-z,max-page-size=16384 -Wl,--undefined-version -llog" \
        --enable-headless-only --disable-warnings-as-errors --disable-precompiled-headers \
        --disable-javac-server --disable-full-docs --disable-manpages --disable-cds-archive \
        --disable-compatible-cds-alignment --with-source-date="$(git show -s --format=%ct "$jdk_commit")" \
        --with-cups-include="$deps/cups" --with-fontconfig-include="$deps/fontconfig" \
        --with-freetype=bundled --with-libjpeg=bundled --with-giflib=bundled --with-libpng=bundled \
        --with-zlib=bundled --with-lcms=bundled \
        --with-version-pre= --with-version-build="${jdk_tag##*+}" --with-version-opt=orion \
        CC="$toolchain/bin/$target$api-clang" CXX="$toolchain/bin/$target$api-clang++" \
        AR="$toolchain/bin/llvm-ar" NM="$toolchain/bin/llvm-nm" OBJCOPY="$toolchain/bin/llvm-objcopy" \
        STRIP="$toolchain/bin/llvm-strip" BUILD_CC=clang BUILD_CXX=clang++
fi
make CONF="$conf" JOBS="${ORION_BUILD_JOBS:-2}" \
    JMOD_MODULES="java.base java.datatransfer java.desktop java.prefs java.xml" jmods

# 4. A runtime with only what libbluray needs: java.base and java.desktop (with java.xml,
#    java.datatransfer and java.prefs as required modules).
jlink="$boot_jdk/bin/jlink"
test -x "$jlink"
runtime="$work/runtime-$abi"; rm -rf "$runtime"
"$jlink" --module-path "build/$conf/images/jmods" --add-modules java.base,java.desktop \
    --strip-java-debug-attributes --no-header-files --no-man-pages --compress=2 --output "$runtime"
cd "$runtime"
rm -rf bin lib/jspawnhelper lib/jexec lib/libjsound.so lib/libsplashscreen.so lib/libawt_xawt.so \
    lib/libmlib_image.so lib/libjsig.so lib/libattach.so lib/libinstrument.so lib/libmanagement*.so lib/ct.sym
if [ -d "lib/$variant" ] && [ "$variant" != server ]; then mv "lib/$variant" lib/server; fi
find lib -name '*.so' -exec "$toolchain/bin/llvm-strip" --strip-unneeded {} +

# 5. Load order for Android: libraries in dependency order (libjvm first).
python3 - "$toolchain/bin/llvm-readelf" <<'PY' > lib/orion-preload.txt
import pathlib, subprocess, sys
readelf = sys.argv[1]
libs = {p.name: p for p in pathlib.Path("lib").rglob("*.so")}
needs = {}
for name, path in libs.items():
    out = subprocess.run([readelf, "-d", str(path)], capture_output=True, text=True, check=True).stdout
    needs[name] = [l.split("[")[1].split("]")[0] for l in out.splitlines() if "(NEEDED)" in l]
order, seen = [], set()
def visit(name, chain=()):
    if name in seen or name not in libs: return
    if name in chain: sys.exit(f"cycle at {name}")
    for dep in needs[name]: visit(dep, chain + (name,))
    seen.add(name); order.append(name)
visit("libjvm.so")
for name in sorted(libs): visit(name)
for name in order: print(libs[name].as_posix())
PY

# 6. Package, notices and corresponding source.
flock "$source_lock"
mkdir -p "$prefix/assets/bdj/$abi" "$prefix/notices" "$prefix/source"
rm -f "$prefix/assets/bdj/$abi/runtime.zip"
legal="$prefix/notices/openjdk"; rm -rf "$legal"; mkdir -p "$legal"
cp -RL legal/. "$legal/"
rm -rf legal
find . -exec touch -h -t 198001010000 {} +
find . -type f | LC_ALL=C sort | zip -9 -q -X "$prefix/assets/bdj/$abi/runtime.zip" -@
cp "$work/jdk17u/LICENSE" "$prefix/notices/OpenJDK-LICENSE-GPLv2-CPE.txt"
cp "$work/jdk17u/ASSEMBLY_EXCEPTION" "$prefix/notices/OpenJDK-ASSEMBLY_EXCEPTION.txt"
cp "$work/jdk17u/ADDITIONAL_LICENSE_INFO" "$prefix/notices/OpenJDK-ADDITIONAL_LICENSE_INFO.txt"
source_bundle="$prefix/source/openjdk-$jdk_tag-orion-source.tar.xz"
if [ ! -f "$source_bundle" ]; then
    git -C "$work/jdk17u" add -- src make
    tree="$(git -C "$work/jdk17u" write-tree)"
    git -C "$work/jdk17u" archive --format=tar --prefix=jdk17u/ "$tree" > "$work/openjdk-source.tar"
    tar -rf "$work/openjdk-source.tar" -C "$work/android-port" "$port_patches"
    tar -rf "$work/openjdk-source.tar" -C "$work" cups.tar.gz fontconfig.tar.xz
    tar -rf "$work/openjdk-source.tar" -C "$here" build-openjdk-android.sh orion-openjdk-android.py
    xz -c "$work/openjdk-source.tar" > "$source_bundle.tmp"
    mv "$source_bundle.tmp" "$source_bundle"
fi
cat > "$prefix/notices/OpenJDK-SOURCE.txt" <<TXT
The BD-J runtime is OpenJDK $jdk_tag ($jdk_commit), GPLv2 with Classpath Exception, JVM variant $variant,
with the OpenJDK Android port patches ($port_repo @ $port_commit) and the ORION changes in
feature/playback/bdj. The complete corresponding source is published with every ORION release as
$(basename "$source_bundle").
TXT
echo "runtime: $prefix/assets/bdj/$abi/runtime.zip ($(du -h "$prefix/assets/bdj/$abi/runtime.zip" | cut -f1))"
