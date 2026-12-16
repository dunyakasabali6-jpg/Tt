package com.easycolab.tv

import android.content.Context
import android.os.SystemClock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

data class TvPanelUiState(
    val serverRunning: Boolean = false,
    val loggedIn: Boolean = false,
    val email: String = "",
    val connected: Boolean = false,
    val waking: Boolean = false,
    val gpu: String = "",
    val vramUsed: Double = 0.0,
    val vramTotal: Double = 0.0,
    val ramUsed: Double = 0.0,
    val ramTotal: Double = 0.0,
    val diskUsed: Double = 0.0,
    val diskTotal: Double = 0.0,
    val driveState: String = "off",
    val msg: String = ""
)

class ColabPanelBridge(context: Context) : LocalPanelServer.PanelBridge {

    private class MonotonicLogQueue(private val maxCapacity: Int = 300) {
        private val lock = Any()
        private val items = ArrayDeque<String>()
        private var baseOffset = 0

        fun append(line: String): Int = synchronized(lock) {
            items.addLast(line)
            while (items.size > maxCapacity) {
                items.removeFirst()
                baseOffset += 1
            }
            baseOffset + items.size
        }

        fun readSince(since: Int): Pair<Int, List<String>> = synchronized(lock) {
            val next = baseOffset + items.size
            if (items.isEmpty()) return@synchronized next to emptyList()
            val start = (since - baseOffset).coerceIn(0, items.size)
            val list = ArrayList<String>(items.size - start)
            for (i in start until items.size) list.add(items[i])
            next to list
        }
    }

    private class ByteBoundedEventQueue(
        private val maxCount: Int = 150,
        private val maxTotalChars: Int = 4 * 1024 * 1024
    ) {
        private val lock = Any()
        private data class Entry(val json: JSONObject, val charLen: Int)
        private val items = ArrayDeque<Entry>()
        private var baseOffset = 0
        private var totalChars = 0

        fun append(event: JSONObject): Int = synchronized(lock) {
            val serializedLen = event.toString().length
            items.addLast(Entry(event, serializedLen))
            totalChars += serializedLen
            while (items.size > maxCount || (items.size > 1 && totalChars > maxTotalChars)) {
                val removed = items.removeFirst()
                totalChars -= removed.charLen
                baseOffset += 1
            }
            baseOffset + items.size
        }

        fun readSince(since: Int): Pair<Int, List<JSONObject>> = synchronized(lock) {
            val next = baseOffset + items.size
            if (items.isEmpty()) return@synchronized next to emptyList()
            val start = (since - baseOffset).coerceIn(0, items.size)
            val list = ArrayList<JSONObject>(items.size - start)
            for (i in start until items.size) list.add(items[i].json)
            next to list
        }
    }

    private data class PanelStateSnapshot(
        val loggedIn: Boolean = false,
        val email: String = "",
        val connected: Boolean = false,
        val waking: Boolean = false,
        val gpuType: String = "",
        val gpuDisplay: String = "",
        val model: String = "",
        val msg: String = "Sign in with Google or select T4 / CPU to start.",
        val vramUsed: Double = 0.0,
        val vramTotal: Double = 0.0,
        val ramUsed: Double = 0.0,
        val ramTotal: Double = 0.0,
        val diskUsed: Double = 0.0,
        val diskTotal: Double = 0.0,
        val connectedAtMs: Long = 0L,
        val idleTimeoutSec: Long = 5400L,
        val lastActivityMs: Long = 0L,
        val vms: Int = 0,
        val driveState: String = "off",
        val drivePath: String = "/content/drive/MyDrive",
        val driveNote: String = "Mounted automatically after startup."
    )

    private data class QueuedCell(val cellId: Int, val code: String)

    private val appContext = context.applicationContext
    private val nativeBridge = ColabNativeBridge.getInstance(appContext)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val logQueue = MonotonicLogQueue(maxCapacity = 300)
    private val eventQueue = ByteBoundedEventQueue(maxCount = 150, maxTotalChars = 4 * 1024 * 1024)
    private val stateLock = Any()
    private val wakeLock = Any()
    private val execLock = Any()
    // A status request wakes telemetry immediately without polling the runtime while nobody is watching.
    private val statusRequestSignal = Channel<Unit>(Channel.CONFLATED)
    private val lastStatusRequestElapsedMs = AtomicLong(0L)

