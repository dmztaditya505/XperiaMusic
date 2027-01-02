// Keluaran PCM integer 24/32-bit lewat OpenSL ES (AudioTrack Android < 12 tidak menerima format ini).
// Tidak memasang efek apa pun. Rute akhir (direct atau mixer) ditentukan HAL perangkat.
#include <jni.h>
#include <SLES/OpenSLES.h>
#include <SLES/OpenSLES_Android.h>
#include <algorithm>
#include <atomic>
#include <cmath>
#include <cstdint>
#include <mutex>
#include <vector>

namespace {
constexpr int kBuffers = 12;  // 12 x 20 ms = 240 ms

struct Hd {
    SLObjectItf engineObj = nullptr, mixObj = nullptr, playerObj = nullptr;
    SLPlayItf play = nullptr;
    SLAndroidSimpleBufferQueueItf queue = nullptr;
    int channels = 2, bytes = 3, chunk = 0, filled = 0, next = 0, done = 0;
    std::vector<uint8_t> data[kBuffers];
    int frames[kBuffers] = {};
    std::atomic<int> queued{0};
    std::atomic<long long> played{0};
    std::mutex lock;  // callback sengaja tidak memakai mutex agar Destroy tidak deadlock
    ~Hd() {
        if (playerObj) (*playerObj)->Destroy(playerObj);
        if (mixObj) (*mixObj)->Destroy(mixObj);
        if (engineObj) (*engineObj)->Destroy(engineObj);
    }
};

void onDone(SLAndroidSimpleBufferQueueItf, void* context) {
    auto* h = static_cast<Hd*>(context);
    h->played += h->frames[h->done];
    h->done = (h->done + 1) % kBuffers;
    h->queued--;
}

bool submit(Hd* h) {
    if (h->filled == 0) return true;
    if (h->queued.load() >= kBuffers) return false;
    h->frames[h->next] = h->filled;
    h->queued++;
    if ((*h->queue)->Enqueue(h->queue, h->data[h->next].data(), h->filled * h->channels * h->bytes) != SL_RESULT_SUCCESS) {
        h->queued--;
        return false;
    }
    h->next = (h->next + 1) % kBuffers;
    h->filled = 0;
    return true;
}

bool start(Hd* h, int rate, int bits) {
    SLEngineItf engine;
    if (slCreateEngine(&h->engineObj, 0, nullptr, 0, nullptr, nullptr) != SL_RESULT_SUCCESS) return false;
    if ((*h->engineObj)->Realize(h->engineObj, SL_BOOLEAN_FALSE) != SL_RESULT_SUCCESS) return false;
    if ((*h->engineObj)->GetInterface(h->engineObj, SL_IID_ENGINE, &engine) != SL_RESULT_SUCCESS) return false;
    if ((*engine)->CreateOutputMix(engine, &h->mixObj, 0, nullptr, nullptr) != SL_RESULT_SUCCESS) return false;
    if ((*h->mixObj)->Realize(h->mixObj, SL_BOOLEAN_FALSE) != SL_RESULT_SUCCESS) return false;

    SLDataLocator_AndroidSimpleBufferQueue in{SL_DATALOCATOR_ANDROIDSIMPLEBUFFERQUEUE, kBuffers};
    SLAndroidDataFormat_PCM_EX format{
        SL_ANDROID_DATAFORMAT_PCM_EX, static_cast<SLuint32>(h->channels), static_cast<SLuint32>(rate) * 1000u,
        static_cast<SLuint32>(bits), static_cast<SLuint32>(bits),
        h->channels == 2 ? (SL_SPEAKER_FRONT_LEFT | SL_SPEAKER_FRONT_RIGHT) : SL_SPEAKER_FRONT_CENTER,
        SL_BYTEORDER_LITTLEENDIAN, SL_ANDROID_PCM_REPRESENTATION_SIGNED_INT};
    SLDataSource source{&in, &format};
    SLDataLocator_OutputMix out{SL_DATALOCATOR_OUTPUTMIX, h->mixObj};
    SLDataSink sink{&out, nullptr};
    const SLInterfaceID ids[] = {SL_IID_ANDROIDSIMPLEBUFFERQUEUE, SL_IID_ANDROIDCONFIGURATION};
    const SLboolean required[] = {SL_BOOLEAN_TRUE, SL_BOOLEAN_TRUE};
    if ((*engine)->CreateAudioPlayer(engine, &h->playerObj, &source, &sink, 2, ids, required) != SL_RESULT_SUCCESS) return false;

    SLAndroidConfigurationItf config;
    if ((*h->playerObj)->GetInterface(h->playerObj, SL_IID_ANDROIDCONFIGURATION, &config) == SL_RESULT_SUCCESS) {
        SLint32 stream = SL_ANDROID_STREAM_MEDIA;
        (*config)->SetConfiguration(config, SL_ANDROID_KEY_STREAM_TYPE, &stream, sizeof(stream));
        SLuint32 mode = SL_ANDROID_PERFORMANCE_NONE;
        (*config)->SetConfiguration(config, SL_ANDROID_KEY_PERFORMANCE_MODE, &mode, sizeof(mode));
    }
    if ((*h->playerObj)->Realize(h->playerObj, SL_BOOLEAN_FALSE) != SL_RESULT_SUCCESS) return false;
    if ((*h->playerObj)->GetInterface(h->playerObj, SL_IID_PLAY, &h->play) != SL_RESULT_SUCCESS) return false;
    if ((*h->playerObj)->GetInterface(h->playerObj, SL_IID_ANDROIDSIMPLEBUFFERQUEUE, &h->queue) != SL_RESULT_SUCCESS) return false;
    return (*h->queue)->RegisterCallback(h->queue, onDone, h) == SL_RESULT_SUCCESS;
}
}  // namespace

