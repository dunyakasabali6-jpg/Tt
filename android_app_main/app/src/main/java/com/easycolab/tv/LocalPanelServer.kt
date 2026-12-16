package com.easycolab.tv

import android.content.Context
import fi.iki.elonen.NanoHTTPD
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.net.URLEncoder
import java.util.Collections
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

class LocalPanelServer(
    private val context: Context,
    port: Int = TvPanelPortConfig.DEFAULT_PORT,
    private val bridge: PanelBridge? = null
) : NanoHTTPD(port) {

    data class DownloadedFile(
        val name: String,
        val mimeType: String,
        val bytes: ByteArray
    )

    interface PanelBridge {
        fun getStatusJson(): JSONObject
        fun getLogsJson(since: Int): JSONObject
        fun getEventsJson(since: Int): JSONObject
        fun listFilesJson(path: String): JSONObject
        fun downloadFile(path: String): DownloadedFile
        fun execCell(cellId: Int, code: String): JSONObject
        fun interruptKernel(): JSONObject
        fun restartKernel(): JSONObject
        fun mountDrive(): JSONObject
        fun uploadFile(reqId: String, fileName: String, bodyStream: InputStream, contentLength: Long): JSONObject
        fun uploadDone(reqId: String, cancel: Boolean): JSONObject
        fun sendInput(id: String, value: String): JSONObject
        fun wakeRuntime(gpu: String): JSONObject
        fun disconnectRuntime(): JSONObject
        fun startOAuth(hostHeader: String? = null): JSONObject
        fun submitOAuthCode(code: String): JSONObject
        fun saveCustomOAuth(rawJson: String): JSONObject
    }

    private class BoundedAsyncRunner(maxThreads: Int = 3) : AsyncRunner {
        private val counter = AtomicInteger(1)
        private val executor = Executors.newFixedThreadPool(maxThreads) { r ->
            Thread(r, "ec-http-${counter.getAndIncrement()}").apply { isDaemon = true }
        }
        private val running = Collections.synchronizedList(mutableListOf<ClientHandler>())

        override fun closeAll() {
            val copy = synchronized(running) { running.toList() }
            for (client in copy) runCatching { client.close() }
            executor.shutdownNow()
        }

        override fun closed(clientHandler: ClientHandler) {
            running.remove(clientHandler)
        }

        override fun exec(code: ClientHandler) {
            running.add(code)
            try {
                executor.execute(code)
            } catch (_: Exception) {
                running.remove(code)
                runCatching { code.close() }
            }
        }
    }

    init {
        setAsyncRunner(BoundedAsyncRunner(maxThreads = 3))
    }

    override fun serve(session: IHTTPSession): Response {
        val uri = session.uri ?: "/"
        val method = session.method
        val params = session.parameters

        return try {
            when {
                method == Method.GET && (uri == "/" || uri == "/index.html") -> servePanelHtml()
                method == Method.GET && uri == "/api/status" -> jsonOk(bridge?.getStatusJson() ?: defaultStatusJson())
                method == Method.GET && uri == "/api/logs" -> {
                    val since = params["since"]?.firstOrNull()?.toIntOrNull() ?: 0
                    jsonOk(bridge?.getLogsJson(since) ?: JSONObject().put("next", since).put("lines", JSONArray()))
                }
                method == Method.GET && uri == "/api/events" -> {
                    val since = params["since"]?.firstOrNull()?.toIntOrNull() ?: 0
                    jsonOk(bridge?.getEventsJson(since) ?: JSONObject().put("next", since).put("events", JSONArray()))
                }
                method == Method.GET && uri == "/api/files" -> {
                    val path = params["path"]?.firstOrNull() ?: "content"
                    requireBridge { it.listFilesJson(path) }
                }
                method == Method.GET && uri == "/api/files/download" -> {
                    val path = params["path"]?.firstOrNull() ?: ""
                    val b = bridge ?: return newFixedLengthResponse(
                        Response.Status.SERVICE_UNAVAILABLE,
                        "text/plain; charset=utf-8",
                        "PanelBridge henuz baglanmadi."
                    )
                    val downloaded = b.downloadFile(path)
                    val safeName = downloaded.name
                        .replace(Regex("[\\r\\n\"\\\\]"), "_")
                        .ifBlank { "file.bin" }
                    val asciiName = safeName.replace(Regex("[^\\x20-\\x7E]"), "_")
                    val utf8Name = URLEncoder.encode(safeName, "UTF-8").replace("+", "%20")
                    newFixedLengthResponse(
                        Response.Status.OK,
                        downloaded.mimeType,
                        ByteArrayInputStream(downloaded.bytes),
                        downloaded.bytes.size.toLong()
                    ).apply {
                        addHeader("Content-Disposition", "attachment; filename=\"$asciiName\"; filename*=UTF-8''$utf8Name")
                        addHeader("Cache-Control", "no-store")
                    }
                }
                method == Method.POST && uri == "/api/exec" -> {
                    val body = readJsonBody(session)
                    requireBridge { it.execCell(body.optInt("cell", 0), body.optString("code", "")) }
                }
                method == Method.POST && uri == "/api/interrupt" -> {
                    readJsonBody(session)
                    requireBridge { it.interruptKernel() }
                }
                method == Method.POST && uri == "/api/restart" -> {
                    readJsonBody(session)
                    requireBridge { it.restartKernel() }
                }
                method == Method.POST && uri == "/api/drive/mount" -> {
                    readJsonBody(session)
                    requireBridge { it.mountDrive() }
                }
                method == Method.POST && uri == "/api/upload" -> {
                    val reqId = params["req"]?.firstOrNull() ?: "manual"
                    val name = params["name"]?.firstOrNull() ?: "file.bin"
                    val len = session.headers["content-length"]?.toLongOrNull() ?: -1L
                    requireBridge { it.uploadFile(reqId, name, session.inputStream, len) }
                }
                method == Method.POST && uri == "/api/upload/done" -> {
                    readJsonBody(session)
                    val reqId = params["req"]?.firstOrNull() ?: ""
                    val cancel = params["cancel"]?.firstOrNull() == "1"
                    requireBridge { it.uploadDone(reqId, cancel) }
                }
                method == Method.POST && uri == "/api/input" -> {
                    val body = readJsonBody(session)
                    requireBridge { it.sendInput(body.optString("id", ""), body.optString("value", "")) }
                }
                method == Method.POST && uri == "/api/wake" -> {
                    val body = readJsonBody(session)
                    requireBridge { it.wakeRuntime(body.optString("gpu", "T4")) }
                }
                method == Method.POST && uri == "/api/disconnect" -> {
                    readJsonBody(session)
                    requireBridge { it.disconnectRuntime() }
                }
                method == Method.GET && uri == "/api/oauth/start" ->
                    requireBridge { it.startOAuth(session.headers["host"]) }
                method == Method.POST && uri == "/api/oauth/code" -> {
                    val body = readJsonBody(session)
                    requireBridge { it.submitOAuthCode(body.optString("code", "")) }
                }
                method == Method.POST && uri == "/api/oauth/custom" -> {
                    val body = readJsonBody(session)
                    requireBridge { it.saveCustomOAuth(body.optString("json", "")) }
                }
                method == Method.GET && (uri == "/api/oauth/callback" || uri == "/oauth2callback") -> {
                    val err = params["error"]?.firstOrNull()
                    val code = params["code"]?.firstOrNull()
                    if (!err.isNullOrBlank() || code.isNullOrBlank()) {
                        newFixedLengthResponse(
                            Response.Status.BAD_REQUEST,
                            "text/plain; charset=utf-8",
                            "OAuth error: ${err ?: "authorization code not found"}"
                        )
                    } else {
                        bridge?.submitOAuthCode(code)
                        newFixedLengthResponse(Response.Status.REDIRECT, "text/html; charset=utf-8", "").apply {
                            addHeader("Location", "/")
                        }
                    }
                }
                else -> newFixedLengthResponse(Response.Status.NOT_FOUND, "text/plain; charset=utf-8", "Bulunamadi: $uri")
            }
        } catch (e: IllegalArgumentException) {
            newFixedLengthResponse(Response.Status.BAD_REQUEST, "text/plain; charset=utf-8", e.message ?: "Gecersiz istek.")
        } catch (e: IllegalStateException) {
            newFixedLengthResponse(Response.Status.BAD_REQUEST, "text/plain; charset=utf-8", e.message ?: "Islem yapilamadi.")
        } catch (e: ColabBridgeException) {
            newFixedLengthResponse(Response.Status.BAD_REQUEST, "text/plain; charset=utf-8", e.message ?: "Colab error.")
        } catch (e: Exception) {
            newFixedLengthResponse(Response.Status.INTERNAL_ERROR, "text/plain; charset=utf-8", e.message ?: "Server error.")
        }
    }

    private fun servePanelHtml(): Response {
        val html = context.assets.open("panel.html").bufferedReader(Charsets.UTF_8).use { it.readText() }
        return newFixedLengthResponse(Response.Status.OK, "text/html; charset=utf-8", html)
    }

    private fun requireBridge(call: (PanelBridge) -> JSONObject): Response {
        val b = bridge
            ?: return newFixedLengthResponse(
                Response.Status.SERVICE_UNAVAILABLE,
                "text/plain; charset=utf-8",
                "PanelBridge henuz baglanmadi."
            )
        return jsonOk(call(b))
    }

    private fun jsonOk(obj: JSONObject): Response =
        newFixedLengthResponse(Response.Status.OK, "application/json; charset=utf-8", obj.toString())

    private fun readJsonBody(session: IHTTPSession): JSONObject {
        val files = HashMap<String, String>()
        session.parseBody(files)
        val raw = files["postData"] ?: "{}"
        return if (raw.isBlank()) JSONObject() else JSONObject(raw)
    }

    private fun defaultStatusJson(): JSONObject = JSONObject().apply {
        put("loggedIn", false)
        put("connected", false)
        put("waking", false)
        put("gpu", "")
        put("model", "")
        put("msg", "Panel server ready.")
        put("vram", JSONObject().put("used", 0).put("total", 0))
        put("ram", JSONObject().put("used", 0).put("total", 0))
        put("disk", JSONObject().put("used", 0).put("total", 0))
        put("uptime", 0)
        put("idle", 0)
        put("vms", 0)
        put("serverUrl", "")
        put("customOAuth", false)
        put("fullDriveScope", false)
        put("drive", JSONObject().put("state", "off").put("path", "/content/drive/MyDrive").put("note", ""))
    }
}
