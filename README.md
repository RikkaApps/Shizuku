# Huzuku

A fork of [Shizuku](https://github.com/RikkaApps/Shizuku) for Huawei devices. Uninstall the official Shizuku app before installing Huzuku: both declare the same API permission, so Android does not allow them side by side.

This project is to write a fix for the following issue: adb gets reset after unplugging your device and Shizuku stops.

## How to make it work (Huawei/EMUI/HarmonyOS 2-4.3)
1. Plug your device in your computer. Make sure to have USB Debugging and ADB in Charge Only mode enabled.
2. Open a Terminal window and execute the following command: `adb tcpip 5555`
3. Enable automatic recovery.
4. Execute the command given in Huzuku
5. Unplug. Huzuku will stop before picking up again and restarting.

Please read below what it does to understand the risks and info! <br>
Huzuku still works like normal Shizuku on non EMUI or HarmonyOS devices.

## Automatic recovery on Huawei devices

On Huawei devices (EMUI and HarmonyOS before NEXT), the home screen shows a card that lets you turn on automatic recovery. While it is on, a foreground service watches the Huzuku server and, if it exits, reconnects to ADB at `127.0.0.1:5555` and starts it again.

1. Connect the device to a computer and run `adb tcpip 5555`.
2. Open the app and tap **Enable recovery** on the Huawei card.

To stop it, use **Stop recovery** on the card or in the ongoing notification. If you hid the card, turn on **Settings > Startup > Show Huawei recovery card** to bring it back.

Things to know:

- `adb tcpip 5555` may expose ADB to other devices on the network. Use trusted networks and keep ADB authorization enabled. The app does not open the port or disable authorization itself.
- After a reboot the port is closed, so run `adb tcpip 5555` again.
- EMUI may still stop the foreground service. Allow the app to run in the background in the system settings.

## Names that still say "Shizuku"

The app is called Huzuku, but some hooks and internal names keep the old Shizuku name. These are things that cannot be changed without breaking compatibility:

- The API permission `moe.shizuku.manager.permission.API_V23`, the `moe.shizuku.privileged.api.intent.extra.BINDER` key, the `moe.shizuku.client.*` metadata and the `.shizuku` provider suffix. Apps that support Shizuku have these built in and could not connect if they were renamed.
- The `rikka.shizuku.*` and `moe.shizuku.*` code packages and classes. They are shared with the Shizuku API library or follow the original source code, so that upstream fixes can still be merged.
- Internal process, file and intent names such as `shizuku_server`, `libshizuku.so`, `rish_shizuku.dex` and `rikka.shizuku.intent.action.REQUEST_BINDER`. The server, starter and `rish` use them to find each other.

Messages about "legacy Shizuku", links to the Shizuku documentation, and the original README and license below also keep the name, because they refer to the original project.

Here is the original README.md:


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