#define HD(ret, name) extern "C" JNIEXPORT ret JNICALL Java_com_dmztaditya_xperiamusic_NativeHd_##name

HD(jlong, open)(JNIEnv*, jobject, jint rate, jint channels, jint bits) {
    if (rate <= 0 || rate > 192000 || channels < 1 || channels > 2 || (bits != 24 && bits != 32)) return 0;
    auto* h = new Hd();
    h->channels = channels;
    h->bytes = bits / 8;
    h->chunk = rate / 50;
    for (auto& b : h->data) b.resize(static_cast<size_t>(h->chunk) * channels * h->bytes);
    if (!start(h, rate, bits)) {
        delete h;
        return 0;
    }
    return reinterpret_cast<jlong>(h);
}

// Non-blocking: mengembalikan jumlah frame yang diterima
HD(jint, write)(JNIEnv* env, jobject, jlong handle, jobject buffer, jint offset, jint frames) {
    auto* h = reinterpret_cast<Hd*>(handle);
    auto* base = static_cast<const uint8_t*>(env->GetDirectBufferAddress(buffer));
    if (!h || !base || frames <= 0) return 0;
    std::lock_guard<std::mutex> guard(h->lock);
    const float* in = reinterpret_cast<const float*>(base + offset);
    int taken = 0;
    while (taken < frames) {
        if (h->filled == h->chunk && !submit(h)) break;
        if (h->queued.load() >= kBuffers) break;
        const int n = std::min(frames - taken, h->chunk - h->filled);
        uint8_t* out = h->data[h->next].data() + static_cast<size_t>(h->filled) * h->channels * h->bytes;
        for (int i = 0; i < n * h->channels; i++) {
            const double x = in[static_cast<size_t>(taken) * h->channels + i];
            const double full = h->bytes == 3 ? 8388608.0 : 2147483648.0;
            const auto v = static_cast<long long>(std::llround(std::max(-full, std::min(full - 1, x * full))));
            for (int b = 0; b < h->bytes; b++) *out++ = static_cast<uint8_t>(v >> (8 * b));
        }
        h->filled += n;
        taken += n;
        if (h->filled == h->chunk) submit(h);
    }
    return taken;
}

HD(void, drain)(JNIEnv*, jobject, jlong handle) {
    auto* h = reinterpret_cast<Hd*>(handle);
    if (!h) return;
    std::lock_guard<std::mutex> guard(h->lock);
    submit(h);
}

HD(void, setPlaying)(JNIEnv*, jobject, jlong handle, jboolean playing) {
    auto* h = reinterpret_cast<Hd*>(handle);
    if (!h) return;
    std::lock_guard<std::mutex> guard(h->lock);
    (*h->play)->SetPlayState(h->play, playing ? SL_PLAYSTATE_PLAYING : SL_PLAYSTATE_PAUSED);
}

HD(jlong, played)(JNIEnv*, jobject, jlong handle) {
    auto* h = reinterpret_cast<Hd*>(handle);
    return h ? h->played.load() : 0;
}

// Hanya dipanggil dari thread pemutaran
HD(void, close)(JNIEnv*, jobject, jlong handle) { delete reinterpret_cast<Hd*>(handle); }
