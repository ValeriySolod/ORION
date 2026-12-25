// H.264 MVC (Stereo High) decoding through edge264 and stereo composition into a YV12 window.
#include <android/native_window_jni.h>
#include <jni.h>
#include <edge264.h>
#include <algorithm>
#include <array>
#include <cstring>
#include <deque>
#include <memory>
#include <vector>

namespace {

constexpr int kLayoutMono = 0;
constexpr int kLayoutSideBySide = 1;
constexpr int kLayoutTopBottom = 2;
constexpr int32_t kFormatYv12 = 0x32315659;
constexpr size_t kInputPadding = 64;
constexpr size_t kMaxReady = 8;
constexpr size_t kMaxPool = 10;

/** Both views of one frame, planes packed without padding: Y, Cb, Cr of the base view, then the second view. */
struct Picture {
    int64_t timeUs = 0;
    int width = 0;
    int height = 0;
    bool stereo = false;
    std::vector<uint8_t> data;
};

struct Mvc {
    Edge264Decoder* decoder = nullptr;
    std::vector<uint8_t> input;
    std::array<int64_t, 64> times{};
    uint32_t serial = 0;
    std::deque<Picture*> ready;
    std::vector<Picture*> pool;

    ~Mvc() {
        edge264_close(&decoder);
        for (auto* picture : ready) delete picture;
        for (auto* picture : pool) delete picture;
    }

    Picture* obtain() {
        if (pool.empty()) return new Picture();
        auto* picture = pool.back();
        pool.pop_back();
        return picture;
    }

    void recycle(Picture* picture) {
        if (pool.size() < kMaxPool) pool.push_back(picture);
        else delete picture;
    }

    static void copyPlane(uint8_t* target, const uint8_t* source, int stride, int width, int height) {
        for (int row = 0; row < height; ++row) std::memcpy(target + row * width, source + row * stride, width);
    }

    void drain() {
        Edge264Frame frame{};
        while (edge264_get_frame(decoder, &frame) == 0) {
            const auto& format = frame.fmt;
            if (format.bit_depth != 8 || format.chroma_format_idc != 1 || (format.width & 1) || (format.height & 1)) continue;
            if (ready.size() >= kMaxReady) {
                recycle(ready.front());
                ready.pop_front();
            }
            auto* picture = obtain();
            picture->width = format.width;
            picture->height = format.height;
            picture->stereo = format.is_mvc && frame.samples_mvc[0];
            const auto slot = static_cast<uint32_t>(reinterpret_cast<uintptr_t>(frame.frame_ref));
            picture->timeUs = times[slot % times.size()];
            const size_t luma = size_t(format.width) * format.height;
            const size_t view = luma + luma / 2;
            picture->data.resize(picture->stereo ? view * 2 : view);
            for (int index = 0; index < (picture->stereo ? 2 : 1); ++index) {
                const auto* const* planes = index == 0 ? frame.samples : frame.samples_mvc;
                uint8_t* target = picture->data.data() + index * view;
                copyPlane(target, planes[0], format.stride_luma, format.width, format.height);
                copyPlane(target + luma, planes[1], format.stride_chroma, format.width / 2, format.height / 2);
                copyPlane(target + luma + luma / 4, planes[2], format.stride_chroma, format.width / 2, format.height / 2);
            }
            ready.push_back(picture);
        }
    }

    /** Sends one NAL unit, draining output whenever the decoder asks for it. */
    bool send(const uint8_t* nal, size_t size, uint32_t slot) {
        for (int attempt = 0; attempt < 64; ++attempt) {
            const int result = edge264_decode_nal(decoder, nal, size, nullptr,
                reinterpret_cast<void*>(static_cast<uintptr_t>(slot)));
            if (result == EDGE264_FULL || result == EDGE264_DRAINFORMAT || result == EDGE264_WOULDBLOCK) {
                drain();
                continue;
            }
            return result != EDGE264_NOMEM && result != EDGE264_BADPARAM;
        }
        return false;
    }
};

Mvc* get(jlong handle) { return reinterpret_cast<Mvc*>(handle); }

void writeView(uint8_t* bits, int32_t stride, int bufferHeight, const Picture& picture, int view, int x, int y) {
    const int width = picture.width;
    const int height = picture.height;
    const size_t luma = size_t(width) * height;
    const uint8_t* source = picture.data.data() + (picture.stereo ? view : 0) * (luma + luma / 2);
    const int chromaStride = ((stride / 2) + 15) & ~15;
    uint8_t* planeY = bits;
    uint8_t* planeV = bits + size_t(stride) * bufferHeight;
    uint8_t* planeU = planeV + size_t(chromaStride) * (bufferHeight / 2);
    for (int row = 0; row < height; ++row) {
        std::memcpy(planeY + size_t(y + row) * stride + x, source + size_t(row) * width, width);
    }
    const uint8_t* cb = source + luma;
    const uint8_t* cr = cb + luma / 4;
    for (int row = 0; row < height / 2; ++row) {
        const size_t offset = size_t(y / 2 + row) * chromaStride + x / 2;
        std::memcpy(planeU + offset, cb + size_t(row) * (width / 2), width / 2);
        std::memcpy(planeV + offset, cr + size_t(row) * (width / 2), width / 2);
    }
}

}

extern "C" JNIEXPORT jlong JNICALL
Java_com_orion_playback_media3_MvcNative_open(JNIEnv*, jclass, jint threads) {
    auto mvc = std::make_unique<Mvc>();
    Edge264Settings settings{};
    settings.n_threads = static_cast<uint8_t>(std::clamp(threads, 0, 16));
    settings.min_reorder_depth = 0;
    if (edge264_open(&mvc->decoder, &settings) != 0 || !mvc->decoder) return 0;
    return reinterpret_cast<jlong>(mvc.release());
}

