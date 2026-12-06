# Lintas — MASQUE: BBR2 dan pacing

Tanggal: 2026-12-06
Status: diimplementasikan; diverifikasi di emulator
Target rilis: 1.0.27 (versionCode 37)

## Masalah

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
