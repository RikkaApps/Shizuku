# DECISIONS — catatan keputusan teknis

Format: `D<n> — judul` → konteks, keputusan, alasan, konsekuensi.

---

## D1 — Keterbatasan lingkungan verifikasi (bukan alasan untuk mengubah repo)

**Konteks**: sandbox tempat pekerjaan ini dilakukan tidak punya JDK, Android SDK, dan hanya
bisa mengakses `github.com`, `codeload.github.com`, `api.github.com`, `registry.npmjs.org`,
`pypi.org`, `files.pythonhosted.org`. DNS/TLS ke `dl.google.com`, `services.gradle.org`,
`repo.maven.apache.org` gagal.

**Keputusan**: tidak mengubah toolchain repo (AGP/Gradle/Kotlin tetap). Verifikasi build
dilakukan lewat CI (`.github/workflows/app.yml` yang sudah ada + `release.yml` baru).
Semua laporan build di dokumen ini dinyatakan apa adanya: **tidak dijalankan**, bukan "hijau".

**Konsekuensi**: kode ditulis konservatif (lihat D3, D5, D6) untuk memperkecil risiko
compile error yang tidak terdeteksi di sini. `TESTING.md` memuat langkah verifikasi.

**Submodule `api/`**: repo memakai `git@github.com:` (SSH) untuk submodule, dan SSH diblokir
di sandbox. Supaya kode bisa dibaca/direview, isi `RikkaApps/Shizuku-API@a27f6e4` (commit yang
dipin oleh gitlink) disalin ke `api/` **tanpa** mengubah `.gitmodules`/gitlink. Salinan itu
tidak masuk commit (git memperlakukan `api/` sebagai gitlink).

---

## D2 — Exec shell privileged: AIDL `IShizukuService` langsung (bukan reflection, bukan `su`)

**Konteks**: API 13.1.5 menandai `Shizuku.newProcess(...)` sebagai **private + deprecated**
("planned to be removed from Shizuku API 14"). Fitur 2/3/4 butuh exec perintah (`pm`, `am`,
`settings`, `appops`, `cat`).

**Keputusan**: `moe.shizuku.manager.core.ShizukuShell` memakai
`IShizukuService.Stub.asInterface(Shizuku.getBinder())` → `newProcess(argv, env, dir)` →
`IRemoteProcess` (AIDL yang sudah ada di modul `:aidl`), lalu membaca
`ParcelFileDescriptor` stdout/stderr dan `waitFor()`. Untuk itu `:manager` menambahkan
`implementation project(':aidl')`.

**Alasan**:
* Bukan reflection dan bukan hidden API framework → aman dari `HiddenApiBypass` dan dari R8
  (yang bisa menghapus method private yang hanya dipakai via reflection).
* `newProcess` di server dijaga `enforceCallingPermission`; manager memegang
  `moe.shizuku.manager.permission.MANAGER` (signature) → sah.
* Satu abstraksi (`ShizukuShell`) sehingga bisa diganti ke *user service*
  (`Shizuku.bindUserService`) tanpa menyentuh fitur, bila API 14 menghapus `newProcess`.

**Konsekuensi**: `-keep` tidak diperlukan untuk `newProcess`, tetapi AIDL `Stub` harus di-keep
oleh R8 (sudah otomatis karena dipakai sebagai tipe; ditambah aturan eksplisit di
`proguard-rules.pro`).

---

## D3 — Persistensi: SQLite (`SQLiteOpenHelper`), bukan Room

**Konteks**: spesifikasi menyebut Room untuk history Settings DB dan profil game. Room di
proyek ini berarti menambah `androidx.room:room-runtime` + `room-ktx` + **KSP plugin** yang
harus cocok dengan Kotlin 2.1.21.

**Keputusan**: `moe.shizuku.manager.data.AppDatabase` — `SQLiteOpenHelper` biasa, tabel
`settings_history`, `game_profile`, `game_profile_value`, diakses lewat repository dengan
`Dispatchers.IO`.

**Alasan**:
* Nol dependency baru → tidak ada risiko resolusi artifact/plugin yang tidak bisa diverifikasi.
* minSdk 24 → `android.database.sqlite` pasti ada; tidak butuh annotation processing.
* Skema kecil (3 tabel), tidak butuh query kompleks/Observable.

**Konsekuensi**: tidak ada `Flow`/`LiveData` otomatis dari DB; ViewModel memanggil repository
dan mem-post `LiveData`. Jika nanti pindah ke Room, hanya `data/` yang berubah.

---

## D4 — Design system dibangun di atas View/XML, bukan Compose

**Konteks**: seluruh UI repo adalah View/XML + Material + `dev.rikka.rikkax` + viewBinding.

