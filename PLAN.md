# PLAN — ShizukuLKM (3 fitur baru + redesign iOS-like)

Dokumen ini adalah hasil **FASE 0 (audit repo)** dan peta kerja untuk fase berikutnya.
Semua pernyataan di bawah diverifikasi langsung dari kode di repo ini (bukan asumsi).

> ⚠️ **Status verifikasi build**: sandbox kerja ini **tidak memiliki JDK, Android SDK,
> maupun akses ke `dl.google.com` / `repo.maven.apache.org` / `services.gradle.org`**
> (hanya `github.com`, `codeload`, `api.github.com`, `registry.npmjs.org`, `pypi.org`,
> `files.pythonhosted.org` yang bisa diakses). Artinya `./gradlew assembleDebug/lint`
> **tidak dapat dijalankan di sini**. Lihat `DECISIONS.md` §D1 dan `TESTING.md`
> untuk cara menjalankan verifikasi build di mesin Anda / CI.

---

## 1. Peta repo (hasil audit)

| Item | Nilai nyata di repo |
|---|---|
| Modul Gradle | `:manager` (app), `:server`, `:starter`, `:shell`, `:common`, `:api`, `:aidl`, `:rish`, `:shared`, `:provider`, `:server-shared`, `:hidden-api-stub` |
| `:api`, `:aidl`, `:rish`, `:shared`, `:provider`, `:server-shared`, `:hidden-api-stub` | Git **submodule** `api/` → `RikkaApps/Shizuku-API` @ `a27f6e4` (API **13.1.5**) |
| compileSdk / targetSdk / minSdk | **36 / 36 / 24** (`build.gradle` root `subprojects`) |
| AGP / Kotlin / Gradle JDK | AGP **8.10.1**, Kotlin **2.1.21**, Java/Kotlin target **21** |
| Bahasa | **Java + Kotlin campuran**. Fitur baru: Kotlin |
| UI stack | **View/XML** + Material Components 1.12 + `dev.rikka.rikkax.*` (MaterialActivity, insets, borderview, preference) + **viewBinding** (databinding tidak dipakai). **Tidak ada Compose.** |
| Arsitektur | Activity-centric + `RecyclerView` adapter (`IdBasedRecyclerViewAdapter` / `BaseViewHolder` dari rikkax), `ViewModel` + `LiveData<Resource<T>>` (rikkax lifecycle), coroutines 1.10.2 |
| App id / namespace | `moe.shizuku.privileged.api` / `moe.shizuku.manager` (tidak diubah) |
| Tema | `Theme.Material3.Light.Shizuku` / `Dark` — **digenerate** oleh plugin `dev.rikka.tools.materialthemebuilder` (primary `#3F51B5`), + overlay `ThemeOverlay.Black`, `ThemeOverlay.DynamicColors.*` |
| Signing | `signing.gradle`: membaca `signing.properties`, fallback ke debug keystore (CI menulis `signing.properties`) |
| CI | `.github/workflows/app.yml` — `./gradlew :manager:assemble`, upload artifact |
| Locale | puluhan `values-*`; **default `values/strings.xml` = en**, `values-id/strings.xml` = id |
| Cara repo menjalankan shell | `Shizuku` + `rikka.hidden.compat` (`SystemServiceBinder` → `ShizukuBinderWrapper`) untuk API sistem; shell command hanya untuk `rish` (terminal app), **belum ada helper shell in-app** |

### Titik integrasi Shizuku yang ada
* `ShizukuSystemApis.kt` — memasang `SystemServiceBinder.setOnGetBinderListener { ShizukuBinderWrapper(it) }`, lalu memakai `rikka.hidden.compat.{PackageManagerApis, PermissionManagerApis, UserManagerApis}`.
* `HomeViewModel` — `Shizuku.pingBinder()`, `Shizuku.getUid()`, `Shizuku.getVersion()`, `Shizuku.getSELinuxContext()`, `Shizuku.checkRemotePermission(...)`.
* `shell/Shell.java` — `Rish` + `Shizuku.checkSelfPermission()/requestPermission()`, dipakai untuk terminal (`rish`), bukan untuk exec in-app.
* `AppActivity`/`AppBarActivity` — basis semua screen (rikka `MaterialActivity`, `AppBarLayout` + `Toolbar`).
* `ShizukuSettings` — SharedPreferences device-protected.