    private val pendingQueue = ArrayDeque<QueuedCell>()
    private val pendingUploads = ConcurrentHashMap<String, MutableList<String>>()

    @Volatile private var state = PanelStateSnapshot()
    private val _uiState = MutableStateFlow(TvPanelUiState(serverRunning = true))
    val uiState: StateFlow<TvPanelUiState> = _uiState.asStateFlow()

    @Volatile private var wakeJob: Job? = null
    @Volatile private var driveMountJob: Job? = null
    private var monitorJob: Job? = null
    private var telemetryJob: Job? = null
    private var execRunnerJob: Job? = null
    private var activeCellId: Int? = null
    private var execCounter = 0

    fun start() {
        if (monitorJob?.isActive != true) {
            monitorJob = scope.launch {
                runCatching { syncFromColab(logChanges = true) }
                var tick = 0
                while (isActive) {
                    delay(40_000L)
                    tick += 1
                    val cur = snapshot()
                    if (cur.waking) continue
                    if (cur.connected) {
                        val alive = runCatching { nativeBridge.keepaliveTvRuntime() }.getOrDefault(false)
                        if (!alive || tick % 3 == 0) runCatching { syncFromColab(logChanges = !alive) }
                    } else if (cur.loggedIn && tick % 2 == 0) {
                        runCatching { syncFromColab(logChanges = false) }
                    }
                }
            }
        }

        if (telemetryJob?.isActive != true) {
            telemetryJob = scope.launch {
                var lastTelemetryPollElapsedMs = 0L
                while (isActive) {
                    val now = SystemClock.elapsedRealtime()
                    val lastRequest = lastStatusRequestElapsedMs.get()
                    val statusRecentlyRequested = lastRequest > 0L && now - lastRequest <= 15_000L
                    val cur = snapshot()

                    if (cur.connected && !cur.waking && statusRecentlyRequested) {
                        val untilNextPoll = (5_000L - (now - lastTelemetryPollElapsedMs)).coerceAtLeast(0L)
                        if (untilNextPoll > 0L) {
                            // New requests may wake this wait, but the 5 s poll ceiling is preserved.
                            withTimeoutOrNull(untilNextPoll) { statusRequestSignal.receive() }
                            continue
                        }

                        val tel = runCatching { nativeBridge.pollTvTelemetry() }.getOrNull()
                        lastTelemetryPollElapsedMs = SystemClock.elapsedRealtime()
                        if (tel != null) {
                            updateState { s ->
                                val resolvedGpu = when {
                                    tel.gpuName.isBlank() -> s.gpuDisplay.ifEmpty { "CPU" }
                                    tel.gpuName.startsWith("NVIDIA", ignoreCase = true) -> tel.gpuName
                                    else -> "NVIDIA ${tel.gpuName}"
                                }
                                val resolvedDrive = when {
                                    s.driveState == "wait" -> "wait"
                                    tel.driveMounted == true -> "on"
                                    tel.driveMounted == false && s.driveState == "on" -> "off"
                                    else -> s.driveState
                                }
                                s.copy(
                                    gpuDisplay = resolvedGpu,
                                    vramUsed = tel.vramUsedGb,
                                    vramTotal = tel.vramTotalGb,
                                    ramUsed = tel.ramUsedGb,
                                    ramTotal = tel.ramTotalGb,
                                    diskUsed = tel.diskUsedGb,
                                    diskTotal = tel.diskTotalGb,
                                    driveState = resolvedDrive
                                )
                            }
                        }
                    } else {
                        // Idle: no Jupyter WebSocket/telemetry work. A /api/status call wakes us immediately.
                        withTimeoutOrNull(40_000L) { statusRequestSignal.receive() }
                    }
                }
            }
        }
    }

