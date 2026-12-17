package moe.shizuku.manager.design

import android.content.Context
import android.util.AttributeSet
import android.view.Gravity
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.annotation.DrawableRes
import moe.shizuku.manager.R

/**
 * Centered empty / loading / error placeholder.
 * Uses the same typography as the rest of the design system instead of ad hoc TextViews.
 */
class EmptyStateView @JvmOverloads constructor(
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
        orientation = VERTICAL
        gravity = Gravity.CENTER
        val padding = Tokens.dimen(context, R.dimen.ios_space_6)
        setPadding(padding, padding, padding, padding)

        iconView.setColorFilter(Tokens.color(context, R.color.ios_label_tertiary))
        iconView.importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        addView(iconView, LayoutParams(Tokens.dp(context, 44f), Tokens.dp(context, 44f)))

        Tokens.applyFont(titleView, IosFont.HEADLINE, R.color.ios_label_primary)
        titleView.gravity = Gravity.CENTER
        addView(titleView, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
            topMargin = Tokens.dimen(context, R.dimen.ios_space_3)
        })

        Tokens.applyFont(messageView, IosFont.FOOTNOTE, R.color.ios_label_secondary)
        messageView.gravity = Gravity.CENTER
        addView(messageView, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
            topMargin = Tokens.dimen(context, R.dimen.ios_space_1)
        })

        Tokens.applyFont(actionView, IosFont.SUBHEAD, R.color.ios_accent)
        actionView.gravity = Gravity.CENTER
        actionView.setPadding(
            Tokens.dimen(context, R.dimen.ios_space_3),
            Tokens.dimen(context, R.dimen.ios_space_2),
            Tokens.dimen(context, R.dimen.ios_space_3),
            Tokens.dimen(context, R.dimen.ios_space_2)
        )
        actionView.visibility = GONE
        actionView.setOnClickListener { onActionClickListener?.invoke() }
        addView(actionView, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
            topMargin = Tokens.dimen(context, R.dimen.ios_space_2)
        })

        visibility = GONE
    }

    fun show(
        @DrawableRes iconRes: Int,
        title: CharSequence,
        message: CharSequence? = null,
        actionText: CharSequence? = null,
        onAction: (() -> Unit)? = null
    ) {
        iconView.setImageResource(iconRes)
        titleView.text = title
        messageView.text = message
        messageView.visibility = if (message.isNullOrEmpty()) GONE else VISIBLE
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
}