### Temuan penting (menentukan desain)
1. **`Shizuku.newProcess(...)` bersifat `private`** di API 13.1.5 (deprecated, rencana dihapus di API 14). Jadi exec shell **tidak** bisa memakai helper publik itu.
   → Solusi: `Shizuku.getBinder()` adalah binder `moe.shizuku.server.IShizukuService` (deskriptor
   `moe.shizuku.server.IShizukuService`, method `newProcess` = transaksi 7) dan modul `:aidl`
   sudah ada di repo. Kita panggil AIDL-nya langsung (bukan reflection, bukan hidden API).
   Detail: `DECISIONS.md` §D2.
2. `WRITE_SECURE_SETTINGS` sudah dideklarasikan di manifest manager (`tools:ignore="ProtectedPermissions"`), dan `AdbDialogFragment`/`BootCompleteReceiver` sudah mengeceknya — jadi grant via `pm grant` bukan hal baru untuk app ini.
3. Semua Activity existing memakai `AppBarActivity` (toolbar Material). Design system baru dibuat **berdampingan** (`design.IosActivity`) agar tidak merusak screen lama.
4. `namespace`/`applicationId`, signing, CI, versi Gradle/AGP **tidak diubah** (sesuai aturan kerja).
5. `POST_NOTIFICATIONS` + `FOREGROUND_SERVICE` sudah ada → foreground service fitur game hanya perlu tambah `FOREGROUND_SERVICE_SPECIAL_USE` + tipe service.

---

## 2. Keputusan arsitektur ringkas

| Area | Keputusan | Alasan |
|---|---|---|
| Shell privileged | `core/ShizukuGate` (state) + `core/ShizukuShell` (exec via AIDL `IRemoteProcess`) | satu-satunya pintu privileged, ada state eksplisit, mudah diuji & diganti |
| Persistensi | **SQLite via `SQLiteOpenHelper`** (`data/AppDatabase`), bukan Room | Room butuh KSP + plugin version match yang **tidak bisa diverifikasi** di sandbox tanpa Maven; SQLite = nol dependency baru & pasti tersedia di minSdk 24. Detail `DECISIONS.md` §D3 |
| UI baru | View/XML + viewBinding + custom view Kotlin (`design/`) | konsisten dengan stack repo, tanpa migrasi Compose |
| Tweak engine | `game/Tweak` interface + `TweakRegistry`; UI digenerate dari registry | menambah tweak tanpa menyentuh UI |
| Capability check | setiap tweak punya `isSupported()` yang **benar-benar memprobe** device (read-back / presence key / `supportedModes` / appops) | aturan “no placebo toggle” |
| Export/import | `org.json` (bundled Android) | nol dependency baru |
| Deteksi foreground | `UsageStatsManager.queryEvents` + `appops GET_USAGE_STATS` via shell | tidak butuh AccessibilityService (opsional) |

---

## 3. File yang akan disentuh / dibuat per fitur

### FASE 1 — Design system (`moe.shizuku.manager.design`)
Dibuat:
* `res/values/design_tokens.xml`, `res/values-night/design_tokens.xml` — warna (grouped bg, card, separator, accent, switch-on, destructive, label secondary 60%).
* `res/values/design_dimens.xml` — spacing 4/8/12/16/20/24, radius 10/12/16, row 44dp.
* `res/values/design_styles.xml` — LargeTitle 34sp bold, Title 22sp semibold, Body 17sp, Footnote 13sp, Caption 11sp (+tracking).
* `res/values/design_attrs.xml` — attrs `IosSettingsRow`.
* `design/Tokens.kt` — dp/sp, spring constants, haptic, `roundedBg()`.
* `design/IosSwitch.kt` — switch custom beranimasi + haptic.
* `design/SettingsRow.kt` — ikon kotak rounded 7dp, title/subtitle, trailing (value/chevron/switch).
* `design/InsetGroupedList.kt` — kartu grouped + separator inset 16dp 0.5dp + header/footer.
* `design/SegmentedControl.kt` — filter tabel / sort.
* `design/IosBottomSheet.kt` — grabber + detent + radius 16.
* `design/SearchBar.kt`, `design/EmptyStateView.kt`, `design/BannerView.kt`.
* `design/LargeTitleScaffold.kt` — large title mengecil saat scroll.
* `design/NavBar.kt` + `design/IosActivity.kt` — back chevron, judul center, transisi slide+fade, blur `RenderEffect` (31+) fallback solid, predictive back.
* `res/anim/ios_slide_in*.xml`, `res/anim/ios_fade*.xml`.
* `res/values/themes_ios.xml` — theme overlay agar token juga terpakai screen lama.

