package com.nos486.smsbridge

import android.annotation.SuppressLint
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.IOException
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.X509TrustManager

sealed class SendResult {
    object Ok : SendResult()
    /** Network problem / server down / 5xx / 429 — keep the message and try again later. */
    data class Retry(val reason: String) : SendResult()
    /** The server rejected the payload itself; retrying the same body will never succeed. */
    data class Reject(val reason: String) : SendResult()
}

object ApiClient {
    private val JSON = "application/json; charset=utf-8".toMediaType()
    private val WHITESPACE = Regex("\\s+")

    private val secureClient: OkHttpClient by lazy { baseBuilder().build() }

    private val insecureClient: OkHttpClient by lazy {
        @SuppressLint("CustomX509TrustManager", "TrustAllX509TrustManager")
        val trustAll = object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) = Unit
            override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) = Unit
            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        }
        val ssl = SSLContext.getInstance("TLS").apply { init(null, arrayOf(trustAll), SecureRandom()) }
        baseBuilder()
            .sslSocketFactory(ssl.socketFactory, trustAll)
            .hostnameVerifier { _, _ -> true }
            .build()
    }

    private val pool = okhttp3.ConnectionPool(8, 5, TimeUnit.MINUTES)

    private fun baseBuilder() = OkHttpClient.Builder()
        .connectionPool(pool)
        .connectTimeout(20, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .callTimeout(60, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .followRedirects(true)

    fun formatTimestamp(millis: Long): String =
        // UTC, e.g. 2026-10-05T09:04:56.789Z
        SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US)
            .apply { timeZone = TimeZone.getTimeZone("UTC") }
            .format(Date(millis))

    fun buildPayload(prefs: Prefs, sms: SmsRecord): JSONObject = JSONObject().apply {
        put("id", sms.id)
        put("sender", sms.sender)
        put("message", sms.body)
        put("received_at", formatTimestamp(sms.receivedAt))
        put("sim_slot", sms.simSlot ?: JSONObject.NULL)
        put("device_id", prefs.deviceId)
        put("device_name", prefs.deviceName)
    }

    fun send(prefs: Prefs, sms: SmsRecord): SendResult {
        val url = prefs.serverUrl
        if (!prefs.isConfigured) return SendResult.Retry("Server URL is not configured")

        val request = try {
            Request.Builder()
                .url(url)
                .post(buildPayload(prefs, sms).toString().toRequestBody(JSON))
                .header("Accept", "application/json, */*")
                .header("User-Agent", "SmsBridge/${BuildConfig.VERSION_NAME} (Android)")
                // The message id never changes between retries, so the server can dedupe safely.
                .header("Idempotency-Key", sms.id)
                .apply { if (prefs.token.isNotEmpty()) header("Authorization", "Bearer ${prefs.token}") }
                .build()
        } catch (e: IllegalArgumentException) {
            return SendResult.Retry("Invalid server URL: ${e.message}")
        }

        val client = if (prefs.allowInsecureTls) insecureClient else secureClient
        return try {
            client.newCall(request).execute().use { resp ->
                val code = resp.code
                // Duplicate idempotency key (409) => the server already has this message.
                // Success bodies are never read: OkHttp drains/reuses the connection on close.
                if (resp.isSuccessful || code == 409) return@use SendResult.Ok
                val snippet = runCatching { resp.peekBody(300).string() }.getOrDefault("")
                    .replace(WHITESPACE, " ").trim()
                when (code) {
                    400, 413, 415, 422 -> SendResult.Reject("HTTP $code $snippet".trim())
                    // 401/403/404/408/429/5xx etc: likely config/token/server issue that can be fixed — keep retrying.
                    else -> SendResult.Retry("HTTP $code $snippet".trim())
                }
            }
        } catch (e: IOException) {
            SendResult.Retry("${e.javaClass.simpleName}: ${e.message ?: "network error"}")
        } catch (e: Exception) {
            SendResult.Retry("${e.javaClass.simpleName}: ${e.message}")
        }
    }
}
