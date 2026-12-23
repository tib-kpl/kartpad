package dev.kartpad.android

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import java.util.concurrent.Executors

/** Storage Access Framework owner for import/reimport and save-preserving removal. */
class KartPadGameDataActivity : Activity() {
    private lateinit var status: TextView
    private lateinit var importButton: Button
    private lateinit var importFolderButton: Button
    private lateinit var importZipButton: Button
    private lateinit var removeButton: Button
    private lateinit var storageButton: Button
    private lateinit var progress: ProgressBar
    private val worker = Executors.newSingleThreadExecutor()
    private var changed = false
    private var automaticActionConsumed = false

    override fun attachBaseContext(newBase: android.content.Context) {
        super.attachBaseContext(KartPadStorageLocation.wrap(KartPadLanguage.wrap(newBase)))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        changed = savedInstanceState?.getBoolean(STATE_CHANGED) ?: false
        automaticActionConsumed = savedInstanceState?.getBoolean(STATE_ACTION_CONSUMED) ?: false
        if (changed) setResult(RESULT_OK)
        setContentView(buildContent())
        importButton.setOnClickListener { chooseDiscImage() }
        importFolderButton.setOnClickListener { chooseExtractedFolder() }
        importZipButton.setOnClickListener { chooseZip() }
        removeButton.setOnClickListener { confirmRemoval() }
        storageButton.setOnClickListener { chooseStorage() }
        refreshStatus()
        val action = intent.getStringExtra(EXTRA_ACTION)
        if (!automaticActionConsumed && action != null) {
            automaticActionConsumed = true
            status.post {
                when (action) {
                    ACTION_IMPORT -> chooseDiscImage()
                    ACTION_IMPORT_FOLDER -> chooseExtractedFolder()
                    ACTION_REMOVE -> confirmRemoval()
                }
            }
        }
    }

    override fun onDestroy() {
        worker.shutdownNow()
        super.onDestroy()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putBoolean(STATE_CHANGED, changed)
        outState.putBoolean(STATE_ACTION_CONSUMED, automaticActionConsumed)
        super.onSaveInstanceState(outState)
    }

