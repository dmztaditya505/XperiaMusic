#pragma once
// DC blocker, LUFS targeting (ITU-R BS.1770 K-weighting), ViPER-style Bass, psychoacoustic bass. Semua 64-bit.
#include <algorithm>
#include <cmath>
#include <cstring>

struct ExtraParams {
    float viperOn = 0, viperMode = 0, cutoff = 60, bassGain = 4;
    float psyOn = 0, psyLevel = 0.4f, lufsOn = 0, target = -14;
};

namespace mod {
constexpr double kPi = 3.14159265358979323846;

struct Biquad {
    double b0 = 1, b1 = 0, b2 = 0, a1 = 0, a2 = 0;
    double run(double* z, double x) const {
        const double y = b0 * x + z[0];
        z[0] = b1 * x - a1 * y + z[1];
        z[1] = b2 * x - a2 * y;
        if (std::fabs(z[0]) < 1e-30) z[0] = 0;
        if (std::fabs(z[1]) < 1e-30) z[1] = 0;
        return y;
    }
};
inline Biquad norm(double b0, double b1, double b2, double a0, double a1, double a2) {
    return {b0 / a0, b1 / a0, b2 / a0, a1 / a0, a2 / a0};
}
inline Biquad pass(double f, double fs, bool high) {
    const double w = 2 * kPi * std::min(f, fs * 0.45) / fs, c = std::cos(w), al = std::sin(w) / 1.41421356237;
    const double k = high ? (1 + c) / 2 : (1 - c) / 2;
    return norm(k, high ? -2 * k : 2 * k, k, 1 + al, -2 * c, 1 - al);
}
inline Biquad peaking(double f, double fs, double q, double db) {
    const double A = std::pow(10, db / 40), w = 2 * kPi * f / fs, c = std::cos(w), al = std::sin(w) / (2 * q);
    return norm(1 + al * A, -2 * c, 1 - al * A, 1 + al / A, -2 * c, 1 - al / A);
}
inline Biquad lowShelf(double f, double fs, double db) {
    const double A = std::pow(10, db / 40), w = 2 * kPi * f / fs, c = std::cos(w);
    const double k = 2 * std::sqrt(A) * std::sin(w) / 1.41421356237;
    return norm(A * ((A + 1) - (A - 1) * c + k), 2 * A * ((A - 1) - (A + 1) * c),
                A * ((A + 1) - (A - 1) * c - k), (A + 1) + (A - 1) * c + k,
                -2 * ((A - 1) + (A + 1) * c), (A + 1) + (A - 1) * c - k);
}
inline double approach(double now, double target, double step) {
    return now + std::max(-step, std::min(step, target - now));
}
}  // namespace mod

class Extras {
public:
    void init(int rate, int channels, double rememberedGain) {
        fs = rate;
        ch = channels;
        gainDb = rememberedGain;
        ramp = 1.0 / (0.01 * fs);  // 10 ms
        // Koefisien K-weighting BS.1770 untuk sample rate apa pun
        double K = std::tan(mod::kPi * 1681.974450955533 / fs), Q = 0.7071752369554196;
        const double Vh = std::pow(10, 3.999843853973347 / 20), Vb = std::pow(Vh, 0.4996667741545416);
        kShelf = mod::norm(Vh + Vb * K / Q + K * K, 2 * (K * K - Vh), Vh - Vb * K / Q + K * K,
                           1 + K / Q + K * K, 2 * (K * K - 1), 1 - K / Q + K * K);
        K = std::tan(mod::kPi * 38.13547087602444 / fs);
        Q = 0.5003270373238773;
        const double a0 = 1 + K / Q + K * K;
        kHigh = {1, -2, 1, 2 * (K * K - 1) / a0, (1 - K / Q + K * K) / a0};
        exHp = mod::pass(30, fs, true);
        exLp = mod::pass(90, fs, false);
        outHp = mod::pass(60, fs, true);
        outLp = mod::pass(270, fs, false);
    }

    double gain() const { return gainDb; }

    // Tahap awal: DC blocker 5 Hz lalu LUFS targeting. anyEffect = ada efek yang aktif.
    bool pre(float* io, int frames, const ExtraParams& p, bool anyEffect) {
        const double dcTarget = anyEffect ? 1 : 0, lufsTarget = p.lufsOn > 0 ? 1 : 0;
        if (dcMix == 0 && lufsMix == 0 && dcTarget == 0 && lufsTarget == 0) return false;
        const double r = std::exp(-2 * mod::kPi * 5 / fs);
        const int block = static_cast<int>(fs / 10);
        const double down = 1 - std::exp(-1 / (1.5 * fs)), up = 1 - std::exp(-1 / (4.0 * fs));
        const double peakFall = std::exp(-1 / (8.0 * fs));
        for (int n = 0; n < frames; n++) {
            float* f = io + n * ch;
            dcMix = mod::approach(dcMix, dcTarget, ramp);
            lufsMix = mod::approach(lufsMix, lufsTarget, ramp);
            double x[2], frameEnergy = 0;
            for (int c = 0; c < ch; c++) {
                const double in = f[c];
                const double y = (1 + r) / 2 * (in - dcIn[c]) + r * dcOut[c];
                dcIn[c] = in;
                dcOut[c] = std::fabs(y) < 1e-30 ? 0 : y;
                x[c] = in + dcMix * (y - in);
                const double k = kHigh.run(zHigh[c], kShelf.run(zShelf[c], x[c]));
                frameEnergy += k * k;
                peak = std::max(std::fabs(x[c]), peak * peakFall);
            }
            energy += frameEnergy;
            if (++count >= block) measure();
            if (lufsMix > 0) {
                double want = desired(p.target);
                if (peak > 1e-6) want = std::min(want, -0.3 - 20 * std::log10(peak));  // jangan sampai clipping
                gainDb += (want - gainDb) * (want < gainDb ? down : up);
            }
            const double g = lufsMix > 0 ? std::pow(10, gainDb * lufsMix / 20) : 1;
            for (int c = 0; c < ch; c++) f[c] = static_cast<float>(x[c] * g);
        }
        return true;
    }

