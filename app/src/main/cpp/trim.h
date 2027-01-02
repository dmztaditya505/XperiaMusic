#pragma once
// Pre-Amp Gain dan Stereo Balance, 64-bit, ramping 10 ms
#include <cmath>

struct TrimParams { float on = 0, preampDb = 0, balance = 0; };  // balance -1 (kiri) .. +1 (kanan)

class Trim {
public:
    void init(int rate) { length = static_cast<int>(rate / 100); primed = false; }

    // Dipanggil sekali per blok sebelum preamp dan balance
    void set(const TrimParams& p) {
        const bool on = p.on > 0;
        const double db = on ? std::fmax(-12.0, std::fmin(12.0, p.preampDb)) : 0.0;
        const double b = on ? std::fmax(-1.0, std::fmin(1.0, p.balance)) : 0.0;
        // Hanya melemahkan kanal berlawanan; tidak ada kanal yang dinaikkan
        pre.aim(std::pow(10.0, db / 20.0), length, primed);
        left.aim(b > 0 ? 1.0 - b : 1.0, length, primed);
        right.aim(b < 0 ? 1.0 + b : 1.0, length, primed);
        primed = true;
    }

    bool preamp(float* io, int frames, int ch) {
        if (pre.idle()) return false;
        for (int n = 0; n < frames; n++) {
            const double g = pre.next();
            for (int c = 0; c < ch; c++) io[n * ch + c] = static_cast<float>(io[n * ch + c] * g);
        }
        return true;
    }

    bool balance(float* io, int frames, int ch) {
        if (ch != 2 || (left.idle() && right.idle())) return false;
        for (int n = 0; n < frames; n++) {
            io[2 * n] = static_cast<float>(io[2 * n] * left.next());
            io[2 * n + 1] = static_cast<float>(io[2 * n + 1] * right.next());
        }
        return true;
    }

private:
    struct Ramp {
        double now = 1, goal = 1, step = 0;
        int remaining = 0;
        void aim(double value, int length, bool smooth) {
            if (!smooth) { now = goal = value; remaining = 0; return; }  // awal lagu: langsung
            if (value == goal) return;
            goal = value;
            remaining = length > 0 ? length : 1;
            step = (goal - now) / remaining;
        }
        double next() {
            if (remaining > 0) { now += step; if (--remaining == 0) now = goal; }
            return now;
        }
        bool idle() const { return remaining == 0 && now == 1.0; }
    };
    Ramp pre, left, right;
    int length = 480;
    bool primed = false;
};
