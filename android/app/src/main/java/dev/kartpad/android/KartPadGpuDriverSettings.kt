package dev.kartpad.android

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.system.Os
import android.widget.Toast
import java.io.File
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.zip.ZipFile
import java.util.zip.ZipInputStream
import org.json.JSONArray
import org.json.JSONObject

/**
 * Custom Vulkan drivers for Snapdragon phones (Turnip, or a newer Qualcomm driver), in the
 * AdrenoTools package format other Android emulators use: a .zip with meta.json and the driver .so.
 * Many Adreno rendering faults are driver bugs that only a different driver fixes.
 *
 * Adapted from DriftDroid's GpuDriverSettings.kt (github.com/dorPXP/driftdroid, GPL-3.0). KartPad
 * adds a start-failure fallback and refreshes the hook libraries when the app is updated.
 *
 * Packages are unpacked under files/KartPad/gpu_drivers/<name>/. The choice is passed to the
 * runtime through the environment at launch (runtime/src/android/gpu_driver.cpp), which loads it
 * before graphics start for either graphics engine. If a driver fails to load, the runtime uses
 * the phone's driver; if the game closes twice while starting with one, the next start goes back
 * to the phone's driver.
 */
internal object KartPadGpuDriverSettings {
    const val REQUEST_PICK_ZIP = 0x4b50
    private const val FAILED_STARTS_BEFORE_SYSTEM = 2
    private const val RUNS_NOW_NOTICE = "runs_now_notice_shown"
    private val hookLibraries =
        listOf("libmain_hook.so", "libhook_impl.so", "libfile_redirect_hook.so", "libgsl_alloc_hook.so")
    private val environment =
        listOf("KARTPAD_GPU_DRIVER_DIR", "KARTPAD_GPU_DRIVER_LIB", "KARTPAD_GPU_HOOK_DIR", "KARTPAD_GPU_TMP_DIR",
            "KARTPAD_GPU_DRIVER_STARTS", "KARTPAD_GPU_DRIVER_STATUS")

    private val sources = KartPadGpuDriverCatalog.defaultSources
    private data class Download(val label: String, val url: String)

    /** True when this start went back to the phone's driver because the chosen one kept failing. */
    @Volatile
    var fellBackToSystem = false
        private set

    private data class Driver(val dir: File, val name: String, val library: String, val details: String)

    private fun preferences(context: Context) = context.getSharedPreferences("kartpad_gpu_driver", Context.MODE_PRIVATE)
    private fun driversDir(context: Context) = File(File(KartPadStorageLocation.privateFilesDir(context), "KartPad"), "gpu_drivers")
    private fun hooksDir(context: Context) = File(driversDir(context), "hooks")
    private fun startsFile(context: Context) = File(driversDir(context), "starts")
    private fun statusFile(context: Context) = File(driversDir(context), "last-status")

    private fun installed(context: Context): List<Driver> =
        driversDir(context)
            .listFiles { file -> file.isDirectory && File(file, "meta.json").isFile }
            .orEmpty()
            .mapNotNull(::readDriver)
            .sortedBy { it.name.lowercase() }

    private fun readDriver(dir: File): Driver? =
        runCatching {
            val meta = JSONObject(File(dir, "meta.json").readText())
            val library = meta.getString("libraryName")
            if (library.contains('/') || !File(dir, library).isFile) return null
            val details = listOf(meta.optString("driverVersion"), meta.optString("description"))
                .filter { it.isNotBlank() }
                .joinToString(" - ")
            Driver(dir, meta.optString("name").ifBlank { dir.name }, library, details)
        }.getOrNull()

    private fun selected(context: Context): Driver? =
        preferences(context).getString("driver", null)
            ?.let { folder -> installed(context).firstOrNull { it.dir.name == folder } }

    /** For problem reports: the chosen driver's name, or null for the phone's own driver. */
    fun selectedName(context: Context): String? = selected(context)?.let { "${it.name} (${it.library})" }

