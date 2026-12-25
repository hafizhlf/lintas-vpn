# Lintas — MASQUE: BBR2 dan pacing

Tanggal: 2026-12-06, diperbarui 2026-12-07 (deteksi loss dengan jitter)
Status: **dibatalkan untuk BBR2.** MASQUE sekarang memakai CUBIC
(`CONGESTION_CONTROL` di `core/src/masque.rs`); perbaikan loss threshold tetap
dipertahankan.
Target rilis asli: 1.0.27 (versionCode 37), 1.0.28 (38), 1.0.29 (39)

## Masalah ketiga: "1.0.25 terasa paling lancar" (1.0.30)

Pengguna melaporkan 1.0.25 adalah versi terakhir yang terasa sangat lancar, dan
1.0.26–1.0.29 tidak menyamainya. Karena 1.0.25 adalah versi terakhir sebelum
semua perubahan MASQUE, ini kemungkinan besar regresi.

**Cara menguji:** 1.0.25 di-build dari tag-nya (versionCode dinaikkan agar bisa
dipasang bergantian) lalu diukur bergantian dengan build baru di emulator yang
sama, di dua jalur: bersih, dan 150 ms ± 20 ms.

| Jalur | 1.0.25 | 1.0.30 |
|---|---|---|
| Bersih, unduh 12 MB | 207–394 Mbps | 275–334 Mbps |
| Bersih, unggah 8 MB | 9 Mbps | 20 Mbps |
| Jitter, unduh 12 MB | 87–126 Mbps | 92–104 Mbps |
| Jitter, unggah 8 MB | 3 Mbps | 3 Mbps |

Unduh setara. Unggah di jalur bersih dua kali lebih cepat. Unggah di jalur
jitter sama-sama 3 Mbps.

**Dua perubahan yang diambil:**

1. **Kembali ke CUBIC** untuk jalur MASQUE, karena itu yang dipakai 1.0.25.
   BBR2 di quiche masih eksperimental. Diagnostik pada 1.0.29 menemukan bahwa
   penyebab unggah lambat adalah *ambang loss*, bukan algoritmanya — dengan
   ambang dilebarkan, CUBIC mencapai angka yang sama. Relaksasi ambang tetap
   dipertahankan.
2. **Guard DNS per paket.** Sejak 1.0.26 jalur MASQUE mengambil mutex cache dan
   mem-parse DNS untuk **setiap paket di kedua arah** di thread transport,
   sementara WireGuard selalu punya guard murah (`is_dns_query`). Ini regresi
   nyata: transfer besar membayar lock + parse per paket. Sekarang hanya
   perbandingan port.

**Batas kejujuran:** unggah di jalur jitter emulator tetap 3 Mbps, dan WireGuard
juga 2–3 Mbps di jalur yang sama, jadi emulator membatasi unggah di sana untuk
transport apa pun. Manfaat relaksasi loss dari 1.0.29 **belum terbukti** di sini
dan masih perlu konfirmasi di jaringan seluler nyata.

## Masalah kedua: unggah lambat di jaringan seluler (1.0.29)

Laporan pengguna: di jaringan seluler, unggah lewat MASQUE bisa turun sampai
1 Mbps sementara WireGuard di jaringan yang sama normal.

**Berhasil direproduksi.** Dengan emulator diberi jaringan menyerupai seluler
(20 Mbps, RTT 150 ms, jitter ±20 ms, tanpa loss) hasil unggah 12 MB:

| Build | Throughput | cwnd |
|---|---|---|
| 1.0.28 | 1 Mbps (80 s) | 37 KB |
| 1.0.29 | 4–13 Mbps (7,6–21 s) | 765 KB |
| WireGuard, jalur sama | 19 Mbps | — |

**Penyebabnya jitter, bukan loss.** Pengukuran berpasangan memisahkannya:

| Jalur | Loss terdeteksi | Throughput |
|---|---|---|
| delay 150 ms, tanpa jitter | 5 | 9 Mbps |
| delay 150 ms + jitter 20 ms | 1 115 | 2–4 Mbps |

Dengan delay yang sama persis, hanya jitter yang mengubah hasil. Deteksi loss
quiche memakai ambang 9/8 RTT; pada RTT 150 ms itu berarti paket yang datang
lebih dari ~19 ms terlambat dianggap hilang. Jitter ±20 ms melewati ambang itu
hampir setiap round, sehingga paket yang hanya terlambat dinyatakan loss, window
dipotong, dan data yang sebenarnya sudah tiba dikirim ulang. WireGuard tidak
punya deteksi loss di jalur luar, jadi tidak terpengaruh.

