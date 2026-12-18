# Analisis Gangguan DNS dan Usulan Cache DNS dengan Caffeine

Dokumen ini merangkum pembahasan tentang gangguan DNS yang dialami aplikasi, menilai apakah Caffeine bisa menjadi solusinya, lalu menawarkan alternatif yang lebih tepat. Urutannya dibuat bertahap supaya kita sepakat dulu soal masalahnya sebelum masuk ke solusi.

---

## 1. Permasalahan yang dialami tim aplikasi

Berikut rangkuman masalah sesuai yang disampaikan tim aplikasi dalam presentasi mereka.

**Kondisi saat ini**
Sebagian besar aplikasi bergantung pada DNS server untuk menerjemahkan nama domain menjadi alamat IP server tujuan.

**Kekhawatiran**
Kalau DNS server mengalami gangguan, aplikasi tidak bisa mendapatkan alamat IP, atau mendapatkannya terlambat sehingga request ikut gagal.

**Dua jenis kegagalan yang disebutkan**
- **Hard failure.** DNS primary mati. Aplikasi mengirim permintaan ke server pertama, gagal, lalu pindah ke server kedua dan ketiga.
- **Grey failure.** DNS server masih menerima permintaan, tetapi sangat lambat memprosesnya, misalnya karena CPU-nya sudah mencapai 99%.

**Usulan dari tim aplikasi**
Aplikasi perlu bertanggung jawab atas ketahanannya sendiri (client-side resiliency). Salah satu idenya adalah menyimpan hasil DNS (hostname ke IP) di dalam aplikasi menggunakan Caffeine.

### Pertanyaan konfirmasi untuk tim aplikasi

Sebelum masuk ke solusi, kita perlu memastikan masalahnya memang seperti di atas. Pertanyaan berikut membantu mempersempit sumber masalah.

1. Error apa persisnya yang muncul di aplikasi? Apakah `UnknownHostException`, timeout saat resolve, connect timeout, atau connection reset? Apakah ada contoh log beserta waktunya?
2. Seberapa sering dan kapan terjadinya? Hanya di jam sibuk, atau acak?
3. Saat bermasalah, berapa lama proses resolve-nya? Apakah sering berkisar di 5 atau 10 detik?
4. Apakah DNS primary pernah benar-benar mati, atau yang lebih sering terjadi adalah lambat?
5. Aplikasinya berjalan di VM, Kubernetes, atau keduanya? Seperti apa isi `/etc/resolv.conf` di VM aplikasi?
6. Apakah domain yang di-resolve dilayani oleh GSLB? Berapa TTL yang diberikan GSLB?
7. Versi JDK dan HTTP client apa yang dipakai? Apakah ada aplikasi yang mengubah `networkaddress.cache.ttl` atau `sun.net.inetaddr.ttl`, misalnya diset ke 0?
8. Apakah ada data monitoring dari sisi DNS server, seperti CPU, jumlah query per detik, dan jumlah jawaban SERVFAIL?
9. Di contoh hard failure, "connection reset" itu muncul di mana? Ini perlu diperjelas karena DNS umumnya berjalan di atas UDP yang tidak mengenal connection reset. Bisa jadi itu error HTTP di aplikasi yang muncul sebagai akibat lanjutan.

---

## 2. Penjelasan: bagaimana DNS bekerja di lingkungan kita

### Alurnya

```
Aplikasi di VM
  → resolver bawaan OS di VM (JVM juga memakai jalur ini)
    → DNS forwarder: primary, lalu second, lalu third
      → GSLB (yang memberi jawaban akhir berupa IP)
```

Setiap panah di atas bisa menjadi titik gagal. Masalahnya, dari sisi aplikasi gejalanya hampir selalu terlihat sama, yaitu gagal resolve atau timeout. Karena itu, langkah terpenting adalah mencari tahu di panah mana masalah sebenarnya terjadi.

### Beberapa fakta yang perlu dipahami bersama

