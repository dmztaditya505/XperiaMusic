#include <jni.h>
#include "eq_dsp.h"

#define JNI(ret, name) extern "C" JNIEXPORT ret JNICALL Java_com_dmztaditya_xperiamusic_NativeEq_##name

JNI(void, setGains)(JNIEnv* env, jobject, jfloatArray gains) {
    jfloat values[eq::kFilters];
    env->GetFloatArrayRegion(gains, 0, eq::kFilters, values);
    for (int i = 0; i < eq::kFilters; i++) eq::gTarget[i].store(values[i]);
}

JNI(jlong, create)(JNIEnv*, jobject, jint sampleRate, jint channels) {
    return reinterpret_cast<jlong>(new eq::Engine(sampleRate, channels));
}

JNI(void, process)(JNIEnv* env, jobject, jlong handle, jobject input, jint offset, jobject output,
                   jint frames, jint bytes, jboolean isFloat) {
    auto* in = static_cast<const uint8_t*>(env->GetDirectBufferAddress(input));
    auto* out = static_cast<float*>(env->GetDirectBufferAddress(output));
    if (in == nullptr || out == nullptr) return;
    reinterpret_cast<eq::Engine*>(handle)->process(in + offset, out, frames, bytes, isFloat);
}

JNI(void, reset)(JNIEnv*, jobject, jlong handle) { reinterpret_cast<eq::Engine*>(handle)->reset(); }

JNI(void, release)(JNIEnv*, jobject, jlong handle) { delete reinterpret_cast<eq::Engine*>(handle); }
