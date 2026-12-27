package com.shuklaagroltd.agrotech

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Base64
import android.util.Log
import android.webkit.JavascriptInterface
import androidx.core.content.FileProvider
import java.io.File

class AndroidExportBridge(
  private val context: Context,
) {
  @JavascriptInterface
  fun isAvailable(): Boolean = true

  @JavascriptInterface
  fun saveFile(base64Data: String, fileName: String, mimeType: String): Boolean {
    return try {
      val bytes = decodeBase64Payload(base64Data) ?: return false
      val safeMime = normalizeMime(mimeType, fileName)
      val safeName = sanitizeFileName(fileName, defaultFileNameForMime(safeMime))

      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        val resolver = context.contentResolver
        val isImage = safeMime.startsWith("image/")
        val collection: Uri =
          if (isImage) {
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI
          } else {
            MediaStore.Downloads.EXTERNAL_CONTENT_URI
          }
        val relPath =
          if (isImage) {
            "${Environment.DIRECTORY_PICTURES}/AgroTrac"
          } else {
            "${Environment.DIRECTORY_DOWNLOADS}/AgroTrac"
          }
        val values =
          ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, safeName)
            put(MediaStore.MediaColumns.MIME_TYPE, safeMime)
            put(MediaStore.MediaColumns.RELATIVE_PATH, relPath)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
          }
        val uri = resolver.insert(collection, values) ?: return false
        try {
          resolver.openOutputStream(uri)?.use { out ->
            out.write(bytes)
            out.flush()
          } ?: run {
            resolver.delete(uri, null, null)
            return false
          }
          values.clear()
          values.put(MediaStore.MediaColumns.IS_PENDING, 0)
          resolver.update(uri, values, null, null)
          true
        } catch (e: Exception) {
          resolver.delete(uri, null, null)
          Log.w(TAG, "Failed writing MediaStore export file", e)
          false
        }
      } else {
        val subDir =
          if (safeMime.startsWith("image/")) Environment.DIRECTORY_PICTURES else Environment.DIRECTORY_DOWNLOADS
        val baseDir = context.getExternalFilesDir(subDir) ?: File(context.filesDir, "exports")
        val targetDir = File(baseDir, "AgroTrac").apply { mkdirs() }
        val targetFile = uniqueTargetFile(targetDir, safeName)
        targetFile.outputStream().use { out ->
          out.write(bytes)
          out.flush()
        }
        MediaScannerConnection.scanFile(
          context,
          arrayOf(targetFile.absolutePath),
          arrayOf(safeMime),
          null,
        )
        true
      }
    } catch (e: Exception) {
      Log.w(TAG, "saveFile failed", e)
      false
    }
  }

  @JavascriptInterface
  fun shareFile(base64Data: String, fileName: String, mimeType: String, title: String): Boolean {
    return try {
      val safeMime = normalizeMime(mimeType, fileName)
      val uri = writeTempReportUri(base64Data, fileName, safeMime) ?: return false
      val sendIntent =
        Intent(Intent.ACTION_SEND).apply {
          type = safeMime
          putExtra(Intent.EXTRA_STREAM, uri)
          if (title.isNotBlank()) {
            putExtra(Intent.EXTRA_SUBJECT, title)
            putExtra(Intent.EXTRA_TEXT, title)
          }
          addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
      val chooser =
        Intent.createChooser(sendIntent, title.ifBlank { "Share Report" }).apply {
          addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
      context.startActivity(chooser)
      true
    } catch (e: Exception) {
      Log.w(TAG, "shareFile failed", e)
      false
    }
  }

  @JavascriptInterface
  fun viewFile(base64Data: String, fileName: String, mimeType: String): Boolean {
    return try {
      val safeMime = normalizeMime(mimeType, fileName)
      val uri = writeTempReportUri(base64Data, fileName, safeMime) ?: return false
      val viewIntent =
        Intent(Intent.ACTION_VIEW).apply {
          setDataAndType(uri, safeMime)
          addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
      val packageManager = context.packageManager
      if (viewIntent.resolveActivity(packageManager) != null) {
        context.startActivity(viewIntent)
        true
      } else {
        val label =
          when (safeMime) {
            MIME_PDF -> "Open PDF"
            MIME_XLS, MIME_XLSX -> "Open Excel"
            MIME_CSV -> "Open CSV"
            MIME_JSON -> "Open JSON"
            MIME_JPEG, MIME_PNG -> "Open Image"
            else -> "Open File"
          }
        val chooser =
          Intent.createChooser(viewIntent, label).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
          }
        context.startActivity(chooser)
        true
      }
    } catch (e: Exception) {
      Log.w(TAG, "viewFile failed", e)
      false
    }
  }

  private fun writeTempReportUri(base64Data: String, fileName: String, safeMime: String): Uri? {
    val bytes = decodeBase64Payload(base64Data) ?: return null
    val reportsDir = File(context.cacheDir, "reports").apply { mkdirs() }
    cleanOldTempFiles(reportsDir)
    val safeName = sanitizeFileName(fileName, defaultFileNameForMime(safeMime))
    val targetFile = File(reportsDir, safeName)
    targetFile.outputStream().use { out ->
      out.write(bytes)
      out.flush()
    }
    return FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", targetFile)
  }

  private fun cleanOldTempFiles(dir: File) {
    try {
      val cutoff = System.currentTimeMillis() - 60L * 60L * 1000L
      dir.listFiles()?.forEach { f ->
        if (f.isFile && f.lastModified() < cutoff) {
          f.delete()
        }
      }
    } catch (_: Exception) {
      // Best-effort cleanup only
    }
  }

  private fun decodeBase64Payload(raw: String): ByteArray? {
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) return null
    val payload = trimmed.substringAfter(",", trimmed)
    return try {
      Base64.decode(payload, Base64.DEFAULT)
    } catch (_: Exception) {
      null
    }
  }

  private fun normalizeMime(raw: String, fileName: String = ""): String {
    val lower = raw.substringBefore(";").trim().lowercase()
    val ext = fileName.substringAfterLast('.', "").trim().lowercase()
    return when {
      lower == MIME_PDF || ext == "pdf" -> MIME_PDF
      lower == MIME_XLS || lower.contains("ms-excel") || ext == "xls" -> MIME_XLS
      lower == MIME_XLSX || lower.contains("spreadsheetml") || ext == "xlsx" -> MIME_XLSX
      lower == MIME_CSV || lower.contains("csv") || ext == "csv" -> MIME_CSV
      lower == MIME_JSON || lower.contains("json") || ext == "json" -> MIME_JSON
      lower == MIME_PNG || ext == "png" -> MIME_PNG
      lower == MIME_JPEG || lower == "image/jpg" || ext == "jpg" || ext == "jpeg" -> MIME_JPEG
      lower.startsWith("text/") -> MIME_TEXT
      else -> MIME_OCTET
    }
  }

  private fun defaultFileNameForMime(safeMime: String): String =
    when (safeMime) {
      MIME_PDF -> "AgroTrac_Report.pdf"
      MIME_XLS -> "AgroTrac_Report.xls"
      MIME_XLSX -> "AgroTrac_Report.xlsx"
      MIME_CSV -> "AgroTrac_Ledger.csv"
      MIME_JSON -> "agrotrac_backup.json"
      MIME_PNG -> "AgroTrac_Report.png"
      MIME_JPEG -> "AgroTrac_Report.jpg"
      else -> "AgroTrac_Export.bin"
    }

  private fun sanitizeFileName(raw: String?, fallback: String): String {
    val cleaned = raw?.trim().orEmpty().substringAfterLast('/').substringAfterLast('\\')
    if (cleaned.isEmpty() || cleaned == "." || cleaned == "..") return fallback
    // Keep Unicode letters/marks (including Bengali) while stripping illegal filesystem characters
    val safe = cleaned.replace(Regex("[\\\\/:*?\"<>|\\p{Cntrl}]"), "_").trim()
    return safe.ifEmpty { fallback }
  }

  private fun uniqueTargetFile(dir: File, fileName: String): File {
    var candidate = File(dir, fileName)
    if (!candidate.exists()) return candidate
    val dot = fileName.lastIndexOf('.')
    val base = if (dot > 0) fileName.substring(0, dot) else fileName
    val ext = if (dot > 0) fileName.substring(dot) else ""
    var idx = 1
    while (candidate.exists() && idx < 100) {
      candidate = File(dir, "${base}_$idx$ext")
      idx++
    }
    return candidate
  }

  companion object {
    private const val TAG = "AndroidExportBridge"
    private const val MIME_JPEG = "image/jpeg"
    private const val MIME_PNG = "image/png"
    private const val MIME_PDF = "application/pdf"
    private const val MIME_XLS = "application/vnd.ms-excel"
    private const val MIME_XLSX = "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"
    private const val MIME_CSV = "text/csv"
    private const val MIME_JSON = "application/json"
    private const val MIME_TEXT = "text/plain"
    private const val MIME_OCTET = "application/octet-stream"
  }
}
