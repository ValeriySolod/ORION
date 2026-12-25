"""ORION changes to OpenJDK 17 for BD-J on Android (GPLv2 with Classpath Exception, like OpenJDK).

1. AWT: Android has no X11. libbluray draws through its own BDToolkit, so libawt always loads the
   headless native toolkit even though libbluray starts the JVM with java.awt.headless=false.
Each edit checks its anchor and fails loudly when the source differs from the pinned revision.
"""
from pathlib import Path
import sys

source = Path(sys.argv[1])


def replace_once(path, original, updated):
    text = path.read_text(encoding="utf-8")
    if updated in text:
        return
    if text.count(original) != 1:
        sys.exit(f"{path}: expected one occurrence of {original!r}")
    with path.open("w", encoding="utf-8", newline="\n") as output:
        output.write(text.replace(original, updated))


libraries = source / "make/autoconf/libraries.m4"
alsa = 'if test "x$OPENJDK_TARGET_OS" = xlinux; then\n    NEEDS_LIB_ALSA=true'
android_alsa = 'if test "x$OPENJDK_TARGET_OS" = xlinux && ! echo "$host_os" | grep -q android; then\n    NEEDS_LIB_ALSA=true'
replace_once(libraries, alsa, android_alsa)

os_linux = source / "src/hotspot/os/linux/os_linux.cpp"
replace_once(
    os_linux,
    "#if defined(MUSL_LIBC) || defined(__ANDROID__)\n// dlvsym",
    "#if defined(MUSL_LIBC) || (defined(__ANDROID__) && __ANDROID_API__ < 24)\n// dlvsym",
)
replace_once(
    source / "make/hotspot/lib/JvmFlags.gmk",
    "ifeq ($(DEBUG_LEVEL), release)\n",
    "ifeq ($(HOTSPOT_TARGET_CPU_DEFINE), ARM32)\n"
    "  JVM_CFLAGS_TARGET_DEFINES += -DARM\n"
    "endif\n\n"
    "ifeq ($(DEBUG_LEVEL), release)\n",
)

perf = source / "src/hotspot/os/linux/os_perf_linux.cpp"
replace_once(
    perf,
    "#ifndef __ANDROID__\n#include <ifaddrs.h>",
    "#if !defined(__ANDROID__) || __ANDROID_API__ >= 24\n#include <ifaddrs.h>",
)
replace_once(
    perf,
    "#ifdef __ANDROID__\n/*\n * Copyright (C) 2015 The Android Open Source Project",
    "#if defined(__ANDROID__) && __ANDROID_API__ < 24\n/*\n * Copyright (C) 2015 The Android Open Source Project",
)

replace_once(
    source / "src/java.base/unix/native/libjava/jni_util_md.c",
    "#include <errno.h>\n#include <string.h>",
    "#ifdef __ANDROID__\n#undef _GNU_SOURCE\n#endif\n\n#include <errno.h>\n#include <string.h>",
)

net = source / "src/java.base/unix/native/libnet/net_util_md.c"
replace_once(
    net,
    "    ipv6_fn = JVM_FindLibraryEntry(RTLD_DEFAULT, \"inet_pton\");\n    close(fd);",
    "    ipv6_fn = JVM_FindLibraryEntry(RTLD_DEFAULT, \"inet_pton\");\n"
    "#ifndef __ANDROID__\n    close(fd);\n#endif",
)

replace_once(
    source / "src/java.desktop/unix/native/common/awt/utility/rect.h",
    "#ifndef MACOSX\n#include <X11/Xlib.h>",
    "#if !defined(MACOSX) && !defined(__ANDROID__)\n#include <X11/Xlib.h>",
)

awt_build = source / "make/modules/java.desktop/lib/Awt2dLibraries.gmk"
replace_once(
    awt_build,
    "LIBAWT_CFLAGS += -DMLIB_NO_LIBSUNMATH\n",
    "LIBAWT_CFLAGS += -DMLIB_NO_LIBSUNMATH\n\n"
    "ifeq ($(ENABLE_HEADLESS_ONLY), true)\n"
    "  LIBAWT_CFLAGS += -DHEADLESS=true\n"
    "endif\n",
)
replace_once(
    awt_build,
    "  LIBAWT_HEADLESS_EXCLUDES := medialib\n",
    "  LIBAWT_HEADLESS_EXCLUDES := medialib\n"
    "  ifeq ($(ENABLE_HEADLESS_ONLY), true)\n"
    "    LIBAWT_HEADLESS_EXCLUDES += opengl x11\n"
    "  endif\n",
)

replace_once(
    source / "make/CreateJmods.gmk",
    "$(filter-out java.base $(ALL_UPGRADEABLE_MODULES), $(call FindAllModules)))",
    "$(filter-out java.base $(ALL_UPGRADEABLE_MODULES), $(or $(JMOD_MODULES),$(call FindAllModules))))",
)

loader = source / "src/java.desktop/unix/native/libawt/awt/awt_LoadLibrary.c"
text = loader.read_text(encoding="utf-8")
anchor = "if (AWTIsHeadless()) {"
marker = "ORION_ANDROID_HEADLESS_TOOLKIT"
if marker not in text:
    if text.count(anchor) != 1:
        sys.exit(f"{loader}: expected one '{anchor}'")
    text = text.replace(anchor, "if (AWTIsHeadless() || ORION_ANDROID_HEADLESS_TOOLKIT) {")
    text = text.replace("#include <jni.h>", "#include <jni.h>\n"
                        "#ifdef __ANDROID__\n#define ORION_ANDROID_HEADLESS_TOOLKIT 1\n#else\n"
                        "#define ORION_ANDROID_HEADLESS_TOOLKIT 0\n#endif", 1)
    if marker + " 1" not in text:
        sys.exit(f"{loader}: jni.h include not found")
    with loader.open("w", encoding="utf-8", newline="\n") as output:
        output.write(text)
