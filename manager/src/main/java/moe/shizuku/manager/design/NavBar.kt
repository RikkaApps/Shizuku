package moe.shizuku.manager.design

import android.content.Context
import android.util.AttributeSet
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import androidx.annotation.DrawableRes
import androidx.core.graphics.ColorUtils
import moe.shizuku.manager.R

/**
 * iOS-like navigation bar: back chevron on the leading edge, centered title,
 * optional trailing action, hairline separator that fades in when scrolled.
 *
 * The top window inset is applied with [applyTopInset] so the bar keeps a 44dp
 * content height below the status bar.
 */
class NavBar @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : FrameLayout(context, attrs, defStyleAttr) {

    private val backView = ImageView(context)
    private val titleView = TextView(context)
    private val rightContainer = FrameLayout(context)
    private val separatorView = View(context)

    private var onBackClickListener: (() -> Unit)? = null

    private var baseTitleAlpha = 1f

    init {
        val barHeight = Tokens.dimen(context, R.dimen.ios_nav_height)
        val touchTarget = Tokens.dimen(context, R.dimen.ios_touch_target)
        val horizontalPadding = Tokens.dimen(context, R.dimen.ios_nav_horizontal_padding)

        backView.setImageResource(R.drawable.ic_ios_chevron_left)
        backView.setColorFilter(Tokens.color(context, R.color.ios_accent))
        backView.setPadding(
            Tokens.dp(context, 10f),
            Tokens.dp(context, 10f),
            Tokens.dp(context, 10f),
            Tokens.dp(context, 10f)
        )
        backView.contentDescription = context.getString(R.string.ios_back)
        backView.setOnClickListener { onBackClickListener?.invoke() }
        addView(backView, LayoutParams(touchTarget, barHeight).apply {
            gravity = Gravity.START or Gravity.BOTTOM
            marginStart = Tokens.dp(context, 2f)
        })

        Tokens.applyFont(titleView, IosFont.HEADLINE, R.color.ios_label_primary)
        titleView.gravity = Gravity.CENTER_VERTICAL
        titleView.maxLines = 1
        titleView.ellipsize = android.text.TextUtils.TruncateAt.END
        titleView.gravity = Gravity.CENTER
        addView(titleView, LayoutParams(LayoutParams.WRAP_CONTENT, barHeight).apply {
            gravity = Gravity.CENTER_HORIZONTAL or Gravity.BOTTOM
            marginStart = touchTarget
            marginEnd = touchTarget
        })

        addView(rightContainer, LayoutParams(LayoutParams.WRAP_CONTENT, barHeight).apply {
            gravity = Gravity.END or Gravity.BOTTOM
            marginEnd = horizontalPadding
        })

        separatorView.setBackgroundColor(Tokens.color(context, R.color.ios_separator))
        separatorView.alpha = 0f
        addView(separatorView, LayoutParams(LayoutParams.MATCH_PARENT, 1).apply {
            gravity = Gravity.BOTTOM
        })

        setBackgroundColor(Tokens.color(context, R.color.ios_bg_nav))
    }

    fun applyTopInset(insetTop: Int) {
        setPadding(0, insetTop, 0, 0)
    }

    fun createActionButton(@DrawableRes iconRes: Int, description: CharSequence?): ImageView {
        val button = ImageView(context)
        button.setImageResource(iconRes)
        button.setColorFilter(Tokens.color(context, R.color.ios_accent))
        button.layoutParams = LayoutParams(
            Tokens.dimen(context, R.dimen.ios_touch_target),
            Tokens.dimen(context, R.dimen.ios_touch_target)
        )
        val padding = Tokens.dp(context, 11f)
        button.setPadding(padding, padding, padding, padding)
        button.contentDescription = description
        button.isClickable = true
        button.isFocusable = true
        button.background = selectableBackground()
        return button
    }

    private fun selectableBackground(): android.graphics.drawable.Drawable? {
        val value = android.util.TypedValue()
        if (!context.theme.resolveAttribute(android.R.attr.selectableItemBackgroundBorderless, value, true)) {
            return null
        }
        return if (value.resourceId != 0) androidx.core.content.ContextCompat.getDrawable(context, value.resourceId) else null
    }

    fun setTitle(title: CharSequence?) {
        titleView.text = title
    }

    /** 0 = hidden (large title visible), 1 = fully visible. */
    fun setTitleAlpha(alpha: Float) {
        titleView.alpha = (alpha * baseTitleAlpha).coerceIn(0f, 1f)
    }

    fun setBaseTitleAlpha(alpha: Float) {
        baseTitleAlpha = alpha.coerceIn(0f, 1f)
        titleView.alpha = baseTitleAlpha
    }

    fun setSeparatorAlpha(alpha: Float) {
        separatorView.alpha = alpha.coerceIn(0f, 1f)
    }

    fun setBackVisible(visible: Boolean) {
        backView.visibility = if (visible) VISIBLE else GONE
    }

    fun setOnBackClickListener(listener: (() -> Unit)?) {
        onBackClickListener = listener
    }

    fun setRightView(view: View?) {
        rightContainer.removeAllViews()
        if (view != null) {
            rightContainer.addView(
                view,
                LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.MATCH_PARENT).apply {
                    gravity = Gravity.CENTER_VERTICAL or Gravity.END
                }
            )
        }
    }

    /** Makes the bar translucent (frosted look) on API 31+, solid otherwise. */
    fun setTranslucent(enabled: Boolean) {
        val color = if (enabled && BlurCompat.isBlurSupported()) {
            Tokens.color(context, R.color.ios_bg_nav_translucent)
        } else {
            Tokens.color(context, R.color.ios_bg_nav)
        }
        setBackgroundColor(color)
    }

    /** Utility for callers that want a flat translucent scrim colour. */
    fun frostedColor(alpha: Int): Int =
        ColorUtils.setAlphaComponent(Tokens.color(context, R.color.ios_bg_nav), alpha)
}
