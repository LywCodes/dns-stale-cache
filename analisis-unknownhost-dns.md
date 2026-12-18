# Analisis `UnknownHostException` pada Aplikasi Spring MVC dan WebFlux

*Di mana sumber masalahnya, kenapa Caffeine bukan solusinya, dan apa yang sebaiknya dilakukan*

> Catatan: bagian root cause di dokumen ini adalah dugaan kuat yang disusun dari cara kerja DNS dan gejala yang dilaporkan. Dugaan ini perlu dikonfirmasi dengan data (lihat bagian 4.3) sebelum dijadikan kesimpulan final.

---

## Ringkasan

- Dua aplikasi dengan resolver yang berbeda total mengalami error yang sama, yaitu `UnknownHostException`. Spring MVC memakai resolver JVM dan OS, sedangkan Spring WebFlux memakai resolver milik Netty. Bagian yang dipakai bersama oleh keduanya hanya konfigurasi DNS di VM, server DNS, GSLB, dan jaringan di antaranya. Ini petunjuk kuat bahwa sumber masalahnya ada di lapisan DNS, bukan di aplikasi.
- Aplikasi WebFlux sudah bekerja secara async, tetapi tetap gagal. Artinya membuat lookup menjadi async tidak menyelesaikan masalah, karena async hanya mengubah cara thread menunggu dan tidak membuat DNS menjawab.
- Usulan Caffeine (pakai IP lama sambil refresh di background) adalah konsep serve-stale yang sah, tetapi sifatnya mitigasi gejala. Ia tidak memperbaiki DNS, tidak melindungi instance baru maupun komponen lain, dan bisa mengirim traffic ke IP yang salah saat GSLB sedang memindahkan traffic.
- Perbaikan utama ada di infrastruktur DNS, yaitu kapasitas dan konfigurasi forwarder, cara VM memilih server DNS, serta TTL dan health di GSLB. Serve-stale sebaiknya dipasang di lapisan DNS, bukan di setiap aplikasi.
- Service mesh layak dipertimbangkan sebagai arsitektur jangka panjang karena manfaatnya lebih luas dari sekadar DNS, tetapi bukan solusi cepat untuk masalah ini dan tidak menghilangkan DNS sepenuhnya.

---

## 1. Masalah yang Dihadapi

### 1.1 Kondisi saat ini

Ada dua aplikasi production yang berjalan di VM. Aplikasi pertama memakai Spring MVC, sedangkan aplikasi kedua memakai Spring WebFlux di atas Reactor Netty. Keduanya secara berkala gagal memanggil service lain dengan error `java.net.UnknownHostException`, yang artinya aplikasi gagal mengubah hostname menjadi IP address.

Karena error ini muncul di dalam aplikasi, tim aplikasi menyimpulkan bahwa aplikasinya kurang resilient dan perlu diakali dari sisi kode.

### 1.2 Topologi resolve DNS

```
 Aplikasi (MVC / WebFlux)
        |
        |  1. butuh IP untuk "service-x.domain"
        v
 Resolver di VM  (membaca /etc/resolv.conf)
        |
        |  2. kirim query DNS (UDP port 53)
        v
 +----------------+   +----------------+   +----------------+
 |  DNS primary   |   |  DNS second    |   |  DNS third     |
 |  (forwarder)   |   |  (forwarder)   |   |  (forwarder)   |
 +----------------+   +----------------+   +----------------+
        |                    |                    |
        +--------------------+--------------------+
                             |
                             |  3. forwarder bertanya ke GSLB
                             v
                     +-----------------+
                     |      GSLB       |  memilih IP yang sehat
                     | (authoritative) |  dan memberi TTL pendek
                     +-----------------+
```

Jawaban kembali lewat jalur yang sama. GSLB menjawab ke forwarder, forwarder menjawab ke resolver di VM, lalu resolver menyerahkan IP ke aplikasi.

Ada satu hal penting dari topologi ini. Tiga server DNS itu memberi redundansi di lapisan forwarder, tetapi ketiganya bertanya ke GSLB yang sama. Kalau yang bermasalah adalah GSLB atau jalur ke GSLB, ketiga forwarder akan gagal bersamaan.

### 1.3 Gejala menurut tim aplikasi

Tim aplikasi menggambarkan dua jenis gangguan.

- **Hard failure.** DNS primary mati sehingga aplikasi harus menunggu sebelum resolver pindah ke DNS second lalu third. Selama menunggu, request ikut tertahan.
- **Grey failure.** DNS tidak mati, tetapi CPU-nya mencapai 99% sehingga jawabannya lambat atau kadang tidak datang sama sekali. Jenis ini lebih sulit dideteksi karena server terlihat masih hidup.

Di PPT juga disebut ada "connection reset". DNS standar berjalan di atas UDP yang tidak punya konsep koneksi, jadi pesan itu kemungkinan berasal dari koneksi HTTP ke service tujuan atau dari query DNS lewat TCP. Ini perlu dicek dari log aslinya supaya investigasinya tidak salah arah.

### 1.4 Usulan tim aplikasi

Tim aplikasi mengusulkan async DNS lookup dengan Caffeine. Aplikasi menyimpan IP hasil lookup di cache. Saat data di cache sudah lama, aplikasi tetap memakai IP lama (stale) supaya request tidak tertahan, sementara lookup baru ke DNS dilakukan di background. Harapannya aplikasi tetap berjalan walaupun DNS sedang bermasalah.

---

