#include <jni.h>
#include <algorithm>
#include <exception>
#include <atomic>
#include <cmath>
#include <csignal>
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <vector>
#include <fcntl.h>
#include <memory>
#include <mutex>
#include <random>
#include <unistd.h>
#include "clarity.h"
#include "modules.h"
#include "spatial.h"
#include "trim.h"
#include "jdsp_engine.h"
#include "resampler.h"

namespace {
std::atomic<float> gParam[7]{{0}, {0}, {0}, {0}, {0}, {0}, {-1}};
std::mutex gLock;
std::mutex gExtraLock;  // hanya untuk menyalin parameter, tidak menahan audio
ExtraParams gExtra;
TrimParams gTrim;  // dilindungi gExtraLock
SpatialParams gSpatial;  // dilindungi gExtraLock
std::atomic<float> gLufsGain{0};  // gain terakhir, agar mulus antar-lagu
std::atomic<int> gClarityMode{0};
std::atomic<float> gClarityLevel{0};

// Pencatat crash native: simpan nomor sinyal dan tahap terakhir
std::atomic<const char*> gStage{"diam"};
char gCrashPath[512];
struct sigaction gOld[32];

void onSignal(int sig, siginfo_t*, void*) {
    const int fd = open(gCrashPath, O_WRONLY | O_CREAT | O_TRUNC, 0600);
    if (fd >= 0) {
        const char* stage = gStage.load();
        char number[] = {static_cast<char>('0' + sig / 10), static_cast<char>('0' + sig % 10), '\n'};
        write(fd, "Crash native, sinyal ", 21);
        write(fd, number, 3);
        write(fd, "Tahap: ", 7);
        write(fd, stage, strlen(stage));
        close(fd);
    }
    sigaction(sig, &gOld[sig], nullptr);
}

struct Chain {
    void* dsp;
    void* tube;
    Extras extras;
    Spatial spatial;
    Trim trim;
    std::unique_ptr<Resampler> resampler;
    int in, out, channels;
    std::vector<float> work, resampled;
    std::minstd_rand rng{12345};
    Clarity clarity;
    bool broken = false;
    ~Chain() { jd_destroy(dsp); jd_destroy(tube); }
};

float readSample(const uint8_t* p, int bytes, bool isFloat) {
    if (isFloat) { float f; std::memcpy(&f, p, 4); return std::isfinite(f) ? std::max(-8.0f, std::min(8.0f, f)) : 0.0f; }
    if (bytes == 2) { int16_t v; std::memcpy(&v, p, 2); return v / 32768.0f; }
    if (bytes == 3) return (p[0] | (p[1] << 8) | (static_cast<int8_t>(p[2]) * 65536)) / 8388608.0f;
    int32_t v; std::memcpy(&v, p, 4); return static_cast<float>(v / 2147483648.0);
}

float softClip(float x) {
    const float t = 0.9f, ceiling = 0.96605f, m = std::fabs(x);  // plafon -0,3 dBFS
    return m <= t ? x : std::copysign(t + (ceiling - t) * std::tanh((m - t) / (ceiling - t)), x);
}
}  // namespace

#define JNI(ret, name) extern "C" JNIEXPORT ret JNICALL Java_com_dmztaditya_xperiamusic_NativeEq_##name

JNI(void, setCrashFile)(JNIEnv* env, jobject, jstring path) {
    std::lock_guard<std::mutex> lock(gLock);
    if (gCrashPath[0]) return;
    const char* s = env->GetStringUTFChars(path, nullptr);
    std::snprintf(gCrashPath, sizeof(gCrashPath), "%s", s);
    env->ReleaseStringUTFChars(path, s);
    struct sigaction action {};
    action.sa_sigaction = onSignal;
    action.sa_flags = SA_SIGINFO | SA_ONSTACK;
    for (int sig : {SIGSEGV, SIGABRT, SIGBUS, SIGFPE, SIGILL}) sigaction(sig, &action, &gOld[sig]);
}

JNI(void, setGains)(JNIEnv* env, jobject, jfloatArray gains) {
    jfloat v[7];
    env->GetFloatArrayRegion(gains, 0, 7, v);
    for (int i = 0; i < 7; i++) gParam[i].store(v[i]);
}

