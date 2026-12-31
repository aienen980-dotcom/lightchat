package com.lightchat.app.ui

import android.content.Context
import androidx.appcompat.app.AlertDialog

/** AlertDialog.Builder that attaches press feedback as soon as its window exists. */
class PressAlertDialogBuilder : AlertDialog.Builder {
    constructor(context: Context) : super(context)
    constructor(context: Context, themeResId: Int) : super(context, themeResId)

    override fun create(): AlertDialog {
        val dialog = super.create()
        dialog.window?.let { PressFeedback.install(it) }
        return dialog
    }

    override fun show(): AlertDialog {
        val dialog = super.show()
        dialog.window?.let { PressFeedback.install(it) }
        return dialog
    }
}