    fun shutdown() {
        wakeJob?.cancel()
        driveMountJob?.cancel()
        execRunnerJob?.cancel()
        monitorJob?.cancel()
        telemetryJob?.cancel()
        pendingUploads.clear()
        nativeBridge.clearAllPendingStdin()
        scope.cancel()
    }

    override fun getStatusJson(): JSONObject {
        lastStatusRequestElapsedMs.set(SystemClock.elapsedRealtime())
        statusRequestSignal.trySend(Unit)
        val cur = snapshot()
        val now = System.currentTimeMillis()
        val uptimeSec = if (cur.connected && cur.connectedAtMs > 0L) ((now - cur.connectedAtMs) / 1000L).coerceAtLeast(0L) else 0L
        val idleRemaining = if (cur.connected && cur.lastActivityMs > 0L) (cur.idleTimeoutSec - (now - cur.lastActivityMs) / 1000L).coerceAtLeast(0L) else 0L

        return JSONObject().apply {
            put("loggedIn", cur.loggedIn)
            put("connected", cur.connected)
            put("waking", cur.waking)
            put("gpu", if (cur.connected) cur.gpuDisplay else "")
            put("model", if (cur.connected) cur.model else "")
            put("msg", cur.msg)
            put("vram", JSONObject().put("used", cur.vramUsed).put("total", cur.vramTotal))
            put("ram", JSONObject().put("used", cur.ramUsed).put("total", cur.ramTotal))
            put("disk", JSONObject().put("used", cur.diskUsed).put("total", cur.diskTotal))
            put("uptime", uptimeSec)
            put("idle", idleRemaining)
            put("vms", cur.vms)
            put("serverUrl", "")
            put("customOAuth", nativeBridge.hasCustomOAuthConfig())
            put("fullDriveScope", nativeBridge.hasFullDriveScope())
            put("drive", JSONObject().put("state", cur.driveState).put("path", cur.drivePath).put("note", cur.driveNote))
        }
    }

    override fun getLogsJson(since: Int): JSONObject {
        val (next, lines) = logQueue.readSince(since)
        return JSONObject().put("next", next).put("lines", JSONArray(lines))
    }

    override fun getEventsJson(since: Int): JSONObject {
        val (next, events) = eventQueue.readSince(since)
        return JSONObject().put("next", next).put("events", JSONArray(events))
    }

    override fun listFilesJson(path: String): JSONObject {
        val cur = snapshot()
        if (!cur.connected || cur.waking) {
            return JSONObject()
                .put("connected", false)
                .put("path", path.trim('/').ifEmpty { "content" })
                .put("files", JSONArray())
        }
        val (resolvedPath, entries) = runBlocking {
            withTimeout(20_000L) { nativeBridge.listTvWorkspaceFiles(path) }
        }
        val files = JSONArray()
        for (entry in entries) {
            files.put(
                JSONObject()
                    .put("name", entry.name)
                    .put("path", entry.path)
                    .put("type", entry.type)
                    .put("size", entry.size)
                    .put("lastModified", entry.lastModified)
            )
        }
        return JSONObject()
            .put("connected", true)
            .put("path", resolvedPath)
            .put("files", files)
    }

    override fun downloadFile(path: String): LocalPanelServer.DownloadedFile {
        val cur = snapshot()
        check(cur.connected && !cur.waking) { "Start Colab from the Overview tab first." }
        val file = runBlocking {
            withTimeout(60_000L) { nativeBridge.downloadTvWorkspaceFile(path) }
        }
        touchActivity()
        return LocalPanelServer.DownloadedFile(file.name, file.mimeType, file.bytes)
    }

    fun appendSystemLog(line: String) {
        if (line.isNotBlank()) logQueue.append(line)
    }

    override fun startOAuth(hostHeader: String?): JSONObject = runBlocking {
        val session = withTimeout(15_000L) { nativeBridge.generateAuthSession(hostHeader = hostHeader) }
        logQueue.append("Google OAuth sign-in link created.")
        JSONObject().put("authUrl", session.authUrl)
    }

