#!/usr/bin/env bash
set -euo pipefail

source_dir="$(cd "${1:?libbluray source directory required}" && pwd)"
cross_file="$(cd "$(dirname "${2:?Meson Android cross file required}")" && pwd)/$(basename "$2")"
prefix="${3:?Android dependency destination required}"
abi="${4:?Android ABI required}"
case "$abi" in
    arm64-v8a|armeabi-v7a|x86_64|x86) ;;
    *) exit 2 ;;
esac

mkdir -p "$prefix"
prefix="$(cd "$prefix" && pwd)"
build_dir="$prefix/build/$abi"
stage="$prefix/stage/$abi"
meson setup "$build_dir" "$source_dir" --cross-file "$cross_file" \
    --prefix / --libdir lib --buildtype minsize --default-library shared \
    --wrap-mode forcefallback \
    -Denable_tools=false -Denable_devtools=false -Denable_examples=false -Denable_docs=false \
    -Dbdj_jar=disabled -Dfontconfig=disabled -Dfreetype=disabled -Dlibxml2=disabled \
    -Dembed_udfread=true -Dlibudfread:default_library=static
meson compile -C "$build_dir"
meson install -C "$build_dir" --destdir "$stage" --no-rebuild
mkdir -p "$prefix/lib/$abi" "$prefix/include"
cp -R "$stage/include/libbluray" "$prefix/include/"
library="$prefix/lib/$abi/libbluray.so"
cp -L "$stage/lib/libbluray.so" "$library"
patchelf --set-soname libbluray.so "$library"
