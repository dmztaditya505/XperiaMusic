/*
 * DSP terpadu XperiaMusic: Interpolating EQ, Adaptive Clear Bass, Vacuum Tube, Soft-Knee Limiter.
 *
 * Penghormatan kepada James Fung (james34602), pembuat JamesDSP
 * (https://github.com/james34602/JamesDSPManager), yang menginspirasi rangkaian efek ini.
 * Kode di berkas ini ditulis sendiri dari rumus DSP umum (RBJ Audio EQ Cookbook),
 * bukan salinan kode JamesDSP.
 */
#pragma once
#include <algorithm>
#include <atomic>
#include <cmath>
#include <complex>
#include <cstdint>
#include <cstring>

namespace eq {

constexpr double kPi = 3.14159265358979323846;
constexpr int kParams = 7;    // 5 band, Clear Bass (dB), drive tube (0..1)
constexpr int kBands = 12;    // filter internal untuk kurva interpolasi
constexpr int kMaxChannels = 8;
constexpr int kBlock = 256;
constexpr double kNodes[5] = {400, 1000, 2500, 6000, 16000};
constexpr double kCentre[kBands] = {200, 400, 632, 1000, 1581, 2500, 3873, 6000, 7668, 9798, 12521, 16000};

inline std::atomic<float> gTarget[kParams];

struct Biquad { double b0 = 1, b1 = 0, b2 = 0, a1 = 0, a2 = 0; };

inline double run(const Biquad& q, double* s, double x) {
    const double y = q.b0 * x + s[0];
    s[0] = q.b1 * x - q.a1 * y + s[1];
    s[1] = q.b2 * x - q.a2 * y;
    if (std::fabs(s[0]) < 1e-30) s[0] = 0;
    if (std::fabs(s[1]) < 1e-30) s[1] = 0;
    return y;
}

inline Biquad normalise(double b0, double b1, double b2, double a0, double a1, double a2) {
    return {b0 / a0, b1 / a0, b2 / a0, a1 / a0, a2 / a0};
}

inline Biquad peaking(double f, double fs, double q, double db) {
    if (db == 0.0 || f >= fs * 0.45) return {};
    const double A = std::pow(10.0, db / 40.0), w = 2 * kPi * f / fs;
    const double al = std::sin(w) / (2 * q), cs = std::cos(w);
    return normalise(1 + al * A, -2 * cs, 1 - al * A, 1 + al / A, -2 * cs, 1 - al / A);
}

inline Biquad lowShelf(double f, double fs, double db) {
    if (db == 0.0) return {};
    const double A = std::pow(10.0, db / 40.0), w = 2 * kPi * f / fs, cs = std::cos(w);
    const double k = 2 * std::sqrt(A) * std::sin(w) / (2 * 0.707);
    return normalise(A * ((A + 1) - (A - 1) * cs + k), 2 * A * ((A - 1) - (A + 1) * cs),
                     A * ((A + 1) - (A - 1) * cs - k), (A + 1) + (A - 1) * cs + k,
                     -2 * ((A - 1) + (A + 1) * cs), (A + 1) + (A - 1) * cs - k);
}

inline Biquad lowPass(double f, double fs, double q) {
    const double w = 2 * kPi * std::min(f, fs * 0.45) / fs, cs = std::cos(w), al = std::sin(w) / (2 * q);
    return normalise((1 - cs) / 2, 1 - cs, (1 - cs) / 2, 1 + al, -2 * cs, 1 - al);
}

inline double magnitudeDb(const Biquad& q, double f, double fs) {
    const std::complex<double> z = std::polar(1.0, -2 * kPi * f / fs);
    return 20 * std::log10(std::abs((q.b0 + (q.b1 + q.b2 * z) * z) / (1.0 + (q.a1 + q.a2 * z) * z)));
}

// Kurva halus melalui 5 titik slider (skala log frekuensi), meluruh ke 0 dB di bawah 400 Hz
inline double targetDb(double f, const double* g) {
    if (f <= 200) return 0;
    if (f >= kNodes[4]) return g[4];
    double lo = 200, a = 0, b = g[0], hi = kNodes[0];
    for (int i = 0; i < 4 && f > hi; i++) {
        lo = kNodes[i]; hi = kNodes[i + 1]; a = g[i]; b = g[i + 1];
    }
    const double t = std::log(f / lo) / std::log(hi / lo);
    return a + (b - a) * t * t * (3 - 2 * t);
}

// Cari gain tiap filter sampai respons gabungan mengikuti kurva target
inline void solve(double fs, const double* nodes, Biquad* out) {
    double gain[kBands], want[kBands];
    bool flat = true;
    for (int i = 0; i < 5; i++) flat = flat && nodes[i] == 0;
    for (int i = 0; i < kBands; i++) {
        want[i] = targetDb(kCentre[i], nodes);
        gain[i] = flat ? 0 : want[i] * 0.6;
    }
    for (int it = 0; !flat && it < 24; it++) {
        for (int i = 0; i < kBands; i++) out[i] = peaking(kCentre[i], fs, 1.5, gain[i]);
        for (int i = 0; i < kBands; i++) {
            if (kCentre[i] >= fs * 0.45) continue;
            double now = 0;
            for (int j = 0; j < kBands; j++) now += magnitudeDb(out[j], kCentre[i], fs);
            gain[i] = std::clamp(gain[i] + 0.6 * (want[i] - now), -20.0, 20.0);
        }
    }
    for (int i = 0; i < kBands; i++) out[i] = peaking(kCentre[i], fs, 1.5, gain[i]);
}

// Linear sampai -0.9 dBFS, di atasnya melengkung halus dan tidak melewati 1.0
inline double softClip(double x) {
    constexpr double t = 0.9;
    const double m = std::fabs(x);
    if (m <= t) return x;
    return std::copysign(t + (1 - t) * std::tanh((m - t) / (1 - t)), x);
}

struct Channel {
    double band[kBands][2];
    double bass[2];
    double tubeLp[2][2];
    double dcIn, dcOut;
};

struct Engine {
    double fs;
    int channels;
    double value[kParams];
    Biquad band[kBands], bass, detect, tubeA, tubeB;
    Channel ch[kMaxChannels];
    double detectState[2], lowPower, fullPower, bassDb;

