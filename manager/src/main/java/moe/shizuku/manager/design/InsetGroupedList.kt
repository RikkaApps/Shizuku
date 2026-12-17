package moe.shizuku.manager.design

import android.content.Context
import android.util.AttributeSet
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import moe.shizuku.manager.R

/**
 * Inset grouped list (the classic iOS settings container):
 *
 * ```
 * SECTION HEADER (uppercase footnote, 16dp inset)
 * ┌──────────────────────────────┐  card: background, radius 12dp
 * │ row                          │
 * ├ ─ ─ separator 0.5dp ─ ─ ─ ─ ─┤  inset 16dp (57dp when the row has an icon)
 * │ row                          │
 * └──────────────────────────────┘
 * footer text (footnote)
 * ```
 *
 * Add rows with [addRow]; the card background, clipping and separators are managed here.
 */
class InsetGroupedList @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : LinearLayout(context, attrs, defStyleAttr) {

    private var previousRowHasIcon = false

    private val headerView = TextView(context)
    private val card = LinearLayout(context)
    private val footerView = TextView(context)

    init {
        orientation = VERTICAL

        headerView.visibility = GONE
        Tokens.applyFont(headerView, IosFont.FOOTNOTE, R.color.ios_label_secondary)
        headerView.letterSpacing = 0.03f
        headerView.setPadding(
            Tokens.dimen(context, R.dimen.ios_row_padding_start),
            Tokens.dimen(context, R.dimen.ios_space_4),
            Tokens.dimen(context, R.dimen.ios_row_padding_start),
            Tokens.dimen(context, R.dimen.ios_space_2)
        )
        addView(headerView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))

        card.orientation = VERTICAL
        card.background = Tokens.roundedBackground(
            Tokens.color(context, R.color.ios_bg_card),
            Tokens.dimenF(context, R.dimen.ios_radius_card)
        )
        card.clipToOutline = true
        addView(
            card,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                marginStart = Tokens.dimen(context, R.dimen.ios_space_4)
                marginEnd = Tokens.dimen(context, R.dimen.ios_space_4)
            }
        )

        footerView.visibility = GONE
        Tokens.applyFont(footerView, IosFont.FOOTNOTE, R.color.ios_label_secondary)
        footerView.setPadding(
            Tokens.dimen(context, R.dimen.ios_row_padding_start),
            Tokens.dimen(context, R.dimen.ios_space_2),
            Tokens.dimen(context, R.dimen.ios_row_padding_start),
            Tokens.dimen(context, R.dimen.ios_space_2)
        )
        addView(footerView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
    }

    fun setHeader(text: CharSequence?) {
        if (text.isNullOrEmpty()) {
            headerView.text = null
            headerView.visibility = GONE
        } else {
            headerView.text = text.toString().uppercase()
            headerView.visibility = VISIBLE
        }
    }

    fun setFooter(text: CharSequence?) {
        if (text.isNullOrEmpty()) {
            footerView.text = null
            footerView.visibility = GONE
        } else {
            footerView.text = text
            footerView.visibility = VISIBLE
        }
    }

    fun addRow(row: SettingsRow) {
        if (card.childCount > 0) {
            card.addView(createSeparator(previousRowHasIcon))
        }
        card.addView(row, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        previousRowHasIcon = row.hasIcon
    }

    /** Adds an arbitrary view (banner, segmented control, custom content) inside the card. */
    fun addCustomView(view: View) {
        if (card.childCount > 0) {
            card.addView(createSeparator(previousRowHasIcon))
        }
        card.addView(view, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        previousRowHasIcon = false
    }

    fun clearRows() {
        card.removeAllViews()
        previousRowHasIcon = false
    }

    fun rowCount(): Int = card.childCount

    private fun createSeparator(insetForIcon: Boolean): View {
        val separator = View(context)
        separator.setBackgroundColor(Tokens.color(context, R.color.ios_separator))
        separator.layoutParams = LayoutParams(
            LayoutParams.MATCH_PARENT,
            Tokens.dimen(context, R.dimen.ios_separator_height).coerceAtLeast(1)
        ).apply {
            marginStart = Tokens.dimen(
                context,
                if (insetForIcon) R.dimen.ios_separator_inset_with_icon else R.dimen.ios_separator_inset
            )
        }
        return separator
    }
}