1. **DNS hanya dipakai saat membuka koneksi baru.** Koneksi yang sudah terbuka dan dipakai ulang lewat connection pool tidak melakukan lookup lagi. Jadi gangguan DNS hanya berdampak pada koneksi baru.
2. **JVM sudah punya cache DNS bawaan.** Secara default, hasil yang berhasil disimpan sekitar 30 detik dan hasil yang gagal disimpan 10 detik. Artinya aplikasi Java tidak bertanya ke DNS di setiap request.
3. **Resolver Linux selalu mulai dari server pertama.** Server kedua dan ketiga baru dipakai kalau server pertama tidak menjawab. Akibatnya, dalam kondisi normal hampir semua beban jatuh ke primary.
4. **Kalau server tidak menjawab, resolver menunggu dulu.** Waktu tunggu default-nya 5 detik sebelum pindah ke server berikutnya. Penalti ini berulang di setiap lookup selama primary bermasalah.
5. **GSLB memakai TTL pendek.** Tujuannya supaya perpindahan (failover) antar lokasi cepat terasa. Konsekuensinya, cache di semua lapisan cepat basi dan DNS harus sering bertanya ulang ke GSLB.
6. **Satu lookup biasanya berisi dua pertanyaan.** Aplikasi menanyakan A (IPv4) dan AAAA (IPv6) sekaligus, sehingga beban query ke DNS bisa dua kali lipat dari yang dibayangkan.

---

## 3. Kenapa Caffeine tidak menjawab masalah ini

### Caffeine tidak mempercepat apa pun

Caffeine adalah cache di memori aplikasi. Saat datanya ada di cache, hasilnya sama cepat dengan cache bawaan JVM. Saat datanya belum ada atau sudah basi, aplikasi tetap harus bertanya ke DNS yang sama lambatnya. Satu-satunya perbedaan adalah data bisa disimpan lebih lama, padahal hal itu bisa dicapai cukup dengan mengubah konfigurasi JVM.

### Caffeine tidak menyentuh sumber masalah

Masalah yang digambarkan di presentasi ada di lapisan DNS, yaitu server yang mati atau kewalahan. Caffeine hanya menutupi gejala di satu aplikasi, sementara DNS-nya tetap bermasalah. Selain itu, ada beberapa celah yang tidak bisa ditutup Caffeine.

- **Aplikasi restart atau instance baru.** Cache di memori ikut hilang, sehingga instance baru tetap gagal saat DNS bermasalah. Padahal restart dan scale-out justru sering terjadi saat ada gangguan.
- **Klien lain di aplikasi yang sama.** Koneksi ke database, Kafka, Redis, atau SDK lain melakukan lookup DNS sendiri dan tidak otomatis lewat Caffeine.
- **Hard failure.** Saat Caffeine perlu memperbarui datanya, ia tetap lewat resolver yang sama dan tetap menunggu primary yang mati sebelum pindah ke server berikutnya.

### Caffeine bisa memperburuk keadaan

Ada beberapa kondisi di mana Caffeine justru menimbulkan masalah baru.

1. **Masa simpan dibuat panjang "supaya aman".** Ketika GSLB memindahkan trafik ke lokasi lain, aplikasi masih memegang IP lama dan tetap mencoba konek ke sana. Hasilnya connect timeout atau connection refused, yaitu gejala yang justru ingin dihindari. Caffeine juga tidak bisa membaca TTL dari GSLB, jadi masa simpannya selalu berupa tebakan.
2. **Proses lookup yang menahan thread.** Saat DNS lambat, thread yang menunggu hasil Caffeine ikut tertahan 5 sampai 10 detik. Di aplikasi berbasis thread pool, ini bisa menghabiskan thread. Di aplikasi reactive (WebFlux), kalau terjadi di event loop, semua request yang ditangani event loop tersebut ikut berhenti.
3. **Konek langsung ke IP.** Kalau implementasinya mengambil IP dari Caffeine lalu menembak IP tersebut secara langsung, verifikasi sertifikat TLS (SNI dan hostname) serta header Host bisa rusak.
4. **Cache bertumpuk.** Caffeine di atas cache JVM di atas cache DNS server membuat data bisa basi lebih lama dari yang disadari.
5. **Masalah DNS jadi tidak terlihat.** Gangguan tertutup oleh cache sampai batasnya habis, lalu semua aplikasi gagal bersamaan. Ditambah lagi, setiap tim akan membuat versinya sendiri sehingga perilakunya tidak seragam.

