package com.shuklaagroltd.agrotech

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import android.net.Uri
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import android.util.Log
import android.webkit.JavascriptInterface
import android.webkit.WebView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.security.KeyStore
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlin.math.max
import kotlin.math.roundToInt

class AgroTracAiBridge(
  private val context: Context,
  private val webViewProvider: () -> WebView?,
  private val onCaptureCamera: () -> Unit,
  private val onPickGallery: () -> Unit,
) {
  private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
  private val httpClient =
    OkHttpClient.Builder()
      .connectTimeout(25, TimeUnit.SECONDS)
      .readTimeout(90, TimeUnit.SECONDS)
      .writeTimeout(45, TimeUnit.SECONDS)
      .build()

  @Volatile private var lastImageJpegBytes: ByteArray? = null
  @Volatile private var lastImageSource: String = ""

  @JavascriptInterface
  fun getAiConfigJson(): String {
    val provider = getProvider()
    val geminiKey = loadSecret(KEY_GEMINI_ENC)
    val openaiKey = loadSecret(KEY_OPENAI_ENC)
    return JSONObject()
      .put("provider", provider)
      .put("hasGeminiKey", geminiKey.isNotEmpty())
      .put("hasOpenAiKey", openaiKey.isNotEmpty())
      .put("geminiKeyMasked", maskKey(geminiKey))
      .put("openaiKeyMasked", maskKey(openaiKey))
      .toString()
  }

  @JavascriptInterface
  fun setProvider(provider: String): Boolean {
    val clean = if (provider.trim().equals("openai", ignoreCase = true)) "openai" else "gemini"
    prefs.edit().putString(KEY_PROVIDER, clean).apply()
    return true
  }

  @JavascriptInterface
  fun saveAiConfig(provider: String, geminiKey: String, openaiKey: String): Boolean {
    return try {
      val cleanProvider = if (provider.trim().equals("openai", ignoreCase = true)) "openai" else "gemini"
      val editor = prefs.edit().putString(KEY_PROVIDER, cleanProvider)
      val gClean = geminiKey.trim()
      val oClean = openaiKey.trim()
      if (gClean.isNotEmpty()) {
        editor.putString(KEY_GEMINI_ENC, encryptString(gClean))
      }
      if (oClean.isNotEmpty()) {
        editor.putString(KEY_OPENAI_ENC, encryptString(oClean))
      }
      editor.apply()
      true
    } catch (e: Exception) {
      Log.w(TAG, "Failed saving AI config securely", e)
      false
    }
  }

  @JavascriptInterface
  fun clearGeminiKey(): Boolean {
    prefs.edit().remove(KEY_GEMINI_ENC).apply()
    return true
  }

  @JavascriptInterface
  fun clearOpenAiKey(): Boolean {
    prefs.edit().remove(KEY_OPENAI_ENC).apply()
    return true
  }

  @JavascriptInterface
  fun pickImageFromCamera() {
    onCaptureCamera()
  }

  @JavascriptInterface
  fun pickImageFromGallery() {
    onPickGallery()
  }

  @JavascriptInterface
  fun clearLastImage() {
    lastImageJpegBytes = null
    lastImageSource = ""
  }

  fun onImageUriReceived(uri: Uri, source: String) {
    scope.launch {
      try {
        val bytes = decodeAndCompressImage(uri)
        if (bytes == null || bytes.isEmpty()) {
          notifyImagePicked(
            JSONObject()
              .put("ok", false)
              .put("error", "Could not read selected image.")
              .put("source", source),
          )
          return@launch
        }
        lastImageJpegBytes = bytes
        lastImageSource = source
        val previewBytes = createThumbnailJpeg(bytes)
        val previewDataUrl =
          "data:image/jpeg;base64," + Base64.encodeToString(previewBytes, Base64.NO_WRAP)
        notifyImagePicked(
          JSONObject()
            .put("ok", true)
            .put("source", source)
            .put("sizeBytes", bytes.size)
            .put("previewDataUrl", previewDataUrl),
        )
      } catch (e: Exception) {
        Log.w(TAG, "Failed processing picked image", e)
        notifyImagePicked(
          JSONObject()
            .put("ok", false)
            .put("error", e.message ?: "Image processing failed")
            .put("source", source),
        )
      }
    }
  }

  fun onImagePickerCancelled(source: String) {
    notifyImagePicked(
      JSONObject()
        .put("ok", false)
        .put("cancelled", true)
        .put("source", source),
    )
  }

  @JavascriptInterface
  fun scanLastImage(
    callbackId: String,
    lang: String,
    todayIso: String,
    customerNamesJson: String,
  ) {
    scope.launch {
      val jpegBytes = lastImageJpegBytes
      if (jpegBytes == null || jpegBytes.isEmpty()) {
        notifyAiResult(
          callbackId,
          errorJson("no_image", if (lang == "bn") "আগে একটি ছবি তুলুন বা গ্যালারি থেকে নিন।" else "Capture or pick an image first."),
        )
        return@launch
      }
      val provider = getProvider()
      val apiKey = if (provider == "openai") loadSecret(KEY_OPENAI_ENC) else loadSecret(KEY_GEMINI_ENC)
      if (apiKey.isEmpty()) {
        notifyAiResult(
          callbackId,
          errorJson(
            "missing_key",
            if (lang == "bn") {
              if (provider == "openai") "আগে Settings → AI Settings থেকে ChatGPT (OpenAI) API Key দিন।"
              else "আগে Settings → AI Settings থেকে Gemini API Key দিন।"
            } else {
              if (provider == "openai") "Add your OpenAI API Key in Settings → AI Settings first."
              else "Add your Gemini API Key in Settings → AI Settings first."
            },
          ),
        )
        return@launch
      }

      val systemPrompt = buildScanPrompt(lang, todayIso, customerNamesJson)
      val imageBase64 = Base64.encodeToString(jpegBytes, Base64.NO_WRAP)
      val result =
        if (provider == "openai") {
          callOpenAi(apiKey, systemPrompt, "Extract every ledger row visible on this page.", imageBase64, lang)
        } else {
          callGemini(apiKey, systemPrompt, "Extract every ledger row visible on this page.", imageBase64, lang)
        }
      notifyAiResult(callbackId, result.put("provider", provider))
    }
  }

  @JavascriptInterface
  fun sendChatMessage(
    callbackId: String,
    userMessage: String,
    lang: String,
    todayIso: String,
    ledgerContextJson: String,
  ) {
    scope.launch {
      val trimmed = userMessage.trim()
      if (trimmed.isEmpty()) {
        notifyAiResult(
          callbackId,
          errorJson("empty_message", if (lang == "bn") "কিছু লিখুন।" else "Please enter a message."),
        )
        return@launch
      }
      val provider = getProvider()
      val apiKey = if (provider == "openai") loadSecret(KEY_OPENAI_ENC) else loadSecret(KEY_GEMINI_ENC)
      if (apiKey.isEmpty()) {
        notifyAiResult(
          callbackId,
          errorJson(
            "missing_key",
            if (lang == "bn") {
              if (provider == "openai") "আগে Settings → AI Settings থেকে ChatGPT (OpenAI) API Key দিন।"
              else "আগে Settings → AI Settings থেকে Gemini API Key দিন।"
            } else {
              if (provider == "openai") "Add your OpenAI API Key in Settings → AI Settings first."
              else "Add your Gemini API Key in Settings → AI Settings first."
            },
          ),
        )
        return@launch
      }

      val systemPrompt = buildChatPrompt(lang, todayIso, ledgerContextJson)
      val result =
        if (provider == "openai") {
          callOpenAi(apiKey, systemPrompt, trimmed, null, lang)
        } else {
          callGemini(apiKey, systemPrompt, trimmed, null, lang)
        }
      notifyAiResult(callbackId, result.put("provider", provider))
    }
  }

  @JavascriptInterface
  fun testApiKey(callbackId: String, providerRaw: String, lang: String) {
    scope.launch {
      val provider = if (providerRaw.trim().equals("openai", ignoreCase = true)) "openai" else "gemini"
      val apiKey = if (provider == "openai") loadSecret(KEY_OPENAI_ENC) else loadSecret(KEY_GEMINI_ENC)
      if (apiKey.isEmpty()) {
        notifyAiResult(
          callbackId,
          errorJson("missing_key", if (lang == "bn") "এই মডেলের কোনো API Key সেভ করা নেই।" else "No API key saved for this provider."),
        )
        return@launch
      }
      val testPrompt = "Reply with JSON exactly: {\"ok\":true,\"reply\":\"OK\"}"
      val result =
        if (provider == "openai") {
          callOpenAi(apiKey, testPrompt, "ping", null, lang)
        } else {
          callGemini(apiKey, testPrompt, "ping", null, lang)
        }
      notifyAiResult(callbackId, result.put("provider", provider))
    }
  }

  @Volatile private var cachedWorkingGeminiModel: String? = null

  private fun extractSuggestedGeminiModel(errorBody: String): String? {
    val msg =
      try {
        JSONObject(errorBody).optJSONObject("error")?.optString("message", "").orEmpty()
      } catch (_: Exception) {
        errorBody
      }
    val match = Regex("use\\s+models/([a-zA-Z0-9._-]+)", RegexOption.IGNORE_CASE).find(msg)
    return match?.groupValues?.getOrNull(1)?.trim()?.takeIf { it.isNotEmpty() }
  }

  private fun fetchLiveGeminiFlashModel(apiKey: String): String? {
    return try {
      val req =
        Request.Builder()
          .url("https://generativelanguage.googleapis.com/v1beta/models")
          .addHeader("x-goog-api-key", apiKey)
          .get()
          .build()
      httpClient.newCall(req).execute().use { resp ->
        if (!resp.isSuccessful) return null
        val arr = JSONObject(resp.body?.string().orEmpty()).optJSONArray("models") ?: return null
        val candidates = mutableListOf<String>()
        for (i in 0 until arr.length()) {
          val obj = arr.optJSONObject(i) ?: continue
          val rawName = obj.optString("name", "").removePrefix("models/").trim()
          if (rawName.isEmpty()) continue
          val methods = obj.optJSONArray("supportedGenerationMethods") ?: continue
          var supportsGen = false
          for (j in 0 until methods.length()) {
            if (methods.optString(j) == "generateContent") {
              supportsGen = true
              break
            }
          }
          if (!supportsGen) continue
          val low = rawName.lowercase()
          val skip =
            low.contains("embedding") || low.contains("tts") || low.contains("audio") ||
              low.contains("image") || low.contains("veo") || low.contains("imagen") ||
              low.contains("live") || low.contains("robotics")
          if (!skip && low.contains("gemini") && low.contains("flash")) {
            candidates.add(rawName)
          }
        }
        candidates.firstOrNull { !it.contains("lite", ignoreCase = true) && !it.contains("preview", ignoreCase = true) }
          ?: candidates.firstOrNull { !it.contains("lite", ignoreCase = true) }
          ?: candidates.firstOrNull()
      }
    } catch (e: Exception) {
      Log.w(TAG, "Failed discovering live Gemini flash model", e)
      null
    }
  }

  private fun callGemini(
    apiKey: String,
    systemPrompt: String,
    userText: String,
    imageBase64: String?,
    lang: String,
  ): JSONObject {
    val queue = ArrayDeque<String>()
    val tried = linkedSetOf<String>()
    cachedWorkingGeminiModel?.let { if (it.isNotBlank()) queue.addLast(it) }
    listOf("gemini-3.8-flash", "gemini-flash-latest", "gemini-2.5-flash").forEach { m ->
      if (!queue.contains(m)) queue.addLast(m)
    }
    var didLiveLookup = false
    var lastError: JSONObject? = null

    while (queue.isNotEmpty()) {
      val model = queue.removeFirst()
      if (!tried.add(model)) continue
      val url = "https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent"
      try {
        val parts = JSONArray()
        parts.put(JSONObject().put("text", userText))
        if (!imageBase64.isNullOrEmpty()) {
          parts.put(
            JSONObject().put(
              "inlineData",
              JSONObject()
                .put("mimeType", "image/jpeg")
                .put("data", imageBase64),
            ),
          )
        }

        val bodyJson =
          JSONObject()
            .put(
              "systemInstruction",
              JSONObject().put("parts", JSONArray().put(JSONObject().put("text", systemPrompt))),
            )
            .put(
              "contents",
              JSONArray().put(JSONObject().put("role", "user").put("parts", parts)),
            )
            .put(
              "generationConfig",
              JSONObject()
                .put("temperature", 0.1)
                .put("responseMimeType", "application/json"),
            )

        val request =
          Request.Builder()
            .url(url)
            .addHeader("Content-Type", "application/json")
            .addHeader("x-goog-api-key", apiKey)
            .post(bodyJson.toString().toRequestBody(JSON_MEDIA_TYPE))
            .build()

        httpClient.newCall(request).execute().use { resp ->
          val respText = resp.body?.string().orEmpty()
          if (!resp.isSuccessful) {
            if (resp.code == 404) {
              lastError = parseHttpError("gemini", resp.code, respText, lang)
              if (cachedWorkingGeminiModel == model) cachedWorkingGeminiModel = null
              val hinted = extractSuggestedGeminiModel(respText)
              if (!hinted.isNullOrEmpty() && !tried.contains(hinted) && !queue.contains(hinted)) {
                queue.addFirst(hinted)
              }
              if (queue.isEmpty() && !didLiveLookup) {
                didLiveLookup = true
                val live = fetchLiveGeminiFlashModel(apiKey)
                if (!live.isNullOrEmpty() && !tried.contains(live)) {
                  queue.addFirst(live)
                }
              }
              return@use
            }
            return parseHttpError("gemini", resp.code, respText, lang)
          }
          cachedWorkingGeminiModel = model
          val root = JSONObject(respText)
          val textOut =
            root.optJSONArray("candidates")
              ?.optJSONObject(0)
              ?.optJSONObject("content")
              ?.optJSONArray("parts")
              ?.optJSONObject(0)
              ?.optString("text", "")
              .orEmpty()
          val parsed = extractJsonObject(textOut)
          return if (parsed != null) {
            JSONObject().put("ok", true).put("data", parsed).put("model", model)
          } else {
            JSONObject()
              .put("ok", true)
              .put("data", JSONObject().put("reply", textOut.trim()).put("action", "none").put("entries", JSONArray()))
              .put("model", model)
          }
        }
      } catch (e: Exception) {
        Log.w(TAG, "Gemini request error on model=$model", e)
        lastError = errorJson("network_error", friendlyNetworkError(e, lang))
        if (queue.isNotEmpty()) continue
      }
    }
    return lastError ?: errorJson("unknown", if (lang == "bn") "AI থেকে উত্তর পাওয়া যায়নি।" else "No response from AI.")
  }

  private fun callOpenAi(
    apiKey: String,
    systemPrompt: String,
    userText: String,
    imageBase64: String?,
    lang: String,
  ): JSONObject {
    val url = "https://api.openai.com/v1/chat/completions"
    return try {
      val messages = JSONArray()
      messages.put(JSONObject().put("role", "system").put("content", systemPrompt))

      if (!imageBase64.isNullOrEmpty()) {
        val contentArr =
          JSONArray()
            .put(JSONObject().put("type", "text").put("text", userText))
            .put(
              JSONObject()
                .put("type", "image_url")
                .put(
                  "image_url",
                  JSONObject().put("url", "data:image/jpeg;base64,$imageBase64").put("detail", "high"),
                ),
            )
        messages.put(JSONObject().put("role", "user").put("content", contentArr))
      } else {
        messages.put(JSONObject().put("role", "user").put("content", userText))
      }

      val bodyJson =
        JSONObject()
          .put("model", "gpt-4o-mini")
          .put("temperature", 0.1)
          .put("response_format", JSONObject().put("type", "json_object"))
          .put("messages", messages)

      val request =
        Request.Builder()
          .url(url)
          .addHeader("Content-Type", "application/json")
          .addHeader("Authorization", "Bearer $apiKey")
          .post(bodyJson.toString().toRequestBody(JSON_MEDIA_TYPE))
          .build()

      httpClient.newCall(request).execute().use { resp ->
        val respText = resp.body?.string().orEmpty()
        if (!resp.isSuccessful) {
          return parseHttpError("openai", resp.code, respText, lang)
        }
        val root = JSONObject(respText)
        val textOut =
          root.optJSONArray("choices")
            ?.optJSONObject(0)
            ?.optJSONObject("message")
            ?.optString("content", "")
            .orEmpty()
        val parsed = extractJsonObject(textOut)
        if (parsed != null) {
          JSONObject().put("ok", true).put("data", parsed).put("model", "gpt-4o-mini")
        } else {
          JSONObject()
            .put("ok", true)
            .put("data", JSONObject().put("reply", textOut.trim()).put("action", "none").put("entries", JSONArray()))
            .put("model", "gpt-4o-mini")
        }
      }
    } catch (e: Exception) {
      Log.w(TAG, "OpenAI request error", e)
      errorJson("network_error", friendlyNetworkError(e, lang))
    }
  }

  private fun parseHttpError(provider: String, code: Int, body: String, lang: String): JSONObject {
    val apiMsg =
      try {
        val j = JSONObject(body)
        j.optJSONObject("error")?.optString("message", "").orEmpty()
      } catch (_: Exception) {
        ""
      }
    val bn = lang == "bn"
    val label = if (provider == "openai") "ChatGPT (OpenAI)" else "Gemini"
    val friendly =
      when (code) {
        400 -> if (bn) "$label অনুরোধে সমস্যা হয়েছে। ($apiMsg)" else "$label request error. ($apiMsg)"
        401, 403 ->
          if (bn) "$label API Key ভুল বা বাতিল! Settings → AI Settings গিয়ে সঠিক Key দিন।"
          else "Invalid or unauthorized $label API Key. Check Settings → AI Settings."
        429 ->
          if (bn) "$label ফ্রি লিমিট/কোটা শেষ হয়ে গেছে বা বেশি রিকোয়েস্ট হয়েছে। একটু পরে আবার চেষ্টা করুন।"
          else "$label rate limit or quota exceeded. Try again later."
        else ->
          if (bn) "$label সার্ভারে সমস্যা (HTTP $code)। ${apiMsg.take(120)}"
          else "$label server error (HTTP $code). ${apiMsg.take(120)}"
      }
    return errorJson("http_$code", friendly)
  }

  private fun friendlyNetworkError(e: Exception, lang: String): String {
    val bn = lang == "bn"
    val msg = e.message.orEmpty()
    return when {
      msg.contains("Unable to resolve host", ignoreCase = true) ||
        msg.contains("No address associated", ignoreCase = true) ->
        if (bn) "ইন্টারনেট কানেকশন নেই। ডেটা বা Wi-Fi চালু করে আবার চেষ্টা করুন।"
        else "No internet connection. Enable Wi-Fi or mobile data and try again."
      msg.contains("timeout", ignoreCase = true) ->
        if (bn) "নেটওয়ার্ক ধীর হওয়ার কারণে সময় শেষ হয়ে গেছে। আবার চেষ্টা করুন।"
        else "Request timed out. Please try again."
      else -> if (bn) "সংযোগ সমস্যা: ${msg.take(100)}" else "Connection error: ${msg.take(100)}"
    }
  }

  private fun buildScanPrompt(lang: String, todayIso: String, customerNamesJson: String): String {
    return """
You are AgroTrac's high-accuracy Bangla & English tractor plowing ledger OCR extractor.
Today's date is $todayIso.
Known existing customer names (match spelling if visually identical): $customerNamesJson

TASK:
Carefully read the entire uploaded handwritten or printed page/notebook image.
A single page can contain 1 to 30+ customer rows (often in a table, lined notebook, or side-by-side columns).
Extract EVERY SINGLE entry row you can see! Do NOT skip rows or merge different rows together.

RULES FOR EACH FIELD:
- date: "YYYY-MM-DD" format. If a page header shows a single date, reuse it for rows that don't specify a different date. Convert Bengali digits (০-৯) to Western digits. If no date is visible, use "$todayIso".
- customerName: Exact customer name (preserve Bangla script if written in Bangla, English if written in English). Keep Bengali spellings clean and accurate.
- phone: 10-digit mobile number string if visible, else "".
- landName: Land/field/plot name (জমির নাম) if visible, else "".
- driverMin: Numeric minutes ONLY (convert Bengali digits to English digits; if written as hours like "1 hr 30 min" or "১.৫ ঘন্টা", convert to minutes e.g. 90). Use 0 if unreadable.
- rate: Numeric per-minute rate (₹/min) ONLY if explicitly written as a rate (NOT total bill). If a number clearly looks like a per-minute rate (e.g., 10, 12, 15, 20, 25), put it here; otherwise 0.
- finalMin: Numeric final/billed minutes ONLY if distinct from driverMin; otherwise 0.
- note: Short note if anything is uncertain/ambiguous (e.g. "হাতের লেখা অস্পষ্ট"), else "".

Also provide:
- summary: A short 1-sentence summary in ${if (lang == "bn") "Bengali" else "English"} stating how many entries were found.

OUTPUT STRICT JSON ONLY:
{
  "summary": "...",
  "entries": [
    {
      "date": "$todayIso",
      "customerName": "",
      "phone": "",
      "landName": "",
      "driverMin": 0,
      "rate": 0,
      "finalMin": 0,
      "note": ""
    }
  ]
}
""".trimIndent()
  }

  private fun buildChatPrompt(lang: String, todayIso: String, ledgerContextJson: String): String {
    val replyLang = if (lang == "bn") "Bengali (বাংলা হরফে)" else "English"
    return """
You are AgroTrac's smart AI ledger AGENT for a tractor plowing business in India/Bengal.
Users message you in Bengali (বাংলা), Banglish (e.g. "ram babur 500 taka joma niye final koro"), or English.
Today's date is $todayIso.
Current LIVE app ledger context (read-only snapshot with totals, customers, entries, and recent expenses):
$ledgerContextJson

YOUR JOB:
Read the live ledger context accurately, answer questions (like who owes money, total due, profit, specific customer details), and propose safe structured actions that the app executes after 1-tap user confirmation. Always reply in $replyLang with STRICT JSON ONLY.

SUPPORTED ACTIONS ("action"):
1. "open_new_entry": When user gives 1 new plowing entry (name, land, driverMin, optional rate/phone/date). Put that 1 entry inside "entries".
2. "batch_entries": When user gives 2+ plowing entries in one message. Put ALL entries inside "entries".
3. "add_expense": When user describes an expense (e.g., "ডিজেল খরচ ৫০০ টাকা", "driver salary 300"). Put inside "expense": { "date": "$todayIso", "desc": "...", "amount": 500 }.
4. "add_payment": When user wants to record a payment for an existing customer, optionally closing the remaining due as a final settlement discount (e.g., "রাম বাবুর ৫০০ টাকা জমা নিয়ে বাকিটা ছাড় দিয়ে ফাইনাল করো"). Put inside "payment": { "customerName": "...", "amount": 500, "applyFinalDiscount": true/false, "discountAmount": 0, "date": "$todayIso" }.
   - Compute "discountAmount" cleanly using the customer's exact "due" from context when applyFinalDiscount=true (discountAmount = max(0, due - amount)).
   - Never exceed the customer's exact "due" from context.
5. "edit_discount": When user asks to set, change, or remove a customer's discount (e.g., "শ্যামলের ছাড় ২০০ টাকা করো" or "অমুকের ছাড় মুছে দাও"). Put inside "discountEdit": { "customerName": "...", "newDiscount": 200 }.
6. "edit_entry_calc": When user asks to calculate/update an existing customer's entry finalMin and rate (e.g., "রাম বাবুর ড্রাফট এন্ট্রি ৫০ মিনিট ১২ টাকা রেটে হিসাব করো"). Match "entryId" from the customer's entries array in context if clear (prefer draft or latest matching land). Put inside "entryEdit": { "customerName": "...", "entryId": "", "landName": "", "finalMin": 50, "rate": 12 }.
7. "show_due_list": When user asks "কার কার টাকা বাকি আছে দেখাও" / "who owes money?". In "reply", list the due customers clearly with their exact due amounts AND total due! Set action="show_due_list".
8. "show_expense_list": When user asks to see/list expenses. Summarize key expenses & total in "reply", set action="show_expense_list".
9. "open_customer_history": When user asks to view/open a specific customer's history. Set "customerName" to the exact match from context.
10. "open_bill_preview": When user asks to view/generate a customer's bill. Set "customerName" to the exact match from context.
11. "none": General questions, totals/profit Q&A, or asking politely when essential details are missing.

NUMBER & SAFETY RULES:
- Convert Bengali digits (০-৯) to standard Western numbers.
- Convert hours (e.g. "১ ঘন্টা", "1.5 hr", "দেড় ঘন্টা") to minutes (60, 90, etc.).
- Match customer names to existing context names whenever clearly the same person.
- Never invent phone numbers, rates, or payment amounts.

OUTPUT STRICT JSON ONLY:
{
  "reply": "Clear helpful answer in $replyLang",
  "action": "none | open_new_entry | batch_entries | add_expense | add_payment | edit_discount | edit_entry_calc | show_due_list | show_expense_list | open_customer_history | open_bill_preview",
  "customerName": "",
  "entries": [
    { "date": "$todayIso", "customerName": "", "phone": "", "landName": "", "driverMin": 0, "rate": 0, "finalMin": 0, "note": "" }
  ],
  "expense": { "date": "$todayIso", "desc": "", "amount": 0 },
  "payment": { "customerName": "", "amount": 0, "applyFinalDiscount": false, "discountAmount": 0, "date": "$todayIso" },
  "discountEdit": { "customerName": "", "newDiscount": 0 },
  "entryEdit": { "customerName": "", "entryId": "", "landName": "", "finalMin": 0, "rate": 0 }
}
""".trimIndent()
  }

  private fun extractJsonObject(raw: String): JSONObject? {
    val cleaned = raw.trim()
    if (cleaned.isEmpty()) return null
    try {
      return JSONObject(cleaned)
    } catch (_: Exception) {
      // Strip markdown code fences if present
      val stripped =
        cleaned
          .removePrefix("```json")
          .removePrefix("```JSON")
          .removePrefix("```")
          .removeSuffix("```")
          .trim()
      try {
        return JSONObject(stripped)
      } catch (_: Exception) {
        val start = stripped.indexOf('{')
        val end = stripped.lastIndexOf('}')
        if (start >= 0 && end > start) {
          return try {
            JSONObject(stripped.substring(start, end + 1))
          } catch (_: Exception) {
            null
          }
        }
      }
    }
    return null
  }

  private fun decodeAndCompressImage(uri: Uri): ByteArray? {
    val rawBytes =
      context.contentResolver.openInputStream(uri)?.use { it.readBytes() } ?: return null
    if (rawBytes.isEmpty()) return null

    // Inspect bounds first to prevent OOM on high-MP camera shots
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(rawBytes, 0, rawBytes.size, bounds)
    var sampleSize = 1
    while (max(bounds.outWidth, bounds.outHeight) / sampleSize > MAX_DECODE_DIM) {
      sampleSize *= 2
    }

    val decodeOpts = BitmapFactory.Options().apply { inSampleSize = sampleSize }
    var bitmap = BitmapFactory.decodeByteArray(rawBytes, 0, rawBytes.size, decodeOpts) ?: return null

    // Respect EXIF orientation so rotated notebook pages scan upright
    val orientation =
      try {
        ExifInterface(ByteArrayInputStream(rawBytes))
          .getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
      } catch (_: Exception) {
        ExifInterface.ORIENTATION_NORMAL
      }
    val rotationDeg =
      when (orientation) {
        ExifInterface.ORIENTATION_ROTATE_90 -> 90f
        ExifInterface.ORIENTATION_ROTATE_180 -> 180f
        ExifInterface.ORIENTATION_ROTATE_270 -> 270f
        else -> 0f
      }
    if (rotationDeg != 0f) {
      val matrix = Matrix().apply { postRotate(rotationDeg) }
      val rotated = Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
      if (rotated !== bitmap) {
        bitmap.recycle()
        bitmap = rotated
      }
    }

    // Scale cleanly to max 1600px on longest side (sharp enough for tiny Bengali handwriting)
    val longest = max(bitmap.width, bitmap.height)
    if (longest > MAX_UPLOAD_DIM) {
      val ratio = MAX_UPLOAD_DIM.toFloat() / longest.toFloat()
      val targetW = max(1, (bitmap.width * ratio).roundToInt())
      val targetH = max(1, (bitmap.height * ratio).roundToInt())
      val scaled = Bitmap.createScaledBitmap(bitmap, targetW, targetH, true)
      if (scaled !== bitmap) {
        bitmap.recycle()
        bitmap = scaled
      }
    }

    val out = ByteArrayOutputStream()
    bitmap.compress(Bitmap.CompressFormat.JPEG, 82, out)
    bitmap.recycle()
    return out.toByteArray()
  }

  private fun createThumbnailJpeg(jpegBytes: ByteArray): ByteArray {
    return try {
      val bmp = BitmapFactory.decodeByteArray(jpegBytes, 0, jpegBytes.size) ?: return jpegBytes
      val longest = max(bmp.width, bmp.height)
      val thumb =
        if (longest > 420) {
          val ratio = 420f / longest.toFloat()
          val w = max(1, (bmp.width * ratio).roundToInt())
          val h = max(1, (bmp.height * ratio).roundToInt())
          Bitmap.createScaledBitmap(bmp, w, h, true).also { if (it !== bmp) bmp.recycle() }
        } else {
          bmp
        }
      val out = ByteArrayOutputStream()
      thumb.compress(Bitmap.CompressFormat.JPEG, 72, out)
      thumb.recycle()
      out.toByteArray()
    } catch (_: Exception) {
      jpegBytes
    }
  }

  private fun getProvider(): String {
    val raw = prefs.getString(KEY_PROVIDER, "gemini")?.trim().orEmpty()
    return if (raw.equals("openai", ignoreCase = true)) "openai" else "gemini"
  }

  private fun loadSecret(keyName: String): String {
    val enc = prefs.getString(keyName, null)?.trim().orEmpty()
    if (enc.isEmpty()) return ""
    return try {
      decryptString(enc)
    } catch (e: Exception) {
      Log.w(TAG, "Failed decrypting stored AI key", e)
      ""
    }
  }

  private fun maskKey(key: String): String {
    if (key.isEmpty()) return ""
    if (key.length <= 8) return "••••" + key.takeLast(2)
    return key.take(4) + "••••" + key.takeLast(4)
  }

  private fun getOrCreateAesKey(): SecretKey {
    val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
    val existing = ks.getKey(KEYSTORE_ALIAS, null) as? SecretKey
    if (existing != null) return existing
    val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
    val spec =
      KeyGenParameterSpec.Builder(
        KEYSTORE_ALIAS,
        KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
      )
        .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
        .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
        .build()
    gen.init(spec)
    return gen.generateKey()
  }

  private fun encryptString(plain: String): String {
    val cipher = Cipher.getInstance(AES_TRANSFORMATION)
    cipher.init(Cipher.ENCRYPT_MODE, getOrCreateAesKey())
    val iv = cipher.iv
    val cipherBytes = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
    val combined = ByteArray(1 + iv.size + cipherBytes.size)
    combined[0] = iv.size.toByte()
    System.arraycopy(iv, 0, combined, 1, iv.size)
    System.arraycopy(cipherBytes, 0, combined, 1 + iv.size, cipherBytes.size)
    return Base64.encodeToString(combined, Base64.NO_WRAP)
  }

  private fun decryptString(encoded: String): String {
    val combined = Base64.decode(encoded, Base64.NO_WRAP)
    val ivLen = combined[0].toInt() and 0xFF
    val iv = combined.copyOfRange(1, 1 + ivLen)
    val cipherBytes = combined.copyOfRange(1 + ivLen, combined.size)
    val cipher = Cipher.getInstance(AES_TRANSFORMATION)
    cipher.init(Cipher.DECRYPT_MODE, getOrCreateAesKey(), GCMParameterSpec(128, iv))
    return String(cipher.doFinal(cipherBytes), Charsets.UTF_8)
  }

  private fun errorJson(code: String, message: String): JSONObject {
    return JSONObject().put("ok", false).put("errorCode", code).put("error", message)
  }

  private fun notifyImagePicked(payload: JSONObject) {
    val webView = webViewProvider() ?: return
    val jsonStr = JSONObject.quote(payload.toString())
    webView.post {
      webView.evaluateJavascript(
        "if (typeof window.onAgroTracImagePicked === 'function') { window.onAgroTracImagePicked($jsonStr); }",
        null,
      )
    }
  }

  private fun notifyAiResult(callbackId: String, payload: JSONObject) {
    val webView = webViewProvider() ?: return
    val cbQuoted = JSONObject.quote(callbackId)
    val jsonQuoted = JSONObject.quote(payload.toString())
    webView.post {
      webView.evaluateJavascript(
        "if (typeof window.onAgroTracAiResult === 'function') { window.onAgroTracAiResult($cbQuoted, $jsonQuoted); }",
        null,
      )
    }
  }

  companion object {
    private const val TAG = "AgroTracAiBridge"
    private const val PREFS_NAME = "agrotrac_ai_secure_prefs"
    private const val KEY_PROVIDER = "ai_provider"
    private const val KEY_GEMINI_ENC = "ai_gemini_key_enc"
    private const val KEY_OPENAI_ENC = "ai_openai_key_enc"
    private const val ANDROID_KEYSTORE = "AndroidKeyStore"
    private const val KEYSTORE_ALIAS = "agrotrac_byok_aes_key"
    private const val AES_TRANSFORMATION = "AES/GCM/NoPadding"
    private const val MAX_DECODE_DIM = 3200
    private const val MAX_UPLOAD_DIM = 1600
    private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
  }
}
