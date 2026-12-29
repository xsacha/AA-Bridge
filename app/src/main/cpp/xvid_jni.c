#include <pthread.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>

#include "xvid.h"

#ifndef XVID_NO_JNI
#include <jni.h>
#include <android/log.h>
#define LOG_TAG "XvidMpeg4"
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#else
#include <stdio.h>
#define LOGE(...) do { fprintf(stderr, "[XvidMpeg4 E] " __VA_ARGS__); fprintf(stderr, "\n"); } while (0)
#define LOGI(...) do { fprintf(stdout, "[XvidMpeg4 I] " __VA_ARGS__); fprintf(stdout, "\n"); } while (0)
#endif

static pthread_once_t g_xvid_init_once = PTHREAD_ONCE_INIT;
static int g_xvid_init_rc = -1;

static void xvid_do_global_init(void) {
    xvid_gbl_init_t init;
    memset(&init, 0, sizeof(init));
    init.version = XVID_VERSION;
    init.cpu_flags = 0; /* generic portable C build */
    init.debug = 0;
    g_xvid_init_rc = xvid_global(NULL, XVID_GBL_INIT, &init, NULL);
    if (g_xvid_init_rc < 0) {
        LOGE("xvid_global(XVID_GBL_INIT) failed: %d", g_xvid_init_rc);
    }
}

static inline uint8_t clamp_u8(int v) {
    if (v < 0) return 0;
    if (v > 255) return 255;
    return (uint8_t)v;
}

/**
 * Converts Android PixelFormat.RGBA_8888 (bytes R, G, B, A) into I420 (Y, U, V planar)
 * using BT.601 limited-range integer math. Honors arbitrary rowStride and pixelStride
 * so Mali/MediaTek padded ImageReader planes never skew or swap channels.
 */
static void rgba_to_i420(
    const uint8_t *rgba,
    int width,
    int height,
    int row_stride,
    int pixel_stride,
    uint8_t *y_plane,
    uint8_t *u_plane,
    uint8_t *v_plane
) {
    const int uv_width = width >> 1;

    for (int row = 0; row < height; row += 2) {
        const uint8_t *src0 = rgba + (size_t)row * (size_t)row_stride;
        const uint8_t *src1 = src0 + (size_t)row_stride;
        uint8_t *y0 = y_plane + (size_t)row * (size_t)width;
        uint8_t *y1 = y0 + (size_t)width;
        uint8_t *u_row = u_plane + (size_t)(row >> 1) * (size_t)uv_width;
        uint8_t *v_row = v_plane + (size_t)(row >> 1) * (size_t)uv_width;

        for (int col = 0; col < width; col += 2) {
            const uint8_t *p00 = src0 + (size_t)col * (size_t)pixel_stride;
            const uint8_t *p01 = p00 + pixel_stride;
            const uint8_t *p10 = src1 + (size_t)col * (size_t)pixel_stride;
            const uint8_t *p11 = p10 + pixel_stride;

            int r00 = p00[0], g00 = p00[1], b00 = p00[2];
            int r01 = p01[0], g01 = p01[1], b01 = p01[2];
            int r10 = p10[0], g10 = p10[1], b10 = p10[2];
            int r11 = p11[0], g11 = p11[1], b11 = p11[2];

            y0[col]     = clamp_u8(((66 * r00 + 129 * g00 + 25 * b00 + 128) >> 8) + 16);
            y0[col + 1] = clamp_u8(((66 * r01 + 129 * g01 + 25 * b01 + 128) >> 8) + 16);
            y1[col]     = clamp_u8(((66 * r10 + 129 * g10 + 25 * b10 + 128) >> 8) + 16);
            y1[col + 1] = clamp_u8(((66 * r11 + 129 * g11 + 25 * b11 + 128) >> 8) + 16);

            int r_avg = (r00 + r01 + r10 + r11 + 2) >> 2;
            int g_avg = (g00 + g01 + g10 + g11 + 2) >> 2;
            int b_avg = (b00 + b01 + b10 + b11 + 2) >> 2;

            int uv_idx = col >> 1;
            u_row[uv_idx] = clamp_u8(((-38 * r_avg - 74 * g_avg + 112 * b_avg + 128) >> 8) + 128);
            v_row[uv_idx] = clamp_u8(((112 * r_avg - 94 * g_avg - 18 * b_avg + 128) >> 8) + 128);
        }
    }
}

