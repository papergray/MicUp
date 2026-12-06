package com.micplugin.plugin

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import android.util.Log
import java.io.File

data class ImportResult(
    val success: Boolean,
    val pluginDescriptor: PluginDescriptor? = null,
    val error: String = "",
)

object PluginImporter {

    private const val TAG = "PluginImporter"

    /**
     * Called when the user opens a plugin file from a file manager.
     * Copies it into the correct internal plugins dir and returns a descriptor.
     */
    fun importFromUri(context: Context, uri: Uri): ImportResult {
        return try {
            val fileName = resolveFileName(context, uri)
                ?: return ImportResult(false, error = "Could not read file name")

            val format = detectFormat(fileName)
                ?: return ImportResult(false, error = "Unknown plugin format: $fileName\nSupported: .so .clap .lv2")

            val destDir = destDir(context, format).also { it.mkdirs() }
            val destFile = File(destDir, fileName)

            // Copy bytes (previous copy is read-only, see below -> remove it first)
            if (destFile.exists()) { destFile.setWritable(true); destFile.delete() }
            context.contentResolver.openInputStream(uri)?.use { input ->
                destFile.outputStream().use { output -> input.copyTo(output) }
            } ?: return ImportResult(false, error = "Could not open file")
            markLoadable(destFile)

            Log.i(TAG, "Imported $fileName → ${destFile.absolutePath}")

            val descriptor = PluginDescriptor(
                id     = "${format.name.lowercase()}:${destFile.nameWithoutExtension}",
                name   = destFile.nameWithoutExtension.replace("_", " ").replace("-", " "),
                format = format,
                path   = destFile.absolutePath,
            )
            ImportResult(true, descriptor)

        } catch (e: Exception) {
            Log.e(TAG, "Import failed: $e")
            ImportResult(false, error = e.message ?: "Unknown error")
        }
    }

    /**
     * Android 11+ scoped storage and SELinux: dlopen() only works reliably on files inside the
     * app's own private storage (never /sdcard or /Android/data of another app), and Android 14
     * wants dynamically loaded code to be read-only. Fixes #20 "plugins can't be loaded on
     * Android 11+". Returns the path that must be passed to the native loader: the same path if
     * it is already internal, otherwise an internal copy (plus sibling .ttl files for LV2).
     * Falls back to the original path (load will then fail and be reported) if the copy fails.
     */
    fun ensureInternal(context: Context, path: String, format: PluginFormat): String {
        return try {
            val src = File(path)
            val internalRoot = context.filesDir.canonicalPath
            if (src.canonicalPath.startsWith(internalRoot)) { markLoadable(src); return path }
            if (!src.exists() || !src.canRead()) return path

            val destDir = destDir(context, format).also { it.mkdirs() }
            val dest = File(destDir, src.name)
            if (!dest.exists() || dest.length() != src.length() || dest.lastModified() < src.lastModified()) {
                if (dest.exists()) { dest.setWritable(true); dest.delete() }
                src.inputStream().use { i -> dest.outputStream().use { o -> i.copyTo(o) } }
            }
            markLoadable(dest)
            // LV2 port/parameter info lives in .ttl files next to the binary
            src.parentFile?.listFiles { f -> f.extension == "ttl" }?.forEach { ttl ->
                val t = File(destDir, ttl.name)
                if (!t.exists() || t.length() != ttl.length()) {
                    try { if (t.exists()) t.delete(); ttl.copyTo(t) } catch (_: Exception) {}
                }
            }
            Log.i(TAG, "Copied $path -> ${dest.absolutePath}")
            dest.absolutePath
        } catch (e: Exception) {
            Log.e(TAG, "ensureInternal failed for $path: $e")
            path
        }
    }

    private fun markLoadable(f: File) {
        try { f.setReadable(true, false); f.setExecutable(false); f.setWritable(false) } catch (_: Exception) {}
    }

    private fun resolveFileName(context: Context, uri: Uri): String? {
        // Try content resolver display name first
        if (uri.scheme == "content") {
            context.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
                val col = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (col >= 0 && cursor.moveToFirst()) return cursor.getString(col)
            }
        }
        // Fall back to path segment
        return uri.lastPathSegment?.substringAfterLast('/')
    }

    private fun detectFormat(fileName: String): PluginFormat? = when {
        fileName.endsWith(".clap") -> PluginFormat.CLAP
        fileName.endsWith(".lv2")  -> PluginFormat.LV2
        fileName.endsWith(".so")   -> guessFormatFromSoName(fileName)
        else -> null
    }

    /** Best-effort guess from .so filename conventions */
    private fun guessFormatFromSoName(name: String): PluginFormat = when {
        name.contains("vst3", ignoreCase = true) -> PluginFormat.VST3
        name.contains("lv2",  ignoreCase = true) -> PluginFormat.LV2
        name.contains("clap", ignoreCase = true) -> PluginFormat.CLAP
        else -> PluginFormat.VST3  // default to VST3 for generic .so
    }

    private fun destDir(context: Context, format: PluginFormat): File {
        val sub = when (format) {
            PluginFormat.LV2  -> "plugins/lv2"
            PluginFormat.CLAP -> "plugins/clap"
            PluginFormat.VST3 -> "plugins/vst3"
            else              -> "plugins"
        }
        return File(context.filesDir, sub)
    }
}
