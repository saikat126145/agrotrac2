package com.shuklaagroltd.agrotech

import android.annotation.SuppressLint
import android.content.Intent
import android.os.Bundle
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import com.google.android.gms.auth.api.identity.AuthorizationRequest
import com.google.android.gms.auth.api.identity.Identity
import com.google.android.gms.common.api.Scope

/**
 * AgroTrac Ledger App - Native Google Authentication & Drive Bridge
 * Uses Google Play Services AuthorizationClient (NO embedded WebView OAuth, NO Error 400).
 * Minimum required scopes: drive.file + userinfo.email (Gmail inbox access is NOT requested).
 */
class MainActivity : AppCompatActivity() {

    private lateinit var webView: WebView
    private var lastAccessToken: String = ""
    private var lastUserEmail: String = ""

    private val DRIVE_FILE_SCOPE = "https://www.googleapis.com/auth/drive.file"
    private val EMAIL_SCOPE = "https://www.googleapis.com/auth/userinfo.email"

    private val authResultLauncher = registerForActivityResult(
        ActivityResultContracts.StartIntentSenderForResult()
    ) { result ->
        if (result.resultCode == RESULT_OK && result.data != null) {
            try {
                val authorizationResult = Identity.getAuthorizationClient(this)
                    .getAuthorizationResultFromIntent(result.data)
                val token = authorizationResult.accessToken ?: ""
                lastAccessToken = token
                if (token.isNotEmpty()) {
                    sendAuthSuccessToWeb(token, lastUserEmail)
                } else {
                    sendAuthErrorToWeb("No access token received from Google.")
                }
            } catch (e: Exception) {
                sendAuthErrorToWeb("Auth parse error: ${e.localizedMessage}")
            }
        } else {
            val errMsg = result.data?.getStringExtra("error")
                ?: "Google Sign-In cancelled (code=${result.resultCode}). Check SHA-1 & OAuth client."
            android.widget.Toast.makeText(this, errMsg, android.widget.Toast.LENGTH_LONG).show()
            sendAuthErrorToWeb(errMsg)
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        webView = WebView(this)
        setContentView(webView)

        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            allowFileAccess = true
            allowContentAccess = true
            databaseEnabled = true
        }

        webView.webChromeClient = WebChromeClient()
        webView.webViewClient = WebViewClient()

        // Expose Native Google Auth Bridge to JavaScript
        webView.addJavascriptInterface(AndroidAuthBridge(), "AndroidAuthBridge")

        // Load your existing local index.html from assets
        webView.loadUrl("file:///android_asset/index.html")
    }

    inner class AndroidAuthBridge {

        @JavascriptInterface
        fun signInWithGoogle() {
            runOnUiThread { startGoogleAuthorization() }
        }

        @JavascriptInterface
        fun switchGoogleAccount() {
            runOnUiThread {
                lastAccessToken = ""
                lastUserEmail = ""
                startGoogleAuthorization()
            }
        }

        @JavascriptInterface
        fun signOut() {
            runOnUiThread {
                lastAccessToken = ""
                lastUserEmail = ""
                webView.evaluateJavascript("if(window.onNativeGoogleSignOut) window.onNativeGoogleSignOut();", null)
            }
        }

        @JavascriptInterface
        fun getAccessToken(): String {
            return lastAccessToken
        }

        @JavascriptInterface
        fun isAndroidApp(): Boolean {
            return true
        }
    }

    private fun startGoogleAuthorization() {
        val requestedScopes = listOf(Scope(DRIVE_FILE_SCOPE), Scope(EMAIL_SCOPE))
        val authorizationRequest = AuthorizationRequest.builder()
            .setRequestedScopes(requestedScopes)
            .build()

        Identity.getAuthorizationClient(this)
            .authorize(authorizationRequest)
            .addOnSuccessListener { authorizationResult ->
                if (authorizationResult.hasResolution()) {
                    val pendingIntent = authorizationResult.pendingIntent
                    if (pendingIntent != null) {
                        val intentSenderRequest = IntentSenderRequest.Builder(pendingIntent).build()
                        authResultLauncher.launch(intentSenderRequest)
                    } else {
                        sendAuthErrorToWeb("Unable to launch Google consent screen.")
                    }
                } else {
                    val token = authorizationResult.accessToken ?: ""
                    lastAccessToken = token
                    if (token.isNotEmpty()) {
                        sendAuthSuccessToWeb(token, lastUserEmail)
                    } else {
                        sendAuthErrorToWeb("Empty access token returned.")
                    }
                }
            }
            .addOnFailureListener { e ->
                val detail = "Auth failed: ${e.javaClass.simpleName} - ${e.localizedMessage ?: "unknown"}"
                android.widget.Toast.makeText(this, detail, android.widget.Toast.LENGTH_LONG).show()
                sendAuthErrorToWeb(detail)
            }
    }

    private fun sendAuthSuccessToWeb(token: String, email: String) {
        val safeToken = token.replace("'", "\\'")
        val safeEmail = email.replace("'", "\\'")
        runOnUiThread {
            webView.evaluateJavascript(
                "if(window.onNativeGoogleAuthSuccess) window.onNativeGoogleAuthSuccess('$safeToken', '$safeEmail');",
                null
            )
        }
    }

    private fun sendAuthErrorToWeb(message: String) {
        val safeMsg = message.replace("'", "\\'")
        runOnUiThread {
            webView.evaluateJavascript(
                "if(window.onNativeGoogleAuthError) window.onNativeGoogleAuthError('$safeMsg');",
                null
            )
        }
    }
}