**Perbaikannya** `set_enable_relaxed_loss_threshold(true)`: ambang loss
dilonggarkan 1/8 RTT, sehingga paket yang terlambat tidak lagi dianggap hilang.
Loss terdeteksi turun dari 1 115 ke 97–421 dan cwnd tumbuh dari 37 KB ke 765 KB.

**Yang tidak berpengaruh** (sudah diuji): mengganti BBR2 ke CUBIC (tetap 4 Mbps),
memperdalam antrean DATAGRAM ke 1000 frame (justru 0 Mbps), dan mematikan pacing
(8 Mbps, sama saja). Semuanya dicoba sebelum penyebab sebenarnya ditemukan.

## Masalah pertama: ekor latensi saat mengunduh (1.0.27)

Laporan pengguna: halaman yang sama terasa lebih lancar lewat WireGuard daripada
MASQUE. Beberapa gambar butuh beberapa detik untuk muncul, sementara gambar lain
di halaman yang sama langsung tampil. Throughput total bukan masalahnya — angka
unduhan kedua transport setara.

## Kenapa MASQUE bisa lebih tidak stabil

WireGuard tidak punya lapisan kongesti di luar: paket IP langsung masuk socket,
dan setiap koneksi TCP di dalam tunnel mengatur dirinya sendiri. Kalau satu paket
hilang di jalur luar, hanya koneksi yang terkena yang memperlambat diri.

MASQUE menumpang satu koneksi QUIC, dan **seluruh** trafik perangkat berbagi satu
congestion window. Dengan CUBIC, satu paket hilang acak di jalur luar memotong
window itu, dan semua aliran melambat bersamaan. Lebih buruk lagi, paket IP di
dalam tunnel dikirim sebagai QUIC DATAGRAM yang **tidak di-retransmit**: QUIC
hanya mencatat loss dan memotong cwnd, lalu pemulihan diserahkan ke TCP di dalam
yang baru sadar setelah RTO. Satu paket hilang dihukum dua kali.

Antrean DATAGRAM juga berperan. Batasnya 64 frame (±82 KB), lebih dalam daripada
window yang biasanya berjalan (30–68 KB pada pengukuran emulator). Permintaan
kecil yang datang saat unduhan berjalan mengantre di belakang lebih dari satu
window data curah, lalu muncul beberapa RTT kemudian. Itulah bentuk gejalanya:
sebagian gambar langsung, sebagian tertahan beberapa detik.

## Yang diubah

1. **Congestion control CUBIC → BBR2** (`CONGESTION_CONTROL = "bbr2"`). BBR2
   mengikuti bandwidth dan RTT, bukan loss, sehingga satu paket hilang acak
   tidak memotong window seluruh tunnel.
2. **Loop menghormati jadwal pacing quiche.** BBR2 mem-pace setiap paket.
   Tanpa menghormati `send_info.at`, controller tetap membatasi laju tetapi
   aplikasi menyemburkan paket ke socket sekaligus, dan keuntungannya hilang.
   `flush()` berhenti saat quiche bilang paket berikutnya belum boleh keluar,
   lalu `poll()` tidur sampai waktu itu — ACK tetap terbaca selama menunggu.
3. **Timeout `poll()` dibulatkan ke atas.** `as_millis()` memotong pecahan,
   sehingga tunggu 0,7 ms menjadi timeout 0 dan loop berputar tanpa tidur.
   `poll_timeout()` membulatkan ke atas; ini juga dipakai `wait_any` dan
   `wait_readable`.

Yang **tidak** diubah: kedalaman antrean DATAGRAM tetap 64 frame. Lihat bagian
eksperimen di bawah.

## Antrean penuh saat mengunggah

1.0.27 memperbaiki arah unduh, tetapi arah unggah punya masalah sendiri yang
baru terlihat saat diukur: ketika antrean DATAGRAM penuh, loop hanya menunggu
2 ms lalu mencoba lagi. Pada unggahan 40 MB tercatat **8 191 deferral**, dan
karena setiap deferral menunggu sampai 2 ms, sekitar 16 dari 20 detik unggahan
habis untuk tidur — sementara ACK yang akan mengosongkan antrean justru
menunggu di buffer socket tanpa dibaca.

Perbaikannya: saat antrean penuh, loop sekarang **membaca socket** (dan mengirim
paket yang sudah dilepas pacer) alih-alih tidur buta. Deferral pada unggahan yang
sama turun dari 8 191 ke 1 284.