### Pengakuan yang jujur

Caffeine yang dirancang dengan benar (diperbarui di background dan punya batas data basi) tidak akan memperburuk keadaan. Namun hasilnya hanya mengulang fitur yang sudah tersedia, yaitu:

- di JDK 21 ke atas lewat `networkaddress.cache.stale.ttl`, tanpa perlu menulis kode
- di resolver lokal atau DNS server lewat fitur serve-stale (RFC 8767)

Pengecualiannya adalah aplikasi yang memakai WebClient/Reactor Netty. Resolver Netty tidak lewat cache JVM, dan sejauh ini belum ditemukan fitur serve-stale bawaan di sana. Untuk kasus ini, kode custom di aplikasi bisa dipertimbangkan sebagai lapisan terakhir, dan Caffeine wajar dipakai sebagai komponennya.

**Kesimpulannya, Caffeine bukan kunci penyelesaian masalah ini. Sumber masalahnya ada di lapisan DNS, jadi perbaikannya juga perlu dilakukan di sana.**

---

## 4. Suspect: di mana kemungkinan masalahnya

Tanpa data, kita belum bisa memastikan. Namun dari gejala yang diceritakan, ada empat dugaan yang paling masuk akal.

### Suspect 1: Beban menumpuk di DNS primary

Karena resolver selalu mulai dari server pertama, primary menanggung hampir seluruh beban, sementara second dan third nyaris menganggur. Ini cocok dengan cerita CPU primary yang mencapai 99%. Saat primary akhirnya tumbang, setiap lookup menunggu 5 detik sebelum pindah, lalu seluruh beban berpindah ke second sekaligus. Kalau second tidak siap menampung, ia ikut kewalahan, sehingga efeknya seperti domino.

### Suspect 2: Forwarder lambat karena menunggu GSLB

TTL GSLB yang pendek membuat forwarder harus sering bertanya ulang ke GSLB. Kalau GSLB sedikit lambat, query yang menunggu menumpuk di forwarder. Kebanyakan DNS server punya batas jumlah query yang boleh menggantung (di BIND namanya `recursive-clients`), dan begitu batas itu penuh, sebagian query mulai dibuang tanpa jawaban. Masalah ini bisa makin berat kalau GSLB tidak menjawab pertanyaan AAAA dengan rapi, karena pertanyaan tersebut terus diteruskan atau menggantung sampai timeout.

### Suspect 3: Gangguan jaringan

Contohnya paket UDP hilang di firewall, atau jawaban DNS berukuran besar yang perlu dikirim lewat TCP port 53 padahal TCP-nya diblok. Kemungkinannya lebih kecil, tetapi tetap perlu dipastikan.

### Suspect 4: Kontribusi dari sisi aplikasi

Aplikasi kemungkinan besar bukan sumber utama, tetapi bisa ikut memperberat. Yang paling perlu dicek adalah apakah ada aplikasi yang mematikan cache DNS JVM (`networkaddress.cache.ttl=0`) supaya perpindahan GSLB cepat terasa. Kalau ada, apalagi tanpa connection pooling, setiap koneksi baru akan menjadi satu query DNS dan beban ke forwarder bisa berlipat-lipat. Pengecekan ini penting supaya kesimpulan "bukan dari aplikasi" punya dasar yang kuat.

### Cara membuktikan suspect

Setiap suspect meninggalkan jejak yang berbeda, sehingga kita tidak perlu menebak.

