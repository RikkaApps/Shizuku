package moe.shizuku.manager.design

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.Drawable
import android.util.AttributeSet
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.annotation.ColorRes
import androidx.annotation.DrawableRes
import androidx.core.content.ContextCompat
import moe.shizuku.manager.R

/**
 * iOS-like settings row.
 *
 * `[colored 29dp icon box] Title / subtitle .......... value  chevron | switch`
 *
 * Built programmatically so that every measurement comes from the design tokens.
 * All setters are safe to call repeatedly (recycler rebinding, capability probing).
 */
class SettingsRow @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : LinearLayout(context, attrs, defStyleAttr) {

    private val iconView = ImageView(context)
    private val titleView = TextView(context)
    private val subtitleView = TextView(context)
    private val valueView = TextView(context)
    private val chevronView = ImageView(context)
    private val switchView = IosSwitch(context)
    private val textContainer = LinearLayout(context)
    private val trailingContainer = LinearLayout(context)

    /** Optional stable id, used by list adapters. */
    var rowId: String? = null

    private var baseBackground: Drawable? = null

    val hasIcon: Boolean
        get() = iconView.visibility == VISIBLE

    val switch: IosSwitch
        get() = switchView

    init {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        minimumHeight = Tokens.dimen(context, R.dimen.ios_row_min_height)
        setPadding(
            Tokens.dimen(context, R.dimen.ios_row_padding_start),
            Tokens.dimen(context, R.dimen.ios_row_padding_vertical),
            Tokens.dimen(context, R.dimen.ios_row_padding_start),
            Tokens.dimen(context, R.dimen.ios_row_padding_vertical)
        )
        selectableBackground()?.let {
            baseBackground = it
            background = it
        }

        // Icon box
        val iconSize = Tokens.dimen(context, R.dimen.ios_icon_box_size)
        val iconPadding = Tokens.dimen(context, R.dimen.ios_icon_size).let { size -> (iconSize - size) / 2 }
        iconView.layoutParams = LayoutParams(iconSize, iconSize).apply {
            marginEnd = Tokens.dimen(context, R.dimen.ios_icon_gap)
        }
        iconView.setPadding(iconPadding, iconPadding, iconPadding, iconPadding)
        iconView.scaleType = ImageView.ScaleType.FIT_CENTER
        iconView.visibility = GONE
        iconView.importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        addView(iconView)

        // Title / subtitle
        textContainer.orientation = VERTICAL
        textContainer.layoutParams = LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f)
        titleView.maxLines = 2
        Tokens.applyFont(titleView, IosFont.BODY, R.color.ios_label_primary)
        subtitleView.maxLines = 3
        Tokens.applyFont(subtitleView, IosFont.FOOTNOTE, R.color.ios_label_secondary)
        subtitleView.visibility = GONE
        textContainer.addView(titleView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        textContainer.addView(
            subtitleView,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                topMargin = Tokens.dp(context, 2f)
            }
        )
        addView(textContainer)

