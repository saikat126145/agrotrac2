package com.shuklaagroltd.agrotech

import android.Manifest
import android.app.Activity
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.print.PrintAttributes
import android.print.PrintManager
import android.provider.DocumentsContract
import android.util.Log
import android.webkit.JavascriptInterface
import android.webkit.WebView
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import org.json.JSONObject

class AgroTracBridge(
  private val context: Context,
  private val webViewProvider: () -> WebView?,
  private val onPickFolder: () -> Unit,
  private val onFolderCleared: () -> Unit,
  private val onRequestNotificationPermission: (() -> Unit)? = null,
  private val activityProvider: () -> Activity? = { null },
) {
  private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

  @JavascriptInterface
  fun pickBackupFolder() {
    onPickFolder()
  }

  @JavascriptInterface
  fun getBackupFolderLabel(): String {
    val treeUri = getSavedTreeUri() ?: return ""
    return extractFolderLabel(treeUri)
  }

  @JavascriptInterface
  fun readBackupFile(fileName: String): String {
    val treeUri = getSavedTreeUri() ?: return ""
    return try {
      val safeName = sanitizeFileName(fileName, DEFAULT_JSON_NAME)
      val parentId = DocumentsContract.getTreeDocumentId(treeUri)
      val targetUri = findChildDocument(treeUri, parentId, safeName) ?: return ""
      context.contentResolver.openInputStream(targetUri)?.bufferedReader(Charsets.UTF_8)?.use {
        it.readText()
      } ?: ""
    } catch (e: Exception) {
      Log.w(TAG, "Failed reading backup file from SAF folder", e)
      ""
    }
  }

  @JavascriptInterface
  fun saveSingleJsonBackup(
    jsonContent: String,
    jsonName: String,
    silent: Boolean,
  ): Boolean {
    val treeUri = getSavedTreeUri() ?: return false
    return try {
      val safeJsonName = sanitizeFileName(jsonName, DEFAULT_JSON_NAME)
      writeTextToTree(treeUri, safeJsonName, "application/json", jsonContent)
    } catch (e: Exception) {
      Log.w(TAG, "Failed saving single JSON backup to SAF folder", e)
      false
    }
  }

  @JavascriptInterface
  fun saveToBackupFolder(
    jsonContent: String,
    jsonName: String,
    csvContent: String,
    csvName: String,
    silent: Boolean,
  ): Boolean {
    // Single JSON backup ONLY — never auto-create CSV in local backup folder.
    return saveSingleJsonBackup(jsonContent, jsonName, silent)
  }

  @JavascriptInterface
  fun clearBackupFolder() {
    val saved = getSavedTreeUri()
    if (saved != null) {
      try {
        val flags =
          Intent.FLAG_GRANT_READ_URI_PERMISSION or
            Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        context.contentResolver.releasePersistableUriPermission(saved, flags)
      } catch (_: Exception) {
        // Ignore if permission was already revoked
      }
    }
    prefs.edit().remove(KEY_TREE_URI).apply()
    onFolderCleared()
  }

  @JavascriptInterface
  fun printPage() {
    val webView = webViewProvider() ?: return
    webView.post {
      val hostActivity = activityProvider() ?: return@post
      if (hostActivity.isFinishing || hostActivity.isDestroyed) return@post
      val printManager =
        hostActivity.getSystemService(Context.PRINT_SERVICE) as? PrintManager ?: return@post
      try {
        val adapter = webView.createPrintDocumentAdapter("AgroTrac_Bill")
        printManager.print("AgroTrac Document", adapter, PrintAttributes.Builder().build())
      } catch (e: Exception) {
        Log.w(TAG, "Failed to start print job", e)
      }
    }
  }

  @JavascriptInterface
  fun openExternalUrl(rawUrl: String): Boolean {
    val trimmed = rawUrl.trim()
    val uri =
      try {
        Uri.parse(trimmed)
      } catch (_: Exception) {
        return false
      }
    val scheme = uri.scheme?.lowercase().orEmpty()
    if (scheme != "https" && scheme != "http") return false
    return try {
      val intent = Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
      context.startActivity(intent)
      true
    } catch (e: Exception) {
      Log.w(TAG, "Failed opening external URL", e)
      false
    }
  }

  @JavascriptInterface
  fun showUpdateNotification(versionName: String, message: String, apkUrl: String): Boolean {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
      val granted =
        ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) ==
          PackageManager.PERMISSION_GRANTED
      if (!granted) {
        onRequestNotificationPermission?.invoke()
        return false
      }
    }
    return try {
      val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return false
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
        val channel =
          NotificationChannel(
            UPDATE_CHANNEL_ID,
            "AgroTrac Updates",
            NotificationManager.IMPORTANCE_DEFAULT,
          ).apply {
            description = "Notifies when a new AgroTrac version is available."
          }
        manager.createNotificationChannel(channel)
      }

      val cleanUrl = apkUrl.trim()
      val tapIntent =
        if (cleanUrl.startsWith("https://", ignoreCase = true) || cleanUrl.startsWith("http://", ignoreCase = true)) {
          Intent(Intent.ACTION_VIEW, Uri.parse(cleanUrl)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        } else {
          context.packageManager.getLaunchIntentForPackage(context.packageName)
            ?: Intent(context, MainActivity::class.java)
        }
      val pendingIntent =
        PendingIntent.getActivity(
          context,
          UPDATE_NOTIFICATION_ID,
          tapIntent,
          PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

      val title = if (versionName.isNotBlank()) "AgroTrac Update v$versionName" else "AgroTrac Update"
      val body = message.ifBlank { "A new version of AgroTrac is available." }
      val notification =
        NotificationCompat.Builder(context, UPDATE_CHANNEL_ID)
          .setSmallIcon(R.mipmap.ic_launcher)
          .setContentTitle(title)
          .setContentText(body)
          .setStyle(NotificationCompat.BigTextStyle().bigText(body))
          .setContentIntent(pendingIntent)
          .setAutoCancel(true)
          .setPriority(NotificationCompat.PRIORITY_DEFAULT)
          .build()

      manager.notify(UPDATE_NOTIFICATION_ID, notification)
      true
    } catch (e: Exception) {
      Log.w(TAG, "Failed showing update notification", e)
      false
    }
  }

  fun onFolderSelected(treeUri: Uri): String {
    prefs.edit().putString(KEY_TREE_URI, treeUri.toString()).apply()
    return extractFolderLabel(treeUri)
  }

  fun notifyFolderChanged(label: String) {
    val webView = webViewProvider() ?: return
    val quotedLabel = JSONObject.quote(label)
    webView.post {
      webView.evaluateJavascript(
        "if (typeof window.onAndroidBackupFolderChanged === 'function') { window.onAndroidBackupFolderChanged($quotedLabel); }",
        null,
      )
    }
  }

  private fun getSavedTreeUri(): Uri? {
    val raw = prefs.getString(KEY_TREE_URI, null)?.trim().orEmpty()
    if (raw.isEmpty()) return null
    val uri = Uri.parse(raw)
    val stillPermitted =
      context.contentResolver.persistedUriPermissions.any { perm ->
        perm.uri == uri && perm.isWritePermission && perm.isReadPermission
      }
    return if (stillPermitted) uri else null
  }

  private fun extractFolderLabel(treeUri: Uri): String {
    return try {
      val docId = DocumentsContract.getTreeDocumentId(treeUri)
      val docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)
      context.contentResolver
        .query(docUri, arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME), null, null, null)
        ?.use { cursor ->
          if (cursor.moveToFirst()) {
            val name = cursor.getString(0)
            if (!name.isNullOrBlank()) return name
          }
        }
      docId.substringAfterLast(':').substringAfterLast('/').ifBlank { "Backup Folder" }
    } catch (_: Exception) {
      "Backup Folder"
    }
  }

  private fun writeTextToTree(
    treeUri: Uri,
    fileName: String,
    mimeType: String,
    content: String,
  ): Boolean {
    val parentId = DocumentsContract.getTreeDocumentId(treeUri)
    val parentDocUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, parentId)
    val existingUri = findChildDocument(treeUri, parentId, fileName)
    val targetUri =
      existingUri
        ?: DocumentsContract.createDocument(context.contentResolver, parentDocUri, mimeType, fileName)
        ?: return false

    context.contentResolver.openOutputStream(targetUri, "wt")?.use { out ->
      out.write(content.toByteArray(Charsets.UTF_8))
      out.flush()
    } ?: return false
    return true
  }

  private fun findChildDocument(treeUri: Uri, parentDocId: String, targetName: String): Uri? {
    val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentDocId)
    val projection =
      arrayOf(
        DocumentsContract.Document.COLUMN_DOCUMENT_ID,
        DocumentsContract.Document.COLUMN_DISPLAY_NAME,
      )
    return try {
      context.contentResolver.query(childrenUri, projection, null, null, null)?.use { cursor ->
        while (cursor.moveToNext()) {
          val id = cursor.getString(0)
          val name = cursor.getString(1)
          if (name == targetName && !id.isNullOrBlank()) {
            return DocumentsContract.buildDocumentUriUsingTree(treeUri, id)
          }
        }
        null
      }
    } catch (e: Exception) {
      Log.w(TAG, "Failed querying SAF folder children", e)
      null
    }
  }

  private fun sanitizeFileName(raw: String?, fallback: String): String {
    val cleaned = raw?.trim().orEmpty().substringAfterLast('/').substringAfterLast('\\')
    if (cleaned.isEmpty() || cleaned == "." || cleaned == "..") return fallback
    return cleaned.replace(Regex("[^A-Za-z0-9._-]"), "_")
  }

  companion object {
    private const val TAG = "AgroTracBridge"
    private const val PREFS_NAME = "agrotrac_backup_prefs"
    private const val KEY_TREE_URI = "saf_tree_uri"
    private const val DEFAULT_JSON_NAME = "agrotrac_backup.json"
    private const val UPDATE_CHANNEL_ID = "agrotrac_updates"
    private const val UPDATE_NOTIFICATION_ID = 4102
  }
}
