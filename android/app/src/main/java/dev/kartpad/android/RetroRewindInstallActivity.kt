package dev.kartpad.android

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.lifecycle.LiveData
import java.util.concurrent.Executors

/** Production owner for visible, lifecycle-independent Retro Rewind installation work. */
internal class RetroRewindInstallActivity : Activity() {
    private lateinit var status: TextView
    private lateinit var detail: TextView
    private lateinit var progress: ProgressBar
    private lateinit var primary: Button
    private lateinit var cancel: Button
    private lateinit var workLiveData: LiveData<List<WorkInfo>>
    private val validator = Executors.newSingleThreadExecutor()
    private var validationGeneration = 0
    private var lastLoggedState = ""
    private val workObserver = androidx.lifecycle.Observer<List<WorkInfo>> { work ->
        renderWork(selectCurrent(work.orEmpty()))
    }

    override fun attachBaseContext(newBase: android.content.Context) {
        super.attachBaseContext(KartPadStorageLocation.wrap(KartPadLanguage.wrap(newBase)))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(buildContent())
        primary.setOnClickListener { requestNotificationPermissionOrInstall() }
        cancel.setOnClickListener {
            Log.i(LOG_TAG, "A3 installer UI cancel requested")
            RetroRewindInstallWork.cancel(this)
        }
        workLiveData = WorkManager.getInstance(applicationContext)
            .getWorkInfosForUniqueWorkLiveData(RetroRewindInstallWork.UNIQUE_NAME)
        workLiveData.observeForever(workObserver)
        if (BuildConfig.DEBUG && savedInstanceState == null &&
            intent.getBooleanExtra(EXTRA_DEBUG_FIXTURE, false)
        ) {
            primary.performClick()
        }
    }

