package com.shuklaagroltd.agrotech

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.util.Log
import android.webkit.JavascriptInterface
import android.webkit.WebView
import androidx.activity.result.IntentSenderRequest
import com.google.android.gms.auth.api.identity.AuthorizationRequest
import com.google.android.gms.auth.api.identity.AuthorizationResult
import com.google.android.gms.auth.api.identity.Identity
import com.google.android.gms.common.api.ApiException
import com.google.android.gms.common.api.Scope
import java.net.HttpURLConnection
import java.net.URL
import org.json.JSONObject

class AndroidAuthBridge(
  private val activity: Activity,
  private val webViewProvider: () -> WebView?,
  private val onLaunchResolution: (IntentSenderRequest) -> Unit,
) {
  private val prefs = activity.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
  private val authClient by lazy { Identity.getAuthorizationClient(activity) }
  @Volatile private var silentRefreshInFlight = false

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
  fun signInWithGoogle() {
    activity.runOnUiThread { startAuthorization(silent = false) }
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
      startAuthorization(silent = true)
    }
  }

  @JavascriptInterface
  fun switchGoogleAccount() {
    activity.runOnUiThread {
      clearLocalSession()
      try {
        Identity.getSignInClient(activity).signOut().addOnCompleteListener {
          startAuthorization()
        }
      } catch (e: Exception) {
        Log.w(TAG, "Sign-out before switch failed; continuing with authorize", e)
        startAuthorization()
      }
    }
  }

  @JavascriptInterface
  fun signOut() {
    activity.runOnUiThread {
      clearLocalSession()
      try {
        Identity.getSignInClient(activity).signOut().addOnCompleteListener {
          notifySignOut()
        }
      } catch (_: Exception) {
        notifySignOut()
      }
    }
  }

  fun handleAuthorizationIntent(resultCode: Int, data: Intent?) {
    if (resultCode != Activity.RESULT_OK || data == null) {
      notifyError("Google Sign-In cancelled.")
      return
    }
    try {
      val result = authClient.getAuthorizationResultFromIntent(data)
      handleAuthorizationResult(result)
    } catch (e: ApiException) {
      Log.w(TAG, "Authorization result error: ${e.statusCode}", e)
      notifyError(e.message ?: "Google authorization failed (${e.statusCode}).")
    } catch (e: Exception) {
      Log.w(TAG, "Authorization intent parsing failed", e)
      notifyError(e.message ?: "Google authorization failed.")
    }
  }

  private fun startAuthorization(silent: Boolean = false) {
    try {
      val scopes = listOf(Scope(SCOPE_DRIVE_FILE), Scope(SCOPE_USERINFO_EMAIL))
      val request = AuthorizationRequest.builder().setRequestedScopes(scopes).build()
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
                Log.w(TAG, "Failed launching auth resolution", e)
                notifyError("Could not open Google account picker.")
              }
            } else {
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
            notifyError(e.message ?: "Google authorization failed. Check Play Services & SHA-1 config.")
          }
        }
    } catch (e: Exception) {
      Log.w(TAG, "Error starting Google authorization (silent=$silent)", e)
      if (silent) {
        silentRefreshInFlight = false
        notifySilentRefreshResult(false, "", prefs.getString(KEY_EMAIL, "").orEmpty())
      } else {
        notifyError(e.message ?: "Failed to start Google Sign-In.")
      }
    }
  }

  private fun handleAuthorizationResult(result: AuthorizationResult) {
    val token = result.accessToken.orEmpty()
    if (token.isEmpty()) {
      notifyError("Google did not return an access token.")
      return
    }
    val expiresAt = System.currentTimeMillis() + TOKEN_TTL_MS
    prefs
      .edit()
      .putString(KEY_ACCESS_TOKEN, token)
      .putLong(KEY_EXPIRES_AT, expiresAt)
      .apply()

    fetchEmailAndNotify(token)
  }

  private fun fetchEmailAndNotify(accessToken: String) {
    Thread {
      var email = prefs.getString(KEY_EMAIL, "").orEmpty()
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
    private const val TOKEN_TTL_MS = 55L * 60L * 1000L
  }
}
