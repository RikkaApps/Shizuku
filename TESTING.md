# TESTING — verifikasi manual & build

Sandbox tempat kode ini ditulis **tidak punya JDK/Android SDK** dan tidak bisa
menjangkau `dl.google.com` (lihat `DECISIONS.md` §D1), jadi **tidak ada hasil
`./gradlew` yang diklaim di dokumen ini**. Semua yang di bawah dijalankan di mesin
Anda atau di CI (`.github/workflows/app.yml`, `.github/workflows/release.yml`).

---

## 0. Build & lint

```bash
# sekali saja
git submodule update --init --recursive    # butuh akses SSH ke RikkaApps/Shizuku-API
# atau, kalau port 22 diblokir:
rm -rf api && git clone https://github.com/RikkaApps/Shizuku-API.git api

./gradlew :manager:assembleDebug           # harus sukses
./gradlew :manager:lintDebug               # tidak boleh menambah error baru
./gradlew clean :manager:assembleRelease   # Definition of Done
```

Build release sudah pernah dijalankan **di CI**: GitHub Actions run `49976438354`
(tag `v-build-7`), `:manager:assembleRelease` dan `:manager:lintRelease` sukses.
Tanpa secrets `KEYSTORE*`, workflow membuat keystore sementara, sehingga APK dari
setiap run **tidak** bisa saling menimpa (uninstall dulu sebelum memasang build lain).

Baseline yang dipakai untuk "tidak menambah masalah": `python3 tools/check_resources.py`
melaporkan **48 problem warisan** (style/preference dari library `rikkax` dan
`material`, bukan dari kode baru). Jalankan skrip itu tanpa filter setelah menambah
resource:

```bash
python3 tools/check_resources.py | tail -3    # jumlah harus tetap 48
```

---

## 1. Prasyarat di perangkat

| Kebutuhan | Cara |
|---|---|
| Shizuku service jalan | buka app → *Start service* (root/ADB/Shizuku wireless) |
| Izin Shizuku | dialog otomatis; kalau ditolak, banner merah di tiap screen baru punya tombol **Beri izin** |
| `WRITE_SECURE_SETTINGS` | dibutuhkan editor Settings DB & tweak refresh rate |
| Akses Usage Stats | tombol **Izinkan** di banner App Manager (sort *Terakhir dipakai*) dan Game Profiles; di belakang layar: `appops set moe.shizuku.privileged.api GET_USAGE_STATS allow` |
| Notifikasi | Android 13+ menanyakan `POST_NOTIFICATIONS` saat watcher pertama kali dinyalakan |

Android 11+ disarankan; `minSdk` tetap **24**. Tweak refresh rate & MSAA otomatis
melaporkan "Tidak didukung di perangkat ini" di versi yang lebih lama.

---

## 2. Design system (Fase 1)

1. Buka Home → kartu **Tools** muncul paling bawah, ikon berwarna, chevron rapi.
2. Ganti tema (Settings → *Tema*: Terang/Gelap/Hitam) lalu ulangi: semua screen baru
   ikut berubah, tidak ada teks hitam di atas hitam.
3. Putar layar (rotasi) di Settings DB dan App Manager: filter/sort/pilihan tidak hilang
   (App Manager menyimpan sort + "tampilkan sistem" di `onSaveInstanceState`).
4. Cek konsistensi: tidak ada warna hardcoded — semua dari `design_colors.xml`
   (bisa diverifikasi dengan `grep -rn "#[0-9a-fA-F]\{6\}" manager/src/main/java/moe/shizuku/manager/design`).

## 3. Settings Database (Fase 2)

| Langkah | Hasil yang diharapkan |
|---|---|
| Buka **Tools → Settings database** | segmented *System / Secure / Global*, daftar key terisi |
| Ketik `anim` di search | daftar tersaring, tanpa jeda (filter lokal) |
| Ketuk `window_animation_scale` → ubah ke `0.5` | baris berubah jadi `0.5`, snackbar "berhasil"; nilai berubah juga di `adb shell settings get global window_animation_scale` |
| Ubah key yang butuh izin (mis. `secure` `enabled_accessibility_services`) | bila `WRITE_SECURE_SETTINGS` belum ada, banner menawarkan **Beri izin** |
| Coba key berbahaya (mis. `adb_enabled`, `device_provisioned`) | sheet konfirmasi merah + peringatan; tidak bisa tanpa konfirmasi |
| Isi nilai tidak valid untuk tipe boolean/integer | pesan validasi, tidak ada penulisan |
| Menu ⋯ → **Ekspor** | file JSON `{version, exportedAt, entries[]}` tersimpan |
| Menu ⋯ → **Impor** | ringkasan "N berhasil / M gagal", yang gagal menunjukkan stderr asli |
| Menu ⋯ → **Riwayat** | entri hanya untuk penulisan yang **sukses**, tombol **Urungkan** mengembalikan nilai lama |

