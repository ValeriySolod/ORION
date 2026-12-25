"""Builds liborion_mvc.so: edge264 (BSD-3-Clause) linked statically with the ORION MVC adapter.

Usage: build-mvc-android.py <edge264 source> <NDK LLVM toolchain> <prefix> <abi>...
The edge264 revision is pinned in EDGE264_COMMIT; the script refuses other revisions.
"""
import argparse
from pathlib import Path
import shutil
import subprocess
import sys

EDGE264_COMMIT = "9a9c72eabdd942f5a58df7f5230c3e4b89f21644"

ABIS = {
    "arm64-v8a": ("aarch64-linux-android", ["-march=armv8-a+simd"]),
    "armeabi-v7a": ("armv7a-linux-androideabi", ["-march=armv7-a", "-mfpu=neon", "-mfloat-abi=softfp"]),
    "x86_64": ("x86_64-linux-android", ["-march=x86-64-v2"]),
    "x86": ("i686-linux-android", ["-march=i686", "-mssse3", "-mfpmath=sse"]),
}


def run(*args):
    subprocess.run([str(a) for a in args], check=True)


def build(source, toolchain, prefix, abi):
    target, arch = ABIS[abi]
    suffix = ".exe" if sys.platform == "win32" else ""
    binaries = toolchain / "bin"
    clang = binaries / f"clang{suffix}"
    clangxx = binaries / f"clang++{suffix}"
    strip = binaries / f"llvm-strip{suffix}"
    work = prefix / "build" / abi
    work.mkdir(parents=True, exist_ok=True)
    edge = work / "edge264.o"
    run(
        clang, f"--target={target}31", *arch, "-std=gnu11", "-O3", "-flax-vector-conversions",
        "-Wno-override-init", "-pthread", "-fPIC", "-DEDGE264_BUILD", "-fvisibility=hidden",
        "-DNDEBUG", "-c", source / "src" / "edge264.c", "-o", edge,
    )
    adapter = Path(__file__).resolve().parent / "src/main/cpp/mvc.cpp"
    library = work / "liborion_mvc.so"
    run(
        clangxx, f"--target={target}31", *arch, "-std=c++17", "-O2", "-fPIC", "-shared",
        "-static-libstdc++", "-fvisibility=hidden", "-DEDGE264_BUILD", f"-I{source}",
        "-Wl,--no-undefined,--gc-sections,-z,max-page-size=16384,-soname,liborion_mvc.so",
        adapter, edge, "-landroid", "-pthread", "-o", library,
    )
    run(strip, "--strip-unneeded", library)
    packaged = prefix / "jniLibs" / abi
    packaged.mkdir(parents=True, exist_ok=True)
    shutil.copyfile(library, packaged / library.name)
    notices = prefix / "notices"
    notices.mkdir(exist_ok=True)
    shutil.copyfile(source / "LICENSE_BSD.txt", notices / "edge264-BSD-3-Clause.txt")


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("source", type=Path)
    parser.add_argument("toolchain", type=Path)
    parser.add_argument("prefix", type=Path)
    parser.add_argument("abi", nargs="+", choices=ABIS)
    options = parser.parse_args()
    source = options.source.resolve()
    head = subprocess.run(["git", "-C", str(source), "rev-parse", "HEAD"], capture_output=True, text=True, check=True)
    if head.stdout.strip() != EDGE264_COMMIT:
        sys.exit(f"edge264 must be at {EDGE264_COMMIT}, found {head.stdout.strip()}")
    for abi in dict.fromkeys(options.abi):
        build(source, options.toolchain.resolve(), options.prefix.resolve(), abi)
