package com.easycolab.tv

import android.content.Context
import fi.iki.elonen.NanoHTTPD
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.Locale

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

    fun primaryPanelUrl(port: Int = 8080): String {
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
    var activePort: Int = 8080
        private set

    fun uiState(): StateFlow<TvPanelUiState> =
        synchronized(lock) { bridge?.uiState ?: fallbackState.asStateFlow() }

    fun ensureStarted(context: Context, port: Int = 8080) {
        synchronized(lock) {
            if (server != null) return
            val appCtx = context.applicationContext
            val panelBridge = ColabPanelBridge(appCtx).also { it.start() }
            val httpServer = LocalPanelServer(appCtx, port, panelBridge)
            httpServer.start(NanoHTTPD.SOCKET_READ_TIMEOUT, true)
            bridge = panelBridge
            server = httpServer
            activePort = port
            fallbackState.value = panelBridge.uiState.value
        }
    }

    fun stop() {
        synchronized(lock) {
            runCatching { server?.stop() }
            server = null
            runCatching { bridge?.shutdown() }
            bridge = null
            fallbackState.value = TvPanelUiState(serverRunning = false)
        }
    }
}