    /**
     * Why the chosen driver didn't load on the latest start, or null when it loaded (or none was
     * chosen). The runtime writes the status (runtime/src/android/gpu_driver.cpp); without this the
     * menu kept naming a driver that had silently fallen back to the phone's.
     */
    fun loadProblem(context: Context): String? {
        if (selected(context) == null) return null
        val lines = runCatching { statusFile(context).readLines() }.getOrNull() ?: return null
        if (lines.firstOrNull() == "loaded") return null
        val reason = lines.getOrNull(1).orEmpty()
        val detail = lines.getOrNull(2).orEmpty()
        return listOf(reason, detail).filter { it.isNotBlank() }.joinToString(": ").ifBlank { "unknown" }
    }

    /** The GPU Driver row in Speed & Graphics. */
    fun menuDetail(context: Context): String {
        // Missing characters on Qualcomm's 512.762 drivers have only been fixed by a custom driver (#104).
        val name = selected(context)?.name
            ?: return context.getString(R.string.gpu_phone_s_driver_add_turnip_9f97)
        return if (loadProblem(context) != null) context.getString(R.string.gpu_phone_s_driver_didn_t_a186, name) else name
    }

    /** For problem reports: what actually ran, not just what was chosen. */
    fun reportState(context: Context): String {
        val name = selectedName(context) ?: return "system"
        return loadProblem(context)?.let { "$name not loaded, used system: $it" } ?: name
    }

    /**
     * The runtime needs the hook libraries as real files; they ship inside the APK, which Android
     * leaves packed. Copy them out, again whenever the app is updated.
     */
    private fun refreshHookLibraries(context: Context) {
        val hooks = hooksDir(context)
        val stamp = File(hooks, "app-version")
        val version = "${BuildConfig.VERSION_CODE}:${File(context.applicationInfo.sourceDir).lastModified()}"
        if (stamp.isFile && stamp.readText() == version && hookLibraries.all { File(hooks, it).isFile }) return
        hooks.mkdirs()
        ZipFile(context.applicationInfo.sourceDir).use { apk ->
            for (name in hookLibraries) {
                val entry = apk.getEntry("lib/arm64-v8a/$name") ?: error("$name is missing from the app")
                val part = File(hooks, "$name.part")
                apk.getInputStream(entry).use { input -> part.outputStream().use { input.copyTo(it) } }
                if (!part.renameTo(File(hooks, name))) error("Could not store $name")
            }
        }
        stamp.writeText(version)
    }

    /** Before the native runtime starts: pass the chosen driver, or nothing for the phone's own. */
    fun configureLaunch(context: Context) {
        environment.forEach { Os.unsetenv(it) }
        val driver = selected(context) ?: return
        val starts = startsFile(context)
        val failed = runCatching { starts.readText().trim().toInt() }.getOrDefault(0)
        if (failed >= FAILED_STARTS_BEFORE_SYSTEM) {
            preferences(context).edit().remove("driver").commit()
            starts.delete()
            fellBackToSystem = true
            return
        }
        runCatching {
            refreshHookLibraries(context)
            val tmp = File(context.codeCacheDir, "gpu_driver").apply { mkdirs() }
            Os.setenv("KARTPAD_GPU_DRIVER_DIR", driver.dir.absolutePath + "/", true)
            Os.setenv("KARTPAD_GPU_DRIVER_LIB", driver.library, true)
            Os.setenv("KARTPAD_GPU_HOOK_DIR", hooksDir(context).absolutePath + "/", true)
            Os.setenv("KARTPAD_GPU_TMP_DIR", tmp.absolutePath + "/", true)
            // The runtime marks this file failed if graphics can't start with the driver.
            Os.setenv("KARTPAD_GPU_DRIVER_STARTS", starts.absolutePath, true)
            // Written by the runtime when it loads the driver or falls back to the phone's.
            statusFile(context).delete()
            Os.setenv("KARTPAD_GPU_DRIVER_STATUS", statusFile(context).absolutePath, true)
            // Counted now, cleared by markStarted once the game has run for a minute.
            starts.writeText((failed + 1).toString())
        }.onFailure { environment.forEach { name -> Os.unsetenv(name) } }
    }

