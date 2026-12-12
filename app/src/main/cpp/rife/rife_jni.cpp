// JNI bridge for RIFE frame interpolation (ncnn, CPU only).
//
// The inference pipeline follows RIFE::process_v4_cpu() from
// https://github.com/nihui/rife-ncnn-vulkan (MIT License, Copyright (c) 2020
// nihui), reduced to the plain (non-TTA) path:
//
//   in0 / in1 : RGB, padded to a multiple of 32 with zeros, scaled to 0..1
//   in2       : timestep map (w_padded x h_padded x 1) filled with t
//   out0      : interpolated frame, padded, 0..1
//
// Only the v4 model layout is supported (single "flownet" net), because v4 is
// the only generation that accepts an arbitrary timestep.

#include <jni.h>

#include <algorithm>
#include <cstdarg>
#include <cstdlib>
#include <mutex>
#include <string>
#include <vector>

#include <android/log.h>

// ncnn
#include "net.h"

#include "rife_ops.h"

#define LOG_TAG "j2me-rife"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

// The prebuilt ncnn is built with a newer NDK whose libc++ headers call this
// function (hardened/throw helpers). NDK 22's libc++_static does not export it,
// so provide it here. Weak, so a newer libc++ can still override it.
namespace std {
inline namespace __ndk1 {
__attribute__((weak, noreturn)) void __libcpp_verbose_abort(const char* format, ...)
{
    va_list args;
    va_start(args, format);
    __android_log_vprint(ANDROID_LOG_FATAL, LOG_TAG, format, args);
    va_end(args);
    abort();
}
} // namespace __ndk1
} // namespace std

namespace {

ncnn::Layer* Warp_layer_creator(void* /*userdata*/)
{
    return new Warp;
}

ncnn::Net g_net;
std::mutex g_mutex;
bool g_loaded = false;

// Converts ARGB_8888 pixels into a padded, normalized RGB ncnn::Mat.
void fill_padded(const jint* argb, int w, int h, int w_padded, int h_padded, ncnn::Mat& out)
{
    out.create(w_padded, h_padded, 3);
    if (out.empty())
        return;

    for (int q = 0; q < 3; q++)
    {
        float* outptr = out.channel(q);

        for (int i = 0; i < h; i++)
        {
            const jint* ptr = argb + i * w;
            for (int j = 0; j < w; j++)
            {
                const jint v = *ptr++;
                const int c = q == 0 ? (v >> 16) & 0xff : (q == 1 ? (v >> 8) & 0xff : v & 0xff);
                *outptr++ = c * (1.f / 255.f);
            }
            for (int j = w; j < w_padded; j++)
            {
                *outptr++ = 0.f;
            }
        }
        for (int i = h; i < h_padded; i++)
        {
            for (int j = 0; j < w_padded; j++)
            {
                *outptr++ = 0.f;
            }
        }
    }
}

inline int to_byte(float v)
{
    const int i = (int)(v * 255.f + 0.5f);
    return i < 0 ? 0 : (i > 255 ? 255 : i);
}

} // namespace

