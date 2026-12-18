package com.kenny.monster.groqcpl

import android.app.Activity
import android.os.Bundle
import android.view.View
import android.widget.FrameLayout
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import fi.iki.elonen.NanoHTTPD
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class MainActivity : Activity() {
    private lateinit var web: WebView
    private lateinit var privateBrowser: WebView
    private lateinit var server: LocalApiServer
    private val io = Executors.newCachedThreadPool()
    private val browserLock = Any()
    private val prefs by lazy { getSharedPreferences("groqcpl", MODE_PRIVATE) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = FrameLayout(this)
        web = WebView(this).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            webChromeClient = WebChromeClient()
            webViewClient = WebViewClient()
            addJavascriptInterface(AppBridge(), "GroqCpl")
        }
        privateBrowser = WebView(this).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            webChromeClient = WebChromeClient()
            webViewClient = WebViewClient()
            alpha = 0f
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        root.addView(web, FrameLayout.LayoutParams(-1, -1))
        // This attached, invisible WebView is Groq.cpl's private browsing tool.
        privateBrowser.translationX = -2000f
        root.addView(privateBrowser, FrameLayout.LayoutParams(
            (resources.displayMetrics.density * 360).toInt(),
            (resources.displayMetrics.density * 640).toInt()
        ))
        setContentView(root)
        server = LocalApiServer()
        server.start(NanoHTTPD.SOCKET_READ_TIMEOUT, false)
        web.loadUrl("file:///android_asset/index.html")
    }

    override fun onDestroy() {
        if (::server.isInitialized) server.stop()
        io.shutdownNow()
        if (::web.isInitialized) web.destroy()
        if (::privateBrowser.isInitialized) privateBrowser.destroy()
        super.onDestroy()
    }

    private inner class AppBridge {
        @JavascriptInterface fun getConnectionStatus(): String {
            return try {
                val conn = (URL("http://127.0.0.1:8766/status").openConnection() as HttpURLConnection).apply {
                    connectTimeout = 1200
                    readTimeout = 1200
                    requestMethod = "GET"
                }
                val raw = conn.inputStream.bufferedReader().use { it.readText() }
                conn.disconnect()
                val status = JSONObject(raw)
                val hooked = status.optBoolean("active") &&
                    status.optString("mode") == "Groq.cpl" &&
                    status.optBoolean("groqCplConnected")
                JSONObject().put("hookedUp", hooked).put(
                    "message", if (hooked) "Hooked up to AI Cloud · private browser ready" else "Not hooked up to AI Cloud"
                ).toString()
            } catch (e: Exception) {
                JSONObject().put("hookedUp", false).put("message", "AI Cloud not connected").toString()
            }
        }
    }

    private fun browseWithPrivateWebView(target: String): String = synchronized(browserLock) {
        val parsed = URL(target)
        require(parsed.protocol == "https" || parsed.protocol == "http") { "Only web pages (HTTP/HTTPS) can be opened." }
        val host = parsed.host.lowercase()
        require(host.isNotBlank() && host != "localhost" && !host.endsWith(".local") &&
            !host.startsWith("127.") && !host.startsWith("10.") && !host.startsWith("192.168.") &&
            !host.startsWith("169.254.") && !host.startsWith("0.")) {
            "Private or local network addresses are not available to the browsing tool."
        }
        val latch = CountDownLatch(1)
        val result = AtomicReference("The page did not finish loading.")
        runOnUiThread {
            privateBrowser.webViewClient = object : WebViewClient() {
                override fun onPageFinished(view: WebView, url: String) {
                    view.evaluateJavascript(
                        "(function(){return JSON.stringify({title:document.title||'',url:location.href,text:(document.body&&document.body.innerText)||''})})()"
                    ) { raw ->
                        try {
                            val decoded = JSONArray("[$raw]").getString(0)
                            val page = JSONObject(decoded)
                            val text = page.optString("text").take(16000)
                            result.set("Title: ${page.optString("title")}\nURL: ${page.optString("url")}\n\n$text")
                        } catch (e: Exception) {
                            result.set("Page loaded, but its text could not be read: ${e.message}")
                        } finally {
                            latch.countDown()
                        }
                    }
                }
            }
            privateBrowser.loadUrl(target)
        }
        if (!latch.await(35, TimeUnit.SECONDS)) "Browser timed out while loading the page." else result.get()
    }

    private inner class LocalApiServer : NanoHTTPD("127.0.0.1", 10000) {
        override fun serve(session: IHTTPSession): Response {
            if (session.method == Method.OPTIONS) {
                return newFixedLengthResponse(Response.Status.OK, "text/plain", "").apply { addCorsHeaders(this) }
            }
            if (session.uri == "/health") {
                return json(Response.Status.OK, JSONObject().put("ok", true).put("service", "Groq.cpl").put("privateBrowser", true))
            }
            if (session.uri == "/tools/list" && session.method == Method.GET) {
                val schema = JSONObject()
                    .put("type", "object")
                    .put("properties", JSONObject()
                        .put("query", JSONObject().put("type", "string").put("description", "Search the web for a topic or question."))
                        .put("url", JSONObject().put("type", "string").put("description", "Open a specific public HTTP or HTTPS page.")))
                    .put("required", JSONArray())
                val tool = JSONObject()
                    .put("name", "groqcpl_browse")
                    .put("description", "Use Groq.cpl's private in-app WebView to search the web or read a public web page. Provide either query or url.")
                    .put("inputSchema", schema)
                return json(Response.Status.OK, JSONObject().put("tools", JSONArray().put(tool)))
            }
            if (session.uri == "/tools/call" && session.method == Method.POST) {
                return try {
                    val files = HashMap<String, String>()
                    session.parseBody(files)
                    val request = JSONObject(files["postData"] ?: "{}")
                    val name = request.optString("name")
                    require(name == "groqcpl_browse") { "Unknown Groq.cpl tool: $name" }
                    val args = request.optJSONObject("arguments") ?: JSONObject()
                    val explicitUrl = args.optString("url").trim()
                    val query = args.optString("query").trim()
                    val target = if (explicitUrl.isNotEmpty()) explicitUrl else {
                        require(query.isNotEmpty()) { "Provide a search query or URL." }
                        "https://www.google.com/search?q=" + URLEncoder.encode(query, "UTF-8")
                    }
                    val pageText = browseWithPrivateWebView(target)
                    json(Response.Status.OK, JSONObject().put("content", JSONArray().put(
                        JSONObject().put("type", "text").put("text", pageText)
                    )))
                } catch (e: Exception) {
                    json(Response.Status.BAD_REQUEST, JSONObject().put("error", e.message ?: "Browser tool failed"))
                }
            }
            if (session.uri == "/v1/models") {
                return json(Response.Status.OK, JSONObject().put("data", JSONArray()))
            }
            return json(Response.Status.NOT_FOUND, JSONObject().put("error", "Not found"))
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
