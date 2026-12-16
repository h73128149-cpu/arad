package com.nexa.vpn

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Intent
import android.app.PendingIntent
import android.content.pm.ServiceInfo
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import libXray.DialerController
import libXray.LibXray
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.CancellationException
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

class NexaVpnService : VpnService() {

    companion object {
        const val ACTION_START = "com.nexa.vpn.START"
        const val ACTION_STOP = "com.nexa.vpn.STOP"
        const val ACTION_SWITCH = "com.nexa.vpn.SWITCH"
        const val ACTION_QUERY_STATE = "com.nexa.vpn.QUERY_STATE"
        const val ACTION_STATUS = "com.nexa.vpn.STATUS"
        const val EXTRA_CONFIG = "config_text"
        const val EXTRA_STATUS = "status"
        const val EXTRA_MESSAGE = "message"
        const val EXTRA_CONNECTED_AT = "connected_at"

        private const val CHANNEL_ID = "nexa_vpn"
        private const val NOTIFICATION_ID = 1001
    }

    private val worker = Executors.newSingleThreadExecutor()
    private val operationGeneration = AtomicInteger(0)

    private var tunInterface: ParcelFileDescriptor? = null
    @Volatile private var isRunning = false
    @Volatile private var isConnecting = false
    @Volatile private var connectedAtMillis = 0L

    private val dialerController = object : DialerController {
        override fun protectFd(fd: Long): Boolean {
            return protect(fd.toInt())
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_QUERY_STATE -> {
                val currentStatus = when {
                    isRunning -> "connected"
                    isConnecting -> "connecting"
                    else -> "disconnected"
                }
                val currentMessage = when (currentStatus) {
                    "connected" -> "VPN is active"
                    "connecting" -> "Connection in progress"
                    else -> "VPN is disconnected"
                }
                publishStatus(currentStatus, currentMessage, connectedAtMillis)
                if (currentStatus == "disconnected") {
                    stopSelf(startId)
                }
            }

            ACTION_STOP -> requestStop()

            ACTION_SWITCH -> {
                val configText = intent.getStringExtra(EXTRA_CONFIG).orEmpty()

                if (configText.isBlank()) {
                    publishStatus("error", "Backup server configuration is empty.")
                } else if (isConnecting) {
                    publishStatus("connecting", "Server change is already in progress.")
                } else {
                    val generation = operationGeneration.incrementAndGet()
                    isConnecting = true
                    startForegroundCompat()

                    worker.execute {
                        startVpn(
                            configText,
                            generation,
                            keepServiceOnFailure = true
                        )
                    }
                }
            }

            ACTION_START -> {
                if (isRunning) {
                    publishStatus("connected", "VPN is already active", connectedAtMillis)
                } else if (isConnecting) {
                    publishStatus("connecting", "Connection in progress")
                } else {
                    val text = intent.getStringExtra(EXTRA_CONFIG).orEmpty()

                    if (text.isBlank()) {
                        publishStatus("error", "No server configuration was provided.")
                        stopSelf()
                    } else {
                        val generation = operationGeneration.incrementAndGet()
                        isConnecting = true
                        startForegroundCompat()

                        worker.execute {
                            startVpn(text, generation)
                        }
                    }
                }
            }
        }

        return START_NOT_STICKY
    }

    private fun requestStop() {
        operationGeneration.incrementAndGet()

        worker.execute {
            stopVpnInternal()
        }
    }

