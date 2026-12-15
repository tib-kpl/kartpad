package dev.kartpad.android

import android.app.AlertDialog
import android.content.Context

internal object KartPadCharacterGraphicsTestDialog {
    fun show(context: Context) {
        val modes = KartPadCharacterGraphicsTest.Mode.entries
        var selected = KartPadCharacterGraphicsTest.mode(context)
        AlertDialog.Builder(context)
            .setTitle(context.getString(R.string.cgt_character_graphics_test_4abd))
            .setSingleChoiceItems(modes.map { it.label }.toTypedArray(), modes.indexOf(selected)) { _, which ->
                selected = modes[which]
            }
            .setNegativeButton(context.getString(R.string.cgt_cancel_77df), null)
            .setPositiveButton(context.getString(R.string.cgt_save_efc0)) { _, _ ->
                val saved = KartPadCharacterGraphicsTest.setMode(context, selected)
                AlertDialog.Builder(context)
                    .setTitle(if (saved) context.getString(R.string.cgt_restart_required_f42e) else context.getString(R.string.cgt_setting_not_saved_f66a))
                    .setMessage(if (saved)
                        context.getString(R.string.cgt_saved_fully_close_kartpad_and_dfda, selected.label) +
                            (if (KartPadNativeRuntime.engine(context.filesDir) == KartPadNativeRuntime.WIICOMPILED)
                                context.getString(R.string.cgt_you_re_using_the_wiicompiled_d521) else "")
                    else context.getString(R.string.cgt_the_previous_setting_is_unchanged_7fbe))
                    .setPositiveButton("OK", null).show()
            }.show()
    }
}