    private fun chooseExtractedFolder() {
        startActivityForResult(
            Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).apply {
                addFlags(
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or
                        Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION,
                )
            },
            REQUEST_EXTRACTED_FOLDER,
        )
    }

    private fun chooseDiscImage() {
        if (!BuildConfig.DISC_IMAGE_IMPORT) {
            status.text = getString(R.string.gd_disc_image_import_is_unavailable_6f3a)
            return
        }
        if (!KartPadCommonKey.isInstalled(filesDir)) {
            AlertDialog.Builder(this)
                .setTitle(getString(R.string.gd_disc_images_need_your_wii_7b39))
                .setMessage(
                    getString(R.string.gd_to_read_a_disc_image_3b11),
                )
                .setPositiveButton(getString(R.string.gd_use_extracted_folder_2ca0)) { _, _ -> chooseExtractedFolder() }
                .setNeutralButton(getString(R.string.gd_choose_common_key_bin_e0fc)) { _, _ -> chooseCommonKey() }
                .setNegativeButton(getString(R.string.gd_cancel_77df), null)
                .show()
            return
        }
        startActivityForResult(
            Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = "*/*"
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            },
            REQUEST_DISC_IMAGE,
        )
    }

    private fun chooseZip() {
        startActivityForResult(
            Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = "*/*"
                putExtra(
                    Intent.EXTRA_MIME_TYPES,
                    arrayOf("application/zip", "application/x-zip-compressed", "application/octet-stream"),
                )
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            },
            REQUEST_ZIP,
        )
    }

    private fun chooseCommonKey() {
        startActivityForResult(
            Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = "*/*"
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            },
            REQUEST_COMMON_KEY,
        )
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (resultCode != RESULT_OK) return
        val selected = data?.data ?: return
        if (requestCode == REQUEST_COMMON_KEY) {
            runCatching { KartPadCommonKey.install(contentResolver, selected, filesDir) }
                .onSuccess { chooseDiscImage() }
                .onFailure { error -> showImportFailure(error) }
            return
        }
        if (requestCode == REQUEST_DISC_IMAGE) {
            importDiscImage(selected)
            return
        }
        if (requestCode == REQUEST_ZIP) {
            importZip(selected)
            return
        }
        if (requestCode != REQUEST_EXTRACTED_FOLDER) return
        val tree = selected
        runCatching {
            contentResolver.takePersistableUriPermission(tree, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        setWorking(true, getString(R.string.gd_checking_the_selected_folder_06f6))
        worker.execute {
            runCatching {
                KartPadGameDataStorage.importExtractedTree(contentResolver, tree, filesDir) { message ->
                    runOnUiThread { status.text = message }
                }
            }.onSuccess { result ->
                runOnUiThread {
                    changed = true
                    setResult(RESULT_OK)
                    setWorking(false, getString(R.string.gd_game_data_is_installed_and_2745, result.files))
                    AlertDialog.Builder(this)
                        .setTitle(getString(R.string.gd_game_data_imported_f566))
                        .setMessage(getString(R.string.gd_restart_kartpad_to_use_the_6272))
                        .setPositiveButton(getString(R.string.gd_done_e9b4)) { _, _ -> finishWithResult() }
                        .setNegativeButton(getString(R.string.gd_keep_managing_4de2), null)
                        .show()
                }
            }.onFailure { error ->
                runOnUiThread {
                    setWorking(false, safeError(error, getString(R.string.gd_the_selected_folder_could_not_f5ac)))
                    AlertDialog.Builder(this)
                        .setTitle(getString(R.string.gd_game_data_import_failed_1a42))
                        .setMessage(safeError(error, getString(R.string.gd_the_selected_folder_could_not_f5ac)))
                        .setNegativeButton(getString(R.string.gd_back_b52b), null)
                        .show()
                }
            }
        }
    }

    private fun importDiscImage(image: android.net.Uri) {
        setWorking(true, getString(R.string.gd_opening_the_selected_wii_disc_2fd7))
        worker.execute {
            runCatching {
                KartPadGameDataStorage.importDiscImage(contentResolver, image, filesDir) { message ->
                    runOnUiThread { status.text = message }
                }
            }.onSuccess { result ->
                runOnUiThread { showImportSuccess(result) }
            }.onFailure { error ->
                runOnUiThread { showImportFailure(error) }
            }
        }
    }

    private fun importZip(zip: android.net.Uri) {
        setWorking(true, getString(R.string.gd_opening_the_zip_eb9b))
        worker.execute {
            runCatching {
                KartPadGameDataStorage.importZip(contentResolver, zip, filesDir) { message ->
                    runOnUiThread { status.text = message }
                }
            }.onSuccess { result ->
                runOnUiThread { showImportSuccess(result) }
            }.onFailure { error ->
                runOnUiThread { showImportFailure(error) }
            }
        }
    }

    private fun showImportSuccess(result: KartPadGameDataStorage.ImportResult) {
        changed = true
        setResult(RESULT_OK)
        setWorking(false, getString(R.string.gd_game_data_is_installed_and_2745, result.files))
        AlertDialog.Builder(this)
            .setTitle(getString(R.string.gd_game_data_imported_f566))
            .setMessage(getString(R.string.gd_restart_kartpad_to_use_the_6272))
            .setPositiveButton(getString(R.string.gd_done_e9b4)) { _, _ -> finishWithResult() }
            .setNegativeButton(getString(R.string.gd_keep_managing_4de2), null)
            .show()
    }

    private fun showImportFailure(error: Throwable) {
        android.util.Log.e("KartPadDiscImport", "Disc-image import failed", error)
        setWorking(false, safeError(error, getString(R.string.gd_the_selected_game_data_could_d270)))
        AlertDialog.Builder(this)
            .setTitle(getString(R.string.gd_game_data_import_failed_1a42))
            .setMessage(safeError(error, getString(R.string.gd_the_selected_game_data_could_d270)))
            .setNegativeButton(getString(R.string.gd_back_b52b), null)
            .show()
    }

    private fun confirmRemoval() {
        AlertDialog.Builder(this)
            .setTitle(getString(R.string.gd_remove_stored_game_data_e7e0))
            .setMessage(getString(R.string.gd_the_private_extracted_game_files_aafd))
            .setNegativeButton(getString(R.string.gd_cancel_77df), null)
            .setPositiveButton(getString(R.string.gd_remove_e963)) { _, _ ->
                runCatching { KartPadGameDataStorage.scheduleRemoval(filesDir) }
                    .onSuccess {
                        changed = true
                        setResult(RESULT_OK)
                        refreshStatus()
                        AlertDialog.Builder(this)
                            .setTitle(getString(R.string.gd_game_data_removal_scheduled_b834))
                            .setMessage(getString(R.string.gd_restart_kartpad_to_remove_the_1999))
                            .setNeutralButton(getString(R.string.gd_undo_39fc)) { _, _ ->
                                KartPadGameDataStorage.cancelRemoval(filesDir)
                                changed = false
                                setResult(RESULT_CANCELED)
                                refreshStatus()
                            }
                            .setPositiveButton(getString(R.string.gd_done_e9b4)) { _, _ -> finishWithResult() }
                            .show()
                    }
                    .onFailure { error ->
                        AlertDialog.Builder(this)
                            .setTitle(getString(R.string.gd_game_data_removal_failed_f5f9))
                            .setMessage(safeError(error, getString(R.string.gd_the_removal_could_not_be_a9f7)))
                            .setNegativeButton(getString(R.string.gd_back_b52b), null)
                            .show()
                    }
            }
            .show()
    }

    // Private storage, or the app folder of internal storage or an SD card; stored files move along.
    private fun chooseStorage() {
        val volumes = KartPadStorageLocation.volumes(this) { kind ->
            getString(
                when (kind) {
                    0 -> R.string.gd_private_app_storage_default_a7d3
                    1 -> R.string.gd_app_folder_internal_storage_1f96
                    else -> R.string.gd_app_folder_sd_card_c30b
                },
            )
        }
        val current = filesDir.absolutePath
        val items = volumes.map {
            val free = if (it.freeBytes < 0) "" else "  -  " + getString(R.string.gd_gb_free_e5a8, it.freeBytes / 1e9)
            it.label + free + (if (it.directory.absolutePath == current) "  *" else "") + "\n" + it.directory.absolutePath
        }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle(getString(R.string.gd_storage_location_5c2e))
            .setItems(items) { _, which ->
                val target = volumes[which].directory
                if (target.absolutePath == current) return@setItems
                setWorking(true, getString(R.string.gd_moving_game_data_2b64))
                worker.execute {
                    val error = runCatching {
                        KartPadStorageLocation.choose(this, target) { name -> runOnUiThread { status.text = name } }
                    }.exceptionOrNull()
                    runOnUiThread {
                        if (isDestroyed) return@runOnUiThread
                        changed = true
                        setResult(RESULT_OK)
                        setWorking(false, "")
                        refreshStatus()
                        if (error != null) {
                            AlertDialog.Builder(this)
                                .setTitle(getString(R.string.gd_storage_location_5c2e))
                                .setMessage(safeError(error, getString(R.string.gd_the_game_data_could_not_be_moved_90e2)))
                                .setPositiveButton(getString(R.string.gd_back_b52b), null)
                                .show()
                        } else {
                            AlertDialog.Builder(this)
                                .setTitle(getString(R.string.gd_storage_location_5c2e))
                                .setMessage(getString(R.string.gd_restart_kartpad_to_use_the_new_storage_41ab))
                                .setPositiveButton(getString(R.string.gd_done_e9b4)) { _, _ -> finishWithResult() }
                                .show()
                        }
                    }
                }
            }
            .setNegativeButton(getString(R.string.gd_cancel_77df), null)
            .show()
    }

    private fun refreshStatus() {
        val pending = KartPadGameDataStorage.removalScheduled(filesDir)
        val error = KartPadGameDataStorage.validationError(filesDir)
        status.text = when {
            pending -> getString(R.string.gd_removal_is_scheduled_for_the_54a4)
            error == null -> getString(R.string.gd_game_data_is_installed_and_7728)
            KartPadGameDataStorage.notImported(filesDir) ->
                getString(R.string.gd_no_game_data_yet_import_287e)
            else -> error
        }
        removeButton.isEnabled = error == null && !pending
    }

    private fun setWorking(working: Boolean, message: String) {
        progress.visibility = if (working) View.VISIBLE else View.GONE
        importButton.isEnabled = !working && BuildConfig.DISC_IMAGE_IMPORT
        importFolderButton.isEnabled = !working
        importZipButton.isEnabled = !working
        storageButton.isEnabled = !working
        removeButton.isEnabled = !working && KartPadGameDataStorage.validationError(filesDir) == null
        status.text = message
    }

    private fun finishWithResult() {
        setResult(if (changed) RESULT_OK else RESULT_CANCELED)
        finish()
    }

    private fun buildContent(): View {
        val density = resources.displayMetrics.density
        fun dp(value: Int) = (value * density + 0.5f).toInt()
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(28), dp(18), dp(28), dp(18))
            setBackgroundColor(Color.rgb(24, 12, 22))
        }
        column.addView(TextView(this).apply {
            text = getString(R.string.gd_game_data_saves_4f9b)
            textSize = 27f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
        })
        column.addView(TextView(this).apply {
            text = getString(R.string.gd_import_your_own_mario_kart_ae6f)
            textSize = 14f
            setTextColor(Color.LTGRAY)
            gravity = Gravity.CENTER
            setPadding(0, dp(5), 0, dp(10))
        })
        status = TextView(this).apply {
            textSize = 16f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            setPadding(0, dp(6), 0, dp(8))
        }
        column.addView(status)
        progress = ProgressBar(this).apply { visibility = View.GONE }
        column.addView(progress)
        importFolderButton = Button(this).apply {
            text = getString(R.string.gd_import_from_extracted_game_data_ed9a)
            contentDescription = getString(R.string.gd_recommended_choose_the_game_data_cbfa)
        }
        column.addView(importFolderButton)
        importZipButton = Button(this).apply {
            text = getString(R.string.gd_import_game_data_zip_7d5c)
            contentDescription = getString(R.string.gd_choose_a_zip_of_the_6c99)
        }
        column.addView(importZipButton)
        importButton = Button(this).apply {
            text = getString(R.string.gd_import_or_reimport_wii_disc_f3b2)
            contentDescription = getString(R.string.gd_choose_a_disc_image_needs_e7c8)
            isEnabled = BuildConfig.DISC_IMAGE_IMPORT
        }
        column.addView(importButton)
        column.addView(TextView(this).apply {
            text = getString(R.string.gd_disc_images_iso_wbfs_rvz_8747)
            textSize = 13f
            setTextColor(Color.LTGRAY)
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, dp(8))
        })
        storageButton = Button(this).apply {
            text = getString(R.string.gd_storage_location_5c2e)
            contentDescription = getString(R.string.gd_choose_where_game_data_is_stored_8d41)
        }
        column.addView(storageButton)
        removeButton = Button(this).apply {
            text = getString(R.string.gd_remove_stored_game_data_63c3)
            contentDescription = getString(R.string.gd_remove_stored_game_data_without_b1d3)
        }
        column.addView(removeButton)
        column.addView(Button(this).apply {
            text = getString(R.string.gd_done_e9b4)
            setOnClickListener { finishWithResult() }
        })
        return ScrollView(this).apply {
            isFillViewport = true
            addView(column)
        }
    }

    private fun safeError(error: Throwable, fallback: String): String {
        var cause = error
        while (cause.cause != null && cause.cause !== cause) cause = cause.cause!!
        return when {
            cause is android.system.ErrnoException && cause.errno == android.system.OsConstants.ENOSPC ->
                getString(R.string.gd_not_enough_free_storage_to_c386)
            cause is IllegalArgumentException && !cause.message.isNullOrBlank() -> cause.message!!
            cause is UnsatisfiedLinkError -> getString(R.string.gd_disc_image_support_could_not_da01)
            else -> fallback
        }
    }

    companion object {
        const val EXTRA_ACTION = "dev.kartpad.android.GAME_DATA_ACTION"
        const val ACTION_IMPORT = "import"
        const val ACTION_IMPORT_FOLDER = "import-folder"
        const val ACTION_REMOVE = "remove"
        private const val REQUEST_EXTRACTED_FOLDER = 4_401
        private const val REQUEST_DISC_IMAGE = 4_402
        private const val REQUEST_COMMON_KEY = 4_403
        private const val REQUEST_ZIP = 4_404
        private const val STATE_CHANGED = "changed"
        private const val STATE_ACTION_CONSUMED = "automatic_action_consumed"
    }
}
