#include <android/log.h>
#include <dlfcn.h>
#include <jni.h>
#include <libbluray/bluray.h>
#include <libbluray/filesystem.h>
#include <libbluray/overlay.h>
#include <libbluray/keys.h>
#include <array>
#include <vector>
#include <algorithm>
#include <cstdio>
#include <cstring>
#include <limits>
#include <memory>
#include <mutex>
#include <string>

namespace {

JavaVM* gVm = nullptr;
thread_local bool tForeign = false;

/**
 * JNIEnv of the calling thread. In the BD-J process libbluray reads disc files from threads of the
 * bundled JVM; those threads are attached to ART here as daemons and live until the process ends.
 */
JNIEnv* jni() {
    JNIEnv* env = nullptr;
    if (gVm->GetEnv(reinterpret_cast<void**>(&env), JNI_VERSION_1_6) == JNI_OK) return env;
    JavaVMAttachArgs args{JNI_VERSION_1_6, "orion-bdj-io", nullptr};
    if (gVm->AttachCurrentThreadAsDaemon(&env, &args) != JNI_OK) return nullptr;
    tForeign = true;
    return env;
}

/** A pending exception fails the call; on foreign threads it cannot propagate and is cleared. */
bool jniFailed(JNIEnv* env) {
    if (!jniFailed(env)) return false;
    if (tForeign) env->ExceptionClear();
    return true;
}

struct DiscAccess {
    JNIEnv* env;
    jobject access;
    jmethodID open;
    jmethodID list;
};

struct File {
    BD_FILE_H handle{};
    DiscAccess* disc;
    jobject access;
    jbyteArray buffer;
    jmethodID read;
    jmethodID close;
    int64_t size;
    int64_t position = 0;
};

struct Directory {
    BD_DIR_H handle{};
    DiscAccess* disc;
    jobjectArray names;
    jsize position = 0;
};

constexpr jsize kReadBufferSize = 64 * 1024;

void closeFile(BD_FILE_H* handle) {
    std::unique_ptr<File> file(static_cast<File*>(handle->internal));
    jni()->CallVoidMethod(file->access, file->close);
    jni()->DeleteGlobalRef(file->buffer);
    jni()->DeleteGlobalRef(file->access);
}

int64_t seekFile(BD_FILE_H* handle, int64_t offset, int32_t origin) {
    auto& file = *static_cast<File*>(handle->internal);
    int64_t base;
    switch (origin) {
        case SEEK_SET: base = 0; break;
        case SEEK_CUR: base = file.position; break;
        case SEEK_END: base = file.size; break;
        default: return -1;
    }
    if (offset < -base || offset > std::numeric_limits<int64_t>::max() - base) return -1;
    file.position = base + offset;
    return file.position;
}

int64_t tellFile(BD_FILE_H* handle) {
    return static_cast<File*>(handle->internal)->position;
}

int eofFile(BD_FILE_H* handle) {
    const auto& file = *static_cast<File*>(handle->internal);
    return file.position >= file.size;
}

int64_t readFile(BD_FILE_H* handle, uint8_t* output, int64_t size) {
    auto& file = *static_cast<File*>(handle->internal);
    if (size < 0 || jniFailed(jni())) return -1;
    const auto wanted = std::min(size, std::max<int64_t>(0, file.size - file.position));
    int64_t total = 0;
    while (total < wanted) {
        const auto chunk = static_cast<jint>(std::min<int64_t>(wanted - total, kReadBufferSize));
        const auto count = jni()->CallIntMethod(file.access, file.read, file.position, file.buffer, chunk);
        if (jniFailed(jni()) || count < 0 || count > chunk) return -1;
        if (count == 0) break;
        jni()->GetByteArrayRegion(file.buffer, 0, count, reinterpret_cast<jbyte*>(output + total));
        if (jniFailed(jni())) return -1;
        file.position += count;
        total += count;
    }
    return total;
}

BD_FILE_H* openFile(void* opaque, const char* path) {
    auto& disc = *static_cast<DiscAccess*>(opaque);
    auto* env = jni();
    if (jniFailed(env)) return nullptr;
    auto buffer = env->NewByteArray(kReadBufferSize);
    if (!buffer) return nullptr;
    auto name = env->NewStringUTF(path);
    if (!name) {
        env->DeleteLocalRef(buffer);
        return nullptr;
    }
    auto access = env->CallObjectMethod(disc.access, disc.open, name);
    env->DeleteLocalRef(name);
    if (jniFailed(env) || !access) {
        env->DeleteLocalRef(buffer);
        return nullptr;
    }
    auto type = env->GetObjectClass(access);
    auto file = std::make_unique<File>();
    file->disc = &disc;
    file->access = env->NewGlobalRef(access);
    file->buffer = static_cast<jbyteArray>(env->NewGlobalRef(buffer));
    env->DeleteLocalRef(buffer);
    file->close = env->GetMethodID(type, "close", "()V");
    file->read = env->GetMethodID(type, "read", "(J[BI)I");
    auto length = env->GetMethodID(type, "getSize", "()J");
    file->size = env->CallLongMethod(access, length);
    env->DeleteLocalRef(type);
    env->DeleteLocalRef(access);
    if (!file->access || !file->buffer || jniFailed(env)) {
        env->DeleteGlobalRef(file->access);
        env->DeleteGlobalRef(file->buffer);
        return nullptr;
    }
    file->handle.internal = file.get();
    file->handle.close = closeFile;
    file->handle.seek = seekFile;
    file->handle.tell = tellFile;
    file->handle.eof = eofFile;
    file->handle.read = readFile;
    return &file.release()->handle;
}

void closeDirectory(BD_DIR_H* handle) {
    std::unique_ptr<Directory> dir(static_cast<Directory*>(handle->internal));
    jni()->DeleteGlobalRef(dir->names);
}

int readDirectory(BD_DIR_H* handle, BD_DIRENT* entry) {
    auto& dir = *static_cast<Directory*>(handle->internal);
    if (jniFailed(jni())) return -1;
    while (dir.position < jni()->GetArrayLength(dir.names)) {
        auto name = static_cast<jstring>(jni()->GetObjectArrayElement(dir.names, dir.position++));
        if (!name) return -1;
        const char* chars = jni()->GetStringUTFChars(name, nullptr);
        if (!chars) {
            jni()->DeleteLocalRef(name);
            return -1;
        }
        const size_t length = std::strlen(chars);
        if (length < sizeof(entry->d_name)) std::memcpy(entry->d_name, chars, length + 1);
        jni()->ReleaseStringUTFChars(name, chars);
        jni()->DeleteLocalRef(name);
        if (length < sizeof(entry->d_name)) return 0;
    }
    return 1;
}

BD_DIR_H* openDirectory(void* opaque, const char* path) {
    auto& disc = *static_cast<DiscAccess*>(opaque);
    if (jniFailed(jni())) return nullptr;
    auto name = jni()->NewStringUTF(path);
    if (!name) return nullptr;
    auto names = static_cast<jobjectArray>(jni()->CallObjectMethod(disc.access, disc.list, name));
    jni()->DeleteLocalRef(name);
    if (jniFailed(jni()) || !names) return nullptr;
    auto dir = std::make_unique<Directory>();
    dir->disc = &disc;
    dir->names = static_cast<jobjectArray>(jni()->NewGlobalRef(names));
    jni()->DeleteLocalRef(names);
    if (!dir->names) return nullptr;
    dir->handle.internal = dir.get();
    dir->handle.close = closeDirectory;
    dir->handle.read = readDirectory;
    return &dir.release()->handle;
}

}