| Jejak yang terlihat | Arti |
|---|---|
| Waktu resolve sering di sekitar 5 atau 10 detik, lalu berhasil | Ada server yang tidak menjawab dan resolver pindah ke server berikutnya (Suspect 1 atau 3) |
| Jawaban cepat tetapi isinya SERVFAIL | Forwarder hidup tetapi gagal mendapat jawaban dari GSLB (Suspect 2) |
| Hanya pertanyaan AAAA yang lambat atau gagal | Cara GSLB menangani IPv6 bermasalah (Suspect 2) |
| Gagal hanya di jam sibuk | Kapasitas forwarder tidak cukup (Suspect 1 atau 2) |
| Jumlah query dari satu aplikasi jauh lebih tinggi dari yang lain | Cache JVM dimatikan atau koneksi tidak dipakai ulang (Suspect 4) |

Tes sederhana yang bisa langsung dijalankan:

```bash
# Dari VM aplikasi: bandingkan ketiga DNS (perhatikan "Query time" dan "status")
dig @<ip-primary> app.domain.com
dig @<ip-second>  app.domain.com
dig @<ip-third>   app.domain.com
dig AAAA @<ip-primary> app.domain.com

# Dari server DNS: tanya GSLB secara langsung
dig @<ip-gslb> app.domain.com
```

Kalau dari VM ke forwarder lambat tetapi dari forwarder ke GSLB cepat, masalahnya ada di forwarder atau jaringan VM. Kalau keduanya lambat, masalahnya ada di GSLB.

Ada dua sumber data lain yang sangat membantu. Pertama, `tcpdump` port 53 di VM aplikasi untuk melihat query mana yang tidak dijawab. Kedua, grafik CPU, jumlah query, dan SERVFAIL di DNS server yang disejajarkan dengan waktu error di aplikasi.

---

## 5. Solusi berdasarkan suspect

### Untuk Suspect 1 (beban di primary)

- **Sebar beban dan percepat perpindahan server.** Ubah `/etc/resolv.conf` di VM menjadi `options timeout:2 attempts:2 rotate`. Opsi `rotate` membuat beban terbagi ke ketiga server, sedangkan timeout yang sedikit lebih pendek membuat perpindahan ke server yang sehat lebih cepat.
- **Pasang resolver lokal di setiap VM**, misalnya unbound. Resolver ini menyimpan cache untuk semua proses di VM dan mengingat server mana yang lambat atau mati, sehingga penalti 5 detik tidak terus berulang. Ia juga bisa diatur untuk tetap memberi jawaban terakhir saat semua DNS bermasalah (serve-expired). Hasil inilah yang sebenarnya ingin dicapai dengan Caffeine, tetapi berlaku untuk seluruh VM dan tanpa mengubah kode aplikasi.
- **Perkuat DNS server-nya**, misalnya dengan menambah kapasitas atau memasang load balancer dengan health check di depannya.

### Untuk Suspect 2 (forwarder menunggu GSLB)

- **Aktifkan serve-stale di forwarder.** TTL tetap pendek saat kondisi normal, tetapi saat GSLB tidak menjawab, forwarder tetap memberikan jawaban terakhir yang diketahuinya.
- **Perbaiki cara GSLB menjawab AAAA**, supaya pertanyaan IPv6 mendapat jawaban kosong yang rapi dan bisa di-cache.
- **Kurangi pertanyaan AAAA dari aplikasi Java** dengan `-Djava.net.preferIPv4Stack=true`, asalkan lingkungan memang tidak memakai IPv6. Query dari aplikasi Java bisa berkurang kira-kira separuhnya.
- **Diskusikan TTL dengan pemilik GSLB.** TTL yang sedikit lebih panjang mengurangi beban, tetapi failover juga sedikit melambat. Ini trade-off yang perlu disepakati bersama.
- **Pasang monitoring** untuk latency, jumlah query, dan SERVFAIL di forwarder.

### Untuk Suspect 3 (jaringan)

- Pastikan TCP port 53 terbuka di firewall, bukan hanya UDP.
- Periksa apakah ada paket UDP yang hilang di jalur VM ke forwarder maupun forwarder ke GSLB.

### Untuk Suspect 4 (sisi aplikasi)

