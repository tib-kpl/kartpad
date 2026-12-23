package dev.kartpad.android

import android.app.Activity
import android.app.AlertDialog
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageInstaller
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.util.Log
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.ImageButton
import android.graphics.drawable.RippleDrawable
import java.io.File
import java.util.concurrent.Executors

/** Production owner for choosing the immutable runtime profile before SDL starts. */
open class KartPadChooserActivity : Activity() {
    protected open fun pausedProfile(): String? = null
    private fun requestedProfileFile() = java.io.File(filesDir, "KartPad/RequestedRuntimeProfile")
    private lateinit var status: TextView
    private lateinit var original: ModeButton
    private lateinit var retro: ModeButton
    private lateinit var progress: ProgressBar
    private val validator = Executors.newSingleThreadExecutor()
    private var validationGeneration = 0
    private var retroInstalled = false
    private var gameDataReady = false
    private var pendingProfile: String? = null
    private var exportSession: String? = null
    private lateinit var preferredLaunch: KartPadPreferredLaunch
    private var darkMode = true
    private lateinit var preferenceButton: Button
    private var updateLink: Button? = null
    private var updateAfterSettings: KartPadUpdateCheck.Update? = null
    private var updateReceiver: BroadcastReceiver? = null
    @Volatile private var updateCancelled = false
    private var updateInstalling = false
    private val primaryTextColor get() = if (darkMode) Color.rgb(247, 247, 247) else Color.rgb(12, 17, 26)
    private val secondaryForeground get() = if (darkMode) Color.rgb(170, 170, 170) else Color.rgb(94, 94, 94)
    private val racingRed get() = if (darkMode) Color.rgb(255, 51, 66) else Color.rgb(204, 9, 31)

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(KartPadStorageLocation.wrap(KartPadLanguage.wrap(newBase)))
    }

    private fun rebuildContent() {
        setContentView(buildContent())
        original.setOnClickListener { selectMode("base") }
        retro.setOnClickListener { selectMode("retro_rewind") }
    }

    /** Same order as [KartPadPreferredGame.values]. */
    private fun preferredLabels() = arrayOf(
        getString(R.string.pref_ask), getString(R.string.pref_original), "Retro Rewind",
    )

    private fun updatePreferenceLabel() {
        val value = KartPadPreferredGame.read(filesDir)
        val index = KartPadPreferredGame.values.indexOf(value).coerceAtLeast(0)
        val label = preferredLabels()[index]
        preferenceButton.text = label + "  ⌄"
        preferenceButton.contentDescription = getString(R.string.launcher_on_launch_desc, label)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        darkMode = getSharedPreferences("kartpad_launcher", MODE_PRIVATE).getBoolean("dark_mode", true)
        setTheme(if (darkMode) android.R.style.Theme_Material_NoActionBar_Fullscreen else android.R.style.Theme_Material_Light_NoActionBar_Fullscreen)
        super.onCreate(savedInstanceState)
        exportSession = savedInstanceState?.getString("diagnostic_session")
        preferredLaunch = KartPadPreferredLaunch(
            savedInstanceState?.getBoolean(STATE_PREFERRED_CONSUMED) == true ||
                intent.getBooleanExtra(EXTRA_SKIP_PREFERRED_GAME, false) || pausedProfile() != null,
        )
        KartPadExitDiagnostics.mark(this, pausedProfile() ?: "chooser")
        KartPadGamePack.removeImportedPack(this)
        // A fatal game error, or the one-time GPU driver notice, is shown here; don't start the
        // game straight over it.
        if (savedInstanceState == null && (showLastFatal() || KartPadGpuDriverSettings.showRunsNowNotice(this))) {
            preferredLaunch.consumed = true
        }
        rebuildContent()
        if (pausedProfile() == null) checkForUpdate()
    }

    /**
     * The game runtime has no dialog of its own on Android, so a fatal error
     * (for example incomplete game data) only closed the game. The runtime
     * leaves its message in Logs/last_fatal.txt; show it once and remove it.
     */
    private fun showLastFatal(): Boolean {
        val file = File(filesDir, "KartPad/Logs/last_fatal.txt")
        if (!file.isFile) return false
        val message = runCatching { file.readText().take(1500).trim() }.getOrDefault("")
        file.delete()
        if (message.isEmpty()) return false
        AlertDialog.Builder(this)
            .setTitle(R.string.launcher_game_stopped)
            .setMessage(message)
            .setPositiveButton(R.string.action_ok, null)
            .show()
        return true
    }

    override fun onResume() {
        super.onResume()
        // Back from Android's "Install unknown apps" page: continue the update if it was allowed.
        updateAfterSettings?.let { update ->
            updateAfterSettings = null
            if (packageManager.canRequestPackageInstalls()) downloadUpdate(update)
        }
        pausedProfile()?.let { current ->
            progress.visibility = View.GONE
            original.isEnabled = true
            retro.isEnabled = true
            refreshModeCards()
            hideStatus(getString(R.string.launcher_game_paused))
            return
        }
        if (pendingProfile == null) {
            pendingProfile = runCatching { requestedProfileFile().readText() }.getOrNull()
                ?.takeIf { it == "base" || it == "retro_rewind" }
        }
        validateRetroRewind()
    }

    override fun onPause() {
        // Do not launch over another app or a setup/help screen after validation.
        preferredLaunch.consumed = true
        super.onPause()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString("diagnostic_session", exportSession)
        outState.putBoolean(STATE_PREFERRED_CONSUMED, preferredLaunch.consumed)
        super.onSaveInstanceState(outState)
    }

    override fun onDestroy() {
        validationGeneration += 1
        validator.shutdownNow()
        updateCancelled = true
        updateReceiver?.let { runCatching { unregisterReceiver(it) } }
        updateReceiver = null
        super.onDestroy()
    }

    private fun validateRetroRewind() {
        val generation = ++validationGeneration
        val forceNotInstalled = BuildConfig.DEBUG &&
            intent.getBooleanExtra(EXTRA_DEBUG_RETRO_NOT_INSTALLED, false)
        val forceGameDataValid = BuildConfig.DEBUG && !BuildConfig.GAME_RUNTIME &&
            intent.getBooleanExtra(EXTRA_DEBUG_GAME_DATA_VALID, false)
        retroInstalled = false
        showStatus(getString(R.string.launcher_checking_data, RetroRewindRelease.VERSION))
        progress.visibility = View.VISIBLE
        original.isEnabled = false
        retro.isEnabled = false
        validator.execute {
            val removalError = KartPadGameDataStorage.applyScheduledRemoval(filesDir)
            val gameDataError = when {
                forceGameDataValid -> null
                removalError != null -> removalError
                else -> KartPadGameDataStorage.validationError(filesDir) ?: runCatching {
                    KartPadGameDataStorage.ensureRuntimePath(filesDir)
                }.exceptionOrNull()?.let {
                    getString(R.string.launcher_data_unconfigured)
                }
            }
            val gameDataValid = gameDataError == null
            val gameDataNotImported = !gameDataValid && removalError == null &&
                KartPadGameDataStorage.notImported(filesDir)
            val valid = !forceNotInstalled && runCatching {
                RetroRewindInstallStorage.recover(filesDir)
                RetroRewindInstallValidator.validate(
                    RetroRewindInstallStorage.installedRoot(filesDir)
                        .resolve(RetroRewindRelease.ROOT),
                    RetroRewindInstallValidator.productionContract(),
                ).isValid.also { installed ->
                    if (installed) {
                        KartPadRuntimePathConfig.ensureRetroRewindRoot(filesDir)
                    }
                }
            }.getOrDefault(false)
            runOnUiThread {
                if (generation != validationGeneration || isFinishing || isDestroyed) {
                    return@runOnUiThread
                }
                retroInstalled = valid
                progress.visibility = View.GONE
                gameDataReady = gameDataValid
                original.isEnabled = true
                retro.isEnabled = true
                refreshModeCards()
                if (gameDataNotImported) {
                    showStatus(getString(R.string.launcher_import_prompt))
                } else if (gameDataError != null) {
                    showStatus(gameDataError)
                } else if (valid) {
                    hideStatus(getString(R.string.launcher_ready_both, RetroRewindRelease.VERSION))
                } else {
                    hideStatus(getString(R.string.launcher_ready_original))
                }
                Log.i(LOG_TAG, "A3 mode chooser retro-installed=$valid")
                val automaticProfile = preferredLaunch.choose(
                    KartPadPreferredGame.read(filesDir), gameDataReady, retroInstalled, pendingProfile,
                    externalProfile = intent.getStringExtra(KartPadActivity.EXTRA_RUNTIME_PROFILE),
                )
                pendingProfile?.takeIf { gameDataReady }?.let { profile ->
                    pendingProfile = null
                    continueSelectedMode(profile)
                } ?: automaticProfile?.let { launch(it) }
            }
        }
    }

    private fun selectMode(profile: String) {
        preferredLaunch.consumed = true
        pausedProfile()?.let { current ->
            if (profile == current) {
                finish()
            } else {
                AlertDialog.Builder(this)
                    .setTitle(R.string.launcher_switch_title)
                    .setMessage(R.string.launcher_switch_message)
                    .setNegativeButton(R.string.action_cancel, null)
                    .setPositiveButton(R.string.launcher_use_next) { _, _ ->
                        val file = android.util.AtomicFile(requestedProfileFile())
                        requestedProfileFile().parentFile?.mkdirs()
                        runCatching {
                            val output = file.startWrite()
                            try { output.write(profile.toByteArray()); file.finishWrite(output) }
                            catch (error: Throwable) { file.failWrite(output); throw error }
                        }.onFailure { showStatus(getString(R.string.launcher_next_save_failed)) }
                    }.show()
            }
            return
        }
        if (KartPadGamePack.required && !KartPadGamePack.isInstalled(this)) {
            pendingProfile = profile
            askForGamePack()
            return
        }
        if (!gameDataReady) {
            pendingProfile = profile
            startActivityForResult(
                Intent(this, KartPadGameDataActivity::class.java),
                REQUEST_GAME_DATA,
            )
            return
        }
        continueSelectedMode(profile)
    }

    private fun continueSelectedMode(profile: String) {
        if (profile == "retro_rewind" && !retroInstalled) {
            startActivity(Intent(this, RetroRewindInstallActivity::class.java))
        } else {
            launch(profile)
        }
    }

    private fun launch(profile: String) {
        if (KartPadGamePack.required && !KartPadGamePack.isInstalled(this)) {
            pendingProfile = profile
            askForGamePack()
            return
        }
        requestedProfileFile().delete()
        Log.i(LOG_TAG, "A3 mode chooser selected=$profile")
        startActivity(
            Intent(this, KartPadActivity::class.java)
                .putExtra(KartPadActivity.EXTRA_RUNTIME_PROFILE, profile),
        )
        // The translated runtime is process-global and is not restartable in
        // place. Do not leave the chooser behind the SDL activity where Back
        // could imply that another profile can be selected in this process.
        finish()
    }

    private fun askForGamePack() {
        val update = KartPadGamePack.hasOlderPack(this)
        AlertDialog.Builder(this)
            .setTitle(if (update) R.string.pack_title_update else R.string.pack_title_add)
            .setMessage(
                getString(if (update) R.string.pack_msg_update_prefix else R.string.pack_msg_add_prefix) +
                    getString(R.string.pack_msg_body),
            )
            .setNegativeButton(R.string.pack_get_padmint) { _, _ ->
                startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse(KartPadGamePack.PADMINT_URL)))
            }
            .setNeutralButton(R.string.action_cancel) { _, _ -> pendingProfile = null }
            .setPositiveButton(R.string.pack_choose_file) { _, _ ->
                startActivityForResult(
                    Intent(Intent.ACTION_OPEN_DOCUMENT)
                        .addCategory(Intent.CATEGORY_OPENABLE)
                        .setType("*/*"),
                    REQUEST_GAME_PACK,
                )
            }
            .show()
    }

    private fun dp(value: Int) = (value * resources.displayMetrics.density + 0.5f).toInt()

    private fun label(text: String, size: Float, secondary: Boolean = false) = TextView(this).apply {
        this.text = text
        textSize = size
        setTextColor(if (secondary) secondaryForeground else primaryTextColor)
        includeFontPadding = false
    }

    private fun layout(bottom: Int = 0) = LinearLayout.LayoutParams(
        LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT,
    ).apply { bottomMargin = bottom }

    private fun link(title: String, action: () -> Unit) = Button(this).apply {
        text = title
        isAllCaps = false
        setTextColor(racingRed)
        setBackgroundColor(Color.TRANSPARENT)
        minHeight = dp(48)
        setOnClickListener { action() }
    }

    private fun openGuide(path: String) {
        openWeb("https://github.com/chrissotraidis/kartpad/blob/main/docs/$path")
    }

    private fun openWeb(url: String) {
        runCatching {
            startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse(url)))
        }.onFailure {
            AlertDialog.Builder(this).setTitle(R.string.link_error_title)
                .setMessage(getString(R.string.link_error_message, url))
                .setPositiveButton(R.string.action_ok, null).show()
        }
    }

    private fun checkForUpdate() {
        val context = applicationContext
        Thread {
            KartPadUpdateCheck.refresh(context)
            if (KartPadUpdateCheck.known(context) == null) KartPadUpdateInstaller.clear(context)
            runOnUiThread {
                if (!isFinishing && !isDestroyed && KartPadUpdateCheck.known(context) != null) {
                    updateLink?.visibility = View.VISIBLE
                }
            }
        }.apply { isDaemon = true; name = "KartPadUpdateCheck" }.start()
    }

    private fun showUpdate() {
        val update = KartPadUpdateCheck.known(this) ?: return
        val paused = if (pausedProfile() != null) {
            getString(R.string.update_paused_note)
        } else ""
        val dialog = AlertDialog.Builder(this)
            .setTitle(getString(R.string.update_title, update.version))
            .setMessage(getString(R.string.update_message, BuildConfig.VERSION_NAME, paused))
            .setNeutralButton(R.string.update_release_notes) { _, _ -> openWeb(update.pageUrl) }
            .setNegativeButton(R.string.update_not_now, null)
        if (update.apkUrl != null) dialog.setPositiveButton(R.string.update_now) { _, _ -> startUpdate(update) }
        dialog.show()
    }

    /** Android asks once before an app may install its own updates (#377). */
    private fun startUpdate(update: KartPadUpdateCheck.Update) {
        if (packageManager.canRequestPackageInstalls()) {
            downloadUpdate(update)
            return
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.update_allow_title)
            .setMessage(R.string.update_allow_message)
            .setPositiveButton(R.string.action_continue) { _, _ ->
                updateAfterSettings = update
                runCatching {
                    startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:$packageName")))
                }.onFailure {
                    updateAfterSettings = null
                    showUpdateFailed(update, getString(R.string.update_settings_failed))
                }
            }
            .setNegativeButton(R.string.action_cancel, null)
            .show()
    }

    private fun downloadUpdate(update: KartPadUpdateCheck.Update) {
        val label = TextView(this).apply {
            text = getString(R.string.update_connecting)
            setPadding(0, 0, 0, dp(12))
        }
        val bar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 1000
            isIndeterminate = true
        }
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(8), dp(24), 0)
            addView(label)
            addView(bar)
        }
        updateCancelled = false
        val dialog = AlertDialog.Builder(this)
            .setTitle(getString(R.string.update_progress_title, update.version))
            .setView(content)
            .setNegativeButton(R.string.action_cancel) { _, _ -> updateCancelled = true }
            .setCancelable(false)
            .show()
        listenForInstall(update, dialog)
        val context = applicationContext
        Thread {
            val result = runCatching {
                val apk = KartPadUpdateInstaller.download(context, update, { done, total ->
                    runOnUiThread {
                        if (total > 0) {
                            bar.isIndeterminate = false
                            bar.progress = (done * 1000 / total).toInt()
                            label.text = getString(R.string.update_downloading_of, done / 1_048_576, total / 1_048_576)
                        } else {
                            label.text = getString(R.string.update_downloading, done / 1_048_576)
                        }
                    }
                }) { updateCancelled }
                runOnUiThread {
                    label.text = getString(R.string.update_downloaded)
                    bar.isIndeterminate = true
                    dialog.getButton(AlertDialog.BUTTON_NEGATIVE)?.isEnabled = false
                }
                updateInstalling = true
                KartPadUpdateInstaller.install(context, apk)
            }
            result.onFailure { error ->
                updateInstalling = false
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    dialog.dismiss()
                    if (error !is KartPadUpdateInstaller.Cancelled) showUpdateFailed(update, error.message)
                }
            }
        }.apply { isDaemon = true; name = "KartPadUpdateDownload" }.start()
    }

    /** Android's installer reports here: ask the player to confirm, then it replaces KartPad. */
    private fun listenForInstall(update: KartPadUpdateCheck.Update, dialog: AlertDialog) {
        updateReceiver?.let { runCatching { unregisterReceiver(it) } }
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (!updateInstalling) return
                when (intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
                    PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                        val confirm = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                            intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
                        } else {
                            @Suppress("DEPRECATION") intent.getParcelableExtra(Intent.EXTRA_INTENT)
                        }
                        // Only Android's own confirmation screen, never one of KartPad's.
                        if (confirm != null && confirm.component?.packageName != packageName) {
                            runCatching { startActivity(confirm) }
                        }
                    }
                    PackageInstaller.STATUS_SUCCESS, PackageInstaller.STATUS_FAILURE_ABORTED -> {
                        updateInstalling = false
                        dialog.dismiss()
                    }
                    else -> {
                        updateInstalling = false
                        dialog.dismiss()
                        showUpdateFailed(update, intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE))
                    }
                }
            }
        }
        updateReceiver = receiver
        val filter = IntentFilter(KartPadUpdateInstaller.ACTION_STATUS)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(receiver, filter, RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(receiver, filter)
        }
    }

    private fun showUpdateFailed(update: KartPadUpdateCheck.Update, reason: String?) {
        val dialog = AlertDialog.Builder(this)
            .setTitle(R.string.update_failed_title)
            .setMessage((reason?.takeIf { it.isNotBlank() } ?: getString(R.string.update_failed_default)) +
                getString(R.string.update_failed_hint))
            .setNegativeButton(R.string.action_close, null)
        update.apkUrl?.let { url -> dialog.setPositiveButton(R.string.update_download_browser) { _, _ -> openWeb(url) } }
        dialog.show()
    }

    private fun refreshModeCards() {
        val current = pausedProfile()
        for ((button, profile) in listOf(original to "base", retro to "retro_rewind")) {
            val isRetro = profile == "retro_rewind"
            val ready = gameDataReady && (!isRetro || retroInstalled)
            val badge = when {
                current == profile -> "CURRENT GAME · PAUSED"
                current != null -> "NEXT LAUNCH"
                ready -> "READY TO PLAY"
                isRetro && !gameDataReady -> "BASE GAME REQUIRED"
                else -> "SETUP NEEDED"
            }
            val action = when {
                current == profile -> getString(R.string.mode_resume)
                current != null -> getString(R.string.launcher_use_next)
                ready -> getString(R.string.mode_play)
                isRetro -> getString(R.string.mode_setup_game)
                else -> getString(R.string.mode_import)
            }
            val note = if (isRetro) {
                if (retroInstalled) getString(R.string.mode_note_installed, RetroRewindRelease.VERSION)
                else getString(R.string.mode_note_official, RetroRewindRelease.VERSION)
            } else if (gameDataReady) getString(R.string.mode_note_imported)
            else getString(R.string.mode_note_pal)
            button.update(badge, action, note, current == profile || (current == null && !isRetro))
        }
    }

    private fun buildContent(): View {
        val config = resources.configuration
        val largeText = config.fontScale >= 1.3f
        val compact = config.screenHeightDp < 500 && !largeText
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(12), 0, dp(12))
        }
        val stackedHeader = largeText || config.screenWidthDp < 640
        val header = LinearLayout(this).apply {
            orientation = if (stackedHeader) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val brand = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(ImageView(this@KartPadChooserActivity).apply {
                setImageResource(R.drawable.kartpad_racing_mark)
                scaleType = ImageView.ScaleType.FIT_CENTER
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }, LinearLayout.LayoutParams(dp(48), dp(48)).apply { marginEnd = dp(12) })
            addView(label("KartPad", 30f).apply { setTypeface(typeface, Typeface.BOLD) })
        }
        header.addView(brand, LinearLayout.LayoutParams(if (stackedHeader) -1 else 0, -2, if (stackedHeader) 0f else 1f))
        val discord = link("Discord") { openWeb("https://discord.gg/xwHfUD2bxW") }.apply {
            contentDescription = getString(R.string.header_open_discord)
            setTextColor(primaryTextColor)
            setCompoundDrawablesRelativeWithIntrinsicBounds(R.drawable.ic_kartpad_discord, 0, 0, 0)
            compoundDrawableTintList = ColorStateList.valueOf(if (darkMode) Color.rgb(188, 190, 255) else Color.rgb(81, 89, 171))
            compoundDrawablePadding = dp(6)
        }
        header.addView(discord)
        if (!stackedHeader) {
            header.addView(View(this).apply { setBackgroundColor(secondaryForeground); alpha = 0.35f },
                LinearLayout.LayoutParams(dp(1), dp(18)).apply { marginEnd = dp(12) })
        }
        val theme = ImageButton(this).apply {
            setImageResource(if (darkMode) R.drawable.ic_kartpad_moon else R.drawable.ic_kartpad_sun)
            imageTintList = ColorStateList.valueOf(primaryTextColor)
            contentDescription = getString(if (darkMode) R.string.header_to_light else R.string.header_to_dark)
            tooltipText = contentDescription
            setPadding(dp(12), dp(12), dp(12), dp(12))
            background = RippleDrawable(ColorStateList.valueOf(Color.argb(40, 128, 128, 128)),
                GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(if (darkMode) Color.rgb(37, 37, 37) else Color.rgb(233, 231, 225))
                }, null)
            setOnClickListener {
                getSharedPreferences("kartpad_launcher", MODE_PRIVATE).edit().putBoolean("dark_mode", !darkMode).apply()
                // Apply the theme to dialogs without triggering preferred-game autostart.
                preferredLaunch.consumed = true
                recreate()
            }
        }
        header.addView(theme, LinearLayout.LayoutParams(dp(48), dp(48)).apply { marginEnd = dp(16) })
        updateLink = link(getString(R.string.header_update_available)) { showUpdate() }.apply {
            visibility = if (KartPadUpdateCheck.known(this@KartPadChooserActivity) != null) View.VISIBLE else View.GONE
        }
        header.addView(updateLink)
        header.addView(link(getString(R.string.language_link)) {
            KartPadLanguage.show(this) {
                // Apply the language without triggering preferred-game autostart.
                preferredLaunch.consumed = true
                recreate()
            }
        })
        header.addView(link(getString(R.string.header_help)) { showSetupHelp() })
        column.addView(header, layout(dp(if (compact) 16 else 28)))
        original = ModeButton(this, "Mario Kart Wii", compact, false, darkMode).apply {
            id = R.id.kartpad_mode_original
            setIcon(R.drawable.ic_kartpad_checkered_flag)
        }
        retro = ModeButton(this, "Retro Rewind", compact, true, darkMode).apply {
            id = R.id.kartpad_mode_retro_rewind
            setIcon(R.drawable.ic_kartpad_gobackward)
        }
        refreshModeCards()
        fun divider() = View(this).apply { setBackgroundColor(if (darkMode) Color.rgb(55, 55, 57) else Color.rgb(216, 214, 210)) }
        column.addView(original, layout(dp(10)))
        column.addView(divider(), LinearLayout.LayoutParams(-1, dp(1)).apply { bottomMargin = dp(10) })
        column.addView(retro, layout(dp(10)))
        column.addView(divider(), LinearLayout.LayoutParams(-1, dp(1)).apply { bottomMargin = dp(10) })
        progress = ProgressBar(this).apply { isIndeterminate = true }
        column.addView(progress, LinearLayout.LayoutParams(dp(24), dp(24)).apply { gravity = Gravity.CENTER_HORIZONTAL })
        status = label(getString(R.string.launcher_checking), 13f, true).apply {
            id = R.id.kartpad_mode_status
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        column.addView(status, layout())
        preferenceButton = link(getString(R.string.pref_ask)) { showPreferredGame() }.apply { setTextColor(primaryTextColor) }
        updatePreferenceLabel()
        val launchChoice = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(label(getString(R.string.launcher_on_launch), 13f, true), LinearLayout.LayoutParams(-2, -2).apply { marginEnd = dp(8) })
            addView(preferenceButton)
            if (KartPadNativeRuntime.isAvailable()) {
                addView(label(getString(R.string.launcher_graphics), 13f, true), LinearLayout.LayoutParams(-2, -2).apply {
                    marginStart = dp(16)
                    marginEnd = dp(8)
                })
                addView(link(KartPadNativeRuntime.label(filesDir) + "  ⌄") { showGraphicsEngine() }.apply {
                    setTextColor(primaryTextColor)
                    contentDescription = getString(R.string.launcher_graphics_desc, KartPadNativeRuntime.label(filesDir))
                })
            }
        }
        val footer = LinearLayout(this).apply {
            orientation = if (largeText || config.screenWidthDp < 650) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(launchChoice)
            addView(label(getString(R.string.launcher_return_hint), 13f, true).apply { gravity = Gravity.END },
                LinearLayout.LayoutParams(if (orientation == LinearLayout.HORIZONTAL) 0 else -1, -2,
                    if (orientation == LinearLayout.HORIZONTAL) 1f else 0f).apply { marginStart = dp(16) })
        }
        column.addView(footer, layout())
        val gameLanguage = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(label(getString(R.string.game_language_label), 13f, true), LinearLayout.LayoutParams(-2, -2).apply { marginEnd = dp(8) })
            addView(link(KartPadGameLanguage.currentLabel(this@KartPadChooserActivity) + "  ⌄") {
                KartPadGameLanguage.show(this@KartPadChooserActivity) {
                    preferredLaunch.consumed = true
                    rebuildContent()
                    showStatus(getString(R.string.game_language_saved))
                }
            }.apply {
                setTextColor(primaryTextColor)
                contentDescription = getString(R.string.game_language_desc, KartPadGameLanguage.currentLabel(this@KartPadChooserActivity))
            })
        }
        column.addView(gameLanguage, layout())
        val contentWidth = dp(minOf(1040, maxOf(0, config.screenWidthDp - 48)))
        val scroll = ScrollView(this).apply {
            isFillViewport = true
            addView(column, FrameLayout.LayoutParams(contentWidth, -2, Gravity.TOP or Gravity.CENTER_HORIZONTAL))
        }
        return FrameLayout(this).apply {
            setBackgroundColor(if (darkMode) Color.rgb(17, 17, 17) else Color.rgb(251, 249, 242))
            addView(ImageView(this@KartPadChooserActivity).apply {
                setImageResource(R.drawable.kartpad_checker)
                imageTintList = ColorStateList.valueOf(if (darkMode) Color.WHITE else Color.BLACK)
                alpha = if (darkMode) 1f else 0.65f
                scaleType = ImageView.ScaleType.CENTER_CROP
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }, FrameLayout.LayoutParams(dp(70), -1, Gravity.END))
            setPadding(dp(24), 0, dp(24), 0)
            addView(scroll, FrameLayout.LayoutParams(-1, -1))
        }
    }

    private fun showPreferredGame() {
        preferredLaunch.consumed = true
        AlertDialog.Builder(this)
            .setTitle(R.string.pref_title)
            .setSingleChoiceItems(preferredLabels(),
                KartPadPreferredGame.values.indexOf(KartPadPreferredGame.read(filesDir))) { dialog, which ->
                runCatching { KartPadPreferredGame.write(filesDir, KartPadPreferredGame.values[which]) }
                    .onSuccess {
                        dialog.dismiss()
                        updatePreferenceLabel()
                        showStatus(getString(R.string.pref_saved))
                    }
                    .onFailure {
                        dialog.dismiss()
                        showStatus(getString(R.string.pref_failed))
                    }
            }
            .setNegativeButton(R.string.action_cancel, null)
            .show()
    }

    private fun showGraphicsEngine() {
        val current = KartPadNativeRuntime.engines.indexOf(KartPadNativeRuntime.engine(filesDir))
        AlertDialog.Builder(this)
            .setTitle(R.string.gfx_title)
            .setSingleChoiceItems(KartPadNativeRuntime.labels, current) { dialog, which ->
                dialog.dismiss()
                runCatching { KartPadNativeRuntime.setEngine(filesDir, KartPadNativeRuntime.engines[which]) }
                    .onSuccess {
                        rebuildContent()
                        val engine = getString(if (which == 0) R.string.gfx_classic else R.string.gfx_beta)
                        showStatus(if (pausedProfile() != null)
                            getString(R.string.gfx_paused_next, engine)
                            else if (which == 0) getString(R.string.gfx_next_start, engine)
                            else if (KartPadNativeRuntime.isLikelyAdreno())
                                getString(R.string.gfx_adreno, engine)
                            else getString(R.string.gfx_if_wrong, engine))
                    }
                    .onFailure { showStatus(getString(R.string.gfx_save_failed)) }
            }
            .setNegativeButton(R.string.action_cancel, null)
            .show()
    }

    private fun showSetupHelp() {
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(16), dp(24), dp(16))
        }
        fun section(title: String, body: String) {
            column.addView(label(title, 22f).apply { isAccessibilityHeading = true }, layout(dp(12)))
            column.addView(label(body, 16f, true), layout(dp(24)))
        }
        section(getString(R.string.help_s1_title), getString(R.string.help_s1_body))
        section(getString(R.string.help_s2_title), getString(R.string.help_s2_body, RetroRewindRelease.VERSION))
        section(getString(R.string.help_s3_title), getString(R.string.help_s3_body))
        column.addView(link(getString(R.string.help_setup_guide)) { openGuide("INSTALL_ANDROID.md") }, layout())
        column.addView(link(getString(R.string.help_troubleshooting)) { openGuide("SUPPORT.md") }, layout())
        column.addView(link(getString(R.string.help_report)) {
            startActivity(Intent(this, KartPadProblemReportActivity::class.java))
        }, layout())
        column.addView(label(getString(R.string.help_version, BuildConfig.VERSION_NAME, BuildConfig.VERSION_CODE), 13f, true), layout(dp(12)))
        // Only before a game starts in this process: a loaded pack stays in use
        // until KartPad restarts, and the new one is used from the next launch.
        if (KartPadGamePack.required && !KartPadGamePack.bundled && KartPadGamePack.isInstalled(this) &&
            pausedProfile() == null) {
            column.addView(Button(this).apply {
                text = getString(R.string.help_replace_pack)
                isAllCaps = false
                setTextColor(secondaryForeground)
                setBackgroundColor(Color.TRANSPARENT)
                setOnClickListener {
                    AlertDialog.Builder(this@KartPadChooserActivity)
                        .setTitle(R.string.replace_title)
                        .setMessage(R.string.replace_message)
                        .setNegativeButton(R.string.action_cancel, null)
                        .setPositiveButton(R.string.pack_choose_file) { _, _ ->
                            pendingProfile = null
                            startActivityForResult(
                                Intent(Intent.ACTION_OPEN_DOCUMENT)
                                    .addCategory(Intent.CATEGORY_OPENABLE)
                                    .setType("*/*"),
                                REQUEST_GAME_PACK,
                            )
                        }
                        .show()
                }
            }, layout(0))
        }
        column.addView(Button(this).apply {
            text = getString(R.string.export_button)
            isAllCaps = false
            setTextColor(secondaryForeground)
            setBackgroundColor(Color.TRANSPARENT)
            setOnClickListener {
                AlertDialog.Builder(this@KartPadChooserActivity)
                    .setTitle(R.string.export_title)
                    .setMessage(R.string.export_message)
                    .setNegativeButton(R.string.action_cancel, null)
                    .setPositiveButton(R.string.export_save) { _, _ ->
                        val sessions = runCatching { KartPadDiagnosticExport.sessions(this@KartPadChooserActivity) }.getOrDefault(emptyList())
                        if (sessions.isEmpty()) {
                            // Early startup failures still have OS exit history, even without console.log.
                            exportSession = null
                            startActivityForResult(Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                                addCategory(Intent.CATEGORY_OPENABLE)
                                type = "application/zip"
                                putExtra(Intent.EXTRA_TITLE, "KartPad-private-diagnostics.zip")
                            }, REQUEST_DIAGNOSTICS)
                        }
                        else AlertDialog.Builder(this@KartPadChooserActivity).setTitle(R.string.export_choose_session)
                            .setItems(sessions.map { getString(R.string.export_last_written, it.profileLabel, java.util.Date(it.modified).toString()) }.toTypedArray()) { _, index ->
                                exportSession = sessions[index].id
                                startActivityForResult(Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                                    addCategory(Intent.CATEGORY_OPENABLE)
                                    type = "application/zip"
                                    putExtra(Intent.EXTRA_TITLE, "KartPad-private-diagnostics.zip")
                                }, REQUEST_DIAGNOSTICS)
                            }.setNegativeButton(R.string.action_back, null).show()
                    }.show()
            }
        }, layout(0))

        if (pausedProfile() == null && KartPadSaveStorage.hasPendingGhost(filesDir)) {
            column.addView(Button(this).apply {
                text = getString(R.string.ghost_button)
                setOnClickListener {
                    AlertDialog.Builder(this@KartPadChooserActivity)
                        .setTitle(R.string.ghost_title)
                        .setMessage(R.string.ghost_message)
                        .setNegativeButton(R.string.ghost_keep, null)
                        .setPositiveButton(R.string.ghost_cancel) { _, _ ->
                            if (pausedProfile() == null) runCatching {
                                KartPadSaveStorage.cancelPendingGhost(filesDir)
                            }.onSuccess { visibility = View.GONE }
                                .onFailure { showStatus(getString(R.string.ghost_failed)) }
                        }.show()
                }
            }, layout(0))
        }

        if (pausedProfile() == null && KartPadRatingStorage.hasPending(filesDir)) {
            column.addView(Button(this).apply {
                text = getString(R.string.rating_button)
                setOnClickListener {
                    AlertDialog.Builder(this@KartPadChooserActivity)
                        .setTitle(R.string.rating_title)
                        .setMessage(R.string.rating_message)
                        .setNegativeButton(R.string.rating_keep, null)
                        .setPositiveButton(R.string.rating_cancel) { _, _ ->
                            if (pausedProfile() == null) runCatching {
                                KartPadRatingStorage.cancelPending(filesDir)
                            }.onSuccess { visibility = View.GONE }
                                .onFailure { showStatus(getString(R.string.rating_failed)) }
                        }.show()
                }
            }, layout(0))
        }

        if (pausedProfile() == null) column.addView(Button(this).apply {
            fun refresh() {
                text = getString(R.string.renderer_button, getString(if (KartPadRendererDiagnostics.enabled(context)) R.string.renderer_on else R.string.renderer_off))
            }
            refresh()
            isAllCaps = false
            setTextColor(secondaryForeground)
            setBackgroundColor(Color.TRANSPARENT)
            setOnClickListener {
                val enable = !KartPadRendererDiagnostics.enabled(context)
                AlertDialog.Builder(this@KartPadChooserActivity)
                    .setTitle(R.string.renderer_title)
                    .setMessage(R.string.renderer_message)
                    .setNegativeButton(R.string.action_cancel, null)
                    .setPositiveButton(if (enable) R.string.action_enable else R.string.action_turn_off) { _, _ ->
                        if (!KartPadRendererDiagnostics.setEnabled(context, enable)) {
                            showStatus(getString(R.string.renderer_failed))
                        }
                        refresh()
                    }.show()
            }
        }, layout(0))


        column.addView(Button(this).apply {
            text = getString(R.string.chargfx_button)
            isAllCaps = false
            setTextColor(secondaryForeground)
            setBackgroundColor(Color.TRANSPARENT)
            setOnClickListener { KartPadCharacterGraphicsTestDialog.show(this@KartPadChooserActivity) }
        }, layout(0))

        val scroll = ScrollView(this).apply { addView(column) }
        AlertDialog.Builder(this).setTitle(R.string.help_title).setView(scroll)
            .setPositiveButton(R.string.action_done, null).show()
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQUEST_GAME_PACK) {
            val source = data?.data
            if (resultCode != RESULT_OK || source == null) {
                pendingProfile = null
                return
            }
            showStatus(getString(R.string.pack_adding))
            KartPadGamePack.importInBackground(this, source) { error ->
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    if (error != null) {
                        pendingProfile = null
                        // A dialog, because the status line is reused by the game-data check.
                        AlertDialog.Builder(this)
                            .setTitle(R.string.pack_not_added)
                            .setMessage(error)
                            .setPositiveButton(R.string.action_ok, null)
                            .show()
                    } else {
                        showStatus(getString(R.string.pack_added))
                        pendingProfile?.let { profile -> pendingProfile = null; selectMode(profile) }
                    }
                }
            }
            return
        }
        if (requestCode != REQUEST_DIAGNOSTICS || resultCode != RESULT_OK) return
        val destination = data?.data ?: return
        val session = exportSession ?: run { showStatus(getString(R.string.diag_choose_again)); return }
        showStatus(getString(R.string.diag_exporting))
        validator.execute {
            val succeeded = runCatching {
                KartPadDiagnosticExport.write(applicationContext, destination, session)
            }.isSuccess
            runOnUiThread {
                if (!isFinishing && !isDestroyed) showStatus(
                    getString(if (succeeded) R.string.diag_saved else R.string.diag_failed),
                )
            }
        }
    }

    private fun showStatus(message: String) {
        status.text = message
        status.visibility = View.VISIBLE
    }

    private fun hideStatus(accessibilityMessage: String) {
        status.text = accessibilityMessage
        status.visibility = View.GONE
        status.announceForAccessibility(accessibilityMessage)
    }

    companion object {
        const val EXTRA_SKIP_PREFERRED_GAME = "dev.kartpad.android.SKIP_PREFERRED_GAME"
        private const val STATE_PREFERRED_CONSUMED = "preferred_launch_consumed"
        private const val LOG_TAG = "KartPadLauncher"
        private const val EXTRA_DEBUG_RETRO_NOT_INSTALLED =
            "dev.kartpad.android.TEST_MODE_CHOOSER_RETRO_NOT_INSTALLED"
        private const val EXTRA_DEBUG_GAME_DATA_VALID =
            "dev.kartpad.android.TEST_MODE_CHOOSER_GAME_DATA_VALID"
        private const val REQUEST_GAME_DATA = 4_303
        private const val REQUEST_DIAGNOSTICS = 4_304
        private const val REQUEST_GAME_PACK = 4_305
    }

    /** One focusable row retains the same selection callback and controller behavior. */
    private class ModeButton(
        context: android.content.Context, private val gameTitle: String,
        compact: Boolean, private val isRetro: Boolean, private val dark: Boolean,
    ) : LinearLayout(context) {
        private fun dp(value: Int) = (value * resources.displayMetrics.density + 0.5f).toInt()
        private val accent = if (isRetro) Color.rgb(255, 174, 20) else Color.rgb(26, 133, 255)
        private val primaryTextColor = if (dark) Color.rgb(247, 247, 247) else Color.rgb(12, 17, 26)
        private val red = if (dark) Color.rgb(255, 51, 66) else Color.rgb(204, 9, 31)
        private val icon = ImageView(context)
        private fun text(size: Float, color: Int) = TextView(context).apply {
            textSize = size
            setTextColor(color)
            includeFontPadding = false
        }
        private val badge = text(13f, if (dark) Color.rgb(170, 170, 170) else Color.rgb(94, 94, 94))
        private val action = text(16f, primaryTextColor).apply {
            gravity = Gravity.CENTER
            minHeight = dp(48)
            setPadding(dp(16), dp(14), dp(16), dp(14))
        }
        init {
            val stacked = resources.configuration.fontScale >= 1.3f || resources.configuration.screenWidthDp < 600
            orientation = if (stacked) VERTICAL else HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isClickable = true
            isFocusable = true
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES
            descendantFocusability = FOCUS_BLOCK_DESCENDANTS
            setPadding(dp(18), dp(16), dp(18), dp(16))
            val identity = LinearLayout(context).apply {
                orientation = HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                addView(icon, LayoutParams(dp(36), dp(36)).apply { marginEnd = dp(18) })
                addView(LinearLayout(context).apply {
                    orientation = VERTICAL
                    addView(text(if (compact) 22f else 28f, primaryTextColor).apply {
                        text = gameTitle
                        setTypeface(typeface, Typeface.BOLD)
                    })
                    addView(badge, LayoutParams(-1, -2).apply { topMargin = dp(4) })
                }, LayoutParams(-1, -2))
            }
            addView(identity, LayoutParams(if (stacked) -1 else 0, -2, if (stacked) 0f else 1f))
            addView(action, LayoutParams(if (stacked) -1 else dp(215), -2).apply {
                if (stacked) topMargin = dp(12) else marginStart = dp(16)
            })
        }
        override fun getAccessibilityClassName(): CharSequence = Button::class.java.name
        override fun setEnabled(enabled: Boolean) {
            super.setEnabled(enabled)
            alpha = if (enabled) 1f else 0.5f
        }
        fun setIcon(resource: Int) {
            icon.setImageResource(resource)
            icon.imageTintList = ColorStateList.valueOf(accent)
            icon.importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        fun update(status: String, actionTitle: String, metadata: String, primary: Boolean) {
            badge.text = context.getString(when (status) {
                "CURRENT GAME · PAUSED" -> R.string.mode_badge_paused
                "NEXT LAUNCH" -> R.string.mode_badge_next
                "READY TO PLAY" -> R.string.mode_badge_ready
                "BASE GAME REQUIRED" -> R.string.mode_badge_base_required
                else -> R.string.mode_badge_setup
            })
            action.text = "$actionTitle  →"
            action.setTextColor(Color.WHITE)
            action.background = GradientDrawable().apply {
                cornerRadius = dp(10).toFloat()
                setColor(if (isRetro) Color.rgb(20, 92, 204) else Color.rgb(228, 6, 27))
            }
            val current = status == "CURRENT GAME · PAUSED"
            val shape = GradientDrawable().apply {
                cornerRadius = dp(14).toFloat()
                setColor(if (current) { if (dark) Color.rgb(47, 24, 27) else Color.rgb(249, 232, 229) } else Color.TRANSPARENT)
            }
            background = RippleDrawable(ColorStateList.valueOf(Color.argb(60, 255, 51, 66)), shape, null)
            contentDescription = "$actionTitle, $gameTitle. $status. $metadata"
        }
    }
}