    /** The game ran for a while: this start with the chosen driver did not fail. */
    fun markStarted(context: Context) {
        startsFile(context).delete()
    }

    /**
     * Until 0.8.9 a chosen driver never loaded (the phone's always ran), so after updating it ran
     * for the first time with no warning, and on some phones that meant a broken picture or a
     * renderer error right away. Tell the player once, with a one-tap way back. Returns true when
     * the notice is shown, so the launcher doesn't start a game underneath it.
     */
    fun showRunsNowNotice(activity: Activity): Boolean {
        val preferences = preferences(activity)
        if (preferences.getBoolean(RUNS_NOW_NOTICE, false)) return false
        val driver = selected(activity)
        preferences.edit().putBoolean(RUNS_NOW_NOTICE, true).apply()
        if (driver == null) return false
        AlertDialog.Builder(activity)
            .setTitle(activity.getString(R.string.gpu_your_gpu_driver_now_runs_9313))
            .setMessage(activity.getString(R.string.gpu_you_chose_as_your_gpu_4a98, driver.name, driver.name))
            .setPositiveButton(activity.getString(R.string.gpu_use_phone_s_driver_2eaf)) { _, _ ->
                if (!select(activity, null)) {
                    Toast.makeText(activity, activity.getString(R.string.gpu_the_driver_choice_could_not_d0fe), Toast.LENGTH_LONG).show()
                }
            }
            .setNegativeButton(activity.getString(R.string.gpu_keep_521b, driver.name), null)
            // A choice is required: dismissing it shouldn't silently keep a driver never seen working.
            .setCancelable(false)
            .show()
        return true
    }

    private fun select(context: Context, driver: Driver?): Boolean =
        runCatching {
            if (driver != null) refreshHookLibraries(context)
            startsFile(context).delete()
            statusFile(context).delete()
            val edit = preferences(context).edit()
            if (driver == null) edit.remove("driver") else edit.putString("driver", driver.dir.name)
            // Chosen now, so the player knows it runs.
            edit.putBoolean(RUNS_NOW_NOTICE, true)
            check(edit.commit())
            // Dawn's saved Vulkan pipeline data belongs to the previous driver. Drivers should
            // reject another driver's data, but old Adreno drivers are the ones this is for.
            // The engine's own list of shaders (pipeline_cache.db) is driver-independent and stays.
            val cache = File(context.cacheDir, "KartPad")
            for (base in listOf("dawn_cache.db", "dawn_cache_wiicompiled.db")) {
                for (suffix in listOf("", "-wal", "-shm")) File(cache, base + suffix).delete()
            }
        }.isSuccess

    /** Deletes an installed custom driver directory. Reverts to Phone's Driver if it was selected. */
    fun removeDriver(context: Context, folderName: String): Boolean = runCatching {
        require(folderName.isNotBlank() && folderName != "hooks" && !folderName.contains('/'))
        val target = File(driversDir(context), folderName)
        if (!target.exists()) return@runCatching false
        val wasSelected = preferences(context).getString("driver", null) == folderName
        if (wasSelected) {
            check(select(context, null))
        }
        check(target.deleteRecursively())
        true
    }.getOrDefault(false)

