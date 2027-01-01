#pragma once
// Resampler polyphase windowed-sinc (Kaiser), 64-bit, redaman stopband rancangan 130 dB
#include <algorithm>
#include <cmath>
#include <vector>

class Resampler {
public:
    Resampler(int inRate, int outRate, int channels) : buf(channels) {
        int a = inRate, b = outRate;
        while (b) { const int t = a % b; a = b; b = t; }
        L = outRate / a;
        M = inRate / a;
        const double r = std::min(1.0, static_cast<double>(L) / M);
        T = static_cast<int>(std::ceil(192.0 / r / 2.0)) * 2;
        const double width = 122.0 / (14.36 * T);  // lebar transisi, siklus per sampel input
        const double fc = 0.5 * r - width / 2.0;
        const double beta = 0.1102 * (130.0 - 8.7);
        table.resize(static_cast<size_t>(L) * T);
        for (int p = 0; p < L; p++) {
            double sum = 0;
            for (int k = 0; k < T; k++) {
                const double t = k - T / 2 + 1 - static_cast<double>(p) / L;
                const double x = 2.0 * kPi * fc * t;
                const double sinc = std::fabs(x) < 1e-12 ? 1.0 : std::sin(x) / x;
                const double u = t / (T / 2.0);
                const double w = bessel(beta * std::sqrt(std::max(0.0, 1.0 - u * u))) / bessel(beta);
                sum += table[static_cast<size_t>(p) * T + k] = 2.0 * fc * sinc * w;
            }
            for (int k = 0; k < T; k++) table[static_cast<size_t>(p) * T + k] /= sum;
        }
        reset();
    }

    void reset() {
        for (auto& c : buf) c.assign(T / 2 - 1, 0.0);
        phase = 0;
    }

    // Input dan output interleaved; mengembalikan jumlah frame keluaran
    int process(const float* in, int frames, float* out, int capacity) {
        const int ch = static_cast<int>(buf.size());
        for (int c = 0; c < ch; c++)
            for (int i = 0; i < frames; i++) buf[c].push_back(in[i * ch + c]);
        size_t base = 0;
        int n = 0;
        while (base + T <= buf[0].size() && n < capacity) {
            const double* h = &table[static_cast<size_t>(phase) * T];
            for (int c = 0; c < ch; c++) {
                const double* x = &buf[c][base];
                double y = 0;
                for (int k = 0; k < T; k++) y += x[k] * h[k];
                out[n * ch + c] = static_cast<float>(y);
            }
            n++;
            phase += M;
            base += phase / L;
            phase %= L;
        }
        for (auto& c : buf) c.erase(c.begin(), c.begin() + std::min(base, c.size()));
        return n;
    }

private:
    static constexpr double kPi = 3.14159265358979323846;
    static double bessel(double x) {
        double sum = 1, term = 1;
        for (int k = 1; k < 60; k++) { term *= (x / (2 * k)) * (x / (2 * k)); sum += term; }
        return sum;
    }
    int L = 1, M = 1, T = 192, phase = 0;
    std::vector<double> table;
    std::vector<std::vector<double>> buf;
};
