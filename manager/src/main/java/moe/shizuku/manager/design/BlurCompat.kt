package moe.shizuku.manager.design

import android.graphics.RenderEffect
import android.graphics.Shader
import android.os.Build
import android.view.View
import android.widget.FrameLayout
import androidx.annotation.RequiresApi

/**
 * Backdrop blur helper.
 *
 * A real "blur what is behind me" effect would require drawing the content twice;
 * on API 31+ we therefore use a translucent layer for the navigation bar (frosted
 * look) and expose [applyBlur] for surfaces where blurring the view's own content
 * is the intended effect (sheet scrims, header images). On older versions every
 * caller falls back to a solid colour — the API is the same, only the visual differs.
 */
object BlurCompat {

    fun isBlurSupported(): Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S

    fun applyBlur(view: View, radiusPx: Float) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            BlurImpl.apply(view, radiusPx)
        }
    }

    fun clearBlur(view: View) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            BlurImpl.clear(view)
        }
    }

    fun makeTranslucentBar(container: FrameLayout, color: Int) {
        container.setBackgroundColor(color)
    }

    @RequiresApi(Build.VERSION_CODES.S)
    private object BlurImpl {
        fun apply(view: View, radiusPx: Float) {
            view.setRenderEffect(
                RenderEffect.createBlurEffect(radiusPx, radiusPx, Shader.TileMode.CLAMP)
            )
        }

        fun clear(view: View) {
            view.setRenderEffect(null)
        }
    }
}