## 2. Cara Kedua Aplikasi Melakukan Resolve

### 2.1 Spring MVC: lewat resolver JVM dan resolver OS

Bagian ini berlaku kalau HTTP client di aplikasi MVC memakai resolver JVM, misalnya JDK HttpClient, Apache HttpClient, atau HttpURLConnection. Alurnya seperti ini.

1. JVM mengecek cache-nya sendiri. Secara default hasil yang sukses disimpan sekitar 30 detik. Selama masih ada di cache, JVM tidak bertanya ke mana-mana.
2. Kalau sudah expired, JVM memanggil `getaddrinfo` milik glibc. Thread yang memanggil ikut menunggu sampai ada jawaban, jadi sifatnya blocking.
3. glibc mengecek `/etc/hosts`, lalu mengirim query A (IPv4) dan AAAA (IPv6) ke DNS pertama di `/etc/resolv.conf`.
4. Kalau DNS pertama tidak menjawab, glibc menunggu sampai timeout (default 5 detik) sebelum mencoba DNS berikutnya.
5. Jawaban yang didapat disimpan di cache JVM selama 30 detik. JVM tidak tahu TTL dari GSLB, sehingga angka 30 detik itu berlaku untuk semua domain.

Ada dua perilaku glibc yang sangat berpengaruh di kasus ini.

- **Selalu mulai dari DNS pertama.** Tanpa opsi `rotate`, semua query dari semua VM dikirim dulu ke DNS primary. DNS second dan third baru dipakai kalau primary gagal, sehingga beban terkumpul di primary.
- **Tidak punya ingatan.** glibc tidak mengingat bahwa primary sedang mati. Setiap lookup baru akan mencoba primary lagi dan menunggu timeout lagi.

Selain itu, JVM juga menyimpan kegagalan lookup selama 10 detik (negative cache). Jadi satu kali gagal membuat semua request ke host itu langsung gagal selama 10 detik, walaupun DNS sebenarnya sudah pulih.

### 2.2 Spring WebFlux: lewat resolver milik Netty

WebClient di atas Reactor Netty secara default tidak memakai resolver JVM maupun glibc, karena Netty punya resolver DNS sendiri (`DnsNameResolver`).

1. Netty mengecek cache-nya sendiri. Cache ini mengikuti TTL asli dari jawaban DNS. Kalau GSLB memberi TTL 5 detik, Netty juga hanya menyimpan selama 5 detik.
2. Kalau tidak ada di cache, Netty membaca daftar DNS server dari `/etc/resolv.conf`, lalu mengirim paket DNS sendiri tanpa lewat glibc.
3. Proses menunggu jawaban berjalan async sehingga event loop tidak tertahan. Tetapi request yang butuh IP itu tetap harus menunggu jawabannya.
4. Timeout per query diatur oleh Reactor Netty (setahu saya default 5 detik), bukan oleh `options timeout` di resolv.conf.
5. Secara default kegagalan tidak disimpan (negative cache 0), sehingga begitu DNS pulih request berikutnya langsung berhasil. Sisi buruknya, selama DNS bermasalah setiap request akan terus mengirim query baru.
6. Kalau gagal, Netty juga melempar `UnknownHostException` dengan pesan seperti "Failed to resolve 'host' after N queries".

Setting JVM seperti `networkaddress.cache.ttl` dan `networkaddress.cache.stale.ttl` tidak berpengaruh ke resolver Netty.

### 2.3 Perbandingan singkat

| Aspek | Spring MVC | Spring WebFlux |
|---|---|---|
| Resolver | JVM lalu glibc | Netty `DnsNameResolver` |
| Cara menunggu | Thread tertahan (blocking) | Async, tetapi request tetap menunggu |
| Lama cache sukses | 30 detik, tidak tahu TTL | Mengikuti TTL dari DNS |
| Cache kegagalan | 10 detik | Tidak disimpan |
| Timeout per query | Dari resolv.conf (default 5 detik) | Dari Reactor Netty (default 5 detik) |
| Error saat gagal | `UnknownHostException` | `UnknownHostException` |

Yang sama dari keduanya hanya daftar DNS server di resolv.conf, server DNS itu sendiri, GSLB, dan jaringan.

---

## 3. Simulasi: Apa yang Terjadi Saat DNS Bermasalah

Simulasi di bawah memakai setting default dan angka perkiraan supaya mudah dibayangkan. Angka sebenarnya bisa berbeda tergantung konfigurasi di lingkungan kalian.

### Skenario A: kondisi normal

Aplikasi MVC memanggil `service-x`. IP masih ada di cache JVM sehingga lookup selesai hampir tanpa waktu. Setiap 30 detik cache expired, glibc bertanya ke primary, primary menjawab dari cache-nya atau bertanya ke GSLB, dan semuanya selesai dalam hitungan milidetik. Aplikasi WebFlux berjalan dengan cara yang sama, hanya saja ia bertanya lebih sering kalau TTL dari GSLB lebih pendek dari 30 detik.

### Skenario B: DNS primary mati total (hard failure)

```
t=0s    cache JVM untuk service-x expired
t=0s    glibc kirim query ke primary ......... tidak ada jawaban
t=5s    timeout, glibc pindah ke second ....... dijawab
t=5s    request baru bisa lanjut
t=35s   cache expired lagi, glibc kembali mencoba primary dulu
t=40s   timeout lagi, pindah ke second ........ dijawab
```

