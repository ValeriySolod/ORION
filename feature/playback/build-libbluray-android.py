import argparse
from pathlib import Path
import shutil
import subprocess
import sys


ABIS = {
    "arm64-v8a": ("aarch64", "aarch64", "aarch64-linux-android"),
    "armeabi-v7a": ("arm", "armv7a", "armv7a-linux-androideabi"),
    "x86_64": ("x86_64", "x86_64", "x86_64-linux-android"),
    "x86": ("x86", "i686", "i686-linux-android"),
}


def meson(*args):
    subprocess.run([sys.executable, "-m", "mesonbuild.mesonmain", *map(str, args)], check=True)


def ensure_freetype(source):
    """BD-J draws text with FreeType (FreeType License); it is linked statically into libbluray."""
    if not (source / "contrib" / "freetype2.wrap").is_file():
        subprocess.run([sys.executable, "-m", "mesonbuild.mesonmain", "wrap", "install", "freetype2"],
                       cwd=source, check=True)


def build(source, toolchain, prefix, abi):
    family, cpu, target = ABIS[abi]
    suffix = ".exe" if sys.platform == "win32" else ""
    binaries = toolchain / "bin"
    clang = (binaries / f"clang{suffix}").as_posix()
    ar = (binaries / f"llvm-ar{suffix}").as_posix()
    strip = (binaries / f"llvm-strip{suffix}").as_posix()
    cross = prefix / "cross" / f"{abi}.ini"
    cross.parent.mkdir(parents=True, exist_ok=True)
    cross.write_text(
        f"""[binaries]
c = ['{clang}', '--target={target}31']
ar = '{ar}'
strip = '{strip}'

[host_machine]
system = 'android'
cpu_family = '{family}'
cpu = '{cpu}'
endian = 'little'

[properties]
needs_exe_wrapper = true
""",
        encoding="utf-8",
    )
    build_dir = prefix / "build" / abi
    reconfigure = ["--reconfigure"] if (build_dir / "meson-private" / "coredata.dat").is_file() else []
    meson(
        "setup", *reconfigure,
        build_dir, source, "--cross-file", cross, "--wrap-mode", "forcefallback",
        "--buildtype", "minsize", "--default-library", "shared", "-Doptimization=s", "-Ddebug=false",
        "-Denable_tools=false", "-Denable_devtools=false", "-Denable_examples=false",
        "-Denable_docs=false", "-Dbdj_jar=disabled", "-Dfontconfig=disabled",
        "-Dfreetype=enabled", "-Dlibxml2=disabled", "-Dembed_udfread=true",
        "-Dlibudfread:default_library=static", "-Dfreetype2:default_library=static",
        "-Dfreetype2:harfbuzz=disabled", "-Dfreetype2:png=disabled", "-Dfreetype2:zlib=disabled",
        "-Dfreetype2:bzip2=disabled", "-Dfreetype2:brotli=disabled",
        "-Dc_link_args=-Wl,-soname,libbluray.so -Wl,-z,max-page-size=16384",
    )
    meson("compile", "-C", build_dir, "bluray")
    headers = prefix / "include" / "libbluray"
    headers.mkdir(parents=True, exist_ok=True)
    for name in (
        "file/filesystem.h", "util/log_control.h", "libbluray/bluray.h",
        "libbluray/bdnav/clpi_data.h", "libbluray/keys.h", "libbluray/bdnav/meta_data.h",
        "libbluray/decoders/overlay.h", "libbluray/player_settings.h",
    ):
        header = source / "src" / name
        shutil.copyfile(header, headers / header.name)
    shutil.copyfile(build_dir / "src/libbluray/bluray-version.h", headers / "bluray-version.h")
    library = prefix / "lib" / abi / "libbluray.so"
    library.parent.mkdir(parents=True, exist_ok=True)
    built_library = build_dir / "src" / "libbluray.so"
    if not built_library.is_file():
        built_library, = (build_dir / "src").glob("libbluray.so.*.*.*")
    shutil.copyfile(built_library, library)
    subprocess.run([strip, "--strip-unneeded", library], check=True)
    adapter = Path(__file__).resolve().parent / "src/main/cpp/bluray.cpp"
    jni = build_dir / "liborion_bluray.so"
    subprocess.run(
        [
            binaries / f"clang++{suffix}", f"--target={target}31", "-std=c++17", "-Os",
            "-fPIC", "-shared", "-static-libstdc++",
            "-Wl,--no-undefined,-z,max-page-size=16384,-soname,liborion_bluray.so",
            f"-I{headers.parent}", adapter, library, "-llog", "-ldl", "-o", jni,
        ],
        check=True,
    )
    subprocess.run([strip, "--strip-unneeded", jni], check=True)
    packaged = prefix / "jniLibs" / abi
    packaged.mkdir(parents=True, exist_ok=True)
    shutil.copyfile(jni, packaged / jni.name)
    shutil.copyfile(library, packaged / library.name)
    notices = prefix / "notices"
    notices.mkdir(exist_ok=True)
    shutil.copyfile(source / "COPYING", notices / "libbluray-LGPL.txt")
    shutil.copyfile(source / "contrib/libudfread/COPYING", notices / "libudfread-LGPL.txt")
    freetype = next((source / "contrib").glob("freetype-*/LICENSE.TXT"), None)
    if freetype:
        shutil.copyfile(freetype, notices / "FreeType-LICENSE.txt")
        shutil.copyfile(freetype.parent / "docs" / "FTL.TXT", notices / "FreeType-FTL.txt")


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("source", type=Path)
    parser.add_argument("toolchain", type=Path)
    parser.add_argument("prefix", type=Path)
    parser.add_argument("abi", nargs="+", choices=ABIS)
    options = parser.parse_args()
    ensure_freetype(options.source.resolve())
    for abi in dict.fromkeys(options.abi):
        build(options.source.resolve(), options.toolchain.resolve(), options.prefix.resolve(), abi)
