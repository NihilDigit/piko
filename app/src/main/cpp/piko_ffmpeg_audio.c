#include <android/log.h>
#include <dlfcn.h>
#include <jni.h>
#include <pthread.h>
#include <stddef.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>

#define LOG_TAG "Piko/FfmpegAudio"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, LOG_TAG, __VA_ARGS__)

// FFmpeg 8.x (avutil 60 / avcodec 62 / avformat 62) minimal public ABI prefixes.
// Field order strictly matches FFmpeg 8.0 headers; C compiler computes exact 32-bit / 64-bit offsets.

#define EXPECTED_AVUTIL_MAJOR 60
#define EXPECTED_AVCODEC_MAJOR 62
#define EXPECTED_AVFORMAT_MAJOR 62

#define AVMEDIA_TYPE_AUDIO 1
#define AV_NOPTS_VALUE ((int64_t)UINT64_C(0x8000000000000000))
#define AVSEEK_FLAG_BACKWARD 1
#define AVSEEK_SIZE 0x10000
#define AVERROR_EOF (-541478725)
#define AVERROR_EIO (-5)

enum {
    FMT_U8 = 0,
    FMT_S16 = 1,
    FMT_S32 = 2,
    FMT_FLT = 3,
    FMT_DBL = 4,
    FMT_U8P = 5,
    FMT_S16P = 6,
    FMT_S32P = 7,
    FMT_FLTP = 8,
    FMT_DBLP = 9,
};

typedef struct {
    int num;
    int den;
} MinAVRational;

typedef struct {
    const void *av_class;
    unsigned char *buffer;
} MinAVIOContext;

typedef struct {
    const void *av_class;
    const void *iformat;
    const void *oformat;
    void *priv_data;
    void *pb;
    int ctx_flags;
    unsigned int nb_streams;
    void **streams;
    unsigned int nb_stream_groups;
    void **stream_groups;
    unsigned int nb_chapters;
    void **chapters;
    char *url;
    int64_t start_time;
    int64_t duration;
} MinAVFormatContext;

typedef struct {
    const void *av_class;
    int index;
    int id;
    void *codecpar;
    void *priv_data;
    MinAVRational time_base;
} MinAVStream;

typedef struct {
    int order;
    int nb_channels;
    union {
        uint64_t mask;
        void *map;
    } u;
    void *opaque;
} MinAVChannelLayout;

typedef struct {
    int codec_type;
    int codec_id;
    uint32_t codec_tag;
    uint8_t *extradata;
    int extradata_size;
    void *coded_side_data;
    int nb_coded_side_data;
    int format;
    int64_t bit_rate;
    int bits_per_coded_sample;
    int bits_per_raw_sample;
    int profile;
    int level;
    int width;
    int height;
    MinAVRational sample_aspect_ratio;
    MinAVRational framerate;
    int field_order;
    int color_range;
    int color_primaries;
    int color_trc;
    int color_space;
    int chroma_location;
    int video_delay;
    MinAVChannelLayout ch_layout;
    int sample_rate;
} MinAVCodecParameters;

typedef struct {
    void *buf;
    int64_t pts;
    int64_t dts;
    uint8_t *data;
    int size;
    int stream_index;
} MinAVPacket;

typedef struct {
    uint8_t *data[8];
    int linesize[8];
    uint8_t **extended_data;
    int width;
    int height;
    int nb_samples;
    int format;
    int pict_type;
    MinAVRational sample_aspect_ratio;
    int64_t pts;
    int64_t pkt_dts;
    MinAVRational time_base;
    int quality;
    void *opaque;
    int repeat_pict;
    int sample_rate;
    void *buf[8];
    void **extended_buf;
    int nb_extended_buf;
    void **side_data;
    int nb_side_data;
    int flags;
    int color_range;
    int color_primaries;
    int color_trc;
    int colorspace;
    int chroma_location;
    int64_t best_effort_timestamp;
    void *metadata;
    int decode_error_flags;
    void *hw_frames_ctx;
    void *opaque_ref;
    size_t crop_top;
    size_t crop_bottom;
    size_t crop_left;
    size_t crop_right;
    void *private_ref;
    MinAVChannelLayout ch_layout;
    int64_t duration;
} MinAVFrame;

