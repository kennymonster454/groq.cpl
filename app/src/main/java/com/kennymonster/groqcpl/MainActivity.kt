package com.kennymonster.groqcpl

import android.app.Activity
import android.os.Bundle
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import fi.iki.elonen.NanoHTTPD
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.nio.charset.StandardCharsets
import java.util.concurrent.Executors

class MainActivity : Activity() {
    private lateinit var web: WebView
    private lateinit var server: LocalApiServer
    private val io = Executors.newCachedThreadPool()
    private val prefs by lazy { getSharedPreferences("groqcpl", MODE_PRIVATE) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        web = WebView(this).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            webChromeClient = WebChromeClient()
            webViewClient = WebViewClient()
            addJavascriptInterface(AppBridge(), "GroqCpl")
        }
        setContentView(web)
        server = LocalApiServer()
        server.start(NanoHTTPD.SOCKET_READ_TIMEOUT, false)
        web.loadUrl("http://127.0.0.1:10000/")
    }

    override fun onDestroy() {
        if (::server.isInitialized) server.stop()
        io.shutdownNow()
        web.destroy()
        super.onDestroy()
    }

    private inner class AppBridge {
        @JavascriptInterface fun getConfig(): String =
            JSONObject().put("endpoint", prefs.getString("endpoint", "") ?: "")
                .put("model", prefs.getString("model", "") ?: "").toString()

        @JavascriptInterface fun saveConfig(endpoint: String, apiKey: String, model: String) {
            prefs.edit().putString("endpoint", endpoint.trim())
                .putString("apiKey", apiKey.trim()).putString("model", model.trim()).apply()
        }

        @JavascriptInterface fun chat(id: String, message: String) {
            io.execute {
                val result = try {
                    val endpoint = prefs.getString("endpoint", "")?.trim().orEmpty()
                    val key = prefs.getString("apiKey", "")?.trim().orEmpty()
                    val model = prefs.getString("model", "")?.trim().orEmpty()
                    require(endpoint.isNotBlank()) { "Set the AI Cloud endpoint in Settings first." }
                    require(model.isNotBlank()) { "Set the model name in Settings first." }
                    val target = endpoint.trimEnd('/') + "/chat/completions"
                    val body = JSONObject()
                        .put("model", model)
                        .put("messages", JSONArray().put(JSONObject().put("role", "user").put("content", message)))
                    val conn = (URL(target).openConnection() as HttpURLConnection).apply {
                        requestMethod = "POST"
                        connectTimeout = 20000
                        readTimeout = 60000
                        doOutput = true
                        setRequestProperty("Content-Type", "application/json")
                        if (key.isNotEmpty()) setRequestProperty("Authorization", "Bearer $key")
                    }
                    conn.outputStream.use { it.write(body.toString().toByteArray(StandardCharsets.UTF_8)) }
                    val stream = if (conn.responseCode in 200..299) conn.inputStream else conn.errorStream
                    val raw = stream.bufferedReader().use { it.readText() }
                    if (conn.responseCode !in 200..299) error("AI Cloud HTTP ${conn.responseCode}: $raw")
                    val json = JSONObject(raw)
                    json.getJSONArray("choices").getJSONObject(0)
                        .getJSONObject("message").optString("content", "No response text.")
                } catch (e: Exception) {
                    "Error: ${e.message ?: "Request failed"}"
                }
                val safe = JSONObject.quote(result)
                runOnUiThread { web.evaluateJavascript("window.receiveReply(${JSONObject.quote(id)}, $safe)", null) }
            }
        }
    }

    private inner class LocalApiServer : NanoHTTPD("127.0.0.1", 10000) {
        override fun serve(session: IHTTPSession): Response {
            // The Android app is only the shell. The chat UI is served as a localhost website.
            if (session.method == Method.GET && (session.uri == "/" || session.uri == "/index.html")) {
                val html = assets.open("index.html").bufferedReader(Charsets.UTF_8).use { it.readText() }
                return newFixedLengthResponse(Response.Status.OK, "text/html; charset=utf-8", html).apply {
                    addHeader("Cache-Control", "no-store")
                }
            }
            if (session.method == Method.OPTIONS) {
                return newFixedLengthResponse(Response.Status.OK, "text/plain", "").apply { addCorsHeaders(this) }
            }
            if (session.uri == "/health") {
                return json(Response.Status.OK, JSONObject().put("ok", true).put("service", "Groq.cpl"))
            }
            if (session.uri == "/v1/models") {
                val model = prefs.getString("model", "") ?: ""
                return json(Response.Status.OK, JSONObject().put("data", JSONArray().put(JSONObject().put("id", model))))
            }
            if (session.uri != "/v1/chat/completions" || session.method != Method.POST) {
                return json(Response.Status.NOT_FOUND, JSONObject().put("error", "Not found"))
            }
            return try {
                val files = HashMap<String, String>()
                session.parseBody(files)
                val request = JSONObject(files["postData"] ?: "{}")
                val message = request.getJSONArray("messages").let { messages ->
                    (0 until messages.length()).joinToString("\n") { i ->
                        val item = messages.getJSONObject(i)
                        "${item.optString("role")}: ${item.optString("content")}"
                    }
                }
                val endpoint = prefs.getString("endpoint", "")?.trim().orEmpty()
                val key = prefs.getString("apiKey", "")?.trim().orEmpty()
                val model = request.optString("model", prefs.getString("model", "") ?: "")
                require(endpoint.isNotBlank() && model.isNotBlank()) { "Configure AI Cloud endpoint and model in the app." }
                val payload = JSONObject().put("model", model)
                    .put("messages", JSONArray().put(JSONObject().put("role", "user").put("content", message)))
                val conn = (URL(endpoint.trimEnd('/') + "/chat/completions").openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"; connectTimeout = 20000; readTimeout = 60000; doOutput = true
                    setRequestProperty("Content-Type", "application/json")
                    if (key.isNotEmpty()) setRequestProperty("Authorization", "Bearer $key")
                }
                conn.outputStream.use { it.write(payload.toString().toByteArray(StandardCharsets.UTF_8)) }
                val stream = if (conn.responseCode in 200..299) conn.inputStream else conn.errorStream
                val raw = stream.bufferedReader().use { it.readText() }
                if (conn.responseCode !in 200..299) json(Response.Status.INTERNAL_ERROR, JSONObject().put("error", raw))
                else json(Response.Status.OK, JSONObject(raw))
            } catch (e: Exception) {
                json(Response.Status.BAD_REQUEST, JSONObject().put("error", e.message ?: "Request failed"))
            }
        }

        private fun json(status: Response.Status, value: JSONObject) =
            newFixedLengthResponse(status, "application/json; charset=utf-8", value.toString()).apply { addCorsHeaders(this) }

        private fun addCorsHeaders(response: Response) {
            response.addHeader("Access-Control-Allow-Origin", "*")
            response.addHeader("Access-Control-Allow-Headers", "Content-Type, Authorization")
            response.addHeader("Access-Control-Allow-Methods", "GET, POST, OPTIONS")
        }
    }
}
