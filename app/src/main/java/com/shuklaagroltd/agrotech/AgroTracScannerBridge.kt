package com.shuklaagroltd.agrotech

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import android.net.Uri
import android.util.Base64
import android.util.Log
import android.webkit.JavascriptInterface
import android.webkit.WebView
import com.google.firebase.Firebase
import com.google.firebase.ai.GenerativeModel
import com.google.firebase.ai.ai
import com.google.firebase.ai.type.QuotaExceededException
import com.google.firebase.ai.type.RequestTimeoutException
import com.google.firebase.ai.type.Schema
import com.google.firebase.ai.type.ServerException
import com.google.firebase.ai.type.ThinkingLevel
import com.google.firebase.ai.type.content
import com.google.firebase.ai.type.generationConfig
import com.google.firebase.ai.type.thinkingConfig
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject

/**
 * Super-fast handwritten & printed ledger photo reader.
 * - If the user saved their own Gemini API key in Settings (BYOK), requests use that user's key
 *   and their own quota via OkHttp (key sent in header only, stored locally in private prefs,
 *   never included in JSON/Drive backups).
 * - Otherwise, falls back seamlessly to Firebase AI Logic (keyless, App Check protected).
 * Primary: gemini-3.5-flash-lite (MINIMAL thinking) for ultra-fast interactive OCR.
 * Fallback: gemini-4-hydrogen (LOW thinking) on transient timeout/429/503/504 errors.
 */