- Pastikan cache DNS JVM tidak dimatikan.
- Aktifkan data basi sebagai cadangan di JDK 21 ke atas. Konfigurasinya ditaruh di file security, bukan sebagai `-D` biasa.

  ```properties
  # dimuat lewat -Djava.security.properties=/app/dns.security
  networkaddress.cache.ttl=30
  networkaddress.cache.stale.ttl=3600
  ```

  Dengan setting ini, ketika DNS gagal, JVM tetap memakai IP terakhir yang diketahui sampai batas 1 jam. Hanya satu thread per hostname yang mencoba memperbarui dan menunggu jawaban DNS, sedangkan thread lain langsung memakai data lama.
- Pastikan HTTP client dipakai ulang (singleton) dan memakai connection pool, sehingga lookup DNS hanya terjadi saat membuka koneksi baru.
- Terapkan pola resiliency umum, yaitu timeout yang jelas, retry dengan jeda bertahap dan acak (hanya untuk request yang aman diulang), serta circuit breaker.

### Urutan pengerjaan yang disarankan

1. Konfirmasi masalah ke tim aplikasi dan kumpulkan data (Bagian 1 dan Bagian 4).
2. Ambil langkah cepat yang murah, yaitu `rotate` dan timeout di resolv.conf, pengecekan cache JVM, dan aktivasi `stale.ttl`.
3. Perbaiki sisi DNS sesuai suspect yang terbukti, misalnya kapasitas, serve-stale, jawaban AAAA, dan firewall.
4. Pasang resolver lokal di VM sebagai perlindungan jangka menengah.

---

## 6. Tanggapan atas usulan lain

### 6.1 "Cukup menaikkan timeout di DNS"

Ada tiga hal berbeda yang sering disebut "timeout", dan efeknya tidak sama.

**Timeout di sisi VM (resolv.conf, default 5 detik)**
Kalau dinaikkan, aplikasi justru menunggu lebih lama sebelum pindah ke DNS berikutnya. Server yang sedang kewalahan tidak menjadi lebih cepat hanya karena ditunggu lebih lama, malah query yang menggantung semakin banyak. Arah yang lebih tepat biasanya kebalikannya, yaitu sedikit diperpendek (misalnya 2 detik) dan ditambah `rotate`. Namun jangan sampai lebih pendek dari waktu jawab normal, karena retry yang berlebihan juga menambah beban.

**Timeout forwarder saat menunggu GSLB**
Ini satu-satunya timeout yang mungkin masuk akal untuk dinaikkan, yaitu jika data menunjukkan GSLB sebenarnya menjawab tetapi sedikit melewati batas waktu forwarder sehingga forwarder keburu menyerah. Meski begitu, langkah ini hanya mengobati gejala, dan pertanyaan berikutnya tetap sama, yaitu kenapa GSLB lambat.

**TTL, yang kadang ikut disebut timeout**
Menaikkan TTL di GSLB memang cara paling ampuh untuk mengurangi beban, karena forwarder jadi lebih jarang bertanya. Tetapi failover GSLB ikut melambat. Jalan tengahnya adalah serve-stale di forwarder, sehingga TTL tetap pendek saat normal tetapi forwarder tetap bisa menjawab ketika GSLB bermasalah.

**Kesimpulan:** usulan ini bisa tepat kalau yang dimaksud adalah timeout forwarder ke GSLB atau TTL, dengan catatan di atas. Kalau yang dimaksud adalah timeout di sisi VM, kemungkinan besar justru memperburuk keadaan.

### 6.2 "Pakai service mesh supaya tidak perlu DNS lagi"

**Apa yang benar dari usulan ini**
Di dalam service mesh, daftar alamat tujuan antar service dikirim oleh control plane langsung ke sidecar di setiap instance, bukan didapat dari DNS. Sidecar juga tetap bisa bekerja dengan data terakhir saat control plane sedang bermasalah. Jadi untuk komunikasi antar service yang sama-sama berada di dalam mesh, ketergantungan pada DNS memang bisa berkurang banyak.

**Apa yang perlu diluruskan**