    override fun submitOAuthCode(code: String): JSONObject {
        val trimmed = code.trim()
        require(trimmed.isNotEmpty()) { "Authorization code cannot be empty." }
        val auth = runBlocking { withTimeout(25_000L) { nativeBridge.exchangeAuthCode(trimmed) } }
        if (!auth.loggedIn) {
            val err = auth.error ?: "Google authorization code could not be verified."
            logQueue.append("OAuth error: $err")
            throw IllegalStateException(err)
        }
        updateState {
            it.copy(loggedIn = true, email = auth.email, vms = auth.activeAssignments, msg = buildReadyMsg(auth.email, auth.error))
        }
        logQueue.append(if (auth.email.isNotEmpty()) "Google account connected: ${auth.email}" else "Google account connected.")
        scope.launch { runCatching { syncFromColab(logChanges = true) } }
        return JSONObject().put("ok", 1).put("email", auth.email)
    }

    override fun saveCustomOAuth(rawJson: String): JSONObject {
        val enabled = runBlocking { nativeBridge.saveCustomOAuthJson(rawJson) }
        val reloginRequired = snapshot().loggedIn && (enabled != nativeBridge.hasFullDriveScope())
        if (reloginRequired) {
            runBlocking { nativeBridge.logout() }
            updateState {
                it.copy(
                    loggedIn = false,
                    email = "",
                    connected = false,
                    vms = 0,
                    driveState = "off",
                    driveNote = "Reconnect your Google account for the new OAuth client.",
                    msg = "Reconnect your Google account."
                )
            }
        }
        logQueue.append(if (enabled) "Custom OAuth JSON saved." else "Reset to the default OAuth client.")
        return JSONObject().put("ok", 1).put("customOAuth", enabled).put("reloginRequired", reloginRequired)
    }

    override fun wakeRuntime(gpu: String): JSONObject {
        val targetGpu = if (gpu.equals("CPU", ignoreCase = true)) "CPU" else "T4"
        synchronized(wakeLock) {
            val cur = snapshot()
            check(cur.loggedIn) { "Sign in with Google first." }
            check(!cur.waking) { "The runtime is already starting." }
            check(!cur.connected) { "An active Colab runtime is already connected." }
            updateState { it.copy(waking = true, gpuType = targetGpu, msg = "$targetGpu runtime is starting…") }
        }

        logQueue.append("Colab account: $targetGpu runtime is starting…")
        wakeJob = scope.launch {
            try {
                val info = nativeBridge.wakeJupyterRuntime(targetGpu) { line -> logQueue.append(line) }
                val now = System.currentTimeMillis()
                val isCpu = info.accelerator.equals("CPU", ignoreCase = true)
                val gpuLabel = if (isCpu) "CPU" else "NVIDIA Tesla ${info.accelerator}"
                updateState {
                    it.copy(
                        waking = false,
                        connected = true,
                        gpuType = if (isCpu) "CPU" else info.accelerator,
                        gpuDisplay = gpuLabel,
                        model = buildConnectedModelLabel(it.email, info.endpoint),
                        vramUsed = 0.0,
                        vramTotal = if (isCpu) 0.0 else 15.0,
                        connectedAtMs = now,
                        lastActivityMs = now,
                        vms = maxOf(1, it.vms),
                        driveState = "wait",
                        driveNote = "Connecting Google Drive…",
                        msg = "Runtime ready ($gpuLabel)"
                    )
                }
                logQueue.append("Server and Python 3 kernel ready ($gpuLabel · ${info.endpoint}).")
                launchDriveMount(forceRemount = false)
            } catch (e: CancellationException) {
                updateState { it.copy(waking = false, msg = buildReadyMsg(it.email, "Startup canceled.")) }
                throw e
            } catch (e: Exception) {
                val errMsg = e.message ?: "Startup failed."
                logQueue.append("Startup error: $errMsg")
                updateState { it.copy(waking = false, connected = false, msg = errMsg) }
                runCatching { syncFromColab(logChanges = false) }
            }
        }
        return JSONObject().put("ok", 1)
    }