Request tidak gagal, tetapi setiap cache miss tertahan sekitar 5 detik. Di aplikasi MVC, thread yang tertahan menumpuk. Kalau traffic tinggi, thread pool server seperti Tomcat bisa habis sehingga endpoint lain yang tidak butuh DNS pun ikut lambat. Kalau aplikasi punya batas waktu total per request yang lebih pendek dari 5 detik, request akan gagal karena timeout. Aplikasi WebFlux mengalami hal serupa, dan bisa lebih sering kalau TTL dari GSLB pendek karena cache Netty lebih cepat habis.

Delay 5 detik ini terjadi kalau server primary tidak membalas sama sekali. Kalau servernya hidup tetapi proses DNS-nya mati, server biasanya membalas dengan pesan ICMP sehingga glibc bisa langsung pindah tanpa menunggu.

Pada skenario ini `UnknownHostException` belum tentu muncul, karena second dan third masih bisa menjawab. Error itu muncul kalau semua percobaan gagal, yang membawa kita ke skenario C dan D.

### Skenario C: DNS primary kelebihan beban (grey failure)

Skenario ini yang paling mungkin terjadi dan paling berbahaya, karena membentuk lingkaran setan.

1. Primary menerima hampir semua query dari semua VM, karena glibc selalu mulai dari primary.
2. CPU primary naik sampai 99%. Sebagian query dijawab lambat, sebagian lagi dibuang.
3. Query yang dibuang membuat client menunggu timeout lalu mengulang. Aplikasi yang gagal juga sering melakukan retry di level HTTP. Setiap lookup di glibc pun mengirim dua query, yaitu A dan AAAA.
4. Semua retry itu kembali masuk ke primary terlebih dulu, sehingga bebannya makin berat.
5. Sementara itu second dan third relatif menganggur, karena hanya menerima query yang sudah gagal di primary.

Hasilnya, error muncul secara acak di banyak aplikasi pada jendela waktu yang sama, baik di MVC maupun di WebFlux. Gejala ini cocok dengan yang dilaporkan.

### Skenario D: GSLB lambat atau jalur ke GSLB bermasalah

1. Cache di forwarder untuk `service-x` habis. Karena TTL dari GSLB pendek, ini sering terjadi.
2. Ketiga forwarder bertanya ke GSLB yang sama, dan GSLB lambat menjawab.
3. Selama menunggu GSLB, forwarder menahan slot untuk query tersebut. Kalau terlalu banyak query yang menunggu, slot habis dan forwarder mulai membuang query baru atau menjawab SERVFAIL.
4. Client menerima timeout atau SERVFAIL dari ketiga forwarder sekaligus, lalu aplikasi melempar `UnknownHostException`.

Pada skenario ini menambah forwarder keempat pun tidak menolong, karena masalahnya ada di upstream yang dipakai bersama.

### Ringkasan simulasi

| Skenario | Dampak ke MVC | Dampak ke WebFlux | Muncul `UnknownHostException`? |
|---|---|---|---|
| A. Normal | Tidak ada | Tidak ada | Tidak |
| B. Primary mati | Lambat sekitar 5 detik per cache miss, risiko thread habis | Lambat, request menunggu | Jarang, kecuali second dan third ikut bermasalah |
| C. Primary overload | Lambat dan sebagian gagal | Lambat dan sebagian gagal | Ya, acak dan serentak |
| D. GSLB lambat | Gagal untuk domain yang dilayani GSLB | Gagal untuk domain yang dilayani GSLB | Ya, dari ketiga forwarder |

---

## 4. Root Cause

### 4.1 Kenapa masalahnya kemungkinan besar bukan di aplikasi

Ada tiga alasan utama.

Pertama, dua aplikasi dengan resolver yang berbeda total gagal dengan cara yang sama. Kalau sumbernya ada di aplikasi, wajar kalau gejalanya berbeda, karena kode resolve, cache, dan cara menunggunya berbeda. Bagian yang dipakai bersama hanya resolv.conf, server DNS, GSLB, dan jaringan.

Kedua, aplikasi WebFlux sudah async tetapi tetap gagal. Ini menunjukkan bahwa membuat lookup menjadi async bukan obatnya.

Ketiga, laporan CPU DNS yang mencapai 99% adalah tanda langsung bahwa server DNS sedang kewalahan.

Meski begitu, aplikasi tetap bisa ikut memperparah beban (lihat dugaan nomor 4 di bawah). Jadi kesimpulannya bukan "aplikasi tidak punya andil sama sekali", melainkan "sumber utamanya ada di lapisan DNS, sementara aplikasi mungkin ikut menambah beban".

### 4.2 Dugaan root cause, diurutkan dari yang paling mungkin

**1. Forwarder DNS kelebihan beban, dan bebannya tidak merata.**
CPU 99% sudah cukup menjelaskan grey failure. Kondisinya diperparah oleh konfigurasi klien yang selalu mengirim query ke primary terlebih dulu, sehingga satu server memikul hampir seluruh beban sementara dua server lain hampir tidak terpakai. Software DNS seperti BIND juga punya batas jumlah query rekursif yang bisa ditangani bersamaan (`recursive-clients`, default 1000). Kalau batas itu tercapai, query baru dibuang.

**2. Failover di sisi klien terlalu lambat.**
Dengan setting default glibc, setiap lookup yang mengenai server bermasalah harus menunggu sekitar 5 detik sebelum pindah ke server lain, dan ini berulang di setiap lookup karena glibc tidak punya ingatan. Ini bukan penyebab awal, tetapi memperbesar dampak dari masalah nomor 1.

