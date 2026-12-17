package moe.shizuku.manager.design

import android.content.Context
import android.util.AttributeSet
import android.view.Gravity
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.annotation.ColorRes
import androidx.annotation.DrawableRes
import moe.shizuku.manager.R

enum class BannerSeverity(
    @ColorRes val backgroundRes: Int,
    @ColorRes val tintRes: Int,
    @DrawableRes val iconRes: Int
) {
    INFO(R.color.ios_banner_info_bg, R.color.ios_accent, R.drawable.ic_ios_info),
    SUCCESS(R.color.ios_banner_success_bg, R.color.ios_green, R.drawable.ic_ios_check),
    WARNING(R.color.ios_banner_warning_bg, R.color.ios_orange, R.drawable.ic_ios_warning),
    ERROR(R.color.ios_banner_error_bg, R.color.ios_destructive, R.drawable.ic_ios_warning)
}

/**
 * Inline banner for permission state, capability warnings and write errors.
 * Never used for silent failures: an error message must always be readable in place.
 */
class BannerView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : LinearLayout(context, attrs, defStyleAttr) {

    private val iconView = ImageView(context)
    private val titleView = TextView(context)
    private val messageView = TextView(context)
    private val actionView = TextView(context)

    var onActionClickListener: (() -> Unit)? = null

    init {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        val padding = Tokens.dimen(context, R.dimen.ios_space_3)
        setPadding(padding, padding, padding, padding)
        background = Tokens.roundedBackground(
            Tokens.color(context, R.color.ios_banner_info_bg),
            Tokens.dimenF(context, R.dimen.ios_radius_control)
        )

        iconView.setColorFilter(Tokens.color(context, R.color.ios_accent))
        iconView.importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        addView(iconView, LayoutParams(Tokens.dp(context, 20f), Tokens.dp(context, 20f)).apply {
            topMargin = Tokens.dp(context, 1f)
            marginEnd = Tokens.dimen(context, R.dimen.ios_space_2)
        })

        val textContainer = LinearLayout(context)
        textContainer.orientation = VERTICAL
        textContainer.layoutParams = LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f)

        Tokens.applyFont(titleView, IosFont.SUBHEAD, R.color.ios_label_primary)
        Tokens.applyFont(messageView, IosFont.FOOTNOTE, R.color.ios_label_secondary)
        textContainer.addView(titleView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        textContainer.addView(messageView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        addView(textContainer)

        Tokens.applyFont(actionView, IosFont.SUBHEAD, R.color.ios_accent)
        actionView.setPadding(
            Tokens.dimen(context, R.dimen.ios_space_2),
            Tokens.dimen(context, R.dimen.ios_space_1),
            Tokens.dimen(context, R.dimen.ios_space_1),
            Tokens.dimen(context, R.dimen.ios_space_1)
        )
        actionView.visibility = GONE
        actionView.setOnClickListener { onActionClickListener?.invoke() }
        addView(actionView, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))

        visibility = GONE
    }

    fun show(
        severity: BannerSeverity,
        title: CharSequence?,
        message: CharSequence,
        actionText: CharSequence? = null,
        onAction: (() -> Unit)? = null
    ) {
        background = Tokens.roundedBackground(
            Tokens.color(context, severity.backgroundRes),
            Tokens.dimenF(context, R.dimen.ios_radius_control)
        )
        iconView.setImageResource(severity.iconRes)
        iconView.setColorFilter(Tokens.color(context, severity.tintRes))

        if (title.isNullOrEmpty()) {
            titleView.text = null
            titleView.visibility = GONE
        } else {
            titleView.text = title
            titleView.visibility = VISIBLE
        }
        messageView.text = message
        messageView.visibility = if (message.isEmpty()) GONE else VISIBLE

        onActionClickListener = onAction
        if (actionText.isNullOrEmpty() || onAction == null) {
            actionView.text = null
            actionView.visibility = GONE
        } else {
            actionView.text = actionText
            actionView.visibility = VISIBLE
        }
        visibility = VISIBLE
    }

    fun hide() {
        visibility = GONE
    }

    /** Shows the banner and hides it again after [delayMs] unless replaced. */
    fun showTransient(
        severity: BannerSeverity,
        title: CharSequence?,
        message: CharSequence,
        delayMs: Long = 4000L
    ) {
        show(severity, title, message)
        postDelayed({
            if (visibility == VISIBLE) {
                hide()
            }
        }, delayMs)
    }

    /** Adds a top/bottom margin in dp, used when the banner sits inside a page layout. */
    fun withVerticalMargin(dp: Int) {
        val params = layoutParams as? MarginLayoutParams ?: return
        params.topMargin = Tokens.dp(context, dp.toFloat())
        params.bottomMargin = params.topMargin
        layoutParams = params
    }

    val isShowing: Boolean
        get() = visibility == View.VISIBLE
}
