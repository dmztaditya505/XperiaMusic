/* Jembatan JNI ke libjamesdsp asli karya James Fung (james34602), lisensi GPL. */
#include <jni.h>
#include <float.h>
#include <math.h>
#include <stdatomic.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include "Effects/eel2/ns-eel.h"
#include "jdsp_header.h"

extern unsigned int DoASRC_fwd(JamesDSPLib *jdsp, size_t n);
extern void DoASRC_bwd(JamesDSPLib *jdsp, unsigned int decimated, size_t n);

#define BLOCK 1024
#define PARAMS 7 /* 5 band (dB), Clear Bass (dB), drive tube 0..1 atau -1 = mati */

static _Atomic float target[PARAMS];

typedef struct {
    JamesDSPLib *dsp;
    int rate, channels, used, active, fresh;
    float value[PARAMS];
    size_t pos;
    float in[2][BLOCK], out[2][BLOCK];
    double cut[5], state[2][2]; /* low shelf untuk Clear Bass negatif */
} Engine;

static Engine *cached;

static void setCut(Engine *e, double db) {
    const double A = pow(10.0, db / 40.0), w = 2.0 * 3.14159265358979323846 * 70.0 / e->dsp->trueSampleRate;
    const double c = cos(w), k = 2.0 * sqrt(A) * sin(w) / (2.0 * 0.707);
    const double a0 = (A + 1) + (A - 1) * c + k;
    e->cut[0] = A * ((A + 1) - (A - 1) * c + k) / a0;
    e->cut[1] = 2 * A * ((A - 1) - (A + 1) * c) / a0;
    e->cut[2] = A * ((A + 1) - (A - 1) * c - k) / a0;
    e->cut[3] = -2 * ((A - 1) + (A + 1) * c) / a0;
    e->cut[4] = ((A + 1) + (A - 1) * c - k) / a0;
}

static void apply(Engine *e) {
    float v[PARAMS];
    for (int i = 0; i < PARAMS; i++) v[i] = atomic_load(&target[i]);
    if (!e->fresh && memcmp(v, e->value, sizeof(v)) == 0) return;
    JamesDSPLib *d = e->dsp;

    if (e->fresh || memcmp(v, e->value, 5 * sizeof(float)) != 0) {
        if (v[0] == 0 && v[1] == 0 && v[2] == 0 && v[3] == 0 && v[4] == 0) {
            MultimodalEqualizerDisable(d);
        } else {
            /* 15 titik EQ JamesDSP; titik di antara 5 slider diisi secara logaritmik */
            double f[NUMPTS] = {25, 40, 63, 100, 160, 250, 400, 630, 1000, 1600, 2500, 4000, 6000, 10000, 16000};
            const int node[5] = {6, 8, 10, 12, 14};
            double g[NUMPTS] = {0};
            for (int i = 0; i < 4; i++)
                for (int j = node[i]; j <= node[i + 1]; j++)
                    g[j] = v[i] + (v[i + 1] - v[i]) * log(f[j] / f[node[i]]) / log(f[node[i + 1]] / f[node[i]]);
            /* pchip, FIR minimum phase */
            MultimodalEqualizerAxisInterpolation(d, 0, 0, f, g);
            MultimodalEqualizerEnable(d, 1);
        }
    }

    if (v[5] > 0) {
        d->dbb.maxGain = v[5] * 1.5f; /* +10 = 15 dB, batas atas Auto Bass Boost asli */
        BassBoostEnable(d);
    } else {
        BassBoostDisable(d);
        d->dbb.boostdB = 0;
    }
    setCut(e, v[5] < 0 ? v[5] : 0);

    if (v[6] < 0) {
        VacuumTubeDisable(d);
    } else {
        if (e->fresh || e->value[6] < 0) VacuumTubeEnable(d);
        VacuumTubeSetGain(d, -3.0 + 15.0 * v[6]); /* rentang asli -3..12 dB */
    }

    memcpy(e->value, v, sizeof(v));
    e->fresh = 0;
    e->active = v[6] >= 0;
    for (int i = 0; i < 6; i++) e->active |= v[i] != 0;
}

/* Soft knee: linear sampai -0.9 dBFS dan tidak melewati 1.0 */
static float softClip(float x) {
    const float t = 0.9f, m = fabsf(x);
    if (!isfinite(x)) return 0;
    return m <= t ? x : copysignf(t + (1 - t) * tanhf((m - t) / (1 - t)), x);
}

/* Memproses n frame yang sudah ada di tmpBuffer */
static void run(Engine *e, size_t n) {
    JamesDSPLib *d = e->dsp;
    if (d->enableASRC) { /* perilaku asli: di atas 48 kHz diproses di 44,1/48 kHz */
        unsigned int len = DoASRC_fwd(d, n);
        d->processInternal(d, len);
        DoASRC_bwd(d, len, n);
    } else {
        d->processInternal(d, n);
    }
    for (int c = 0; c < 2; c++) {
        float *x = d->tmpBuffer[c];
        double *s = e->state[c];
        for (size_t i = 0; i < n; i++) {
            double in = x[i];
            if (e->value[5] < 0) {
                const double y = e->cut[0] * in + s[0];
                s[0] = e->cut[1] * in - e->cut[3] * y + s[1];
                s[1] = e->cut[2] * in - e->cut[4] * y;
                in = y;
            }
            x[i] = softClip((float)in);
        }
    }
}

