package moe.shizuku.manager

import android.app.Application
import android.content.Context
import android.content.res.Configuration
import android.os.Build
import androidx.appcompat.app.AppCompatDelegate
import com.topjohnwu.superuser.Shell
import moe.shizuku.manager.ktx.logd
import moe.shizuku.manager.starter.ServerWatchdog
import org.lsposed.hiddenapibypass.HiddenApiBypass
import rikka.material.app.LocaleDelegate
import rikka.shizuku.Shizuku

lateinit var application: ShizukuApplication

class ShizukuApplication : Application() {

    companion object {

        init {
            logd("ShizukuApplication", "init")

            Shell.setDefaultBuilder(Shell.Builder.create().setFlags(Shell.FLAG_REDIRECT_STDERR))
            if (Build.VERSION.SDK_INT >= 28) {
                HiddenApiBypass.setHiddenApiExemptions("")
            }
        }
    }

    private fun init(context: Context?) {
        ShizukuSettings.initialize(context)
        LocaleDelegate.systemLocale = ShizukuSettings.getSystemLocale()
        LocaleDelegate.defaultLocale = ShizukuSettings.getLocale()
        AppCompatDelegate.setDefaultNightMode(ShizukuSettings.getNightMode())
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        // The system language changed while the app runs: follow it, if the app follows the system.
        if (ShizukuSettings.isFollowingSystemLocale()) {
            LocaleDelegate.systemLocale = ShizukuSettings.getSystemLocale()
            LocaleDelegate.defaultLocale = LocaleDelegate.systemLocale
        }
    }

    override fun onCreate() {
        super.onCreate()
        application = this
        init(this)
        Shizuku.addBinderReceivedListenerSticky { ServerWatchdog.onServerStarted(this) }
        Shizuku.addBinderDeadListener { ServerWatchdog.checkSoon(this) }
    }

}