    fun show(activity: Activity, onChanged: () -> Unit) {
        val drivers = installed(activity)
        val current = selected(activity)
        val problem = loadProblem(activity)
        val gpu = runCatching { KartPadPhoneAdviceDialog.gpu() }.getOrNull()
        val header = KartPadGpuDriverCatalog.headerSummary(gpu, current?.name, problem)
        var choice = drivers.indexOfFirst { it.dir == current?.dir } + 1
        val labels = (listOf(activity.getString(R.string.gpu_phone_s_driver_default_a85e)) +
            drivers.map { driver ->
                listOfNotNull(
                    driver.name,
                    driver.details.ifBlank { null },
                    if (driver.dir == current?.dir && problem != null) activity.getString(R.string.gpu_didn_t_load_last_start_09bd, problem) else null,
                ).joinToString("\n")
            }).toTypedArray()
        AlertDialog.Builder(activity)
            .setTitle(activity.getString(R.string.gpu_gpu_driver_snapdragon_0002))
            .setCustomTitle(android.widget.TextView(activity).apply {
                text = activity.getString(R.string.gpu_gpu_driver_snapdragon_09d0, header)
                textSize = 15f
                setPadding(48, 36, 48, 12)
            })
            .setSingleChoiceItems(labels, choice) { _, which -> choice = which }
            .setNeutralButton(if (drivers.isEmpty()) activity.getString(R.string.gpu_add_driver_0ad4) else activity.getString(R.string.gpu_add_manage_98a1)) { _, _ ->
                showAddOrManageDriver(activity, drivers.isNotEmpty(), onChanged)
            }
            .setNegativeButton(activity.getString(R.string.gpu_back_b52b), null)
            .setPositiveButton(activity.getString(R.string.gpu_save_efc0)) { _, _ ->
                val driver = drivers.getOrNull(choice - 1)
                if (driver?.dir == current?.dir) return@setPositiveButton
                if (!select(activity, driver)) {
                    Toast.makeText(activity, activity.getString(R.string.gpu_the_driver_choice_could_not_d0fe), Toast.LENGTH_LONG).show()
                    return@setPositiveButton
                }
                onChanged()
            }
            .show()
    }

    private fun showAddOrManageDriver(activity: Activity, hasInstalled: Boolean, onChanged: () -> Unit) {
        val items = buildList {
            add(activity.getString(R.string.gpu_download_a_driver_1d04))
            add(activity.getString(R.string.gpu_install_from_a_zip_file_1943))
            if (hasInstalled) add(activity.getString(R.string.gpu_remove_an_installed_driver_aca0))
            add(activity.getString(R.string.gpu_clear_vulkan_driver_cache_2a21))
        }.toTypedArray()
        AlertDialog.Builder(activity)
            .setTitle(activity.getString(R.string.gpu_gpu_driver_tools_b81b))
            .setItems(items) { _, which ->
                when (items[which]) {
                    activity.getString(R.string.gpu_download_a_driver_1d04) -> showSources(activity, onChanged)
                    activity.getString(R.string.gpu_install_from_a_zip_file_1943) -> pickZip(activity)
                    activity.getString(R.string.gpu_remove_an_installed_driver_aca0) -> showRemoveDriver(activity, onChanged)
                    activity.getString(R.string.gpu_clear_vulkan_driver_cache_2a21) -> {
                        val cleared = KartPadVulkanOptions.clearVulkanDriverCache(activity.cacheDir)
                        val message = if (cleared > 0) {
                            activity.getString(R.string.gpu_cleared_vulkan_driver_cache_files_b55d, cleared)
                        } else {
                            activity.getString(R.string.gpu_vulkan_driver_cache_is_already_da29)
                        }
                        Toast.makeText(activity, message, Toast.LENGTH_LONG).show()
                        show(activity, onChanged)
                    }
                }
            }
            .setNegativeButton(activity.getString(R.string.gpu_back_b52b)) { _, _ -> show(activity, onChanged) }
            .show()
    }

