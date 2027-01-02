#pragma once
// BS2B crossfeed (rumus dari libbs2b karya Boris Mikhaylov, MIT) dan DAC Digital Filter. Semua 64-bit.
#include <algorithm>
#include <cmath>
#include <cstring>

struct SpatialParams { float crossfeed = 0, preset = 0, dac = 0, dacMode = 0; };

class Spatial {
public:
    static constexpr int kTaps = 255, kDelay = 256;

    void init(int rate, int channels) {
        fs = rate;
        ch = channels;
        ramp = 1.0 / (0.01 * fs);  // 10 ms
        const double cut[3] = {700, 650, 700}, level[3] = {4.5, 9.5, 3.0};
        for (int i = 0; i < 3; i++) design(feed[i], cut[i], level[i]);

        // Sharp Linear: windowed-sinc simetris, cutoff 0,47 fs (Kaiser beta 9)
        double sum = 0;
        for (int k = 0; k < kTaps; k++) {
            const int t = k - kTaps / 2;
            const double u = t / (kTaps / 2 + 1.0);
            const double sinc = t == 0 ? 0.94 : std::sin(kPi * 0.94 * t) / (kPi * t);
            fir[k] = sinc * bessel(9.0 * std::sqrt(1 - u * u)) / bessel(9.0);
            sum += fir[k];
        }
        for (double& h : fir) h /= sum;

        // Slow Minimum Phase: low-pass orde 2 yang landai di sekitar 19 kHz
        const double w = 2 * kPi * std::min(19000.0, fs * 0.43) / fs;
        const double c = std::cos(w), al = std::sin(w) / 1.41421356237, a0 = 1 + al;
        b0 = (1 - c) / 2 / a0; b1 = (1 - c) / a0; b2 = b0; a1 = -2 * c / a0; a2 = (1 - al) / a0;
    }

    // Crossfeed lalu DAC filter. Mengembalikan false bila sinyal tidak disentuh.
    bool process(float* io, int frames, const SpatialParams& p) {
        double cf[3] = {0, 0, 0}, df[2] = {0, 0};
        const int preset = static_cast<int>(p.preset), mode = static_cast<int>(p.dacMode);
        if (p.crossfeed > 0 && ch == 2 && preset >= 0 && preset < 3) cf[preset] = 1;
        if (p.dac > 0 && ch <= 2 && mode >= 0 && mode < 2) df[mode] = 1;
        const bool crossfeed = cf[preset < 0 || preset > 2 ? 0 : preset] > 0 || cfW[0] > 0 || cfW[1] > 0 || cfW[2] > 0;
        const bool filter = df[0] > 0 || df[1] > 0 || dfW[0] > 0 || dfW[1] > 0;
        if (!crossfeed) for (auto& f : feed) f.clear();
        if (!filter) { std::memset(history, 0, sizeof(history)); std::memset(z, 0, sizeof(z)); primed = 0; head = 0; }
        if (ch > 2 || (!crossfeed && !filter)) return false;

        for (int n = 0; n < frames; n++) {
            float* s = io + n * ch;
            if (crossfeed) {
                const double l = s[0], r = s[1];
                double outL = l, outR = r;
                for (int i = 0; i < 3; i++) {
                    cfW[i] = approach(cfW[i], cf[i]);
                    if (cfW[i] <= 0) continue;
                    double a = l, b = r;
                    feed[i].run(a, b);
                    outL += cfW[i] * (a - l);
                    outR += cfW[i] * (b - r);
                }
                s[0] = static_cast<float>(outL);
                s[1] = static_cast<float>(outR);
            }
            if (filter) {
                // riwayat FIR diisi dulu sebelum fade-in, agar tidak ada celah
                const bool ready = primed >= kTaps;
                if (!ready) primed++;
                dfW[0] = approach(dfW[0], ready ? df[0] : 0);
                dfW[1] = approach(dfW[1], df[1]);
                for (int c = 0; c < ch; c++) {
                    const double x = s[c];
                    history[c][head] = history[c][head + kTaps] = x;
                    double y = x;
                    if (dfW[0] > 0) {
                        const double* h = &history[c][head + 1];
                        double acc = 0;
                        for (int k = 0; k < kTaps; k++) acc += h[k] * fir[k];
                        y += dfW[0] * (acc - x);
                    }
                    const double m = b0 * x + z[c][0];
                    z[c][0] = b1 * x - a1 * m + z[c][1];
                    z[c][1] = b2 * x - a2 * m;
                    if (std::fabs(z[c][0]) < 1e-30) z[c][0] = 0;
                    if (std::fabs(z[c][1]) < 1e-30) z[c][1] = 0;
                    y += dfW[1] * (m - x);
                    s[c] = static_cast<float>(y);
                }
                head = (head + 1) % kTaps;
            }
        }
        return true;
    }

private:
    static constexpr double kPi = 3.14159265358979323846;