    Engine(double rate, int count) : fs(rate), channels(count) {
        for (int i = 0; i < kParams; i++) value[i] = gTarget[i].load();
        solve(fs, value, band);
        detect = lowPass(150, fs, 0.707);
        tubeA = lowPass(5000, fs, 0.541);
        tubeB = lowPass(5000, fs, 1.307);
        reset();
        bassDb = value[5] < 0 ? value[5] : value[5] * 0.7;
        bass = lowShelf(70, fs, bassDb);
    }

    void reset() {
        std::memset(ch, 0, sizeof(ch));
        std::memset(detectState, 0, sizeof(detectState));
        lowPower = fullPower = 0;
    }

    // Geser parameter sedikit demi sedikit agar tidak terdengar klik
    bool update() {
        bool curveChanged = false, active = false;
        for (int i = 0; i < kParams; i++) {
            const double target = gTarget[i].load();
            const double step = i == 6 ? 0.05 : 0.5;
            if (value[i] != target) {
                value[i] += std::clamp(target - value[i], -step, step);
                curveChanged = curveChanged || i < 5;
            }
            active = active || value[i] != 0;
        }
        if (curveChanged) solve(fs, value, band);
        return active;
    }

    // Clear Bass adaptif: dorongan penuh untuk lagu tipis, dikurangi untuk lagu yang sudah tebal
    void adaptBass(int frames) {
        double want = value[5];
        if (want > 0) {
            const double share = fullPower > 1e-9 ? lowPower / fullPower : 0.3;
            const double amount = std::clamp(1.0 - (share - 0.2), 0.5, 1.0);
            want *= amount;
            const double seconds = want < bassDb ? 0.1 : 0.6;
            want = bassDb + (want - bassDb) * (1 - std::exp(-frames / (fs * seconds)));
        }
        if (std::fabs(want - bassDb) > 0.001 || (want == 0 && bassDb != 0)) {
            bassDb = want;
            bass = lowShelf(70, fs, bassDb);
        }
    }

    static double read(const uint8_t* p, int bytes, bool isFloat) {
        if (isFloat) { float f; std::memcpy(&f, p, 4); return std::isfinite(f) ? f : 0.0; }
        if (bytes == 2) { int16_t v; std::memcpy(&v, p, 2); return v / 32768.0; }
        if (bytes == 3) {
            int32_t v = p[0] | (p[1] << 8) | (static_cast<int8_t>(p[2]) * 65536);
            return v / 8388608.0;
        }
        int32_t v; std::memcpy(&v, p, 4); return v / 2147483648.0;
    }

    void process(const uint8_t* in, float* out, int frames, int bytes, bool isFloat) {
        const double smooth = 1 - std::exp(-1.0 / (fs * 0.4));
        const double dc = 1 - 2 * kPi * 10 / fs;
        bool active = false;
        for (int n = 0; n < frames; n++) {
            if (n % kBlock == 0) {
                active = update();
                if (active) adaptBass(std::min(kBlock, frames - n));
                else { reset(); bassDb = 0; bass = {}; }
            }
            double mono = 0;
            for (int c = 0; c < channels; c++) {
                double x = read(in, bytes, isFloat);
                in += bytes;
                mono += x;
                if (active) {
                    Channel& s = ch[c];
                    for (int i = 0; i < kBands; i++) x = run(band[i], s.band[i], x);
                    x = run(bass, s.bass, x);
                    // Vacuum tube: harmonik kedua dari salinan sinyal yang dibatasi 5 kHz
                    const double low = run(tubeB, s.tubeLp[1], run(tubeA, s.tubeLp[0], x));
                    const double square = low * low;
                    const double harmonic = square - s.dcIn + dc * s.dcOut;
                    s.dcIn = square;
                    s.dcOut = std::fabs(harmonic) < 1e-30 ? 0 : harmonic;
                    x = softClip(x + 0.25 * value[6] * s.dcOut);
                }
                *out++ = static_cast<float>(x);
            }
            const double m = mono / channels;
            const double l = run(detect, detectState, m);
            lowPower += smooth * (l * l - lowPower);
            fullPower += smooth * (m * m - fullPower);
        }
    }
};

}  // namespace eq
