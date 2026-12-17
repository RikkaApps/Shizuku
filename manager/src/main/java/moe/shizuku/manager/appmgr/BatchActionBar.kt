package moe.shizuku.manager.appmgr

import android.content.Context
import android.util.AttributeSet
import android.view.Gravity
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import moe.shizuku.manager.R
import moe.shizuku.manager.design.IosFont
import moe.shizuku.manager.design.Tokens

/**
 * Bottom bar shown while apps are multi-selected: force stop / disable / clear cache
 * for the whole selection, plus a way out of the selection mode.
 */
class BatchActionBar @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : LinearLayout(context, attrs, defStyleAttr) {

    private val countView = TextView(context)
    private val forceStopView = TextView(context)
    private val disableView = TextView(context)
    private val clearCacheView = TextView(context)

    var onForceStop: (() -> Unit)? = null
    var onDisable: (() -> Unit)? = null
    var onClearCache: (() -> Unit)? = null
    var onClearSelection: (() -> Unit)? = null

    init {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        val horizontal = Tokens.dimen(context, R.dimen.ios_space_4)
        val vertical = Tokens.dimen(context, R.dimen.ios_space_2)
        setPadding(horizontal, vertical, horizontal, vertical)
        background = Tokens.roundedBackground(
            Tokens.color(context, R.color.ios_bg_card),
            Tokens.dimenF(context, R.dimen.ios_radius_card)
        )
        elevation = Tokens.dpF(context, 8f)

        Tokens.applyFont(countView, IosFont.SUBHEAD, R.color.ios_label_primary)
        addView(countView, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))

        addAction(forceStopView, R.string.appmgr_batch_force_stop) { onForceStop?.invoke() }
        addAction(disableView, R.string.appmgr_batch_disable) { onDisable?.invoke() }
        addAction(clearCacheView, R.string.appmgr_batch_clear_cache) { onClearCache?.invoke() }

        val close = ImageView(context)
        close.setImageResource(R.drawable.ic_ios_close)
        close.setColorFilter(Tokens.color(context, R.color.ios_label_secondary))
        close.contentDescription = context.getString(R.string.appmgr_batch_clear)
        val closePadding = Tokens.dp(context, 8f)
        close.setPadding(closePadding, closePadding, closePadding, closePadding)
        close.setOnClickListener { onClearSelection?.invoke() }
        addView(
            close,
            LayoutParams(
                Tokens.dimen(context, R.dimen.ios_touch_target),
                Tokens.dimen(context, R.dimen.ios_touch_target)
            )
        )

        visibility = GONE
    }

    private fun addAction(view: TextView, labelRes: Int, onClick: () -> Unit) {
        Tokens.applyFont(view, IosFont.FOOTNOTE, R.color.ios_accent)
        view.text = context.getString(labelRes)
        view.gravity = Gravity.CENTER
        val horizontal = Tokens.dimen(context, R.dimen.ios_space_2)
        val vertical = Tokens.dimen(context, R.dimen.ios_space_2)
        view.setPadding(horizontal, vertical, horizontal, vertical)
        view.minimumHeight = Tokens.dimen(context, R.dimen.ios_touch_target)
        view.isClickable = true
        view.setOnClickListener { onClick.invoke() }
        addView(view, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
    }

    fun setCount(count: Int) {
        countView.text = context.getString(R.string.appmgr_batch_title, count)
        visibility = if (count > 0) VISIBLE else GONE
    }

    fun setDisableLabel(enabled: Boolean) {
        disableView.text = context.getString(
            if (enabled) R.string.appmgr_batch_disable else R.string.appmgr_action_enable
        )
    }
}
