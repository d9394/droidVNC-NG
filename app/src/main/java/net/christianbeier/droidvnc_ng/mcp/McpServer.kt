/*
 * DroidVNC-NG MCP server: exposes device control as Model Context Protocol tools
 * so AI agents can remotely operate the device.
 *
 * Copyright (C) 2026 d9394
 *
 * You can redistribute and/or modify this program under the terms of the
 * GNU General Public License version 2 as published by the Free Software
 * Foundation.
 *
 * This program is distributed in the hope that it will be useful, but
 * WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the GNU General
 * Public License for more details.
 *
 * You should have received a copy of the GNU General Public License along
 * with this program; if not, write to the Free Software Foundation, Inc.,
 * 59 Temple Place Suite 330, Boston, MA 02111-1307, USA.
 */

package net.christianbeier.droidvnc_ng.mcp

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.os.Build
import android.util.Base64
import android.util.Log
import androidx.preference.PreferenceManager
import net.christianbeier.droidvnc_ng.BuildConfig
import net.christianbeier.droidvnc_ng.Constants
import net.christianbeier.droidvnc_ng.InputService
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Minimal MCP (Model Context Protocol) server: JSON-RPC 2.0 over a stateless
 * Streamable HTTP endpoint at POST /mcp on its own TCP port. Implements
 * initialize / ping / tools/list / tools/call, which is all mainstream MCP
 * clients (Claude Desktop, Codex, agents using the MCP SDKs) need.
 *
 * Tools map onto the existing capture and accessibility machinery:
 * screenshot, get_ui_tree, find_element, click, long_press, swipe,
 * drag_and_drop, type_text, press_key.
 *
 * Optional access control: if an MCP token is configured, requests must carry
 * it as "Authorization: Bearer <token>" or "X-MCP-Token: <token>".
 */
object McpServer {

    private const val TAG = "McpServer"
    const val DEFAULT_PORT = 8377
    private const val MCP_PROTOCOL_VERSION = "2025-03-26"

    @Volatile
    private var running = false
    private var serverSocket: ServerSocket? = null
    private val pool = Executors.newFixedThreadPool(3)

    /**
     * Starts the server if the user enabled it and the configured port is
     * usable. No-op when already running, so MainService can call this from
     * every onCreate().
     */
    @JvmStatic
    fun start(context: Context) {
        if (running) return

        val prefs = PreferenceManager.getDefaultSharedPreferences(context.applicationContext)
        if (!prefs.getBoolean(Constants.PREFS_KEY_SETTINGS_MCP_ENABLED, false)) {
            Log.i(TAG, "not enabled in settings, not starting")
            return
        }
        val port = prefs.getInt(Constants.PREFS_KEY_SETTINGS_MCP_PORT, DEFAULT_PORT)
        if (port <= 0 || port > 65535) {
            Log.e(TAG, "invalid port $port, not starting")
            return
        }

        try {
            serverSocket = ServerSocket()
            serverSocket!!.reuseAddress = true
            serverSocket!!.bind(InetSocketAddress(port))
        } catch (e: Exception) {
            Log.e(TAG, "could not bind port $port: $e")
            serverSocket = null
            return
        }

        appContext = context.applicationContext
        running = true
        Thread {
            Log.i(TAG, "listening on port $port")
            while (running) {
                try {
                    val client = serverSocket?.accept() ?: break
                    pool.execute { handleConnection(client) }
                } catch (e: Exception) {
                    if (running) Log.e(TAG, "accept failed: $e")
                }
            }
            Log.i(TAG, "accept loop ended")
        }.also { it.name = "McpServer"; it.start() }
    }

    @JvmStatic
    fun stop() {
        running = false
        try {
            serverSocket?.close()
        } catch (ignored: Exception) {
        }
        serverSocket = null
    }

    @JvmStatic
    fun isRunning(): Boolean = running

    /*
        HTTP handling
     */