    override fun disconnectRuntime(): JSONObject {
        wakeJob?.cancel()
        wakeJob = null
        driveMountJob?.cancel()
        driveMountJob = null
        cancelPendingExecutions("Colab disconnected.")
        pendingUploads.clear()
        logQueue.append("Releasing active Colab runtimes…")
        val stopped = runBlocking {
            withTimeout(25_000L) { nativeBridge.unassignTvRuntimes { line -> logQueue.append(line) } }
        }
        updateState {
            it.copy(
                waking = false,
                connected = false,
                gpuType = "",
                gpuDisplay = "",
                model = "",
                vramUsed = 0.0,
                vramTotal = 0.0,
                ramUsed = 0.0,
                ramTotal = 0.0,
                diskUsed = 0.0,
                diskTotal = 0.0,
                connectedAtMs = 0L,
                lastActivityMs = 0L,
                vms = 0,
                driveState = "off",
                driveNote = "Mounted automatically after startup.",
                msg = buildReadyMsg(it.email)
            )
        }
        logQueue.append("All runtimes released ($stopped).")
        return JSONObject().put("ok", 1).put("stopped", stopped)
    }

    override fun mountDrive(): JSONObject {
        val cur = snapshot()
        check(cur.connected && !cur.waking) { "Start Colab from the Overview tab first." }
        launchDriveMount(forceRemount = true)
        touchActivity()
        return JSONObject().put("ok", 1)
    }

    override fun execCell(cellId: Int, code: String): JSONObject {
        val cur = snapshot()
        check(cur.connected && !cur.waking) { "Start Colab from the Overview tab first." }
        synchronized(execLock) {
            pendingQueue.addLast(QueuedCell(cellId, code))
            if (execRunnerJob?.isActive != true) {
                execRunnerJob = scope.launch { processExecQueue() }
            }
        }
        touchActivity()
        return JSONObject().put("ok", 1)
    }

    override fun interruptKernel(): JSONObject {
        val cur = snapshot()
        check(cur.connected) { "Aktif Colab oturumu yok." }
        val dropped = mutableListOf<QueuedCell>()
        synchronized(execLock) {
            while (pendingQueue.isNotEmpty()) dropped.add(pendingQueue.removeFirst())
        }
        for (q in dropped) eventQueue.append(JSONObject().put("t", "done").put("cell", q.cellId).put("ok", false))
        runBlocking { withTimeout(15_000L) { nativeBridge.interruptTvKernel() } }
        logQueue.append("Interrupt signal sent to the kernel.")
        touchActivity()
        return JSONObject().put("ok", 1)
    }

    override fun restartKernel(): JSONObject {
        val cur = snapshot()
        check(cur.connected) { "Aktif Colab oturumu yok." }
        cancelPendingExecutions("Kernel restarted.")
        pendingUploads.clear()
        runBlocking { withTimeout(45_000L) { nativeBridge.restartTvKernel() } }
        synchronized(execLock) { execCounter = 0 }
        logQueue.append("Python 3 kernel restarted.")
        touchActivity()
        return JSONObject().put("ok", 1)
    }

    override fun sendInput(id: String, value: String): JSONObject {
        val reqId = id.trim()
        require(reqId.isNotEmpty()) { "Response ID cannot be empty." }
        val sent = nativeBridge.sendStdinReply(reqId, value)
        eventQueue.append(JSONObject().put("t", "needdone").put("id", reqId))
        check(sent) { "No active cell is waiting for input." }
        touchActivity()
        return JSONObject().put("ok", 1)
    }

