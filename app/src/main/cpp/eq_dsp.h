#pragma once
#include <algorithm>
#include <atomic>
#include <cmath>
#include <cstdint>
#include <cstring>

namespace eq {

constexpr int kFilters = 6;        // 5 band peaking + 1 Clear Bass
constexpr int kMaxChannels = 8;
constexpr double kBassHz = 70.0;
constexpr double kFreq[5] = {400.0, 1000.0, 2500.0, 6000.0, 16000.0};

// Target gain (dB), ditulis dari UI dan dibaca thread audio
inline std::atomic<float> gTarget[kFilters];

struct Biquad { double b0 = 1, b1 = 0, b2 = 0, a1 = 0, a2 = 0; };

// RBJ Audio EQ Cookbook
inline Biquad design(int i, double fs, double db) {
    Biquad r;
    const bool shelf = i == 5;
    const double f = shelf ? kBassHz : kFreq[i];
    if (db == 0.0 || f >= fs * 0.45) return r;
    const double A = std::pow(10.0, db / 40.0);
    const double w = 2.0 * 3.14159265358979323846 * f / fs;
    const double cs = std::cos(w);
    const double alpha = std::sin(w) / (2.0 * (shelf ? 0.707 : 1.41));
    double a0;
    if (shelf) {
        const double k = 2.0 * std::sqrt(A) * alpha;
        a0 = (A + 1) + (A - 1) * cs + k;
        r.b0 = A * ((A + 1) - (A - 1) * cs + k);
        r.b1 = 2 * A * ((A - 1) - (A + 1) * cs);
        r.b2 = A * ((A + 1) - (A - 1) * cs - k);
        r.a1 = -2 * ((A - 1) + (A + 1) * cs);
        r.a2 = (A + 1) + (A - 1) * cs - k;
    } else {
        a0 = 1 + alpha / A;
        r.b0 = 1 + alpha * A;
        r.b1 = -2 * cs;
        r.b2 = 1 - alpha * A;
        r.a1 = -2 * cs;
        r.a2 = 1 - alpha / A;
    }
    r.b0 /= a0; r.b1 /= a0; r.b2 /= a0; r.a1 /= a0; r.a2 /= a0;
    return r;
}

// Linear sampai -0.9 dBFS, di atasnya melengkung halus dan tidak pernah melewati 1.0
inline double softClip(double x) {
    constexpr double t = 0.9;
    const double m = std::fabs(x);
    if (m <= t) return x;
    return std::copysign(t + (1.0 - t) * std::tanh((m - t) / (1.0 - t)), x);
}

struct Engine {
    double fs;
    int channels;
    double gain[kFilters];
    Biquad coef[kFilters];
    double z[kMaxChannels][kFilters][2];

    Engine(double rate, int ch) : fs(rate), channels(ch) {
        for (int i = 0; i < kFilters; i++) {
            gain[i] = gTarget[i].load();
            coef[i] = design(i, fs, gain[i]);
        }
        reset();
    }

    void reset() { std::memset(z, 0, sizeof(z)); }

    // Geser gain sedikit demi sedikit agar tidak ada bunyi klik saat slider digeser
    bool update() {
        bool active = false;
        for (int i = 0; i < kFilters; i++) {
            const double target = std::clamp(static_cast<double>(gTarget[i].load()), -10.0, 10.0);
            if (gain[i] != target) {
                gain[i] += std::clamp(target - gain[i], -0.25, 0.25);
                coef[i] = design(i, fs, gain[i]);
            }
            active = active || gain[i] != 0.0;
        }
        return active;
    }

    static double read(const uint8_t* p, int bytes, bool isFloat) {
        if (isFloat) { float f; std::memcpy(&f, p, 4); return f; }
        if (bytes == 2) { int16_t v; std::memcpy(&v, p, 2); return v / 32768.0; }
        if (bytes == 3) {
            int32_t v = p[0] | (p[1] << 8) | (static_cast<int8_t>(p[2]) * 65536);
            return v / 8388608.0;
        }
        int32_t v; std::memcpy(&v, p, 4); return v / 2147483648.0;
    }

    void process(const uint8_t* in, float* out, int frames, int bytes, bool isFloat) {
        bool active = false;
        for (int n = 0; n < frames; n++) {
            if (n % 64 == 0) {
                active = update();
                if (!active) reset();
            }
            for (int c = 0; c < channels; c++) {
                double x = read(in, bytes, isFloat);
                in += bytes;
                if (active) {
                    for (int i = 0; i < kFilters; i++) {
                        const Biquad& q = coef[i];
                        double* s = z[c][i];
                        const double y = q.b0 * x + s[0];
                        s[0] = q.b1 * x - q.a1 * y + s[1];
                        s[1] = q.b2 * x - q.a2 * y;
                        if (std::fabs(s[0]) < 1e-30) s[0] = 0;
                        if (std::fabs(s[1]) < 1e-30) s[1] = 0;
                        x = y;
                    }
                    x = softClip(x);
                }
                *out++ = static_cast<float>(x);
            }
        }
    }
};

}  // namespace eq
