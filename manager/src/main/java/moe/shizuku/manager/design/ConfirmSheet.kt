package moe.shizuku.manager.design

import android.content.Context
import moe.shizuku.manager.R

/**
 * iOS style confirmation sheet for destructive actions: the package name / key is
 * always part of the message so the user sees exactly what will be affected.
 */
object ConfirmSheet {

    fun show(
        context: Context,
        title: CharSequence,
        message: CharSequence,
        confirmText: CharSequence,
        destructive: Boolean = true,
        onConfirm: () -> Unit
    ) {
        val sheet = IosBottomSheet(context)
        sheet.setTitleText(title)
        sheet.setMessageText(message)
        sheet.addAction(confirmText, destructive = destructive) { onConfirm.invoke() }
        sheet.addAction(context.getString(R.string.ios_cancel)) { }
        sheet.show()
    }
}