    private fun showRemoveDriver(activity: Activity, onChanged: () -> Unit) {
        val drivers = installed(activity)
        if (drivers.isEmpty()) {
            show(activity, onChanged)
            return
        }
        val current = selected(activity)
        val labels = drivers.map { driver ->
            val suffix = if (driver.dir == current?.dir) activity.getString(R.string.gpu_active_e92c) else ""
            listOfNotNull("${driver.name}$suffix", driver.details.ifBlank { null }).joinToString("\n")
        }.toTypedArray()
        AlertDialog.Builder(activity)
            .setTitle(activity.getString(R.string.gpu_remove_installed_driver_6959))
            .setItems(labels) { _, which ->
                val driver = drivers[which]
                val wasActive = driver.dir == current?.dir
                AlertDialog.Builder(activity)
                    .setTitle(activity.getString(R.string.gpu_remove_436e, driver.name))
                    .setMessage(if (wasActive) {
                        activity.getString(R.string.gpu_this_driver_is_currently_selected_f5bb)
                    } else {
                        activity.getString(R.string.gpu_remove_from_kartpad_s_installed_0f14, driver.name)
                    })
                    .setPositiveButton(activity.getString(R.string.gpu_remove_e963)) { _, _ ->
                        if (removeDriver(activity, driver.dir.name)) {
                            Toast.makeText(activity, activity.getString(R.string.gpu_removed_0d1c, driver.name), Toast.LENGTH_SHORT).show()
                            if (wasActive) onChanged() else show(activity, onChanged)
                        } else {
                            Toast.makeText(activity, activity.getString(R.string.gpu_could_not_remove_5dcd, driver.name), Toast.LENGTH_LONG).show()
                        }
                    }
                    .setNegativeButton(activity.getString(R.string.gpu_cancel_77df)) { _, _ -> showRemoveDriver(activity, onChanged) }
                    .show()
            }
            .setNegativeButton(activity.getString(R.string.gpu_back_b52b)) { _, _ -> show(activity, onChanged) }
            .show()
    }

    private fun showSources(activity: Activity, onChanged: () -> Unit) {
        val gpu = runCatching { KartPadPhoneAdviceDialog.gpu() }.getOrNull()
        val curated = KartPadGpuDriverCatalog.curateSources(gpu, sources)
        val labels = curated.map { it.label }.toTypedArray()
        AlertDialog.Builder(activity)
            .setTitle(activity.getString(R.string.gpu_download_a_driver_7724))
            .setItems(labels) { _, which -> listDownloads(activity, curated[which].source, gpu, onChanged) }
            .setNegativeButton(activity.getString(R.string.gpu_back_b52b)) { _, _ -> showAddOrManageDriver(activity, installed(activity).isNotEmpty(), onChanged) }
            .show()
    }

    private fun listDownloads(
        activity: Activity,
        source: KartPadGpuDriverCatalog.SourceSpec,
        gpu: KartPadPhoneAdvice.Gpu?,
        onChanged: () -> Unit,
    ) {
        val waiting = AlertDialog.Builder(activity).setTitle(source.title)
            .setMessage(activity.getString(R.string.gpu_looking_for_drivers_4cc6)).setCancelable(false).show()
        Thread {
            val result = runCatching { fetchDownloads(source, gpu) }
            activity.runOnUiThread {
                waiting.dismiss()
                if (activity.isFinishing) return@runOnUiThread
                val downloads = result.getOrNull()
                if (downloads.isNullOrEmpty()) {
                    AlertDialog.Builder(activity).setTitle(activity.getString(R.string.gpu_no_drivers_found_3955))
                        .setMessage(activity.getString(R.string.gpu_kartpad_couldn_t_list_drivers_534b, source.repository))
                        .setPositiveButton("OK") { _, _ -> showSources(activity, onChanged) }.show()
                    return@runOnUiThread
                }
                AlertDialog.Builder(activity)
                    .setTitle(source.title)
                    .setItems(downloads.map { it.label }.toTypedArray()) { _, which ->
                        download(activity, downloads[which], onChanged)
                    }
                    .setNegativeButton(activity.getString(R.string.gpu_back_b52b)) { _, _ -> showSources(activity, onChanged) }
                    .show()
            }
        }.start()
    }