    @SuppressLint("DefaultLocale")
    private fun handleConnection(client: Socket) {
        try {
            client.soTimeout = 15000
            client.use { sock ->
                val input = BufferedInputStream(sock.getInputStream())
                val output = sock.getOutputStream()

                // read request line + headers
                val head = StringBuilder()
                var b: Int
                var headBytes = 0
                while (headBytes < 65536) {
                    b = input.read()
                    if (b < 0) return
                    headBytes++
                    head.append(b.toChar())
                    if (head.length >= 4 && head.substring(head.length - 4) == "\r\n\r\n") break
                }
                val lines = head.toString().trim().split("\r\n")
                if (lines.isEmpty()) return
                val parts = lines[0].split(" ")
                if (parts.size < 2) return
                val method = parts[0].uppercase()
                val path = parts[1]
                val headers = HashMap<String, String>()
                for (i in 1 until lines.size) {
                    val idx = lines[i].indexOf(':')
                    if (idx > 0) headers[lines[i].substring(0, idx).trim().lowercase()] =
                        lines[i].substring(idx + 1).trim()
                }

                val contentLength = headers["content-length"]?.toIntOrNull()?.coerceAtMost(4 * 1024 * 1024) ?: 0
                val body = if (contentLength > 0) {
                    val buf = ByteArray(contentLength)
                    var read = 0
                    while (read < contentLength) {
                        val n = input.read(buf, read, contentLength - read)
                        if (n < 0) break
                        read += n
                    }
                    String(buf, 0, read, Charsets.UTF_8)
                } else ""

                when {
                    path != "/mcp" ->
                        respond(output, 404, "Not Found", null, null)
                    method != "POST" ->
                        // stateless server: no GET SSE stream, no DELETE session end
                        respond(output, 405, "Method Not Allowed", null, null)
                    !checkAccess(headers) ->
                        respond(output, 401, "Unauthorized", null, null)
                    else -> {
                        val (status, payload, sessionHeader) = handleRpc(body)
                        respond(output, status, "OK", payload, sessionHeader)
                    }
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "connection failed: $e")
        }
    }

    private fun respond(
        output: java.io.OutputStream,
        status: Int,
        reason: String,
        payload: String?,
        sessionHeader: String?
    ) {
        val body = payload?.toByteArray(Charsets.UTF_8) ?: ByteArray(0)
        val head = buildString {
            append("HTTP/1.1 ").append(status).append(' ').append(reason).append("\r\n")
            if (payload != null) append("Content-Type: application/json\r\n")
            if (sessionHeader != null) append("Mcp-Session-Id: ").append(sessionHeader).append("\r\n")
            append("Content-Length: ").append(body.size).append("\r\n")
            append("Connection: close\r\n\r\n")
        }
        output.write(head.toByteArray(Charsets.ISO_8859_1))
        output.write(body)
        output.flush()
    }

    /**
     * Enforces the optional token: empty token pref = open access (local
     * network), non-empty = Bearer token or X-MCP-Token header required.
     */
    private fun checkAccess(headers: Map<String, String>): Boolean {
        val prefs = PreferenceManager.getDefaultSharedPreferences(
            appContext ?: return false
        )
        val expected = prefs.getString(Constants.PREFS_KEY_SETTINGS_MCP_TOKEN, "") ?: ""
        if (expected.isEmpty()) return true
        val auth = headers["authorization"] ?: ""
        val bearer = if (auth.length > 7 && auth.substring(0, 7).equals("Bearer ", true))
            auth.substring(7).trim() else null
        val given = bearer ?: headers["x-mcp-token"]
        return given == expected
    }

    // set when start() runs; kept for per-request pref reads
    private var appContext: Context? = null

    /*
        JSON-RPC / MCP handling
     */

    private data class RpcResult(val status: Int, val payload: String?, val sessionHeader: String?)

    private fun handleRpc(body: String): RpcResult {
        return try {
            val request = JSONObject(body)
            val hasId = request.has("id") && !request.isNull("id")
            if (!hasId) {
                // notification, e.g. "notifications/initialized": acknowledge
                return RpcResult(202, null, null)
            }
            val method = request.optString("method", "")
            val params = request.optJSONObject("params")
            val result = when (method) {
                "initialize" -> JSONObject().apply {
                    put("protocolVersion", params?.optString("protocolVersion")?.takeIf { it.isNotEmpty() } ?: MCP_PROTOCOL_VERSION)
                    put("capabilities", JSONObject().put("tools", JSONObject().put("listChanged", false)))
                    put("serverInfo", JSONObject()
                        .put("name", "droidvnc-ng")
                        .put("version", BuildConfig.VERSION_NAME))
                    put(
                        "instructions",
                        "Remote-control this Android device. Usual flow: get_ui_tree or find_element " +
                                "to locate controls, click/drag_and_drop/swipe to interact, screenshot to see the result. " +
                                "Coordinates are absolute screen pixels."
                    )
                }
                "ping" -> JSONObject()
                "tools/list" -> JSONObject().put("tools", toolDefinitions())
                "tools/call" -> callTool(params)
                else -> return jsonRpcError(32601, "Method not found: $method", request)
            }
            RpcResult(200, JSONObject().put("jsonrpc", "2.0").put("id", request.get("id")).put("result", result).toString(), null)
        } catch (e: Exception) {
            Log.e(TAG, "RPC handling failed: $e")
            RpcResult(400, JSONObject()
                .put("jsonrpc", "2.0")
                .put("id", null)
                .put("error", JSONObject().put("code", -32700).put("message", "Parse error: ${e.message}"))
                .toString(), null)
        }
    }

    private fun jsonRpcError(code: Int, message: String, req: JSONObject): RpcResult {
        val resp = JSONObject().put("jsonrpc", "2.0")
        if (req.has("id") && !req.isNull("id")) resp.put("id", req.get("id"))
        return RpcResult(200, resp.put("error", JSONObject().put("code", code).put("message", message)).toString(), null)
    }

    /*
        Tool definitions
     */

    private fun schema(props: Map<String, String>, required: List<String> = emptyList()): JSONObject =
        JSONObject()
            .put("type", "object")
            .put("properties", JSONObject().apply { props.forEach { (k, v) -> put(k, JSONObject().put("type", v)) } })
            .put("required", JSONArray(required))

    private fun toolDefinitions(): JSONArray {
        val tools = JSONArray()
        fun add(name: String, description: String, props: Map<String, String>, required: List<String> = emptyList()) {
            tools.put(JSONObject()
                .put("name", name)
                .put("description", description)
                .put("inputSchema", schema(props, required)))
        }

        add("screenshot",
            "Take a screenshot of the screen and return it as a JPEG image.",
            mapOf("max_width" to "integer"))
        add("get_ui_tree",
            "Dump the accessibility node tree of the current screen as JSON: text, view ids, classes, bounds and flags per node. Use this to find out what is on screen.",
            mapOf("max_depth" to "integer", "max_children" to "integer"))
        add("find_element",
            "Find UI controls by text, content description, view id or class name. Returns matching elements with their bounds and center coordinates. All criteria are optional; more than one is combined with AND.",
            mapOf(
                "text" to "string",
                "content_desc" to "string",
                "view_id" to "string",
                "class_name" to "string",
                "clickable_only" to "boolean",
                "index" to "integer"))
        add("click",
            "Tap at the given screen coordinates.",
            mapOf("x" to "integer", "y" to "integer"),
            listOf("x", "y"))
        add("long_press",
            "Press and hold at the given screen coordinates.",
            mapOf("x" to "integer", "y" to "integer", "duration_ms" to "integer"),
            listOf("x", "y"))
        add("swipe",
            "Swipe/scroll from one point to another.",
            mapOf("x1" to "integer", "y1" to "integer", "x2" to "integer", "y2" to "integer", "duration_ms" to "integer"),
            listOf("x1", "y1", "x2", "y2"))
        add("drag_and_drop",
            "Drag from one point to another: press, hold, move, release. Use for moving list items, sliders etc.",
            mapOf("x1" to "integer", "y1" to "integer", "x2" to "integer", "y2" to "integer", "hold_ms" to "integer", "duration_ms" to "integer"),
            listOf("x1", "y1", "x2", "y2"))
        add("type_text",
            "Type text into the currently focused editable text field.",
            mapOf("text" to "string"),
            listOf("text"))
        add("press_key",
            "Press a special key: home, back, recents, notifications, power_dialog, volume_up, volume_down.",
            mapOf("key" to "string"),
            listOf("key"))
        return tools
    }

    /*
        Tool execution
     */

    private fun textResult(text: String, isError: Boolean = false): JSONObject =
        JSONObject()
            .put("content", JSONArray().put(JSONObject().put("type", "text").put("text", text)))
            .put("isError", isError)

    private fun callTool(params: JSONObject?): JSONObject {
        val name = params?.optString("name") ?: ""
        val args = params?.optJSONObject("arguments") ?: JSONObject()
        return try {
            when (name) {
                "screenshot" -> toolScreenshot(args)
                "get_ui_tree" -> textResult(
                    InputService.mcpGetUiTree(
                        args.optInt("max_depth", 30).coerceIn(1, 60),
                        args.optInt("max_children", 60).coerceIn(1, 500)))
                "find_element" -> textResult(
                    InputService.mcpFindElement(
                        args.optString("text", ""),
                        args.optString("content_desc", ""),
                        args.optString("view_id", ""),
                        args.optString("class_name", ""),
                        args.optBoolean("clickable_only", false),
                        args.optInt("index", -1)))
                "click" -> {
                    InputService.mcpTap(args.getInt("x"), args.getInt("y"), 60)
                    textResult("tapped (${args.getInt("x")}, ${args.getInt("y")})")
                }
                "long_press" -> {
                    InputService.mcpTap(
                        args.getInt("x"), args.getInt("y"),
                        args.optInt("duration_ms", 800).coerceIn(100, 10000))
                    textResult("long-pressed (${args.getInt("x")}, ${args.getInt("y")})")
                }
                "swipe" -> {
                    InputService.mcpSwipe(
                        args.getInt("x1"), args.getInt("y1"), args.getInt("x2"), args.getInt("y2"),
                        args.optInt("duration_ms", 300).coerceIn(50, 10000))
                    textResult("swiped (${args.getInt("x1")},${args.getInt("y1")}) -> (${args.getInt("x2")},${args.getInt("y2")})")
                }
                "drag_and_drop" -> {
                    InputService.mcpDragAndDrop(
                        args.getInt("x1"), args.getInt("y1"), args.getInt("x2"), args.getInt("y2"),
                        args.optInt("hold_ms", 600).coerceIn(100, 5000),
                        args.optInt("duration_ms", 600).coerceIn(50, 10000))
                    textResult("dragged (${args.getInt("x1")},${args.getInt("y1")}) -> (${args.getInt("x2")},${args.getInt("y2")})")
                }
                "type_text" -> {
                    val text = args.getString("text")
                    if (InputService.mcpTypeText(text)) textResult("typed \"$text\"")
                    else textResult("no editable text field is focused; tap one first", isError = true)
                }
                "press_key" -> {
                    val key = args.getString("key")
                    InputService.mcpPressKey(key)?.let { textResult(it) }
                        ?: textResult("unknown key \"$key\"", isError = true)
                }
                else -> textResult("unknown tool \"$name\"", isError = true)
            }
        } catch (e: Exception) {
            Log.e(TAG, "tool $name failed: $e")
            textResult("tool $name failed: ${e.message}", isError = true)
        }
    }

    /**
     * One-shot accessibility screenshot (Android 11+), downscaled, JPEG-encoded
     * and returned as MCP image content. Retries once because the
     * accessibility screenshot API is rate-limited and may report
     * ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT.
     */
    private fun toolScreenshot(args: JSONObject): JSONObject {
        if (Build.VERSION.SDK_INT < 30) {
            return textResult("screenshot requires Android 11 (API 30) or newer", isError = true)
        }
        if (!InputService.isConnected()) {
            return textResult("accessibility input service is not enabled; enable remote control in the app first", isError = true)
        }

        val maxWidth = args.optInt("max_width", 1080).coerceIn(320, 4000)
        var bitmap: Bitmap? = null
        var failure = 0

        for (attempt in 0 until 2) {
            val latch = CountDownLatch(1)
            InputService.mcpScreenshot(0) { bmp, errorCode ->
                if (bmp != null) bitmap = bmp else failure = errorCode
                latch.countDown()
            }
            if (!latch.await(8, TimeUnit.SECONDS)) {
                return textResult("screenshot timed out", isError = true)
            }
            if (bitmap != null) break
            Log.w(TAG, "screenshot attempt $attempt failed with $failure")
            Thread.sleep(250)
        }

        var bmp = bitmap ?: return textResult("screenshot failed with error code $failure", isError = true)

        if (bmp.width > maxWidth) {
            val scaled = Bitmap.createScaledBitmap(bmp, maxWidth, (bmp.height * maxWidth / bmp.width), true)
            if (scaled != bmp) bmp.recycle()
            bmp = scaled
        }

        val out = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.JPEG, 70, out)
        bmp.recycle()

        val data = Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
        return JSONObject()
            .put("content", JSONArray().put(
                JSONObject()
                    .put("type", "image")
                    .put("data", data)
                    .put("mimeType", "image/jpeg")))
    }
}
