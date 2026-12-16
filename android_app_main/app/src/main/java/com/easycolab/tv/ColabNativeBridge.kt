package com.easycolab.tv

import android.content.Context
import android.util.Base64
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.ConnectionPool
import okhttp3.Dispatcher
import okhttp3.FormBody
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Instant
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.roundToInt

data class NativeAuthStatus(
    val ok: Boolean,
    val loggedIn: Boolean,
    val email: String,
    val paidBalance: Double? = null,
    val burnRateHourly: Double? = null,
    val activeAssignments: Int = 0,
    val error: String? = null
)

data class NativeOAuthSessionRequest(
    val authUrl: String,
    val redirectUri: String
)

data class NativeTvRuntimeInfo(
    val endpoint: String,
    val accelerator: String,
    val proxyUrl: String,
    val proxyToken: String,
    val kernelId: String,
    val sessionId: String
)

data class NativeTvAccountSnapshot(
    val loggedIn: Boolean,
    val email: String,
    val paidBalance: Double? = null,
    val burnRateHourly: Double? = null,
    val activeAssignments: Int = 0,
    val activeRuntime: NativeTvRuntimeInfo? = null,
    val error: String? = null
)

sealed class KernelStreamEvent {
    data class Stream(val name: String, val text: String) : KernelStreamEvent()
    data class Display(val isResult: Boolean, val data: JSONObject) : KernelStreamEvent()
    data class Error(val ename: String, val evalue: String, val traceback: List<String>) : KernelStreamEvent()
    data class InputRequest(val requestId: String, val prompt: String, val password: Boolean) : KernelStreamEvent()
    data class StdinCleared(val requestIds: List<String>) : KernelStreamEvent()
    data class Finished(val ok: Boolean) : KernelStreamEvent()
}

data class NativeTvDriveStatus(
    val state: String,
    val path: String,
    val note: String,
    val fullDriveScope: Boolean = false
)

data class NativeTvUploadResult(
    val workspacePath: String,
    val drivePath: String? = null,
    val driveError: String? = null
)

data class NativeTvTelemetry(
    val vramUsedGb: Double,
    val vramTotalGb: Double,
    val ramUsedGb: Double,
    val ramTotalGb: Double,
    val diskUsedGb: Double,
    val diskTotalGb: Double,
    val gpuName: String = "",
    val driveMounted: Boolean? = null
)

data class NativeTvFileEntry(
    val name: String,
    val path: String,
    val type: String,
    val size: Long,
    val lastModified: String
)

data class NativeTvDownloadedFile(
    val name: String,
    val mimeType: String,
    val bytes: ByteArray
)

private data class StoredOAuthCredentials(
    var accessToken: String,
    var refreshToken: String,
    var expiryTimestamp: Double,
    var clientId: String,
    var clientSecret: String,
    var scopes: List<String>,
    var email: String
)

private data class RuntimeSessionRecord(
    val name: String,
    val token: String,
    val url: String,
    val endpoint: String,
    val accelerator: String,
    val kernelId: String? = null,
    val sessionId: String? = null
)

class ColabBridgeException(message: String, val httpCode: Int = 0) : Exception(message)

class ColabNativeBridge private constructor(context: Context) {

    companion object {
        private const val MAX_TV_DOWNLOAD_BYTES = 20 * 1024 * 1024
        private const val MAX_TV_DOWNLOAD_JSON_BYTES = 28 * 1024 * 1024

        @Volatile
        private var INSTANCE: ColabNativeBridge? = null

        fun getInstance(context: Context): ColabNativeBridge =
            INSTANCE ?: synchronized(this) {
                INSTANCE ?: ColabNativeBridge(context.applicationContext).also { INSTANCE = it }
            }

        private val encodedClientIdBytes = intArrayOf(
            109, 108, 110, 106, 98, 108, 106, 111, 107, 98, 111, 106, 119, 108, 43, 40, 110, 42,
            108, 61, 42, 51, 108, 50, 52, 111, 106, 108, 42, 46, 98, 63, 48, 47, 43, 98, 105, 62,
            51, 105, 110, 107, 50, 47, 40, 116, 59, 42, 42, 41, 116, 61, 53, 53, 61, 54, 63, 47,
            41, 63, 40, 57, 53, 52, 46, 63, 52, 46, 116, 57, 53, 55
        )
        private val encodedClientSecretBytes = intArrayOf(
            62, 119, 28, 22, 99, 111, 11, 107, 99, 43, 109, 23, 11, 55, 28, 42, 62, 109, 50, 18, 30, 106, 14, 35
        )

        private fun decodeXor(bytes: IntArray, key: Int = 0x5A): String =
            String(ByteArray(bytes.size) { i -> (bytes[i] xor key).toByte() }, Charsets.UTF_8)
    }

    private data class ActiveOAuthClient(
        val clientId: String,
        val clientSecret: String,
        val clientType: String,
        val redirectUris: List<String>,
        val isCustom: Boolean
    )

    private data class RcloneDriveConfig(
        val confText: String,
        val fullDriveScope: Boolean
    )

    private data class PendingStdinEntry(
        val requestId: String,
        val parentMsgId: String,
        val webSocket: WebSocket,
        val sessionId: String,
        val parentHeader: JSONObject
    )

    private val colabDomain = "https://colab.research.google.com"
    private val remoteRedirectUri = "https://sdk.cloud.google.com/applicationdefaultauthcode.html"
    private val publicScopes = listOf(
        "openid",
        "https://www.googleapis.com/auth/userinfo.profile",
        "https://www.googleapis.com/auth/userinfo.email",
        "https://www.googleapis.com/auth/cloud-platform",
        "https://www.googleapis.com/auth/colaboratory",
        "https://www.googleapis.com/auth/drive.file"
    )

    private val secureDir = File(context.filesDir, "easycolab_secure").apply { mkdirs() }
    private val credsFile = File(secureDir, "oauth_creds.json")
    private val sessionFile = File(secureDir, "colab_session.json")
    private val customOAuthFile = File(secureDir, "custom_oauth_client.json")
    private val pkceStateFile = File(secureDir, "pkce_state.json")

    private val mutex = Mutex()
    private val activeStdinRequests = ConcurrentHashMap<String, PendingStdinEntry>()

    @Volatile private var pendingVerifier: String? = null
    @Volatile private var pendingRedirectUri: String? = null
    @Volatile private var injectedKernelId: String? = null
    @Volatile private var helperKernelId: String? = null

    // Tight OkHttp pool for 32-bit armeabi-v7a memory efficiency
    private val httpClient = OkHttpClient.Builder()
        .connectionPool(ConnectionPool(2, 30, TimeUnit.SECONDS))
        .dispatcher(Dispatcher().apply {
            maxRequests = 8
            maxRequestsPerHost = 4
        })
        .connectTimeout(25, TimeUnit.SECONDS)
        .readTimeout(90, TimeUnit.SECONDS)
        .writeTimeout(60, TimeUnit.SECONDS)
        .pingInterval(20, TimeUnit.SECONDS)
        .build()

    fun hasCustomOAuthConfig(): Boolean = customOAuthFile.exists()

    fun hasFullDriveScope(): Boolean =
        loadCredentials()?.scopes?.any { it.endsWith("/drive") } == true

    private fun activeScopes(): List<String> =
        if (hasCustomOAuthConfig()) {
            publicScopes.map {
                if (it.endsWith("/drive.file")) "https://www.googleapis.com/auth/drive" else it
            }
        } else {
            publicScopes
        }

    private fun loadActiveOAuthClientDetail(): ActiveOAuthClient {
        if (customOAuthFile.exists()) {
            try {
                val obj = JSONObject(customOAuthFile.readText())
                val cid = obj.optString("client_id", "")
                val sec = obj.optString("client_secret", "")
                val ctype = obj.optString("client_type", "installed")
                val redirects = obj.optJSONArray("redirect_uris")?.toStringList() ?: emptyList()
                if (cid.isNotBlank() && sec.isNotBlank()) {
                    return ActiveOAuthClient(cid, sec, ctype, redirects, isCustom = true)
                }
            } catch (_: Exception) {
            }
        }
        return ActiveOAuthClient(
            clientId = decodeXor(encodedClientIdBytes),
            clientSecret = decodeXor(encodedClientSecretBytes),
            clientType = "installed",
            redirectUris = emptyList(),
            isCustom = false
        )
    }

    suspend fun saveCustomOAuthJson(rawJson: String): Boolean = withContext(Dispatchers.IO) {
        val trimmed = rawJson.trim()
        if (trimmed.isEmpty()) {
            customOAuthFile.delete()
            return@withContext false
        }
        val root = JSONObject(trimmed)
        val isWeb = root.has("web") && !root.has("installed")
        val inner = root.optJSONObject("installed") ?: root.optJSONObject("web") ?: root
        val cid = inner.optString("client_id", "").trim()
        val sec = inner.optString("client_secret", "").trim()
        if (cid.isEmpty() || sec.isEmpty()) {
            throw ColabBridgeException("JSON is missing client_id or client_secret.")
        }
        val redirects = inner.optJSONArray("redirect_uris") ?: JSONArray()
        val saved = JSONObject()
            .put("client_id", cid)
            .put("client_secret", sec)
            .put("client_type", if (isWeb) "web" else "installed")
            .put("redirect_uris", redirects)
        customOAuthFile.writeText(saved.toString())
        true
    }

    private fun saveCredentials(creds: StoredOAuthCredentials) {
        val obj = JSONObject()
            .put("accessToken", creds.accessToken)
            .put("refreshToken", creds.refreshToken)
            .put("expiryTimestamp", creds.expiryTimestamp)
            .put("clientId", creds.clientId)
            .put("clientSecret", creds.clientSecret)
            .put("scopes", JSONArray(creds.scopes))
            .put("email", creds.email)
        credsFile.writeText(obj.toString())
    }

    private fun loadCredentials(): StoredOAuthCredentials? {
        if (!credsFile.exists()) return null
        return try {
            val obj = JSONObject(credsFile.readText())
            StoredOAuthCredentials(
                accessToken = obj.optString("accessToken", ""),
                refreshToken = obj.optString("refreshToken", ""),
                expiryTimestamp = obj.optDouble("expiryTimestamp", 0.0),
                clientId = obj.optString("clientId", ""),
                clientSecret = obj.optString("clientSecret", ""),
                scopes = obj.optJSONArray("scopes")?.toStringList() ?: publicScopes,
                email = obj.optString("email", "")
            )
        } catch (_: Exception) {
            null
        }
    }