    struct Feed {
        double a0lo, b1lo, a0hi, a1hi, b1hi, gain, delay;
        double lo[2], hi[2], last[2], line[2][kDelay];
        int pos;
        void clear() {
            std::memset(lo, 0, sizeof(lo)); std::memset(hi, 0, sizeof(hi));
            std::memset(last, 0, sizeof(last)); std::memset(line, 0, sizeof(line));
            pos = 0;
        }
        // Jalur silang: low-pass lalu micro-delay; jalur langsung: high boost (struktur BS2B)
        void run(double& left, double& right) {
            const double in[2] = {left, right};
            double cross[2];
            for (int c = 0; c < 2; c++) {
                lo[c] = a0lo * in[c] + b1lo * lo[c];
                hi[c] = a0hi * in[c] + a1hi * last[c] + b1hi * hi[c];
                last[c] = in[c];
                if (std::fabs(lo[c]) < 1e-30) lo[c] = 0;
                if (std::fabs(hi[c]) < 1e-30) hi[c] = 0;
                line[c][pos] = lo[c];
                const int whole = static_cast<int>(delay);
                const double frac = delay - whole;
                const double d0 = line[c][(pos - whole + kDelay) % kDelay];
                const double d1 = line[c][(pos - whole - 1 + kDelay) % kDelay];
                cross[c] = d0 + frac * (d1 - d0);
            }
            pos = (pos + 1) % kDelay;
            left = (hi[0] + cross[1]) * gain;
            right = (hi[1] + cross[0]) * gain;
        }
    };

    void design(Feed& f, double fc, double level) const {
        const double gbLo = level * -5.0 / 6.0 - 3.0, gbHi = level / 6.0 - 3.0;
        const double gLo = std::pow(10, gbLo / 20), gHi = 1 - std::pow(10, gbHi / 20);
        const double fcHi = fc * std::pow(2, (gbLo - 20 * std::log10(gHi)) / 12);
        f.b1lo = std::exp(-2 * kPi * fc / fs);
        f.a0lo = gLo * (1 - f.b1lo);
        f.b1hi = std::exp(-2 * kPi * fcHi / fs);
        f.a0hi = 1 - gHi * (1 - f.b1hi);
        f.a1hi = -f.b1hi;
        f.gain = 1 / (1 - gHi + gLo);
        // Total sekitar 280 us: low-pass sudah menyumbang 1/(2*pi*fc)
        f.delay = std::min<double>(kDelay - 2, std::max(0.0, (280e-6 - 1 / (2 * kPi * fc)) * fs));
        f.clear();
    }

    static double bessel(double x) {
        double sum = 1, term = 1;
        for (int k = 1; k < 40; k++) { term *= (x / (2 * k)) * (x / (2 * k)); sum += term; }
        return sum;
    }
    double approach(double now, double target) const {
        return now + std::max(-ramp, std::min(ramp, target - now));
    }

    double fs = 48000, ramp = 0, cfW[3] = {0, 0, 0}, dfW[2] = {0, 0};
    int ch = 2, head = 0, primed = 0;
    Feed feed[3]{};
    double fir[kTaps] = {}, history[2][2 * kTaps] = {}, z[2][2] = {};
    double b0 = 1, b1 = 0, b2 = 0, a1 = 0, a2 = 0;
};