extern "C" {

JNIEXPORT jboolean JNICALL
Java_javax_microedition_lcdui_graphics_RifeNative_nativeInit(JNIEnv* env, jclass,
                                                             jstring paramPath, jstring binPath,
                                                             jint threads)
{
    std::lock_guard<std::mutex> lock(g_mutex);

    if (g_loaded)
        return JNI_TRUE;

    const char* paramChars = env->GetStringUTFChars(paramPath, nullptr);
    const char* binChars = env->GetStringUTFChars(binPath, nullptr);
    if (paramChars == nullptr || binChars == nullptr)
    {
        if (paramChars) env->ReleaseStringUTFChars(paramPath, paramChars);
        if (binChars) env->ReleaseStringUTFChars(binPath, binChars);
        return JNI_FALSE;
    }
    const std::string param = paramChars;
    const std::string bin = binChars;
    env->ReleaseStringUTFChars(paramPath, paramChars);
    env->ReleaseStringUTFChars(binPath, binChars);

    g_net.clear();
#if NCNN_VULKAN
    g_net.opt.use_vulkan_compute = false;
#endif
    g_net.opt.num_threads = threads > 0 ? threads : 1;
    g_net.register_custom_layer("rife.Warp", Warp_layer_creator);

    if (g_net.load_param(param.c_str()) != 0)
    {
        LOGE("failed to load param: %s", param.c_str());
        g_net.clear();
        return JNI_FALSE;
    }
    if (g_net.load_model(bin.c_str()) != 0)
    {
        LOGE("failed to load model: %s", bin.c_str());
        g_net.clear();
        return JNI_FALSE;
    }

    g_loaded = true;
    LOGI("model loaded, threads=%d", g_net.opt.num_threads);
    return JNI_TRUE;
}

JNIEXPORT jboolean JNICALL
Java_javax_microedition_lcdui_graphics_RifeNative_nativeInterpolate(JNIEnv* env, jclass,
                                                                    jintArray prevArr, jintArray currArr,
                                                                    jint width, jint height, jfloat timestep,
                                                                    jintArray outArr)
{
    std::lock_guard<std::mutex> lock(g_mutex);

    if (!g_loaded)
        return JNI_FALSE;
    if (width <= 0 || height <= 0)
        return JNI_FALSE;

    const jsize expected = (jsize)width * (jsize)height;
    if (env->GetArrayLength(prevArr) < expected || env->GetArrayLength(currArr) < expected
        || env->GetArrayLength(outArr) < expected)
    {
        LOGE("array size mismatch: %d x %d", width, height);
        return JNI_FALSE;
    }

    jint* prev = env->GetIntArrayElements(prevArr, nullptr);
    jint* curr = env->GetIntArrayElements(currArr, nullptr);
    if (prev == nullptr || curr == nullptr)
    {
        if (prev) env->ReleaseIntArrayElements(prevArr, prev, JNI_ABORT);
        if (curr) env->ReleaseIntArrayElements(currArr, curr, JNI_ABORT);
        return JNI_FALSE;
    }

    bool ok = false;
    std::vector<jint> result;

    // pad to 32n, as required by the model
    const int w_padded = (width + 31) / 32 * 32;
    const int h_padded = (height + 31) / 32 * 32;

    ncnn::Mat in0_padded;
    ncnn::Mat in1_padded;
    ncnn::Mat timestep_padded;
    ncnn::Mat out_padded;

    fill_padded(prev, width, height, w_padded, h_padded, in0_padded);
    fill_padded(curr, width, height, w_padded, h_padded, in1_padded);
    timestep_padded.create(w_padded, h_padded, 1);
    timestep_padded.fill(timestep);

    if (!in0_padded.empty() && !in1_padded.empty() && !timestep_padded.empty())
    {
        ncnn::Extractor ex = g_net.create_extractor();
        ex.input("in0", in0_padded);
        ex.input("in1", in1_padded);
        ex.input("in2", timestep_padded);

        if (ex.extract("out0", out_padded) == 0 && out_padded.c == 3)
        {
            result.resize((size_t)expected);

            const ncnn::Mat ch0 = out_padded.channel(0);
            const ncnn::Mat ch1 = out_padded.channel(1);
            const ncnn::Mat ch2 = out_padded.channel(2);

            for (int i = 0; i < height; i++)
            {
                const float* p0 = ch0.row(i);
                const float* p1 = ch1.row(i);
                const float* p2 = ch2.row(i);
                jint* out = result.data() + (size_t)i * width;

                for (int j = 0; j < width; j++)
                {
                    const int r = to_byte(p0[j]);
                    const int g = to_byte(p1[j]);
                    const int b = to_byte(p2[j]);
                    *out++ = (jint)(0xFF000000 | (r << 16) | (g << 8) | b);
                }
            }
            ok = true;
        }
        else
        {
            LOGE("inference failed");
        }
    }

    env->ReleaseIntArrayElements(prevArr, prev, JNI_ABORT);
    env->ReleaseIntArrayElements(currArr, curr, JNI_ABORT);

    if (!ok)
        return JNI_FALSE;

    env->SetIntArrayRegion(outArr, 0, expected, result.data());
    return JNI_TRUE;
}

JNIEXPORT void JNICALL
Java_javax_microedition_lcdui_graphics_RifeNative_nativeRelease(JNIEnv* env, jclass)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    g_net.clear();
    g_loaded = false;
}

} // extern "C"