Diubah (adopsi design system ke screen existing, tanpa mengubah logika):
* `res/values/colors.xml` (tambah token turunan), `themes.xml` (overlay iOS di `Base.AppTheme.*`),
  `layout/appbar.xml` (title centering + chevron), `values/styles.xml` (Card/CardTitle/CardSummary → token).

### FASE 2 — Settings DB (`moe.shizuku.manager.settingdb`)
Dibuat:
* `SettingsTable.kt`, `SettingsValueType.kt`, `SettingsEntry.kt`, `DangerousKeys.kt`
* `SettingsRepository.kt` (read via ContentResolver → fallback `settingslist`; write ContentResolver → fallback `settings put`; delete = `settings delete`; grant `WRITE_SECURE_SETTINGS`)
* `SettingsDbViewModel.kt`, `SettingsDbActivity.kt`, `SettingsEntryAdapter.kt`, `SettingsEditSheet.kt`
* `SettingsHistorySheet.kt` (riwayat + undo), `SettingsTransfer.kt` (export/import JSON)
* `res/layout/settingsdb_activity.xml`, `item_setting_entry.xml`, `sheet_setting_edit.xml`, `sheet_settings_history.xml`
* `data/AppDatabase.kt`, `data/SettingsHistoryStore.kt`

### FASE 3 — App manager (`moe.shizuku.manager.appmgr`)
Dibuat:
* `AppEntry.kt`, `AppManagerRepository.kt` (force-stop, disable/enable, uninstall --user 0, clear data, clear cache, revoke permission, backup APK, App Info)
* `AppManagerViewModel.kt`, `AppManagerActivity.kt`, `AppListAdapter.kt`, `AppActionSheet.kt`, `BatchActionBar.kt`
* `res/layout/appmgr_activity.xml`, `item_app_entry.xml`, `sheet_app_actions.xml`

### FASE 4 — Per-game tweaks (`moe.shizuku.manager.game`)
Dibuat:
* `Tweak.kt` (`id/label/values/read/write/isSupported/requiresGameRestart`), `TweakRegistry.kt`, `SupportResult.kt`
* `tweak/TouchSpeedTweak.kt`, `tweak/RefreshRateTweak.kt`, `tweak/MsaaTweak.kt`, `tweak/DndTweak.kt`, `tweak/PerformanceModeTweak.kt`
* `GameProfile.kt`, `GameProfileStore.kt`, `GameProfileRepository.kt`
* `GameDetector.kt`, `GameWatcherService.kt` (FGS + notifikasi + quick toggle)
* `GameProfilesActivity.kt`, `GameProfileEditActivity.kt`, `TweakAdapter.kt`, `GameAppPickerSheet.kt`
* `res/layout/game_profiles_activity.xml`, `game_profile_edit_activity.xml`, `item_tweak.xml`, `item_game_profile.xml`
* `AndroidManifest.xml` — 3 activity + 1 service + permission `PACKAGE_USAGE_STATS`

### FASE 5 — Polish & verifikasi
* `.github/workflows/release.yml` (build `assembleRelease` dari clean, artifact + mapping)
* `README.md` (fitur + cara grant izin), `TESTING.md` (langkah test manual per fitur), `DECISIONS.md`

---

## 4. Urutan implementasi (commit per fase)
1. `docs: add PLAN.md` + `DECISIONS.md`  ← **fase 0**
2. `feat(design): iOS-like design system`   ← tema, token, komponen, adopsi theme-level
3. `feat(settingdb): settings database editor` + `feat(data): sqlite history store`
4. `feat(appmgr): app manager with batch actions`
5. `feat(game): per-game tweak profiles + watcher service`
6. `feat(home): entry points`, `ci: release workflow`, `docs: README + TESTING`

## 5. Definition of Done — status jujur
| Syarat | Status |
|---|---|
| `assembleRelease` sukses dari clean | **belum bisa dijalankan di sandbox** (tidak ada JDK/SDK; Maven/Google diblokir). Workflow `release.yml` disediakan untuk membuktikannya di CI |
| 3 fitur berfungsi nyata (bukan mock) | kode nyata + capability check nyata; butuh verifikasi di device (lihat `TESTING.md`) |
| Tidak ada regresi Shizuku existing | screen lama tidak diubah alurnya; hanya theme/token + item Home baru |
| Design system konsisten | dipakai penuh di screen baru; screen lama mengadopsi token lewat theme |
| Capability check | setiap tweak & aksi privileged punya check + alasan “tidak didukung” |
| PLAN/DECISIONS/TESTING | ada di repo |