    private fun loadSessionRecord(): RuntimeSessionRecord? {
        if (!sessionFile.exists()) return null
        return try {
            val obj = JSONObject(sessionFile.readText())
            RuntimeSessionRecord(
                name = obj.optString("name", "easycolab"),
                token = obj.optString("token", ""),
                url = obj.optString("url", ""),
                endpoint = obj.optString("endpoint", ""),
                accelerator = obj.optString("accelerator", "T4"),
                kernelId = obj.optStringOrNull("kernelId"),
                sessionId = obj.optStringOrNull("sessionId")
            )
        } catch (_: Exception) {
            null
        }
    }

    private fun saveSessionRecord(rec: RuntimeSessionRecord?) {
        if (rec == null) {
            sessionFile.delete()
            return
        }
        val obj = JSONObject()
            .put("name", rec.name)
            .put("token", rec.token)
            .put("url", rec.url)
            .put("endpoint", rec.endpoint)
            .put("accelerator", rec.accelerator)
            .put("kernelId", rec.kernelId ?: JSONObject.NULL)
            .put("sessionId", rec.sessionId ?: JSONObject.NULL)
        sessionFile.writeText(obj.toString())
    }

    suspend fun logout() = withContext(Dispatchers.IO) {
        mutex.withLock {
            credsFile.delete()
            sessionFile.delete()
            pkceStateFile.delete()
            pendingVerifier = null
            pendingRedirectUri = null
            injectedKernelId = null
            helperKernelId = null
        }
    }

    private fun base64UrlNoPad(bytes: ByteArray): String =
        Base64.encodeToString(bytes, Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP)