JNI(void, setClarity)(JNIEnv*, jobject, jint mode, jfloat level) {
    gClarityMode.store(mode);
    gClarityLevel.store(level);
}

JNI(void, setExtras)(JNIEnv* env, jobject, jfloatArray values) {
    jfloat v[8];
    env->GetFloatArrayRegion(values, 0, 8, v);
    std::lock_guard<std::mutex> lock(gExtraLock);
    gExtra = {v[0], v[1], v[2], v[3], v[4], v[5], v[6], v[7]};
}

JNI(void, setSpatial)(JNIEnv* env, jobject, jfloatArray values) {
    jfloat v[4];
    env->GetFloatArrayRegion(values, 0, 4, v);
    std::lock_guard<std::mutex> lock(gExtraLock);
    gSpatial = {v[0], v[1], v[2], v[3]};
}

JNI(void, setTrim)(JNIEnv* env, jobject, jfloatArray values) {
    jfloat v[3];
    env->GetFloatArrayRegion(values, 0, 3, v);
    std::lock_guard<std::mutex> lock(gExtraLock);
    gTrim = {v[0], v[1], v[2]};
}

JNI(jlong, create)(JNIEnv*, jobject, jint in, jint out, jint channels) {
    std::lock_guard<std::mutex> lock(gLock);
    if (in <= 0 || out <= 0 || channels < 1 || channels > 8) return 0;
    gStage = "membuat mesin";
    try {
    auto c = std::make_unique<Chain>();
    c->in = in;
    c->out = out;
    c->channels = channels;
    c->dsp = channels <= 2 ? jd_create(in, 0) : nullptr;
    c->tube = channels <= 2 ? jd_create(in, 1) : nullptr;
    c->extras.init(in, channels, gLufsGain.load());
    c->spatial.init(in, channels);
    c->trim.init(in);
    c->clarity.init(in, channels);
    if (in != out) c->resampler = std::make_unique<Resampler>(in, out, channels);
    gStage = "diam";
    return reinterpret_cast<jlong>(c.release());
    } catch (const std::exception&) {
        gStage = "diam";
        return 0;  // kehabisan memori: jangan menjatuhkan aplikasi
    }
}

JNI(void, release)(JNIEnv*, jobject, jlong handle) {
    std::lock_guard<std::mutex> lock(gLock);
    gStage = "melepas mesin";
    delete reinterpret_cast<Chain*>(handle);
    gStage = "diam";
}

