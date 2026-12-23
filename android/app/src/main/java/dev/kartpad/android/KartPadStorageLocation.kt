package dev.kartpad.android

import android.content.Context
import android.content.ContextWrapper
import android.os.Environment
import android.os.StatFs
import java.io.File

/**
 * Where KartPad keeps the files it writes (game data, Retro Rewind, saves, logs, Config.toml):
 * the private app storage by default, so existing installs keep working, or the app folder
 * (Android/data/<package>/files) of internal storage or an SD card. Every Context the app
 * attaches is wrapped so that filesDir answers with the chosen folder; the Kotlin code and
 * the native runtime (through KARTPAD_ANDROID_FILES_DIR and SDL's storage path) follow.
 * Code that must stay in private storage, because it is loaded as a library, asks
 * [privateFilesDir] instead.
 *
 * The choice is a pointer file in the private storage rather than a SharedPreferences entry:
 * the launcher, game and worker processes all read it, and a preference cached by another
 * process would go stale.
 */
internal object KartPadStorageLocation {
    private const val POINTER = "storage_location"
    private const val SUPPORT = "KartPad"
    private const val KEEP_PRIVATE = "gpu_drivers"

    class Volume(val directory: File, val label: String, val freeBytes: Long)

    /** The private app storage: the only place libraries (GPU drivers, game pack) can be loaded from. */
    fun privateFilesDir(context: Context): File = File(context.applicationInfo.dataDir, "files")

    fun wrap(base: Context): Context = object : ContextWrapper(base) {
        override fun getFilesDir(): File = root(base)
    }

    /** The folder that stands in for filesDir: the chosen app folder while it is mounted, else the private one. */
    fun root(context: Context): File {
        val private = privateFilesDir(context)
        val chosen = runCatching {
            File(private, POINTER).takeIf { it.isFile }?.readText()?.trim()
        }.getOrNull()
        if (chosen.isNullOrEmpty()) return private
        val directory = File(chosen)
        return if (mountedAppFolders(context).any { it.absolutePath == directory.absolutePath }) directory else private
    }

    private fun mountedAppFolders(context: Context): List<File> =
        context.getExternalFilesDirs(null).orEmpty().filterNotNull().filter {
            Environment.getExternalStorageState(it) == Environment.MEDIA_MOUNTED
        }

    /** The private storage, then the app folder of each mounted volume (index 0 is internal, the others SD or USB). */
    fun volumes(context: Context, labelFor: (Int) -> String): List<Volume> {
        val private = privateFilesDir(context)
        val result = mutableListOf(Volume(private, labelFor(0), free(private)))
        mountedAppFolders(context).forEachIndexed { index, folder ->
            result += Volume(folder, labelFor(if (index == 0 && isInternal(folder)) 1 else 2), free(folder))
        }
        return result
    }

    private fun isInternal(folder: File) =
        folder.absolutePath.startsWith(Environment.getExternalStorageDirectory().absolutePath)

    private fun free(directory: File): Long =
        runCatching { StatFs(directory.absolutePath).availableBytes }.getOrDefault(-1L)

    /**
     * Makes [target] the storage folder. Whatever KartPad stored in the current one moves along,
     * except the GPU drivers, which must stay private. Throws, leaving the choice unchanged,
     * when the target lacks room or a copy fails.
     */
    fun choose(context: Context, target: File, progress: (String) -> Unit) {
        val current = root(context)
        val private = privateFilesDir(context)
        if (current.absolutePath != target.absolutePath) {
            val from = File(current, SUPPORT)
            val to = File(target, SUPPORT)
            if (from.isDirectory) {
                val needed = size(from)
                val room = free(target)
                if (room in 0 until needed) {
                    throw IllegalArgumentException("Not enough free space on that storage to move the game data.")
                }
                to.mkdirs()
                move(from, to, progress)
            }
        }
        val pointer = File(private, POINTER)
        if (target.absolutePath == private.absolutePath) pointer.delete()
        else pointer.writeText(target.absolutePath)
    }

    private fun size(directory: File): Long = directory.walkTopDown()
        .filter { it.isFile && !(it.parentFile?.name == KEEP_PRIVATE || it.path.contains("/$KEEP_PRIVATE/")) }
        .sumOf { it.length() }

    private fun move(from: File, to: File, progress: (String) -> Unit) {
        for (entry in from.listFiles().orEmpty()) {
            if (entry.name == KEEP_PRIVATE) continue
            val destination = File(to, entry.name)
            if (entry.isDirectory) {
                check(destination.isDirectory || destination.mkdirs()) { "Could not create ${destination.name}." }
                move(entry, destination, progress)
                entry.delete()
            } else {
                if (!destination.exists()) {
                    progress(entry.name)
                    val partial = File(destination.path + ".moving")
                    entry.copyTo(partial, overwrite = true)
                    check(partial.length() == entry.length() && partial.renameTo(destination)) {
                        "Could not copy ${entry.name}."
                    }
                }
                entry.delete()
            }
        }
    }
}