extern "C" JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM* vm, void*) {
    gVm = vm;
    return JNI_VERSION_1_6;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_orion_playback_bluray_Libbluray_preloadNative(JNIEnv* env, jclass, jobjectArray paths) {
    const jsize count = env->GetArrayLength(paths);
    for (jsize i = 0; i < count; ++i) {
        auto path = static_cast<jstring>(env->GetObjectArrayElement(paths, i));
        const char* chars = path ? env->GetStringUTFChars(path, nullptr) : nullptr;
        if (!chars) return false;
        // Handles stay open: the runtime lives until the BD-J process ends.
        void* handle = dlopen(chars, RTLD_NOW | RTLD_GLOBAL);
        if (!handle) __android_log_print(ANDROID_LOG_ERROR, "ORION-BDJ", "%s", dlerror());
        env->ReleaseStringUTFChars(path, chars);
        env->DeleteLocalRef(path);
        if (!handle) return false;
    }
    return true;
}

extern "C" JNIEXPORT jintArray JNICALL
Java_com_orion_playback_bluray_Libbluray_discMetadata(JNIEnv* env, jclass, jobject access, jint playlist) {
    auto type = env->GetObjectClass(access);
    auto open = env->GetMethodID(type, "open", "(Ljava/lang/String;)Lcom/orion/playback/bluray/DiscFile;");
    auto list = env->GetMethodID(type, "list", "(Ljava/lang/String;)[Ljava/lang/String;");
    env->DeleteLocalRef(type);
    if (!open || !list) return nullptr;
    DiscAccess files{env, access, open, list};
    std::unique_ptr<BLURAY, decltype(&bd_close)> disc(bd_init(), bd_close);
    if (!disc || !bd_open_files(disc.get(), &files, openDirectory, openFile)) return nullptr;
    const auto* info = bd_get_disc_info(disc.get());
    if (!info || !info->bluray_detected || info->aacs_detected || info->bdplus_detected) return nullptr;
    const bool hdmv = info->top_menu_supported && info->top_menu && !info->top_menu->bdj &&
        (!info->first_play_supported || (info->first_play && !info->first_play->bdj));
    const bool bdj = info->bdj_detected;
    std::unique_ptr<BLURAY_TITLE_INFO, decltype(&bd_free_title_info)> title(nullptr, bd_free_title_info);
    if (playlist >= 0) {
        title.reset(bd_get_playlist_info(disc.get(), playlist, 0));
    } else if (bd_get_titles(disc.get(), TITLES_RELEVANT, 0) > 0) {
        const int main = bd_get_main_title(disc.get());
        if (main >= 0) title.reset(bd_get_title_info(disc.get(), main, 0));
    }
    std::vector<jint> values{
        title ? static_cast<jint>(title->playlist) : -1, hdmv, bdj,
        title ? static_cast<jint>(title->mvc_base_view_r_flag) : 0,
    };
    if (title) {
        for (uint32_t i = 0; i < title->clip_count; ++i) {
            const auto& clip = title->clips[i];
            values.push_back(clip.dv_stream_count == 1 ? clip.dv_streams[0].pid : 0);
        }
    }
    if (jniFailed(env)) return nullptr;
    auto result = env->NewIntArray(static_cast<jsize>(values.size()));
    if (result) env->SetIntArrayRegion(result, 0, static_cast<jsize>(values.size()), values.data());
    return result;
}

namespace {

struct Menu {
    DiscAccess files;
    jobject receiver;
    jmethodID overlay;
    jmethodID sound;
    BLURAY* disc = nullptr;
    std::vector<jint> pixels;
    std::array<jint, 256> palette{};
    int width = 0;
    int height = 0;
    std::array<unsigned char, 6144> input{};
    BD_EVENT queuedEvent{};
    int pending = 0;
    bool delivered = false;

    // BD-J graphics plane (ARGB, not premultiplied), written from Java threads of the BD-J runtime.
    std::mutex argbLock;
    std::vector<uint32_t> argb;
    int argbWidth = 0;
    int argbHeight = 0;
    bool argbVisible = false;
    uint32_t argbGeneration = 0;
    uint32_t argbDelivered = 0;
    bool argbResized = false;
    int dirtyX0 = 0, dirtyY0 = 0, dirtyX1 = 0, dirtyY1 = 0;
    bool bdj = false;

    ~Menu() {
        if (disc) {
            bd_register_overlay_proc(disc, nullptr, nullptr);
            if (bdj) bd_register_argb_overlay_proc(disc, nullptr, nullptr, nullptr);
            bd_close(disc);
        }
        jni()->DeleteGlobalRef(files.access);
        jni()->DeleteGlobalRef(receiver);
    }
};

void publishOverlay(Menu& menu, int64_t pts, bool visible) {
    auto* env = jni();
    if (jniFailed(env)) return;
    jintArray colors = nullptr;
    if (visible && !menu.pixels.empty()) {
        colors = env->NewIntArray(static_cast<jsize>(menu.pixels.size()));
        if (!colors) return;
        env->SetIntArrayRegion(colors, 0, static_cast<jsize>(menu.pixels.size()), menu.pixels.data());
    }
    env->CallVoidMethod(menu.receiver, menu.overlay, static_cast<jlong>(pts), menu.width, menu.height, colors);
    env->DeleteLocalRef(colors);
}

void playMenuSound(Menu& menu, unsigned soundId) {
    BLURAY_SOUND_EFFECT effect{};
    if (!bd_get_sound_effect(menu.disc, soundId, &effect) || !effect.samples ||
        !effect.num_frames || effect.num_frames > 480000 ||
        (effect.num_channels != 1 && effect.num_channels != 2)) return;
    auto* env = jni();
    if (jniFailed(env)) return;
    const auto count = static_cast<jsize>(effect.num_frames * effect.num_channels);
    auto samples = env->NewShortArray(count);
    if (!samples) return;
    env->SetShortArrayRegion(samples, 0, count, effect.samples);
    if (!jniFailed(env)) env->CallVoidMethod(menu.receiver, menu.sound, jint(effect.num_channels), samples);
    env->DeleteLocalRef(samples);
}

void renderOverlay(void* opaque, const BD_OVERLAY* event) {
    auto& menu = *static_cast<Menu*>(opaque);
    if (event && event->plane != BD_OVERLAY_IG) return;
    if (!event || event->cmd == BD_OVERLAY_CLOSE) {
        std::vector<jint>().swap(menu.pixels);
        menu.width = menu.height = 0;
        publishOverlay(menu, -1, false);
        return;
    }
    switch (event->cmd) {
        case BD_OVERLAY_INIT:
            if (!event->w || !event->h || event->w > 1920 || event->h > 1080) return;
            menu.width = event->w;
            menu.height = event->h;
            menu.pixels.assign(menu.width * menu.height, 0);
            return;
        case BD_OVERLAY_CLEAR:
            std::fill(menu.pixels.begin(), menu.pixels.end(), 0);
            return;
        case BD_OVERLAY_HIDE:
            std::fill(menu.pixels.begin(), menu.pixels.end(), 0);
            publishOverlay(menu, event->pts, false);
            return;
        case BD_OVERLAY_FLUSH:
            publishOverlay(menu, event->pts, !menu.pixels.empty());
            return;
        default:
            break;
    }
    if (menu.pixels.empty() || !event->w || !event->h ||
        event->x + event->w > menu.width || event->y + event->h > menu.height) return;
    if (event->cmd == BD_OVERLAY_WIPE) {
        for (int y = event->y; y < event->y + event->h; ++y) {
            std::fill_n(menu.pixels.begin() + y * menu.width + event->x, event->w, 0);
        }
        return;
    }
    if (event->cmd != BD_OVERLAY_DRAW) return;
    if (event->palette) {
        for (int i = 0; i < 256; ++i) {
            const auto& entry = event->palette[i];
            const int y = 298 * (entry.Y - 16);
            const int cr = entry.Cr - 128;
            const int cb = entry.Cb - 128;
            auto channel = [](int value) { return std::clamp((value + 128) / 256, 0, 255); };
            menu.palette[i] = static_cast<jint>((uint32_t(entry.T) << 24) |
                (channel(y + 459 * cr) << 16) | (channel(y - 55 * cb - 136 * cr) << 8) |
                channel(y + 541 * cb));
        }
    }
    if (!event->img) return;
    const int area = event->w * event->h;
    int offset = 0;
    for (auto run = event->img; offset < area; ++run) {
        if (!run->len || run->len > area - offset || run->color >= menu.palette.size()) return;
        for (int end = offset + run->len; offset < end; ++offset) {
            const int row = event->y + offset / event->w;
            const int column = event->x + offset % event->w;
            menu.pixels[row * menu.width + column] = menu.palette[run->color];
        }
    }
}

void extendDirty(Menu& menu, int x0, int y0, int x1, int y1) {
    if (menu.dirtyX1 <= menu.dirtyX0 || menu.dirtyY1 <= menu.dirtyY0) {
        menu.dirtyX0 = x0; menu.dirtyY0 = y0; menu.dirtyX1 = x1; menu.dirtyY1 = y1;
    } else {
        menu.dirtyX0 = std::min(menu.dirtyX0, x0); menu.dirtyY0 = std::min(menu.dirtyY0, y0);
        menu.dirtyX1 = std::max(menu.dirtyX1, x1); menu.dirtyY1 = std::max(menu.dirtyY1, y1);
    }
}

void renderArgb(void* opaque, const BD_ARGB_OVERLAY* event) {
    auto& menu = *static_cast<Menu*>(opaque);
    if (event && event->plane != BD_OVERLAY_IG) return;
    std::lock_guard<std::mutex> guard(menu.argbLock);
    if (!event || event->cmd == BD_ARGB_OVERLAY_CLOSE) {
        std::vector<uint32_t>().swap(menu.argb);
        menu.argbWidth = menu.argbHeight = 0;
        menu.argbVisible = false;
        menu.argbGeneration++;
        return;
    }
    switch (event->cmd) {
        case BD_ARGB_OVERLAY_INIT:
            if (!event->w || !event->h || event->w > 1920 || event->h > 1080) return;
            menu.argbWidth = event->w;
            menu.argbHeight = event->h;
            menu.argb.assign(size_t(event->w) * event->h, 0);
            menu.argbResized = true;
            menu.dirtyX0 = menu.dirtyY0 = menu.dirtyX1 = menu.dirtyY1 = 0;
            return;
        case BD_ARGB_OVERLAY_DRAW: {
            if (menu.argb.empty() || !event->argb || event->x + event->w > menu.argbWidth ||
                event->y + event->h > menu.argbHeight) return;
            for (int row = 0; row < event->h; ++row) {
                std::memcpy(menu.argb.data() + size_t(event->y + row) * menu.argbWidth + event->x,
                    event->argb + size_t(row) * event->stride, size_t(event->w) * 4);
            }
            extendDirty(menu, event->x, event->y, event->x + event->w, event->y + event->h);
            return;
        }
        case BD_ARGB_OVERLAY_FLUSH:
            menu.argbVisible = !menu.argb.empty();
            menu.argbGeneration++;
            return;
        default:
            return;
    }
}

Menu& getMenu(JNIEnv* env, jlong handle) {
    auto& menu = *reinterpret_cast<Menu*>(handle);
    menu.files.env = env;
    return menu;
}

}

namespace {

std::string javaString(JNIEnv* env, jstring value) {
    if (!value) return {};
    const char* chars = env->GetStringUTFChars(value, nullptr);
    if (!chars) return {};
    std::string result(chars);
    env->ReleaseStringUTFChars(value, chars);
    return result;
}

}

/**
 * Opens a navigation session. Without [javaHome] only HDMV menus are accepted. With it (BD-J process
 * only) libbluray starts the bundled JVM for BD-J titles; graphics arrive on the ARGB plane.
 */
extern "C" JNIEXPORT jlong JNICALL
Java_com_orion_playback_bluray_DiscNavigation_openNative(JNIEnv* env, jobject receiver, jobject access,
                                                         jstring javaHome, jstring cacheRoot, jstring persistentRoot) {
    auto menu = std::make_unique<Menu>();
    menu->files.env = env;
    auto type = env->GetObjectClass(access);
    menu->files.open = env->GetMethodID(type, "open", "(Ljava/lang/String;)Lcom/orion/playback/bluray/DiscFile;");
    menu->files.list = env->GetMethodID(type, "list", "(Ljava/lang/String;)[Ljava/lang/String;");
    env->DeleteLocalRef(type);
    type = env->GetObjectClass(receiver);
    menu->overlay = env->GetMethodID(type, "overlay", "(JII[I)V");
    menu->sound = env->GetMethodID(type, "sound", "(I[S)V");
    env->DeleteLocalRef(type);
    if (!menu->files.open || !menu->files.list || !menu->overlay || !menu->sound) return 0;
    menu->files.access = env->NewGlobalRef(access);
    menu->receiver = env->NewGlobalRef(receiver);
    if (!menu->files.access || !menu->receiver) return 0;
    menu->disc = bd_init();
    if (!menu->disc) return 0;
    menu->bdj = javaHome != nullptr;
    if (menu->bdj) {
        const auto home = javaHome ? javaString(env, javaHome) : std::string();
        const auto cache = javaString(env, cacheRoot);
        const auto persistent = javaString(env, persistentRoot);
        if (home.empty() || cache.empty() || persistent.empty() ||
            !bd_set_player_setting_str(menu->disc, BLURAY_PLAYER_JAVA_HOME, home.c_str()) ||
            !bd_set_player_setting_str(menu->disc, BLURAY_PLAYER_CACHE_ROOT, cache.c_str()) ||
            !bd_set_player_setting_str(menu->disc, BLURAY_PLAYER_PERSISTENT_ROOT, persistent.c_str())) return 0;
    }
    if (!bd_open_files(menu->disc, &menu->files, openDirectory, openFile)) return 0;
    const auto* info = bd_get_disc_info(menu->disc);
    if (!info || !info->bluray_detected || info->aacs_detected || info->bdplus_detected ||
        !info->top_menu_supported || !info->top_menu) return 0;
    const bool needsJava = info->top_menu->bdj || (info->first_play_supported && info->first_play && info->first_play->bdj);
    if (info->first_play_supported && !info->first_play) return 0;
    if (needsJava && (!menu->bdj || !info->bdj_handled)) return 0;
    bd_register_overlay_proc(menu->disc, menu.get(), renderOverlay);
    if (menu->bdj) bd_register_argb_overlay_proc(menu->disc, menu.get(), renderArgb, nullptr);
    if (!bd_play(menu->disc) || !bd_menu_call(menu->disc, -1)) return 0;
    return reinterpret_cast<jlong>(menu.release());
}

/**
 * Copies the BD-J plane into [target] as premultiplied RGBA (the byte order of an ARGB_8888 Bitmap).
 * Returns 1 when the target changed, 0 when nothing changed, -1 when no plane is shown.
 */
extern "C" JNIEXPORT jint JNICALL
Java_com_orion_playback_bluray_DiscNavigation_argbNative(JNIEnv* env, jobject, jlong handle, jobject target, jintArray size) {
    auto& menu = getMenu(env, handle);
    if (!menu.bdj) return -1;
    std::lock_guard<std::mutex> guard(menu.argbLock);
    if (!menu.argbVisible || menu.argb.empty()) return -1;
    const jint dimensions[] = {menu.argbWidth, menu.argbHeight};
    env->SetIntArrayRegion(size, 0, 2, dimensions);
    if (menu.argbGeneration == menu.argbDelivered && !menu.argbResized) return 0;
    auto* bytes = static_cast<uint8_t*>(env->GetDirectBufferAddress(target));
    const auto capacity = env->GetDirectBufferCapacity(target);
    if (!bytes || capacity < jlong(menu.argb.size()) * 4) return -1;
    int x0 = menu.dirtyX0, y0 = menu.dirtyY0, x1 = menu.dirtyX1, y1 = menu.dirtyY1;
    if (menu.argbResized) {
        x0 = y0 = 0;
        x1 = menu.argbWidth;
        y1 = menu.argbHeight;
    }
    for (int y = y0; y < y1; ++y) {
        const uint32_t* source = menu.argb.data() + size_t(y) * menu.argbWidth;
        uint8_t* out = bytes + (size_t(y) * menu.argbWidth + x0) * 4;
        for (int x = x0; x < x1; ++x, out += 4) {
            const uint32_t pixel = source[x];
            const uint32_t alpha = pixel >> 24;
            out[0] = uint8_t((((pixel >> 16) & 0xff) * alpha + 127) / 255);
            out[1] = uint8_t((((pixel >> 8) & 0xff) * alpha + 127) / 255);
            out[2] = uint8_t(((pixel & 0xff) * alpha + 127) / 255);
            out[3] = uint8_t(alpha);
        }
    }
    menu.argbDelivered = menu.argbGeneration;
    menu.argbResized = false;
    menu.dirtyX0 = menu.dirtyY0 = menu.dirtyX1 = menu.dirtyY1 = 0;
    return 1;
}

extern "C" JNIEXPORT jint JNICALL
Java_com_orion_playback_bluray_DiscNavigation_readNative(JNIEnv* env, jobject, jlong handle, jbyteArray bytes) {
    auto& menu = getMenu(env, handle);
    for (;;) {
        if (menu.pending > 0) {
            const int count = menu.pending;
            menu.pending = 0;
            menu.delivered = true;
            env->SetByteArrayRegion(bytes, 0, count, reinterpret_cast<const jbyte*>(menu.input.data()));
            return count;
        }
        BD_EVENT event{};
        int count = 0;
        if (menu.queuedEvent.event != BD_EVENT_NONE) {
            event = menu.queuedEvent;
            menu.queuedEvent = {};
        } else {
            count = bd_read_ext(menu.disc, menu.input.data(), menu.input.size(), &event);
        }
        if (count < 0 || event.event == BD_EVENT_ERROR || event.event == BD_EVENT_ENCRYPTED ||
            event.event == BD_EVENT_READ_ERROR) return -1;
        menu.pending = count;
        if (event.event == BD_EVENT_SOUND_EFFECT) playMenuSound(menu, event.param);
        if (event.event == BD_EVENT_STILL_TIME) {
            menu.delivered = false;
            return -10 - static_cast<int>(event.param);
        }
        if (event.event == BD_EVENT_IDLE) return -3;
        if (event.event == BD_EVENT_PLAYLIST || event.event == BD_EVENT_DISCONTINUITY ||
            event.event == BD_EVENT_PLAYLIST_STOP || event.event == BD_EVENT_SEEK) {
            if (menu.delivered) {
                menu.delivered = false;
                return -2;
            }
        }
        if (event.event == BD_EVENT_NONE && !count) return -3;
    }
}

extern "C" JNIEXPORT void JNICALL
Java_com_orion_playback_bluray_DiscNavigation_controlNative(JNIEnv* env, jobject, jlong handle, jlong pts, jint key) {
    auto& menu = getMenu(env, handle);
    if (key == -2) bd_read_skip_still(menu.disc);
    else if (key == BD_VK_ROOT_MENU) bd_menu_call(menu.disc, pts);
    else if (key >= 0) bd_user_input(menu.disc, pts, key);
    if (pts >= 0 && key != -2) bd_set_scr(menu.disc, pts);
    if (!menu.pending && menu.queuedEvent.event == BD_EVENT_NONE) {
        if (bd_read_ext(menu.disc, nullptr, 0, &menu.queuedEvent) < 0) {
            menu.queuedEvent.event = BD_EVENT_ERROR;
        } else if (menu.queuedEvent.event == BD_EVENT_SOUND_EFFECT) {
            playMenuSound(menu, menu.queuedEvent.param);
            menu.queuedEvent = {};
        }
    }
}

extern "C" JNIEXPORT void JNICALL
Java_com_orion_playback_bluray_DiscNavigation_closeNative(JNIEnv* env, jobject, jlong handle) {
    delete &getMenu(env, handle);
}