    /** The newest releases' .zip assets, curated for the detected Adreno generation. */
    private fun fetchDownloads(
        source: KartPadGpuDriverCatalog.SourceSpec,
        gpu: KartPadPhoneAdvice.Gpu?,
    ): List<Download> {
        val releases = JSONArray(httpGet("https://api.github.com/repos/${source.repository}/releases?per_page=8")
            .bufferedReader().use { it.readText() })
        val assets = mutableListOf<KartPadGpuDriverCatalog.ReleaseAsset>()
        for (i in 0 until releases.length()) {
            val release = releases.getJSONObject(i)
            if (release.optBoolean("draft")) continue
            val title = release.optString("name").ifBlank { release.optString("tag_name") }
            val date = release.optString("published_at").take(10)
            val list = release.optJSONArray("assets") ?: continue
            for (j in 0 until list.length()) {
                val asset = list.getJSONObject(j)
                val name = asset.optString("name")
                val url = asset.optString("browser_download_url")
                if (!name.endsWith(".zip", ignoreCase = true) || !url.startsWith("https://")) continue
                if (asset.optLong("size") > MAX_PACKAGE_BYTES) continue
                assets += KartPadGpuDriverCatalog.ReleaseAsset(name, title, date, url)
            }
        }
        return KartPadGpuDriverCatalog.curateAssets(gpu, source.id, assets.take(24))
            .map { Download(it.label, it.asset.url) }
    }

    private fun download(activity: Activity, item: Download, onChanged: () -> Unit) {
        val waiting = AlertDialog.Builder(activity).setTitle(activity.getString(R.string.gpu_downloading_driver_18dc))
            .setMessage(item.label.substringBefore('\n')).setCancelable(false).show()
        Thread {
            val result = runCatching { httpGet(item.url).use { install(activity, it) } }
            activity.runOnUiThread {
                waiting.dismiss()
                if (activity.isFinishing) return@runOnUiThread
                val installedDriver = result.getOrNull()
                if (installedDriver == null) {
                    val error = result.exceptionOrNull()?.let { it.message ?: it.toString() } ?: activity.getString(R.string.gpu_unknown_error_3716)
                    AlertDialog.Builder(activity).setTitle(activity.getString(R.string.gpu_driver_not_installed_9ac4)).setMessage(error)
                        .setPositiveButton("OK", null).show()
                } else {
                    promptActivateInstalledDriver(activity, installedDriver, onChanged)
                }
            }
        }.start()
    }

    private fun promptActivateInstalledDriver(activity: Activity, driver: Driver, onChanged: () -> Unit) {
        AlertDialog.Builder(activity)
            .setTitle(activity.getString(R.string.gpu_driver_installed_1e3a))
            .setMessage(activity.getString(R.string.gpu_is_ready_switch_to_it_8e4b, driver.name))
            .setPositiveButton(activity.getString(R.string.gpu_use_5cc4, driver.name)) { _, _ ->
                if (!select(activity, driver)) {
                    Toast.makeText(activity, activity.getString(R.string.gpu_the_driver_choice_could_not_d0fe), Toast.LENGTH_LONG).show()
                } else {
                    onChanged()
                }
            }
            .setNegativeButton(activity.getString(R.string.gpu_choose_later_9206)) { _, _ -> show(activity, onChanged) }
            .show()
    }

    private fun httpGet(url: String): InputStream {
        val connection = URL(url).openConnection() as HttpURLConnection
        connection.connectTimeout = 15_000
        connection.readTimeout = 30_000
        connection.setRequestProperty("Accept", "application/vnd.github+json, application/octet-stream")
        connection.setRequestProperty("User-Agent", "KartPad/${BuildConfig.VERSION_NAME}")
        if (connection.responseCode !in 200..299) {
            val code = connection.responseCode
            connection.disconnect()
            error("The download failed (HTTP $code).")
        }
        return connection.inputStream
    }

