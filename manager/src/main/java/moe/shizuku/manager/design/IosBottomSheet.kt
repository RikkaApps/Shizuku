package moe.shizuku.manager.design

import android.content.Context
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import moe.shizuku.manager.R

/**
 * iOS-like modal sheet: grabber, 16dp top corners, title + optional message,
 * rows / custom content, then stacked actions (destructive actions in red).
 *
 * Detents are implemented with the Material behaviour: the sheet expands to its
 * content height and can be dragged to a peek height, skipping the collapsed state
 * (a sheet is never dismissed by a small drag, matching iOS).
 */
open class IosBottomSheet(context: Context) : BottomSheetDialog(context, R.style.Ios_BottomSheetDialog) {

    private val scrollView = ScrollView(context)
    private val column = LinearLayout(context)
    private val titleView = TextView(context)
    private val messageView = TextView(context)
    private val actionContainer = LinearLayout(context)

    /** Container for custom content placed between the message and the actions. */
    val content: LinearLayout = LinearLayout(context)

    init {
        scrollView.isFillViewport = true
        column.orientation = LinearLayout.VERTICAL
        column.setPadding(0, Tokens.dimen(context, R.dimen.ios_sheet_top_padding), 0, Tokens.dimen(context, R.dimen.ios_space_4))

        // Grabber
        val grabber = View(context)
        grabber.background = Tokens.roundedBackground(
            Tokens.color(context, R.color.ios_separator),
            Tokens.dpF(context, 3f)
        )
        column.addView(
            grabber,
            LinearLayout.LayoutParams(
                Tokens.dimen(context, R.dimen.ios_sheet_grabber_width),
                Tokens.dimen(context, R.dimen.ios_sheet_grabber_height)
            ).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                topMargin = Tokens.dimen(context, R.dimen.ios_space_2)
                bottomMargin = Tokens.dimen(context, R.dimen.ios_space_4)
            }
        )

        Tokens.applyFont(titleView, IosFont.TITLE, R.color.ios_label_primary)
        titleView.gravity = Gravity.CENTER
        titleView.visibility = View.GONE
        column.addView(titleView, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply {
            marginStart = Tokens.dimen(context, R.dimen.ios_space_5)
            marginEnd = Tokens.dimen(context, R.dimen.ios_space_5)
        })

        Tokens.applyFont(messageView, IosFont.FOOTNOTE, R.color.ios_label_secondary)
        messageView.gravity = Gravity.CENTER
        messageView.visibility = View.GONE
        column.addView(messageView, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply {
            marginStart = Tokens.dimen(context, R.dimen.ios_space_5)
            marginEnd = Tokens.dimen(context, R.dimen.ios_space_5)
            topMargin = Tokens.dimen(context, R.dimen.ios_space_2)
        })

        content.orientation = LinearLayout.VERTICAL
        column.addView(content, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply {
            topMargin = Tokens.dimen(context, R.dimen.ios_space_3)
        })

        actionContainer.orientation = LinearLayout.VERTICAL
        column.addView(actionContainer, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply {
            topMargin = Tokens.dimen(context, R.dimen.ios_space_2)
        })

        scrollView.addView(column, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.WRAP_CONTENT
        ))
        setContentView(scrollView)
    }

    fun setTitleText(title: CharSequence?) {
        if (title.isNullOrEmpty()) {
            titleView.visibility = View.GONE
        } else {
            titleView.text = title
            titleView.visibility = View.VISIBLE
        }
    }

    fun setMessageText(message: CharSequence?) {
        if (message.isNullOrEmpty()) {
            messageView.visibility = View.GONE
        } else {
            messageView.text = message
            messageView.visibility = View.VISIBLE
        }
    }

    /** Rounded grouped card inside the sheet, for rows. */
    fun addGroup(): InsetGroupedList {
        val group = InsetGroupedList(context)
        content.addView(group, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply {
            topMargin = Tokens.dimen(context, R.dimen.ios_space_2)
            bottomMargin = Tokens.dimen(context, R.dimen.ios_space_2)
        })
        return group
    }

    fun addAction(
        text: CharSequence,
        destructive: Boolean = false,
        enabled: Boolean = true,
        onClick: () -> Unit
    ): TextView {
        val action = TextView(context)
        action.text = text
        action.gravity = Gravity.CENTER
        action.minimumHeight = Tokens.dimen(context, R.dimen.ios_touch_target)
        action.setPadding(
            Tokens.dimen(context, R.dimen.ios_space_4),
            Tokens.dimen(context, R.dimen.ios_space_3),
            Tokens.dimen(context, R.dimen.ios_space_4),
            Tokens.dimen(context, R.dimen.ios_space_3)
        )
        Tokens.applyFont(
            action,
            IosFont.BODY,
            if (destructive) R.color.ios_destructive else R.color.ios_accent
        )
        action.isEnabled = enabled
        action.alpha = if (enabled) 1f else 0.45f
        action.setOnClickListener {
            dismiss()
            onClick.invoke()
        }
        actionContainer.addView(action, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ))
        return action
    }

    /** Binds the behaviour so the sheet opens expanded with a 25% detent. */
    fun configureBehavior(peekFraction: Float = 0.5f) {
        setOnShowListener {
            val sheet = findViewById<View>(com.google.android.material.R.id.design_bottom_sheet) ?: return@setOnShowListener
            val behavior = BottomSheetBehavior.from(sheet)
            behavior.isFitToContents = false
            behavior.skipCollapsed = true
            behavior.halfExpandedRatio = peekFraction.coerceIn(0.3f, 0.9f)
            behavior.isHideable = true
            behavior.state = BottomSheetBehavior.STATE_EXPANDED
        }
    }
}
