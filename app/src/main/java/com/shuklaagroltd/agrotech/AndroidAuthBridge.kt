package com.shuklaagroltd.agrotech

import android.accounts.Account
import android.accounts.AccountManager
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import android.webkit.JavascriptInterface
import android.webkit.WebView
import androidx.activity.result.IntentSenderRequest
import com.google.android.gms.auth.GoogleAuthUtil
import com.google.android.gms.auth.api.identity.AuthorizationRequest
import com.google.android.gms.auth.api.identity.AuthorizationResult
import com.google.android.gms.auth.api.identity.Identity
import com.google.android.gms.common.AccountPicker
import com.google.android.gms.common.api.ApiException
import com.google.android.gms.common.api.Scope
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.security.MessageDigest
import org.json.JSONObject

class AndroidAuthBridge(
  private val activity: Activity,
  private val webViewProvider: () -> WebView?,
  private val onLaunchResolution: (IntentSenderRequest) -> Unit,
  private val onLaunchAccountPicker: (Intent) -> Unit,
) {
  private val prefs = activity.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
  private val authClient by lazy { Identity.getAuthorizationClient(activity) }
  @Volatile private var silentRefreshInFlight = false
  @Volatile private var authFlowSeq = 0L
  @Volatile private var pendingPickedEmail: String = ""

  @JavascriptInterface
  fun isAndroidApp(): Boolean = true

  @JavascriptInterface
  fun getAccessToken(): String {
    val token = prefs.getString(KEY_ACCESS_TOKEN, "").orEmpty()
    val expiresAt = prefs.getLong(KEY_EXPIRES_AT, 0L)
    if (token.isEmpty()) return ""
    if (expiresAt > 0L && System.currentTimeMillis() >= expiresAt) {
      prefs.edit().remove(KEY_ACCESS_TOKEN).remove(KEY_EXPIRES_AT).apply()
      return ""
    }
    return token
  }

  @JavascriptInterface
  fun getConnectedEmail(): String = prefs.getString(KEY_EMAIL, "").orEmpty()

  @JavascriptInterface
  fun getAppSignatureInfo(): String {
    val pkg = activity.packageName
    var sha1 = ""
    try {
      val pm = activity.packageManager
      val sigBytes =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
          val info = pm.getPackageInfo(pkg, PackageManager.GET_SIGNING_CERTIFICATES)
          val signingInfo = info.signingInfo
          val certs =
            if (signingInfo != null && signingInfo.hasMultipleSigners()) {
              signingInfo.apkContentsSigners
            } else {
              signingInfo?.signingCertificateHistory
            }
          certs?.firstOrNull()?.toByteArray()
        } else {
          @Suppress("DEPRECATION")
          val info = pm.getPackageInfo(pkg, PackageManager.GET_SIGNATURES)
          @Suppress("DEPRECATION")
          info.signatures?.firstOrNull()?.toByteArray()
        }
      if (sigBytes != null) {
        val digest = MessageDigest.getInstance("SHA-1").digest(sigBytes)
        sha1 = digest.joinToString(":") { b -> "%02X".format(b) }
      }
    } catch (e: Exception) {
      Log.w(TAG, "Failed to read APK SHA-1", e)
    }
    return JSONObject().put("packageName", pkg).put("sha1", sha1).toString()
  }

  @JavascriptInterface
  fun signInWithGoogle() {
    activity.runOnUiThread {
      authFlowSeq += 1L
      val savedEmail = prefs.getString(KEY_EMAIL, "").orEmpty().trim()
      if (savedEmail.isEmpty()) {
        launchAccountPickerForAuthorization()
      } else {
        pendingPickedEmail = savedEmail
        startAuthorization(silent = false, targetAccount = Account(savedEmail, GOOGLE_ACCOUNT_TYPE))
      }
    }
  }

  @JavascriptInterface
  fun refreshTokenSilently() {
    activity.runOnUiThread {
      val savedEmail = prefs.getString(KEY_EMAIL, "").orEmpty().trim()
      if (savedEmail.isEmpty()) {
        notifySilentRefreshResult(false, "", "")
        return@runOnUiThread
      }
      val existing = getAccessToken()
      val expiresAt = prefs.getLong(KEY_EXPIRES_AT, 0L)
      if (existing.isNotEmpty() && expiresAt - System.currentTimeMillis() > 5L * 60L * 1000L) {
        notifySilentRefreshResult(true, existing, savedEmail)
        return@runOnUiThread
      }
      if (silentRefreshInFlight) return@runOnUiThread
      silentRefreshInFlight = true
      startAuthorization(silent = true, targetAccount = Account(savedEmail, GOOGLE_ACCOUNT_TYPE))
    }
  }

  @JavascriptInterface
  fun switchGoogleAccount() {
    activity.runOnUiThread {
      authFlowSeq += 1L
      val oldToken = prefs.getString(KEY_ACCESS_TOKEN, "").orEmpty()
      clearLocalSession()
      pendingPickedEmail = ""
      if (oldToken.isNotEmpty()) {
        Thread {
          try {
            GoogleAuthUtil.clearToken(activity.applicationContext, oldToken)
          } catch (e: Exception) {
            Log.w(TAG, "Failed clearing cached Google token before switch", e)
          }
        }.start()
      }
      try {
        Identity.getSignInClient(activity).signOut().addOnCompleteListener {
          launchAccountPickerForAuthorization()
        }
      } catch (e: Exception) {
        Log.w(TAG, "Sign-out before switch failed; continuing with account picker", e)
        launchAccountPickerForAuthorization()
      }
    }
  }

  @JavascriptInterface
  fun signOut() {
    activity.runOnUiThread {
      val seqAtLogout = authFlowSeq
      val oldToken = prefs.getString(KEY_ACCESS_TOKEN, "").orEmpty()
      clearLocalSession()
      pendingPickedEmail = ""
      silentRefreshInFlight = false

      // Clear local token cache and revoke OAuth grant so the next sign-in always shows consent/Continue.
      if (oldToken.isNotEmpty()) {
        Thread {
          try {
            GoogleAuthUtil.clearToken(activity.applicationContext, oldToken)
          } catch (e: Exception) {
            Log.w(TAG, "Failed clearing cached token during sign-out", e)
          }
          if (authFlowSeq == seqAtLogout) {
            revokeTokenBestEffort(oldToken)
          }
        }.start()
      }

      try {
        Identity.getSignInClient(activity).signOut().addOnCompleteListener {
          notifySignOut()
        }
      } catch (_: Exception) {
        notifySignOut()
      }
    }
  }

  private fun launchAccountPickerForAuthorization() {
    try {
      val options =
        AccountPicker.AccountChooserOptions.Builder()
          .setAllowableAccountsTypes(listOf(GOOGLE_ACCOUNT_TYPE))
          .setAlwaysShowAccountPicker(true)
          .build()
      val intent = AccountPicker.newChooseAccountIntent(options)
      onLaunchAccountPicker(intent)
    } catch (e: Exception) {
      Log.w(TAG, "AccountPicker unavailable; falling back to direct AuthorizationClient", e)
      startAuthorization(silent = false, targetAccount = null)
    }
  }

  fun handleAccountPickerResult(resultCode: Int, data: Intent?) {
    if (resultCode != Activity.RESULT_OK || data == null) {
      pendingPickedEmail = ""
      notifyError("Google account selection cancelled.")
      return
    }
    val accountName = data.getStringExtra(AccountManager.KEY_ACCOUNT_NAME).orEmpty().trim()
    val accountType =
      data.getStringExtra(AccountManager.KEY_ACCOUNT_TYPE).orEmpty().ifBlank { GOOGLE_ACCOUNT_TYPE }
    if (accountName.isEmpty()) {
      pendingPickedEmail = ""
      notifyError("Could not read selected Gmail account.")
      return
    }
    pendingPickedEmail = accountName
    startAuthorization(silent = false, targetAccount = Account(accountName, accountType))
  }

  private fun revokeTokenBestEffort(token: String) {
    var conn: HttpURLConnection? = null
    try {
      val url = URL("https://oauth2.googleapis.com/revoke")
      val payload = ("token=" + URLEncoder.encode(token, "UTF-8")).toByteArray(Charsets.UTF_8)
      conn = (url.openConnection() as HttpURLConnection).apply {
        requestMethod = "POST"
        doOutput = true
        connectTimeout = 5000
        readTimeout = 5000
        setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
        setFixedLengthStreamingMode(payload.size)
      }
      conn.outputStream.use { it.write(payload) }
      // Reading responseCode commits the request; ignore non-2xx since token may already be expired.
      val code = conn.responseCode
      Log.d(TAG, "Token revoke HTTP status: $code")
    } catch (e: Exception) {
      Log.w(TAG, "Token revoke failed (continuing sign-out)", e)
    } finally {
      conn?.disconnect()
    }
  }

  private fun describeApiException(e: ApiException): String {
    val code = e.statusCode
    val hint =
      when (code) {
        10 -> "DEVELOPER_ERROR (SHA-1 or package name mismatch in Google Cloud Android OAuth client)"
        12500 -> "SIGN_IN_FAILED (Check OAuth consent screen, Drive API enabled, or test users)"
        12501 -> "Cancelled by user"
        12502 -> "Sign-in currently in progress"
        7 -> "NETWORK_ERROR (Check internet connection)"
        8 -> "INTERNAL_ERROR (Google Play Services internal error)"
        28444 -> "Caller not authorized (Add Android OAuth client with exact Package + SHA-1 in Google Cloud)"
        else -> e.message.orEmpty().ifBlank { "Google authorization failed" }
      }
    return "Code $code: $hint"
  }

  fun handleAuthorizationIntent(resultCode: Int, data: Intent?) {
    if (data == null) {
      pendingPickedEmail = ""
      notifyError(
        if (resultCode == Activity.RESULT_CANCELED) {
          "Google Sign-In cancelled (RESULT_CANCELED)."
        } else {
          "Google Sign-In returned no data (resultCode=$resultCode)."
        }
      )
      return
    }
    try {
      val result = authClient.getAuthorizationResultFromIntent(data)
      if (resultCode != Activity.RESULT_OK && result.accessToken.isNullOrEmpty()) {
        pendingPickedEmail = ""
        notifyError("Google Sign-In cancelled (resultCode=$resultCode).")
        return
      }
      handleAuthorizationResult(result)
    } catch (e: ApiException) {
      pendingPickedEmail = ""
      Log.w(TAG, "Authorization result error: ${e.statusCode}", e)
      notifyError(describeApiException(e))
    } catch (e: Exception) {
      pendingPickedEmail = ""
      Log.w(TAG, "Authorization intent parsing failed", e)
      notifyError(e.message ?: "Google authorization failed.")
    }
  }

  private fun startAuthorization(silent: Boolean = false, targetAccount: Account? = null) {
    try {
      val scopes = listOf(Scope(SCOPE_DRIVE_FILE), Scope(SCOPE_USERINFO_EMAIL))
      val builder = AuthorizationRequest.builder().setRequestedScopes(scopes)
      if (targetAccount != null) {
        builder.setAccount(targetAccount)
      }
      val request = builder.build()
      authClient
        .authorize(request)
        .addOnSuccessListener { result ->
          if (result.hasResolution()) {
            if (silent) {
              silentRefreshInFlight = false
              notifySilentRefreshResult(false, "", prefs.getString(KEY_EMAIL, "").orEmpty())
              return@addOnSuccessListener
            }
            val pendingIntent = result.pendingIntent
            if (pendingIntent != null) {
              try {
                val req = IntentSenderRequest.Builder(pendingIntent.intentSender).build()
                onLaunchResolution(req)
              } catch (e: Exception) {
                pendingPickedEmail = ""
                Log.w(TAG, "Failed launching auth resolution", e)
                notifyError("Could not open Google consent screen.")
              }
            } else {
              pendingPickedEmail = ""
              notifyError("Google authorization resolution unavailable.")
            }
          } else {
            if (silent) {
              silentRefreshInFlight = false
              val token = result.accessToken.orEmpty()
              if (token.isNotEmpty()) {
                val expiresAt = System.currentTimeMillis() + TOKEN_TTL_MS
                prefs.edit().putString(KEY_ACCESS_TOKEN, token).putLong(KEY_EXPIRES_AT, expiresAt).apply()
                notifySilentRefreshResult(true, token, prefs.getString(KEY_EMAIL, "").orEmpty())
              } else {
                notifySilentRefreshResult(false, "", prefs.getString(KEY_EMAIL, "").orEmpty())
              }
            } else {
              handleAuthorizationResult(result)
            }
          }
        }
        .addOnFailureListener { e ->
          Log.w(TAG, "Google authorization failed (silent=$silent)", e)
          if (silent) {
            silentRefreshInFlight = false
            notifySilentRefreshResult(false, "", prefs.getString(KEY_EMAIL, "").orEmpty())
          } else {
            pendingPickedEmail = ""
            val detail =
              if (e is ApiException) describeApiException(e)
              else (e.message ?: "Google authorization failed. Check Play Services & SHA-1 config.")
            notifyError(detail)
          }
        }
    } catch (e: Exception) {
      Log.w(TAG, "Error starting Google authorization (silent=$silent)", e)
      if (silent) {
        silentRefreshInFlight = false
        notifySilentRefreshResult(false, "", prefs.getString(KEY_EMAIL, "").orEmpty())
      } else {
        pendingPickedEmail = ""
        notifyError(e.message ?: "Failed to start Google Sign-In.")
      }
    }
  }

  private fun handleAuthorizationResult(result: AuthorizationResult) {
    val token = result.accessToken.orEmpty()
    if (token.isEmpty()) {
      pendingPickedEmail = ""
      notifyError("Google did not return an access token.")
      return
    }
    val picked = pendingPickedEmail.trim()
    pendingPickedEmail = ""
    val expiresAt = System.currentTimeMillis() + TOKEN_TTL_MS
    val editor =
      prefs
        .edit()
        .putString(KEY_ACCESS_TOKEN, token)
        .putLong(KEY_EXPIRES_AT, expiresAt)
    if (picked.isNotEmpty()) {
      editor.putString(KEY_EMAIL, picked)
    }
    editor.apply()

    fetchEmailAndNotify(token, picked)
  }

  private fun fetchEmailAndNotify(accessToken: String, fallbackEmail: String = "") {
    Thread {
      var email = fallbackEmail.ifBlank { prefs.getString(KEY_EMAIL, "").orEmpty() }
      var conn: HttpURLConnection? = null
      try {
        val url = URL("https://www.googleapis.com/oauth2/v2/userinfo")
        conn = (url.openConnection() as HttpURLConnection).apply {
          requestMethod = "GET"
          connectTimeout = 8000
          readTimeout = 8000
          setRequestProperty("Authorization", "Bearer $accessToken")
        }
        if (conn.responseCode in 200..299) {
          val body = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
          val fetched = JSONObject(body).optString("email", "").trim()
          if (fetched.isNotEmpty()) {
            email = fetched
            prefs.edit().putString(KEY_EMAIL, email).apply()
          }
        }
      } catch (e: Exception) {
        Log.w(TAG, "Could not fetch Google userinfo email", e)
      } finally {
        conn?.disconnect()
      }
      notifySuccess(accessToken, email)
    }.start()
  }

  private fun clearLocalSession() {
    prefs.edit().clear().apply()
  }

  private fun notifySuccess(token: String, email: String) {
    val webView = webViewProvider() ?: return
    val qToken = JSONObject.quote(token)
    val qEmail = JSONObject.quote(email)
    webView.post {
      webView.evaluateJavascript(
        "if (typeof window.onNativeGoogleAuthSuccess === 'function') { window.onNativeGoogleAuthSuccess($qToken, $qEmail); }",
        null,
      )
    }
  }

  private fun notifyError(message: String) {
    val webView = webViewProvider() ?: return
    val qMsg = JSONObject.quote(message)
    webView.post {
      webView.evaluateJavascript(
        "if (typeof window.onNativeGoogleAuthError === 'function') { window.onNativeGoogleAuthError($qMsg); }",
        null,
      )
    }
  }

  private fun notifySignOut() {
    val webView = webViewProvider() ?: return
    webView.post {
      webView.evaluateJavascript(
        "if (typeof window.onNativeGoogleSignOut === 'function') { window.onNativeGoogleSignOut(); }",
        null,
      )
    }
  }

  private fun notifySilentRefreshResult(ok: Boolean, token: String, email: String) {
    val webView = webViewProvider() ?: return
    val qToken = JSONObject.quote(token)
    val qEmail = JSONObject.quote(email)
    webView.post {
      webView.evaluateJavascript(
        if (ok) {
          "if (typeof window.onNativeGoogleAuthSilentRefresh === 'function') { window.onNativeGoogleAuthSilentRefresh($qToken, $qEmail); }"
        } else {
          "if (typeof window.onNativeGoogleAuthSilentRefreshFailed === 'function') { window.onNativeGoogleAuthSilentRefreshFailed(); }"
        },
        null,
      )
    }
  }

  companion object {
    private const val TAG = "AndroidAuthBridge"
    private const val PREFS_NAME = "agrotrac_google_auth_prefs"
    private const val KEY_ACCESS_TOKEN = "access_token"
    private const val KEY_EMAIL = "email"
    private const val KEY_EXPIRES_AT = "expires_at"
    private const val SCOPE_DRIVE_FILE = "https://www.googleapis.com/auth/drive.file"
    private const val SCOPE_USERINFO_EMAIL = "https://www.googleapis.com/auth/userinfo.email"
    private const val GOOGLE_ACCOUNT_TYPE = "com.google"
    private const val TOKEN_TTL_MS = 55L * 60L * 1000L
  }
}