**3. Ketergantungan bersama ke GSLB.**
TTL yang pendek dari GSLB membuat cache di forwarder cepat habis, sehingga forwarder lebih sering bertanya ke GSLB. Kalau GSLB lambat, forwarder menahan slot lebih lama dan ikut overload. Hal lain yang perlu dicek adalah cara GSLB menjawab query AAAA. Kalau jaringan tidak memakai IPv6 dan GSLB tidak menjawab AAAA dengan cepat, lookup bisa tertahan walaupun query A-nya sudah dijawab.

**4. Aplikasi ikut menambah beban.**
Beberapa kebiasaan di aplikasi bisa melipatgandakan jumlah query DNS.
- `networkaddress.cache.ttl=0` atau angka yang sangat kecil, yang sering dipasang dengan alasan supaya cepat mengikuti perubahan dari GSLB.
- Tidak memakai connection pooling, sehingga setiap request membuka koneksi baru dan melakukan lookup baru.
- Query AAAA yang sebenarnya tidak perlu kalau jaringan tidak memakai IPv6, sehingga jumlah query menjadi dua kali lipat.
- Retry tanpa backoff saat terjadi error, yang menambah beban tepat ketika DNS sedang kewalahan.

**5. Masalah di jaringan (perlu dicek, peluangnya lebih kecil).**
glibc mengirim query A dan AAAA secara bersamaan dari socket yang sama. Beberapa firewall atau NAT yang mencatat koneksi UDP bisa membuang salah satu paket, sehingga muncul delay 5 detik walaupun server DNS sehat. Kalau ada firewall stateful di antara VM dan DNS, kemungkinan ini perlu dicek. Paket UDP yang hilang karena jaringan padat juga bisa menimbulkan gejala serupa.

### 4.3 Cara membuktikan

**Data yang perlu diminta dari tim aplikasi**
- Pesan lengkap `UnknownHostException` beserta cause-nya dari kedua aplikasi, lengkap dengan waktu kejadian.
- Berapa lama request tertahan sebelum gagal, misalnya sekitar 5 detik, 10 detik, atau lebih.
- Isi `/etc/resolv.conf` di VM, termasuk baris `options`.
- Versi JDK serta setting `networkaddress.cache.ttl` atau `sun.net.inetaddr.ttl` kalau ada.
- Apakah HTTP client memakai connection pool dan keep-alive.

**Arti pesan error**

| Pesan atau cause | Artinya | Arah investigasi |
|---|---|---|
| MVC: "Temporary failure in name resolution" | DNS tidak menjawab atau menjawab SERVFAIL | Forwarder atau GSLB |
| MVC: "Name or service not known" atau "No address associated with hostname" | DNS menjawab, tetapi nama tidak ditemukan atau tidak punya IP | GSLB tidak memberi IP (misalnya semua anggota pool dianggap tidak sehat), atau salah nama dan konfigurasi zona |
| WebFlux: cause `DnsNameResolverTimeoutException` | Query tidak dijawab tepat waktu | Forwarder overload atau jaringan |
| WebFlux: keterangan NXDOMAIN | Nama dianggap tidak ada | Konfigurasi zona atau GSLB |

**Data yang perlu diminta dari tim DNS dan infra**
- Grafik CPU, QPS, dan latency per server DNS, termasuk apakah primary jauh lebih sibuk dari second dan third.
- Jumlah query yang dibuang, rasio SERVFAIL, dan timeout ke upstream (GSLB).
- Log yang menandakan batas query rekursif tercapai. Di BIND, pesannya mengandung kata "recursive clients".
- Daftar VM atau aplikasi yang paling banyak mengirim query (top talkers).

**Tes sederhana dari VM aplikasi**

```bash
# Bandingkan waktu jawab (lihat "Query time") dan status dari ketiga DNS
dig @<ip-primary> service-x.domain
dig @<ip-second>  service-x.domain
dig @<ip-third>   service-x.domain

# Cek apakah query AAAA dijawab cepat walaupun hasilnya kosong
dig AAAA @<ip-primary> service-x.domain

# Dari server DNS, tanya GSLB secara langsung untuk melihat apakah GSLB lambat
dig @<ip-gslb> service-x.domain
```

Kalau error di kedua aplikasi muncul di waktu yang sama dengan lonjakan CPU atau timeout di server DNS, dugaan nomor 1 sampai 3 terkonfirmasi.

---

## 5. Kenapa Caffeine Tidak Bisa Memperbaiki Masalah Ini

### 5.1 Pengakuan yang adil

Ide tim aplikasi tidak salah. Memakai data lama sambil memperbarui di background adalah praktik yang sudah distandarkan dengan nama serve-stale (RFC 8767). Caffeine dengan `refreshAfterWrite` juga memang mendukung pola ini, karena nilai lama tetap dipakai kalau refresh gagal. Untuk gangguan DNS yang singkat, cara ini bisa mengurangi jumlah error.

Masalahnya ada di tiga hal, yaitu apa yang sebenarnya diperbaiki, di lapisan mana solusi itu dipasang, dan risiko yang ikut dibawa.

### 5.2 Alasan teknis

**1. Tidak menyentuh sumber masalah.**
Server DNS tetap overload dan GSLB tetap lambat. Caffeine hanya menyembunyikan gejala di satu aplikasi, sedangkan aplikasi lain, tim lain, dan VM lain yang memakai DNS yang sama tetap kena.