    private fun pickZip(activity: Activity) {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT)
            .addCategory(Intent.CATEGORY_OPENABLE)
            // Packages are often named *.adpkg.zip and reported with assorted MIME types.
            .setType("*/*")
        activity.startActivityForResult(intent, REQUEST_PICK_ZIP)
    }

    /** From the activity's onActivityResult for [REQUEST_PICK_ZIP]. */
    fun onZipPicked(activity: Activity, uri: Uri?, onChanged: () -> Unit) {
        if (uri == null) return
        Thread {
            val result = runCatching {
                val input = activity.contentResolver.openInputStream(uri) ?: error(activity.getString(R.string.gpu_could_not_open_that_file_1952))
                input.use { install(activity, it) }
            }
            activity.runOnUiThread {
                if (activity.isFinishing) return@runOnUiThread
                val installedDriver = result.getOrNull()
                if (installedDriver == null) {
                    val error = result.exceptionOrNull()?.let { it.message ?: it.toString() } ?: activity.getString(R.string.gpu_unknown_error_3716)
                    AlertDialog.Builder(activity)
                        .setTitle(activity.getString(R.string.gpu_driver_not_installed_9ac4))
                        .setMessage(error)
                        .setPositiveButton("OK", null)
                        .show()
                } else {
                    promptActivateInstalledDriver(activity, installedDriver, onChanged)
                }
            }
        }.start()
    }

    private const val MAX_PACKAGE_BYTES = 512L * 1024 * 1024

    private fun install(context: Context, input: InputStream): Driver {
        val staging = File(driversDir(context), ".staging")
        staging.deleteRecursively()
        staging.mkdirs()
        try {
            ZipInputStream(input).use { zip ->
                var total = 0L
                while (true) {
                    val entry = zip.nextEntry ?: break
                    // Packages are flat; keeping only the file name also rules out path tricks.
                    val name = File(entry.name).name
                    if (entry.isDirectory || name.isEmpty() || name.startsWith(".")) continue
                    File(staging, name).outputStream().use { output ->
                        val buffer = ByteArray(1 shl 16)
                        while (true) {
                            val read = zip.read(buffer)
                            if (read < 0) break
                            total += read
                            if (total > MAX_PACKAGE_BYTES) error(context.getString(R.string.gpu_that_file_is_too_large_6cbb))
                            output.write(buffer, 0, read)
                        }
                    }
                }
            }
            val metaFile = File(staging, "meta.json")
            if (!metaFile.isFile) error(context.getString(R.string.gpu_that_is_not_a_driver_bc6d))
            val meta = runCatching { JSONObject(metaFile.readText()) }.getOrElse { error(context.getString(R.string.gpu_the_package_s_meta_json_e1ed)) }
            val library = meta.optString("libraryName")
            if (library.isBlank() || library.contains('/') || !File(staging, library).isFile) {
                error(context.getString(R.string.gpu_the_driver_package_is_incomplete_e17b))
            }
            if (meta.optInt("minApi", 0) > Build.VERSION.SDK_INT) {
                error(context.getString(R.string.gpu_this_driver_needs_a_newer_e9a6))
            }
            val name = meta.optString("name").ifBlank { "driver" }
            val folder = name.replace(Regex("[^A-Za-z0-9._-]+"), "_").trim('_', '.').ifBlank { "driver" }
            if (folder == "hooks") error(context.getString(R.string.gpu_that_package_name_is_reserved_dd07))
            val target = File(driversDir(context), folder)
            target.deleteRecursively()
            if (!staging.renameTo(target)) error(context.getString(R.string.gpu_could_not_store_the_driver_23dd))
            return readDriver(target) ?: error(context.getString(R.string.gpu_the_driver_package_could_not_da92))
        } finally {
            staging.deleteRecursively()
        }
    }
}