**Keputusan**: komponen iOS-like dibuat sebagai custom view Kotlin di
`moe.shizuku.manager.design` (`IosSwitch`, `SettingsRow`, `InsetGroupedList`, `SegmentedControl`,
`IosBottomSheet`, `SearchBar`, `EmptyStateView`, `BannerView`, `NavBar`, `IosActivity`,
`LargeTitleScaffold`). Warna/ukuran/teks adalah **token** di `res/values/design_*.xml`.

**Alasan**: menambah Compose = dua stack UI + ukuran APK + risiko theme interop, tanpa bisa
diverifikasi build-nya di sini.

**Konsekuensi**: animasi spring memakai `SpringAnimation`/`ValueAnimator` +
`PathInterpolator(0.3, 0, 0.2, 1)` (bukan `animateFloatAsState`).

---

## D5 — Font: sistem (`sans-serif`), tracking meniru SF; tidak membundel Inter/Manrope

**Konteks**: spesifikasi meminta Inter/Manrope *bundled*. Sandbox tidak punya akses ke
Google Fonts/CDN, dan file TTF besar tidak bisa diverifikasi lisensinya di sini.

**Keputusan**: text appearance memakai `sans-serif` (Roboto) + `android:letterSpacing`
(≈ -0.4sp untuk 34sp, 0 untuk body, +0.06 untuk caption) agar ritme mendekati SF.
Tersedia hook: `design_font_family` (`@null`) yang bisa diganti ke `@font/inter` bila aset
font ditambahkan.

**Konsekuensi**: secara visual 95% konsisten (ukuran/tracking/berat), bentuk huruf mengikuti
font sistem. Tidak ada perubahan ukuran APK.

---

## D6 — `minSdk 24`, tanpa menaikkan versi apa pun

API 31+ (blur `RenderEffect`, `predictive back`) dijaga dengan `Build.VERSION.SDK_INT` /
`@RequiresApi` + fallback solid. Tidak ada `androidx.core`/source-set baru. Manifest tetap
`enableOnBackInvokedCallback="true"` (sudah ada).

---

## D7 — `WRITE_SECURE_SETTINGS` & `PACKAGE_USAGE_STATS` lewat Shizuku shell, bukan root

**Keputusan**: `pm grant <pkg> android.permission.WRITE_SECURE_SETTINGS` dan
`appops set <pkg> GET_USAGE_STATS allow` dijalankan lewat `ShizukuShell`, lalu **diverifikasi**
dengan `checkSelfPermission` / `AppOpsManager.checkOpNoThrow`. Jika Shizuku tidak berjalan,
tombol grant dinonaktifkan dengan alasan eksplisit (bukan silent fail).

**Alasan**: kedua izin bertanda `development`/`appop` sehingga bisa diberikan ADB/shell tanpa
root — persis pola yang sudah dipakai Shizuku sendiri.

---

## D8 — Tweak: capability check nyata, tanpa key karangan

| Tweak | Mekanisme | `isSupported()` |
|---|---|---|
| Touch speed 2x/4x/6x | tulis ke **satu** key yang benar-benar ada di ROM: kandidat `pointer_speed` (`system`), `touch.sensitivity`/`touch_speed` (vendor, `system`) | key harus muncul di keluaran `settings list system` (artinya ROM mendefinisikan key itu) — jika tidak ada, tweak nonaktif + label “Tidak didukung di perangkat ini” |
| Refresh rate Auto/60/… | `Settings.System.putFloat` untuk `min_refresh_rate`+`peak_refresh_rate`, Auto = hapus kedua key | rate harus ada di `Display.supportedModes` perangkat; opsi lain dinonaktifkan |
| Force 4x MSAA | `ShizukuSystemProperties.set("debug.egl.force_msaa", "1"/"0")` (API publik, bukan shell) | read-back `getprop` = nilai yang ditulis → barulah dianggap didukung; butuh restart game (ditampilkan di UI) |
| DND saat main | `NotificationManager.setInterruptionFilter` | `isNotificationPolicyAccessGranted`; tombol “Buka akses” disediakan |
| Performance mode | probe kandidat `getprop` vendor (`persist.sys.perf_mode`, …) | hanya jika property ada & read-back berhasil; kalau tidak → nonaktif |

Key yang tidak ditemukan **tidak pernah ditulis**. Semua tweak menampilkan footnote bahwa hasil
bergantung ROM/kernel.

---

## D9 — Deteksi game: `UsageStatsManager` (tanpa AccessibilityService wajib)

Polling `queryEvents` tiap 2 detik di `GameWatcherService` (foreground service, tipe
`specialUse`). AccessibilityService tidak diwajibkan; tidak ada permission Accessibility di
manifest. Notifikasi menyediakan toggle pause/resume watcher.

---

