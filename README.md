# XperiaMusic

Pemutar musik lokal Android (Kotlin, Jetpack Compose, Media3).

## Unduh APK dari HP
1. Buka tab **Actions** di repositori ini lewat browser.
2. Pilih proses **Build APK** terbaru yang bercentang hijau.
3. Di bagian **Artifacts**, unduh `app-debug`, ekstrak ZIP, lalu pasang `app-debug.apk`.

## Audio
- DSP (C++): Interpolating EQ 5-band, Clear Bass adaptif, Vacuum Tube, soft limiter. Memakai kode asli libjamesdsp karya james34602 (GPL), diunduh saat build.
- Equalizer 5-band + Clear Bass (C++). Boost besar pada lagu yang sudah keras akan menimbulkan saturasi dari soft clipper.
- Format: FLAC, MP3, WAV, ALAC, M4A.
- USB bit-perfect hanya aktif di Android 14+ bila DAC menyediakan sample rate berkas tersebut.
- Sumber 32-bit yang didekode sebagai float tidak bit-perfect penuh (presisi 24-bit).
- Di mode Direct volume aplikasi tidak diterapkan. Kecilkan volume DAC dulu.

Decoder FFmpeg dari Jellyfin berlisensi GPL-3.0.