**2. Yang menolong adalah "stale", bukan "async".**
Aplikasi WebFlux sudah async tetapi tetap gagal. Jadi manfaat usulan ini datang dari memakai IP lama, bukan dari async-nya. Untuk aplikasi MVC, fitur memakai IP lama ini sudah tersedia di JDK 21 ke atas lewat `networkaddress.cache.stale.ttl` tanpa perlu menulis kode.

**3. Tidak menolong saat paling dibutuhkan.**
Cache Caffeine kosong saat aplikasi baru start, baru di-deploy, atau baru di-scale out. Padahal saat insiden justru sering ada restart dan penambahan instance. Instance baru itu tetap harus bertanya ke DNS dan tetap gagal. Hal yang sama terjadi untuk hostname yang belum pernah dipanggil dan untuk gangguan yang lebih lama dari batas stale.

**4. Bertabrakan dengan fungsi GSLB.**
Tugas GSLB adalah memindahkan traffic ke lokasi yang sehat dengan memberi IP baru. Kalau aplikasi terus memakai IP lama dengan masa simpan yang ditentukan sendiri, aplikasi bisa terus mengirim traffic ke data center yang sedang bermasalah. Error-nya berubah dari `UnknownHostException` menjadi connection timeout, tetapi outage-nya tetap ada. Caffeine juga tidak tahu TTL dari GSLB, karena `InetAddress` tidak memberikan informasi TTL.

**5. Harus dibuat dua kali dan mudah salah pasang.**
MVC dan WebFlux punya titik integrasi resolver yang berbeda. Untuk MVC biasanya lewat `DnsResolver` di Apache HttpClient 5 atau `InetAddressResolverProvider` (JEP 418) di JDK, sedangkan untuk WebFlux lewat `AddressResolverGroup` di Netty. Kalau dipasang dengan cara mengganti hostname menjadi IP di URL, TLS SNI, verifikasi hostname sertifikat, dan header Host bisa rusak. Kalau loader Caffeine memanggil `InetAddress.getAllByName` di event loop Netty, event loop akan tertahan dan aplikasi WebFlux justru menjadi lebih lambat.

**6. Tidak melindungi client lain.**
Driver database, Kafka client, Redis client, dan SDK pihak ketiga punya jalur resolve sendiri dan tidak lewat cache Caffeine. Selama DNS bermasalah, komponen-komponen itu tetap bisa gagal.

**7. Menumpuk cache dan menyulitkan debugging.**
Nantinya ada cache Caffeine, cache JVM atau cache Netty, cache forwarder, dan TTL GSLB yang saling bertumpuk. Saat muncul masalah IP yang salah, sulit menelusuri cache mana yang masih menyimpan data lama.

**8. Menutupi sinyal masalah.**
Kalau aplikasi terlihat sehat karena memakai data lama, tim infra kehilangan sinyal bahwa DNS sedang memburuk. Masalah baru terlihat ketika batas stale habis, dan saat itu dampaknya serentak di banyak aplikasi.

### 5.3 Simulasi dengan Caffeine

Bayangkan skenario C (primary overload) berlangsung selama 20 menit dan aplikasi sudah memakai Caffeine dengan batas stale 10 menit.

| Situasi selama insiden | Hasil dengan Caffeine |
|---|---|
| Instance lama, host sudah ada di cache | Selamat, memakai IP lama |
| Instance baru hasil restart atau scale out | Tetap gagal, karena cache masih kosong |
| Hostname yang belum pernah dipanggil | Tetap gagal |
| Menit ke-10 sampai ke-20, batas stale sudah habis | Tetap gagal |
| GSLB memindahkan traffic ke data center lain saat insiden | Traffic tetap dikirim ke IP lama yang mungkin sudah tidak sehat |
| JDBC, Kafka, Redis, dan SDK lain | Tidak terlindungi |
| Aplikasi dan tim lain yang memakai DNS yang sama | Tidak terlindungi, DNS tetap overload |

### 5.4 Kesimpulan bagian ini

Caffeine bukan kuncinya, karena ia hanya mengurangi gejala di sebagian kondisi. Caffeine juga bisa memperburuk keadaan kalau dipasang tanpa memperhatikan TTL GSLB, kalau loader-nya blocking di event loop, atau kalau koneksi dibuat langsung ke IP. Idenya, yaitu serve-stale, sebaiknya dipasang di lapisan DNS supaya semua aplikasi terlindungi sekaligus.

---

## 6. Solusi yang Diusulkan

Solusi dibagi per lapisan. Bagian yang paling berdampak ada di server DNS dan VM, sedangkan aplikasi cukup memastikan tidak ikut menambah beban.

### 6.1 Enhancement di server DNS (forwarder)

Detail konfigurasinya tergantung software DNS yang dipakai, misalnya BIND, Infoblox, atau Windows DNS. Tetapi hal yang perlu ditingkatkan kurang lebih sama.

**a. Kapasitas dan pembagian beban.**
Ukur QPS dan CPU per server pada jam sibuk. Kalau primary jauh lebih sibuk, bagi beban ke ketiga server (lihat 6.3) atau letakkan beberapa forwarder di belakang load balancer atau anycast sehingga satu IP dilayani oleh beberapa server. Tambah CPU atau instance kalau beban memang sudah melewati kapasitas.

**b. Batas query bersamaan.**
Naikkan batas query rekursif bersamaan sesuai kapasitas server (di BIND namanya `recursive-clients`), lalu pantau log yang menandakan batas itu tercapai. Langkah ini harus dibarengi penambahan kapasitas, karena menaikkan batas tanpa menambah CPU hanya memindahkan masalah.

