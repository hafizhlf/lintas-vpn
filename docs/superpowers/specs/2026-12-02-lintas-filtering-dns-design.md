# Lintas — DNS penyaring (pemblokiran iklan/pelacak)

Tanggal: 2026-12-02, diperbarui 2026-12-03 (set primary/secondary + IPv6)
Status: diimplementasikan
Target rilis: 1.0.21, diperluas pada 1.0.25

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

## Kenapa satu resolver butuh empat alamat

Android menanyakan server DNS yang terdaftar **secara berurutan**: server
berikutnya baru dicoba ketika yang sekarang gagal. Pengukuran pada emulator
menunjukkan akibatnya saat hanya satu alamat terdaftar:

- Resolver publik sesekali membuang kueri UDP. Tanpa alamat kedua tidak ada
  yang menggantikan, jadi aplikasi menunggu sampai timeout resolver.
- Contoh terukur, AdGuard `94.140.14.14` lewat tunnel MASQUE: p50 19 ms tetapi
  p90 2595 ms, dan sebagian kueri timeout penuh. Quad9 pada kondisi yang sama:
  p90 52 ms.

Karena itu tiap resolver didaftarkan dengan **primary, secondary, IPv4 dan
IPv6**. Ini juga yang membuat dukungan IPv6 utuh: aplikasi yang hanya punya
alamat IPv6 tidak perlu diterjemahkan ke IPv4, dan kueri DNS-nya tetap
mencapai resolver lewat keluarga alamat yang sama dengan tunnel.

## Batasan yang diterima

- **Private DNS ketat mengalahkan setting ini.** Sejak Android 10, bila
  `private_dns_mode = hostname`, Android memakai DoT langsung ke host itu dan
  mengabaikan `addDnsServer()` milik VPN. Setting ini hanya berlaku saat
  Private DNS `opportunistic` atau `off`. UI memperingatkan benturan ini,
  bukan membiarkannya jadi teka-teki.
- **Hanya resolver publik.** Alamat privat, loopback, dan link-local dikirim ke
  dalam WARP dan tidak akan pernah terjawab, jadi Pi-hole atau AdGuard Home di
  jaringan rumah tidak bisa dipakai. Alamat seperti itu ditolak saat validasi,
  termasuk IPv6 `::1`, `fe80::/10`, `fc00::/7`, dan `ff00::/8`.
- **Bukan pemblokir di perangkat.** Lintas tidak memfilter jawaban DNS sendiri;
  penyaringan sepenuhnya milik resolver yang dipilih.

## Keputusan yang sudah diambil

- **Bentuk setting: preset + isian bebas.** Chip preset untuk Cloudflare,
  Cloudflare Family, AdGuard, dan Quad9, ditambah kolom isian untuk alamat lain
  seperti NextDNS. Memilih chip mengisi keempat alamat sekaligus; kolom isian
  menerima beberapa alamat sekaligus, dipisah koma atau spasi.
- **Alamat tiap preset** (semuanya terverifikasi menjawab di emulator):

  | Preset | Primary | Secondary | IPv6 primary | IPv6 secondary |
  |---|---|---|---|---|
  | Cloudflare | 1.1.1.1 | 1.0.0.1 | 2606:4700:4700::1111 | 2606:4700:4700::1001 |
  | Cloudflare Family | 1.1.1.3 | 1.0.0.3 | 2606:4700:4700::1113 | 2606:4700:4700::1003 |
  | AdGuard | 94.140.14.14 | 94.140.15.15 | 2a10:50c0::ad1:ff | 2a10:50c0::ad2:ff |
  | Quad9 | 9.9.9.9 | 149.112.112.112 | 2620:fe::fe | 2620:fe::9 |

- **Default tetap Cloudflare**, jadi perilaku pengguna yang tidak menyentuh
  setting ini tidak berubah.
- **Berlaku untuk koneksi berikutnya**, sama seperti pengaturan Protokol.
  Mengubah DNS saat tunnel hidup tidak memutus tunnel.
- **Entri IPv6 hanya didaftarkan bila tunnel punya IPv6.** Kalau identitas
  WARP tidak membawa alamat IPv6, server IPv6 dilewati supaya tidak menjadi
  percobaan yang pasti gagal.
- **Uji koneksi memakai resolver yang benar-benar terdaftar**, bukan
  `1.1.1.1` tetap. Sebelumnya hasil uji bisa "OK" sementara resolver pilihan
  pengguna yang bermasalah. Alamat yang diuji dicatat di log dan ditampilkan
  di UI.
- **Validasi menolak** teks yang bukan alamat IP, serta alamat privat,
  loopback, link-local, multicast, dan IPv4 `0.`, `10.`, `172.16`–`172.31`,
  `192.168.`, `127.`, `169.254.`, `>=224`.
- **Selalu ada jalan pulih.** Dialog menyediakan pilihan kembali ke default,
  karena alamat yang salah ketik membuat semua nama gagal resolve.
- **Nilai dari versi lama tetap terbaca.** Versi 1.0.21–1.0.24 menyimpan satu
  alamat IPv4. Nilai itu dibaca sebagai satu alamat, bukan dibuang.

## Non-goals

- DoH atau DoT di dalam aplikasi.
- Filtering, blocklist, atau cache DNS di perangkat.
- DNS per aplikasi.
- Mengubah Private DNS sistem atau memintanya lewat `WRITE_SECURE_SETTINGS`.
- Resolver yang dijangkau lewat jaringan lokal (Pi-hole, AdGuard Home).
- Menambah dependensi baru; semua dikerjakan dengan API Android yang sudah ada.

## Bagian yang dibangun

1. **`VpnPreferences`** — kunci berisi daftar alamat sebagai teks, dengan
   pembaca/penulis. Nilai tidak valid yang tersimpan (misalnya dari versi lama
   atau data rusak) jatuh kembali ke default saat dibaca.
2. **`DnsResolver` (murni Kotlin)** — preset dengan empat alamat, validasi
   IPv4 dan IPv6, serta fungsi yang menghasilkan daftar server untuk `Builder`.
   Fungsi murni supaya bisa diuji tanpa perangkat.
3. **`establishTun`** — mendaftarkan seluruh alamat dari `DnsResolver`, IPv6
   hanya bila tunnel punya IPv6.
4. **UI Dokumen** — baris "DNS" membuka dialog berisi chip preset, kolom
   isian, jumlah alamat terdaftar, tombol Simpan, dan tombol kembali ke
   default. Peringatan ditampilkan bila Private DNS ketat aktif.
5. **Log diagnostik** — mencatat seluruh alamat yang terdaftar saat TUN dibuat,
   dan alamat yang diuji saat uji koneksi.

## Uji

- Validasi: IPv4 dan IPv6 publik diterima; teks, hostname, alamat privat,
  loopback, link-local, ULA, dan multicast ditolak.
- Preset: tiap preset punya dua alamat IPv4 dan dua IPv6, dan teks setting
  hasilnya terbaca kembali menjadi daftar yang sama.
- Pembacaan preferensi: nilai kosong, rusak, atau tidak valid jatuh ke default;
  satu alamat dari versi lama tetap dipertahankan.
- Daftar server DNS: tanpa IPv6 hanya alamat IPv4; dengan IPv6 seluruh empat
  alamat.
- Emulator: `dumpsys connectivity` menunjukkan keempat alamat AdGuard
  terdaftar pada jaringan VPN. Dengan `94.140.14.14` diblokir `iptables`,
  resolusi sistem tetap berhasil lewat `94.140.15.15` dan kedua alamat IPv6.
