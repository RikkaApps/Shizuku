package moe.shizuku.manager.utils

import android.os.Build
import android.os.SystemProperties

object HuaweiUtils {

    private const val TAG = "HuaweiUtils"

    // HarmonyOS NEXT dropped the Android app runtime entirely, so this app can't run there
    // and we don't need to exclude it explicitly. The brand/manufacturer check below is
    // enough — every EMUI and every pre-NEXT HarmonyOS build identifies as HUAWEI here.
    fun isHuawei(): Boolean {
        return Build.MANUFACTURER.equals("HUAWEI", ignoreCase = true)
            || Build.BRAND.equals("HUAWEI", ignoreCase = true)
    }

    // "ro.build.version.emui" exists on every EMUI build. HarmonyOS 2–4.x keeps it too
    // for compatibility. HarmonyOS NEXT drops it, but NEXT can't install this APK anyway.
    fun emuiVersion(): String? {
        val v = SystemProperties.get("ro.build.version.emui", "")
        return v.ifBlank { null }
    }
}
