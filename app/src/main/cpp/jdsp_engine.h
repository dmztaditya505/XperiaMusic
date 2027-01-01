#pragma once
#ifdef __cplusplus
extern "C" {
#endif
void *jd_create(int rate);
void jd_destroy(void *engine);
/* p: 5 band (dB), Clear Bass (dB), drive tube 0..1 atau -1. n <= 256. Hasil 1 bila sinyal diubah. */
int jd_process(void *engine, float *left, float *right, int n, const float *p);
#ifdef __cplusplus
}
#endif
