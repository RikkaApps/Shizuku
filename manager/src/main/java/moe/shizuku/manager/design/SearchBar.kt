package moe.shizuku.manager.design

import android.content.Context
import android.text.Editable
import android.text.TextWatcher
import android.util.AttributeSet
import android.view.Gravity
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import androidx.annotation.ColorRes
import moe.shizuku.manager.R

/**
 * iOS-like search field: tinted rounded background, magnifier, inline clear button.
 * Real-time filtering is exposed through [setOnQueryChangedListener].
 */
class SearchBar @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : LinearLayout(context, attrs, defStyleAttr) {

    private val iconView = ImageView(context)
    private val clearView = ImageView(context)
    private val editText = EditText(context)

    private var queryListener: ((String) -> Unit)? = null

    init {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        background = Tokens.roundedBackground(
            Tokens.color(context, R.color.ios_fill_tertiary),
            Tokens.dimenF(context, R.dimen.ios_radius_control)
        )
        val verticalPadding = Tokens.dp(context, 8f)
        setPadding(verticalPadding, 0, verticalPadding, 0)
        minimumHeight = Tokens.dimen(context, R.dimen.ios_touch_target)

        val iconSize = Tokens.dp(context, 18f)
        iconView.setImageResource(R.drawable.ic_ios_search)
        iconView.setColorFilter(Tokens.color(context, R.color.ios_label_tertiary))
        iconView.importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        addView(iconView, LayoutParams(iconSize, iconSize).apply {
            marginEnd = Tokens.dp(context, 6f)
        })

        editText.background = null
        editText.hint = context.getString(R.string.ios_search_hint)
        editText.setSingleLine(true)
        editText.imeOptions = EditorInfo.IME_ACTION_SEARCH
        editText.inputType = android.text.InputType.TYPE_CLASS_TEXT
        editText.setPadding(0, 0, 0, 0)
        editText.setTextColor(Tokens.color(context, R.color.ios_label_primary))
        editText.setHintTextColor(Tokens.color(context, R.color.ios_label_placeholder))
        editText.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, resources.getDimension(R.dimen.ios_text_body))
        editText.includeFontPadding = false
        editText.layoutParams = LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f)
        addView(editText)

        val clearSize = Tokens.dp(context, 18f)
        clearView.setImageResource(R.drawable.ic_ios_close)
        clearView.setColorFilter(Tokens.color(context, R.color.ios_label_tertiary))
        clearView.setPadding(Tokens.dp(context, 3f), Tokens.dp(context, 3f), Tokens.dp(context, 3f), Tokens.dp(context, 3f))
        clearView.visibility = GONE
        clearView.contentDescription = context.getString(R.string.ios_search_clear)
        clearView.setOnClickListener {
            editText.setText("")
            it.performHapticFeedback(android.view.HapticFeedbackConstants.CLOCK_TICK)
        }
        addView(clearView, LayoutParams(clearSize, clearSize).apply {
            marginStart = Tokens.dp(context, 6f)
        })

        editText.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                clearView.visibility = if (s.isNullOrEmpty()) GONE else VISIBLE
                queryListener?.invoke(s?.toString().orEmpty())
            }
        })
    }

    fun setOnQueryChangedListener(listener: ((String) -> Unit)?) {
        queryListener = listener
    }

    fun setHint(hint: CharSequence?) {
        editText.hint = hint
    }

    fun setText(text: String) {
        editText.setText(text)
    }

    fun query(): String = editText.text?.toString().orEmpty()

    fun focus() {
        editText.requestFocus()
    }

    fun setTint(@ColorRes backgroundRes: Int) {
        background = Tokens.roundedBackground(
            Tokens.color(context, backgroundRes),
            Tokens.dimenF(context, R.dimen.ios_radius_control)
        )
    }

    val textField: View
        get() = editText
}