#if defined(__LP64__)
_Static_assert(offsetof(MinAVFormatContext, pb) == 32, "AVFormatContext.pb offset mismatch");
_Static_assert(offsetof(MinAVFormatContext, nb_streams) == 44, "AVFormatContext.nb_streams offset mismatch");
_Static_assert(offsetof(MinAVFormatContext, streams) == 48, "AVFormatContext.streams offset mismatch");
_Static_assert(offsetof(MinAVFormatContext, start_time) == 96, "AVFormatContext.start_time offset mismatch");
_Static_assert(offsetof(MinAVStream, codecpar) == 16, "AVStream.codecpar offset mismatch");
_Static_assert(offsetof(MinAVStream, time_base) == 32, "AVStream.time_base offset mismatch");
_Static_assert(offsetof(MinAVCodecParameters, ch_layout) + offsetof(MinAVChannelLayout, nb_channels) == 132, "AVCodecParameters.ch_layout.nb_channels offset mismatch");
_Static_assert(offsetof(MinAVCodecParameters, sample_rate) == 152, "AVCodecParameters.sample_rate offset mismatch");
_Static_assert(offsetof(MinAVPacket, pts) == 8, "AVPacket.pts offset mismatch");
_Static_assert(offsetof(MinAVPacket, stream_index) == 36, "AVPacket.stream_index offset mismatch");
_Static_assert(offsetof(MinAVFrame, nb_samples) == 112, "AVFrame.nb_samples offset mismatch");
_Static_assert(offsetof(MinAVFrame, format) == 116, "AVFrame.format offset mismatch");
_Static_assert(offsetof(MinAVFrame, sample_rate) == 180, "AVFrame.sample_rate offset mismatch");
_Static_assert(offsetof(MinAVFrame, ch_layout) == 384, "AVFrame.ch_layout offset mismatch");
_Static_assert(offsetof(MinAVFrame, ch_layout) + offsetof(MinAVChannelLayout, nb_channels) == 388, "AVFrame.ch_layout.nb_channels offset mismatch");
#endif

typedef struct {
    int loaded;
    int failed;
    unsigned (*avutil_version)(void);
    unsigned (*avcodec_version)(void);
    unsigned (*avformat_version)(void);
    void *(*av_malloc)(size_t size);
    void (*av_freep)(void *ptr);
    void *(*av_frame_alloc)(void);
    void (*av_frame_free)(void **frame);
    void (*av_frame_unref)(void *frame);
    const void *(*avcodec_find_decoder)(int id);
    void *(*avcodec_alloc_context3)(const void *codec);
    void (*avcodec_free_context)(void **avctx);
    int (*avcodec_parameters_to_context)(void *codec, const void *par);
    int (*avcodec_open2)(void *avctx, const void *codec, void **options);
    void (*avcodec_flush_buffers)(void *avctx);
    int (*avcodec_send_packet)(void *avctx, const void *avpkt);
    int (*avcodec_receive_frame)(void *avctx, void *frame);
    void *(*av_packet_alloc)(void);
    void (*av_packet_free)(void **pkt);
    void (*av_packet_unref)(void *pkt);
    void *(*avformat_alloc_context)(void);
    int (*avformat_open_input)(void **ps, const char *url, const void *fmt, void **options);
    int (*avformat_find_stream_info)(void *ic, void **options);
    void (*avformat_close_input)(void **s);
    int (*av_read_frame)(void *s, void *pkt);
    int (*av_seek_frame)(void *s, int stream_index, int64_t timestamp, int flags);
    void *(*avio_alloc_context)(
        unsigned char *buffer,
        int buffer_size,
        int write_flag,
        void *opaque,
        int (*read_packet)(void *opaque, uint8_t *buf, int buf_size),
        int (*write_packet)(void *opaque, const uint8_t *buf, int buf_size),
        int64_t (*seek)(void *opaque, int64_t offset, int whence)
    );
    void (*avio_context_free)(void **s);
} FfmpegApi;

static FfmpegApi g_ff;
static pthread_mutex_t g_ff_lock = PTHREAD_MUTEX_INITIALIZER;