// Mengembalikan jumlah frame keluaran (float interleaved)
JNI(jint, process)(JNIEnv* env, jobject, jlong handle, jobject input, jint offset, jobject output,
                   jint frames, jint bytes, jboolean isFloat) {
    std::lock_guard<std::mutex> lock(gLock);
    auto* c = reinterpret_cast<Chain*>(handle);
    auto* in = static_cast<const uint8_t*>(env->GetDirectBufferAddress(input));
    auto* out = static_cast<float*>(env->GetDirectBufferAddress(output));
    if (!c || !in || !out || frames < 0 || offset < 0) return 0;
    if (bytes != 2 && bytes != 3 && bytes != 4) return 0;
    if (isFloat && bytes != 4) return 0;
    // Jangan membaca melewati kapasitas buffer input
    const jlong need = static_cast<jlong>(offset) + static_cast<jlong>(frames) * c->channels * bytes;
    if (need > env->GetDirectBufferCapacity(input)) return 0;
    in += offset;
    const int ch = c->channels;
    if (c->broken) {  // blok sebelumnya menghasilkan NaN/Inf: mulai dari keadaan bersih
        jd_destroy(c->dsp);
        jd_destroy(c->tube);
        c->dsp = ch <= 2 ? jd_create(c->in, 0) : nullptr;
        c->tube = ch <= 2 ? jd_create(c->in, 1) : nullptr;
        c->extras = Extras();
        c->extras.init(c->in, ch, 0);
        c->spatial = Spatial();
        c->spatial.init(c->in, ch);
        c->clarity = Clarity();
        c->clarity.init(c->in, ch);
        c->trim = Trim();
        c->trim.init(c->in);
        if (c->resampler) c->resampler->reset();
        gLufsGain.store(0);
        c->broken = false;
    }
    const int capacity = static_cast<int>(env->GetDirectBufferCapacity(output) / (4 * ch));
    c->work.resize(static_cast<size_t>(frames) * ch);
    for (int i = 0; i < frames * ch; i++) c->work[i] = readSample(in + i * bytes, bytes, isFloat);

    bool changed = false;
    SpatialParams spatial;
    TrimParams trim;
    {
        std::lock_guard<std::mutex> params(gExtraLock);
        spatial = gSpatial;
        trim = gTrim;
    }
    c->trim.set(trim);
    if (c->dsp) {
        gStage = "DSP";
        ExtraParams extra;
        {
            std::lock_guard<std::mutex> params(gExtraLock);
            extra = gExtra;
        }
        float p[7];
        for (int i = 0; i < 7; i++) p[i] = gParam[i].load();
        bool any = p[6] >= 0 || extra.viperOn > 0 || extra.psyOn > 0 || extra.lufsOn > 0 || gClarityLevel.load() > 0 ||
                   spatial.crossfeed > 0 || spatial.dac > 0 ||
                   (trim.on > 0 && (trim.preampDb != 0 || trim.balance != 0));
        for (int i = 0; i < 6; i++) any = any || p[i] != 0;
        const float eqOnly[7] = {p[0], p[1], p[2], p[3], p[4], p[5], -1};
        const float tubeOnly[7] = {0, 0, 0, 0, 0, 0, p[6]};
        auto engine = [&](void* e, const float* params) {
            float left[256], right[256];
            for (int done = 0; done < frames; done += 256) {
                const int n = std::min(256, frames - done);
                float* x = &c->work[static_cast<size_t>(done) * ch];
                for (int i = 0; i < n; i++) { left[i] = x[i * ch]; right[i] = x[i * ch + ch - 1]; }
                if (jd_process(e, left, right, n, params)) {
                    changed = true;
                    for (int i = 0; i < n; i++) {
                        x[i * ch] = left[i];
                        if (ch == 2) x[i * ch + 1] = right[i];
                    }
                }
            }
        };
        // Urutan: DC blocker, LUFS, EQ + Auto Bass, ViPER Bass, Psychoacoustic, Vacuum Tube
        if (c->extras.pre(c->work.data(), frames, extra, any)) changed = true;
        if (std::isfinite(c->extras.gain())) gLufsGain.store(static_cast<float>(c->extras.gain()));
        if (c->trim.preamp(c->work.data(), frames, ch)) changed = true;  // setelah DC blocker, sebelum EQ
        engine(c->dsp, eqOnly);
        if (c->extras.bass(c->work.data(), frames, extra)) changed = true;
        engine(c->tube, tubeOnly);
    }

    // Lalu: Clarity, resampler, limiter, dither
    gStage = "clarity";
    if (c->clarity.process(c->work.data(), frames, gClarityMode.load(), gClarityLevel.load())) changed = true;

    gStage = "crossfeed dan DAC filter";
    if (c->spatial.process(c->work.data(), frames, spatial)) changed = true;

    // Balance: setelah crossfeed dan DAC filter, sebelum limiter
    if (c->trim.balance(c->work.data(), frames, ch)) changed = true;

    int n = std::min(frames, capacity);
    if (c->resampler) {
        gStage = "resampler";
        n = c->resampler->process(c->work.data(), frames, out, capacity);
    } else {
        std::memcpy(out, c->work.data(), static_cast<size_t>(n) * ch * 4);
    }
    // Tanpa DSP dan resampler, sampel diteruskan persis. Selain itu: soft clip lalu TPDF (LSB 24-bit)
    if (changed || c->resampler) {
        const float lsb = 1.0f / 8388608.0f;
        const float scale = lsb / static_cast<float>(c->rng.max());
        for (int i = 0; i < n * ch; i++) {
            const float noise = (static_cast<float>(c->rng()) - static_cast<float>(c->rng())) * scale;
            out[i] = (changed ? softClip(out[i]) : out[i]) + noise;
        }
    }
    for (int i = 0; i < n * ch; i++) {
        if (!std::isfinite(out[i])) { out[i] = 0; c->broken = true; }
    }
    gStage = "diam";
    return n;
}
