#include <jni.h>

#include <exception>
#include <vector>

#include "engine.h"

using netra::Engine;

extern "C" {

JNIEXPORT jlong JNICALL Java_com_harshith_netra_Native_create(JNIEnv*, jobject, jint w, jint h) {
    try {
        return (jlong) new Engine(w, h);
    } catch (const std::exception&) {
        return 0;
    }
}

JNIEXPORT jboolean JNICALL Java_com_harshith_netra_Native_addFrame(
        JNIEnv* env, jobject, jlong handle, jobject yBuf, jint yRowStride, jobject uBuf,
        jobject vBuf, jint uvRowStride, jint uvPixelStride) {
    auto* e = (Engine*) handle;
    if (!e) return JNI_FALSE;
    auto* y = (const uint8_t*) env->GetDirectBufferAddress(yBuf);
    auto* u = (const uint8_t*) env->GetDirectBufferAddress(uBuf);
    auto* v = (const uint8_t*) env->GetDirectBufferAddress(vBuf);
    if (!y || !u || !v) return JNI_FALSE;
    try {
        e->addFrame(y, yRowStride, u, v, uvRowStride, uvPixelStride);
    } catch (const std::exception&) {
        return JNI_FALSE;
    }
    return JNI_TRUE;
}

JNIEXPORT jboolean JNICALL Java_com_harshith_netra_Native_process(JNIEnv* env, jobject,
                                                                  jlong handle, jfloatArray arr) {
    auto* e = (Engine*) handle;
    if (!e || env->GetArrayLength(arr) < 8) return JNI_FALSE;
    jfloat v[8];
    env->GetFloatArrayRegion(arr, 0, 8, v);
    netra::Params p;
    p.exposureGain = v[0];
    p.autoBright = v[1];
    p.shadows = v[2];
    p.contrast = v[3];
    p.saturation = v[4];
    p.sharpen = v[5];
    p.lumaNR = v[6];
    p.chromaPasses = (int) v[7];
    try {
        e->process(p);
    } catch (const std::exception&) {
        return JNI_FALSE;
    }
    return JNI_TRUE;
}

JNIEXPORT void JNICALL Java_com_harshith_netra_Native_preview(JNIEnv* env, jobject, jlong handle,
                                                              jint scale, jintArray out) {
    auto* e = (Engine*) handle;
    if (!e) return;
    jsize need = (e->width() / scale) * (e->height() / scale);
    if (env->GetArrayLength(out) < need) return;
    std::vector<uint32_t> buf((size_t) need);
    e->preview(scale, buf.data());
    env->SetIntArrayRegion(out, 0, need, (const jint*) buf.data());
}

JNIEXPORT jboolean JNICALL Java_com_harshith_netra_Native_bokeh(
        JNIEnv* env, jobject, jlong handle, jfloatArray mask, jint mw, jint mh, jfloat radiusFrac,
        jfloat boost) {
    auto* e = (Engine*) handle;
    if (!e || env->GetArrayLength(mask) < mw * mh) return JNI_FALSE;
    std::vector<float> m((size_t) mw * mh);
    env->GetFloatArrayRegion(mask, 0, mw * mh, m.data());
    try {
        e->applyBokeh(m.data(), mw, mh, radiusFrac, boost);
    } catch (const std::exception&) {
        return JNI_FALSE;
    }
    return JNI_TRUE;
}

JNIEXPORT void JNICALL Java_com_harshith_netra_Native_toNV21(JNIEnv* env, jobject, jlong handle,
                                                             jbyteArray out) {
    auto* e = (Engine*) handle;
    if (!e) return;
    jsize need = e->width() * e->height() * 3 / 2;
    if (env->GetArrayLength(out) < need) return;
    auto* p = (uint8_t*) env->GetPrimitiveArrayCritical(out, nullptr);
    if (!p) return;
    e->toNV21(p);
    env->ReleasePrimitiveArrayCritical(out, p, 0);
}

JNIEXPORT jint JNICALL Java_com_harshith_netra_Native_frameCount(JNIEnv*, jobject, jlong handle) {
    auto* e = (Engine*) handle;
    return e ? e->frameCount() : 0;
}

JNIEXPORT jstring JNICALL Java_com_harshith_netra_Native_info(JNIEnv* env, jobject, jlong handle) {
    auto* e = (Engine*) handle;
    return env->NewStringUTF(e ? e->info().c_str() : "");
}

JNIEXPORT void JNICALL Java_com_harshith_netra_Native_release(JNIEnv*, jobject, jlong handle) {
    delete (Engine*) handle;
}

}  // extern "C"