1. **DNS tidak hilang sepenuhnya.** Aplikasi umumnya tetap melakukan lookup nama sebelum membuka koneksi, kecuali fitur DNS proxy di sidecar diaktifkan (di Istio namanya DNS proxying). Tujuan di luar mesh, seperti database, layanan eksternal, atau sistem yang belum masuk mesh, tetap di-resolve lewat DNS. Bedanya hanya pelakunya pindah dari aplikasi ke sidecar.
2. **Aplikasi kita berjalan di VM.** Sebagian besar service mesh paling matang di Kubernetes. Dukungan untuk VM memang ada (misalnya di Istio dan Consul), tetapi pemasangan dan operasionalnya jauh lebih rumit.
3. **Peran GSLB perlu dipikirkan ulang.** Kalau GSLB dipakai untuk failover antar data center, fungsi itu harus diambil alih oleh mesh (misalnya lewat multi-cluster dan locality failover). Ini perubahan arsitektur yang besar.
4. **Ada biaya baru.** Setiap instance membutuhkan sidecar yang memakan CPU dan memori serta menambah sedikit latency di setiap hop. Control plane juga menjadi komponen kritis baru. Belum lagi pengelolaan sertifikat mTLS, upgrade rutin, dan kebutuhan skill tim.
5. **Waktunya berbeda jauh.** Adopsi mesh di skala production yang besar butuh hitungan bulan, sedangkan perbaikan DNS bisa dikerjakan dalam hitungan hari sampai minggu.

**Kesimpulan:** service mesh layak dipertimbangkan sebagai keputusan arsitektur jangka panjang, terutama kalau organisasi juga membutuhkan manfaat lainnya seperti mTLS, pengaturan trafik, observability, atau canary release. Namun mesh sebaiknya tidak dijadikan jawaban untuk masalah DNS ini. Skala production yang besar justru menjadi alasan untuk membereskan fondasi DNS lebih dulu, karena semua sistem, termasuk mesh nantinya, tetap bergantung pada DNS untuk banyak hal.

---

## 7. Ringkasan key point

1. Masalah yang dihadapi tim aplikasi nyata, tetapi sumbernya kemungkinan besar ada di lapisan DNS (forwarder, GSLB, atau jaringan), bukan di aplikasi.
2. DNS hanya dipakai saat membuka koneksi baru, dan JVM sudah punya cache bawaan. Aplikasi tidak bertanya ke DNS di setiap request.
3. Caffeine tidak menyelesaikan masalah ini. Ia hanya menutupi gejala di satu aplikasi, tidak menolong instance baru maupun klien lain, dan bisa memperburuk keadaan kalau implementasinya kurang tepat.
4. Suspect utama adalah beban yang menumpuk di DNS primary, forwarder yang menunggu GSLB, dan gangguan jaringan. Kontribusi aplikasi tetap perlu dicek supaya kesimpulannya kuat.
5. Setiap suspect bisa dibuktikan dengan data sederhana seperti `dig`, `tcpdump`, dan monitoring DNS server.
6. Solusi yang tepat ada di lapisan DNS (rotate, resolver lokal, serve-stale, kapasitas, perbaikan AAAA) ditambah konfigurasi JVM (`stale.ttl`), bukan Caffeine.
7. Menaikkan timeout di sisi VM cenderung memperburuk. Yang mungkin membantu adalah timeout forwarder ke GSLB atau TTL, dengan trade-off yang perlu disepakati.
8. Service mesh adalah keputusan arsitektur jangka panjang, bukan perbaikan cepat untuk masalah DNS. Fondasi DNS tetap perlu dibereskan lebih dulu.

---

## Referensi

- [JDK-8306653: Reuse stale data to improve DNS resolver resiliency](https://bugs.openjdk.org/browse/JDK-8306653)
- [Implementasi `networkaddress.cache.stale.ttl` di OpenJDK (PR 13285)](https://github.com/openjdk/jdk/pull/13285)
- [RFC 8767: Serving Stale Data to Improve DNS Resiliency](https://www.rfc-editor.org/rfc/rfc8767.html)
- [Unbound: Serve Stale](https://unbound.docs.nlnetlabs.nl/en/latest/topics/core/serve-stale.html)
