# Lintas — Cache DNS di dalam tunnel

Tanggal: 2026-12-06
Status: diimplementasikan
Target rilis: 1.0.26 (versionCode 36)

## Tujuan

Nama yang sudah pernah dibuka kembali instan, termasuk ketika resolver pilihan
pengguna sedang lambat. Cache ini sengaja **tidak** mengubah TTL dan tidak
memfilter; ia hanya menjawab lebih awal dan menyegarkan lebih awal.

## Kenapa cache pasif tidak cukup

Android sudah punya cache resolver di `netd`, per jaringan, dan cache itu
kedaluwarsa pada TTL yang sama dengan jawaban resolver. Kueri baru sampai ke
tunnel hanya ketika entri `netd` sudah hilang. Karena itu cache pasif di aplikasi
hampir tidak pernah menjawab apa pun — ia kalah balapan dengan `netd`.

Yang masuk akal adalah cache **hangat**: menyimpan jawaban, lalu menyegarkan
nama sebelum TTL-nya habis. Saat `netd` bertanya lagi setelah entrinya
kedaluwarsa, jawaban sudah tersedia di cache Lintas.

## Batasan yang diterima

- **Lookup pertama tetap lambat.** Cache tidak mempercepat nama yang belum
  pernah dilihat; itu murni latensi resolver.
- **Hanya UDP port 53 ke resolver terdaftar.** TCP, DoT (Private DNS ketat), dan
  alamat lain diteruskan apa adanya.
- **Jawaban negatif tidak di-cache.** NXDOMAIN dan jawaban kosong diteruskan
  dan tidak disimpan; menyajikan NXDOMAIN basi lebih buruk daripada satu lookup.
- **TTL tidak diperpanjang.** Entri mati tepat saat TTL aslinya habis. Nama yang
  disegarkan mendapat TTL baru dari resolver.
- **Hanya jawaban lengkap.** Jawaban terpotong (TC), SERVFAIL, REFUSED, dan
  fragmen IP dilewati.
- **Tidak ada cache untuk DNS-over-TCP**, karena jalur itu tidak diurai.

## Keputusan yang sudah diambil

- **Default nonaktif.** `netd` sudah melakukan caching, dan fitur ini menambah
  kueri latar belakang. Pengguna menyalakannya di Dokumen → Preferensi.
- **Berlaku untuk koneksi berikutnya**, sama seperti Protokol dan DNS. Cache
  hidup di dalam thread transport, jadi toggle tidak memutus tunnel yang sedang
  berjalan.
- **Ditaruh di Rust, bukan Kotlin.** Jalur paket ada di `core/`, sehingga cache
  bisa menjawab tanpa menyeberang JNI dan tanpa menyentuh thread transport.
- **Satu implementasi untuk dua transport.** WireGuard dan MASQUE memanggil
  `DnsCache` yang sama pada jalur masuk dan keluar masing-masing.
- **Kunci cache**: nama (case-folded) + QTYPE + QCLASS + bit DNSSEC-OK. Bit DO
  ikut karena resolver hanya menyertakan RRSIG ketika bit itu diset; jawaban
  polos tidak boleh dipakai untuk klien yang memvalidasi.
- **Penyegaran bergiliran antar alamat resolver**, supaya primary yang diblokir
  atau sedang lambat tidak menghentikan semua penyegaran sementara kueri nyata
  sudah jatuh ke secondary.
- **Port sumber penyegaran di bawah rentang ephemeral kernel** (20000–29999),
  plus ID kueri yang dicocokkan, supaya balasan milik aplikasi tidak pernah
  tertukar dengan balasan penyegaran.
- **Batas ukuran**: 256 entri, entri dengan sisa TTL terkecil dibuang lebih
  dulu. Penyegaran dibatasi 4 per detik dan 16 kueri tertunda; kueri yang tidak
  dijawab dalam 10 detik melepas slotnya.

## Cara kerjanya

1. **Keluar (TUN → tunnel).** Paket UDP/53 menuju resolver terdaftar diurai. Bila
   ada entri segar, jawaban dibangun ulang dengan ID kueri aplikasi, bagian
   pertanyaan disalin persis, dan setiap TTL dikurangi waktu di cache. Jawaban
   ditulis langsung ke TUN; paket tidak pernah keluar dari perangkat.
2. **Masuk (tunnel → TUN).** Setiap jawaban dari resolver dipelajari, lalu tetap
   diteruskan ke aplikasi. Pengecualian: balasan untuk kueri penyegaran sendiri
   (port dan ID cocok) dikonsumsi, tidak diteruskan.
3. **Penyegaran.** Tiap detik, entri yang sisa TTL-nya di bawah `TTL/4`
   (dibatasi 5–30 detik) dikirimi kueri baru lewat tunnel. Jawaban yang datang
   menggantikan entri lama.

Semua jalur gagal-terbuka: apa pun yang tidak bisa diurai diteruskan seperti
sebelum fitur ini ada.

## Bagian yang dibangun

1. **`core/src/dns.rs`** — parser DNS/EDNS minimal, cache, penyegaran, dan
   pembangun paket IPv4/IPv6 dengan checksum UDP. Murni Rust, diuji tanpa
   perangkat.
2. **`core/src/lib.rs`, `core/src/masque.rs`** — cache dipanggil pada jalur baca
   TUN dan jalur terima paket, di kedua transport.
3. **`NativeCore`** — `startWireGuard` dan `startMasque` menerima daftar
   resolver, alamat tunnel, dan flag aktif.
4. **`VpnPreferences`** — `loadDnsCache` / `saveDnsCache`, default `false`.
5. **Dokumen** — baris "Cache DNS" dengan status dan penjelasan singkat.
6. **Log** — STATS menambahkan `dnsHits=`, `dnsEntries=`, `dnsRefresh=`.

## Uji

- Unit Rust: hit mengembalikan ID kueri baru dengan TTL yang menyusut; entri
  kedaluwarsa tidak disajikan; kueri ke resolver lain dan port lain dilewati;
  jawaban negatif tidak disimpan; siklus penyegaran penuh (kirim, pelajari,
  sajikan); IPv6; paket rusak; checksum IPv4/UDP valid; bit DNSSEC-OK memisahkan
  entri; cache nonaktif tidak melakukan apa pun.
- Emulator: dengan cache aktif dan resolver kustom, `dnscachetest` mengembalikan
  0 ms untuk kueri ulang dan STATS menunjukkan `dnsHits` naik tepat sebanyak
  kueri yang dijawab cache. Untuk record ber-TTL 60 detik, penyegaran terjadi di
  detik ke-40 dan ke-50, dan pada detik ke-80 (20 detik setelah kedaluwarsa)
  semua kueri tetap 0 ms.
