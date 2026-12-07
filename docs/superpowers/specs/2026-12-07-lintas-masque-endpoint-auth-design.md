# Lintas — Autentikasi endpoint MASQUE

Tanggal: 2026-12-07
Status: diimplementasikan; diverifikasi di emulator (positif dan negatif)
Target rilis: 1.0.31 (versionCode 41)

## Masalah

Klien MASQUE memanggil `verify_peer(false)` — sama seperti contoh resmi quiche,
yang memberi peringatan eksplisit agar tidak dipakai di produksi. Sebagai
gantinya ada "pinning", tetapi nilai yang diberikan bukan kunci sertifikat:

- `WarpApiClient.enrollMasque` mengisi `masqueEndpointPublicKeyPem` dari
  `config.peers[0].public_key`, yaitu **kunci publik WireGuard 32 byte**.
- Sisi native membandingkannya dengan `cert.tbs_certificate.subject_pki.raw`,
  yang panjangnya ratusan byte. Perbandingan itu **tidak pernah bisa cocok**,
  sehingga kalau pin diisi, koneksi akan gagal; kalau kosong, tidak ada
  verifikasi sama sekali.

Akibatnya tunnel MASQUE tidak pernah mengautentikasi endpoint. Risikonya bukan
teoretis: tanpa pin, siapa pun yang bisa mencegat UDP/443 dapat menyamar sebagai
endpoint.

## Yang ditemukan saat memperbaiki

1. **Sertifikat endpoint self-signed.** `CN=masque.cloudflareclient.com`,
   issuer `C=US, O=Cloudflare, Inc., CN=2024-02-27 Self-Signed Root`. Jadi
   verifikasi terhadap CA publik **tidak akan pernah berhasil**; satu-satunya
   skema yang benar adalah pinning.
2. **SNI salah.** Klien mengirim `consumer-masque.cloudflareclient.com`,
   sedangkan sertifikat diterbitkan untuk `masque.cloudflareclient.com`.
   Pinning kunci saja tidak cukup: kalau nama tidak cocok, pin bisa
   "melindungi" kunci yang bukan milik host yang dimaksud.
3. **CA store Android tidak ada di path OpenSSL.** `/etc/ssl/certs` tidak ada;
   root ada di `/system/etc/security/cacerts` (PEM bernama hash). Ini penting
   hanya untuk jalur verifikasi rantai, yang sekarang menjadi opsi eksplisit.

## Skema yang dipakai

Pin **SPKI**: SHA-256 dari `SubjectPublicKeyInfo` sertifikat endpoint, base64.

```
MASQUE_ENDPOINT_PIN = "61kbNqsmumF+mDcZGMELzerjdC2252VD+UvlJNzh1VU="
MASQUE_ENDPOINT_NAME = "masque.cloudflareclient.com"
```

Alasan pin SPKI, bukan sertifikat utuh: Cloudflare dapat memperbarui sertifikat
selama kuncinya sama tanpa membuat klien menolak koneksi.

Alur:

1. `verify_peer(false)` tetap dipakai saat pin aktif — bukan karena verifikasi
   dimatikan, tetapi karena quiche tidak boleh mencoba membangun rantai ke root
   publik untuk sertifikat self-signed; kalau dipaksa, handshake gagal sebelum
   pin sempat dibandingkan.
2. Setelah handshake, SHA-256 SPKI sertifikat peer dibandingkan dengan pin.
   Beda satu bit berarti `bail!`, dan tunnel tidak pernah dipakai.
3. Pin dapat diubah per koneksi (argumen `endpointPublicKeyPem`) untuk rotasi
   tanpa membangun ulang aplikasi. Nilai khusus `none` memilih verifikasi rantai
   terhadap CA store platform, untuk keadaan endpoint pindah ke CA publik.

## Verifikasi

- **Positif:** handshake MASQUE berhasil dengan pin bawaan, tunnel membawa
  trafik (`ping 1.1.1.1`: 3/3, 0% loss).
- **Negatif:** dengan pin diubah ke nol semua, koneksi **ditolak** dan log
  mencatat digest sebenarnya:
  `pin mismatch (expected AAAA…, got 61kbNqsmumF+mDcZGMELzerjdC2252VD+UvlJNzh1VU=)`.
  Digest yang dilaporkan endpoint sama persis dengan pin yang dikirim, jadi
  nilainya benar dan pengecekannya benar-benar berjalan.
- 28 tes Rust, termasuk: pin bawaan adalah digest 32 byte; PEM sertifikat
  ditolak sebagai pin; digest pendek ditolak; `none` memilih verifikasi rantai;
  SNI sama dengan nama di sertifikat.

## Catatan operasional

Pin ini akan kedaluwarsa bila Cloudflare mengganti **kunci** endpoint. Gejalanya
jelas di log: `MASQUE endpoint key pin mismatch`, lengkap dengan nilai baru yang
diharapkan. Untuk memperbarui tanpa rilis, isi `endpointPublicKeyPem` saat
memanggil `NativeCore.startMasque`. Kalau nanti Cloudflare beralih ke sertifikat
dari CA publik, set nilainya ke `none` agar verifikasi rantai dipakai.