    // Setelah EQ: ViPER Bass lalu psychoacoustic bass
    bool bass(float* io, int frames, const ExtraParams& p) {
        double target[3] = {0, 0, 0};
        const int mode = static_cast<int>(p.viperMode);
        if (p.viperOn > 0 && mode >= 0 && mode < 3) target[mode] = 1;
        const double psyTarget = p.psyOn > 0 ? p.psyLevel : 0;
        const bool viper = weight[0] > 0 || weight[1] > 0 || weight[2] > 0 || p.viperOn > 0;
        const bool psycho = psy > 0 || psyTarget > 0;
        if (!viper) { std::memset(zBass, 0, sizeof(zBass)); cut = p.cutoff; boost = p.bassGain; designed = false; }
        if (!psycho) { std::memset(zPsy, 0, sizeof(zPsy)); env[0] = env[1] = 0; }
        if (!viper && !psycho) return false;
        const double release = std::exp(-1 / (0.06 * fs));
        for (int n = 0; n < frames; n++) {
            float* f = io + n * ch;
            if (viper) {
                for (int m = 0; m < 3; m++) weight[m] = mod::approach(weight[m], target[m], ramp);
                if (n % 32 == 0) design(p);
            }
            if (psycho) psy = mod::approach(psy, psyTarget, ramp);
            for (int c = 0; c < ch; c++) {
                const double x = f[c];
                double y = x;
                for (int m = 0; m < 3; m++) {
                    if (weight[m] <= 0) continue;
                    const double wet = second[m].run(zBass[c][m][1], first[m].run(zBass[c][m][0], x));
                    y += weight[m] * (wet - x);
                }
                if (psycho) {
                    // Missing fundamental: harmonik ke-2 dan ke-3 (polinom Chebyshev) dari pita 30-90 Hz
                    double* z = zPsy[c][0];
                    const double b = exLp.run(z + 4, exLp.run(z + 2, exHp.run(z, y)));
                    env[c] = std::max(std::fabs(b), env[c] * release);
                    if (env[c] < 1e-30) env[c] = 0;
                    const double u = env[c] > 1e-9 ? std::max(-1.0, std::min(1.0, b / env[c])) : 0;
                    double h = env[c] * (0.7 * (2 * u * u - 1) + 0.4 * (4 * u * u * u - 3 * u));
                    h = outLp.run(z + 10, outLp.run(z + 8, outHp.run(z + 6, h)));
                    y += psy * h;
                }
                f[c] = static_cast<float>(y);
            }
        }
        return true;
    }

private:
    void design(const ExtraParams& p) {
        const double step = 32 * ramp;
        const double oldCut = cut, oldBoost = boost;
        cut = mod::approach(cut, p.cutoff, 80 * step);
        boost = mod::approach(boost, p.bassGain, 12 * step);
        if (designed && cut == oldCut && boost == oldBoost) return;
        designed = true;
        first[0] = mod::lowShelf(cut, fs, boost);                       // Natural
        second[0] = {};
        first[1] = mod::peaking(cut, fs, 2.2, boost * 0.8);             // Pure Bass+
        second[1] = mod::lowShelf(cut * 0.6, fs, boost * 0.4);
        const double sub = std::max(25.0, std::min(65.0, cut));
        first[2] = mod::lowShelf(sub, fs, boost * 0.8);                 // Subwoofer
        second[2] = mod::peaking(35, fs, 1.0, boost * 0.25);
    }

    void measure() {
        const double mean = energy / count;
        energy = 0;
        count = 0;
        // Gerbang absolut -70 LUFS: jeda dan fade tidak ikut dihitung
        if (-0.691 + 10 * std::log10(mean + 1e-20) < -70) return;
        history[head] = mean;
        head = (head + 1) % 30;  // jendela short-term 3 detik
        filled = std::min(30, filled + 1);
    }

    double desired(double target) const {
        if (filled < 4) return gainDb;
        double sum = 0;
        for (int i = 0; i < filled; i++) sum += history[i];
        const double lufs = -0.691 + 10 * std::log10(sum / filled + 1e-20);
        if (lufs < -50) return gainDb;  // bagian sangat pelan: tahan gain
        return std::max(-18.0, std::min(12.0, target - lufs));
    }

    double fs = 48000, ramp = 0;
    int ch = 2;
    double dcMix = 0, dcIn[2] = {0, 0}, dcOut[2] = {0, 0};
    mod::Biquad kShelf, kHigh, exHp, exLp, outHp, outLp, first[3], second[3];
    double zShelf[2][2] = {}, zHigh[2][2] = {}, history[30] = {};
    double energy = 0, peak = 0, gainDb = 0, lufsMix = 0;
    int count = 0, head = 0, filled = 0;
    double weight[3] = {0, 0, 0}, cut = 60, boost = 4, zBass[2][3][2][2] = {};
    bool designed = false;
    double psy = 0, env[2] = {0, 0}, zPsy[2][1][12] = {};
};
