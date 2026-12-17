package moe.shizuku.manager.design

import android.app.Activity
import android.content.Intent
import android.content.res.Configuration
import android.os.Build
import android.os.Bundle
import androidx.annotation.RequiresApi
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsControllerCompat
import moe.shizuku.manager.R
import moe.shizuku.manager.app.AppActivity
import rikka.core.util.ResourceUtils

/**
 * Base activity for the new iOS-like screens.
 *
 * Responsibilities: edge-to-edge layout, light/dark system bar icons, the
 * [IosScaffold] chrome, and slide + fade activity transitions (with the
 * platform back navigation transition on API 34+ so predictive back animates).
 */
abstract class IosActivity : AppActivity() {

    protected lateinit var scaffold: IosScaffold
        private set

    @Suppress("DEPRECATION")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.statusBarColor = android.graphics.Color.TRANSPARENT
        window.navigationBarColor = android.graphics.Color.TRANSPARENT

        val controller = WindowInsetsControllerCompat(window, window.decorView)
        val night = isNightMode()
        controller.isAppearanceLightStatusBars = !night
        controller.isAppearanceLightNavigationBars = !night

        scaffold = IosScaffold(this)
        super.setContentView(scaffold.root)

        scaffold.navBar.setOnBackClickListener { onBackPressedDispatcher.onBackPressed() }
        applyPlatformTransitions()
    }

    private fun isNightMode(): Boolean =
        ResourceUtils.isNightMode(resources.configuration) ||
            (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES

    @RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
    private fun applyUpsideDownCakeTransitions() {
        overrideActivityTransition(
            Activity.OVERRIDE_TRANSITION_OPEN,
            R.anim.ios_slide_in_right,
            R.anim.ios_fade_out
        )
        overrideActivityTransition(
            Activity.OVERRIDE_TRANSITION_CLOSE,
            R.anim.ios_fade_in,
            R.anim.ios_slide_out_right
        )
    }

    private fun applyPlatformTransitions() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            applyUpsideDownCakeTransitions()
        }
    }

    @Suppress("DEPRECATION")
    override fun startActivity(intent: Intent) {
        super.startActivity(intent)
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            overridePendingTransition(R.anim.ios_slide_in_right, R.anim.ios_fade_out)
        }
    }

    @Suppress("DEPRECATION")
    override fun finish() {
        super.finish()
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            overridePendingTransition(R.anim.ios_fade_in, R.anim.ios_slide_out_right)
        }
    }
}
