# Submodule patches

The `api` submodule is pinned to an upstream commit. Until these changes are
released in `RikkaApps/Shizuku-API`, they are applied from this directory before
the build:

- `RishConfig.java` — fall back to `System.loadLibrary("rish")` when an Android
  16+ nativeloader namespace rejects the absolute library path.
- `UserService.java` — do not create an `Application` in the user service helper
  process; this avoids OEM `LoadedApk.makeApplication` crashes and network
  security configuration conflicts.

The files are full replacements for the corresponding files under `api/` and are
copied into place by the `applySubmodulePatches` Gradle task.