**c. Serve-stale dan prefetch.**
Aktifkan fitur serve-stale sehingga forwarder tetap menjawab dengan data lama saat GSLB lambat atau tidak menjawab. Di BIND fiturnya bernama `stale-answer-enable` dan `max-stale-ttl`. Aktifkan juga prefetch, yaitu forwarder memperbarui record populer sebelum TTL-nya habis, sehingga client hampir selalu mendapat jawaban dari cache. Dengan dua fitur ini, kelambatan GSLB tidak langsung terasa ke aplikasi.

**d. Jalur ke GSLB.**
Pastikan forwarder bisa bertanya ke lebih dari satu listener GSLB. Atur timeout upstream supaya forwarder tidak menahan slot terlalu lama. Pisahkan juga zona internal yang dilayani GSLB dari resolusi domain internet lewat conditional forwarding, supaya keduanya tidak saling berebut kapasitas.

**e. TCP port 53.**
Pastikan TCP 53 tidak diblok di antara VM, forwarder, dan GSLB. Jawaban DNS yang terlalu besar untuk UDP akan dikirim ulang lewat TCP, dan kalau TCP diblok lookup tersebut akan gagal.

**f. Monitoring dan alert.**
Pantau latency p99, QPS, rasio SERVFAIL, jumlah query yang dibuang, dan timeout ke GSLB untuk setiap server. Buat alert berdasarkan latency p99 dan SERVFAIL, bukan hanya status server hidup atau mati, karena grey failure tidak akan terdeteksi oleh pengecekan hidup atau mati.

### 6.2 Enhancement di GSLB

- **Tinjau TTL.** TTL yang terlalu pendek, misalnya 5 detik, membuat beban query naik tajam di semua lapisan. Pilih TTL yang seimbang antara kecepatan failover dan beban, lalu sepakati angkanya bersama tim aplikasi.
- **Jawab AAAA dengan cepat.** Kalau tidak ada IPv6, GSLB tetap harus menjawab query AAAA dengan cepat walaupun hasilnya kosong, bukan diam atau lambat.
- **Siapkan jawaban cadangan.** Atur fallback atau last resort pool supaya GSLB tidak memberi jawaban kosong saat semua anggota pool dianggap tidak sehat. Nama fiturnya berbeda-beda tergantung produk GSLB yang dipakai.
- **Kapasitas listener.** Pastikan listener GSLB punya kapasitas dan redundansi yang cukup, karena semua forwarder bergantung padanya.

### 6.3 Enhancement di VM klien

**a. Perbaiki cara glibc memilih DNS (paling cepat, hitungan hari)**

```
# /etc/resolv.conf
nameserver <ip-primary>
nameserver <ip-second>
nameserver <ip-third>
options timeout:2 attempts:2 rotate
```

`rotate` membuat query dibagi bergiliran ke ketiga server sehingga beban tidak menumpuk di primary. `timeout:2` mempercepat perpindahan ke server lain saat satu server bermasalah. Angka timeout sebaiknya dipilih berdasarkan latency p99 DNS yang terukur, karena timeout yang terlalu kecil justru menambah retry saat DNS sedang lambat. Kalau ada firewall atau NAT stateful di antara VM dan DNS, pertimbangkan juga opsi `single-request-reopen`.

Kalau resolv.conf dikelola oleh tool lain seperti NetworkManager, systemd-resolved, atau cloud-init, ubah lewat tool tersebut supaya tidak tertimpa. Perlu diingat juga bahwa perubahan ini terutama berlaku untuk aplikasi MVC. Resolver Netty membaca daftar server dari resolv.conf, tetapi tidak selalu mengikuti semua opsinya, sehingga aplikasi WebFlux perlu diatur juga (lihat 6.4).

**b. Pasang resolver lokal dengan cache dan serve-stale (direkomendasikan, hitungan minggu)**

Pasang resolver kecil seperti unbound di setiap VM, lalu arahkan resolv.conf ke 127.0.0.1. Pada dasarnya ini adalah ide tim aplikasi yang dipindahkan ke lapisan yang tepat.

```
# /etc/unbound/unbound.conf (contoh, sesuaikan dengan kebutuhan)
server:
    interface: 127.0.0.1
    prefetch: yes
    serve-expired: yes
    serve-expired-ttl: 3600              # batas maksimal memakai data lama (detik)
    serve-expired-client-timeout: 1800   # tunggu jawaban baru maksimal 1,8 detik

forward-zone:
    name: "."
    forward-addr: <ip-primary>
    forward-addr: <ip-second>
    forward-addr: <ip-third>
```

Keuntungannya:
- MVC (lewat glibc), WebFlux (lewat Netty), dan client lain seperti JDBC atau Kafka terlindungi sekaligus, tanpa mengubah kode.
- unbound mencatat waktu respons setiap upstream dan menghindari server yang lambat atau mati, sesuatu yang tidak bisa dilakukan glibc.
- Data lama hanya dipakai kalau DNS tidak menjawab dalam 1,8 detik. Selama DNS sehat, aplikasi tetap mendapat IP terbaru dari GSLB.
- Query ke forwarder berkurang, karena semua proses di VM berbagi satu cache yang mengikuti TTL.

