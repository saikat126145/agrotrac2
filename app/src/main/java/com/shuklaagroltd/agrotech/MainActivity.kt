package com.shuklaagroltd.agrotech

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.ComponentCallbacks2
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.Uri
import java.io.File
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.webkit.ConsoleMessage
import android.webkit.RenderProcessGoneDetail
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.lifecycle.lifecycleScope
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.shuklaagroltd.agrotech.ui.theme.MyApplicationTheme
import kotlin.math.max
import kotlin.math.roundToInt

class MainActivity : ComponentActivity() {
  internal var activeWebView: WebView? = null

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    configureAppCheck(this, intent)
    enableEdgeToEdge(
      statusBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
      navigationBarStyle = SystemBarStyle.light(Color.TRANSPARENT, Color.TRANSPARENT),
    )
    setContent {
      MyApplicationTheme {
        AgroTracScreen(
          activity = this,
          onWebViewChanged = { activeWebView = it },
          onExitRequested = { finish() },
        )
      }
    }
  }

  override fun onTrimMemory(level: Int) {
    super.onTrimMemory(level)
    if (level >= ComponentCallbacks2.TRIM_MEMORY_MODERATE) {
      activeWebView?.clearCache(false)
    }
  }

  override fun onLowMemory() {
    super.onLowMemory()
    activeWebView?.clearCache(false)
  }
}

private data class SafeInsetsDp(
  val top: Int = 0,
  val bottom: Int = 0,
  val left: Int = 0,
  val right: Int = 0,
  val imeBottom: Int = 0,
)

private fun computeSafeInsetsDp(view: View, windowInsets: WindowInsetsCompat): SafeInsetsDp {
  val density = view.resources.displayMetrics.density.coerceAtLeast(1f)
  val sysBars =
    windowInsets.getInsets(
      WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
    )
  val ime = windowInsets.getInsets(WindowInsetsCompat.Type.ime())
  val imeExtraPx = max(0, ime.bottom - sysBars.bottom)
  return SafeInsetsDp(
    top = (sysBars.top / density).roundToInt(),
    bottom = (sysBars.bottom / density).roundToInt(),
    left = (sysBars.left / density).roundToInt(),
    right = (sysBars.right / density).roundToInt(),
    imeBottom = (imeExtraPx / density).roundToInt(),
  )
}

private fun applySafeInsetsToWebView(webView: WebView?, insets: SafeInsetsDp) {
  val wv = webView ?: return
  val js =
    "(function(){var r=document.documentElement;if(!r)return;" +
      "r.style.setProperty('--safe-top','${insets.top}px');" +
      "r.style.setProperty('--safe-bottom','${insets.bottom}px');" +
      "r.style.setProperty('--safe-left','${insets.left}px');" +
      "r.style.setProperty('--safe-right','${insets.right}px');" +
      "r.style.setProperty('--ime-bottom','${insets.imeBottom}px');" +
      "if(typeof window.onAndroidImeChanged==='function'){window.onAndroidImeChanged(${insets.imeBottom});}" +
      "})();"
  wv.post { wv.evaluateJavascript(js, null) }
}

