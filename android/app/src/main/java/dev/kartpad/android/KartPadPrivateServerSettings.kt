package dev.kartpad.android

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.system.Os
import android.widget.EditText

/** Same hostname contract as kartpad/network/private_wfc.h; never logs the host. */
internal object KartPadPrivateServerSettings {
    private const val ENVIRONMENT = "KARTPAD_PRIVATE_WFC_HOST"
    private fun preferences(context: Context) = context.getSharedPreferences("kartpad_private_wfc", Context.MODE_PRIVATE)
    /** Mirrors IsPublicWfcDomain: Retro Rewind already reaches Retro WFC (#520). */
    fun publicServiceHost(host: String): Boolean {
        val lowered = host.lowercase().removeSuffix(".")
        return listOf("nintendowifi.net", "rwfc.net").any { lowered == it || lowered.endsWith(".$it") }
    }
    fun validHost(host: String): Boolean = host.length in 1..253 && !publicServiceHost(host) && host.split('.').all {
        it.length in 1..63 && it.first() != '-' && it.last() != '-' &&
            it.all { c -> c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9' || c == '-' }
    }
    fun configureLaunch(context: Context) {
        val host = preferences(context).getString("host", "").orEmpty()
        Os.unsetenv(ENVIRONMENT)
        if (validHost(host)) Os.setenv(ENVIRONMENT, host, true)
    }
    fun show(activity: Activity) {
        val field = EditText(activity).apply {
            isSingleLine = true
            hint = activity.getString(R.string.srv_hostname_or_ipv_address_6ff6)
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_URI
            setText(preferences(activity).getString("host", ""))
        }
        val dialog = AlertDialog.Builder(activity)
            .setTitle(activity.getString(R.string.srv_experimental_server_settings_3f34))
            .setMessage(activity.getString(R.string.srv_requires_an_already_running_compatible_9910))
            .setView(field)
            .setNegativeButton(activity.getString(R.string.srv_cancel_77df), null)
            .setNeutralButton(activity.getString(R.string.srv_use_default_e145)) { _, _ -> preferences(activity).edit().remove("host").commit() }
            .setPositiveButton(activity.getString(R.string.srv_save_for_next_launch_b981), null).create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val host = field.text.toString().trim()
                if (publicServiceHost(host)) { field.error = activity.getString(R.string.srv_retro_rewind_already_connects_to_df0e) }
                else if (!validHost(host)) { field.error = activity.getString(R.string.srv_enter_a_hostname_or_ipv_c9cb) }
                else if (!preferences(activity).edit().putString("host", host).commit()) { field.error = activity.getString(R.string.srv_could_not_save_the_setting_d9eb) }
                else dialog.dismiss()
            }
        }
        dialog.show()
    }
}