Yang perlu diperhatikan:
- Ada komponen baru di setiap VM yang harus dipasang, dimonitor, dan diupdate lewat configuration management.
- Kalau unbound mati, VM tidak bisa resolve sama sekali. Atasi dengan auto-restart dari systemd dan monitoring, lalu tambahkan satu forwarder sebagai `nameserver` kedua di resolv.conf sebagai jalur cadangan.
- Kalau distro sudah memakai systemd-resolved, versi yang cukup baru juga punya opsi serve-stale (`StaleRetentionSec`). Tetapi perilaku failover-nya perlu dicek dulu sebelum dipilih.

### 6.4 Kebersihan di sisi aplikasi

Bagian ini tetap perlu dikerjakan tim aplikasi. Tujuannya bukan memperbaiki DNS, melainkan memastikan aplikasi tidak ikut memperparah beban dan gagal dengan cara yang terkendali. Inilah bentuk client-side resiliency yang tepat.

- **Pakai connection pooling dan keep-alive.** Lookup DNS hanya terjadi saat membuka koneksi baru, sehingga pooling yang baik langsung mengurangi jumlah query.
- **Jangan pakai `networkaddress.cache.ttl=0`.** Gunakan angka yang wajar dan selaras dengan TTL GSLB, misalnya 30 detik.
- **Untuk MVC di JDK 21 ke atas**, pertimbangkan `networkaddress.cache.stale.ttl` sebagai pengaman tambahan tanpa kode. Setting ini hanya berlaku untuk resolver JVM sehingga tidak berpengaruh ke WebFlux. Kalau resolver lokal dengan serve-stale sudah terpasang di VM, setting ini tidak terlalu diperlukan.

```properties
# file security properties, dimuat dengan -Djava.security.properties=/app/dns.security
networkaddress.cache.ttl=30
networkaddress.cache.stale.ttl=600
```

- **Matikan query IPv6 kalau memang tidak dipakai.** Di MVC caranya dengan `-Djava.net.preferIPv4Stack=true`, sedangkan di WebFlux lewat `resolvedAddressTypes(ResolvedAddressTypes.IPV4_ONLY)`. Ini memotong jumlah query hampir setengahnya. Pastikan dulu tidak ada service yang hanya punya IPv6.
- **Atur resolver Netty secara eksplisit di WebFlux**, karena setting di resolv.conf dan JVM tidak sepenuhnya berlaku untuknya. Pertimbangkan juga negative cache yang pendek, beberapa detik saja, supaya saat DNS bermasalah aplikasi tidak terus-menerus mengirim query baru.

```java
HttpClient httpClient = HttpClient.create()
    .resolver(spec -> spec
        .queryTimeout(Duration.ofSeconds(2))
        .cacheNegativeTimeToLive(Duration.ofSeconds(2))
        .resolvedAddressTypes(ResolvedAddressTypes.IPV4_ONLY))
```

- **Retry dengan backoff dan jitter, ditambah circuit breaker.** Retry yang langsung dan serentak menambah beban tepat saat DNS sedang kewalahan. Batasi jumlah retry dan beri jeda acak.
- **Log dan metrik.** Catat pesan lengkap exception beserta cause-nya, dan ukur durasi lookup. Di Reactor Netty, metrik resolver tersedia kalau metrics di HttpClient diaktifkan.

### 6.5 Tentang usulan menaikkan timeout

Kata "timeout" di sini bisa berarti tiga hal yang berbeda, dan dampaknya juga berbeda.

- **Timeout di VM klien (resolv.conf).** Menaikkan timeout ini justru memperburuk keadaan. Thread menunggu lebih lama sebelum pindah ke server yang sehat, sehingga thread pool lebih cepat habis. Yang tepat adalah memendekkan timeout dan menambahkan `rotate`.
- **Timeout dari forwarder ke GSLB.** Menaikkan timeout ini bisa membantu kalau GSLB sebenarnya menjawab tetapi lambat. Tetapi setiap query akan menahan slot forwarder lebih lama, sehingga saat beban tinggi forwarder bisa lebih cepat penuh. Jadi ini hanya membantu kalau dibarengi serve-stale dan kapasitas yang cukup.
- **TTL record di GSLB.** Menaikkan TTL mengurangi beban query secara signifikan, tetapi membuat failover GSLB lebih lambat. Serve-stale adalah jalan tengahnya, karena TTL bisa tetap wajar sementara data lama hanya dipakai saat DNS bermasalah.

Kesimpulannya, menaikkan timeout saja tidak cukup, dan di sisi klien malah berbahaya. Yang menyelesaikan masalah adalah kapasitas, pembagian beban, failover yang cepat, dan serve-stale.

### 6.6 Service mesh: pertimbangan jangka panjang

**Apa yang bisa dibantu oleh service mesh**

Di service mesh seperti Istio atau Consul, daftar endpoint setiap service dikirim oleh control plane langsung ke proxy (sidecar) yang berjalan di samping aplikasi. Untuk traffic antar service di dalam mesh, proxy tidak perlu bertanya ke DNS dan GSLB setiap kali, dan proxy tetap memakai konfigurasi terakhir kalau control plane sedang bermasalah. Mesh juga membawa manfaat lain seperti mTLS, retry dan circuit breaker yang seragam, failover berdasarkan lokasi, serta observability antar service. Untuk aplikasi skala besar, manfaat-manfaat ini memang menarik.

**Kenapa tidak tepat kalau dibilang DNS tidak dibutuhkan lagi**