extern "C" JNIEXPORT jint JNICALL
Java_com_orion_playback_media3_MvcNative_decode(JNIEnv* env, jclass, jlong handle, jobject data,
                                               jint position, jint size, jlong timeUs) {
    auto* mvc = get(handle);
    const auto* bytes = static_cast<const uint8_t*>(env->GetDirectBufferAddress(data));
    const auto capacity = env->GetDirectBufferCapacity(data);
    if (!bytes || position < 0 || size <= 0 || size > 32 * 1024 * 1024 || size > capacity - position) return -1;
    mvc->input.assign(bytes + position, bytes + position + size);
    mvc->input.insert(mvc->input.end(), kInputPadding, 0);
    const uint32_t slot = mvc->serial++;
    mvc->times[slot % mvc->times.size()] = timeUs;
    const uint8_t* cursor = mvc->input.data();
    const uint8_t* end = cursor + size;
    const size_t first = edge264_find_start_code(cursor, end - cursor, 0);
    if (first >= size_t(end - cursor)) return -1;
    cursor += first + 3;
    int accepted = 0;
    while (cursor < end) {
        size_t length = edge264_find_start_code(cursor, end - cursor, 0);
        const uint8_t* next = cursor + length;
        // A four-byte start code leaves its leading zero at the end of the previous NAL.
        while (length > 0 && cursor[length - 1] == 0) --length;
        if (length > 0) {
            if (!mvc->send(cursor, length, slot)) return -1;
            ++accepted;
        }
        cursor = next + 3;
    }
    edge264_end_access_unit(mvc->decoder);
    mvc->drain();
    return accepted;
}

extern "C" JNIEXPORT void JNICALL
Java_com_orion_playback_media3_MvcNative_endOfStream(JNIEnv*, jclass, jlong handle) {
    auto* mvc = get(handle);
    edge264_end_stream(mvc->decoder);
    mvc->drain();
}

extern "C" JNIEXPORT jlong JNICALL
Java_com_orion_playback_media3_MvcNative_receive(JNIEnv* env, jclass, jlong handle, jlongArray info) {
    auto* mvc = get(handle);
    if (mvc->ready.empty()) return 0;
    auto* picture = mvc->ready.front();
    mvc->ready.pop_front();
    const jlong values[] = {picture->timeUs, picture->width, picture->height, picture->stereo ? 1 : 0};
    env->SetLongArrayRegion(info, 0, 4, values);
    return reinterpret_cast<jlong>(picture);
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_orion_playback_media3_MvcNative_draw(JNIEnv* env, jclass, jlong, jlong handle, jobject surface,
                                             jint layout, jboolean swapViews) {
    const auto* picture = reinterpret_cast<const Picture*>(handle);
    if (!picture) return false;
    std::unique_ptr<ANativeWindow, decltype(&ANativeWindow_release)> window(
        ANativeWindow_fromSurface(env, surface), ANativeWindow_release);
    if (!window) return false;
    const bool stereo = picture->stereo && layout != kLayoutMono;
    const int width = picture->width * (stereo && layout == kLayoutSideBySide ? 2 : 1);
    const int height = picture->height * (stereo && layout == kLayoutTopBottom ? 2 : 1);
    if ((ANativeWindow_getWidth(window.get()) != width || ANativeWindow_getHeight(window.get()) != height ||
         ANativeWindow_getFormat(window.get()) != kFormatYv12) &&
        ANativeWindow_setBuffersGeometry(window.get(), width, height, kFormatYv12) < 0) return false;
    ANativeWindow_Buffer buffer{};
    if (ANativeWindow_lock(window.get(), &buffer, nullptr) < 0) return false;
    const bool fits = buffer.width >= width && buffer.height >= height;
    if (fits) {
        auto* bits = static_cast<uint8_t*>(buffer.bits);
        // Left eye first: the base view is the left one unless the playlist marks it as right.
        const int left = swapViews && picture->stereo ? 1 : 0;
        if (!stereo) {
            writeView(bits, buffer.stride, buffer.height, *picture, left, 0, 0);
        } else if (layout == kLayoutSideBySide) {
            writeView(bits, buffer.stride, buffer.height, *picture, left, 0, 0);
            writeView(bits, buffer.stride, buffer.height, *picture, 1 - left, picture->width, 0);
        } else {
            writeView(bits, buffer.stride, buffer.height, *picture, left, 0, 0);
            writeView(bits, buffer.stride, buffer.height, *picture, 1 - left, 0, picture->height);
        }
    }
    return ANativeWindow_unlockAndPost(window.get()) == 0 && fits;
}

extern "C" JNIEXPORT void JNICALL
Java_com_orion_playback_media3_MvcNative_release(JNIEnv*, jclass, jlong handle, jlong picture) {
    if (picture) get(handle)->recycle(reinterpret_cast<Picture*>(picture));
}

extern "C" JNIEXPORT void JNICALL
Java_com_orion_playback_media3_MvcNative_flush(JNIEnv*, jclass, jlong handle) {
    auto* mvc = get(handle);
    edge264_discard_frames(mvc->decoder);
    for (auto* picture : mvc->ready) mvc->recycle(picture);
    mvc->ready.clear();
}

extern "C" JNIEXPORT void JNICALL
Java_com_orion_playback_media3_MvcNative_close(JNIEnv*, jclass, jlong handle) {
    delete get(handle);
}
