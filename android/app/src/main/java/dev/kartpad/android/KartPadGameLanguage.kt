package dev.kartpad.android

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.system.Os
import java.util.Locale

/**
 * The language Mario Kart Wii shows (kartpad/system/wii_language.h). The PAL game carries
 * English, German, French, Spanish and Italian; the runtime answers the game's language
 * question from KARTPAD_LANGUAGE, which is set before the runtime starts. This is separate
 * from the language of KartPad's own screens ([KartPadLanguage]); by default it follows it.
 */
internal object KartPadGameLanguage {
    private const val ENVIRONMENT = "KARTPAD_LANGUAGE"
    const val AUTOMATIC = "auto"

    /** Languages the game itself has text for, in menu order. */
    val SUPPORTED = listOf("en", "de", "fr", "es", "it")

    private fun preferences(context: Context) =
        context.getSharedPreferences("kartpad_game_language", Context.MODE_PRIVATE)

    /** The saved choice: [AUTOMATIC] or one of [SUPPORTED]. */
    fun saved(context: Context): String =
        preferences(context).getString("language", AUTOMATIC)?.takeIf { it == AUTOMATIC || it in SUPPORTED }
            ?: AUTOMATIC

    fun setSaved(context: Context, code: String) {
        preferences(context).edit().putString("language", code).commit()
    }

    /** The language the game will use: the choice, else KartPad's own language, else English. */
    fun effective(context: Context): String {
        val choice = saved(context)
        if (choice != AUTOMATIC) return choice
        val app = KartPadLanguage.saved(context)
        val code = if (app == KartPadLanguage.SYSTEM) Locale.getDefault().language else app
        return code.takeIf { it in SUPPORTED } ?: "en"
    }

    fun configureLaunch(context: Context) {
        Os.setenv(ENVIRONMENT, effective(context), true)
    }

    private fun name(context: Context, code: String): String =
        if (code == AUTOMATIC) context.getString(R.string.game_language_automatic)
        else Locale.forLanguageTag(code).let { it.getDisplayLanguage(it).replaceFirstChar { c -> c.titlecase(it) } }

    /** What the game language button shows now. */
    fun currentLabel(context: Context): String = name(context, saved(context))

    /** Lets the player pick the language; [onChanged] runs after a different one is saved. */
    fun show(activity: Activity, onChanged: () -> Unit) {
        val codes = listOf(AUTOMATIC) + SUPPORTED
        val labels = codes.map { name(activity, it) }.toTypedArray()
        AlertDialog.Builder(activity)
            .setTitle(R.string.game_language_title)
            .setSingleChoiceItems(labels, codes.indexOf(saved(activity))) { dialog, which ->
                dialog.dismiss()
                if (codes[which] != saved(activity)) {
                    setSaved(activity, codes[which])
                    onChanged()
                }
            }
            .setNegativeButton(R.string.action_back, null)
            .show()
    }
}
