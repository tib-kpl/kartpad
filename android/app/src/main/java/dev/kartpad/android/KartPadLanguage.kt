package dev.kartpad.android

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.res.Configuration
import java.util.Locale

/**
 * The language of KartPad's own screens, chosen in the app (Language on the start
 * screen) or taken from the phone. The texts live in res/values/strings.xml
 * (English, also the fallback) and res/values-<code>/strings.xml. To add a language,
 * add its code to [SUPPORTED] and translate strings.xml in a new values-<code> folder.
 */
internal object KartPadLanguage {
    /** Language codes that have a translation, in menu order. */
    val SUPPORTED = listOf("en", "fr")
    const val SYSTEM = "system"
    private val systemLocale: Locale = Locale.getDefault()

    private fun preferences(context: Context) =
        context.getSharedPreferences("kartpad_language", Context.MODE_PRIVATE)

    /** The saved choice: [SYSTEM] or one of [SUPPORTED]. */
    fun saved(context: Context): String =
        preferences(context).getString("language", SYSTEM)?.takeIf { it == SYSTEM || it in SUPPORTED } ?: SYSTEM

    fun setSaved(context: Context, code: String) {
        preferences(context).edit().putString("language", code).commit()
    }

    /** The context an Activity or Application attaches, with the chosen language applied. */
    fun wrap(base: Context): Context {
        val code = saved(base)
        val locale = if (code == SYSTEM) systemLocale else Locale.forLanguageTag(code)
        Locale.setDefault(locale)
        if (code == SYSTEM) return base
        val configuration = Configuration(base.resources.configuration)
        configuration.setLocale(locale)
        return base.createConfigurationContext(configuration)
    }

    private fun displayName(context: Context, code: String): String =
        if (code == SYSTEM) context.getString(R.string.language_system)
        else Locale.forLanguageTag(code).let { it.getDisplayLanguage(it).replaceFirstChar { c -> c.titlecase(it) } }

    /** What the Language button shows now. */
    fun currentLabel(context: Context): String = displayName(context, saved(context))

    /** Lets the player pick the language; [onChanged] runs after a different one is saved. */
    fun show(activity: Activity, onChanged: () -> Unit) {
        val codes = listOf(SYSTEM) + SUPPORTED
        val labels = codes.map { displayName(activity, it) }.toTypedArray()
        AlertDialog.Builder(activity)
            .setTitle(R.string.language_title)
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
