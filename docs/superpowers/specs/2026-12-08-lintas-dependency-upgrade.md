# Lintas — Toolchain dan dependensi 2026-12

Tanggal: 2026-12-08
Status: diimplementasikan dan dirilis sebagai 1.0.34 (versionCode 44)

## Latar belakang

Pemeriksaan versi terhadap crates.io, Google Maven, Maven Central, dan catatan
rilis AGP menunjukkan dua hal yang perlu ditindak: BouncyCastle 1.80 berada di
dalam rentang CVE, dan toolchain Gradle tertinggal sekitar satu tahun. Sisanya
sudah versi terbaru atau hanya beda patch.

## Perubahan

### Toolchain

| Komponen | Sebelum | Sesudah |
|---|---|---|
| AGP | 8.10.1 | 9.4.1 |
| Gradle | 8.11.1 | 9.8.1 |
| Kotlin | 2.1.21 | 2.5.0 |
| compileSdk | 36 | 37.1 |
| targetSdk | 36 | 37 |
| build-tools | 36.0.0 | 37.0.0 |

AGP 9 memakai built-in Kotlin, jadi plugin `org.jetbrains.kotlin.android`
dilepas dan `android.kotlinOptions { jvmTarget }` dipindah ke
`kotlin.compilerOptions { jvmTarget }`. Dengan built-in Kotlin, `jvmTarget`
sebenarnya mengikuti `compileOptions.targetCompatibility`, tetapi nilai
eksplisit dipertahankan supaya tidak bergantung pada default.

Kenapa AGP 9.4.1 dan bukan 9.5.3: KGP 2.5.0 didokumentasikan mendukung AGP
8.8.2–9.4.1 dan Gradle 8.14–9.8.1. AGP 9.5.3 butuh Gradle 9.6+, tetapi berada
di luar rentang AGP yang didukung KGP 2.5.0. Memilih 9.4.1 membuat ketiganya
berada di dalam rentang yang didokumentasikan.

`compileSdkMinor = 1` diperlukan: Compose 1.13.x dibangun terhadap 37.1.
Tanpanya pemeriksaan AAR metadata gagal dan menyarankan 37.2 seolah-olah itu
minimum.

### Dependensi Android

| Dependensi | Sebelum | Sesudah |
|---|---|---|
| BouncyCastle (bcprov + bcpkix) | 1.80 | 1.87 |
| OkHttp | 4.12.0 | 5.5.1 |
| core-ktx | 1.16.0 | 1.19.1 |
| activity-compose | 1.10.1 | 1.13.0 |
| lifecycle | 2.9.0 | 2.11.1 |
| Compose BOM | 2025.05.01 | 2026.12.00 |
| kotlinx-coroutines | 1.10.2 | 1.11.0 |
| org.json (tes) | 20240303 | 20260814 |

**BouncyCastle adalah satu-satunya temuan keamanan.** 1.80 berada di rentang
CVE-2026-8763 (critical, bypass name constraints) dan CVE-2026-13506 (high).
Keduanya diperbaiki di 1.85. Jar 1.85+ membawa `META-INF/LICENSE.md`,
`NOTICE.md`, dan salinan HTML di setiap artefak, sehingga bertabrakan saat
merge; karena itu keempat berkas di-exclude dari packaging.

**OkHttp 5 tidak butuh perubahan kode.** Override `Dns` masih kompilasi dan
`response.body` tetap nullable. OkHttp 5 menambahkan Happy Eyeballs, yang
relevan untuk rilis ini karena WARP punya endpoint IPv4 dan IPv6.

### Rust

| Crate | Sebelum | Sesudah |
|---|---|---|
| jni | 0.21.1 | 0.22.4 |
| anyhow | 1.0.104 | 1.0.105 |
| cc | 1.11.3 | 1.13.0 |
| memchr | 2.8.3 | 2.8.4 |
| libc | 0.2.189 | 0.2.189 (dibatasi) |

`jni` 0.22 breaking: `JNIEnv` tidak lagi FFI-safe dan diganti `EnvUnowned` pada
argumen native method; akses string dan array pindah ke tipe referensinya
(`JString::try_to_string`, `JByteArray::len/get_region`,
`JLongArray::new/set_region`). Ketujuh entry point sekarang membuka frame
dengan `with_env` dan menutupnya dengan `ThrowRuntimeExAndDefault`. Nama simbol
yang diekspor tidak berubah, jadi sisi Java tidak disentuh.

`libc` tidak bisa naik ke 0.2.190+ karena `clang-sys`, yang ditarik
`boring-sys` untuk bindgen, membatasi `<0.2.190`. Ini batas nyata, bukan
kelalaian.

## Verifikasi

- `cargo test --target x86_64-unknown-linux-gnu`: 30 lolos.
- `:app:testDebugUnitTest`: 79 lolos.
- `:app:lintDebug`: 0 error, 12 warning (semuanya sudah ada sebelumnya:
  `UseKtx`, `DataExtractionRules`, `NewerVersionAvailable`, dan dua pemakaian
  `Configuration.screenHeightDp`).
- Emulator, APK release bertanda tangan: MASQUE handshake, ping 0% loss
  (38 ms rata-rata), STATS 16 elemen terbaca. WireGuard handshake setelah
  fallback port, ping 0% loss (24 ms rata-rata). Keduanya membuktikan binding
  JNI 0.22 masih benar; `NativeCore.isRunning`, `lastError`, dan `stats` ikut
  terpanggil lewat layar.
- APK 1.0.34 final (versionCode 44) diuji ulang di emulator: MASQUE handshake,
  ping 5/5 0% loss (8 ms rata-rata), `dropped=0`, `deferred=0`, dan
  `dumpsys package` membaca `versionName=1.0.34`. Sertifikat penanda tangan
  tetap `0fa1eb30…c411d5`.

## Catatan

- Satu peringatan deprecation Gradle 9.8.1 tersisa:
  `Configuration.setVisible(boolean)`. Tumpukan panggilannya ada di
  `com.android.build.gradle.internal.plugins.BasePlugin`, yaitu kode AGP
  sendiri, bukan skrip build Lintas.
- APK 1.0.34 berukuran 67,0 MB, naik 7 MB dari 59,9 MB di 1.0.33. Kenaikan itu
  dari kode, bukan dari jar BouncyCastle (yang justru mengecil 8,3 → 7,1 MB):
  Compose bertambah 19 605 → 22 845 kelas dan BouncyCastle 6 071 → 7 486
  karena Compose BOM 2026.12 dan bcprov 1.87. Tidak ada kelas duplikat; 36 464
  definisi kelas di 1.0.34 semuanya unik.
- `SHA256SUMS` ikut dirapikan: nama berkasnya dulu campur antara polos dan
  berprefiks `dist/`, dan baris `1.0.26` memuat hash yang salah. Keduanya
  diperbaiki; sekarang seluruh 29 APK lokal lolos `sha256sum -c`.
- Emulator dan APK uji sudah dimatikan/dihapus setelah verifikasi.
