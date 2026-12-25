#include <android/native_window_jni.h>
#include <jni.h>
#include <algorithm>
#include <memory>

extern "C" {
#include <libavcodec/avcodec.h>
#include <libavutil/mem.h>
#include <libswscale/swscale.h>
}

namespace {

struct VideoDecoder {
    AVCodecContext* codec = nullptr;
    AVPacket* packet = nullptr;
    SwsContext* scale = nullptr;

    ~VideoDecoder() {
        sws_freeContext(scale);
        av_packet_free(&packet);
        avcodec_free_context(&codec);
    }
};

}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_orion_playback_media3_Vc1Native_supported(JNIEnv*, jclass) {
    return avcodec_find_decoder(AV_CODEC_ID_VC1) != nullptr;
}

extern "C" JNIEXPORT jlong JNICALL
Java_com_orion_playback_media3_Vc1Native_open(JNIEnv* env, jclass, jbyteArray extra) {
    const auto* codec = avcodec_find_decoder(AV_CODEC_ID_VC1);
    if (!codec) return 0;
    auto decoder = std::make_unique<VideoDecoder>();
    decoder->codec = avcodec_alloc_context3(codec);
    decoder->packet = av_packet_alloc();
    if (!decoder->codec || !decoder->packet) return 0;
    auto* context = decoder->codec;
    context->pkt_timebase = {1, 1000000};
    context->thread_count = 2;
    context->max_pixels = 4096LL * 2304;
    const auto size = env->GetArrayLength(extra);
    if (size < 0 || size > 1024 * 1024) return 0;
    if (size > 0) {
        context->extradata = static_cast<uint8_t*>(av_mallocz(size + AV_INPUT_BUFFER_PADDING_SIZE));
        if (!context->extradata) return 0;
        context->extradata_size = size;
        env->GetByteArrayRegion(extra, 0, size, reinterpret_cast<jbyte*>(context->extradata));
        if (env->ExceptionCheck()) return 0;
    }
    return avcodec_open2(context, codec, nullptr) < 0 ? 0 : reinterpret_cast<jlong>(decoder.release());
}

extern "C" JNIEXPORT jint JNICALL
Java_com_orion_playback_media3_Vc1Native_send(JNIEnv* env, jclass, jlong handle, jobject data,
                                             jint position, jint size, jlong time, jboolean end) {
    auto* decoder = reinterpret_cast<VideoDecoder*>(handle);
    if (end) return avcodec_send_packet(decoder->codec, nullptr);
    const auto* input = static_cast<const uint8_t*>(env->GetDirectBufferAddress(data));
    const auto capacity = env->GetDirectBufferCapacity(data);
    if (!input || position < 0 || size <= 0 || size > 8 * 1024 * 1024 || size > capacity - position) return -1;
    auto* packet = decoder->packet;
    if (av_new_packet(packet, size) < 0) return -1;
    std::copy_n(input + position, size, packet->data);
    packet->pts = time;
    const int result = avcodec_send_packet(decoder->codec, packet);
    av_packet_unref(packet);
    return result;
}

extern "C" JNIEXPORT jlong JNICALL
Java_com_orion_playback_media3_Vc1Native_receive(JNIEnv* env, jclass, jlong handle, jlongArray info) {
    auto* decoder = reinterpret_cast<VideoDecoder*>(handle);
    AVFrame* frame = av_frame_alloc();
    if (!frame) return -1;
    const int result = avcodec_receive_frame(decoder->codec, frame);
    if (result < 0) {
        av_frame_free(&frame);
        return result == AVERROR(EAGAIN) || result == AVERROR_EOF ? 0 : -1;
    }
    const jlong metadata[] = {frame->best_effort_timestamp, frame->width, frame->height};
    env->SetLongArrayRegion(info, 0, 3, metadata);
    if (env->ExceptionCheck()) {
        av_frame_free(&frame);
        return -1;
    }
    return reinterpret_cast<jlong>(frame);
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_orion_playback_media3_Vc1Native_draw(JNIEnv* env, jclass, jlong handle, jlong picture, jobject surface) {
    auto* decoder = reinterpret_cast<VideoDecoder*>(handle);
    const auto* frame = reinterpret_cast<const AVFrame*>(picture);
    if (!decoder || !frame) return false;
    std::unique_ptr<ANativeWindow, decltype(&ANativeWindow_release)> window(
        ANativeWindow_fromSurface(env, surface), ANativeWindow_release);
    if (!window) return false;
    decoder->scale = sws_getCachedContext(decoder->scale, frame->width, frame->height,
        static_cast<AVPixelFormat>(frame->format), frame->width, frame->height, AV_PIX_FMT_RGBA,
        SWS_BILINEAR, nullptr, nullptr, nullptr);
    if (!decoder->scale) return false;
    const int matrix = frame->colorspace == AVCOL_SPC_BT709 || frame->height >= 720
        ? SWS_CS_ITU709 : SWS_CS_ITU601;
    const auto* coefficients = sws_getCoefficients(matrix);
    if (sws_setColorspaceDetails(decoder->scale, coefficients, frame->color_range == AVCOL_RANGE_JPEG,
            coefficients, 1, 0, 1 << 16, 1 << 16) < 0) return false;
    if ((ANativeWindow_getWidth(window.get()) != frame->width ||
         ANativeWindow_getHeight(window.get()) != frame->height ||
         ANativeWindow_getFormat(window.get()) != WINDOW_FORMAT_RGBA_8888) &&
        ANativeWindow_setBuffersGeometry(window.get(), frame->width, frame->height, WINDOW_FORMAT_RGBA_8888) < 0) {
        return false;
    }
    ANativeWindow_Buffer buffer{};
    if (ANativeWindow_lock(window.get(), &buffer, nullptr) < 0) return false;
    uint8_t* outputs[4] = {static_cast<uint8_t*>(buffer.bits)};
    const int strides[4] = {buffer.stride * 4};
    const bool drawn = buffer.width >= frame->width && buffer.height >= frame->height &&
        sws_scale(decoder->scale, frame->data, frame->linesize, 0, frame->height, outputs, strides) == frame->height;
    return ANativeWindow_unlockAndPost(window.get()) == 0 && drawn;
}

extern "C" JNIEXPORT void JNICALL
Java_com_orion_playback_media3_Vc1Native_freeFrame(JNIEnv*, jclass, jlong frameHandle) {
    auto* frame = reinterpret_cast<AVFrame*>(frameHandle);
    av_frame_free(&frame);
}

extern "C" JNIEXPORT void JNICALL
Java_com_orion_playback_media3_Vc1Native_flush(JNIEnv*, jclass, jlong handle) {
    avcodec_flush_buffers(reinterpret_cast<VideoDecoder*>(handle)->codec);
}

extern "C" JNIEXPORT void JNICALL
Java_com_orion_playback_media3_Vc1Native_close(JNIEnv*, jclass, jlong handle) {
    delete reinterpret_cast<VideoDecoder*>(handle);
}