@SuppressLint("SetJavaScriptEnabled")
@Composable
private fun AgroTracScreen(
  activity: Activity,
  onWebViewChanged: (WebView?) -> Unit,
  onExitRequested: () -> Unit,
) {
  val context = LocalContext.current
  val lifecycleOwner = LocalLifecycleOwner.current
  val mainHandler = remember { Handler(Looper.getMainLooper()) }
  val configuration = LocalConfiguration.current
  val targetTextZoom = remember(configuration.fontScale) {
    (configuration.fontScale * 100f).roundToInt().coerceIn(95, 112)
  }
  var webViewRef by remember { mutableStateOf<WebView?>(null) }
  var webViewGeneration by remember { mutableIntStateOf(0) }
  var rendererCrashCount by remember { mutableIntStateOf(0) }
  var showRecoveryUi by remember { mutableStateOf(false) }
  var latestInsets by remember { mutableStateOf(SafeInsetsDp()) }
  var lastPushedInsets by remember { mutableStateOf<SafeInsetsDp?>(null) }
  var pendingFileCallback by remember { mutableStateOf<ValueCallback<Array<Uri>>?>(null) }
  var suppressAutoLockUntilMs by remember { mutableStateOf(0L) }

  fun markExternalPickerLaunched() {
    suppressAutoLockUntilMs = System.currentTimeMillis() + 60_000L
  }

  LaunchedEffect(webViewRef, targetTextZoom) {
    webViewRef?.settings?.textZoom = targetTextZoom
  }

  fun updateWebView(wv: WebView?) {
    webViewRef = wv
    onWebViewChanged(wv)
  }

  val filePickerLauncher =
    rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
      val callback = pendingFileCallback
      pendingFileCallback = null
      if (callback == null) return@rememberLauncherForActivityResult

      val data = result.data
      val uris =
        if (result.resultCode == Activity.RESULT_OK && data != null) {
          val clip = data.clipData
          val singleUri = data.data
          when {
            clip != null -> {
              (0 until clip.itemCount).mapNotNull { idx -> clip.getItemAt(idx)?.uri }.toTypedArray()
            }
            singleUri != null -> arrayOf(singleUri)
            else -> emptyArray()
          }
        } else {
          emptyArray()
        }
      callback.onReceiveValue(if (uris.isNotEmpty()) uris else null)
    }

  val bridgeHolder = remember { arrayOfNulls<AgroTracBridge>(1) }
  val folderPickerLauncher =
    rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
      if (uri != null) {
        val flags =
          Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        try {
          context.contentResolver.takePersistableUriPermission(uri, flags)
        } catch (_: Exception) {
          // Some providers may reject persistable grants; continue with best effort
        }
        val activeBridge = bridgeHolder[0]
        if (activeBridge != null) {
          val label = activeBridge.onFolderSelected(uri)
          activeBridge.notifyFolderChanged(label)
        }
      }
    }

  val authBridgeHolder = remember { arrayOfNulls<AndroidAuthBridge>(1) }
  val authIntentSenderLauncher =
    rememberLauncherForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { result ->
      authBridgeHolder[0]?.handleAuthorizationIntent(result.resultCode, result.data)
    }
  val accountPickerLauncher =
    rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
      authBridgeHolder[0]?.handleAccountPickerResult(result.resultCode, result.data)
    }

  val notificationPermissionLauncher =
    rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { _ ->
      // In-app update banner/popup already remains visible if denied.
    }

  val exportBridge =
    remember(context) {
      AndroidExportBridge(context.applicationContext)
    }

  val authBridge =
    remember(activity) {
      AndroidAuthBridge(
        activity = activity,
        webViewProvider = { webViewRef },
        onLaunchResolution = { req ->
          markExternalPickerLaunched()
          authIntentSenderLauncher.launch(req)
        },
        onLaunchAccountPicker = { pickerIntent ->
          markExternalPickerLaunched()
          accountPickerLauncher.launch(pickerIntent)
        },
      ).also { authBridgeHolder[0] = it }
    }

  val activityRef = remember(activity) { java.lang.ref.WeakReference(activity) }

  val bridge =
    remember(context, activity) {
      AgroTracBridge(
        context = context.applicationContext,
        webViewProvider = { webViewRef },
        onPickFolder = {
          markExternalPickerLaunched()
          webViewRef?.post { folderPickerLauncher.launch(null) }
        },
        onFolderCleared = {
          webViewRef?.post {
            webViewRef?.evaluateJavascript(
              "if (typeof updateLocalSaveDot === 'function') updateLocalSaveDot(); " +
                "if (typeof showToast === 'function') showToast(state && state.lang === 'bn' ? 'লোকাল ফোল্ডার সরানো হয়েছে।' : 'Local folder cleared.'); " +
                "if (typeof openJsonBackupModal === 'function') openJsonBackupModal();",
              null,
            )
          }
        },
        onRequestNotificationPermission = {
          if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            markExternalPickerLaunched()
            webViewRef?.post {
              notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
          }
        },
        activityProvider = { activityRef.get() },
      ).also { bridgeHolder[0] = it }
    }

  val biometricBridge =
    remember(activity) {
      AndroidBiometricBridge(
        activity = activity,
        webViewProvider = { webViewRef },
      )
    }

  val scannerBridgeHolder = remember { arrayOfNulls<AgroTracScannerBridge>(1) }
  var pendingCameraUri by remember { mutableStateOf<Uri?>(null) }

  val takePictureLauncher =
    rememberLauncherForActivityResult(ActivityResultContracts.TakePicture()) { success ->
      val uri = pendingCameraUri
      pendingCameraUri = null
      if (success && uri != null) {
        scannerBridgeHolder[0]?.processImageUri(uri)
      }
    }

  fun launchCameraCaptureInternal() {
    try {
      val scanDir = File(context.cacheDir, "scans").apply { mkdirs() }
      val photoFile = File(scanDir, "scan_${System.currentTimeMillis()}.jpg")
      val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", photoFile)
      pendingCameraUri = uri
      markExternalPickerLaunched()
      takePictureLauncher.launch(uri)
    } catch (e: Exception) {
      pendingCameraUri = null
      Log.e(TAG, "Failed to launch camera", e)
      scannerBridgeHolder[0]?.notifyError("camera_error", e.localizedMessage ?: "Could not open camera.")
    }
  }

  val cameraPermissionLauncher =
    rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
      if (granted) {
        launchCameraCaptureInternal()
      } else {
        scannerBridgeHolder[0]?.notifyError(
          "permission_denied",
          "Camera permission denied. Allow camera access or pick a photo from gallery.",
        )
      }
    }

  val photoPickerLauncher =
    rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
      if (uri != null) {
        scannerBridgeHolder[0]?.processImageUri(uri)
      }
    }

  val scannerBridge =
    remember(context, lifecycleOwner) {
      AgroTracScannerBridge(
        context = context.applicationContext,
        scope = lifecycleOwner.lifecycleScope,
        webViewProvider = { webViewRef },
        onCaptureCamera = {
          mainHandler.post {
            val granted =
              ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) ==
                PackageManager.PERMISSION_GRANTED
            if (granted) {
              launchCameraCaptureInternal()
            } else {
              markExternalPickerLaunched()
              cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
            }
          }
        },
        onPickGallery = {
          mainHandler.post {
            try {
              markExternalPickerLaunched()
              photoPickerLauncher.launch(
                PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
              )
            } catch (e: Exception) {
              Log.e(TAG, "Failed to launch photo picker", e)
              scannerBridgeHolder[0]?.notifyError("picker_error", e.localizedMessage ?: "Could not open gallery.")
            }
          }
        },
      ).also { scannerBridgeHolder[0] = it }
    }

  BackHandler {
    val webView = webViewRef
    if (webView == null) {
      onExitRequested()
      return@BackHandler
    }
    webView.evaluateJavascript(
      "(function(){" +
        "var wl=document.getElementById('welcome-login-overlay');" +
        "if(wl && !wl.classList.contains('hidden')){" +
          "if(typeof closeWelcomeLoginFormModal==='function') closeWelcomeLoginFormModal();" +
          "if(typeof initWelcomeScreen==='function') initWelcomeScreen();" +
          "return 'handled';" +
        "}" +
        "var fp=document.getElementById('forgot-pin-overlay');" +
        "if(fp && !fp.classList.contains('hidden')){" +
          "if(typeof closeForgotPinModal==='function') closeForgotPinModal();" +
          "return 'handled';" +
        "}" +
        "var cal=document.getElementById('agro-cal-overlay');" +
        "if(cal && !cal.classList.contains('hidden')){" +
          "if(typeof closeGreenCalendar==='function') closeGreenCalendar();" +
          "return 'handled';" +
        "}" +
        "if(typeof modalStack!=='undefined' && modalStack.length>0 && typeof navBack==='function'){" +
          "navBack(true);" +
          "return 'handled';" +
        "}" +
        "var ws=document.getElementById('welcome-screen');" +
        "if(ws && !ws.classList.contains('hidden')){" +
          "return 'minimize';" +
        "}" +
        "var mh=document.getElementById('mode-hub-screen');" +
        "if(mh && !mh.classList.contains('hidden')){" +
          "if(typeof logoutToWelcomeScreen==='function'){ logoutToWelcomeScreen(); return 'handled'; }" +
          "return 'minimize';" +
        "}" +
        "if(typeof openModeHub==='function'){" +
          "openModeHub();" +
          "return 'handled';" +
        "}" +
        "return 'exit';" +
      "})()"
    ) { result ->
      when (result) {
        "\"handled\"" -> return@evaluateJavascript
        "\"minimize\"" -> activity.moveTaskToBack(true)
        else -> {
          if (webView.canGoBack()) {
            webView.goBack()
          } else {
            onExitRequested()
          }
        }
      }
    }
  }

  DisposableEffect(lifecycleOwner) {
    val observer = LifecycleEventObserver { _, event ->
      when (event) {
        Lifecycle.Event.ON_RESUME -> {
          val wv = webViewRef
          wv?.onResume()
          wv?.resumeTimers()
          suppressAutoLockUntilMs = 0L
          wv?.post {
            val rootInsets = ViewCompat.getRootWindowInsets(wv)
            if (rootInsets != null) {
              val fresh = computeSafeInsetsDp(wv, rootInsets)
              latestInsets = fresh
              lastPushedInsets = fresh
              applySafeInsetsToWebView(wv, fresh)
            }
            wv.evaluateJavascript(
              "(function(){ if (typeof window.onAndroidAppResumed === 'function') { window.onAndroidAppResumed(); } })();",
              null,
            )
          }
        }
        Lifecycle.Event.ON_PAUSE -> webViewRef?.onPause()
        Lifecycle.Event.ON_STOP -> {
          val wv = webViewRef
          val skipLock = System.currentTimeMillis() < suppressAutoLockUntilMs
          wv?.evaluateJavascript(
            "(function(){ if (typeof window.onAndroidAppBackgrounded === 'function') { window.onAndroidAppBackgrounded(${!skipLock}); } })();",
            null,
          )
        }
        else -> Unit
      }
    }
    lifecycleOwner.lifecycle.addObserver(observer)
    onDispose {
      biometricBridge.cancelPending()
      scannerBridge.dispose()
      lifecycleOwner.lifecycle.removeObserver(observer)
    }
  }

  // True edge-to-edge full-screen WebView; imePadding shrinks WebView above soft keyboard
  // so bottom inputs and buttons never get obscured behind the IME.
  Box(modifier = Modifier.fillMaxSize().imePadding().testTag("agrotrac_webview_container")) {
    if (showRecoveryUi) {
      Column(
        modifier = Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing).padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
      ) {
        Text(
          text = "AgroTrac",
          style = MaterialTheme.typography.headlineSmall,
          fontWeight = FontWeight.ExtraBold,
        )
        Spacer(modifier = Modifier.height(8.dp))
        Text(
          text = "The display engine restarted. Tap below to reload your ledger safely.",
          style = MaterialTheme.typography.bodyMedium,
          textAlign = TextAlign.Center,
        )
        Spacer(modifier = Modifier.height(16.dp))
        Button(
          onClick = {
            rendererCrashCount = 0
            showRecoveryUi = false
            webViewGeneration += 1
          },
          modifier = Modifier.testTag("reload_app_button"),
        ) {
          Text("Reload AgroTrac")
        }
      }
    } else {
      key(webViewGeneration) {
        var localWebView by remember { mutableStateOf<WebView?>(null) }

        DisposableEffect(Unit) {
          onDispose {
            pendingFileCallback?.onReceiveValue(null)
            pendingFileCallback = null
            val wv = localWebView
            localWebView = null
            if (webViewRef === wv) {
              updateWebView(null)
            }
            if (wv != null) {
              safelyDestroyWebView(wv)
            }
          }
        }

        AndroidView(
          modifier = Modifier.fillMaxSize().testTag("agrotrac_webview"),
          factory = { ctx ->
            WebView(ctx).apply {
              layoutParams =
                ViewGroup.LayoutParams(
                  ViewGroup.LayoutParams.MATCH_PARENT,
                  ViewGroup.LayoutParams.MATCH_PARENT,
                )
              setBackgroundColor(Color.rgb(0xba, 0xe6, 0xfd))
              settings.javaScriptEnabled = true
              settings.domStorageEnabled = true
              settings.allowFileAccess = true
              settings.allowContentAccess = true
              settings.useWideViewPort = true
              settings.loadWithOverviewMode = true
              settings.builtInZoomControls = false
              settings.displayZoomControls = false
              settings.setSupportZoom(false)
              settings.textZoom = targetTextZoom
              settings.mediaPlaybackRequiresUserGesture = false
              settings.cacheMode = WebSettings.LOAD_DEFAULT
              settings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
              settings.offscreenPreRaster = false

              if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_IMPORTANT, false)
              }

              ViewCompat.setOnApplyWindowInsetsListener(this) { view, windowInsets ->
                val next = computeSafeInsetsDp(view, windowInsets)
                latestInsets = next
                if (next != lastPushedInsets) {
                  lastPushedInsets = next
                  applySafeInsetsToWebView(view as? WebView, next)
                }
                windowInsets
              }

              addJavascriptInterface(bridge, "AgroTracAndroid")
              addJavascriptInterface(authBridge, "AndroidAuthBridge")
              addJavascriptInterface(exportBridge, "AndroidExportBridge")
              addJavascriptInterface(biometricBridge, "AndroidBiometricBridge")
              addJavascriptInterface(scannerBridge, "AgroTracScanner")

              webViewClient =
                object : WebViewClient() {
                  override fun shouldOverrideUrlLoading(
                    view: WebView?,
                    request: WebResourceRequest?,
                  ): Boolean {
                    val uri = request?.url ?: return false
                    return if (uri.scheme == "tel" || uri.scheme == "mailto") {
                      try {
                        val action =
                          if (uri.scheme == "tel") Intent.ACTION_DIAL else Intent.ACTION_SENDTO
                        ctx.startActivity(Intent(action, uri))
                      } catch (_: Exception) {
                        // Ignore if no handler app is installed
                      }
                      true
                    } else {
                      false
                    }
                  }

                  override fun onPageFinished(view: WebView?, url: String?) {
                    super.onPageFinished(view, url)
                    rendererCrashCount = 0
                    val rootInsets = ViewCompat.getRootWindowInsets(this@apply)
                    if (rootInsets != null) {
                      latestInsets = computeSafeInsetsDp(this@apply, rootInsets)
                    }
                    lastPushedInsets = latestInsets
                    applySafeInsetsToWebView(view, latestInsets)
                    view?.evaluateJavascript(
                      "window.print = function(){ if (window.AgroTracAndroid && typeof window.AgroTracAndroid.printPage === 'function') { window.AgroTracAndroid.printPage(); } };",
                      null,
                    )
                  }

                  override fun onRenderProcessGone(
                    view: WebView,
                    detail: RenderProcessGoneDetail,
                  ): Boolean {
                    val crashed =
                      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        detail.didCrash()
                      } else {
                        false
                      }
                    Log.w(TAG, "WebView renderer gone (didCrash=$crashed); scheduling recovery.")
                    if (localWebView === view) {
                      localWebView = null
                    }
                    if (webViewRef === view) {
                      updateWebView(null)
                    }
                    pendingFileCallback?.onReceiveValue(null)
                    pendingFileCallback = null
                    mainHandler.post {
                      safelyDestroyWebView(view)
                      if (rendererCrashCount < MAX_AUTO_RETRIES) {
                        rendererCrashCount += 1
                        webViewGeneration += 1
                      } else {
                        showRecoveryUi = true
                      }
                    }
                    return true
                  }
                }

              webChromeClient =
                object : WebChromeClient() {
                  override fun onConsoleMessage(consoleMessage: ConsoleMessage?): Boolean {
                    if (consoleMessage != null && consoleMessage.messageLevel() == ConsoleMessage.MessageLevel.ERROR) {
                      Log.w(
                        TAG,
                        "WebView JS error (${consoleMessage.lineNumber()}): ${consoleMessage.message()}",
                      )
                    }
                    return super.onConsoleMessage(consoleMessage)
                  }

                  override fun onShowFileChooser(
                    webView: WebView?,
                    filePathCallback: ValueCallback<Array<Uri>>?,
                    fileChooserParams: FileChooserParams?,
                  ): Boolean {
                    pendingFileCallback?.onReceiveValue(null)
                    pendingFileCallback = filePathCallback
                    return try {
                      val intent =
                        fileChooserParams?.createIntent()
                          ?: Intent(Intent.ACTION_GET_CONTENT).apply {
                            addCategory(Intent.CATEGORY_OPENABLE)
                            type = "*/*"
                          }
                      markExternalPickerLaunched()
                      filePickerLauncher.launch(intent)
                      true
                    } catch (_: Exception) {
                      pendingFileCallback?.onReceiveValue(null)
                      pendingFileCallback = null
                      false
                    }
                  }
                }

              localWebView = this
              updateWebView(this)
              loadUrl(APP_ASSET_URL)
            }
          },
        )
      }
    }
  }
}

private fun safelyDestroyWebView(webView: WebView) {
  try {
    webView.stopLoading()
    webView.removeJavascriptInterface("AgroTracAndroid")
    webView.removeJavascriptInterface("AndroidAuthBridge")
    webView.removeJavascriptInterface("AndroidExportBridge")
    webView.removeJavascriptInterface("AndroidBiometricBridge")
    webView.removeJavascriptInterface("AgroTracScanner")
    webView.onPause()
    (webView.parent as? ViewGroup)?.removeView(webView)
    webView.destroy()
  } catch (e: Exception) {
    Log.w(TAG, "Error while destroying WebView", e)
  }
}

private const val TAG = "AgroTracMain"
private const val MAX_AUTO_RETRIES = 2
private const val APP_ASSET_URL = "file:///android_asset/index.html"