    override fun onDestroy() {
        workLiveData.removeObserver(workObserver)
        validationGeneration += 1
        validator.shutdownNow()
        super.onDestroy()
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray,
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != NOTIFICATION_PERMISSION_REQUEST) return
        if (grantResults.singleOrNull() == PackageManager.PERMISSION_GRANTED) {
            enqueueInstall()
        } else {
            logState("notification-permission-required")
            renderRetry(
                getString(R.string.rr_notification_permission_is_required_so_4b1a),
            )
        }
    }

    private fun requestNotificationPermissionOrInstall() {
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(
                arrayOf(Manifest.permission.POST_NOTIFICATIONS),
                NOTIFICATION_PERMISSION_REQUEST,
            )
            return
        }
        enqueueInstall()
    }

    private fun enqueueInstall() {
        if (BuildConfig.DEBUG && intent.getBooleanExtra(EXTRA_DEBUG_FIXTURE, false)) {
            RetroRewindInstallWork.enqueueDebugFixture(this, steps = 120, delayMillis = 250)
        } else {
            RetroRewindInstallWork.enqueue(this)
        }
    }

    private fun buildContent(): View {
        val density = resources.displayMetrics.density
        fun dp(value: Int) = (value * density + 0.5f).toInt()
        fun label(text: String, size: Float, color: Int): TextView = TextView(this).apply {
            this.text = text
            textSize = size
            setTextColor(color)
            gravity = Gravity.CENTER
        }

        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(32), dp(28), dp(32), dp(28))
            setBackgroundColor(Color.rgb(24, 12, 22))
        }
        column.addView(label("KartPad", 34f, Color.WHITE), matchWrap(bottom = dp(4)))
        column.addView(
            label(getString(R.string.rr_retro_rewind_5387, RetroRewindRelease.VERSION), 22f, Color.rgb(255, 117, 76)),
            matchWrap(bottom = dp(18)),
        )
        column.addView(
            label(
                getString(R.string.rr_optional_community_content_for_extra_ec65),
                16f,
                Color.rgb(220, 211, 218),
            ),
            matchWrap(bottom = dp(22)),
        )
        status = label(getString(R.string.rr_checking_installation_8693), 20f, Color.WHITE)
        status.id = R.id.retro_rewind_install_status
        status.accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        column.addView(status, matchWrap(bottom = dp(8)))
        detail = label("", 15f, Color.rgb(190, 180, 188))
        detail.id = R.id.retro_rewind_install_detail
        column.addView(detail, matchWrap(bottom = dp(16)))
        progress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            id = R.id.retro_rewind_install_progress
            max = 1000
            isIndeterminate = true
        }
        column.addView(progress, matchFixed(dp(360), dp(8), dp(18)))
        primary = Button(this).apply {
            id = R.id.retro_rewind_install_primary
            text = getString(R.string.rr_download_official_pack_142d)
            contentDescription = text
        }
        column.addView(primary, matchFixed(dp(360), dp(56), dp(10)))
        cancel = Button(this).apply {
            id = R.id.retro_rewind_install_cancel
            text = getString(R.string.rr_cancel_installation_6bba)
            contentDescription = text
            visibility = View.GONE
        }
        column.addView(cancel, matchFixed(dp(360), dp(56), 0))

        return ScrollView(this).apply {
            isFillViewport = true
            addView(column)
        }
    }

    private fun matchWrap(bottom: Int) = LinearLayout.LayoutParams(
        LinearLayout.LayoutParams.MATCH_PARENT,
        LinearLayout.LayoutParams.WRAP_CONTENT,
    ).apply { bottomMargin = bottom }

    private fun matchFixed(width: Int, height: Int, bottom: Int) = LinearLayout.LayoutParams(
        width,
        height,
    ).apply { bottomMargin = bottom }

    private fun selectCurrent(work: List<WorkInfo>): WorkInfo? =
        work.firstOrNull { !it.state.isFinished } ?: work.lastOrNull()

    private fun renderWork(info: WorkInfo?) {
        if (info == null) {
            validateInstalled()
            return
        }
        validationGeneration += 1
        val data = if (info.state.isFinished) info.outputData else info.progress
        val phase = data.getString(RetroRewindInstallWork.KEY_PHASE).orEmpty()
        val completed = data.getLong(RetroRewindInstallWork.KEY_COMPLETED_BYTES, 0)
        val total = data.getLong(RetroRewindInstallWork.KEY_TOTAL_BYTES, 0)
        val active = !info.state.isFinished
        cancel.visibility = if (active) View.VISIBLE else View.GONE
        primary.visibility = if (active) View.GONE else View.VISIBLE
        when (info.state) {
            WorkInfo.State.ENQUEUED, WorkInfo.State.BLOCKED -> renderWaiting()
            WorkInfo.State.RUNNING -> renderProgress(phase, completed, total)
            WorkInfo.State.SUCCEEDED -> {
                if (BuildConfig.DEBUG && intent.getBooleanExtra(EXTRA_DEBUG_FIXTURE, false)) {
                    renderFixtureComplete()
                } else {
                    validateInstalled()
                }
            }
            WorkInfo.State.CANCELLED -> {
                logState("cancelled")
                renderRetry(getString(R.string.rr_installation_cancelled_the_partial_download_231d))
            }
            WorkInfo.State.FAILED -> {
                logState("failed")
                val error = data.getString(RetroRewindInstallWork.KEY_ERROR) ?: "unknown"
                val latest = data.getString(RetroRewindInstallWork.KEY_LATEST_VERSION)
                renderRetry(friendlyError(error, latest))
            }
        }
    }

    private fun validateInstalled() {
        val generation = ++validationGeneration
        renderChecking()
        validator.execute {
            val result = RetroRewindInstallValidator.validate(
                RetroRewindInstallStorage.installedRoot(filesDir).resolve(RetroRewindRelease.ROOT),
                RetroRewindInstallValidator.productionContract(),
            )
            runOnUiThread {
                if (generation != validationGeneration || isFinishing || isDestroyed) return@runOnUiThread
                if (result.isValid) renderInstalled() else renderNotInstalled()
            }
        }
    }

    private fun renderChecking() {
        status.text = getString(R.string.rr_checking_installation_8693)
        detail.text = getString(R.string.rr_verifying_the_installed_version_and_b912)
        progress.isIndeterminate = true
        progress.visibility = View.VISIBLE
        primary.visibility = View.GONE
        cancel.visibility = View.GONE
    }

    private fun renderWaiting() {
        logState("waiting")
        status.text = getString(R.string.rr_waiting_to_download_ea42)
        detail.text = getString(R.string.rr_connect_to_the_internet_to_6d7d)
        progress.isIndeterminate = true
        progress.visibility = View.VISIBLE
    }

    private fun renderProgress(phase: String, completed: Long, total: Long) {
        logState("running-$phase")
        status.text = when (phase) {
            "version" -> getString(R.string.rr_checking_retro_rewind_version_645b)
            "space" -> getString(R.string.rr_checking_free_space_e439)
            "extract" -> getString(R.string.rr_installing_retro_rewind_ad57)
            else -> getString(R.string.rr_downloading_retro_rewind_50c3)
        }
        if (total > 0 && completed in 0..total) {
            val percent = (completed * 100 / total).toInt()
            progress.isIndeterminate = false
            progress.progress = (completed * progress.max / total).toInt()
            detail.text = "$percent% • ${formatBytes(completed)} of ${formatBytes(total)}"
        } else {
            progress.isIndeterminate = true
            detail.text = getString(R.string.rr_you_can_leave_this_screen_f731)
        }
        progress.visibility = View.VISIBLE
    }

    private fun renderInstalled() {
        logState("installed")
        status.text = getString(R.string.rr_retro_rewind_is_ready_35be)
        detail.text = getString(R.string.rr_installed_version_passed_kartpad_s_7ff9, RetroRewindRelease.VERSION)
        progress.visibility = View.GONE
        primary.text = getString(R.string.rr_back_to_game_selection_3a90)
        primary.contentDescription = primary.text
        primary.setOnClickListener { openGameSelection() }
        primary.visibility = View.VISIBLE
        cancel.visibility = View.GONE
    }

    /**
     * Back to the game selector, where Retro Rewind is now ready to play. The selector runs in its
     * own process; this one ends, because a game already loaded here must restart to switch.
     */
    private fun openGameSelection() {
        startActivity(
            Intent(this, KartPadChooserActivity::class.java)
                .putExtra(KartPadChooserActivity.EXTRA_SKIP_PREFERRED_GAME, true)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK),
        )
        window.decorView.postDelayed({ kotlin.system.exitProcess(0) }, 250L)
    }

    private fun renderFixtureComplete() {
        logState("fixture-complete")
        status.text = "Installer UI fixture completed"
        detail.text = "The bounded test worker finished; no game data was installed."
        progress.visibility = View.GONE
        primary.visibility = View.GONE
        cancel.visibility = View.GONE
    }

    private fun renderNotInstalled() {
        logState("not-installed")
        status.text = getString(R.string.rr_retro_rewind_is_not_installed_02d1)
        detail.text = getString(R.string.rr_the_download_is_about_gib_e45a)
        progress.visibility = View.GONE
        primary.text = getString(R.string.rr_download_official_pack_142d)
        primary.contentDescription = primary.text
        primary.setOnClickListener { requestNotificationPermissionOrInstall() }
        primary.visibility = View.VISIBLE
        cancel.visibility = View.GONE
    }

    private fun renderRetry(message: String) {
        status.text = getString(R.string.rr_retro_rewind_needs_attention_e62d)
        detail.text = message
        progress.visibility = View.GONE
        primary.text = getString(R.string.rr_retry_installation_3166)
        primary.contentDescription = primary.text
        primary.setOnClickListener { requestNotificationPermissionOrInstall() }
    }

    private fun friendlyError(error: String, latestVersion: String?): String = when {
        error == "version-update-required" ->
            "Retro Rewind ${latestVersion ?: "a newer release"} requires a newer KartPad build before installation or online play."
        error.startsWith("version-") ->
            getString(R.string.rr_kartpad_could_not_verify_the_31ce)
        error.startsWith("space-") -> getString(R.string.rr_not_enough_safe_app_storage_77ec)
        error.startsWith("download-network_failure") -> getString(R.string.rr_the_download_could_not_reach_1de8)
        error.startsWith("download-") -> getString(R.string.rr_the_official_download_failed_its_9cb6)
        error.startsWith("install-") -> getString(R.string.rr_the_pack_could_not_be_632c)
        error == "recovery" -> getString(R.string.rr_kartpad_could_not_safely_recover_6fd4)
        else -> getString(R.string.rr_installation_failed_149f, error)
    }

    private fun formatBytes(bytes: Long): String {
        val gib = bytes.toDouble() / (1024.0 * 1024.0 * 1024.0)
        val mib = bytes.toDouble() / (1024.0 * 1024.0)
        return when {
            gib >= 0.1 -> String.format(java.util.Locale.US, "%.2f GiB", gib)
            mib >= 0.1 -> String.format(java.util.Locale.US, "%.1f MiB", mib)
            else -> "$bytes B"
        }
    }

    private fun logState(state: String) {
        if (state == lastLoggedState) return
        lastLoggedState = state
        Log.i(LOG_TAG, "A3 installer UI state=$state")
    }

    companion object {
        private const val LOG_TAG = "KartPadInstaller"
        private const val NOTIFICATION_PERMISSION_REQUEST = 0x4b50
        private const val EXTRA_DEBUG_FIXTURE = "dev.kartpad.android.TEST_RETRO_REWIND_INSTALLER_UI"
    }
}