typedef struct {
    void *handle;
    int width;
    int height;
    uint8_t *y;
    uint8_t *u;
    uint8_t *v;
    uint8_t *bitstream_buf;
    int bitstream_cap;
    xvid_plugin_single_t single;
    xvid_enc_plugin_t plugin;
} XvidEncState;

static void xvid_state_destroy(XvidEncState *state) {
    if (!state) return;
    if (state->handle) {
        xvid_encore(state->handle, XVID_ENC_DESTROY, NULL, NULL);
        state->handle = NULL;
    }
    free(state->y);
    free(state->u);
    free(state->v);
    free(state->bitstream_buf);
    free(state);
}

static XvidEncState *xvid_state_create(int width, int height, int fps, int bit_rate) {
    if (width < 16 || height < 16 || (width & 1) != 0 || (height & 1) != 0) {
        LOGE("invalid dimensions: %dx%d", width, height);
        return NULL;
    }
    if (fps < 1) fps = 30;
    if (bit_rate < 64000) bit_rate = 1000000;

    pthread_once(&g_xvid_init_once, xvid_do_global_init);
    if (g_xvid_init_rc < 0) {
        return NULL;
    }

    XvidEncState *state = (XvidEncState *)calloc(1, sizeof(XvidEncState));
    if (!state) return NULL;

    size_t y_size = (size_t)width * (size_t)height;
    size_t uv_size = y_size >> 2;
    int bs_cap = (int)(y_size > (512 * 1024) ? y_size : (512 * 1024));

    state->width = width;
    state->height = height;
    state->y = (uint8_t *)malloc(y_size);
    state->u = (uint8_t *)malloc(uv_size);
    state->v = (uint8_t *)malloc(uv_size);
    state->bitstream_buf = (uint8_t *)malloc((size_t)bs_cap);
    state->bitstream_cap = bs_cap;

    if (!state->y || !state->u || !state->v || !state->bitstream_buf) {
        LOGE("buffer allocation failed for %dx%d", width, height);
        xvid_state_destroy(state);
        return NULL;
    }

    /* Keep single-pass rate-control plugin struct alive inside heap state. */
    memset(&state->single, 0, sizeof(state->single));
    state->single.version = XVID_VERSION;
    state->single.bitrate = bit_rate;
    state->single.reaction_delay_factor = 16;
    state->single.averaging_period = 100;
    state->single.buffer = 100;

    state->plugin.func = xvid_plugin_single;
    state->plugin.param = &state->single;

    xvid_enc_create_t create;
    memset(&create, 0, sizeof(create));
    create.version = XVID_VERSION;
    create.profile = XVID_PROFILE_S_L5;
    create.width = width;
    create.height = height;
    create.num_zones = 0;
    create.zones = NULL;
    create.num_plugins = 1;
    create.plugins = &state->plugin;
    create.num_threads = 0;
    create.max_bframes = 0;
    create.global = 0;
    create.fincr = 1;
    create.fbase = fps;
    create.max_key_interval = fps * 3;
    create.min_quant[0] = 2;
    create.min_quant[1] = 2;
    create.min_quant[2] = 2;
    create.max_quant[0] = 12;
    create.max_quant[1] = 16;
    create.max_quant[2] = 16;

    int rc = xvid_encore(NULL, XVID_ENC_CREATE, &create, NULL);
    if (rc < 0 || !create.handle) {
        LOGE("xvid_encore(XVID_ENC_CREATE) failed: %d", rc);
        xvid_state_destroy(state);
        return NULL;
    }

    state->handle = create.handle;
    LOGI("created xvid encoder %dx%d %dfps %dbps (Simple@L5)", width, height, fps, bit_rate);
    return state;
}