static int load_ffmpeg_api(void) {
    pthread_mutex_lock(&g_ff_lock);
    if (g_ff.loaded) {
        pthread_mutex_unlock(&g_ff_lock);
        return 1;
    }
    if (g_ff.failed) {
        pthread_mutex_unlock(&g_ff_lock);
        return 0;
    }

    void *h_util = dlopen("libavutil.so", RTLD_NOW | RTLD_GLOBAL);
    void *h_codec = dlopen("libavcodec.so", RTLD_NOW | RTLD_GLOBAL);
    void *h_fmt = dlopen("libavformat.so", RTLD_NOW | RTLD_GLOBAL);
    if (!h_util || !h_codec || !h_fmt) {
        LOGW("dlopen FFmpeg failed: util=%p codec=%p fmt=%p err=%s", h_util, h_codec, h_fmt, dlerror());
        g_ff.failed = 1;
        pthread_mutex_unlock(&g_ff_lock);
        return 0;
    }

#define LOAD_SYM(handle, name)                                     \
    do {                                                           \
        g_ff.name = dlsym((handle), #name);                        \
        if (!g_ff.name) {                                          \
            LOGW("Missing FFmpeg symbol: %s", #name);              \
            g_ff.failed = 1;                                       \
            pthread_mutex_unlock(&g_ff_lock);                      \
            return 0;                                              \
        }                                                          \
    } while (0)

    LOAD_SYM(h_util, avutil_version);
    LOAD_SYM(h_util, av_malloc);
    LOAD_SYM(h_util, av_freep);
    LOAD_SYM(h_util, av_frame_alloc);
    LOAD_SYM(h_util, av_frame_free);
    LOAD_SYM(h_util, av_frame_unref);

    LOAD_SYM(h_codec, avcodec_version);
    LOAD_SYM(h_codec, avcodec_find_decoder);
    LOAD_SYM(h_codec, avcodec_alloc_context3);
    LOAD_SYM(h_codec, avcodec_free_context);
    LOAD_SYM(h_codec, avcodec_parameters_to_context);
    LOAD_SYM(h_codec, avcodec_open2);
    LOAD_SYM(h_codec, avcodec_flush_buffers);
    LOAD_SYM(h_codec, avcodec_send_packet);
    LOAD_SYM(h_codec, avcodec_receive_frame);
    LOAD_SYM(h_codec, av_packet_alloc);
    LOAD_SYM(h_codec, av_packet_free);
    LOAD_SYM(h_codec, av_packet_unref);

    LOAD_SYM(h_fmt, avformat_version);
    LOAD_SYM(h_fmt, avformat_alloc_context);
    LOAD_SYM(h_fmt, avformat_open_input);
    LOAD_SYM(h_fmt, avformat_find_stream_info);
    LOAD_SYM(h_fmt, avformat_close_input);
    LOAD_SYM(h_fmt, av_read_frame);
    LOAD_SYM(h_fmt, av_seek_frame);
    LOAD_SYM(h_fmt, avio_alloc_context);
    LOAD_SYM(h_fmt, avio_context_free);
#undef LOAD_SYM

    unsigned u_maj = g_ff.avutil_version() >> 16;
    unsigned c_maj = g_ff.avcodec_version() >> 16;
    unsigned f_maj = g_ff.avformat_version() >> 16;
    if (u_maj != EXPECTED_AVUTIL_MAJOR || c_maj != EXPECTED_AVCODEC_MAJOR || f_maj != EXPECTED_AVFORMAT_MAJOR) {
        LOGW("Incompatible FFmpeg major versions: util=%u codec=%u fmt=%u", u_maj, c_maj, f_maj);
        g_ff.failed = 1;
        pthread_mutex_unlock(&g_ff_lock);
        return 0;
    }

    g_ff.loaded = 1;
    pthread_mutex_unlock(&g_ff_lock);
    return 1;
}

typedef struct {
    JavaVM *jvm;
    JNIEnv *active_env;
    jobject callback_ref;
    jmethodID read_at_mid;
    jbyteArray io_buf;
    int io_buf_cap;

    int64_t total_size;
    int64_t io_pos;

    void *avio;
    void *fmt_ctx;
    void *codec_ctx;
    void *pkt;
    void *frame;

    int audio_stream_idx;
    int time_base_num;
    int time_base_den;
    int64_t container_start_us;
    int sample_rate;
    int channels;
    int64_t current_pts_ms;
    int eof_reached;
    int last_io_error;
    int frame_has_pending;
    int frame_sample_offset;
} AudioDecoderCtx;

// Kotlin IoCallback.readAt return protocol:
//   > 0 : bytes read
//     0 : real EOF
//    -1 : reader closed
//   <= -2 : transient/network I/O error
static int avio_read_cb(void *opaque, uint8_t *buf, int buf_size) {
    AudioDecoderCtx *ctx = (AudioDecoderCtx *)opaque;
    if (!ctx || !ctx->active_env || buf_size <= 0) return AVERROR_EIO;
    if (ctx->io_pos >= ctx->total_size) return AVERROR_EOF;

    JNIEnv *env = ctx->active_env;
    int to_read = buf_size;
    if (to_read > ctx->io_buf_cap) to_read = ctx->io_buf_cap;
    int64_t rem = ctx->total_size - ctx->io_pos;
    if ((int64_t)to_read > rem) to_read = (int)rem;

    jint n = (*env)->CallIntMethod(env, ctx->callback_ref, ctx->read_at_mid, (jlong)ctx->io_pos, ctx->io_buf, (jint)to_read);
    if ((*env)->ExceptionCheck(env)) {
        (*env)->ExceptionClear(env);
        ctx->last_io_error = 1;
        LOGW("avio_read_cb JNI exception at pos=%lld toRead=%d", (long long)ctx->io_pos, to_read);
        return AVERROR_EIO;
    }
    if (n <= -2) {
        ctx->last_io_error = 1;
        LOGW("avio_read_cb I/O error at pos=%lld/%lld toRead=%d code=%d", (long long)ctx->io_pos, (long long)ctx->total_size, to_read, (int)n);
        return AVERROR_EIO;
    }
    if (n <= 0) {
        return AVERROR_EOF;
    }
    (*env)->GetByteArrayRegion(env, ctx->io_buf, 0, n, (jbyte *)buf);
    ctx->io_pos += n;
    return n;
}

static int64_t avio_seek_cb(void *opaque, int64_t offset, int whence) {
    AudioDecoderCtx *ctx = (AudioDecoderCtx *)opaque;
    if (!ctx) return -1;
    int clean = whence & ~0x20000; // mask AVSEEK_FORCE
    if (clean == AVSEEK_SIZE) return ctx->total_size;
    int64_t target = 0;
    if (clean == 0) { // SEEK_SET
        target = offset;
    } else if (clean == 1) { // SEEK_CUR
        target = ctx->io_pos + offset;
    } else if (clean == 2) { // SEEK_END
        target = ctx->total_size + offset;
    } else {
        return -1;
    }
    if (target < 0) return -1;
    if (target > ctx->total_size) target = ctx->total_size;
    ctx->io_pos = target;
    return target;
}

static void destroy_ctx(JNIEnv *env, AudioDecoderCtx *ctx) {
    if (!ctx) return;
    ctx->active_env = env;
    if (ctx->frame) g_ff.av_frame_free(&ctx->frame);
    if (ctx->pkt) g_ff.av_packet_free(&ctx->pkt);
    if (ctx->codec_ctx) g_ff.avcodec_free_context(&ctx->codec_ctx);
    if (ctx->fmt_ctx) g_ff.avformat_close_input(&ctx->fmt_ctx);
    if (ctx->avio) {
        MinAVIOContext *avio = (MinAVIOContext *)ctx->avio;
        if (avio->buffer) {
            g_ff.av_freep(&avio->buffer);
        }
        g_ff.avio_context_free(&ctx->avio);
    }
    if (env) {
        if (ctx->io_buf) (*env)->DeleteGlobalRef(env, ctx->io_buf);
        if (ctx->callback_ref) (*env)->DeleteGlobalRef(env, ctx->callback_ref);
    }
    free(ctx);
}

static int downmix_frame_to_mono_float(const MinAVFrame *f, int fallback_channels, int sample_offset, float *out, int max_samples) {
    int total = f->nb_samples;
    if (total <= 0 || sample_offset < 0 || sample_offset >= total || max_samples <= 0) return 0;
    int n = total - sample_offset;
    if (n > max_samples) n = max_samples;
    int frame_ch = f->ch_layout.nb_channels;
    int ch = (frame_ch >= 1 && frame_ch <= 64) ? frame_ch : (fallback_channels > 0 ? fallback_channels : 1);
    float inv_ch = 1.0f / (float)ch;
    uint8_t **planes = f->extended_data ? f->extended_data : (uint8_t **)f->data;
    int is_planar = (f->format >= FMT_U8P && f->format <= FMT_DBLP);
    if (is_planar) {
        if (!planes) return 0;
        // Guard against mid-stream channel layout shrink or malformed frames with null planes.
        int valid_ch = 0;
        while (valid_ch < ch && planes[valid_ch] != NULL) {
            valid_ch++;
        }
        if (valid_ch <= 0) return 0;
        ch = valid_ch;
        inv_ch = 1.0f / (float)ch;
    }

    switch (f->format) {
        case FMT_FLTP:
            for (int i = 0; i < n; i++) {
                int idx = sample_offset + i;
                float sum = 0.0f;
                for (int c = 0; c < ch; c++) sum += ((const float *)planes[c])[idx];
                out[i] = sum * inv_ch;
            }
            return n;
        case FMT_S16P:
            for (int i = 0; i < n; i++) {
                int idx = sample_offset + i;
                float sum = 0.0f;
                for (int c = 0; c < ch; c++) sum += (float)((const int16_t *)planes[c])[idx] / 32768.0f;
                out[i] = sum * inv_ch;
            }
            return n;
        case FMT_S32P:
            for (int i = 0; i < n; i++) {
                int idx = sample_offset + i;
                float sum = 0.0f;
                for (int c = 0; c < ch; c++) sum += (float)((double)((const int32_t *)planes[c])[idx] / 2147483648.0);
                out[i] = sum * inv_ch;
            }
            return n;
        case FMT_DBLP:
            for (int i = 0; i < n; i++) {
                int idx = sample_offset + i;
                double sum = 0.0;
                for (int c = 0; c < ch; c++) sum += ((const double *)planes[c])[idx];
                out[i] = (float)(sum * inv_ch);
            }
            return n;
        case FMT_U8P:
            for (int i = 0; i < n; i++) {
                int idx = sample_offset + i;
                float sum = 0.0f;
                for (int c = 0; c < ch; c++) sum += ((float)planes[c][idx] - 128.0f) / 128.0f;
                out[i] = sum * inv_ch;
            }
            return n;
        case FMT_FLT: {
            const float *src = (const float *)f->data[0];
            if (!src) return 0;
            for (int i = 0; i < n; i++) {
                float sum = 0.0f;
                int base = (sample_offset + i) * ch;
                for (int c = 0; c < ch; c++) sum += src[base + c];
                out[i] = sum * inv_ch;
            }
            return n;
        }
        case FMT_S16: {
            const int16_t *src = (const int16_t *)f->data[0];
            if (!src) return 0;
            for (int i = 0; i < n; i++) {
                float sum = 0.0f;
                int base = (sample_offset + i) * ch;
                for (int c = 0; c < ch; c++) sum += (float)src[base + c] / 32768.0f;
                out[i] = sum * inv_ch;
            }
            return n;
        }
        case FMT_S32: {
            const int32_t *src = (const int32_t *)f->data[0];
            if (!src) return 0;
            for (int i = 0; i < n; i++) {
                double sum = 0.0;
                int base = (sample_offset + i) * ch;
                for (int c = 0; c < ch; c++) sum += (double)src[base + c] / 2147483648.0;
                out[i] = (float)(sum * inv_ch);
            }
            return n;
        }
        case FMT_DBL: {
            const double *src = (const double *)f->data[0];
            if (!src) return 0;
            for (int i = 0; i < n; i++) {
                double sum = 0.0;
                int base = (sample_offset + i) * ch;
                for (int c = 0; c < ch; c++) sum += src[base + c];
                out[i] = (float)(sum * inv_ch);
            }
            return n;
        }
        case FMT_U8: {
            const uint8_t *src = f->data[0];
            if (!src) return 0;
            for (int i = 0; i < n; i++) {
                float sum = 0.0f;
                int base = (sample_offset + i) * ch;
                for (int c = 0; c < ch; c++) sum += ((float)src[base + c] - 128.0f) / 128.0f;
                out[i] = sum * inv_ch;
            }
            return n;
        }
        default:
            return 0;
    }
}

JNIEXPORT jlong JNICALL
Java_dev_piko_ui_screens_player_AndroidFfmpegAudioBridge_nativeOpen(
    JNIEnv *env,
    jobject thiz,
    jobject callback,
    jlong totalSize,
    jint preferredAudioOrdinal,
    jintArray outMeta
) {
    if (!load_ffmpeg_api()) return 0;

    AudioDecoderCtx *ctx = (AudioDecoderCtx *)calloc(1, sizeof(AudioDecoderCtx));
    if (!ctx) return 0;
    (*env)->GetJavaVM(env, &ctx->jvm);
    ctx->active_env = env;
    ctx->total_size = totalSize;
    ctx->audio_stream_idx = -1;

    jclass cls = (*env)->GetObjectClass(env, callback);
    ctx->read_at_mid = (*env)->GetMethodID(env, cls, "readAt", "(J[BI)I");
    (*env)->DeleteLocalRef(env, cls);
    if (!ctx->read_at_mid) {
        destroy_ctx(env, ctx);
        return 0;
    }
    ctx->callback_ref = (*env)->NewGlobalRef(env, callback);
    ctx->io_buf_cap = 65536;
    jbyteArray local_buf = (*env)->NewByteArray(env, ctx->io_buf_cap);
    if (!local_buf) {
        destroy_ctx(env, ctx);
        return 0;
    }
    ctx->io_buf = (jbyteArray)(*env)->NewGlobalRef(env, local_buf);
    (*env)->DeleteLocalRef(env, local_buf);

    unsigned char *avio_buf = (unsigned char *)g_ff.av_malloc(65536);
    if (!avio_buf) {
        destroy_ctx(env, ctx);
        return 0;
    }
    ctx->avio = g_ff.avio_alloc_context(avio_buf, 65536, 0, ctx, avio_read_cb, NULL, avio_seek_cb);
    if (!ctx->avio) {
        g_ff.av_freep(&avio_buf);
        destroy_ctx(env, ctx);
        return 0;
    }

    ctx->fmt_ctx = g_ff.avformat_alloc_context();
    if (!ctx->fmt_ctx) {
        destroy_ctx(env, ctx);
        return 0;
    }
    ((MinAVFormatContext *)ctx->fmt_ctx)->pb = ctx->avio;

    int open_ret = g_ff.avformat_open_input(&ctx->fmt_ctx, "", NULL, NULL);
    if (open_ret < 0) {
        LOGW("avformat_open_input failed: ret=%d size=%lld", open_ret, (long long)totalSize);
        destroy_ctx(env, ctx);
        return 0;
    }
    int info_ret = g_ff.avformat_find_stream_info(ctx->fmt_ctx, NULL);
    if (info_ret < 0) {
        LOGW("avformat_find_stream_info failed: ret=%d", info_ret);
        destroy_ctx(env, ctx);
        return 0;
    }

    MinAVFormatContext *fc = (MinAVFormatContext *)ctx->fmt_ctx;
    ctx->container_start_us = (fc->start_time == AV_NOPTS_VALUE) ? 0 : fc->start_time;

    int chosen_idx = -1;
    int audio_ordinal = 0;
    int first_audio_idx = -1;
    for (unsigned int i = 0; i < fc->nb_streams; i++) {
        MinAVStream *st = (MinAVStream *)fc->streams[i];
        if (!st || !st->codecpar) continue;
        MinAVCodecParameters *cp = (MinAVCodecParameters *)st->codecpar;
        if (cp->codec_type == AVMEDIA_TYPE_AUDIO) {
            if (first_audio_idx < 0) first_audio_idx = (int)i;
            if (audio_ordinal == preferredAudioOrdinal) {
                chosen_idx = (int)i;
                break;
            }
            audio_ordinal++;
        }
    }
    if (chosen_idx < 0) chosen_idx = first_audio_idx;
    if (chosen_idx < 0) {
        destroy_ctx(env, ctx);
        return 0;
    }

    ctx->audio_stream_idx = chosen_idx;
    MinAVStream *st = (MinAVStream *)fc->streams[chosen_idx];
    MinAVCodecParameters *cp = (MinAVCodecParameters *)st->codecpar;
    ctx->time_base_num = st->time_base.num > 0 ? st->time_base.num : 1;
    ctx->time_base_den = st->time_base.den > 0 ? st->time_base.den : 1;
    ctx->sample_rate = (cp->sample_rate >= 8000 && cp->sample_rate <= 384000) ? cp->sample_rate : 48000;
    ctx->channels = (cp->ch_layout.nb_channels >= 1 && cp->ch_layout.nb_channels <= 16) ? cp->ch_layout.nb_channels : 2;

    const void *decoder = g_ff.avcodec_find_decoder(cp->codec_id);
    if (!decoder) {
        destroy_ctx(env, ctx);
        return 0;
    }
    ctx->codec_ctx = g_ff.avcodec_alloc_context3(decoder);
    if (!ctx->codec_ctx ||
        g_ff.avcodec_parameters_to_context(ctx->codec_ctx, cp) < 0 ||
        g_ff.avcodec_open2(ctx->codec_ctx, decoder, NULL) < 0) {
        destroy_ctx(env, ctx);
        return 0;
    }

    ctx->pkt = g_ff.av_packet_alloc();
    ctx->frame = g_ff.av_frame_alloc();
    if (!ctx->pkt || !ctx->frame) {
        destroy_ctx(env, ctx);
        return 0;
    }

    if (outMeta && (*env)->GetArrayLength(env, outMeta) >= 2) {
        jint meta[2] = { ctx->sample_rate, ctx->channels };
        (*env)->SetIntArrayRegion(env, outMeta, 0, 2, meta);
    }

    LOGI("nativeOpen ok: streams=%u chosen=%d codecId=%d sr=%d ch=%d tb=%d/%d startUs=%lld size=%lld",
         fc->nb_streams, chosen_idx, cp->codec_id, ctx->sample_rate, ctx->channels,
         ctx->time_base_num, ctx->time_base_den, (long long)ctx->container_start_us, (long long)ctx->total_size);

    ctx->active_env = NULL;
    return (jlong)(uintptr_t)ctx;
}

JNIEXPORT jint JNICALL
Java_dev_piko_ui_screens_player_AndroidFfmpegAudioBridge_nativeSeekTo(
    JNIEnv *env,
    jobject thiz,
    jlong handle,
    jlong positionMs
) {
    AudioDecoderCtx *ctx = (AudioDecoderCtx *)(uintptr_t)handle;
    if (!ctx) return -1;
    ctx->active_env = env;
    ctx->eof_reached = 0;
    ctx->last_io_error = 0;
    if (ctx->frame_has_pending) {
        g_ff.av_frame_unref(ctx->frame);
        ctx->frame_has_pending = 0;
        ctx->frame_sample_offset = 0;
    }

    int64_t pos_ms = positionMs > 0 ? positionMs : 0;
    int64_t target_us = ctx->container_start_us + pos_ms * 1000LL;
    int64_t ts = (int64_t)((double)target_us / 1000000.0 * (double)ctx->time_base_den / (double)ctx->time_base_num);
    int ret = g_ff.av_seek_frame(ctx->fmt_ctx, ctx->audio_stream_idx, ts, AVSEEK_FLAG_BACKWARD);
    if (ret < 0 && !ctx->last_io_error) {
        int fallback_ret = g_ff.av_seek_frame(ctx->fmt_ctx, -1, target_us, AVSEEK_FLAG_BACKWARD);
        if (fallback_ret < 0) {
            LOGW("nativeSeekTo failed: primary=%d fallback=%d posMs=%lld ioErr=%d",
                 ret, fallback_ret, (long long)pos_ms, ctx->last_io_error);
        }
        ret = fallback_ret;
    }
    if (ctx->last_io_error && ret >= 0) {
        ret = AVERROR_EIO;
    }
    if (ret >= 0) {
        g_ff.avcodec_flush_buffers(ctx->codec_ctx);
        ctx->current_pts_ms = pos_ms;
    }
    ctx->active_env = NULL;
    return ret;
}

// Returns:
//   > 0 : sample count written into outMono (outFrameInfo[0] = ptsMs, outFrameInfo[1] = sampleRate)
//    -1 : real end of stream
//    -2 : transient/network I/O error
JNIEXPORT jint JNICALL
Java_dev_piko_ui_screens_player_AndroidFfmpegAudioBridge_nativeDecodeNext(
    JNIEnv *env,
    jobject thiz,
    jlong handle,
    jfloatArray outMono,
    jlongArray outFrameInfo
) {
    AudioDecoderCtx *ctx = (AudioDecoderCtx *)(uintptr_t)handle;
    if (!ctx || !outMono || !outFrameInfo) return -2;
    ctx->active_env = env;

    jsize max_samples = (*env)->GetArrayLength(env, outMono);
    jsize info_len = (*env)->GetArrayLength(env, outFrameInfo);
    while (1) {
        if (!ctx->frame_has_pending) {
            int rec = g_ff.avcodec_receive_frame(ctx->codec_ctx, ctx->frame);
            if (rec >= 0) {
                ctx->frame_has_pending = 1;
                ctx->frame_sample_offset = 0;
            }
        }
        if (ctx->frame_has_pending) {
            MinAVFrame *f = (MinAVFrame *)ctx->frame;
            int frame_sr = (f->sample_rate >= 8000 && f->sample_rate <= 384000) ? f->sample_rate : ctx->sample_rate;
            int64_t frame_pts_ms = ctx->current_pts_ms;
            jfloat *dst = (*env)->GetFloatArrayElements(env, outMono, NULL);
            int produced = dst
                ? downmix_frame_to_mono_float(f, ctx->channels, ctx->frame_sample_offset, dst, max_samples)
                : 0;
            if (dst) (*env)->ReleaseFloatArrayElements(env, outMono, dst, 0);
            if (produced > 0) {
                ctx->frame_sample_offset += produced;
                ctx->current_pts_ms += ((int64_t)produced * 1000LL) / frame_sr;
                if (ctx->frame_sample_offset >= f->nb_samples) {
                    g_ff.av_frame_unref(ctx->frame);
                    ctx->frame_has_pending = 0;
                    ctx->frame_sample_offset = 0;
                }
                jlong info[2] = { (jlong)frame_pts_ms, (jlong)frame_sr };
                (*env)->SetLongArrayRegion(env, outFrameInfo, 0, info_len >= 2 ? 2 : 1, info);
                ctx->active_env = NULL;
                return produced;
            }
            g_ff.av_frame_unref(ctx->frame);
            ctx->frame_has_pending = 0;
            ctx->frame_sample_offset = 0;
            continue;
        }

        if (ctx->last_io_error) {
            ctx->active_env = NULL;
            return -2;
        }
        if (ctx->eof_reached) {
            ctx->active_env = NULL;
            return -1;
        }

        int read_code = g_ff.av_read_frame(ctx->fmt_ctx, ctx->pkt);
        if (read_code == AVERROR_EOF && !ctx->last_io_error) {
            ctx->eof_reached = 1;
            g_ff.avcodec_send_packet(ctx->codec_ctx, NULL);
            continue;
        }
        if (read_code < 0) {
            LOGW("av_read_frame error: code=%d ioErr=%d ioPos=%lld/%lld curPtsMs=%lld",
                 read_code, ctx->last_io_error, (long long)ctx->io_pos, (long long)ctx->total_size, (long long)ctx->current_pts_ms);
            ctx->last_io_error = 1;
            ctx->active_env = NULL;
            return -2;
        }

        MinAVPacket *p = (MinAVPacket *)ctx->pkt;
        if (p->stream_index == ctx->audio_stream_idx) {
            int64_t raw_pts = (p->pts != AV_NOPTS_VALUE) ? p->pts : p->dts;
            if (raw_pts != AV_NOPTS_VALUE) {
                int64_t pts_us = (int64_t)((double)raw_pts * (double)ctx->time_base_num / (double)ctx->time_base_den * 1000000.0);
                int64_t rel_ms = (pts_us - ctx->container_start_us) / 1000LL;
                ctx->current_pts_ms = rel_ms > 0 ? rel_ms : 0;
            }
            g_ff.avcodec_send_packet(ctx->codec_ctx, ctx->pkt);
        }
        g_ff.av_packet_unref(ctx->pkt);
    }
}

JNIEXPORT void JNICALL
Java_dev_piko_ui_screens_player_AndroidFfmpegAudioBridge_nativeClose(
    JNIEnv *env,
    jobject thiz,
    jlong handle
) {
    AudioDecoderCtx *ctx = (AudioDecoderCtx *)(uintptr_t)handle;
    destroy_ctx(env, ctx);
}
