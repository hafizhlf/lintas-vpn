# Lintas — DNS penyaring (pemblokiran iklan/pelacak)

Tanggal: 2026-12-02
Status: disetujui, siap diimplementasikan
Target rilis: 1.0.21 (versionCode 31)

## Tujuan

Pengguna bisa memakai resolver DNS pihak ketiga yang memblokir iklan dan
pelacak, tanpa mengorbankan tunnel WARP. Kueri tetap keluar lewat tunnel dan
tetap terenkripsi; yang berubah hanya alamat DNS yang Lintas serahkan ke
Android lewat `addDnsServer()`.

## Kenapa cara ini, bukan DoH/DoT

WARP adalah full tunnel: seluruh lalu lintas, termasuk DNS, sudah melewati
terowongan. Jadi DNS sudah tidak terlihat oleh Wi-Fi publik maupun ISP.
Masalah pengguna bukan privasi kueri, melainkan **penyaringan isi**, dan itu
cukup diselesaikan dengan mengganti resolver. Membangun proxy DoH/DoT di dalam
tunnel menambah puluhan jam kerja, sertifikat, cache, dan latensi kueri
pertama, tanpa manfaat tambahan untuk kebutuhan ini.

## Batasan yang diterima

- **Private DNS ketat mengalahkan setting ini.** Sejak Android 10, bila
  `private_dns_mode = hostname`, Android memakai DoT langsung ke host itu dan
  mengabaikan `addDnsServer()` milik VPN. Setting ini hanya berlaku saat
  Private DNS `opportunistic` atau `off`. UI harus memperingatkan benturan ini,
  bukan membiarkannya jadi teka-teki.
- **Hanya resolver publik.** Alamat privat, loopback, dan link-local dikirim ke
  dalam WARP dan tidak akan pernah terjawab, jadi Pi-hole atau AdGuard Home di
  jaringan rumah tidak bisa dipakai. Alamat seperti itu ditolak saat validasi.
- **Hanya IPv4.** Resolver dipilih sebagai satu alamat IPv4.
- **Bukan pemblokir di perangkat.** Lintas tidak memfilter jawaban DNS sendiri;
  penyaringan sepenuhnya milik resolver yang dipilih.

## Keputusan yang sudah diambil

- **Bentuk setting: preset + isian bebas.** Chip preset untuk Cloudflare
  (`1.1.1.1`), Cloudflare Family (`1.1.1.3`), AdGuard (`94.140.14.14`), dan
  Quad9 (`9.9.9.9`), ditambah kolom isian untuk alamat lain seperti NextDNS.
  Preset hanya label; semuanya alamat IPv4 biasa.
- **Default tetap `1.1.1.1`**, jadi perilaku pengguna yang tidak menyentuh
  setting ini tidak berubah.
- **Berlaku untuk koneksi berikutnya**, sama seperti pengaturan Protokol.
  Mengubah DNS saat tunnel hidup tidak memutus tunnel.
- **Entri DNS IPv6 tidak didaftarkan saat DNS kustom dipakai.** Sebelumnya,
  bila IPv6 tersedia, Lintas juga mendaftarkan `2606:4700:4700::1111`. Kalau
  dibiarkan, sebagian kueri akan lewat Cloudflare tanpa filter dan diam-diam
  melewati resolver pilihan pengguna.
- **Uji koneksi tetap memakai `1.1.1.1`.** Tujuannya mengukur kesehatan WARP,
  bukan DNS pilihan pengguna, sehingga hasilnya tidak berubah hanya karena
  resolver pilihan memblokir sesuatu.
- **Validasi menolak** yang bukan IPv4 serta alamat privat/loopback/link-local
  (`10.`, `172.16`–`172.31`, `192.168.`, `127.`, `169.254.`).
- **Selalu ada jalan pulih.** Dialog menyediakan pilihan kembali ke default,
  karena alamat yang salah ketik membuat semua nama gagal resolve.

## Non-goals

- DoH atau DoT di dalam aplikasi.
- Filtering, blocklist, atau cache DNS di perangkat.
- DNS per aplikasi.
- Mengubah Private DNS sistem atau memintanya lewat `WRITE_SECURE_SETTINGS`.
- Resolver yang dijangkau lewat jaringan lokal (Pi-hole, AdGuard Home).
- Menambah dependensi baru; semua dikerjakan dengan API Android yang sudah ada.

## Bagian yang dibangun

1. **`VpnPreferences`** — kunci baru berisi alamat IPv4 sebagai teks, dengan
   pembaca/penulis. Nilai tidak valid yang tersimpan (misalnya dari versi lama
   atau data rusak) jatuh kembali ke default saat dibaca.
2. **`DnsResolver` (baru, murni Kotlin)** — daftar preset, validasi alamat, dan
   fungsi yang menghasilkan daftar server DNS untuk `Builder`. Fungsi murni
   supaya bisa diuji tanpa perangkat.
3. **`establishTun`** — memakai daftar dari `DnsResolver`, bukan alamat tetap.
   Entri IPv6 hanya didaftarkan bila DNS kustom tidak dipakai.
4. **UI Dokumen** — baris "DNS" di bagian yang sama dengan Split tunnel,
   membuka dialog berisi chip preset, kolom isian, tombol Simpan, dan tombol
   kembali ke default. Peringatan ditampilkan bila Private DNS ketat aktif.
5. **Log diagnostik** — mencatat resolver yang dipakai saat TUN dibuat, supaya
   keluhan "DNS tidak menyaring" bisa diperiksa dari log.

## Uji

- Validasi alamat: IPv4 sah diterima; teks, IPv6, dan alamat privat ditolak.
- Pembacaan preferensi: nilai kosong, rusak, atau tidak valid jatuh ke default.
- Daftar server DNS: tanpa IPv6 hanya satu entri; dengan IPv6 dan DNS default
  dua entri; dengan DNS kustom hanya entri IPv4 kustom.