    suspend fun generateAuthSession(hostHeader: String? = null): NativeOAuthSessionRequest =
        withContext(Dispatchers.IO) {
            mutex.withLock {
                val rng = SecureRandom()
                val verifier = base64UrlNoPad(ByteArray(36).also { rng.nextBytes(it) })
                val challenge = base64UrlNoPad(MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(Charsets.UTF_8)))
                val stateStr = base64UrlNoPad(ByteArray(18).also { rng.nextBytes(it) })

                val client = loadActiveOAuthClientDetail()
                val scopesToRequest = activeScopes()
                val activePort = hostHeader
                    ?.substringAfterLast(':', "")
                    ?.toIntOrNull()
                    ?.takeIf { it in 1024..65535 }
                    ?: TvPanelServerHost.activePort
                val redirectUri = if (client.isCustom) {
                    if (client.clientType == "web") {
                        val expected = hostHeader?.takeIf { it.isNotBlank() }?.let { "http://$it/api/oauth/callback" }
                        when {
                            expected != null && client.redirectUris.contains(expected) -> expected
                            client.redirectUris.firstOrNull { it.startsWith("http") } != null ->
                                client.redirectUris.first { it.startsWith("http") }
                            expected != null -> expected
                            else -> "http://127.0.0.1:$activePort/api/oauth/callback"
                        }
                    } else {
                        "http://127.0.0.1:$activePort/oauth2callback"
                    }
                } else {
                    remoteRedirectUri
                }

                pendingVerifier = verifier
                pendingRedirectUri = redirectUri
                pkceStateFile.writeText(
                    JSONObject().put("verifier", verifier).put("redirectUri", redirectUri).toString()
                )

                val urlBuilder = "https://accounts.google.com/o/oauth2/v2/auth".toHttpUrl().newBuilder()
                    .addQueryParameter("response_type", "code")
                    .addQueryParameter("client_id", client.clientId)
                    .addQueryParameter("redirect_uri", redirectUri)
                    .addQueryParameter("scope", scopesToRequest.joinToString(" "))
                    .addQueryParameter("state", stateStr)
                    .addQueryParameter("code_challenge", challenge)
                    .addQueryParameter("code_challenge_method", "S256")
                    .addQueryParameter("prompt", "select_account consent")
                    .addQueryParameter("access_type", "offline")

                if (!client.isCustom) {
                    urlBuilder.addQueryParameter("token_usage", "remote")
                }

                NativeOAuthSessionRequest(urlBuilder.build().toString(), redirectUri)
            }
        }

    suspend fun exchangeAuthCode(rawInput: String): NativeAuthStatus =
        withContext(Dispatchers.IO) {
            val trimmed = rawInput.trim()
            if (trimmed.isEmpty()) {
                return@withContext NativeAuthStatus(ok = false, loggedIn = false, email = "", error = "Authorization code is empty.")
            }

            var code = trimmed
            if (trimmed.contains(":/") || trimmed.contains("code=") || trimmed.contains("error=")) {
                try {
                    val uri = android.net.Uri.parse(trimmed)
                    val oauthErr = uri.getQueryParameter("error")
                    if (!oauthErr.isNullOrEmpty()) {
                        return@withContext NativeAuthStatus(ok = false, loggedIn = false, email = "", error = oauthErr)
                    }
                    val extracted = uri.getQueryParameter("code")
                    if (!extracted.isNullOrEmpty()) code = extracted
                } catch (_: Exception) {
                }
            }

            var persistedVerifier: String? = null
            var persistedRedirect: String? = null
            if (pkceStateFile.exists()) {
                try {
                    val st = JSONObject(pkceStateFile.readText())
                    persistedVerifier = st.optStringOrNull("verifier")
                    persistedRedirect = st.optStringOrNull("redirectUri")
                } catch (_: Exception) {
                }
            }

            val verifier = pendingVerifier ?: persistedVerifier ?: ""
            val activeRedirectUri = pendingRedirectUri ?: persistedRedirect ?: remoteRedirectUri
            val client = loadActiveOAuthClientDetail()

            val formBuilder = FormBody.Builder()
                .add("code", code)
                .add("client_id", client.clientId)
                .add("client_secret", client.clientSecret)
                .add("redirect_uri", activeRedirectUri)
                .add("grant_type", "authorization_code")
            if (verifier.isNotEmpty()) formBuilder.add("code_verifier", verifier)

            val req = Request.Builder()
                .url("https://oauth2.googleapis.com/token")
                .post(formBuilder.build())
                .build()

            try {
                httpClient.newCall(req).execute().use { resp ->
                    val bodyStr = resp.body?.string().orEmpty()
                    val json = try { JSONObject(bodyStr) } catch (_: Exception) { null }
                    if (!resp.isSuccessful || json == null || !json.has("access_token")) {
                        val errDesc = json?.optStringOrNull("error_description")
                            ?: json?.optStringOrNull("error")
                            ?: "HTTP ${resp.code}"
                        return@withContext NativeAuthStatus(ok = false, loggedIn = false, email = "", error = errDesc)
                    }

                    val accessToken = json.optString("access_token", "")
                    val refreshToken = json.optStringOrNull("refresh_token")?.takeIf { it.isNotEmpty() }
                        ?: loadCredentials()?.refreshToken.orEmpty()
                    val expiresIn = json.optDouble("expires_in", 3500.0)
                    val scopeStr = json.optString("scope", activeScopes().joinToString(" "))
                    val email = fetchUserEmail(accessToken)

                    mutex.withLock {
                        saveSessionRecord(null)
                        pkceStateFile.delete()
                        pendingVerifier = null
                        pendingRedirectUri = null
                        saveCredentials(
                            StoredOAuthCredentials(
                                accessToken = accessToken,
                                refreshToken = refreshToken,
                                expiryTimestamp = System.currentTimeMillis() / 1000.0 + expiresIn - 60.0,
                                clientId = client.clientId,
                                clientSecret = client.clientSecret,
                                scopes = scopeStr.split(" ").filter { it.isNotBlank() },
                                email = email
                            )
                        )
                    }
                }
                fetchAuthStatus()
            } catch (e: Exception) {
                NativeAuthStatus(ok = false, loggedIn = false, email = "", error = e.message ?: "Network error")
            }
        }

    private fun fetchUserEmail(accessToken: String): String {
        return try {
            val req = Request.Builder()
                .url("https://www.googleapis.com/oauth2/v2/userinfo")
                .header("Authorization", "Bearer $accessToken")
                .build()
            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return ""
                JSONObject(resp.body?.string().orEmpty()).optString("email", "").trim()
            }
        } catch (_: Exception) {
            ""
        }
    }

    private suspend fun validAccessToken(): StoredOAuthCredentials = withContext(Dispatchers.IO) {
        mutex.withLock {
            val creds = loadCredentials() ?: throw ColabBridgeException("Google account is not connected.")
            val nowSec = System.currentTimeMillis() / 1000.0
            if (nowSec < creds.expiryTimestamp && creds.accessToken.isNotEmpty()) {
                return@withLock creds
            }
            if (creds.refreshToken.isEmpty()) {
                throw ColabBridgeException("Session expired; please sign in again.")
            }

            val form = FormBody.Builder()
                .add("client_id", creds.clientId)
                .add("client_secret", creds.clientSecret)
                .add("refresh_token", creds.refreshToken)
                .add("grant_type", "refresh_token")
                .build()
            val req = Request.Builder()
                .url("https://oauth2.googleapis.com/token")
                .post(form)
                .build()
            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    throw ColabBridgeException("Could not refresh the Google token (HTTP ${resp.code}).")
                }
                val json = JSONObject(resp.body?.string().orEmpty())
                val newToken = json.optString("access_token", "")
                if (newToken.isEmpty()) throw ColabBridgeException("Empty refreshed token.")
                val expiresIn = json.optDouble("expires_in", 3500.0)
                creds.accessToken = newToken
                creds.expiryTimestamp = System.currentTimeMillis() / 1000.0 + expiresIn - 60.0
                if (creds.email.isEmpty()) creds.email = fetchUserEmail(newToken)
                saveCredentials(creds)
                creds
            }
        }
    }

    private fun stripXssi(text: String): String {
        if (text.startsWith(")]}'\n")) return text.substring(5)
        if (text.startsWith(")]}'")) return text.substring(4).trim()
        return text
    }

    private suspend fun colabTunnelRequest(
        path: String,
        method: String = "GET",
        queryParams: List<Pair<String, String>> = emptyList(),
        extraHeaders: Map<String, String> = emptyMap()
    ): JSONObject = withContext(Dispatchers.IO) {
        val creds = validAccessToken()
        val urlBuilder = (colabDomain + path).toHttpUrl().newBuilder()
        var hasAuthUser = false
        for ((k, v) in queryParams) {
            if (k == "authuser") hasAuthUser = true
            urlBuilder.addQueryParameter(k, v)
        }
        if (!hasAuthUser) urlBuilder.addQueryParameter("authuser", "0")

        val reqBuilder = Request.Builder()
            .url(urlBuilder.build())
            .header("Authorization", "Bearer ${creds.accessToken}")
            .header("Accept", "application/json")
            .header("X-Colab-Client-Agent", "colab-cli")

        for ((k, v) in extraHeaders) reqBuilder.header(k, v)
        if (method == "POST") reqBuilder.post(ByteArray(0).toRequestBody(null)) else reqBuilder.get()

        httpClient.newCall(reqBuilder.build()).execute().use { resp ->
            val raw = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                if (resp.code == 412) {
                    throw ColabBridgeException(
                        "Active Colab runtime limit reached (HTTP 412). Disconnect first.",
                        412
                    )
                }
                throw ColabBridgeException("HTTP ${resp.code}: ${raw.take(200)}", resp.code)
            }
            val clean = stripXssi(raw).trim()
            if (clean.isEmpty()) JSONObject() else try { JSONObject(clean) } catch (_: Exception) { JSONObject() }
        }
    }

    suspend fun fetchAuthStatus(): NativeAuthStatus = withContext(Dispatchers.IO) {
        val stored = loadCredentials() ?: return@withContext NativeAuthStatus(ok = true, loggedIn = false, email = "")
        try {
            val creds = validAccessToken()
            if (creds.email.isEmpty()) {
                val resolvedEmail = fetchUserEmail(creds.accessToken)
                if (resolvedEmail.isNotEmpty()) {
                    mutex.withLock {
                        loadCredentials()?.let { latest ->
                            if (latest.email.isEmpty()) {
                                latest.email = resolvedEmail
                                saveCredentials(latest)
                            }
                        }
                    }
                    creds.email = resolvedEmail
                }
            }
            val ccu = colabTunnelRequest("/tun/m/ccu-info")
            val bal = ccu.optDouble("currentBalance", 0.0)
            val rate = ccu.optDouble("consumptionRateHourly", 0.0)
            val count = ccu.optInt("assignmentsCount", 0)
            NativeAuthStatus(
                ok = true,
                loggedIn = true,
                email = creds.email,
                paidBalance = (bal * 100.0).roundToInt() / 100.0,
                burnRateHourly = (rate * 100.0).roundToInt() / 100.0,
                activeAssignments = count
            )
        } catch (e: ColabBridgeException) {
            if (e.message?.contains("not connected") == true) {
                NativeAuthStatus(ok = true, loggedIn = false, email = "")
            } else {
                NativeAuthStatus(ok = false, loggedIn = true, email = stored.email, error = e.message)
            }
        } catch (e: Exception) {
            NativeAuthStatus(ok = false, loggedIn = true, email = stored.email, error = e.message)
        }
    }

    private suspend fun listAssignments(): List<JSONObject> {
        val res = colabTunnelRequest("/tun/m/assignments")
        val arr = res.optJSONArray("assignments") ?: return emptyList()
        return (0 until arr.length()).mapNotNull { arr.optJSONObject(it) }
    }

    private suspend fun unassignEndpoint(endpoint: String) {
        if (endpoint.isEmpty()) return
        try {
            val getResp = colabTunnelRequest("/tun/m/unassign/$endpoint", method = "GET")
            val xsrf = getResp.optString("token", "")
            if (xsrf.isNotEmpty()) {
                colabTunnelRequest(
                    "/tun/m/unassign/$endpoint",
                    method = "POST",
                    extraHeaders = mapOf("X-Goog-Colab-Token" to xsrf)
                )
            }
        } catch (_: Exception) {
        }
    }

    private fun webSafeNotebookHash(): String {
        val s = UUID.randomUUID().toString().lowercase(Locale.US).replace("-", "_")
        return s + ".".repeat((44 - s.length).coerceAtLeast(0))
    }

    private fun parseAssignmentAccelerator(item: JSONObject): String {
        val rawAcc = item.optString("accelerator", "").trim()
        val rawVar = item.optString("variant", "").trim()
        return when {
            rawAcc.isNotEmpty() && !rawAcc.equals("NONE", ignoreCase = true) -> rawAcc.uppercase(Locale.US)
            rawVar.equals("GPU", ignoreCase = true) -> "GPU"
            else -> "CPU"
        }
    }

    private suspend fun allocateFreshSession(gpuType: String, onLog: (String) -> Unit): RuntimeSessionRecord {
        val isCpu = gpuType.equals("CPU", ignoreCase = true)
        val accel = if (isCpu) "CPU" else "T4"
        onLog(
            if (isCpu) "Requesting a CPU runtime from Google Colab..."
            else "Requesting a T4 GPU runtime from Google Colab..."
        )

        suspend fun performAssign(highMem: Boolean): JSONObject {
            val q = mutableListOf("nbh" to webSafeNotebookHash())
            if (!isCpu) {
                q.add("variant" to "GPU")
                q.add("accelerator" to accel)
                if (highMem) q.add("shape" to "hm")
            }
            val getResp = colabTunnelRequest("/tun/m/assign", method = "GET", queryParams = q)
            if (getResp.has("runtimeProxyInfo")) return getResp
            val xsrf = getResp.optString("token", "")
            if (xsrf.isEmpty()) {
                throw ColabBridgeException("Runtime assignment token could not be retrieved; check quota or balance.")
            }
            return colabTunnelRequest(
                "/tun/m/assign",
                method = "POST",
                queryParams = q,
                extraHeaders = mapOf("X-Goog-Colab-Token" to xsrf)
            )
        }

        val resp = try {
            performAssign(highMem = !isCpu)
        } catch (e: ColabBridgeException) {
            if (e.httpCode == 400 && !isCpu) performAssign(highMem = false) else throw e
        }

        val endpoint = resp.optString("endpoint", "")
        val proxy = resp.optJSONObject("runtimeProxyInfo")
        val proxyToken = proxy?.optString("token", "").orEmpty()
        val proxyUrl = proxy?.optString("url", "").orEmpty()
        if (endpoint.isEmpty() || proxyToken.isEmpty() || proxyUrl.isEmpty()) {
            val outcome = resp.optString("outcome", "")
            val detail = if (outcome.isNotEmpty()) " ($outcome)" else ""
            throw ColabBridgeException("Runtime could not be assigned$detail. Check quota or GPU availability.")
        }

        val rec = RuntimeSessionRecord("easycolab", proxyToken, proxyUrl, endpoint, accel)
        saveSessionRecord(rec)
        onLog("$accel runtime assigned ($endpoint). Waiting for the runtime...")
        return rec
    }

    private suspend fun waitForRuntimeReady(session: RuntimeSessionRecord, timeoutMs: Long): Boolean =
        withContext(Dispatchers.IO) {
            val url = "${session.url.trimEnd('/')}/api/kernels".toHttpUrl().newBuilder()
                .addQueryParameter("authuser", "0")
                .addQueryParameter("colab-runtime-proxy-token", session.token)
                .build()

            val deadline = System.currentTimeMillis() + timeoutMs
            var notFoundCount = 0
            while (System.currentTimeMillis() < deadline) {
                try {
                    val req = Request.Builder()
                        .url(url)
                        .header("Accept", "application/json")
                        .header("X-Colab-Client-Agent", "colab-cli")
                        .header("X-Colab-Runtime-Proxy-Token", session.token)
                        .header("Authorization", "Bearer ${session.token}")
                        .build()
                    httpClient.newCall(req).execute().use { resp ->
                        if (resp.code == 200) return@withContext true
                        if (resp.code == 404 || resp.code == 410) {
                            notFoundCount++
                            if (notFoundCount >= 2) return@withContext false
                        }
                    }
                } catch (_: Exception) {
                }
                delay(2000)
            }
            false
        }

    private suspend fun resolveOrStartKernelId(session: RuntimeSessionRecord, cleanExtra: Boolean = false): String =
        withContext(Dispatchers.IO) {
            val base = session.url.trimEnd('/')
            val kernelsUrl = "$base/api/kernels".toHttpUrl().newBuilder()
                .addQueryParameter("authuser", "0")
                .addQueryParameter("colab-runtime-proxy-token", session.token)
                .build()

            try {
                val listReq = Request.Builder()
                    .url(kernelsUrl)
                    .header("Accept", "application/json")
                    .header("X-Colab-Client-Agent", "colab-cli")
                    .header("X-Colab-Runtime-Proxy-Token", session.token)
                    .header("Authorization", "Bearer ${session.token}")
                    .build()
                httpClient.newCall(listReq).execute().use { resp ->
                    if (resp.isSuccessful) {
                        val arr = JSONArray(resp.body?.string().orEmpty())
                        val ids = (0 until arr.length()).mapNotNull { arr.optJSONObject(it)?.optStringOrNull("id") }
                        if (ids.isNotEmpty()) {
                            val primary = if (session.kernelId != null && ids.contains(session.kernelId)) session.kernelId else ids.first()
                            if (cleanExtra) {
                                for (extra in ids) {
                                    if (extra != primary) {
                                        val delUrl = "$base/api/kernels/$extra".toHttpUrl().newBuilder()
                                            .addQueryParameter("authuser", "0")
                                            .addQueryParameter("colab-runtime-proxy-token", session.token)
                                            .build()
                                        try {
                                            httpClient.newCall(
                                                Request.Builder().url(delUrl).delete()
                                                    .header("X-Colab-Client-Agent", "colab-cli")
                                                    .header("X-Colab-Runtime-Proxy-Token", session.token)
                                                    .header("Authorization", "Bearer ${session.token}")
                                                    .build()
                                            ).execute().close()
                                        } catch (_: Exception) {
                                        }
                                    }
                                }
                            }
                            return@withContext primary
                        }
                    }
                }
            } catch (_: Exception) {
            }

            val startReq = Request.Builder()
                .url(kernelsUrl)
                .post(JSONObject().put("name", "python3").toString().toRequestBody("application/json".toMediaType()))
                .header("Accept", "application/json")
                .header("X-Colab-Client-Agent", "colab-cli")
                .header("X-Colab-Runtime-Proxy-Token", session.token)
                .header("Authorization", "Bearer ${session.token}")
                .build()

            httpClient.newCall(startReq).execute().use { resp ->
                if (!resp.isSuccessful) throw ColabBridgeException("Jupyter kernel could not be started (HTTP ${resp.code})", resp.code)
                val kid = JSONObject(resp.body?.string().orEmpty()).optString("id", "")
                if (kid.isEmpty()) throw ColabBridgeException("Empty kernel ID.")
                kid
            }
        }

    private suspend fun resolveHelperKernelId(session: RuntimeSessionRecord): String =
        withContext(Dispatchers.IO) {
            val base = session.url.trimEnd('/')
            val kernelsUrl = "$base/api/kernels".toHttpUrl().newBuilder()
                .addQueryParameter("authuser", "0")
                .addQueryParameter("colab-runtime-proxy-token", session.token)
                .build()

            val existingHelper = helperKernelId
            if (!existingHelper.isNullOrEmpty() && existingHelper != session.kernelId) {
                try {
                    val checkReq = Request.Builder()
                        .url(kernelsUrl)
                        .header("Accept", "application/json")
                        .header("X-Colab-Client-Agent", "colab-cli")
                        .header("X-Colab-Runtime-Proxy-Token", session.token)
                        .header("Authorization", "Bearer ${session.token}")
                        .build()
                    httpClient.newCall(checkReq).execute().use { resp ->
                        if (resp.isSuccessful) {
                            val arr = JSONArray(resp.body?.string().orEmpty())
                            val alive = (0 until arr.length()).any { arr.optJSONObject(it)?.optString("id") == existingHelper }
                            if (alive) return@withContext existingHelper
                        }
                    }
                } catch (_: Exception) {
                }
            }

            val startReq = Request.Builder()
                .url(kernelsUrl)
                .post(JSONObject().put("name", "python3").toString().toRequestBody("application/json".toMediaType()))
                .header("Accept", "application/json")
                .header("X-Colab-Client-Agent", "colab-cli")
                .header("X-Colab-Runtime-Proxy-Token", session.token)
                .header("Authorization", "Bearer ${session.token}")
                .build()
            httpClient.newCall(startReq).execute().use { resp ->
                if (!resp.isSuccessful) {
                    throw ColabBridgeException("Helper kernel could not be started (HTTP ${resp.code}).", resp.code)
                }
                val kid = JSONObject(resp.body?.string().orEmpty()).optString("id", "")
                if (kid.isEmpty()) throw ColabBridgeException("Empty helper kernel ID.")
                helperKernelId = kid
                kid
            }
        }

    private fun decodeJupyterBinaryMessage(bytes: ByteArray): JSONObject? {
        try {
            return JSONObject(String(bytes, Charsets.UTF_8))
        } catch (_: Exception) {
        }
        if (bytes.size < 12) return null
        val bb = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN)
        val nbufs = bb.int.toLong() and 0xFFFFFFFFL
        if (nbufs < 1 || nbufs > 64 || bytes.size < 4 * (nbufs.toInt() + 1)) return null
        val offsets = IntArray(nbufs.toInt()) { bb.int }
        for (i in offsets.indices) {
            if (offsets[i] < 0 || offsets[i] > bytes.size) return null
            if (i > 0 && offsets[i] < offsets[i - 1]) return null
        }
        return try {
            if (nbufs >= 4) {
                val end3 = if (nbufs >= 5) offsets[4] else bytes.size
                val hdr = JSONObject(String(bytes, offsets[0], offsets[1] - offsets[0], Charsets.UTF_8))
                val par = JSONObject(String(bytes, offsets[1], offsets[2] - offsets[1], Charsets.UTF_8))
                val meta = JSONObject(String(bytes, offsets[2], offsets[3] - offsets[2], Charsets.UTF_8))
                val cnt = JSONObject(String(bytes, offsets[3], end3 - offsets[3], Charsets.UTF_8))
                JSONObject()
                    .put("header", hdr)
                    .put("parent_header", par)
                    .put("metadata", meta)
                    .put("content", cnt)
            } else {
                val o0 = offsets[0]
                val o1 = if (nbufs >= 2) offsets[1] else bytes.size
                JSONObject(String(bytes, o0, o1 - o0, Charsets.UTF_8))
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun extractDisplayData(rawData: JSONObject): JSONObject {
        val out = JSONObject()
        for (mime in listOf("image/png", "image/jpeg", "text/html", "text/plain")) {
            if (!rawData.has(mime) || rawData.isNull(mime)) continue
            val v = rawData.get(mime)
            val str = when (v) {
                is JSONArray -> (0 until v.length()).joinToString("") { v.optString(it, "") }
                else -> v.toString()
            }
            out.put(mime, str)
        }
        return out
    }

    private fun clearStdinForParentMsg(parentMsgId: String): List<String> {
        val removed = mutableListOf<String>()
        val it = activeStdinRequests.entries.iterator()
        while (it.hasNext()) {
            val e = it.next()
            if (e.value.parentMsgId == parentMsgId) {
                removed.add(e.key)
                it.remove()
            }
        }
        return removed
    }

    private suspend fun executeCodeOnKernel(
        session: RuntimeSessionRecord,
        code: String,
        timeoutMs: Long,
        allowStdin: Boolean,
        silent: Boolean,
        overrideKernelId: String? = null,
        saveToSession: Boolean = true,
        onEvent: ((KernelStreamEvent) -> Unit)? = null
    ): List<String> = withContext(Dispatchers.IO) {
        val kernelScope = this
        val kernelId = overrideKernelId ?: resolveOrStartKernelId(session, cleanExtra = false)
        val sessionId = if (overrideKernelId != null) {
            UUID.randomUUID().toString().lowercase(Locale.US)
        } else {
            session.sessionId ?: UUID.randomUUID().toString().lowercase(Locale.US)
        }
        val active = session.copy(kernelId = kernelId, sessionId = sessionId)
        if (saveToSession && overrideKernelId == null) {
            saveSessionRecord(active)
        }

        val wsUrl = active.url.trimEnd('/').toHttpUrl().newBuilder()
            .addPathSegments("api/kernels/$kernelId/channels")
            .addQueryParameter("session_id", sessionId)
            .addQueryParameter("token", active.token)
            .addQueryParameter("colab-runtime-proxy-token", active.token)
            .addQueryParameter("authuser", "0")
            .build()

        val wsReq = Request.Builder()
            .url(wsUrl)
            .header("X-Colab-Client-Agent", "colab-cli")
            .header("X-Colab-Runtime-Proxy-Token", active.token)
            .header("Authorization", "Bearer ${active.token}")
            .build()

        val msgId = UUID.randomUUID().toString().lowercase(Locale.US)
        val execPayload = JSONObject()
            .put("channel", "shell")
            .put(
                "header", JSONObject()
                    .put("msg_id", msgId)
                    .put("username", "easycolab")
                    .put("session", sessionId)
                    .put("date", Instant.now().toString())
                    .put("msg_type", "execute_request")
                    .put("version", "5.3")
            )
            .put("parent_header", JSONObject())
            .put("metadata", JSONObject())
            .put(
                "content", JSONObject()
                    .put("code", code)
                    .put("silent", silent)
                    .put("store_history", !silent)
                    .put("user_expressions", JSONObject())
                    .put("allow_stdin", allowStdin)
                    .put("stop_on_error", true)
            )
            .toString()

        val collected = mutableListOf<String>()
        val doneDeferred = CompletableDeferred<Unit>()
        val completedOnce = AtomicBoolean(false)
        // WebSocket callbacks run on OkHttp threads while the waiting coroutine may
        // cancel the socket from another dispatcher. Use atomics for shared state.
        val gotExecuteReply = AtomicBoolean(false)
        val gotIdleStatus = AtomicBoolean(false)
        val replyStatus = AtomicReference("ok")
        val idleFallbackJob = AtomicReference<Job?>(null)

        fun finishExecution(ok: Boolean) {
            if (!completedOnce.compareAndSet(false, true)) return
            idleFallbackJob.getAndSet(null)?.cancel()
            val cleared = clearStdinForParentMsg(msgId)
            if (cleared.isNotEmpty()) {
                onEvent?.invoke(KernelStreamEvent.StdinCleared(cleared))
            }
            onEvent?.invoke(KernelStreamEvent.Finished(ok))
            if (!doneDeferred.isCompleted) doneDeferred.complete(Unit)
        }

        val ws = httpClient.newWebSocket(wsReq, object : WebSocketListener() {
            private var activeWs: WebSocket? = null

            private fun handleMsg(msg: JSONObject?) {
                if (msg == null || completedOnce.get()) return
                val parentHeader = msg.optJSONObject("parent_header")
                if (parentHeader?.optString("msg_id", "") != msgId) return

                val msgType = msg.optStringOrNull("msg_type")
                    ?: msg.optJSONObject("header")?.optString("msg_type", "").orEmpty()
                val content = msg.optJSONObject("content") ?: JSONObject()

                when (msgType) {
                    "stream" -> {
                        val name = content.optString("name", "stdout").ifEmpty { "stdout" }
                        val text = content.optString("text", "")
                        if (text.isNotEmpty()) {
                            onEvent?.invoke(KernelStreamEvent.Stream(name, text))
                            if (onEvent == null) {
                                for (rawLine in text.lines()) {
                                    val trimmed = rawLine.trim()
                                    if (trimmed.isNotEmpty()) synchronized(collected) { collected.add(trimmed) }
                                }
                            }
                        }
                    }

                    "execute_result", "display_data", "update_display_data" -> {
                        val filtered = extractDisplayData(content.optJSONObject("data") ?: JSONObject())
                        if (filtered.length() > 0) {
                            onEvent?.invoke(
                                KernelStreamEvent.Display(isResult = (msgType == "execute_result"), data = filtered)
                            )
                        }
                    }

                    "input_request" -> {
                        if (allowStdin) {
                            val currentWs = activeWs ?: return
                            val prompt = content.optString("prompt", "")
                            val password = content.optBoolean("password", false)
                            val prefix = if (prompt.startsWith("__EASYCOLAB_UPLOAD__:")) "up_" else "in_"
                            val reqId = prefix + UUID.randomUUID().toString().replace("-", "").take(12)
                            activeStdinRequests[reqId] = PendingStdinEntry(
                                requestId = reqId,
                                parentMsgId = msgId,
                                webSocket = currentWs,
                                sessionId = sessionId,
                                parentHeader = parentHeader ?: JSONObject()
                            )
                            onEvent?.invoke(KernelStreamEvent.InputRequest(reqId, prompt, password))
                        }
                    }

                    "error" -> {
                        val ename = content.optString("ename", "Error")
                        val evalue = content.optString("evalue", "Kernel execution error")
                        val tbArr = content.optJSONArray("traceback")
                        val tbList = if (tbArr != null && tbArr.length() > 0) {
                            (0 until tbArr.length()).map { tbArr.optString(it, "") }
                        } else {
                            listOf("$ename: $evalue")
                        }
                        onEvent?.invoke(KernelStreamEvent.Error(ename, evalue, tbList))
                        if (onEvent == null) {
                            synchronized(collected) { collected.add("ERR:$evalue") }
                        }
                    }

                    "status" -> {
                        if (content.optString("execution_state", "") == "idle") {
                            gotIdleStatus.set(true)
                            if (gotExecuteReply.get()) finishExecution(replyStatus.get() == "ok")
                        }
                    }

                    "execute_reply" -> {
                        replyStatus.set(content.optString("status", "ok"))
                        gotExecuteReply.set(true)
                        if (onEvent == null || gotIdleStatus.get()) {
                            finishExecution(replyStatus.get() == "ok")
                        } else if (idleFallbackJob.get() == null) {
                            val fallback = kernelScope.launch {
                                delay(600L)
                                finishExecution(replyStatus.get() == "ok")
                            }
                            if (!idleFallbackJob.compareAndSet(null, fallback)) fallback.cancel()
                        }
                    }
                }
            }

            override fun onOpen(webSocket: WebSocket, response: Response) {
                activeWs = webSocket
                webSocket.send(execPayload)
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                activeWs = webSocket
                handleMsg(try { JSONObject(text) } catch (_: Exception) { null })
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                activeWs = webSocket
                handleMsg(decodeJupyterBinaryMessage(bytes.toByteArray()))
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                idleFallbackJob.getAndSet(null)?.cancel()
                val cleared = clearStdinForParentMsg(msgId)
                if (cleared.isNotEmpty()) onEvent?.invoke(KernelStreamEvent.StdinCleared(cleared))
                if (completedOnce.compareAndSet(false, true) && !doneDeferred.isCompleted) {
                    doneDeferred.completeExceptionally(t)
                }
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                finishExecution(gotExecuteReply.get() && replyStatus.get() == "ok")
            }
        })

        try {
            if (timeoutMs > 0L) withTimeoutOrNull(timeoutMs) { doneDeferred.await() } else doneDeferred.await()
        } finally {
            idleFallbackJob.getAndSet(null)?.cancel()
            val cleared = clearStdinForParentMsg(msgId)
            if (cleared.isNotEmpty()) onEvent?.invoke(KernelStreamEvent.StdinCleared(cleared))
            ws.close(1000, null)
        }
        synchronized(collected) { collected.toList() }
    }

    private val filesUploadShimCode = """
        import sys, types, json, builtins, os, shutil
        try:
            import google.colab as _gc
            import google.colab.files as _gcf
        except Exception:
            _g = sys.modules.setdefault("google", types.ModuleType("google"))
            _gc = sys.modules.setdefault("google.colab", types.ModuleType("google.colab"))
            _gcf = sys.modules.setdefault("google.colab.files", types.ModuleType("google.colab.files"))
            setattr(_g, "colab", _gc)
            setattr(_gc, "files", _gcf)

        def _easycolab_upload(target_dir=None):
            req_payload = json.dumps({
                "prompt": "Select one or more files",
                "multiple": True,
                "target_dir": target_dir or "/content"
            }, ensure_ascii=False)
            raw = builtins.input("__EASYCOLAB_UPLOAD__:" + req_payload)
            info = json.loads(raw) if raw else {}
            if info.get("cancel"):
                print("File upload canceled.")
                return {}
            result = {}
            for item in info.get("files", []):
                src_path = item if os.path.isabs(item) else os.path.join("/content", item)
                name = os.path.basename(src_path)
                if target_dir and os.path.abspath(target_dir) != "/content" and os.path.exists(src_path):
                    os.makedirs(target_dir, exist_ok=True)
                    dst_path = os.path.join(target_dir, name)
                    if os.path.abspath(src_path) != os.path.abspath(dst_path):
                        shutil.copy2(src_path, dst_path)
                        src_path = dst_path
                if os.path.exists(src_path):
                    with open(src_path, "rb") as fp:
                        data = fp.read()
                    result[name] = data
                    print(f"Received: {src_path} ({len(data)} bytes)")
            return result

        _easycolab_upload.__name__ = "upload"
        _gcf.upload = _easycolab_upload

        try:
            import google.colab.drive as _gcd
            _orig_drive_mount = getattr(_gcd, "mount", None)
            def _easycolab_drive_mount(mountpoint="/content/drive", force_remount=False, timeout_ms=120000, readonly=False):
                if os.path.ismount("/content/drive/MyDrive"):
                    print("Google Drive already mounted: /content/drive/MyDrive")
                    return
                if _orig_drive_mount is not None:
                    return _orig_drive_mount(mountpoint, force_remount=force_remount, timeout_ms=timeout_ms, readonly=readonly)
                raise RuntimeError("Drive is not mounted; use Reconnect Drive in the panel.")
            _gcd.mount = _easycolab_drive_mount
        except Exception:
            pass
    """.trimIndent()

    private suspend fun ensureFilesUploadShim(session: RuntimeSessionRecord) {
        val kid = session.kernelId ?: return
        if (injectedKernelId == kid) return
        try {
            executeCodeOnKernel(
                session = session,
                code = filesUploadShimCode,
                timeoutMs = 20_000L,
                allowStdin = false,
                silent = true,
                overrideKernelId = kid,
                saveToSession = false
            )
            injectedKernelId = kid
        } catch (_: Exception) {
        }
    }

    suspend fun wakeJupyterRuntime(
        gpuType: String,
        onLog: (String) -> Unit
    ): NativeTvRuntimeInfo = withContext(Dispatchers.IO) {
        validAccessToken()
        val requestedTarget = if (gpuType.equals("CPU", ignoreCase = true)) "CPU" else "T4"

        onLog("Checking existing runtimes in the Colab account...")
        val assignments = try { listAssignments() } catch (_: Exception) { null }
        var activeSession = loadSessionRecord()

        if (assignments != null && assignments.isEmpty() && activeSession != null) {
            saveSessionRecord(null)
            activeSession = null
        }

        assignments?.firstOrNull()?.let { first ->
            val ep = first.optString("endpoint", "")
            val accel = parseAssignmentAccelerator(first)
            val proxy = first.optJSONObject("runtimeProxyInfo")
            val tok = proxy?.optString("token", "").orEmpty()
            val url = proxy?.optString("url", "").orEmpty()
            if (ep.isNotEmpty() && tok.isNotEmpty() && url.isNotEmpty()) {
                if (activeSession == null || activeSession?.endpoint == ep) {
                    activeSession = RuntimeSessionRecord(
                        name = "easycolab",
                        token = tok,
                        url = url,
                        endpoint = ep,
                        accelerator = accel,
                        kernelId = activeSession?.kernelId,
                        sessionId = activeSession?.sessionId
                    )
                    saveSessionRecord(activeSession)
                }
            }
        }

        activeSession?.let { cur ->
            if (!cur.accelerator.equals(requestedTarget, ignoreCase = true)) {
                onLog("Stopping the current [${cur.accelerator}] runtime and requesting [$requestedTarget]...")
                unassignEndpoint(cur.endpoint)
                saveSessionRecord(null)
                activeSession = null
            } else {
                onLog("Verifying the current [$requestedTarget] runtime (${cur.endpoint})...")
                if (!waitForRuntimeReady(cur, 15_000L)) {
                    onLog("The old runtime did not respond; cleaning up and starting a new runtime...")
                    unassignEndpoint(cur.endpoint)
                    saveSessionRecord(null)
                    activeSession = null
                }
            }
        }

        val targetSession = activeSession ?: allocateFreshSession(requestedTarget, onLog).also { created ->
            onLog("Waiting for the Jupyter proxy connection to become ready...")
            if (!waitForRuntimeReady(created, 60_000L)) {
                throw ColabBridgeException("Colab runtime did not become ready (timeout).")
            }
        }

        onLog("Starting Python 3 kernel...")
        val kernelId = resolveOrStartKernelId(targetSession, cleanExtra = true)
        val sessionId = targetSession.sessionId ?: UUID.randomUUID().toString().lowercase(Locale.US)
        val updated = targetSession.copy(kernelId = kernelId, sessionId = sessionId)
        saveSessionRecord(updated)
        ensureFilesUploadShim(updated)

        NativeTvRuntimeInfo(updated.endpoint, updated.accelerator, updated.url, updated.token, kernelId, sessionId)
    }

    suspend fun unassignTvRuntimes(onLog: ((String) -> Unit)? = null): Int = withContext(Dispatchers.IO) {
        if (loadCredentials() == null) throw ColabBridgeException("Google account is not connected.")
        val endpoints = linkedSetOf<String>()
        loadSessionRecord()?.endpoint?.takeIf { it.isNotEmpty() }?.let { endpoints.add(it) }
        for (item in listAssignments()) {
            val ep = item.optString("endpoint", "")
            if (ep.isNotEmpty()) endpoints.add(ep)
        }
        var stoppedCount = 0
        for (ep in endpoints) {
            onLog?.invoke("Releasing Colab runtime: $ep")
            unassignEndpoint(ep)
            stoppedCount++
        }
        saveSessionRecord(null)
        injectedKernelId = null
        helperKernelId = null
        clearAllPendingStdin()
        stoppedCount
    }

    suspend fun inspectTvAccountAndAssignments(): NativeTvAccountSnapshot = withContext(Dispatchers.IO) {
        val stored = loadCredentials() ?: return@withContext NativeTvAccountSnapshot(loggedIn = false, email = "")
        val auth = fetchAuthStatus()
        if (!auth.loggedIn) {
            return@withContext NativeTvAccountSnapshot(loggedIn = false, email = "", error = auth.error)
        }
        var activeRuntime: NativeTvRuntimeInfo? = null
        try {
            val assignments = listAssignments()
            val first = assignments.firstOrNull()
            if (first != null) {
                val ep = first.optString("endpoint", "")
                val accel = parseAssignmentAccelerator(first)
                val proxy = first.optJSONObject("runtimeProxyInfo")
                val tok = proxy?.optString("token", "").orEmpty()
                val url = proxy?.optString("url", "").orEmpty()
                if (ep.isNotEmpty() && tok.isNotEmpty() && url.isNotEmpty()) {
                    val prev = loadSessionRecord()
                    val rec = RuntimeSessionRecord(
                        name = "easycolab",
                        token = tok,
                        url = url,
                        endpoint = ep,
                        accelerator = accel,
                        kernelId = if (prev?.endpoint == ep) prev.kernelId else null,
                        sessionId = if (prev?.endpoint == ep) prev.sessionId else null
                    )
                    if (waitForRuntimeReady(rec, 8_000L)) {
                        val kid = rec.kernelId ?: resolveOrStartKernelId(rec, cleanExtra = false)
                        val sid = rec.sessionId ?: UUID.randomUUID().toString().lowercase(Locale.US)
                        val saved = rec.copy(kernelId = kid, sessionId = sid)
                        saveSessionRecord(saved)
                        ensureFilesUploadShim(saved)
                        activeRuntime = NativeTvRuntimeInfo(ep, accel, url, tok, kid, sid)
                    }
                }
            } else if (loadSessionRecord() != null) {
                saveSessionRecord(null)
            }
        } catch (_: Exception) {
        }
        NativeTvAccountSnapshot(
            loggedIn = true,
            email = auth.email.ifEmpty { stored.email },
            paidBalance = auth.paidBalance,
            burnRateHourly = auth.burnRateHourly,
            activeAssignments = auth.activeAssignments,
            activeRuntime = activeRuntime,
            error = auth.error
        )
    }

    suspend fun keepaliveTvRuntime(): Boolean = withContext(Dispatchers.IO) {
        if (loadCredentials() == null) return@withContext false

        // Reuse the active endpoint for the normal heartbeat path (one small request).
        // If it has gone stale, fall back to assignment discovery and refresh the saved session.
        val saved = loadSessionRecord()
        if (saved != null && saved.endpoint.isNotBlank()) {
            val keptAlive = try {
                colabTunnelRequest(
                    "/tun/m/${saved.endpoint}/keep-alive/",
                    method = "GET",
                    extraHeaders = mapOf("X-Colab-Tunnel" to "Google")
                )
                true
            } catch (_: Exception) {
                false
            }
            if (keptAlive) return@withContext true
        }

        val assignments = try { listAssignments() } catch (_: Exception) { return@withContext false }
        val first = assignments.firstOrNull()
        if (first == null) {
            saveSessionRecord(null)
            return@withContext false
        }
        val ep = first.optString("endpoint", "")
        val accel = parseAssignmentAccelerator(first)
        val proxy = first.optJSONObject("runtimeProxyInfo")
        val tok = proxy?.optString("token", "").orEmpty()
        val url = proxy?.optString("url", "").orEmpty()
        if (ep.isEmpty() || tok.isEmpty() || url.isEmpty()) return@withContext false
        try {
            colabTunnelRequest(
                "/tun/m/$ep/keep-alive/",
                method = "GET",
                extraHeaders = mapOf("X-Colab-Tunnel" to "Google")
            )
        } catch (_: Exception) {
            return@withContext false
        }
        val prev = loadSessionRecord()
        saveSessionRecord(
            RuntimeSessionRecord(
                name = "easycolab",
                token = tok,
                url = url,
                endpoint = ep,
                accelerator = accel,
                kernelId = if (prev?.endpoint == ep) prev.kernelId else null,
                sessionId = if (prev?.endpoint == ep) prev.sessionId else null
            )
        )
        true
    }

    suspend fun executeTvCellOnKernel(
        code: String,
        onEvent: (KernelStreamEvent) -> Unit
    ) = withContext(Dispatchers.IO) {
        val session = loadSessionRecord() ?: throw ColabBridgeException("No active Colab runtime found.")
        val kid = session.kernelId ?: resolveOrStartKernelId(session, cleanExtra = false)
        val sid = session.sessionId ?: UUID.randomUUID().toString().lowercase(Locale.US)
        val active = session.copy(kernelId = kid, sessionId = sid).also { saveSessionRecord(it) }
        ensureFilesUploadShim(active)
        executeCodeOnKernel(
            session = active,
            code = code,
            timeoutMs = 0L,
            allowStdin = true,
            silent = false,
            overrideKernelId = kid,
            saveToSession = true,
            onEvent = onEvent
        )
    }

    fun sendStdinReply(requestId: String, value: String): Boolean {
        val entry = activeStdinRequests.remove(requestId) ?: return false
        val reply = JSONObject()
            .put("channel", "stdin")
            .put(
                "header", JSONObject()
                    .put("msg_id", UUID.randomUUID().toString().lowercase(Locale.US))
                    .put("username", "easycolab")
                    .put("session", entry.sessionId)
                    .put("date", Instant.now().toString())
                    .put("msg_type", "input_reply")
                    .put("version", "5.3")
            )
            .put("parent_header", entry.parentHeader)
            .put("metadata", JSONObject())
            .put("content", JSONObject().put("value", value))
            .toString()
        return entry.webSocket.send(reply)
    }

    fun clearAllPendingStdin(): List<String> {
        val ids = activeStdinRequests.keys.toList()
        for (id in ids) activeStdinRequests.remove(id)
        return ids
    }

    suspend fun interruptTvKernel() = withContext(Dispatchers.IO) {
        val session = loadSessionRecord() ?: throw ColabBridgeException("No active Colab runtime found.")
        val kid = session.kernelId ?: resolveOrStartKernelId(session, cleanExtra = false)
        val url = "${session.url.trimEnd('/')}/api/kernels/$kid/interrupt".toHttpUrl().newBuilder()
            .addQueryParameter("authuser", "0")
            .addQueryParameter("colab-runtime-proxy-token", session.token)
            .build()
        val req = Request.Builder()
            .url(url)
            .post(ByteArray(0).toRequestBody(null))
            .header("Accept", "application/json")
            .header("X-Colab-Client-Agent", "colab-cli")
            .header("X-Colab-Runtime-Proxy-Token", session.token)
            .header("Authorization", "Bearer ${session.token}")
            .build()
        httpClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw ColabBridgeException("Could not interrupt the kernel (HTTP ${resp.code}).", resp.code)
        }
    }

    suspend fun restartTvKernel(): String = withContext(Dispatchers.IO) {
        val session = loadSessionRecord() ?: throw ColabBridgeException("No active Colab runtime found.")
        injectedKernelId = null
        val oldKid = session.kernelId ?: resolveOrStartKernelId(session, cleanExtra = false)
        val url = "${session.url.trimEnd('/')}/api/kernels/$oldKid/restart".toHttpUrl().newBuilder()
            .addQueryParameter("authuser", "0")
            .addQueryParameter("colab-runtime-proxy-token", session.token)
            .build()
        val req = Request.Builder()
            .url(url)
            .post(ByteArray(0).toRequestBody(null))
            .header("Accept", "application/json")
            .header("X-Colab-Client-Agent", "colab-cli")
            .header("X-Colab-Runtime-Proxy-Token", session.token)
            .header("Authorization", "Bearer ${session.token}")
            .build()

        var nextKernelId = oldKid
        httpClient.newCall(req).execute().use { resp ->
            if (resp.code == 404 || resp.code == 410) {
                nextKernelId = resolveOrStartKernelId(session.copy(kernelId = null), cleanExtra = true)
            } else if (!resp.isSuccessful) {
                throw ColabBridgeException("Could not restart the kernel (HTTP ${resp.code}).", resp.code)
            } else {
                val body = resp.body?.string().orEmpty()
                val returnedId = try { JSONObject(body).optString("id", "") } catch (_: Exception) { "" }
                if (returnedId.isNotEmpty()) nextKernelId = returnedId
            }
        }

        val updated = session.copy(
            kernelId = nextKernelId,
            sessionId = UUID.randomUUID().toString().lowercase(Locale.US)
        )
        saveSessionRecord(updated)
        waitForRuntimeReady(updated, 30_000L)
        ensureFilesUploadShim(updated)
        nextKernelId
    }

    private suspend fun buildRcloneDriveConfigDetail(): RcloneDriveConfig? {
        val creds = try { validAccessToken() } catch (_: Exception) { return null }
        if (creds.refreshToken.isEmpty()) return null
        val isFullDrive = creds.scopes.any { it.endsWith("/drive") }
        val driveScope = when {
            isFullDrive -> "drive"
            creds.scopes.any { it.contains("drive.file") } -> "drive.file"
            else -> ""
        }
        if (driveScope.isEmpty()) return null
        val expiryIso = Instant.ofEpochSecond(creds.expiryTimestamp.toLong().coerceAtLeast(60L)).toString()
        val tokJson = JSONObject()
            .put("access_token", creds.accessToken)
            .put("token_type", "Bearer")
            .put("refresh_token", creds.refreshToken)
            .put("expiry", expiryIso)
            .toString()
        val conf = listOf(
            "[easycolab_gdrive]",
            "type = drive",
            "client_id = ${creds.clientId}",
            "client_secret = ${creds.clientSecret}",
            "scope = $driveScope",
            "token = $tokJson",
            ""
        ).joinToString("\n")
        return RcloneDriveConfig(conf, isFullDrive)
    }

    private fun buildColabContentsUrl(session: RuntimeSessionRecord, cleanRemote: String): HttpUrl =
        session.url.trimEnd('/').toHttpUrl().newBuilder().apply {
            addPathSegment("api")
            addPathSegment("contents")
            for (seg in cleanRemote.trim('/').split('/').filter { it.isNotEmpty() }) {
                addPathSegment(seg)
            }
            addQueryParameter("authuser", "0")
            addQueryParameter("colab-runtime-proxy-token", session.token)
        }.build()

    private fun sanitizeWorkspacePath(rawPath: String, allowRoot: Boolean): String {
        require(!rawPath.contains('\\') && !rawPath.contains('\u0000')) { "Invalid file path." }
        val parts = rawPath.trim().trim('/').split('/').filter { it.isNotEmpty() && it != "." }
        if (parts.any { it == ".." }) throw ColabBridgeException("Invalid file path.")
        val normalized = if (parts.isEmpty()) "content" else parts.joinToString("/")
        if (normalized != "content" && !normalized.startsWith("content/")) {
            throw ColabBridgeException("Only paths under /content are accessible.")
        }
        if (!allowRoot && normalized == "content") {
            throw ColabBridgeException("No file path was provided for download.")
        }
        return normalized
    }

    suspend fun listTvWorkspaceFiles(rawPath: String): Pair<String, List<NativeTvFileEntry>> =
        withContext(Dispatchers.IO) {
            val session = loadSessionRecord()
                ?: throw ColabBridgeException("No active Colab runtime found.")
            val cleanPath = sanitizeWorkspacePath(rawPath, allowRoot = true)
            val url = buildColabContentsUrl(session, cleanPath).newBuilder()
                .addQueryParameter("content", "1")
                .build()
            val request = Request.Builder()
                .url(url)
                .get()
                .header("Accept", "application/json")
                .header("X-Colab-Client-Agent", "colab-cli")
                .header("X-Colab-Runtime-Proxy-Token", session.token)
                .header("Authorization", "Bearer ${session.token}")
                .build()

            httpClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    throw ColabBridgeException("Could not list files (HTTP ${response.code}).", response.code)
                }
                val root = JSONObject(response.body?.string().orEmpty())
                val content = root.optJSONArray("content") ?: return@withContext cleanPath to emptyList()
                val entries = ArrayList<NativeTvFileEntry>(content.length())
                for (i in 0 until content.length()) {
                    val item = content.optJSONObject(i) ?: continue
                    val name = item.optString("name", "").trim()
                    if (name.isEmpty() || name == "." || name == ".." || name.contains('/') || name.contains('\\')) continue
                    val entryPath = try {
                        sanitizeWorkspacePath(item.optString("path", "$cleanPath/$name"), allowRoot = false)
                    } catch (_: ColabBridgeException) {
                        continue
                    }
                    if (entryPath.substringBeforeLast('/') != cleanPath) continue
                    entries.add(
                        NativeTvFileEntry(
                            name = name,
                            path = entryPath,
                            type = if (item.optString("type") == "directory") "directory" else "file",
                            size = if (item.has("size") && !item.isNull("size")) item.optLong("size", 0L) else 0L,
                            lastModified = item.optString("last_modified", "")
                        )
                    )
                }
                cleanPath to entries.sortedWith(
                    compareBy<NativeTvFileEntry> { it.type != "directory" }.thenBy { it.name.lowercase(Locale.US) }
                )
            }
        }

    suspend fun downloadTvWorkspaceFile(rawPath: String): NativeTvDownloadedFile =
        withContext(Dispatchers.IO) {
            val session = loadSessionRecord()
                ?: throw ColabBridgeException("No active Colab runtime found.")
            val cleanPath = sanitizeWorkspacePath(rawPath, allowRoot = false)
            val baseUrl = buildColabContentsUrl(session, cleanPath)
            val headers = mapOf(
                "X-Colab-Client-Agent" to "colab-cli",
                "X-Colab-Runtime-Proxy-Token" to session.token,
                "Authorization" to "Bearer ${session.token}"
            )
            var fileName = cleanPath.substringAfterLast('/')
            val metadataRequest = Request.Builder()
                .url(baseUrl.newBuilder().addQueryParameter("content", "0").build())
                .get()
                .header("Accept", "application/json")
                .apply { headers.forEach { (name, value) -> header(name, value) } }
                .build()

            httpClient.newCall(metadataRequest).execute().use { response ->
                if (!response.isSuccessful) {
                    throw ColabBridgeException("Could not retrieve file information (HTTP ${response.code}).", response.code)
                }
                val metadata = JSONObject(response.body?.string().orEmpty())
                if (metadata.optString("type") == "directory") {
                    throw ColabBridgeException("A folder cannot be downloaded directly.")
                }
                fileName = metadata.optString("name", fileName).ifBlank { fileName }
                val size = if (metadata.has("size") && !metadata.isNull("size")) metadata.optLong("size", 0L) else 0L
                if (size > MAX_TV_DOWNLOAD_BYTES) {
                    throw ColabBridgeException("Files larger than 20 MB cannot be downloaded directly.")
                }
            }

            val dataRequest = Request.Builder()
                .url(
                    baseUrl.newBuilder()
                        .addQueryParameter("content", "1")
                        .addQueryParameter("format", "base64")
                        .build()
                )
                .get()
                .header("Accept", "application/json")
                .apply { headers.forEach { (name, value) -> header(name, value) } }
                .build()
            httpClient.newCall(dataRequest).execute().use { response ->
                if (!response.isSuccessful) {
                    throw ColabBridgeException("Could not download file (HTTP ${response.code}).", response.code)
                }
                val payloadBytes = response.body?.byteStream()?.use {
                    it.readBounded(MAX_TV_DOWNLOAD_JSON_BYTES)
                } ?: ByteArray(0)
                val payload = JSONObject(String(payloadBytes, Charsets.UTF_8))
                val bytes = when (payload.optString("format", "text")) {
                    "base64" -> Base64.decode(payload.optString("content", ""), Base64.DEFAULT)
                    "json" -> {
                        val content = payload.opt("content")
                        val jsonContent = when (content) {
                            is JSONObject -> content.toString(2)
                            is JSONArray -> content.toString(2)
                            else -> content?.toString().orEmpty()
                        }
                        jsonContent.toByteArray(Charsets.UTF_8)
                    }
                    else -> payload.optString("content", "").toByteArray(Charsets.UTF_8)
                }
                if (bytes.size > MAX_TV_DOWNLOAD_BYTES) {
                    throw ColabBridgeException("Files larger than 20 MB cannot be downloaded directly.")
                }
                NativeTvDownloadedFile(fileName, guessMimeType(fileName), bytes)
            }
        }

    private fun java.io.InputStream.readBounded(maxBytes: Int): ByteArray {
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        var total = 0
        while (true) {
            val count = read(buffer, 0, minOf(buffer.size, maxBytes + 1 - total))
            if (count < 0) break
            total += count
            if (total > maxBytes) throw ColabBridgeException("Downloaded file exceeds the 20 MB limit.")
            output.write(buffer, 0, count)
        }
        return output.toByteArray()
    }

    private fun guessMimeType(fileName: String): String =
        when (fileName.substringAfterLast('.', "").lowercase(Locale.US)) {
            "png" -> "image/png"
            "jpg", "jpeg" -> "image/jpeg"
            "webp" -> "image/webp"
            "gif" -> "image/gif"
            "json", "ipynb" -> "application/json; charset=utf-8"
            "csv" -> "text/csv; charset=utf-8"
            "txt", "log", "md", "py" -> "text/plain; charset=utf-8"
            "html", "htm" -> "text/html; charset=utf-8"
            "pdf" -> "application/pdf"
            "zip" -> "application/zip"
            else -> "application/octet-stream"
        }

    private suspend fun uploadBytesToColab(session: RuntimeSessionRecord, bytes: ByteArray, remotePath: String) =
        withContext(Dispatchers.IO) {
            val cleanRemote = remotePath.trim('/')
            val filename = cleanRemote.substringAfterLast('/')
            val payload = JSONObject()
                .put("name", filename)
                .put("path", cleanRemote)
                .put("type", "file")
                .put("format", "base64")
                .put("content", Base64.encodeToString(bytes, Base64.NO_WRAP))
            val req = Request.Builder()
                .url(buildColabContentsUrl(session, cleanRemote))
                .put(payload.toString().toRequestBody("application/json".toMediaType()))
                .header("Accept", "application/json")
                .header("X-Colab-Client-Agent", "colab-cli")
                .header("X-Colab-Runtime-Proxy-Token", session.token)
                .header("Authorization", "Bearer ${session.token}")
                .build()
            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    throw ColabBridgeException("Upload error HTTP ${resp.code}", resp.code)
                }
            }
        }

    suspend fun mountTvDrive(
        forceRemount: Boolean = false,
        useHelperKernel: Boolean = false,
        onLog: ((String) -> Unit)? = null
    ): NativeTvDriveStatus = withContext(Dispatchers.IO) {
        val session = loadSessionRecord()
            ?: return@withContext NativeTvDriveStatus("off", "/content/drive/MyDrive", "Aktif Colab oturumu yok.")

        val rcloneCfg = buildRcloneDriveConfigDetail()
            ?: return@withContext NativeTvDriveStatus(
                state = "err",
                path = "/content/drive/MyDrive",
                note = "Google Drive scope or refresh token is missing; reconnect your account."
            )

        onLog?.invoke(
            if (rcloneCfg.fullDriveScope) "Loading rclone configuration (full MyDrive access)..."
            else "Loading rclone configuration (drive.file access)..."
        )
        uploadBytesToColab(session, rcloneCfg.confText.toByteArray(Charsets.UTF_8), "content/.easycolab_rclone.conf")

        val mountScript = """
            import os, time, shutil, subprocess

            rc_stage = "/content/.easycolab_rclone.conf"
            rc_dir = os.path.expanduser("~/.config/rclone")
            os.makedirs(rc_dir, mode=0o700, exist_ok=True)
            rc_dst = os.path.join(rc_dir, "rclone.conf")
            if os.path.exists(rc_stage):
                shutil.move(rc_stage, rc_dst)
                os.chmod(rc_dst, 0o600)

            mount_point = "/content/drive/MyDrive"
            force_remount = ${if (forceRemount) "True" else "False"}

            if force_remount and os.path.ismount(mount_point):
                subprocess.run(["bash", "-lc", "fusermount3 -uz /content/drive/MyDrive || fusermount -uz /content/drive/MyDrive || umount -l /content/drive/MyDrive"], check=False)
                subprocess.run(["pkill", "-f", "rclone mount easycolab_gdrive:"], check=False)
                time.sleep(0.6)

            if os.path.ismount(mount_point):
                print("DRIVE_MOUNT_OK", flush=True)
            else:
                if not shutil.which("rclone"):
                    subprocess.run(
                        ["bash", "-lc", "curl -fsSL https://downloads.rclone.org/rclone-current-linux-amd64.zip -o /tmp/rclone.zip && unzip -q -o /tmp/rclone.zip -d /tmp && cp /tmp/rclone-*-linux-amd64/rclone /usr/local/bin/rclone && chmod +x /usr/local/bin/rclone && rm -rf /tmp/rclone*"],
                        check=False
                    )
                if not (shutil.which("fusermount3") or shutil.which("fusermount")):
                    subprocess.run(["bash", "-lc", "apt-get update -qq && apt-get install -qq -y fuse3 >/dev/null 2>&1 || apt-get install -qq -y fuse >/dev/null 2>&1"], check=False)

                if not shutil.which("rclone"):
                    print("DRIVE_MOUNT_ERR:rclone indirilemedi.", flush=True)
                elif not os.path.exists("/dev/fuse"):
                    print("DRIVE_MOUNT_ERR:/dev/fuse aygiti bu kapsayicida yok.", flush=True)
                elif not (shutil.which("fusermount3") or shutil.which("fusermount")):
                    print("DRIVE_MOUNT_ERR:fusermount bulunamadi.", flush=True)
                else:
                    os.makedirs(mount_point, exist_ok=True)
                    log_file = open("/tmp/easycolab_rclone.log", "w")
                    subprocess.Popen(
                        [
                            "rclone", "mount", "easycolab_gdrive:", mount_point,
                            "--vfs-cache-mode", "writes",
                            "--vfs-write-back", "3s",
                            "--dir-cache-time", "15s",
                            "--drive-chunk-size", "64M",
                            "--buffer-size", "32M",
                            "--allow-non-empty",
                        ],
                        stdout=subprocess.DEVNULL,
                        stderr=log_file,
                    )
                    for _ in range(20):
                        if os.path.ismount(mount_point):
                            break
                        time.sleep(0.5)
                    log_file.close()
                    if os.path.ismount(mount_point):
                        print("DRIVE_MOUNT_OK", flush=True)
                    else:
                        err_txt = ""
                        try:
                            err_txt = open("/tmp/easycolab_rclone.log", errors="replace").read().strip()[-240:]
                        except Exception:
                            pass
                        print("DRIVE_MOUNT_ERR:" + (err_txt or "rclone mount zaman asimina ugradi."), flush=True)
        """.trimIndent()

        val targetKid = if (useHelperKernel) {
            resolveHelperKernelId(session)
        } else {
            session.kernelId ?: resolveOrStartKernelId(session, cleanExtra = false).also {
                saveSessionRecord(session.copy(kernelId = it))
            }
        }

        val lines = executeCodeOnKernel(
            session = session,
            code = mountScript,
            timeoutMs = 90_000L,
            allowStdin = false,
            silent = true,
            overrideKernelId = targetKid,
            saveToSession = false
        )
        val ok = lines.any { it == "DRIVE_MOUNT_OK" }
        if (ok) {
            val note = if (rcloneCfg.fullDriveScope) {
                "The real MyDrive root is mounted with full access."
            } else {
                "Root mounted with drive.file; upload custom OAuth JSON for full Drive access."
            }
            onLog?.invoke("Google Drive mounted: /content/drive/MyDrive")
            NativeTvDriveStatus("on", "/content/drive/MyDrive", note, rcloneCfg.fullDriveScope)
        } else {
            val errLine = lines.firstOrNull { it.startsWith("DRIVE_MOUNT_ERR:") }?.removePrefix("DRIVE_MOUNT_ERR:")
                ?: lines.firstOrNull { it.startsWith("ERR:") }?.removePrefix("ERR:")
                ?: "Could not mount Drive."
            onLog?.invoke("Drive mounting error: $errLine")
            NativeTvDriveStatus("err", "/content/drive/MyDrive", errLine, rcloneCfg.fullDriveScope)
        }
    }

    suspend fun uploadLocalFileToColab(localFile: File, remotePath: String) = withContext(Dispatchers.IO) {
        val session = loadSessionRecord() ?: throw ColabBridgeException("No active Colab runtime found.")
        val cleanRemote = remotePath.trim('/')
        val filename = cleanRemote.substringAfterLast('/')
        val url = buildColabContentsUrl(session, cleanRemote)

        val totalBytes = localFile.length()
        val chunkSize = 3 * 1024 * 1024

        fun sendPiece(bytes: ByteArray, length: Int, chunkNumber: Int?) {
            val payload = JSONObject()
                .put("name", filename)
                .put("path", cleanRemote)
                .put("type", "file")
                .put("format", "base64")
                .put("content", Base64.encodeToString(bytes, 0, length, Base64.NO_WRAP))
            if (chunkNumber != null) payload.put("chunk", chunkNumber)
            val req = Request.Builder()
                .url(url)
                .put(payload.toString().toRequestBody("application/json".toMediaType()))
                .header("Accept", "application/json")
                .header("X-Colab-Client-Agent", "colab-cli")
                .header("X-Colab-Runtime-Proxy-Token", session.token)
                .header("Authorization", "Bearer ${session.token}")
                .build()
            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    throw ColabBridgeException("File upload error (HTTP ${resp.code})", resp.code)
                }
            }
        }

        if (totalBytes <= chunkSize.toLong()) {
            val buf = if (totalBytes > 0L) localFile.readBytes() else ByteArray(0)
            sendPiece(buf, buf.size, null)
            return@withContext
        }

        val buffer = ByteArray(chunkSize)
        var bytesRemaining = totalBytes
        var chunkIdx = 1
        localFile.inputStream().use { input ->
            while (bytesRemaining > 0L) {
                val toRead = minOf(chunkSize.toLong(), bytesRemaining).toInt()
                var offset = 0
                while (offset < toRead) {
                    val read = input.read(buffer, offset, toRead - offset)
                    if (read <= 0) break
                    offset += read
                }
                bytesRemaining -= offset
                val isLast = (bytesRemaining <= 0L)
                sendPiece(buffer, offset, if (isLast) -1 else chunkIdx)
                chunkIdx += 1
            }
        }
    }

    suspend fun uploadTvFileToWorkspace(
        localFile: File,
        safeFileName: String,
        copyToDrive: Boolean
    ): NativeTvUploadResult = withContext(Dispatchers.IO) {
        val workspaceRel = "content/$safeFileName"
        uploadLocalFileToColab(localFile, workspaceRel)

        var drivePath: String? = null
        var driveErr: String? = null
        if (copyToDrive) {
            try {
                uploadLocalFileToColab(localFile, "content/drive/MyDrive/$safeFileName")
                drivePath = "/content/drive/MyDrive/$safeFileName"
            } catch (e: Exception) {
                driveErr = e.message ?: "Drive copy error"
            }
        }
        NativeTvUploadResult("/$workspaceRel", drivePath, driveErr)
    }

    suspend fun pollTvTelemetry(): NativeTvTelemetry? = withContext(Dispatchers.IO) {
        val session = loadSessionRecord() ?: return@withContext null
        val helperKid = try {
            resolveHelperKernelId(session)
        } catch (_: Exception) {
            return@withContext null
        }

        val probeCode = """
            import json, os, shutil, subprocess
            gpu_name = ""
            vram_used = 0.0
            vram_total = 0.0
            if shutil.which("nvidia-smi"):
                try:
                    out = subprocess.check_output(
                        ["nvidia-smi", "--query-gpu=name,memory.used,memory.total", "--format=csv,noheader,nounits"],
                        stderr=subprocess.DEVNULL,
                        text=True,
                        timeout=4,
                    ).strip().splitlines()
                    if out:
                        parts = [p.strip() for p in out[0].split(",")]
                        if len(parts) >= 3:
                            gpu_name = parts[0]
                            vram_used = float(parts[1]) / 1024.0
                            vram_total = float(parts[2]) / 1024.0
                except Exception:
                    pass

            mem_kb = {}
            try:
                with open("/proc/meminfo", "r") as fp:
                    for line in fp:
                        if ":" in line:
                            k, v = line.split(":", 1)
                            nums = v.strip().split()
                            if nums:
                                mem_kb[k.strip()] = int(nums[0])
            except Exception:
                pass
            ram_total = mem_kb.get("MemTotal", 0) / (1024.0 * 1024.0)
            ram_avail = mem_kb.get("MemAvailable", mem_kb.get("MemFree", 0) + mem_kb.get("Buffers", 0) + mem_kb.get("Cached", 0)) / (1024.0 * 1024.0)
            ram_used = max(0.0, ram_total - ram_avail)

            disk_used = 0.0
            disk_total = 0.0
            try:
                du = shutil.disk_usage("/content")
                disk_total = du.total / (1024.0 ** 3)
                disk_used = du.used / (1024.0 ** 3)
            except Exception:
                pass

            print("__TELEMETRY__:" + json.dumps({
                "gpu": gpu_name,
                "vu": round(vram_used, 2),
                "vt": round(vram_total, 2),
                "ru": round(ram_used, 2),
                "rt": round(ram_total, 2),
                "du": round(disk_used, 2),
                "dt": round(disk_total, 2),
                "drv": os.path.ismount("/content/drive/MyDrive")
            }), flush=True)
        """.trimIndent()

        val lines = try {
            executeCodeOnKernel(
                session = session,
                code = probeCode,
                timeoutMs = 8_000L,
                allowStdin = false,
                silent = true,
                overrideKernelId = helperKid,
                saveToSession = false
            )
        } catch (_: Exception) {
            helperKernelId = null
            return@withContext null
        }

        val payloadLine = lines.firstOrNull { it.startsWith("__TELEMETRY__:") } ?: run {
            helperKernelId = null
            return@withContext null
        }

        return@withContext try {
            val obj = JSONObject(payloadLine.removePrefix("__TELEMETRY__:"))
            NativeTvTelemetry(
                vramUsedGb = obj.optDouble("vu", 0.0),
                vramTotalGb = obj.optDouble("vt", 0.0),
                ramUsedGb = obj.optDouble("ru", 0.0),
                ramTotalGb = obj.optDouble("rt", 0.0),
                diskUsedGb = obj.optDouble("du", 0.0),
                diskTotalGb = obj.optDouble("dt", 0.0),
                gpuName = obj.optString("gpu", ""),
                driveMounted = if (obj.has("drv")) obj.optBoolean("drv") else null
            )
        } catch (_: Exception) {
            null
        }
    }
}

private fun JSONObject.optStringOrNull(key: String): String? =
    if (has(key) && !isNull(key)) optString(key) else null

private fun JSONArray.toStringList(): List<String> =
    (0 until length()).mapNotNull { optString(it, null) }
