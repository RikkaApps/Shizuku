# Shizuku

## Background

When developing apps that requires root, the most common method is to run some commands in the su shell. For example, there is an app that uses the `pm enable/disable` command to enable/disable components.

This method has very big disadvantages:

1. **Extremely slow** (Multiple process creation)
2. Needs to process texts (**Super unreliable**)
3. The possibility is limited to available commands
4. Even if ADB has sufficient permissions, the app requires root privileges to run

Shizuku uses a completely different way. See detailed description below.

## User guide & Download

<https://shizuku.rikka.app/>

## Tambahan di fork ini (ShizukuLKM)

Fork ini menambahkan tiga fitur admin dan redesign UI bergaya iOS di atas Shizuku
yang asli. Semua operasi privileged tetap lewat Shizuku (`ShizukuGate`), tidak ada
root tambahan, dan setiap kontrol punya capability check nyata.

| Fitur | Apa yang bisa dilakukan |
|---|---|
| **Settings database** | Baca/ubah/hapus key `system`, `secure`, `global`; pencarian instan; validasi tipe; proteksi key berbahaya dengan konfirmasi; ekspor/impor JSON; riwayat perubahan + undo (hanya penulisan yang sukses) |
| **App manager** | Cari/urutkan app (nama, ukuran APK, terakhir dipakai), hentikan paksa, aktif/nonaktifkan, `pm uninstall --user`, bersihkan data, bersihkan cache saja (`pm clear --cache-only`), cabut izin runtime, backup APK, App info, plus aksi massal dari mode pilih |
| **Per-game tweaks** | Profil per game dengan tweak yang digenerate dari registry (`Tweak`): touch speed, refresh rate, 4x MSAA, Do Not Disturb, performance mode vendor. Foreground service mendeteksi game lewat `UsageStatsManager` dan mengembalikan nilai saat game ditutup |

Izin yang ditambahkan ke manifest: `PACKAGE_USAGE_STATS` dan
`FOREGROUND_SERVICE_SPECIAL_USE` (watcher). `WRITE_SECURE_SETTINGS` sudah ada sejak
awal dan tetap diperlukan untuk editor setting.

Dokumentasi: [`PLAN.md`](PLAN.md) (audit + rencana), [`DECISIONS.md`](DECISIONS.md)
(alasan teknis tiap keputusan), [`TESTING.md`](TESTING.md) (langkah uji manual).
Build release otomatis lewat `.github/workflows/release.yml` saat push tag `v*`.

### Prasyarat fitur baru

1. Shizuku service aktif (root/ADB) dan izin Shizuku diberikan.
2. `WRITE_SECURE_SETTINGS` — aplikasi menawarkan grant otomatis lewat Shizuku.
3. Akses *Usage access* — tombol **Izinkan** di App Manager / Game Profiles
   (setara `appops set moe.shizuku.privileged.api GET_USAGE_STATS allow`).
4. Android 11+ untuk tweak refresh rate; tweak lain punya fallback "tidak didukung".

## How does Shizuku work?

First, we need to talk about how app use system APIs. For example, if the app wants to get installed apps, we all know we should use `PackageManager#getInstalledPackages()`. This is actually an interprocess communication (IPC) process of the app process and system server process, just the Android framework did the inner works for us.

Android uses `binder` to do this type of IPC. `Binder` allows the server-side to learn the uid and pid of the client-side, so that the system server can check if the app has the permission to do the operation.

Usually, if there is a "manager" (e.g., `PackageManager`) for apps to use, there should be a "service" (e.g., `PackageManagerService`) in the system server process. We can simply think if the app holds the `binder` of the "service", it can communicate with the "service". The app process will receive binders of system services on start.

Shizuku guides users to run a process, Shizuku server, with root or ADB first. When the app starts, the `binder` to Shizuku server will also be sent to the app.

The most important feature Shizuku provides is something like be a middle man to receive requests from the app, sent them to the system server, and send back the results. You can see the `transactRemote` method in `rikka.shizuku.server.ShizukuService` class, and `moe.shizuku.api.ShizukuBinderWrapper` class for the detail.

So, we reached our goal, to use system APIs with higher permission. And to the app, it is almost identical to the use of system APIs directly.

## Developer guide

### API & sample

https://github.com/RikkaApps/Shizuku-API

### Migrating from pre-v11

> Existing applications still works, of course.

https://github.com/RikkaApps/Shizuku-API#migration-guide-for-existing-applications-use-shizuku-pre-v11

### Attention

1. ADB permissions are limited

   ADB has limited permissions and different on various system versions. You can see permissions granted to ADB [here](https://github.com/aosp-mirror/platform_frameworks_base/blob/master/packages/Shell/AndroidManifest.xml).

   Before calling the API, you can use `ShizukuService#getUid` to check if Shizuku is running user ADB, or use `ShizukuService#checkPermission` to check if the server has sufficient permissions.

2. Hidden API limitation from Android 9

   As of Android 9, the usage of the hidden APIs is limited for normal apps. Please use other methods (such as <https://github.com/LSPosed/AndroidHiddenApiBypass>).

3. Android 8.0 & ADB

   At present, the way Shizuku service gets the app process is to combine `IActivityManager#registerProcessObserver` and `IActivityManager#registerUidObserver` (26+) to ensure that the app process will be sent when the app starts. However, on API 26, ADB lacks permissions to use `registerUidObserver`, so if you need to use Shizuku in a process that might not be started by an Activity, it is recommended to trigger the send binder by starting a transparent activity.

4. Direct use of `transactRemote` requires attention

   * The API may be different under different Android versions, please be sure to check it carefully. Also, the `android.app.IActivityManager` has the aidl form in API 26 and later, and `android.app.IActivityManager$Stub` exists only on API 26.

   * `SystemServiceHelper.getTransactionCode` may not get the correct transaction code, such as `android.content.pm.IPackageManager$Stub.TRANSACTION_getInstalledPackages` does not exist on API 25 and there is `android.content.pm.IPackageManager$Stub.TRANSACTION_getInstalledPackages_47` (this situation has been dealt with, but it is not excluded that there may be other circumstances). This problem is not encountered with the `ShizukuBinderWrapper` method.

## Developing Shizuku itself

### Build

- Clone with `git clone --recurse-submodules`
- Run gradle task `:manager:assembleDebug` or `:manager:assembleRelease`

The `:manager:assembleDebug` task generates a debuggable server. You can attach a debugger to `shizuku_server` to debug the server. Be aware that, in Android Studio, "Run/Debug configurations" - "Always install with package manager" should be checked, so that the server will use the latest code.

## License

All code files in this project are licensed under Apache 2.0

Under Apache 2.0 section 6, specifically:

* You are **FORBIDDEN** to use `manager/src/main/res/mipmap*/ic_launcher*.png` image files, unless for displaying Shizuku itself.

* You are **FORBIDDEN** to use `Shizuku` as app name or use `moe.shizuku.privileged.api` as application id or declare `moe.shizuku.manager.permission.*` permission.