    override fun uploadFile(
        reqId: String,
        fileName: String,
        bodyStream: InputStream,
        contentLength: Long
    ): JSONObject {
        val tmpFile = File.createTempFile("ec_up_", ".tmp", appContext.cacheDir)
        try {
            copyExactBytes(bodyStream, contentLength, tmpFile)
            val cur = snapshot()
            check(cur.connected && !cur.waking) { "Start Colab from the Overview tab first." }

            val safeName = sanitizeFileName(fileName)
            val copyDrive = (cur.driveState == "on")
            val result = runBlocking {
                withTimeout(180_000L) { nativeBridge.uploadTvFileToWorkspace(tmpFile, safeName, copyDrive) }
            }
            if (reqId.isNotBlank() && reqId != "manual") {
                pendingUploads.computeIfAbsent(reqId) { mutableListOf() }.let { list ->
                    synchronized(list) { list.add(result.workspacePath) }
                }
            }
            logQueue.append("File uploaded: ${result.workspacePath}")
            if (result.drivePath != null) logQueue.append("Drive copy written: ${result.drivePath}")
            else if (result.driveError != null) logQueue.append("Drive copy skipped: ${result.driveError}")
            touchActivity()
            return JSONObject().put("ok", 1).put("path", result.workspacePath).put("drivePath", result.drivePath ?: "")
        } finally {
            tmpFile.delete()
        }
    }

    override fun uploadDone(reqId: String, cancel: Boolean): JSONObject {
        if (reqId.isBlank() || reqId == "manual") {
            touchActivity()
            return JSONObject().put("ok", 1)
        }
        val uploadedList = pendingUploads.remove(reqId)?.let { list -> synchronized(list) { list.toList() } } ?: emptyList()
        val payload = JSONObject().put("cancel", cancel).put("files", JSONArray(uploadedList)).toString()
        val sent = nativeBridge.sendStdinReply(reqId, payload)
        eventQueue.append(JSONObject().put("t", "needdone").put("id", reqId))
        if (!cancel) check(sent) { "No active cell is waiting for files." }
        touchActivity()
        return JSONObject().put("ok", 1)
    }

