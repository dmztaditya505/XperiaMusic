/* Memakai modul asli libjamesdsp karya James Fung (james34602, GPL) pada sample rate asli berkas. */
#include <float.h>
#include <math.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include "Effects/eel2/ns-eel.h"
#include "jdsp_header.h"
#include "jdsp_engine.h"

#define BLOCK 1024
#define CHUNK 256

typedef struct {
    JamesDSPLib d;
    float tmp[2][BLOCK];
    float mix, tubeMix, drive, cutDb;
    float eq[5];
    int eqValid, sinceEq, tubeOn, tubeOnly;
    double c[5], z[2][2];
} Jd;

void *jd_create(int rate, int tubeOnly) {
    Jd *j = (Jd *)calloc(1, sizeof(Jd));
    if (!j) return 0;
    j->d.fs = j->d.trueSampleRate = (float)rate; /* tanpa ASRC: tidak diturunkan ke 48 kHz */
    j->d.blockSize = j->d.blockSizeMax = BLOCK;
    j->d.tmpBuffer[0] = j->tmp[0];
    j->d.tmpBuffer[1] = j->tmp[1];
    BassBoostConstructor(&j->d);
    BassBoostSetParam(&j->d, 0);
    MultimodalEqualizerConstructor(&j->d);
    j->tubeOnly = tubeOnly;
    return j;
}

void jd_destroy(void *engine) {
    Jd *j = (Jd *)engine;
    if (!j) return;
    MultimodalEqualizerDestructor(&j->d);
    free(j);
}

static void designEq(Jd *j, const float *v) {
    double f[NUMPTS] = {25, 40, 63, 100, 160, 250, 400, 630, 1000, 1600, 2500, 4000, 6000, 10000, 16000};
    const int node[5] = {6, 8, 10, 12, 14};
    double g[NUMPTS] = {0};
    for (int i = 0; i < 4; i++)
        for (int k = node[i]; k <= node[i + 1]; k++)
            g[k] = v[i] + (v[i + 1] - v[i]) * log(f[k] / f[node[i]]) / log(f[node[i + 1]] / f[node[i]]);
    MultimodalEqualizerAxisInterpolation(&j->d, 0, 0, f, g); /* pchip, FIR minimum phase */
    memcpy(j->eq, v, sizeof(j->eq));
    j->eqValid = 1;
    j->sinceEq = 0;
}

static float approach(float now, float target, float step) {
    return now < target ? fminf(now + step, target) : fmaxf(now - step, target);
}

static void lowShelf(Jd *j) {
    const double A = pow(10.0, j->cutDb / 40.0), w = 2.0 * 3.14159265358979323846 * 70.0 / j->d.fs;
    const double c = cos(w), k = 2.0 * sqrt(A) * sin(w) / 1.414;
    const double a0 = (A + 1) + (A - 1) * c + k;
    j->c[0] = A * ((A + 1) - (A - 1) * c + k) / a0;
    j->c[1] = 2 * A * ((A - 1) - (A + 1) * c) / a0;
    j->c[2] = A * ((A + 1) - (A - 1) * c - k) / a0;
    j->c[3] = -2 * ((A - 1) + (A + 1) * c) / a0;
    j->c[4] = ((A + 1) + (A - 1) * c - k) / a0;
}

int jd_process(void *engine, float *left, float *right, int n, const float *p) {
    Jd *j = (Jd *)engine;
    if (!j) return 0; /* jd_create gagal (kehabisan memori): bypass, jangan dereferensi null */
    JamesDSPLib *d = &j->d;
    float *io[2] = {left, right};
    int want = p[6] >= 0;
    for (int i = 0; i < 6; i++) want |= p[i] != 0;
    if (!want && j->mix <= 0) return 0; /* bypass: buffer tidak disentuh */
    if (j->mix <= 0) { /* baru dinyalakan: mulai dari keadaan bersih */
        BassBoostSetParam(d, 0);
        d->dbb.boostdB = 0;
        d->dbb.downsamplerPos = 0;
        memset(j->z, 0, sizeof(j->z));
    }
    const float ramp = 1.0f / (0.01f * d->fs); /* 10 ms */

    if (j->sinceEq < d->fs) j->sinceEq += n; /* cegah overflow saat gapless berjam-jam */
    /* saat dimatikan, pertahankan kurva lama selama fade-out */
    if (want && !j->tubeOnly && (!j->eqValid || (memcmp(j->eq, p, sizeof(j->eq)) != 0 && j->sinceEq >= d->fs / 20)))
        designEq(j, p);

    if (want) d->dbb.maxGain = p[5] > 0 ? p[5] * 1.5f : 0;
    const float cut = want && p[5] < 0 ? p[5] : 0;
    j->cutDb = approach(j->cutDb, cut, 0.5f);
    lowShelf(j);

    const int tube = p[6] >= 0;
    if (tube && !j->tubeOn) {
        VacuumTubeEnable(d); /* oversampling 2x bawaan untuk 30-65 kHz */
        j->tubeOn = 1;
        j->drive = p[6];
    }
    if (tube) j->drive = approach(j->drive, p[6], 0.02f);

    memcpy(j->tmp[0], left, n * sizeof(float));
    memcpy(j->tmp[1], right, n * sizeof(float));
    if (j->tubeOn) {
        float dry[2][CHUNK];
        memcpy(dry[0], j->tmp[0], n * sizeof(float));
        memcpy(dry[1], j->tmp[1], n * sizeof(float));
        VacuumTubeSetGain(d, -3.0 + 15.0 * j->drive);
        VacuumTubeProcess(d, n);
        for (int i = 0; i < n; i++) {
            j->tubeMix = approach(j->tubeMix, tube ? 1.0f : 0.0f, ramp);
            for (int c = 0; c < 2; c++) j->tmp[c][i] = dry[c][i] + j->tubeMix * (j->tmp[c][i] - dry[c][i]);
        }
        if (!tube && j->tubeMix <= 0) j->tubeOn = 0;
    }
    if (!j->tubeOnly) {
        BassBoostProcess(d, n);
        MultimodalEqualizerProcess(d, n);
    }

    for (int i = 0; i < n; i++) {
        j->mix = approach(j->mix, want ? 1.0f : 0.0f, ramp);
        for (int c = 0; c < 2; c++) {
            double x = j->tmp[c][i];
            const double y = j->c[0] * x + j->z[c][0];
            j->z[c][0] = j->c[1] * x - j->c[3] * y + j->z[c][1];
            j->z[c][1] = j->c[2] * x - j->c[4] * y;
            for (int k = 0; k < 2; k++) if (fabs(j->z[c][k]) < 1e-30) j->z[c][k] = 0;
            io[c][i] += j->mix * ((float)y - io[c][i]);
        }
    }
    return 1;
}
