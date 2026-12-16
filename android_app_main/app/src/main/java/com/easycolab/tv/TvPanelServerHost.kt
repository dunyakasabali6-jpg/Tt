package com.easycolab.tv

import android.content.Context
import android.content.Intent
import fi.iki.elonen.NanoHTTPD
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.Locale

object TvPanelPortConfig {
    const val DEFAULT_PORT = 18765
    val FALLBACK_PORTS = intArrayOf(18765, 18766, 18767, 18768, 24865, 24866, 28765)
    const val ACTION_PORT_CHANGED = "com.easycolab.tv.action.PORT_CHANGED"
    const val EXTRA_PORT = "port"

    private fun configFile(context: Context, name: String): File =
        File(File(context.filesDir, "easycolab_secure").apply { mkdirs() }, name)

    fun loadPreferredPort(context: Context): Int {
        val port = runCatching { configFile(context, "preferred_port.txt").readText().trim().toInt() }.getOrNull()
        return port?.takeIf { it in 1024..65535 } ?: DEFAULT_PORT
    }

    fun savePreferredPort(context: Context, port: Int): Int {
        require(port in 1024..65535) { "Port must be between 1024 and 65535." }
        writePort(configFile(context, "preferred_port.txt"), port)
        return port
    }

    fun readActivePort(context: Context): Int? {
        val port = runCatching { configFile(context, "active_port.txt").readText().trim().toInt() }.getOrNull()
        return port?.takeIf { it in 1024..65535 }
    }

    fun writeActivePort(context: Context, port: Int) {
        if (port in 1024..65535) writePort(configFile(context, "active_port.txt"), port)
    }

    fun clearActivePort(context: Context) {
        configFile(context, "active_port.txt").delete()
    }

    private fun writePort(file: File, port: Int) {
        val tmp = File(file.parentFile, "${file.name}.tmp")
        tmp.writeText(port.toString())
        if (!tmp.renameTo(file)) {
            file.writeText(port.toString())
            tmp.delete()
        }
    }
}

object TvNetworkUtils {
    fun getLanIpv4Addresses(): List<String> {
        val results = mutableListOf<Pair<Int, String>>()
        try {
            val ifaces = NetworkInterface.getNetworkInterfaces() ?: return emptyList()
            for (iface in ifaces) {
                if (!iface.isUp || iface.isLoopback || iface.isVirtual) continue
                val name = iface.name.lowercase(Locale.US)
                val priority = when {
                    name.startsWith("eth") -> 0
                    name.startsWith("wlan") -> 1
                    else -> 2
                }
                for (addr in iface.inetAddresses) {
                    if (addr is Inet4Address && !addr.isLoopbackAddress && addr.isSiteLocalAddress) {
                        addr.hostAddress?.let { results.add(priority to it) }
                    }
                }
            }
        } catch (_: Exception) {
        }
        return results.sortedBy { it.first }.map { it.second }.distinct()
    }

    fun primaryPanelUrl(port: Int = TvPanelPortConfig.DEFAULT_PORT): String {
        val ip = getLanIpv4Addresses().firstOrNull() ?: "127.0.0.1"
        return "http://$ip:$port"
    }
}

object TvPanelServerHost {
    private val lock = Any()
    private var server: LocalPanelServer? = null
    private var bridge: ColabPanelBridge? = null
    private val fallbackState = MutableStateFlow(TvPanelUiState(serverRunning = false))

    @Volatile
    var activePort: Int = TvPanelPortConfig.DEFAULT_PORT
        private set

    fun uiState(): StateFlow<TvPanelUiState> =
        synchronized(lock) { bridge?.uiState ?: fallbackState.asStateFlow() }

    fun ensureStarted(context: Context, requestedPort: Int = -1, forceRebind: Boolean = false): Int {
        synchronized(lock) {
            val appContext = context.applicationContext
            val existing = server
            if (existing != null && !forceRebind) {
                val port = existing.listeningPort.takeIf { it > 0 } ?: activePort
                activePort = port
                TvPanelPortConfig.writeActivePort(appContext, port)
                broadcastActivePort(appContext, port)
                return port
            }

            if (existing != null) {
                runCatching { existing.stop() }
                server = null
            }

            val preferred = requestedPort.takeIf { it in 1024..65535 }
                ?: TvPanelPortConfig.loadPreferredPort(appContext)
            val candidates = buildList {
                add(preferred)
                TvPanelPortConfig.FALLBACK_PORTS.filterTo(this) { it != preferred }
                add(0)
            }
            val isNewBridge = bridge == null
            val panelBridge = bridge ?: ColabPanelBridge(appContext).also {
                it.start()
                bridge = it
            }

            var started: LocalPanelServer? = null
            var boundPort = -1
            var lastError: Exception? = null
            for (candidate in candidates) {
                val attempt = LocalPanelServer(appContext, candidate, panelBridge)
                try {
                    attempt.start(NanoHTTPD.SOCKET_READ_TIMEOUT, true)
                    val actualPort = attempt.listeningPort
                    if (actualPort in 1..65535) {
                        started = attempt
                        boundPort = actualPort
                        break
                    }
                    attempt.stop()
                } catch (error: Exception) {
                    lastError = error
                    runCatching { attempt.stop() }
                }
            }

            if (started == null || boundPort <= 0) {
                if (isNewBridge) {
                    panelBridge.shutdown()
                    bridge = null
                }
                TvPanelPortConfig.clearActivePort(appContext)
                throw lastError ?: IllegalStateException("The local HTTP server could not bind to any port.")
            }

            server = started
            activePort = boundPort
            TvPanelPortConfig.writeActivePort(appContext, boundPort)
            broadcastActivePort(appContext, boundPort)
            fallbackState.value = panelBridge.uiState.value
            panelBridge.appendSystemLog(
                if (boundPort == preferred) "Local panel server $boundPort is listening on port "
                else "Preferred port ($preferred) is in use; panel started on $boundPort."
            )
            return boundPort
        }
    }

    fun stop(context: Context? = null) {
        synchronized(lock) {
            runCatching { server?.stop() }
            server = null
            runCatching { bridge?.shutdown() }
            bridge = null
            context?.let { TvPanelPortConfig.clearActivePort(it.applicationContext) }
            fallbackState.value = TvPanelUiState(serverRunning = false)
        }
    }

    private fun broadcastActivePort(context: Context, port: Int) {
        val intent = Intent(TvPanelPortConfig.ACTION_PORT_CHANGED).apply {
            setPackage(context.packageName)
            putExtra(TvPanelPortConfig.EXTRA_PORT, port)
        }
        context.sendBroadcast(intent)
    }
}