    private fun launchDriveMount(forceRemount: Boolean) {
        driveMountJob?.cancel()
        updateState { it.copy(driveState = "wait", driveNote = "Connecting Google Drive (/content/drive/MyDrive)…") }
        driveMountJob = scope.launch {
            try {
                val busyWithCell = synchronized(execLock) { activeCellId != null || execRunnerJob?.isActive == true }
                val res = nativeBridge.mountTvDrive(forceRemount = forceRemount, useHelperKernel = busyWithCell) { line ->
                    logQueue.append(line)
                }
                updateState { it.copy(driveState = res.state, drivePath = res.path, driveNote = res.note) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val err = e.message ?: "Drive mounting error"
                logQueue.append("Drive error: $err")
                updateState { it.copy(driveState = "err", driveNote = err) }
            }
        }
    }

    private suspend fun processExecQueue() {
        while (true) {
            val task = synchronized(execLock) {
                if (pendingQueue.isEmpty()) {
                    execRunnerJob = null
                    return
                }
                pendingQueue.removeFirst().also { activeCellId = it.cellId }
            }
            executeSingleCell(task)
            synchronized(execLock) { activeCellId = null }
        }
    }

    private suspend fun executeSingleCell(task: QueuedCell) {
        val cellId = task.cellId
        val n = synchronized(execLock) { ++execCounter }
        eventQueue.append(JSONObject().put("t", "start").put("cell", cellId).put("n", n))
        if (task.code.isBlank()) {
            eventQueue.append(JSONObject().put("t", "done").put("cell", cellId).put("ok", true))
            return
        }
        var doneEmitted = false
        try {
            nativeBridge.executeTvCellOnKernel(task.code) { ev ->
                when (ev) {
                    is KernelStreamEvent.Stream -> eventQueue.append(
                        JSONObject().put("t", "stream").put("cell", cellId).put("name", ev.name).put("text", ev.text)
                    )
                    is KernelStreamEvent.Display -> eventQueue.append(
                        JSONObject().put("t", if (ev.isResult) "result" else "display").put("cell", cellId).put("data", ev.data)
                    )
                    is KernelStreamEvent.Error -> eventQueue.append(
                        JSONObject().put("t", "error").put("cell", cellId).put("ename", ev.ename).put("evalue", ev.evalue).put("tb", JSONArray(ev.traceback))
                    )
                    is KernelStreamEvent.InputRequest -> {
                        if (ev.prompt.startsWith("__EASYCOLAB_UPLOAD__:")) {
                            val meta = runCatching { JSONObject(ev.prompt.removePrefix("__EASYCOLAB_UPLOAD__:")) }.getOrNull() ?: JSONObject()
                            eventQueue.append(
                                JSONObject().put("t", "need").put("id", ev.requestId).put("cell", cellId).put("kind", "upload")
                                    .put("prompt", meta.optString("prompt", "Select one or more files"))
                                    .put("multiple", meta.optBoolean("multiple", true))
                            )
                        } else {
                            eventQueue.append(
                                JSONObject().put("t", "need").put("id", ev.requestId).put("cell", cellId).put("kind", "input")
                                    .put("prompt", ev.prompt)
                                    .put("password", ev.password)
                            )
                        }
                    }
                    is KernelStreamEvent.StdinCleared -> {
                        for (id in ev.requestIds) {
                            pendingUploads.remove(id)
                            eventQueue.append(JSONObject().put("t", "needdone").put("id", id))
                        }
                    }
                    is KernelStreamEvent.Finished -> if (!doneEmitted) {
                        doneEmitted = true
                        eventQueue.append(JSONObject().put("t", "done").put("cell", cellId).put("ok", ev.ok))
                    }
                }
            }
            if (!doneEmitted) {
                doneEmitted = true
                eventQueue.append(JSONObject().put("t", "done").put("cell", cellId).put("ok", true))
            }
        } catch (e: CancellationException) {
            if (!doneEmitted) {
                doneEmitted = true
                eventQueue.append(JSONObject().put("t", "error").put("cell", cellId).put("ename", "KeyboardInterrupt").put("evalue", "Operation stopped").put("tb", JSONArray(listOf("Operation stopped"))))
                eventQueue.append(JSONObject().put("t", "done").put("cell", cellId).put("ok", false))
            }
        } catch (e: Exception) {
            if (!doneEmitted) {
                doneEmitted = true
                val msg = e.message ?: "Cell execution error"
                eventQueue.append(JSONObject().put("t", "error").put("cell", cellId).put("ename", "RuntimeError").put("evalue", msg).put("tb", JSONArray(listOf(msg))))
                eventQueue.append(JSONObject().put("t", "done").put("cell", cellId).put("ok", false))
            }
        } finally {
            touchActivity()
        }
    }

    private fun cancelPendingExecutions(reason: String) {
        val jobToCancel: Job?
        val dropped = mutableListOf<QueuedCell>()
        synchronized(execLock) {
            jobToCancel = execRunnerJob
            execRunnerJob = null
            while (pendingQueue.isNotEmpty()) dropped.add(pendingQueue.removeFirst())
        }
        runBlocking { withTimeoutOrNull(3_000L) { jobToCancel?.cancelAndJoin() } }
        for (clearedId in nativeBridge.clearAllPendingStdin()) {
            pendingUploads.remove(clearedId)
            eventQueue.append(JSONObject().put("t", "needdone").put("id", clearedId))
        }
        for (q in dropped) {
            eventQueue.append(JSONObject().put("t", "error").put("cell", q.cellId).put("ename", "Cancelled").put("evalue", reason).put("tb", JSONArray(listOf(reason))))
            eventQueue.append(JSONObject().put("t", "done").put("cell", q.cellId).put("ok", false))
        }
    }

    private suspend fun syncFromColab(logChanges: Boolean) {
        val snap = nativeBridge.inspectTvAccountAndAssignments()
        val prev = snapshot()
        if (prev.waking) return

        if (!snap.loggedIn) {
            updateState {
                it.copy(
                    loggedIn = false, email = "", connected = false, gpuType = "", gpuDisplay = "", model = "",
                    vms = 0, vramUsed = 0.0, vramTotal = 0.0, connectedAtMs = 0L, lastActivityMs = 0L,
                    msg = "Sign in with Google."
                )
            }
            return
        }

        val rt = snap.activeRuntime
        if (rt != null) {
            val isCpu = rt.accelerator.equals("CPU", ignoreCase = true)
            val gpuLabel = if (isCpu) "CPU" else "NVIDIA Tesla ${rt.accelerator}"
            val now = System.currentTimeMillis()
            updateState {
                it.copy(
                    loggedIn = true, email = snap.email, connected = true,
                    gpuType = if (isCpu) "CPU" else rt.accelerator,
                    gpuDisplay = if (it.gpuDisplay.isNotBlank() && it.connected) it.gpuDisplay else gpuLabel,
                    model = buildConnectedModelLabel(snap.email, rt.endpoint),
                    vramTotal = if (isCpu) 0.0 else if (it.vramTotal > 0.0) it.vramTotal else 15.0,
                    connectedAtMs = if (it.connected && it.connectedAtMs > 0L) it.connectedAtMs else now,
                    lastActivityMs = if (it.connected && it.lastActivityMs > 0L) it.lastActivityMs else now,
                    vms = maxOf(1, snap.activeAssignments),
                    msg = "Runtime ready ($gpuLabel)"
                )
            }
            if (logChanges && !prev.connected) logQueue.append("Active Colab runtime detected ($gpuLabel · ${rt.endpoint}).")
        } else {
            updateState {
                it.copy(
                    loggedIn = true, email = snap.email, connected = false, gpuType = "", gpuDisplay = "", model = "",
                    vramUsed = 0.0, vramTotal = 0.0, ramUsed = 0.0, ramTotal = 0.0, diskUsed = 0.0, diskTotal = 0.0,
                    connectedAtMs = 0L, lastActivityMs = 0L, vms = snap.activeAssignments,
                    msg = buildReadyMsg(snap.email, snap.error)
                )
            }
            if (logChanges && prev.connected) logQueue.append("Colab runtime stopped.")
        }
    }

    private fun copyExactBytes(input: InputStream, contentLength: Long, dest: File) {
        val buf = ByteArray(16 * 1024)
        FileOutputStream(dest).use { out ->
            if (contentLength >= 0L) {
                var remaining = contentLength
                while (remaining > 0L) {
                    val toRead = minOf(buf.size.toLong(), remaining).toInt()
                    val n = input.read(buf, 0, toRead)
                    if (n <= 0) break
                    out.write(buf, 0, n)
                    remaining -= n
                }
            } else {
                while (true) {
                    val n = input.read(buf)
                    if (n <= 0) break
                    out.write(buf, 0, n)
                }
            }
        }
    }

    private fun sanitizeFileName(rawName: String): String {
        val base = rawName.substringAfterLast('/').substringAfterLast('\\').trim()
        val cleaned = base.replace(Regex("[\\u0000-\\u001F]"), "").replace("..", ".")
        return if (cleaned.isBlank() || cleaned == "." || cleaned == "..") "file.bin" else cleaned
    }

    private fun touchActivity() {
        updateState { if (it.connected) it.copy(lastActivityMs = System.currentTimeMillis()) else it }
    }

    private fun buildReadyMsg(email: String, note: String? = null): String {
        val base = if (email.isNotEmpty()) "Account: $email · Select T4 or CPU to start." else "Choose T4 or CPU to start."
        return if (!note.isNullOrBlank()) "$base ($note)" else base
    }

    private fun buildConnectedModelLabel(email: String, endpoint: String): String =
        if (email.isNotEmpty()) "$email · $endpoint" else endpoint

    private fun snapshot(): PanelStateSnapshot = synchronized(stateLock) { state }

    private inline fun updateState(transform: (PanelStateSnapshot) -> PanelStateSnapshot) {
        val next = synchronized(stateLock) {
            state = transform(state)
            state
        }
        _uiState.value = TvPanelUiState(
            serverRunning = true,
            loggedIn = next.loggedIn,
            email = next.email,
            connected = next.connected,
            waking = next.waking,
            gpu = next.gpuDisplay,
            vramUsed = next.vramUsed,
            vramTotal = next.vramTotal,
            ramUsed = next.ramUsed,
            ramTotal = next.ramTotal,
            diskUsed = next.diskUsed,
            diskTotal = next.diskTotal,
            driveState = next.driveState,
            msg = next.msg
        )
    }
}