- Aplikasi tetap memanggil hostname, dan secara default hostname itu tetap di-resolve lewat DNS sebelum traffic sampai ke proxy. Di Istio, ketergantungan ini baru bisa dikurangi dengan mengaktifkan fitur DNS proxying.
- Tujuan di luar mesh, seperti database, message broker, sistem legacy, dan pihak ketiga, tetap memakai DNS.
- Selama masa migrasi, service yang belum masuk mesh tetap bergantung pada DNS dan GSLB seperti sekarang.

**Biaya dan tantangannya**

- Aplikasi berjalan di VM. Dukungan VM di Istio lebih rumit dibanding di Kubernetes, karena butuh agent di setiap VM, konektivitas ke control plane, dan provisioning sertifikat. Consul umumnya lebih ramah VM, tetapi tetap butuh agent di setiap VM.
- Ada tambahan resource dan sedikit latency di setiap request karena sidecar.
- Control plane menjadi komponen kritis baru yang harus dijaga ketersediaannya. Kalau saat ini menjaga tiga server DNS saja masih jadi kendala, menambah control plane berarti menambah satu sistem kritis lagi yang harus dirawat.
- Peran GSLB untuk failover antar data center perlu dirancang ulang di dalam mesh.
- Adopsinya butuh waktu berbulan-bulan, sedangkan perbaikan DNS bisa dilakukan dalam hitungan hari sampai minggu.

**Rekomendasi**

Perlakukan service mesh sebagai keputusan arsitektur jangka panjang yang dinilai dari manfaatnya secara keseluruhan, bukan sebagai solusi untuk masalah DNS ini. Perbaiki DNS terlebih dulu. Setelah itu, kalau organisasi memang tertarik, jalankan PoC mesh untuk beberapa service secara paralel.

Catatan: detail service mesh di atas berdasarkan dokumentasi umum Istio dan Consul. Kemampuan dan cara konfigurasinya perlu dicek ulang ke versi yang akan dipakai.

### 6.7 Urutan pengerjaan yang disarankan

Perkiraan waktu di bawah hanya gambaran kasar dan bisa berubah tergantung proses change management di organisasi.

| Tahap | Perkiraan waktu | Pekerjaan | Pemilik |
|---|---|---|---|
| 0. Kumpulkan bukti | Minggu ini | Pesan error dan timestamp dari kedua aplikasi, metrik DNS, tes `dig` | Tim aplikasi dan tim DNS |
| 1. Quick win | Hitungan hari | `rotate` dan timeout pendek di resolv.conf, monitoring dan alert DNS, cek setting cache JVM dan pooling | Tim infra dan tim aplikasi |
| 2. Perkuat DNS | 1 sampai 4 minggu | Kapasitas forwarder, serve-stale dan prefetch, tinjau TTL dan AAAA di GSLB | Tim DNS dan tim GSLB |
| 3. Resolver lokal | 2 sampai 6 minggu | unbound di VM, mulai dari sebagian VM lalu diperluas | Tim infra |
| 4. Jangka panjang | Bulanan | Evaluasi dan PoC service mesh | Tim arsitektur |

---

## 7. Poin Kunci

1. Dua aplikasi dengan resolver berbeda gagal dengan error yang sama, sehingga sumber masalahnya ada di bagian yang dipakai bersama, yaitu DNS dan GSLB.
2. WebFlux sudah async dan tetap gagal, jadi async bukan obatnya.
3. Dugaan terkuat adalah forwarder yang overload dengan beban menumpuk di primary, diperparah failover klien yang lambat dan ketergantungan bersama ke GSLB.
4. Caffeine hanya mitigasi di satu aplikasi. Ia tidak menolong instance baru dan client lain, dan berisiko mengirim traffic ke IP yang salah saat GSLB failover.
5. Ide serve-stale itu benar, tetapi tempatnya di lapisan DNS (resolver lokal di VM atau forwarder) supaya semua aplikasi terlindungi tanpa mengubah kode.
6. Menaikkan timeout di sisi klien justru memperburuk keadaan. Yang dibutuhkan adalah kapasitas, pembagian beban, failover yang cepat, dan serve-stale.
7. Aplikasi tetap punya bagian, yaitu tidak ikut menambah beban lewat cache TTL 0, tanpa pooling, query IPv6 yang tidak perlu, dan retry tanpa backoff.
8. Service mesh layak dipertimbangkan untuk jangka panjang, tetapi tidak menghilangkan DNS dan bukan solusi cepat.

---

## Referensi

- [RFC 8767: Serving Stale Data to Improve DNS Resiliency](https://www.rfc-editor.org/rfc/rfc8767.html)
- [resolv.conf(5): opsi timeout, attempts, rotate, single-request-reopen](https://man7.org/linux/man-pages/man5/resolv.conf.5.html)
- [JDK-8306653: Reuse stale data to improve DNS resolver resiliency](https://bugs.openjdk.org/browse/JDK-8306653)
- [Implementasi `networkaddress.cache.stale.ttl` di OpenJDK (PR 13285)](https://github.com/openjdk/jdk/pull/13285)
- [Unbound: Serve Stale](https://unbound.docs.nlnetlabs.nl/en/latest/topics/core/serve-stale.html)
- [Caffeine: Refresh](https://github.com/ben-manes/caffeine/wiki/Refresh)
- [Istio: DNS Proxying](https://istio.io/latest/docs/ops/configuration/traffic-management/dns-proxy/)
- [Istio: Virtual Machine Installation](https://istio.io/latest/docs/setup/install/virtual-machine/)