Perlu dicatat: penurunan deferral itu **tidak** otomatis menaikkan throughput di
emulator, karena emulator sendiri membatasi unggahan sekitar 16–24 Mbps untuk
semua jalur. WireGuard juga mentok di angka yang sama, jadi angka itu tidak bisa
dipakai untuk membandingkan transport.

## Yang belum terbukti

Laporan "unggah MASQUE jauh di bawah WireGuard" **tidak berhasil direproduksi**
di emulator: pada kondisi bersih keduanya 16–24 Mbps, dan pada jalur yang dibuat
lossy (1% loss, 60 ms) keduanya turun ke sekitar 1 Mbps — penurunan itu berasal
dari TCP di dalam tunnel, bukan dari transport. Probe sementara pada loop
menunjukkan pacer tidak pernah menahan paket (`gap=None`), cwnd sehat (51–62 KB),
dan antrean wajar selama unggahan.

Artinya penyebabnya kemungkinan ada di jalur nyata (ISP, rute ke endpoint
MASQUE, atau perilaku jaringan seluler), bukan di loop. Untuk memastikannya
diperlukan log `STATS` dari perangkat saat unggahan lambat terjadi.

## Eksperimen yang gagal (jangan diulang)

Gagasan awalnya membatasi antrean berdasarkan congestion window yang hidup
(berhenti membaca TUN ketika antrean ≥ cwnd), supaya permintaan kecil tidak
mengantre lebih dari satu round trip. Hasil pengukuran justru jauh lebih buruk:

| | cwnd | TTFB unduhan 40–60 MB |
|---|---|---|
| Antrean dibatasi cwnd | 13 500 B (10 paket, tidak pernah tumbuh) | 4,6–8,9 s |
| Batas 64 frame (dipakai) | 27 814 B | 160 ms |

Sebabnya: berhenti membaca TUN pada satu window membuat BBR2 melihat pengiriman
sebagai *app-limited* di setiap round, sehingga estimasi bandwidth-nya tidak
pernah naik dan window tertahan di nilai awal 10 paket. Antrean 64 frame ternyata
tidak pernah menjadi bottleneck karena pacer mengosongkannya secepat paket
dilepas. Batas berbasis cwnd dibuang.

## Cara verifikasi

Semua pengukuran di emulator x86_64, MASQUE, kondisi jaringan sama, memakai
helper Java (`app_process`) agar tidak bergantung pada `curl` yang tidak ada.

**Waktu tunggu permintaan kecil (15 KB) saat unduhan 80 MB berjalan** — ini yang
paling dekat dengan keluhan "sebagian gambar butuh beberapa detik":

| Build | p50 | p90 | max |
|---|---|---|---|
| 1.0.26 (CUBIC) | 170 ms | 1448 ms | 7471 ms |
| 1.0.26 (CUBIC), run 2 | 248 ms | 2655 ms | 6150 ms |
| 1.0.27 (BBR2) | 353 ms | 685 ms | 1151 ms |
| 1.0.27 (BBR2), run 2 | 218 ms | 487 ms | 779 ms |

Ekor distribusinya yang berubah: p90 turun 2–5x, max turun 5–8x. p50 tidak stabil
antar-run (noise emulator) dan bukan yang dikeluhkan.

**Throughput dan latensi dasar**, 3 × 60 MB berurutan:

| Build | TTFB | Throughput |
|---|---|---|
| 1.0.26 (CUBIC) | 195–5262 ms | 8–12 kbps (satuan helper; relatif) |
| 1.0.27 (BBR2) | 213–331 ms | 13–15 |

Throughput tidak turun; TTFB lebih konsisten.

**CPU idle** (penting, karena pacing bisa berubah menjadi spin): 2% dari satu
core pada kedua build, diukur dari `/proc/<pid>/stat` selama 20 detik.

## Risiko yang diterima

- **BBR2 lebih agresif.** `lost` di log memang lebih tinggi (381–406 vs 220–253
  pada unduhan yang sama). Itu konsekuensi memiliki lebih banyak paket di udara,
  bukan tanda jalur rusak; throughput dan latensi membaik.
- **Pacing bergantung pada `poll()`.** Resolusi `poll()` adalah milidetik, jadi
  jendela burst (`PACING_WINDOW = 5 ms`, atau `max_release_into_future()` quiche
  yang 1/8 RTT dibatasi 1–5 ms) sengaja lebih longgar dari interval satu paket.
  Menunggu lebih ketat akan membatasi throughput.
- **Hanya MASQUE.** WireGuard tidak memakai QUIC dan tidak terpengaruh.
