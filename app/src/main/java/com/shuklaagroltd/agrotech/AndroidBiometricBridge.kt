package com.shuklaagroltd.agrotech

import android.app.Activity
import android.hardware.biometrics.BiometricManager
import android.hardware.biometrics.BiometricPrompt
import android.os.Build
import android.os.CancellationSignal
import android.util.Log
import android.webkit.JavascriptInterface
import android.webkit.WebView
import androidx.core.content.ContextCompat
import org.json.JSONObject

/**
 * Native Android Biometric/Fingerprint bridge for WebView.
 * Never bypasses the lock screen when unavailable, cancelled, or failed.
 */
class AndroidBiometricBridge(
  private val activity: Activity,
  private val webViewProvider: () -> WebView?,
) {
  @Volatile private var activeCancelSignal: CancellationSignal? = null

  @JavascriptInterface
  fun getStatusJson(): String {
    val (available, code, message) = checkAvailability()
    return JSONObject()
      .put("available", available)
      .put("code", code)
      .put("message", message)
      .toString()
  }

  @JavascriptInterface
  fun isAvailable(): Boolean = checkAvailability().first

  private fun checkAvailability(): Triple<Boolean, String, String> {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) {
      return Triple(false, "api_too_low", "Requires Android 9+ for BiometricPrompt")
    }
    return try {
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        val bm = activity.getSystemService(BiometricManager::class.java)
        val res =
          bm?.canAuthenticate(
            BiometricManager.Authenticators.BIOMETRIC_STRONG or
              BiometricManager.Authenticators.BIOMETRIC_WEAK
          ) ?: BiometricManager.BIOMETRIC_ERROR_NO_HARDWARE
        when (res) {
          BiometricManager.BIOMETRIC_SUCCESS -> Triple(true, "ready", "Biometric ready")
          BiometricManager.BIOMETRIC_ERROR_NONE_ENROLLED ->
            Triple(false, "none_enrolled", "No fingerprint enrolled on this phone")
          BiometricManager.BIOMETRIC_ERROR_NO_HARDWARE ->
            Triple(false, "no_hardware", "No fingerprint sensor detected")
          BiometricManager.BIOMETRIC_ERROR_HW_UNAVAILABLE ->
            Triple(false, "hw_unavailable", "Fingerprint sensor currently unavailable")
          else -> Triple(false, "unavailable", "Biometric authentication unavailable")
        }
      } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        val bm = activity.getSystemService(BiometricManager::class.java)
        @Suppress("DEPRECATION")
        val res = bm?.canAuthenticate() ?: BiometricManager.BIOMETRIC_ERROR_NO_HARDWARE
        when (res) {
          BiometricManager.BIOMETRIC_SUCCESS -> Triple(true, "ready", "Biometric ready")
          BiometricManager.BIOMETRIC_ERROR_NONE_ENROLLED ->
            Triple(false, "none_enrolled", "No fingerprint enrolled on this phone")
          BiometricManager.BIOMETRIC_ERROR_NO_HARDWARE ->
            Triple(false, "no_hardware", "No fingerprint sensor detected")
          else -> Triple(false, "unavailable", "Biometric authentication unavailable")
        }
      } else {
        // Android 9 (API 28): FingerprintManager was removed in newer SDK stubs; check hardware feature safely.
        val hasFp = activity.packageManager.hasSystemFeature(android.content.pm.PackageManager.FEATURE_FINGERPRINT)
        if (hasFp) {
          Triple(true, "ready", "Biometric ready")
        } else {
          Triple(false, "no_hardware", "No fingerprint sensor detected")
        }
      }
    } catch (e: Exception) {
      Log.w(TAG, "Error checking biometric availability", e)
      Triple(false, "error", "Could not check fingerprint sensor")
    }
  }

  @JavascriptInterface
  fun authenticate(title: String?, subtitle: String?, cancelText: String?) {
    activity.runOnUiThread {
      val (available, code, statusMsg) = checkAvailability()
      if (!available) {
        notifyResult(false, code, statusMsg)
        return@runOnUiThread
      }
      if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) {
        notifyResult(false, "api_too_low", "Requires Android 9+ for BiometricPrompt")
        return@runOnUiThread
      }
      try {
        activeCancelSignal?.cancel()
        val cancelSignal = CancellationSignal()
        activeCancelSignal = cancelSignal

        val executor = ContextCompat.getMainExecutor(activity)
        val safeTitle = title?.takeIf { it.isNotBlank() } ?: "AgroTrac Unlock"
        val safeSubtitle = subtitle?.takeIf { it.isNotBlank() } ?: "Verify fingerprint to open"
        val safeCancel = cancelText?.takeIf { it.isNotBlank() } ?: "Use PIN"

        val builder =
          BiometricPrompt.Builder(activity)
            .setTitle(safeTitle)
            .setSubtitle(safeSubtitle)
            .setNegativeButton(safeCancel, executor) { _, _ ->
              notifyResult(false, "cancelled", "Fingerprint cancelled")
            }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
          builder.setAllowedAuthenticators(
            BiometricManager.Authenticators.BIOMETRIC_STRONG or
              BiometricManager.Authenticators.BIOMETRIC_WEAK
          )
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
          builder.setConfirmationRequired(false)
        }

        val callback =
          object : BiometricPrompt.AuthenticationCallback() {
            override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult?) {
              super.onAuthenticationSucceeded(result)
              activeCancelSignal = null
              notifyResult(true, "ok", "Verified")
            }

            override fun onAuthenticationError(errorCode: Int, errString: CharSequence?) {
              super.onAuthenticationError(errorCode, errString)
              activeCancelSignal = null
              val errCodeStr =
                if (errorCode == BiometricPrompt.BIOMETRIC_ERROR_USER_CANCELED ||
                  errorCode == BiometricPrompt.BIOMETRIC_ERROR_CANCELED
                ) {
                  "cancelled"
                } else {
                  "error_$errorCode"
                }
              notifyResult(false, errCodeStr, errString?.toString().orEmpty().ifBlank { "Authentication error" })
            }

            override fun onAuthenticationFailed() {
              super.onAuthenticationFailed()
              // Keep prompt open for retry; just inform JS subtly if desired.
            }
          }

        builder.build().authenticate(cancelSignal, executor, callback)
      } catch (e: Exception) {
        activeCancelSignal = null
        Log.w(TAG, "BiometricPrompt failed to launch", e)
        notifyResult(false, "launch_error", e.message ?: "Failed to open fingerprint prompt")
      }
    }
  }

  fun cancelPending() {
    try {
      activeCancelSignal?.cancel()
    } catch (_: Exception) {}
    activeCancelSignal = null
  }

  private fun notifyResult(ok: Boolean, code: String, message: String) {
    val wv = webViewProvider() ?: return
    val qCode = JSONObject.quote(code)
    val qMsg = JSONObject.quote(message)
    wv.post {
      wv.evaluateJavascript(
        "if (typeof window.onNativeBiometricResult === 'function') { window.onNativeBiometricResult($ok, $qCode, $qMsg); }",
        null,
      )
    }
  }

  companion object {
    private const val TAG = "AndroidBiometric"
  }
}