static int xvid_state_encode_rgba(
    XvidEncState *state,
    const uint8_t *rgba,
    int row_stride,
    int pixel_stride,
    int force_key,
    int *out_is_key
) {
    if (!state || !state->handle || !rgba) return -1;
    if (pixel_stride < 4) return -2;

    rgba_to_i420(rgba, state->width, state->height, row_stride, pixel_stride,
                 state->y, state->u, state->v);

    xvid_enc_frame_t frame;
    memset(&frame, 0, sizeof(frame));
    frame.version = XVID_VERSION;
    /* Strict Simple Profile for WinCE mpeg4.plg: H.263 quant, no QPEL/GMC/interlace. */
    frame.vol_flags = 0;
    frame.vop_flags = XVID_VOP_HALFPEL;
    frame.motion = XVID_ME_HALFPELREFINE16;
    frame.type = force_key ? XVID_TYPE_IVOP : XVID_TYPE_AUTO;
    frame.quant = 0;
    frame.input.csp = XVID_CSP_PLANAR;
    frame.input.plane[0] = state->y;
    frame.input.plane[1] = state->u;
    frame.input.plane[2] = state->v;
    frame.input.stride[0] = state->width;
    frame.input.stride[1] = state->width >> 1;
    frame.input.stride[2] = state->width >> 1;
    frame.bitstream = state->bitstream_buf;
    frame.length = state->bitstream_cap;

    xvid_enc_stats_t stats;
    memset(&stats, 0, sizeof(stats));
    stats.version = XVID_VERSION;

    int written = xvid_encore(state->handle, XVID_ENC_ENCODE, &frame, &stats);
    if (written < 0) {
        LOGE("xvid_encore(XVID_ENC_ENCODE) failed: %d", written);
        return written;
    }

    if (out_is_key) {
        *out_is_key = ((frame.out_flags & XVID_KEYFRAME) != 0 || stats.type == XVID_TYPE_IVOP) ? 1 : 0;
    }
    return written;
}

#ifndef XVID_NO_JNI

JNIEXPORT jlong JNICALL
Java_dev_caraalink_video_XvidNative_nativeCreate(
    JNIEnv *env,
    jclass clazz,
    jint width,
    jint height,
    jint fps,
    jint bitRate
) {
    (void)env;
    (void)clazz;
    XvidEncState *state = xvid_state_create((int)width, (int)height, (int)fps, (int)bitRate);
    return (jlong)(uintptr_t)state;
}

JNIEXPORT jint JNICALL
Java_dev_caraalink_video_XvidNative_nativeEncodeRgba(
    JNIEnv *env,
    jclass clazz,
    jlong handlePtr,
    jobject rgbaBuf,
    jint rowStride,
    jint pixelStride,
    jboolean forceKey,
    jbyteArray outArr,
    jintArray outFlagsArr
) {
    (void)clazz;
    if (handlePtr == 0 || !rgbaBuf || !outArr || !outFlagsArr) return -1;

    XvidEncState *state = (XvidEncState *)(uintptr_t)handlePtr;
    const uint8_t *rgba = (const uint8_t *)(*env)->GetDirectBufferAddress(env, rgbaBuf);
    jlong cap = (*env)->GetDirectBufferCapacity(env, rgbaBuf);
    if (!rgba || cap <= 0) return -2;
    if (rowStride <= 0 || pixelStride < 4) return -3;

    jlong min_needed = (jlong)rowStride * (jlong)(state->height - 1) + (jlong)state->width * (jlong)pixelStride;
    if (cap < min_needed) {
        LOGE("rgba buffer too small: cap=%lld needed=%lld", (long long)cap, (long long)min_needed);
        return -4;
    }

    int is_key = 0;
    int written = xvid_state_encode_rgba(state, rgba, (int)rowStride, (int)pixelStride,
                                         forceKey == JNI_TRUE ? 1 : 0, &is_key);
    if (written < 0) return written;

    jint out_cap = (*env)->GetArrayLength(env, outArr);
    if (written > out_cap) {
        LOGE("output byte array too small: written=%d cap=%d", written, out_cap);
        return -5;
    }

    if (written > 0) {
        (*env)->SetByteArrayRegion(env, outArr, 0, written, (const jbyte *)state->bitstream_buf);
    }

    jint flags[1] = { is_key };
    (*env)->SetIntArrayRegion(env, outFlagsArr, 0, 1, flags);
    return written;
}

JNIEXPORT void JNICALL
Java_dev_caraalink_video_XvidNative_nativeDestroy(
    JNIEnv *env,
    jclass clazz,
    jlong handlePtr
) {
    (void)env;
    (void)clazz;
    if (handlePtr == 0) return;
    XvidEncState *state = (XvidEncState *)(uintptr_t)handlePtr;
    xvid_state_destroy(state);
}

#endif /* !XVID_NO_JNI */
