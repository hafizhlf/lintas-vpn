# Lintas — Pinning di callback TLS, multi-pin, dan tuning QUIC

Tanggal: 2026-12-08
Status: diimplementasikan; diverifikasi di emulator (positif dan negatif)
Target rilis: 1.0.33 (versionCode 43)

## Latar belakang

Perbandingan dengan Aether (`CluvexStudio/Aether`), klien WARP userspace yang
memakai quiche juga, menunjukkan tiga perbedaan pada lapisan MASQUE/QUIC:

1. Verifikasi sertifikat mereka berjalan **di dalam handshake** lewat
   `set_custom_verify_callback`, bukan setelahnya.
2. Mereka mem-pin **tiga** kunci, bukan satu.
3. Mereka memakai `max_idle_timeout` 120 s dan antrean DATAGRAM yang jauh lebih
   dalam.

## Perubahan

### 1. Verifikasi pindah ke callback TLS

Sebelumnya: `verify_peer(false)`, handshake selesai, lalu sertifikat peer
diperiksa dan koneksi di-`bail!` bila salah.

Sekarang: `boring::ssl::SslContextBuilder::set_custom_verify_callback` dipasang
sebelum `quiche::Config::with_boring_ssl_ctx_builder`. Callback menghitung
SHA-256 dari SubjectPublicKeyInfo sertifikat dan mencocokkannya dengan pin
**selama handshake**. Kunci yang salah menggagalkan handshake TLS; tidak ada
trafik aplikasi yang sempat diantrekan.

Konsekuensi yang perlu diketahui: pinning butuh dependensi `boring` langsung
(quiche tidak me-re-export). Versi harus sama dengan milik quiche (5.6.x),
karena `with_boring_ssl_ctx_builder` menerima tipe dari crate yang sama.

### 2. Tiga pin

Gateway yang sama menyajikan kunci berbeda. Satu pin berarti koneksi yang sah
bisa ditolak saat Cloudflare memutar kunci. Yang dipasang:

| Pin | Keterangan |
|---|---|
| `61kbNqsmumF+mDcZGMELzerjdC2252VD+UvlJNzh1VU=` | kunci yang disajikan endpoint saat diukur |
| `Kji2myVmlsCaEfvxR0/jkCNjY7qwDdnCl7LkZJty1y4=` | kunci kedua yang disajikan gateway yang sama |
| `P7sddFLTKziB60tdSEIUQbW52PUhWVlDzVMtUCZzsEA=` | `cloudflareaccess.com`, Google Trust Services WE1 |

Nilai ini dicocokkan dengan pin set yang dikirim Aether, dan pin pertama
diverifikasi langsung terhadap sertifikat endpoint.

Pin bisa diganti per koneksi dengan 64 karakter hex. `none` memilih verifikasi
rantai terhadap CA store platform.

### 3. `max_idle_timeout` 30 s → 120 s

Menyamakan dengan Aether. Idle timeout lebih panjang berarti koneksi tidak
dibangun ulang setelah jeda pemakaian.

### 4. Antrean DATAGRAM 64 → 1024

`enable_dgram(true, 1000, 1024)`.

Aether meneruskan 65 536 ke quiche, tetapi angka itu **tidak pernah tercapai**:
channel internalnya dibatasi `sysprofile::channel_capacity()` — 128 pada
perangkat kelas bawah, 512 menengah, 1024 pada high-end. Jadi 1024 adalah
kedalaman efektif tertinggi yang benar-benar mereka pakai. 65 536 hanya plafon.

## Pengukuran

Emulator x86_64, MASQUE, satu sesi, ping 1.1.1.1 lewat tunnel.

| Antrean | min | rata-rata | max |
|---|---|---|---|
| 64 | 4,4 ms | 54,7 ms | 114 ms |
| **1024 (dipakai)** | **8 ms** | **26–42 ms** | **94–116 ms** |
| 65 536 | 42,7 ms | 2086 ms | 4128 ms |

Pada 1024, dengan unduhan 60 MB berjalan bersamaan: ping 5–126 ms,
`dropped=0`, `deferred=0`, `cwnd` 78 KB. Throughput unduh ±540 Mbps, unggah
±14 Mbps pada jalur emulator bersih.

Catatan metodologi: satu pengukuran awal 1024 sempat menunjukkan rata-rata
1376 ms. Itu transien tepat setelah handshake, bukan keadaan tunak; empat
pengukuran berikutnya pada sesi yang sama memberi 26–42 ms. Angka transien
tidak dipakai.

## Verifikasi fungsional

- **Positif:** handshake MASQUE berhasil dengan tiga pin, tunnel membawa trafik
  (`ping`: 0% loss), STATS normal.
- **Negatif:** dengan pin pertama diubah menjadi nol, log mencatat
  `pinned key mismatch, got 61kbNqsmumF+…` dan handshake gagal
  (`QUIC closed during handshake`) — bukan koneksi yang sempat terbentuk lalu
  ditolak.
- 30 tes Rust, 79 tes Kotlin, lint bersih.

## Risiko yang diterima

Antrean 1024 tetap lebih dalam daripada 64, dan pada 1.0.22 kedalaman serupa
pernah menghasilkan latensi beberapa detik di perangkat nyata. Di emulator
1024 terukur aman, tetapi emulator tidak menegakkan MTU dan RTT-nya jauh lebih
rendah daripada jaringan seluler. Bila latensi terasa kembali di perangkat,
turunkan `DGRAM_QUEUE_LEN` ke 128–256 sebelum mencurigai hal lain.
