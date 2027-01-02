#pragma once
// Audio Clarity 64-bit: Natural, OZone+, XHiFi. Implementasi sendiri, terinspirasi ViPER Clarity.
#include <algorithm>
#include <cmath>
#include <cstring>

class Clarity {
public:
    void init(int sampleRate, int channelCount) {
        fs = sampleRate;
        ch = channelCount;
        mud = peaking(280, 1.2, -3.0);
        shelf = highShelf(7000, 4.0);
        exHp = pass(5000, true);
        exLp = pass(10000, false);
        exOut = pass(7000, true);
        airHp = pass(8000, true);
        xHp = pass(7500, true);
        xLp = pass(18000, false);
        std::memset(weight, 0, sizeof(weight));
        reset();
    }

    // mode: 0 Natural, 1 OZone+, 2 XHiFi; level 0..1. Mengembalikan false bila sinyal tidak disentuh.
    bool process(float* io, int frames, int mode, double level) {
        if (ch > 2) return false;
        double target[3] = {0, 0, 0};
        if (level > 0 && mode >= 0 && mode < 3) target[mode] = std::min(level, 1.0);
        if (weight[0] == 0 && weight[1] == 0 && weight[2] == 0) {
            if (target[0] == 0 && target[1] == 0 && target[2] == 0) return false;
            reset();
        }
        const double step = 1.0 / (0.01 * fs);  // ramp 10 ms
        for (int n = 0; n < frames; n++) {
            for (int m = 0; m < 3; m++)
                weight[m] += std::max(-step, std::min(step, target[m] - weight[m]));
            float* f = io + n * ch;
            double x[2] = {f[0], f[ch - 1]};
            double add[2] = {0, 0};

            if (weight[0] > 0) {
                for (int c = 0; c < ch; c++) {
                    const double y = run(shelf, s[c].shelf, run(mud, s[c].mud, x[c]));
                    add[c] += weight[0] * (y - x[c]);
                }
            }
            if (weight[1] > 0) {
                // Exciter: harmonik ke-2 dari pita 5-10 kHz, lalu disaring agar tidak menyentuh vokal
                for (int c = 0; c < ch; c++) {
                    const double b = run(exLp, s[c].exLp, run(exHp, s[c].exHp2, run(exHp, s[c].exHp, x[c])));
                    s[c].env = std::max(std::fabs(b), s[c].env * envRelease);
                    if (s[c].env < 1e-30) s[c].env = 0;
                    const double h = b * b / (s[c].env + 1e-9);
                    add[c] += weight[1] * 0.5 * run(exOut, s[c].out2, run(exOut, s[c].out, h));
                }
                if (ch == 2) {  // "air": lebarkan hanya komponen side di atas 8 kHz
                    const double side = weight[1] * 0.35 * run(airHp, air, (x[0] - x[1]) * 0.5);
                    add[0] += side;
                    add[1] -= side;
                }
            }
            if (weight[2] > 0) {
                double band[2] = {0, 0}, peak = 0, full = 0;
                for (int c = 0; c < ch; c++) {
                    band[c] = run(xLp, s[c].xLp, run(xHp, s[c].xHp, x[c]));
                    peak = std::max(peak, std::fabs(band[c]));
                    full = std::max(full, std::fabs(x[c]));
                }
                follow(fast, peak, aFast, rFast);
                follow(slow, peak, aSlow, rSlow);
                follow(body, full, aSlow, rSlow);
                const double transient = std::max(0.0, std::min(1.0, (fast / (slow + 1e-9) - 1.0) * 0.8));
                // Penjaga sibilance: kurangi bila pita tinggi sudah mendominasi
                const double guard = std::max(0.2, std::min(1.0, 1.0 - (slow / (body + 1e-9) - 0.25) * 2.0));
                smooth += (transient * guard - smooth) * smoothing;
                for (int c = 0; c < ch; c++) add[c] += weight[2] * band[c] * (0.15 + 0.85 * smooth);
            }
            for (int c = 0; c < ch; c++) f[c] = static_cast<float>(x[c] + add[c]);
        }
        return true;
    }

private:
    struct Biquad { double b0, b1, b2, a1, a2; };
    struct State { double mud[2], shelf[2], exHp[2], exHp2[2], exLp[2], out[2], out2[2], xHp[2], xLp[2], env; };
    static constexpr double kPi = 3.14159265358979323846;

    static double run(const Biquad& q, double* z, double x) {
        const double y = q.b0 * x + z[0];
        z[0] = q.b1 * x - q.a1 * y + z[1];
        z[1] = q.b2 * x - q.a2 * y;
        if (std::fabs(z[0]) < 1e-30) z[0] = 0;
        if (std::fabs(z[1]) < 1e-30) z[1] = 0;
        return y;
    }
    static void follow(double& env, double in, double attack, double release) {
        env += (in - env) * (in > env ? attack : release);
        if (env < 1e-30) env = 0;
    }
    double omega(double f) const { return 2 * kPi * std::min(f, fs * 0.45) / fs; }
    static Biquad norm(double b0, double b1, double b2, double a0, double a1, double a2) {
        return {b0 / a0, b1 / a0, b2 / a0, a1 / a0, a2 / a0};
    }
    Biquad pass(double f, bool high) const {
        const double w = omega(f), c = std::cos(w), al = std::sin(w) / 1.41421356237;
        const double k = high ? (1 + c) / 2 : (1 - c) / 2;
        return norm(k, high ? -2 * k : 2 * k, k, 1 + al, -2 * c, 1 - al);
    }
    Biquad peaking(double f, double q, double db) const {
        const double A = std::pow(10, db / 40), w = omega(f), c = std::cos(w), al = std::sin(w) / (2 * q);
        return norm(1 + al * A, -2 * c, 1 - al * A, 1 + al / A, -2 * c, 1 - al / A);
    }
    Biquad highShelf(double f, double db) const {
        const double A = std::pow(10, db / 40), w = omega(f), c = std::cos(w);
        const double k = 2 * std::sqrt(A) * std::sin(w) / 1.41421356237;
        return norm(A * ((A + 1) + (A - 1) * c + k), -2 * A * ((A - 1) + (A + 1) * c),
                    A * ((A + 1) + (A - 1) * c - k), (A + 1) - (A - 1) * c + k,
                    2 * ((A - 1) - (A + 1) * c), (A + 1) - (A - 1) * c - k);
    }
    double coefficient(double seconds) const { return 1 - std::exp(-1 / (seconds * fs)); }
    void reset() {
        std::memset(s, 0, sizeof(s));
        air[0] = air[1] = 0;
        fast = slow = body = smooth = 0;
        envRelease = std::exp(-1 / (0.005 * fs));
        aFast = coefficient(0.0005); rFast = coefficient(0.01);
        aSlow = coefficient(0.02); rSlow = coefficient(0.08);
        smoothing = coefficient(0.001);
    }

    double fs = 48000, weight[3] = {0, 0, 0}, air[2] = {0, 0};
    double fast = 0, slow = 0, body = 0, smooth = 0, envRelease = 0;
    double aFast = 0, rFast = 0, aSlow = 0, rSlow = 0, smoothing = 0;
    int ch = 2;
    Biquad mud{}, shelf{}, exHp{}, exLp{}, exOut{}, airHp{}, xHp{}, xLp{};
    State s[2]{};
};