static float readSample(const uint8_t *p, int bytes, int isFloat) {
    if (isFloat) { float f; memcpy(&f, p, 4); return f; }
    if (bytes == 2) { int16_t v; memcpy(&v, p, 2); return v / 32768.0f; }
    if (bytes == 3) {
        int32_t v = p[0] | (p[1] << 8) | ((int8_t)p[2] * 65536);
        return v / 8388608.0f;
    }
    int32_t v; memcpy(&v, p, 4); return (float)(v / 2147483648.0);
}

static void destroy(Engine *e) {
    if (!e) return;
    e->dsp->isMutexSuccess = 0; /* hindari unlock pada mutex yang sudah dihancurkan */
    JamesDSPFree(e->dsp);
    free(e->dsp);
    free(e);
}

#define JNI(ret, name) JNIEXPORT ret JNICALL Java_com_dmztaditya_xperiamusic_NativeEq_##name

JNI(void, setGains)(JNIEnv *env, jobject self, jfloatArray gains) {
    jfloat v[PARAMS];
    (*env)->GetFloatArrayRegion(env, gains, 0, PARAMS, v);
    for (int i = 0; i < PARAMS; i++) atomic_store(&target[i], v[i]);
}

JNI(void, reset)(JNIEnv *env, jobject self, jlong handle) {
    Engine *e = (Engine *)(intptr_t)handle;
    e->pos = 0;
    memset(e->in, 0, sizeof(e->in));
    memset(e->out, 0, sizeof(e->out));
    memset(e->state, 0, sizeof(e->state));
}

JNI(jlong, create)(JNIEnv *env, jobject self, jint rate, jint channels) {
    static int started = 0;
    if (!started) { NSEEL_start(); started = 1; }
    Engine *e = cached;
    if (!e || e->used || e->rate != rate) {
        if (e && !e->used) destroy(e);
        e = (Engine *)calloc(1, sizeof(Engine));
        e->dsp = (JamesDSPLib *)calloc(1, sizeof(JamesDSPLib));
        JamesDSPInit(e->dsp, BLOCK, (float)rate);
        /* limiter bawaan (menurunkan volume) dinonaktifkan, diganti soft-knee */
        e->dsp->limiter.threshold = 1e9f;
        e->dsp->limiter.envOverThreshold = 1e9f;
        BassBoostSetParam(e->dsp, 0);
        e->rate = rate;
        e->fresh = 1;
        cached = e;
    }
    e->channels = channels;
    e->used = 1;
    Java_com_dmztaditya_xperiamusic_NativeEq_reset(env, self, (jlong)(intptr_t)e);
    return (jlong)(intptr_t)e;
}

JNI(void, release)(JNIEnv *env, jobject self, jlong handle) {
    Engine *e = (Engine *)(intptr_t)handle;
    e->used = 0;
    if (e != cached) destroy(e); /* mesin utama disimpan untuk lagu berikutnya */
}

JNI(void, process)(JNIEnv *env, jobject self, jlong handle, jobject input, jint offset, jobject output,
                   jint frames, jint bytes, jboolean isFloat) {
    Engine *e = (Engine *)(intptr_t)handle;
    const uint8_t *in = (const uint8_t *)(*env)->GetDirectBufferAddress(env, input);
    float *out = (float *)(*env)->GetDirectBufferAddress(env, output);
    if (!in || !out) return;
    in += offset;
    apply(e);
    const int ch = e->channels;
    if (!e->active || ch > 2) { /* JamesDSP hanya mono/stereo */
        for (int i = 0; i < frames * ch; i++) out[i] = readSample(in + i * bytes, bytes, isFloat);
        return;
    }
    float **tmp = e->dsp->tmpBuffer;
    const int right = ch == 2 ? 1 : 0;
    if (e->dsp->enableASRC) { /* resampler butuh blok tetap */
        for (int i = 0; i < frames; i++) {
            const float l = readSample(in + i * ch * bytes, bytes, isFloat);
            const float r = readSample(in + (i * ch + right) * bytes, bytes, isFloat);
            out[i * ch] = e->out[0][e->pos];
            if (right) out[i * ch + 1] = e->out[1][e->pos];
            e->in[0][e->pos] = l;
            e->in[1][e->pos] = r;
            if (++e->pos == BLOCK) {
                memcpy(tmp[0], e->in[0], sizeof(e->in[0]));
                memcpy(tmp[1], e->in[1], sizeof(e->in[1]));
                run(e, BLOCK);
                memcpy(e->out[0], tmp[0], sizeof(e->out[0]));
                memcpy(e->out[1], tmp[1], sizeof(e->out[1]));
                e->pos = 0;
            }
        }
        return;
    }
    for (int done = 0; done < frames;) {
        const int n = frames - done < BLOCK ? frames - done : BLOCK;
        for (int i = 0; i < n; i++) {
            const int at = (done + i) * ch;
            tmp[0][i] = readSample(in + at * bytes, bytes, isFloat);
            tmp[1][i] = readSample(in + (at + right) * bytes, bytes, isFloat);
        }
        run(e, n);
        for (int i = 0; i < n; i++) {
            out[(done + i) * ch] = tmp[0][i];
            if (right) out[(done + i) * ch + 1] = tmp[1][i];
        }
        done += n;
    }
}