## 4. App Manager (Fase 3)

| Langkah | Hasil yang diharapkan |
|---|---|
| Buka **Tools → App manager** | daftar app + ukuran APK, header *Aplikasi* / *Dinonaktifkan* |
| Search `chrome` | tersaring instan |
| Sort *Ukuran* lalu *Terakhir dipakai* | urutan berubah; untuk *Terakhir dipakai* muncul banner izin usage access bila belum ada |
| Switch **Tampilkan sistem** | app sistem muncul/hilang |
| Ketuk app → **Hentikan paksa** | app hilang dari recents; snackbar sukses |
| **Nonaktifkan** | baris pindah ke bagian *Dinonaktifkan* (status abu-abu); **Aktifkan** mengembalikannya |
| **Bersihkan cache** | ukuran/penyimpanan turun; kalau ROM tidak mendukung `pm clear --cache-only`, muncul pesan "tidak didukung" dan **data tidak dihapus** (tidak ada fallback ke `pm clear`) |
| **Bersihkan data** | konfirmasi merah menampilkan nama paket; setelah itu app seperti baru di-install |
| **Cabut izin** | daftar izin runtime yang dicabut ditampilkan; app meminta izin lagi saat dibuka |
| **Backup APK** | file di `Android/data/moe.shizuku.privileged.api/files/apk-backup/<paket>-<versi>.apk`, bisa di-install ulang |
| **Info aplikasi** | membuka halaman App info sistem |
| Tekan-lama sebuah app | masuk mode pilih; bilah bawah menampilkan jumlah; **Hentikan paksa / Nonaktifkan / Bersihkan cache** bekerja untuk semua yang dipilih dan melaporkan `N berhasil / M gagal` beserta error pertama |

Kasus gagal yang wajib dicoba: matikan Shizuku service → banner berubah dan semua
baris/aksi dinonaktifkan; cabut izin setelah daftar terbuka → aksi melaporkan error
asli, bukan sukses palsu.

## 5. Per-game tweaks (Fase 4)

1. **Tools → Per-game tweaks** → banner usage access → **Izinkan** → banner hilang.
2. **Tambah game** → pilih game (mis. sebuah game offline) → editor terbuka.
3. Di editor, setiap tweak menampilkan nilai saat ini. Tweak yang tidak didukung
   tampil abu-abu dengan alasan "Tidak didukung di perangkat ini" (mis. MSAA di
   perangkat yang tidak punya `debug.egl.force_msaa`, atau touch multiplier di ROM
   tanpa key tersebut). Tidak boleh ada baris yang bisa ditekan tetapi tidak berefek.
4. Pilih **Refresh rate → 120 Hz** (hanya muncul kalau `Display.getSupportedModes()`
   benar-benar punya 120): buka *Pengaturan → Layar* dan pastikan refresh rate berubah.
5. Pilih **Touch speed / 4x MSAA / Performance** sesuai dukungan; MSAA/performance
   diberi catatan "perlu restart game".
6. Nyalakan switch **Watcher** → notifikasi persisten muncul dengan tombol
   **Jeda/Lanjutkan** dan **Stop**.
7. Buka game → notifikasi berubah menjadi nama game dan tweak diterapkan.
8. Keluar dari game → nilai kembali seperti sebelum profil aktif (kalau switch
   **Kembalikan saat keluar** aktif). Matikan switch itu untuk satu tweak di sheet
   nilai → nilai tweak tersebut **tidak** dikembalikan.
9. **DND**: tanpa akses Do-not-disturb, baris menampilkan tombol **Beri akses** yang
   membuka layar sistem; setelah diberikan, tweak bisa dinyalakan.
10. Matikan Shizuku service saat watcher jalan → watcher berhenti menerapkan tweak
    (tidak crash), notifikasi tetap ada, dan mencegah error berulang.

## 6. Regresi (wajib)

- Start/stop service, permintaan izin, daftar aplikasi Shizuku, terminal (rish), log,
  halaman Settings, dan tema **berperilaku sama seperti sebelumnya**.
- Home masih menampilkan kartu lama (status, aplikasi, terminal) dan kartu **Tools**
  baru di bawahnya.

---

## 7. Batasan yang diketahui

- Pemantauan game memakai polling `UsageStatsManager` tiap 2 detik (tanpa
  AccessibilityService) — deteksi bisa terlambat sampai ~2 detik.
- `pm clear --cache-only` tidak ada di semua ROM; di ROM tersebut fitur cache
  melaporkan "tidak didukung" dan tidak menghapus data.
- Tweak hanya bisa memakai key/properti yang **sudah ada** di perangkat. Aplikasi
  tidak mengarang key baru (itu akan menjadi placebo toggle).
- Backup APK hanya menyalin APK dasar (split APK / OBB tidak disertakan).