    private fun startForegroundCompat(message: String = "Preparing secure connection") {
        val manager = getSystemService(NotificationManager::class.java)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            manager.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID,
                    "NEXA VPN",
                    NotificationManager.IMPORTANCE_LOW
                )
            )
        }

        val switchIntent = Intent(this, MainActivity::class.java).apply {
            action = MainActivity.ACTION_NOTIFICATION_SWITCH
            flags = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val switchPendingIntent = PendingIntent.getActivity(
            this,
            1002,
            switchIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val stopIntent = Intent(this, NexaVpnService::class.java).apply {
            action = ACTION_STOP
        }
        val stopPendingIntent = PendingIntent.getService(
            this,
            1003,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
            .setContentTitle("NEXA VPN")
            .setContentText(message)
            .setSmallIcon(android.R.drawable.stat_sys_warning)
            .setOngoing(true)
            .addAction(
                Notification.Action.Builder(
                    android.R.drawable.ic_menu_rotate,
                    "Change server",
                    switchPendingIntent
                ).build()
            )
            .addAction(
                Notification.Action.Builder(
                    android.R.drawable.ic_menu_close_clear_cancel,
                    "Disconnect",
                    stopPendingIntent
                ).build()
            )

        val notification = builder.build()
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SYSTEM_EXEMPTED
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun updateNotification(message: String) {
        val manager = getSystemService(NotificationManager::class.java)
        val switchIntent = Intent(this, MainActivity::class.java).apply {
            action = MainActivity.ACTION_NOTIFICATION_SWITCH
            flags = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val switchPendingIntent = PendingIntent.getActivity(
            this, 1002, switchIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stopIntent = Intent(this, NexaVpnService::class.java).apply { action = ACTION_STOP }
        val stopPendingIntent = PendingIntent.getService(
            this, 1003, stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
            .setContentTitle("NEXA VPN")
            .setContentText(message)
            .setSmallIcon(android.R.drawable.stat_sys_warning)
            .setOngoing(true)
            .addAction(Notification.Action.Builder(android.R.drawable.ic_menu_rotate, "Change server", switchPendingIntent).build())
            .addAction(Notification.Action.Builder(android.R.drawable.ic_menu_close_clear_cancel, "Disconnect", stopPendingIntent).build())
        manager.notify(NOTIFICATION_ID, builder.build())
    }

    private fun ensureCurrent(generation: Int) {
        if (operationGeneration.get() != generation) {
            throw CancellationException("Connection attempt was cancelled.")
        }
    }

    private fun startVpn(
        shareText: String,
        generation: Int,
        keepServiceOnFailure: Boolean = false
    ) {
        try {
            ensureCurrent(generation)

            stopXrayQuietly()
            closeTun()
            isRunning = false

            publishStatus("connecting", "Reading server configuration")

            // MainActivity passes the exact tested Xray JSON. Keep support for
            // legacy share links as a fallback for older callers.
            val outbounds = if (shareText.trimStart().startsWith("{")) {
                JSONObject(shareText).optJSONArray("outbounds")
                    ?: throw IllegalStateException("The selected server configuration is invalid.")
            } else {
                val convertRequest = JSONObject().apply {
                    put("apiVersion", 3)
                    put("method", "convertShareLinksToXrayJson")
                    put("payload", JSONObject().put("text", shareText))
                }
                val convertResponse = JSONObject(LibXray.invoke(convertRequest.toString()))
                ensureCurrent(generation)
                if (!convertResponse.optBoolean("success")) {
                    throw IllegalStateException(
                        convertResponse.optString("error", "Could not read server configuration")
                    )
                }
                convertResponse.optJSONObject("data")?.optJSONArray("outbounds")
                    ?: throw IllegalStateException("No supported server was found.")
            }

            if (outbounds.length() == 0) {
                throw IllegalStateException("No supported server was found.")
            }

            val firstOutbound = outbounds.getJSONObject(0)
            firstOutbound.optJSONObject("streamSettings")
                ?.optJSONObject("tlsSettings")
                ?.remove("echConfigList")
            val outboundTag = firstOutbound.optString("tag").ifBlank {
                "proxy"
            }
            firstOutbound.put("tag", outboundTag)

            ensureCurrent(generation)
            publishStatus("connecting", "Creating VPN interface")

            val builder = Builder()
                .setSession("NEXA VPN")
                .setMtu(1500)
                .addAddress("10.111.0.1", 30)
                .addAddress("fd00:1111:2222::1", 126)
                .addRoute("0.0.0.0", 0)
                .addRoute("::", 0)
                .addDnsServer("1.1.1.1")

            tunInterface = builder.establish()
                ?: throw IllegalStateException(
                    "Android could not establish the VPN interface."
                )

            ensureCurrent(generation)

            LibXray.registerDialerController(dialerController)
            LibXray.setDNS(dialerController, "1.1.1.1:53")

            val inbound = JSONObject().apply {
                put("tag", "tun-in")
                put("protocol", "tun")
                put(
                    "settings",
                    JSONObject()
                        .put("name", "NEXA")
                        .put("desc", "NEXA Android VPN")
                        .put("mtu", 1500)
                )
            }

            val config = JSONObject().apply {
                put("log", JSONObject().put("loglevel", "warning"))
                put(
                    "env",
                    JSONObject().put(
                        "xray.tun.fd",
                        tunInterface!!.fd.toString()
                    )
                )
                put("inbounds", JSONArray().put(inbound))
                put("outbounds", outbounds)
                put(
                    "routing",
                    JSONObject().put(
                        "rules",
                        JSONArray().put(
                            JSONObject()
                                .put("type", "field")
                                .put("inboundTag", JSONArray().put("tun-in"))
                                .put("outboundTag", outboundTag)
                        )
                    )
                )
            }

            ensureCurrent(generation)
            publishStatus("connecting", "Starting Xray engine")

            val runRequest = JSONObject().apply {
                put("apiVersion", 3)
                put("method", "runXray")
                put(
                    "payload",
                    JSONObject().put("xrayJson", config.toString())
                )
            }

            val runResponse = JSONObject(
                LibXray.invoke(runRequest.toString())
            )

            ensureCurrent(generation)

            if (!runResponse.optBoolean("success")) {
                android.util.Log.e(
                    "NEXA_VPN",
                    "event=run_xray_rejected response=${runResponse.toString().take(1200)}"
                )
                throw IllegalStateException(
                    runResponse.optString("error", "Xray could not start.")
                )
            }

            android.util.Log.i("NEXA_VPN", "event=run_xray_success")
            isRunning = true
            isConnecting = false
            connectedAtMillis = System.currentTimeMillis()
            publishStatus(
                "connected",
                if (keepServiceOnFailure) "Backup server connected"
                else "VPN engine started",
                connectedAtMillis
            )

        } catch (e: Exception) {
            stopXrayQuietly()
            closeTun()
            isRunning = false
            isConnecting = false
            connectedAtMillis = 0L

            if (operationGeneration.get() == generation) {
                val message = if (e is CancellationException) {
                    "Connection cancelled."
                } else {
                    e.message ?: "Connection failed."
                }

                android.util.Log.e("NEXA_VPN", "event=start_failed message=$message", e)
                publishStatus("error", message)
                if (!keepServiceOnFailure) {
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                }
            }
        }
    }

    private fun stopVpnInternal() {
        stopXrayQuietly()
        closeTun()
        isRunning = false
        isConnecting = false
        connectedAtMillis = 0L

        publishStatus("disconnected", "VPN disconnected", 0L)
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun stopXrayQuietly() {
        try {
            val request = JSONObject()
                .put("apiVersion", 3)
                .put("method", "stopXray")
                .put("payload", JSONObject())

            LibXray.invoke(request.toString())
        } catch (_: Exception) {
        }

        try {
            LibXray.resetDNS()
        } catch (_: Exception) {
        }
    }

    private fun closeTun() {
        try {
            tunInterface?.close()
        } catch (_: Exception) {
        }

        tunInterface = null
    }

    private fun publishStatus(
        status: String,
        message: String,
        connectedAt: Long = connectedAtMillis
    ) {
        if (isRunning || isConnecting) updateNotification(message)
        sendBroadcast(
            Intent(ACTION_STATUS)
                .setPackage(packageName)
                .putExtra(EXTRA_STATUS, status)
                .putExtra(EXTRA_MESSAGE, message)
                .putExtra(EXTRA_CONNECTED_AT, connectedAt)
        )
    }

    override fun onRevoke() {
        requestStop()
        super.onRevoke()
    }

    override fun onDestroy() {
        operationGeneration.incrementAndGet()
        worker.shutdownNow()
        super.onDestroy()
    }
}



