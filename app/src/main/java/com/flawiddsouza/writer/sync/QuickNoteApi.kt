package com.flawiddsouza.writer.sync

import androidx.annotation.VisibleForTesting
import com.flawiddsouza.writer.BuildConfig
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit

// A request the server answered with an error. `message` is the server's own text, which Quick
// Note writes for people ("Invalid email or password").
class ApiException(val status: Int, message: String) : Exception(message)

// The Quick Note API, the same server the Quick Note web app uses.
object QuickNoteApi {
    // The device tests' runner points it at an address nothing answers before the app starts, so
    // no test reaches a real server.
    @Volatile
    var apiUrl: String = BuildConfig.QUICK_NOTE_API_URL
        @VisibleForTesting set
    val websocketUrl: String get() = apiUrl.replaceFirst("http", "ws")

    // a first pull can carry a whole library, and a slow phone network takes a while with it
    val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .writeTimeout(60, TimeUnit.SECONDS)
        .pingInterval(25, TimeUnit.SECONDS)
        .build()

    private val json = "application/json".toMediaType()

    fun post(path: String, body: JSONObject, token: String? = null): Any = send(path, token) {
        post(body.toString().toRequestBody(json))
    }

    fun get(path: String, token: String): Any = send(path, token) { get() }

    // a JSONObject when the server answers with JSON, the text otherwise
    private fun send(path: String, token: String?, method: Request.Builder.() -> Request.Builder): Any {
        val request = Request.Builder().url(apiUrl + path).method()
            .apply { if (token != null) header("Authorization", "Bearer $token") }
            .build()
        val response = try {
            client.newCall(request).execute()
        } catch (e: IOException) {
            throw IOException("Unable to reach server", e)
        }
        response.use {
            val text = it.body?.string() ?: ""
            if (!it.isSuccessful) {
                throw ApiException(it.code, text)
            }
            return if (it.header("Content-Type")?.contains("json") == true) JSONObject(text) else text
        }
    }
}
