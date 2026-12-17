package moe.shizuku.manager.settingdb

import android.content.Context
import android.graphics.Typeface
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.widget.EditText
import android.widget.LinearLayout
import moe.shizuku.manager.R
import moe.shizuku.manager.design.BannerSeverity
import moe.shizuku.manager.design.BannerView
import moe.shizuku.manager.design.IosBottomSheet
import moe.shizuku.manager.design.Tokens

/**
 * Edit sheet for one settings key: type-aware validation, warning for dangerous
 * keys, reset (delete) action and a copy action. Write failures are shown inline
 * by the caller through the shared banner, never as a generic toast.
 */
class SettingsEditSheet(
    context: Context,
    private val entry: SettingsEntry,
    private val writable: Boolean,
    private val onSave: (String) -> Unit,
    private val onReset: () -> Unit,
    private val onCopy: () -> Unit
) : IosBottomSheet(context) {

    private val input = EditText(context)
    private val validation = BannerView(context)

    init {
        setTitleText(context.getString(R.string.settingdb_edit_title, entry.key))
        setMessageText(
            context.getString(
                R.string.settingdb_edit_type_is,
                context.getString(entry.type.labelRes)
            )
        )

        buildWarnings(context)

        input.setText(entry.value.orEmpty())
        input.setSingleLine(true)
        input.inputType = InputType.TYPE_CLASS_TEXT
        input.typeface = Typeface.MONOSPACE
        input.setTextSize(
            TypedValue.COMPLEX_UNIT_PX,
            context.resources.getDimension(R.dimen.ios_text_body)
        )
        input.setTextColor(Tokens.color(context, R.color.ios_label_primary))
        input.setHintTextColor(Tokens.color(context, R.color.ios_label_placeholder))
        input.background = Tokens.roundedBackground(
            Tokens.color(context, R.color.ios_fill_tertiary),
            Tokens.dimenF(context, R.dimen.ios_radius_control)
        )
        val horizontal = Tokens.dimen(context, R.dimen.ios_space_3)
        val vertical = Tokens.dimen(context, R.dimen.ios_space_2)
        input.setPadding(horizontal, vertical, horizontal, vertical)
        input.minimumHeight = Tokens.dimen(context, R.dimen.ios_touch_target)
        input.setSelection(input.text.length)

        content.addView(input, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply {
            marginStart = Tokens.dimen(context, R.dimen.ios_space_4)
            marginEnd = Tokens.dimen(context, R.dimen.ios_space_4)
        })

        validation.visibility = android.view.View.GONE
        content.addView(validation, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply {
            marginStart = Tokens.dimen(context, R.dimen.ios_space_4)
            marginEnd = Tokens.dimen(context, R.dimen.ios_space_4)
            topMargin = Tokens.dimen(context, R.dimen.ios_space_2)
        })

        addAction(
            context.getString(R.string.ios_save),
            enabled = writable,
            onClick = { save(context) }
        )
        addAction(context.getString(R.string.settingdb_edit_reset), destructive = true, enabled = writable) {
            onReset.invoke()
        }
        addAction(context.getString(R.string.settingdb_copy_value), enabled = entry.value != null) {
            onCopy.invoke()
        }
        addAction(context.getString(R.string.ios_cancel)) { }
    }

    private fun buildWarnings(context: Context) {
        val container = LinearLayout(context)
        container.orientation = LinearLayout.VERTICAL

        if (!writable) {
            val readOnly = BannerView(context)
            readOnly.show(
                BannerSeverity.INFO,
                null,
                context.getString(R.string.settingdb_read_only)
            )
            container.addView(readOnly, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ))
        }

        if (DangerousKeys.isDangerous(entry.key)) {
            val danger = BannerView(context)
            val messageRes = DangerousKeys.warningFor(entry.key)
            danger.show(
                BannerSeverity.WARNING,
                context.getString(R.string.settingdb_danger_title),
                context.getString(messageRes ?: R.string.settingdb_danger_generic)
            )
            container.addView(danger, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = Tokens.dimen(context, R.dimen.ios_space_2)
            })
        }

        if (container.childCount > 0) {
            content.addView(container, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ))
        }
    }

    private fun save(context: Context) {
        val raw = input.text?.toString().orEmpty()
        if (!entry.type.validate(raw)) {
            validation.show(
                BannerSeverity.ERROR,
                null,
                context.getString(invalidMessageRes())
            )
            Tokens.haptic(input)
            return
        }
        dismiss()
        onSave.invoke(raw)
    }

    private fun invalidMessageRes(): Int = when (entry.type) {
        SettingsValueType.INT -> R.string.settingdb_edit_invalid_int
        SettingsValueType.BOOL -> R.string.settingdb_edit_invalid_bool
        SettingsValueType.FLOAT -> R.string.settingdb_edit_invalid_float
        SettingsValueType.URI -> R.string.settingdb_edit_invalid_uri
        SettingsValueType.STRING -> R.string.settingdb_edit_write_failed
    }

    /** Kept for accessibility: the input is the first focusable element. */
    fun focusInput() {
        input.requestFocus()
        input.gravity = Gravity.START or Gravity.CENTER_VERTICAL
    }
}