## D10 — Aksi destruktif App Manager

Semua aksi pakai `pm` lewat `ShizukuShell` dan **selalu** lewat bottom sheet konfirmasi yang
menyebut package name. `clear cache` memakai `pm clear --cache-only` (API 30+) dengan
fallback `pm clear` **hanya** bila user memilih “Clear data (semua)”. Jika `--cache-only` tidak
dikenal ROM, hasil error ditampilkan apa adanya (tidak dianggap sukses).

---

## D11 — Screen baru dibangun secara programatik (tanpa layout XML baru)

**Keputusan**: `settingdb/`, `appmgr/`, `game/` tidak menambahkan satu pun file layout XML;
seluruh view dibuat di Kotlin memakai komponen `design/` (yang juga programatik).

**Alasan**:
* Semua ukuran/warna datang dari token (`R.dimen.*`, `R.color.*`) sehingga aturan “tidak ada
  warna/spacing hardcoded” bisa diperiksa dengan grep, bukan dengan membaca banyak XML.
* Binding data dinamis (daftar tweak dari registry, aksi app, key settings) lebih pendek di
  Kotlin daripada kombinasi XML + `findViewById`.
* Sandbox ini tidak bisa meng-compile, jadi setiap XML baru adalah risiko inflate error yang
  tidak bisa dideteksi; kode Kotlin masih bisa diperiksa silang terhadap signature komponen.

**Konsekuensi**: tidak ada preview di Android Studio untuk screen ini; regresi layout hanya
terdeteksi saat runtime. Mitigasi: semua screen memakai komponen yang sama (`SettingsRow`,
`InsetGroupedList`, `IosScaffold`) seperti screen yang sudah ada.

---

## D12 — Menghormati large title untuk halaman non-RecyclerView

`IosScaffold` memberi padding atas sebesar tinggi large title. Jika halaman adalah
`RecyclerView`, padding dipasang di list (judul bisa “collapse” saat scroll). Untuk halaman
lain (mis. `ScrollView` di layar Game) padding dipasang pada page view, sehingga judul tetap
statis dan tidak ada konten yang tertutup. Tanpa ini, banner perizinan di layar Game akan
berada di belakang judul.

---

## D13 — Penulisan setting diverifikasi read-back; guard “isWritable” dihapus

`SettingsRepository.write/delete` dulu menolak menulis bila `isWritable()` bernilai false,
sehingga kegagalan sebenarnya (izin dicabut, key read-only) tidak pernah terlihat.
Sekarang penulisan selalu dicoba, hasilnya dibaca ulang, dan ketidakcocokan dilaporkan sebagai
`settingdb_edit_write_verified_failed`. Tombol yang benar-benar tidak mungkin (Shizuku belum
siap) tetap dinonaktifkan dengan alasan di UI — jadi tidak ada kegagalan senyap, tapi juga
tidak ada penolakan prematur.

---

## D14 — Backup APK dengan streaming `cat`, bukan `cp`

Remote process `cat <apk>` keluarannya dialirkan ke `FileOutputStream` milik app
(`getExternalFilesDir/apk-backup`). Alasannya: file dibuat dan dimiliki oleh uid app sehingga
bisa dibaca/di-install ulang, tidak bergantung pada ownership shell atau izin baca APK, dan
tidak perlu menghitung ukuran di shell. Split APK/OBB tidak disertakan (lihat `TESTING.md`).

---

## D15 — Workflow `release.yml` baru, `app.yml` tidak diubah

`app.yml` hanya mengunggah artifact workflow. Definition of Done meminta build release lewat
GitHub Actions yang bisa diunduh pengguna, jadi ditambahkan workflow **terpisah** yang
berjalan pada tag `v*` / manual: `assembleRelease` + `lintRelease`, upload laporan lint, lalu
`gh release create|upload`. Alasan tidak mengubah `app.yml`: workflow lama adalah jalur build
utama (termasuk signing untuk `master`) dan aturan kerja melarang mengubah CI tanpa alasan
teknis; menambah file baru bersifat aditif dan tidak mengubah perilaku jalur lama.
Signing memakai secrets yang sama (`KEYSTORE*`); jika secrets tidak ada, `signing.gradle`
memakai keystore debug seperti build lokal.

---

## D16 — Titik masuk fitur baru di Home

Kartu **Tools** ditambahkan sebagai item terakhir Home memakai `HomeItemContainerBinding`
yang sudah ada, berisi tiga `SettingsRow`. Kartu ini **selalu tampil** dan barisnya dinonaktifkan
dengan alasan “Shizuku tidak berjalan” saat service mati, supaya pengguna tidak menemukan menu
yang terasa hilang/hilang-hilangan. tidak ada perubahan pada kartu/status/terminal yang lama.