        // Trailing
        trailingContainer.orientation = HORIZONTAL
        trailingContainer.gravity = Gravity.CENTER_VERTICAL or Gravity.END
        trailingContainer.layoutParams = LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT)
        valueView.maxLines = 1
        valueView.gravity = Gravity.END
        Tokens.applyFont(valueView, IosFont.BODY, R.color.ios_label_secondary)
        valueView.visibility = GONE
        trailingContainer.addView(valueView, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))

        val chevronSize = Tokens.dp(context, 18f)
        chevronView.layoutParams = LayoutParams(chevronSize, chevronSize).apply {
            marginStart = Tokens.dp(context, 6f)
        }
        chevronView.setImageResource(R.drawable.ic_ios_chevron_right)
        chevronView.setColorFilter(Tokens.color(context, R.color.ios_chevron))
        chevronView.visibility = GONE
        chevronView.importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        trailingContainer.addView(chevronView)

        switchView.visibility = GONE
        switchView.layoutParams = LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
            marginStart = Tokens.dp(context, 8f)
        }
        trailingContainer.addView(switchView)

        addView(trailingContainer)
    }

    private fun selectableBackground(): Drawable? {
        val value = TypedValue()
        if (!context.theme.resolveAttribute(android.R.attr.selectableItemBackground, value, true)) {
            return null
        }
        return if (value.resourceId != 0) ContextCompat.getDrawable(context, value.resourceId) else null
    }

    fun setIcon(@DrawableRes iconRes: Int, @ColorRes backgroundColorRes: Int) {
        iconView.setImageResource(iconRes)
        iconView.setColorFilter(Color.WHITE)
        iconView.background = Tokens.roundedBackground(
            Tokens.color(context, backgroundColorRes),
            Tokens.dimenF(context, R.dimen.ios_radius_icon)
        )
        iconView.visibility = VISIBLE
    }

    /** App icons are shown as-is, without the coloured rounded box. */
    fun setIconDrawable(drawable: Drawable?) {
        if (drawable == null) {
            iconView.visibility = GONE
            return
        }
        iconView.background = null
        iconView.setColorFilter(null)
        iconView.setImageDrawable(drawable)
        iconView.visibility = VISIBLE
    }

    fun setTitle(title: CharSequence?) {
        titleView.text = title
        updateContentDescription()
    }

    fun setSubtitle(subtitle: CharSequence?) {
        if (subtitle.isNullOrEmpty()) {
            subtitleView.text = null
            subtitleView.visibility = GONE
        } else {
            subtitleView.text = subtitle
            subtitleView.visibility = VISIBLE
        }
        updateContentDescription()
    }

    fun setTitleColor(@ColorRes colorRes: Int) {
        titleView.setTextColor(Tokens.color(context, colorRes))
    }

    fun setValue(value: CharSequence?) {
        if (value.isNullOrEmpty()) {
            valueView.text = null
            valueView.visibility = GONE
        } else {
            valueView.text = value
            valueView.visibility = VISIBLE
        }
        updateContentDescription()
    }

    /** Multi-select highlight used by the app manager batch mode. */
    fun setHighlighted(highlighted: Boolean) {
        background = if (highlighted) {
            Tokens.roundedBackground(Tokens.color(context, R.color.ios_banner_info_bg), 0f)
        } else {
            baseBackground
        }
    }

    fun setTitleFont(font: IosFont) {
        Tokens.applyFont(titleView, font, R.color.ios_label_primary)
    }

    fun setValueFont(font: IosFont) {
        Tokens.applyFont(valueView, font, R.color.ios_label_secondary)
    }

    fun setValueColor(@ColorRes colorRes: Int) {
        valueView.setTextColor(Tokens.color(context, colorRes))
    }

    fun setSubtitleMonospace(enabled: Boolean) {
        subtitleView.typeface = if (enabled) {
            android.graphics.Typeface.MONOSPACE
        } else {
            android.graphics.Typeface.create("sans-serif", android.graphics.Typeface.NORMAL)
        }
    }

    fun setShowChevron(show: Boolean) {
        chevronView.visibility = if (show) VISIBLE else GONE
    }

    fun setShowSwitch(show: Boolean, checked: Boolean = false, listener: ((Boolean) -> Unit)? = null) {
        switchView.visibility = if (show) VISIBLE else GONE
        if (show) {
            switchView.setChecked(checked, animate = false, notify = false)
            switchView.onCheckedChangeListener = listener
        } else {
            switchView.onCheckedChangeListener = null
        }
    }

    /** Renders an unsupported / disabled row: dimmed, with the reason as subtitle. */
    fun setRowEnabled(enabled: Boolean, reason: CharSequence? = null) {
        isEnabled = enabled
        switchView.isEnabled = enabled
        alpha = if (enabled) 1f else 0.45f
        isClickable = enabled
        if (reason != null) {
            setSubtitle(reason)
        }
    }

    fun setOnRowClickListener(listener: (() -> Unit)?) {
        setOnClickListener(if (listener == null) null else View.OnClickListener { listener.invoke() })
    }

    private fun updateContentDescription() {
        val parts = ArrayList<CharSequence>(3)
        titleView.text?.let { parts.add(it) }
        subtitleView.text?.let { parts.add(it) }
        valueView.text?.let { parts.add(it) }
        contentDescription = parts.joinToString(", ")
    }
}
