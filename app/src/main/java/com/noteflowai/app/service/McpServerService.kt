package com.noteflowai.app.service

import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import com.noteflowai.app.R
import com.noteflowai.app.data.NetworkModule
import com.noteflowai.app.data.mcp.LocalMcpServer
import com.noteflowai.app.data.mcp.NoteFlowMcpBackend
import com.noteflowai.app.data.settings.SettingsManager
import com.noteflowai.app.util.NotificationHelper
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.net.Inet4Address
import java.net.NetworkInterface

data class McpServerStatus(
    val isRunning: Boolean = false,
    val bindHost: String = "127.0.0.1",
    val port: Int = LocalMcpServer.DEFAULT_PORT,
    val lanIp: String? = null,
    val error: String? = null
) {
    val endpointUrl: String
        get() {
            val host = if (bindHost == "0.0.0.0" && !lanIp.isNullOrBlank()) lanIp else "127.0.0.1"
            return "http://$host:$port/mcp"
        }
}

class McpServerService : Service() {

    private var server: LocalMcpServer? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopServer()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
            else -> startServer()
        }
        return START_NOT_STICKY
    }

    private fun startServer() {
        stopServer()
        val settings = SettingsManager.getInstance(applicationContext)
        val isLocalOnly = NetworkModule.isLocalOnly() || settings.isLocalOnlyModeBlocking
        val allowLan = settings.mcpAllowLanBlocking && !isLocalOnly
        val bindHost = LocalMcpServer.effectiveBindHost(allowLan = allowLan, isLocalOnly = isLocalOnly)
        val port = LocalMcpServer.sanitizePort(settings.mcpServerPortBlocking)
        val token = settings.getOrCreateMcpAuthToken()
        val lanIp = if (allowLan) getDeviceLanIpv4s().firstOrNull() else null

        val notification = buildNotification(bindHost, port, lanIp)
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startForeground(
                    NotificationHelper.NOTIFICATION_ID_MCP_SERVER,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                )
            } else {
                startForeground(NotificationHelper.NOTIFICATION_ID_MCP_SERVER, notification)
            }
        } catch (_: Exception) {
            // Best-effort foreground promotion
        }

        try {
            val srv = LocalMcpServer(
                bindHost = bindHost,
                requestedPort = port,
                authToken = token,
                backend = NoteFlowMcpBackend(applicationContext),
                allowLan = allowLan,
                localLanIpsProvider = { getDeviceLanIpv4s() }
            )
            val boundPort = srv.start()
            server = srv
            _status.value = McpServerStatus(
                isRunning = true,
                bindHost = bindHost,
                port = boundPort,
                lanIp = lanIp,
                error = null
            )
        } catch (e: Exception) {
            _status.value = McpServerStatus(
                isRunning = false,
                bindHost = bindHost,
                port = port,
                lanIp = lanIp,
                error = e.message ?: "Failed to start MCP server"
            )
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    private fun stopServer() {
        runCatching { server?.stop() }
        server = null
        _status.value = McpServerStatus(isRunning = false)
    }

    override fun onDestroy() {
        stopServer()
        super.onDestroy()
    }

    private fun buildNotification(bindHost: String, port: Int, lanIp: String?) =
        NotificationCompat.Builder(this, NotificationHelper.CHANNEL_MCP_SERVER)
            .setSmallIcon(R.drawable.ic_notification_mic)
            .setContentTitle("NoteFlowAI Local MCP Active")
            .setContentText(
                if (bindHost == "0.0.0.0" && !lanIp.isNullOrBlank()) "http://$lanIp:$port/mcp"
                else "http://127.0.0.1:$port/mcp (USB/loopback)"
            )
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .addAction(
                0,
                "Stop",
                PendingIntent.getService(
                    this,
                    401,
                    Intent(this, McpServerService::class.java).apply { action = ACTION_STOP },
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
            )
            .build()

    companion object {
        const val ACTION_START = "com.noteflowai.app.mcp.START"
        const val ACTION_STOP = "com.noteflowai.app.mcp.STOP"

        private val _status = MutableStateFlow(McpServerStatus())
        val status: StateFlow<McpServerStatus> = _status.asStateFlow()

        fun start(context: Context) {
            val intent = Intent(context, McpServerService::class.java).apply { action = ACTION_START }
            context.startForegroundService(intent)
        }

        fun stop(context: Context) {
            val intent = Intent(context, McpServerService::class.java).apply { action = ACTION_STOP }
            runCatching { context.startService(intent) }
        }

        fun getDeviceLanIpv4s(): Set<String> {
            val ips = LinkedHashSet<String>()
            try {
                val ifaces = NetworkInterface.getNetworkInterfaces() ?: return ips
                for (iface in ifaces) {
                    if (!iface.isUp || iface.isLoopback) continue
                    for (addr in iface.inetAddresses) {
                        if (addr is Inet4Address && !addr.isLoopbackAddress) {
                            addr.hostAddress?.let { ips.add(it) }
                        }
                    }
                }
            } catch (_: Exception) {
            }
            return ips
        }
    }
}
