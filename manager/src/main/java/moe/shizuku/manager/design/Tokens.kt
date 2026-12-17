package moe.shizuku.manager.design

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.util.TypedValue
import android.view.HapticFeedbackConstants
import android.view.View
import android.widget.TextView
import androidx.annotation.ColorRes
import androidx.annotation.DimenRes
import androidx.core.content.ContextCompat
import moe.shizuku.manager.R

/**
 * Design tokens for the iOS-like design system.
 *
 * Values mirror `res/values/design_*.xml`; the code constants exist for the
 * cases where a dimension or a color must be resolved before a view exists
 * (custom [View.onDraw], drawables built at runtime, ...).
 *
 * Rule: screens never hardcode a color, size or radius — they use [Tokens],
 * [IosFont] or the `@dimen/ios_*` / `@color/ios_*` resources.
 */
object Tokens {

    /** Spring parameters of the motion system. */
    const val SPRING_STIFFNESS = 300f
    const val SPRING_DAMPING = 30f

    /** Duration used for the equivalent critically damped curve. */
    const val ANIM_DURATION = 260L

    fun dp(context: Context, value: Float): Int =
        (value * context.resources.displayMetrics.density + 0.5f).toInt()

    fun dpF(context: Context, value: Float): Float =
        value * context.resources.displayMetrics.density

    fun dimen(context: Context, @DimenRes res: Int): Int = context.resources.getDimensionPixelSize(res)

    fun dimenF(context: Context, @DimenRes res: Int): Float = context.resources.getDimension(res)

    fun color(context: Context, @ColorRes res: Int): Int = ContextCompat.getColor(context, res)

    fun colorAttr(context: Context, attr: Int, fallback: Int): Int {
        val value = TypedValue()
        return if (context.theme.resolveAttribute(attr, value, true)) {
            if (value.resourceId != 0) ContextCompat.getColor(context, value.resourceId) else value.data
        } else {
            fallback
        }
    }

    fun stateList(normal: Int, pressed: Int): ColorStateList = ColorStateList(
        arrayOf(
            intArrayOf(android.R.attr.state_enabled, android.R.attr.state_pressed),
            intArrayOf(android.R.attr.state_enabled),
            intArrayOf()
        ),
        intArrayOf(pressed, normal, normal)
    )

    fun roundedBackground(color: Int, radiusPx: Float): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = radiusPx
            setColor(color)
        }

    fun roundedBackground(color: Int, radiusPx: Float, strokeWidthPx: Int, strokeColor: Int): GradientDrawable =
        roundedBackground(color, radiusPx).apply {
            setStroke(strokeWidthPx, strokeColor)
        }

    fun circleBackground(color: Int): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(color)
        }

    /** Light haptic tick, used by switches / segmented control / selection. */
    fun haptic(view: View) {
        view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
    }

    fun applyFont(textView: TextView, font: IosFont, @ColorRes colorRes: Int? = null) {
        textView.typeface = font.typeface
        textView.setTextSize(TypedValue.COMPLEX_UNIT_PX, textView.resources.getDimension(font.sizeRes))
        textView.letterSpacing = font.tracking
        textView.includeFontPadding = false
        if (colorRes != null) {
            textView.setTextColor(ContextCompat.getColor(textView.context, colorRes))
        }
    }
}

/**
 * Typography scale. Sizes are dimens so that they follow the user font scale.
 */
enum class IosFont(@DimenRes val sizeRes: Int, private val family: String, val tracking: Float) {
    LARGE_TITLE(R.dimen.ios_text_large_title, "sans-serif", -0.023f),
    TITLE(R.dimen.ios_text_title, "sans-serif-medium", -0.016f),
    HEADLINE(R.dimen.ios_text_headline, "sans-serif-medium", -0.014f),
    BODY(R.dimen.ios_text_body, "sans-serif", -0.014f),
    SUBHEAD(R.dimen.ios_text_subhead, "sans-serif", -0.008f),
    FOOTNOTE(R.dimen.ios_text_footnote, "sans-serif", -0.006f),
    CAPTION(R.dimen.ios_text_caption, "sans-serif", 0.06f);

    val typeface: Typeface
        get() = Typeface.create(family, Typeface.NORMAL)
}