class AgroTracScannerBridge(
  private val context: Context,
  private val scope: CoroutineScope,
  private val webViewProvider: () -> WebView?,
  private val onCaptureCamera: () -> Unit,
  private val onPickGallery: () -> Unit,
) {
  private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
  private val httpClient by lazy {
    OkHttpClient.Builder()
      .connectTimeout(15, TimeUnit.SECONDS)
      .readTimeout(35, TimeUnit.SECONDS)
      .writeTimeout(20, TimeUnit.SECONDS)
      .build()
  }
  @Volatile private var activeScanJob: Job? = null
  @Volatile private var activeTestJob: Job? = null
  @Volatile private var lastScanPreviewDataUrl: String = ""

  private val scanSchema = Schema.obj(
    properties = mapOf(
      "rawText" to Schema.string(description = "Exact full text read from the handwritten or printed note"),
      "entries" to Schema.array(
        items = Schema.obj(
          properties = mapOf(
            "date" to Schema.string(description = "Date in YYYY-MM-DD if clearly written, otherwise empty string"),
            "name" to Schema.string(description = "Customer/farmer name exactly as written"),
            "phone" to Schema.string(description = "10-digit mobile number if present, digits only, else empty string"),
            "landName" to Schema.string(description = "Land/plot name if present, else empty string"),
            "driverMin" to Schema.double(description = "Duration or driver time in minutes (convert hours to minutes if written as hours, e.g. 1.5 hr -> 90). 0 if missing."),
            "rate" to Schema.double(description = "Rate per hour if mentioned, else 0"),
            "note" to Schema.string(description = "Any extra short note from this line, else empty string"),
          ),
          optionalProperties = listOf("date", "phone", "landName", "driverMin", "rate", "note"),
        ),
        description = "List of ledger entries found in the image",
      ),
    ),
    optionalProperties = listOf("entries"),
  )

  private fun buildConfig(level: ThinkingLevel) = generationConfig {
    responseMimeType = "application/json"
    responseSchema = scanSchema
    maxOutputTokens = 4096
    thinkingConfig = thinkingConfig {
      thinkingLevel = level
    }
  }

  private val primaryModel: GenerativeModel by lazy {
    Firebase.ai.generativeModel(
      modelName = PRIMARY_MODEL_NAME,
      generationConfig = buildConfig(ThinkingLevel.MINIMAL),
    )
  }

  private val fallbackModel: GenerativeModel by lazy {
    Firebase.ai.generativeModel(
      modelName = FALLBACK_MODEL_NAME,
      generationConfig = buildConfig(ThinkingLevel.LOW),
    )
  }

  @JavascriptInterface
  fun isAvailable(): Boolean = true

  @JavascriptInterface
  fun getUserApiKeyStatusJson(): String {
    val key = getSavedUserApiKey()
    val hasKey = key.isNotEmpty()
    val masked = if (hasKey) maskApiKey(key) else ""
    return JSONObject()
      .put("hasKey", hasKey)
      .put("maskedKey", masked)
      .put("mode", if (hasKey) "user_key" else "firebase_default")
      .toString()
  }

  @JavascriptInterface
  fun saveUserApiKey(rawKey: String?): Boolean {
    val cleaned = rawKey?.trim().orEmpty()
    if (cleaned.isEmpty() || cleaned.any { it.isWhitespace() } || cleaned.length < 20) {
      return false
    }
    return prefs.edit().putString(KEY_USER_GEMINI_API_KEY, cleaned).commit()
  }

  @JavascriptInterface
  fun clearUserApiKey(): Boolean {
    return prefs.edit().remove(KEY_USER_GEMINI_API_KEY).commit()
  }

  @JavascriptInterface
  fun testUserApiKey(candidateKey: String?) {
    val rawCandidate = candidateKey?.trim().orEmpty()
    val keyToTest = if (rawCandidate.isNotEmpty()) rawCandidate else getSavedUserApiKey()
    if (keyToTest.isEmpty()) {
      notifyKeyTestResult(false, "API Key খালি আছে। আগে আপনার API Key বসান।")
      return
    }
    if (keyToTest.any { it.isWhitespace() } || keyToTest.length < 20) {
      notifyKeyTestResult(false, "API Key-এর ফরম্যাট সঠিক নয়। পুরো Key ঠিকভাবে কপি করুন।")
      return
    }
    activeTestJob?.cancel()
    activeTestJob = scope.launch {
      try {
        val result = withContext(Dispatchers.IO) {
          val bodyObj = JSONObject().put(
            "contents",
            JSONArray().put(
              JSONObject().put("parts", JSONArray().put(JSONObject().put("text", "OK")))
            ),
          ).put(
            "generationConfig",
            JSONObject()
              .put("maxOutputTokens", 16)
              .put("thinkingConfig", JSONObject().put("thinkingLevel", "MINIMAL")),
          )
          executeRestRequest(PRIMARY_MODEL_NAME, keyToTest, bodyObj.toString())
        }
        if (result.ok) {
          notifyKeyTestResult(true, "API Key একদম ঠিক আছে! এখন আপনার নিজের ফ্রি লিমিটে স্ক্যান হবে।")
        } else {
          notifyKeyTestResult(false, friendlyRestErrorMessage(result.statusCode, result.errorMessage))
        }
      } catch (e: CancellationException) {
        throw e
      } catch (e: Exception) {
        Log.e(TAG, "API key test failed", e)
        notifyKeyTestResult(false, "চেক করা যায়নি: ${e.localizedMessage ?: "ইন্টারনেট সংযোগ দেখুন।"}")
      } finally {
        activeTestJob = null
      }
    }
  }

  @JavascriptInterface
  fun scanFromCamera() {
    onCaptureCamera()
  }

  @JavascriptInterface
  fun scanFromGallery() {
    onPickGallery()
  }

  @JavascriptInterface
  fun cancelScan() {
    activeScanJob?.cancel()
    activeScanJob = null
  }

  @JavascriptInterface
  fun getLastScanPreviewDataUrl(): String = lastScanPreviewDataUrl

  @JavascriptInterface
  fun clearScanPreview() {
    lastScanPreviewDataUrl = ""
  }

  fun processImageUri(uri: Uri) {
    activeScanJob?.cancel()
    activeScanJob = scope.launch {
      notifyProgress("compressing")
      try {
        val prepared = withContext(Dispatchers.IO) {
          decodeAndCompressImage(uri)
        }
        if (prepared == null) {
          notifyError("invalid_image", "Could not open the selected image. Please try another photo.")
          return@launch
        }
        val (bitmap, jpegBytes) = prepared
        lastScanPreviewDataUrl = "data:image/jpeg;base64," + Base64.encodeToString(jpegBytes, Base64.NO_WRAP)
        try {
          val userKey = getSavedUserApiKey()
          notifyProgress(if (userKey.isNotEmpty()) "reading_user_key" else "reading")

          val jsonString = if (userKey.isNotEmpty()) {
            scanWithUserApiKey(userKey, jpegBytes)
          } else {
            val prompt = content {
              image(bitmap)
              text(OCR_PROMPT_TEXT)
            }
            runWithFallback { model ->
              val buffer = StringBuilder()
              model.generateContentStream(prompt).collect { chunk ->
                val delta = chunk.text
                if (!delta.isNullOrEmpty()) {
                  buffer.append(delta)
                }
              }
              buffer.toString()
            }
          }

          if (jsonString.isBlank()) {
            notifyError("empty_response", "No readable text was returned. Try a clearer, brighter photo.")
            return@launch
          }
          val validated = JSONObject(jsonString)
          if (!validated.has("rawText")) validated.put("rawText", "")
          if (!validated.has("entries")) validated.put("entries", JSONArray())
          notifyResult(validated.toString())
        } finally {
          if (!bitmap.isRecycled) {
            bitmap.recycle()
          }
        }
      } catch (e: TimeoutCancellationException) {
        Log.e(TAG, "Scan timed out after fallback attempt", e)
        notifyError("timeout", "Server took too long to respond. Please check internet and retry.")
      } catch (e: CancellationException) {
        throw e
      } catch (e: UserKeyScanException) {
        notifyError(e.code, e.userMessage)
      } catch (e: Exception) {
        Log.e(TAG, "Handwritten scan failed", e)
        notifyError("scan_error", e.localizedMessage ?: "Failed to read the photo.")
      } finally {
        activeScanJob = null
      }
    }
  }

  private suspend fun scanWithUserApiKey(apiKey: String, jpegBytes: ByteArray): String {
    val base64Jpeg = withContext(Dispatchers.Default) {
      Base64.encodeToString(jpegBytes, Base64.NO_WRAP)
    }
    val primaryBody = buildRestScanPayload(base64Jpeg, "MINIMAL")
    val primaryRes = withTimeout(PRIMARY_TIMEOUT_MS) {
      withContext(Dispatchers.IO) {
        executeRestRequest(PRIMARY_MODEL_NAME, apiKey, primaryBody)
      }
    }
    if (primaryRes.ok) {
      return extractTextFromRestResponse(primaryRes.body)
    }
    if (!isTransientStatusCode(primaryRes.statusCode)) {
      val code = if (primaryRes.statusCode == 400 || primaryRes.statusCode == 401 || primaryRes.statusCode == 403) "invalid_key" else "scan_error"
      throw UserKeyScanException(code, friendlyRestErrorMessage(primaryRes.statusCode, primaryRes.errorMessage))
    }
    currentCoroutineContext().ensureActive()
    Log.w(TAG, "User-key primary model ($PRIMARY_MODEL_NAME) returned ${primaryRes.statusCode}; falling back to $FALLBACK_MODEL_NAME")
    notifyProgress("fallback")

    val fallbackBody = buildRestScanPayload(base64Jpeg, "LOW")
    val fallbackRes = withTimeout(FALLBACK_TIMEOUT_MS) {
      withContext(Dispatchers.IO) {
        executeRestRequest(FALLBACK_MODEL_NAME, apiKey, fallbackBody)
      }
    }
    if (fallbackRes.ok) {
      return extractTextFromRestResponse(fallbackRes.body)
    }
    throw UserKeyScanException("scan_error", friendlyRestErrorMessage(fallbackRes.statusCode, fallbackRes.errorMessage))
  }

  private fun buildRestScanPayload(base64Jpeg: String, thinkingLevel: String): String {
    val entryProps = JSONObject()
      .put("date", JSONObject().put("type", "STRING").put("description", "Date in YYYY-MM-DD if clearly written, otherwise empty string"))
      .put("name", JSONObject().put("type", "STRING").put("description", "Customer/farmer name exactly as written"))
      .put("phone", JSONObject().put("type", "STRING").put("description", "10-digit mobile number if present, digits only, else empty string"))
      .put("landName", JSONObject().put("type", "STRING").put("description", "Land/plot name if present, else empty string"))
      .put("driverMin", JSONObject().put("type", "NUMBER").put("description", "Duration or driver time in minutes (convert hours to minutes). 0 if missing."))
      .put("rate", JSONObject().put("type", "NUMBER").put("description", "Rate per hour if mentioned, else 0"))
      .put("note", JSONObject().put("type", "STRING").put("description", "Any extra short note from this line, else empty string"))

    val schema = JSONObject()
      .put("type", "OBJECT")
      .put(
        "properties",
        JSONObject()
          .put("rawText", JSONObject().put("type", "STRING").put("description", "Exact full text read from the handwritten or printed note"))
          .put(
            "entries",
            JSONObject()
              .put("type", "ARRAY")
              .put(
                "items",
                JSONObject()
                  .put("type", "OBJECT")
                  .put("properties", entryProps)
                  .put("required", JSONArray().put("name")),
              ),
          ),
      )
      .put("required", JSONArray().put("rawText"))

    val parts = JSONArray()
      .put(JSONObject().put("inline_data", JSONObject().put("mime_type", "image/jpeg").put("data", base64Jpeg)))
      .put(JSONObject().put("text", OCR_PROMPT_TEXT))

    val genConfig = JSONObject()
      .put("responseMimeType", "application/json")
      .put("responseSchema", schema)
      .put("maxOutputTokens", 4096)
      .put("thinkingConfig", JSONObject().put("thinkingLevel", thinkingLevel))

    return JSONObject()
      .put("contents", JSONArray().put(JSONObject().put("parts", parts)))
      .put("generationConfig", genConfig)
      .toString()
  }

  private data class RestResult(
    val ok: Boolean,
    val statusCode: Int,
    val body: String = "",
    val errorMessage: String = "",
  )

  private class UserKeyScanException(val code: String, val userMessage: String) : Exception(userMessage)

  private fun executeRestRequest(modelName: String, apiKey: String, jsonBody: String): RestResult {
    val url = "https://generativelanguage.googleapis.com/v1beta/models/$modelName:generateContent"
    val request = Request.Builder()
      .url(url)
      .addHeader("x-goog-api-key", apiKey)
      .post(jsonBody.toRequestBody(JSON_MEDIA_TYPE))
      .build()
    return try {
      httpClient.newCall(request).execute().use { response ->
        val bodyStr = response.body?.string().orEmpty()
        if (response.isSuccessful) {
          RestResult(ok = true, statusCode = response.code, body = bodyStr)
        } else {
          val errMsg = try {
            JSONObject(bodyStr).optJSONObject("error")?.optString("message").orEmpty()
          } catch (_: Exception) {
            ""
          }
          RestResult(ok = false, statusCode = response.code, body = bodyStr, errorMessage = errMsg)
        }
      }
    } catch (e: IOException) {
      Log.e(TAG, "REST request network error for $modelName", e)
      RestResult(ok = false, statusCode = 503, errorMessage = e.localizedMessage ?: "Network error")
    }
  }

  private fun extractTextFromRestResponse(bodyStr: String): String {
    val root = JSONObject(bodyStr)
    val parts = root.optJSONArray("candidates")
      ?.optJSONObject(0)
      ?.optJSONObject("content")
      ?.optJSONArray("parts") ?: return ""
    val sb = StringBuilder()
    for (i in 0 until parts.length()) {
      val part = parts.optJSONObject(i) ?: continue
      if (part.optBoolean("thought", false)) continue
      val txt = part.optString("text", "")
      if (txt.isNotEmpty()) sb.append(txt)
    }
    return sb.toString()
  }

  private fun friendlyRestErrorMessage(code: Int, rawMsg: String): String {
    val low = rawMsg.lowercase()
    return when {
      code == 401 || code == 403 || "api key not valid" in low || "api_key_invalid" in low ->
        "আপনার Gemini API Key সঠিক নয় বা অনুমতি নেই। Settings-এ গিয়ে Key আবার চেক করুন।"
      code == 429 || "quota" in low || "resource_exhausted" in low ->
        "আপনার API Key-এর এই মুহূর্তের ফ্রি লিমিট শেষ হয়েছে। একটু পরে আবার চেষ্টা করুন।"
      code == 503 || code == 504 ->
        "AI সার্ভার সাময়িকভাবে ব্যস্ত আছে (HTTP $code)। কয়েক সেকেন্ড পর আবার চেষ্টা করুন।"
      rawMsg.isNotBlank() ->
        "HTTP $code: $rawMsg"
      else ->
        "ছবি পড়া যায়নি (HTTP $code)। আবার চেষ্টা করুন।"
    }
  }

  private fun isTransientStatusCode(code: Int): Boolean = code == 429 || code == 503 || code == 504

  private fun getSavedUserApiKey(): String = prefs.getString(KEY_USER_GEMINI_API_KEY, "").orEmpty().trim()

  private fun maskApiKey(key: String): String {
    if (key.length <= 10) return "••••" + key.takeLast(2)
    return key.take(4) + "••••••••" + key.takeLast(4)
  }

  fun notifyError(code: String, message: String) {
    val wv = webViewProvider() ?: return
    val qCode = JSONObject.quote(code)
    val qMsg = JSONObject.quote(message)
    wv.post {
      wv.evaluateJavascript(
        "if (typeof window.onAgroTracScanError === 'function') { window.onAgroTracScanError($qCode, $qMsg); }",
        null,
      )
    }
  }

  private fun notifyProgress(stage: String) {
    val wv = webViewProvider() ?: return
    val qStage = JSONObject.quote(stage)
    wv.post {
      wv.evaluateJavascript(
        "if (typeof window.onAgroTracScanProgress === 'function') { window.onAgroTracScanProgress($qStage); }",
        null,
      )
    }
  }

  private fun notifyResult(jsonPayload: String) {
    val wv = webViewProvider() ?: return
    val quoted = JSONObject.quote(jsonPayload)
    wv.post {
      wv.evaluateJavascript(
        "if (typeof window.onAgroTracScanResult === 'function') { window.onAgroTracScanResult($quoted); }",
        null,
      )
    }
  }

  private fun notifyKeyTestResult(ok: Boolean, message: String) {
    val wv = webViewProvider() ?: return
    val qMsg = JSONObject.quote(message)
    wv.post {
      wv.evaluateJavascript(
        "if (typeof window.onAgroTracApiKeyTestResult === 'function') { window.onAgroTracApiKeyTestResult($ok, $qMsg); }",
        null,
      )
    }
  }

  private fun isTransientAiFailure(e: Exception): Boolean {
    if (e is RequestTimeoutException || e is QuotaExceededException) return true
    if (e is ServerException) {
      val message = e.message.orEmpty().lowercase()
      if ("app check" in message || NON_TRANSIENT_HTTP_STATUS_REGEX.containsMatchIn(message)) {
        return false
      }
      return TRANSIENT_HTTP_STATUS_REGEX.containsMatchIn(message) ||
        TRANSIENT_SERVER_ERROR_PHRASES.any { phrase -> phrase in message }
    }
    return false
  }

  private suspend fun <T> runWithFallback(block: suspend (GenerativeModel) -> T): T {
    try {
      return withTimeout(PRIMARY_TIMEOUT_MS) { block(primaryModel) }
    } catch (e: TimeoutCancellationException) {
      currentCoroutineContext().ensureActive()
      Log.w(TAG, "Primary model ($PRIMARY_MODEL_NAME) timed out; falling back to $FALLBACK_MODEL_NAME", e)
      notifyProgress("fallback")
    } catch (e: CancellationException) {
      throw e
    } catch (e: Exception) {
      if (!isTransientAiFailure(e)) throw e
      Log.w(TAG, "Primary model ($PRIMARY_MODEL_NAME) hit transient error; falling back to $FALLBACK_MODEL_NAME", e)
      notifyProgress("fallback")
    }
    return withTimeout(FALLBACK_TIMEOUT_MS) { block(fallbackModel) }
  }

  private fun decodeAndCompressImage(uri: Uri): Pair<Bitmap, ByteArray>? {
    return try {
      val resolver = context.contentResolver
      val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
      resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
      if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

      var sampleSize = 1
      val maxDim = maxOf(bounds.outWidth, bounds.outHeight)
      while (maxDim / sampleSize > MAX_EDGE_PX * 2) {
        sampleSize *= 2
      }
      val decodeOpts = BitmapFactory.Options().apply {
        inSampleSize = sampleSize
        inPreferredConfig = Bitmap.Config.ARGB_8888
      }
      val decoded = resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, decodeOpts) }
        ?: return null

      val rotationDeg = try {
        resolver.openInputStream(uri)?.use { input ->
          when (ExifInterface(input).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)) {
            ExifInterface.ORIENTATION_ROTATE_90 -> 90f
            ExifInterface.ORIENTATION_ROTATE_180 -> 180f
            ExifInterface.ORIENTATION_ROTATE_270 -> 270f
            else -> 0f
          }
        } ?: 0f
      } catch (_: Exception) {
        0f
      }

      val w = decoded.width
      val h = decoded.height
      val scale = (MAX_EDGE_PX.toFloat() / maxOf(w, h).toFloat()).coerceAtMost(1f)
      val processed = if (rotationDeg != 0f || scale < 1f) {
        val m = Matrix().apply {
          if (scale < 1f) postScale(scale, scale)
          if (rotationDeg != 0f) postRotate(rotationDeg)
        }
        val transformed = Bitmap.createBitmap(decoded, 0, 0, w, h, m, true)
        if (transformed !== decoded) decoded.recycle()
        transformed
      } else {
        decoded
      }

      val baos = ByteArrayOutputStream()
      processed.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, baos)
      val bytes = baos.toByteArray()
      Pair(processed, bytes)
    } catch (e: Exception) {
      Log.e(TAG, "Failed decoding/compressing scan image", e)
      null
    }
  }

  fun dispose() {
    activeScanJob?.cancel()
    activeScanJob = null
    activeTestJob?.cancel()
    activeTestJob = null
  }

  companion object {
    private const val TAG = "AgroTracScanner"
    private const val PREFS_NAME = "agrotrac_scanner_prefs"
    private const val KEY_USER_GEMINI_API_KEY = "user_gemini_api_key"
    private const val PRIMARY_MODEL_NAME = "gemini-3.5-flash-lite"
    private const val FALLBACK_MODEL_NAME = "gemini-4-hydrogen"
    private const val PRIMARY_TIMEOUT_MS = 20_000L
    private const val FALLBACK_TIMEOUT_MS = 35_000L
    private const val MAX_EDGE_PX = 1024
    private const val JPEG_QUALITY = 80
    private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
    private const val OCR_PROMPT_TEXT =
      "You are an expert fast OCR reader for Bengali and English handwritten or printed tractor plowing ledger notes (খাতার হিসাব). " +
        "Read every line accurately (including Bengali names, land names, digits ০-৯ converted to ASCII 0-9, mobile numbers, dates, and time in minutes/hours). " +
        "Put the full exact text you see into rawText. " +
        "Extract each customer/work row into entries. Convert hours to minutes in driverMin (e.g., 1 ঘন্টা = 60, 1.5 ঘন্টা = 90, 30 মিনিট = 30). " +
        "If a phone number is written, keep digits only. If no structured rows exist, leave entries empty and still return rawText."
    private val TRANSIENT_HTTP_STATUS_REGEX = Regex("\\b(?:429|503|504)\\b")
    private val NON_TRANSIENT_HTTP_STATUS_REGEX = Regex("\\b(?:400|401|403)\\b")
    private val TRANSIENT_SERVER_ERROR_PHRASES = listOf(
      "unavailable",
      "overloaded",
      "high demand",
      "resource exhausted",
      "resource_exhausted",
      "quota",
      "rate limit",
      "too many requests",
      "deadline exceeded",
    )
  }
}
