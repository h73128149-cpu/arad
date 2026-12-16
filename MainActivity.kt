package com.nexa.vpn

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.BarChart
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material.icons.filled.Autorenew
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Shield
import androidx.compose.material.icons.filled.PowerSettingsNew
import androidx.compose.material.icons.filled.Update
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Language
import androidx.compose.material.icons.filled.DarkMode
import androidx.compose.material.icons.filled.LightMode
import androidx.compose.material.icons.filled.Speed
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material.icons.filled.Lock



import com.nexa.vpn.BuildConfig
import android.app.AlertDialog
import android.net.Uri
import android.Manifest
import android.content.pm.PackageManager
import com.google.firebase.messaging.FirebaseMessaging
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.VpnService
import android.net.TrafficStats
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import libXray.LibXray
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import kotlinx.coroutines.delay

private const val SUBSCRIPTION_URL =
    "https://ckhj.king-hesam-abedini.workers.dev/subb/irnexa%20user"

private val Night = Color(0xFF080D19)
private val Panel = Color(0xFF111E32)
private val Cyan = Color(0xFF43D9E8)
private val Blue = Color(0xFF247FE3)

private data class ServerCandidate(
    val link: String,
    val xrayJson: String,
    val tag: String,
    val delayMs: Long = 0L
)


private fun serverFingerprint(link: String): String {
    val digest = java.security.MessageDigest
        .getInstance("SHA-256")
        .digest(link.toByteArray(Charsets.UTF_8))

    return digest.take(6).joinToString("") {
        "%02x".format(it.toInt() and 0xff)
    }
}

private fun serverEndpoint(xrayJson: String): String {
    return try {
        val root = JSONObject(xrayJson)
        val outbound = root.optJSONArray("outbounds")?.optJSONObject(0)
            ?: return "endpoint=unknown"

        val settings = outbound.optJSONObject("settings")
        val server = settings?.optJSONArray("vnext")?.optJSONObject(0)
            ?: settings?.optJSONArray("servers")?.optJSONObject(0)
            ?: settings

        val stream = outbound.optJSONObject("streamSettings")
        val tls = stream?.optJSONObject("tlsSettings")
        val ws = stream?.optJSONObject("wsSettings")
        val wsHeaders = ws?.optJSONObject("headers")
        val wsPath = ws?.optString("path").orEmpty()
        val wsHost = wsHeaders?.optString("Host").orEmpty()
        android.util.Log.i(
            "NEXA_SERVER",
            "event=ws_config path=$wsPath hostHeader=$wsHost headerNames=${wsHeaders?.keys()?.asSequence()?.toList()?.joinToString(",") ?: "none"}"
        )

        val host = server?.optString("address").orEmpty()
        val port = server?.optInt("port", 0) ?: 0
        val protocol = outbound.optString("protocol", "unknown")
        val network = stream?.optString("network", "tcp") ?: "tcp"
        val security = stream?.optString("security", "none") ?: "none"
        val sni = tls?.optString("serverName").orEmpty()

        "protocol=$protocol host=$host port=$port network=$network security=$security sni=$sni"
    } catch (e: Exception) {
        "endpoint=parse_error"
    }
}class MainActivity : ComponentActivity() {

    companion object {
        const val ACTION_NOTIFICATION_SWITCH = "com.nexa.vpn.NOTIFICATION_SWITCH"
    }

    private var screenState by mutableStateOf("loading")
    private var updateRequired by mutableStateOf(false)
    private var latestAndroidVersion by mutableStateOf("")
    private var loadingProgress by mutableIntStateOf(1)
    private var darkTheme by mutableStateOf(true)
    private var notificationsEnabled by mutableStateOf(true)
    private var pingTimeoutSeconds by mutableIntStateOf(3)
    private var serverScanLimit by mutableIntStateOf(60)
    private var connectedAtMillis by mutableLongStateOf(0L)
    private var errorMessage by mutableStateOf("")
    private var selectedDelay by mutableLongStateOf(0L)
    private var selectedConfig by mutableStateOf("")
    private var selectedServerLink by mutableStateOf("")
    private var backupServers by mutableStateOf<List<ServerCandidate>>(emptyList())
    private var currentServerIndex by mutableIntStateOf(0)
    private var nextBackupIndex by mutableIntStateOf(1)
    private var pendingServerIndex by mutableIntStateOf(-1)
    private var failoverAttempts = 0

    private var vpnStatus by mutableStateOf("disconnected")
    private var statusMessage by mutableStateOf("Ready to connect")
    private var receiverRegistered = false
    private var initialVpnStateResolved = false
    private var notificationSwitchPending = false

    private val vpnPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            if (result.resultCode == RESULT_OK) {
                startVpnService()
            } else {
                vpnStatus = "error"
                statusMessage = "VPN permission was denied."
            }
        }

    private val statusReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == NexaVpnService.ACTION_STATUS) {
                val newStatus = intent.getStringExtra(NexaVpnService.EXTRA_STATUS)
                    ?: "disconnected"
                val reportedConnectedAt = intent.getLongExtra(
                    NexaVpnService.EXTRA_CONNECTED_AT,
                    0L
                )
                if (newStatus == "connected") {
                                        val activeIndex = if (pendingServerIndex in backupServers.indices) {
                        pendingServerIndex
                    } else {
                        currentServerIndex
                    }

                    backupServers.getOrNull(activeIndex)?.let { server ->
                        android.util.Log.i(
                            "NEXA_SERVER",
                            "event=connected index=${activeIndex + 1} " +
                                "id=${serverFingerprint(server.link)} " +
                                serverEndpoint(server.xrayJson)
                        )
                    }
if (pendingServerIndex in backupServers.indices) {
                        val chosenServer = backupServers[pendingServerIndex]
                        currentServerIndex = pendingServerIndex
                        selectedConfig = chosenServer.xrayJson
                        selectedServerLink = chosenServer.link
                        selectedDelay = chosenServer.delayMs
                        pendingServerIndex = -1
                    }

                    connectedAtMillis = if (reportedConnectedAt > 0L) {
                        reportedConnectedAt
                    } else if (connectedAtMillis == 0L) {
                        System.currentTimeMillis()
                    } else {
                        connectedAtMillis
                    }
                    screenState = "ready"
                    initialVpnStateResolved = true
                    if (notificationSwitchPending && backupServers.isEmpty()) {
                        loadSubscription()
                    }
                } else if (newStatus == "connecting" || newStatus == "reconnecting") {
                    screenState = "ready"
                    initialVpnStateResolved = true
                } else {
                    if (newStatus == "error") {
                        val failedIndex = if (pendingServerIndex in backupServers.indices) {
                            pendingServerIndex
                        } else {
                            currentServerIndex
                        }
                        backupServers.getOrNull(failedIndex)?.let { server ->
                            android.util.Log.e(
                                "NEXA_SERVER",
                                "event=connect_error index=${failedIndex + 1} " +
                                    "id=${serverFingerprint(server.link)} " +
                                    serverEndpoint(server.xrayJson)
                            )
                        }
                        if (failedIndex in backupServers.indices) currentServerIndex = failedIndex
                        pendingServerIndex = -1
                    }

                    connectedAtMillis = 0L
                    if (!initialVpnStateResolved) {
                        initialVpnStateResolved = true
                        loadSubscription()
                    }
                }
                vpnStatus = newStatus
                statusMessage = intent.getStringExtra(NexaVpnService.EXTRA_MESSAGE) ?: ""
                if (newStatus == "connected") {
                    failoverAttempts = 0
                } else if (newStatus == "error" && backupServers.size > 1 &&
                    failoverAttempts < backupServers.size - 1
                ) {
                    failoverAttempts++
                    android.util.Log.w(
                        "NEXA_SERVER",
                        "event=auto_failover attempt=$failoverAttempts next=${(currentServerIndex + 1) % backupServers.size + 1}"
                    )
                    changeServer()
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val preferences = getSharedPreferences("nexa_settings", MODE_PRIVATE)
        darkTheme = preferences.getBoolean("dark_theme", true)
        notificationsEnabled = preferences.getBoolean("notifications_enabled", true)
        pingTimeoutSeconds = preferences.getInt("ping_timeout_seconds", 3).coerceIn(2, 8)
        serverScanLimit = preferences.getInt("server_scan_limit", 60).coerceIn(30, 200)
        setContent {
            MaterialTheme {
                if (updateRequired) {
                    NexaMandatoryUpdate(
                        version = latestAndroidVersion,
                        onUpdate = {
                            startActivity(
                                Intent(
                                    Intent.ACTION_VIEW,
                                    Uri.parse("https://h73128149-cpu.github.io/nexa-vpn/#download")
                                )
                            )
                        }
                    )
                } else when (screenState) {
                    "loading" -> NexaLoading(loadingProgress)
                    "error" -> NexaLoadError(
                        errorMessage = "Unable to load a secure connection. Please try again.",
                        onRetry = { loadSubscription() }
                    )
                    else -> NexaHome(
                        status = vpnStatus,
                        delayMs = selectedDelay,
                        serverLink = selectedServerLink,
                        connectedAtMillis = connectedAtMillis,
                        darkTheme = darkTheme,
                        onThemeChange = {
                            darkTheme = it
                            getSharedPreferences("nexa_settings", MODE_PRIVATE)
                                .edit().putBoolean("dark_theme", it).apply()
                        },
                        onConnect = { requestVpnPermission() },
                        onDisconnect = { stopVpnService() },
                        initialNotificationsEnabled = notificationsEnabled,
                        pingTimeoutSeconds = pingTimeoutSeconds,
                        serverScanLimit = serverScanLimit,
                        onPingTimeoutChange = { value ->
                            pingTimeoutSeconds = value
                            getSharedPreferences("nexa_settings", MODE_PRIVATE).edit()
                                .putInt("ping_timeout_seconds", value).apply()
                        },
                        onServerScanLimitChange = { value ->
                            serverScanLimit = value
                            getSharedPreferences("nexa_settings", MODE_PRIVATE).edit()
                                .putInt("server_scan_limit", value).apply()
                        },
                        onNotificationsChange = { enabled ->
                            notificationsEnabled = enabled
                            getSharedPreferences("nexa_settings", MODE_PRIVATE).edit()
                                .putBoolean("notifications_enabled", enabled).apply()
                            if (enabled) {
                                FirebaseMessaging.getInstance().subscribeToTopic("nexa_all_users")
                            } else {
                                FirebaseMessaging.getInstance().unsubscribeFromTopic("nexa_all_users")
                            }
                        },
                        onCheckUpdates = { checkForUpdates() },
                        servers = backupServers,
                        selectedServerIndex = currentServerIndex,
                        onSelectServer = { selectServer(it) }
                    )
                }
            }
        }

        checkForUpdates()
        initializePushNotifications()
        handleNotificationAction(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleNotificationAction(intent)
    }

    private fun handleNotificationAction(intent: Intent?) {
        if (intent?.action == ACTION_NOTIFICATION_SWITCH) {
            if (backupServers.size > 1) {
                changeServer()
            } else {
                notificationSwitchPending = true
                if (vpnStatus == "connected" || vpnStatus == "connecting" || vpnStatus == "reconnecting") {
                    statusMessage = "Disconnect before refreshing the server list."
                    notificationSwitchPending = false
                } else if (screenState != "loading") {
                    loadSubscription()
                }
            }
            intent.action = null
        }
    }

    override fun onStart() {
        super.onStart()

        val filter = IntentFilter(NexaVpnService.ACTION_STATUS)

        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(statusReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("DEPRECATION")
            registerReceiver(statusReceiver, filter)
        }

        receiverRegistered = true

        val queryIntent = Intent(this, NexaVpnService::class.java).apply {
            action = NexaVpnService.ACTION_QUERY_STATE
        }
        startService(queryIntent)
    }

    override fun onStop() {
        if (receiverRegistered) {
            unregisterReceiver(statusReceiver)
            receiverRegistered = false
        }
        super.onStop()
    }

    private fun initializePushNotifications() {
        if (notificationsEnabled) {
            FirebaseMessaging.getInstance().subscribeToTopic("nexa_all_users")
        }

        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(
                arrayOf(Manifest.permission.POST_NOTIFICATIONS),
                7001
            )
        }
    }

    private fun checkForUpdates() {
        Thread {
            try {
                val baseUrl =
                    "https://api.github.com/repos/h73128149-cpu/nexa-vpn/releases"

                var androidRelease: JSONObject? = null

                for (page in 1..10) {
                    val connection = URL("$baseUrl?per_page=100&page=$page")
                        .openConnection() as HttpURLConnection

                    val responseText: String
                    try {
                        connection.connectTimeout = 10000
                        connection.readTimeout = 10000
                        connection.setRequestProperty(
                            "Accept",
                            "application/vnd.github+json"
                        )
                        connection.setRequestProperty("User-Agent", "NEXA-Android")

                        if (connection.responseCode !in 200..299) break

                        responseText = connection.inputStream
                            .bufferedReader(Charsets.UTF_8)
                            .use { it.readText() }
                    } finally {
                        connection.disconnect()
                    }

                    val releases = JSONArray(responseText)
                    if (releases.length() == 0) break

                    for (i in 0 until releases.length()) {
                        val release = releases.getJSONObject(i)

                        if (release.optBoolean("draft") ||
                            release.optBoolean("prerelease")
                        ) continue

                        val assets = release.optJSONArray("assets") ?: continue
                        val hasApk = (0 until assets.length()).any { index ->
                            assets.getJSONObject(index)
                                .optString("name")
                                .endsWith(".apk", ignoreCase = true)
                        }

                        if (hasApk) {
                            androidRelease = release
                            break
                        }
                    }

                    if (androidRelease != null) break
                    if (releases.length() < 100) break
                }

                val release = androidRelease ?: return@Thread
                val latestTag = release.optString("tag_name").trim()

                fun parseVersion(value: String): List<Int>? {
                    val normalized = value.removePrefix("v").removePrefix("V")
                    if (!normalized.matches(Regex("\\d+(\\.\\d+){1,3}"))) {
                        return null
                    }
                    return normalized.split(".").map { it.toInt() }
                }

                val latest = parseVersion(latestTag) ?: return@Thread
                val current = parseVersion(BuildConfig.VERSION_NAME) ?: return@Thread

                var comparison = 0
                for (i in 0 until maxOf(latest.size, current.size)) {
                    val a = latest.getOrElse(i) { 0 }
                    val b = current.getOrElse(i) { 0 }
                    if (a != b) {
                        comparison = a.compareTo(b)
                        break
                    }
                }

                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    latestAndroidVersion = latestTag
                    updateRequired = comparison > 0
                }
            } catch (_: Exception) {
                // Fail open if GitHub is unavailable.
            }
        }.start()
    }

    private fun loadSubscription() {
        screenState = "loading"
        loadingProgress = 1
        errorMessage = ""

        val preferences = getSharedPreferences("nexa_settings", MODE_PRIVATE)
        val scanLimit = preferences.getInt("server_scan_limit", 60).coerceIn(30, 200)
        val pingTimeout = preferences.getInt("ping_timeout_seconds", 3).coerceIn(2, 8)

        Thread {
            var homePublished = false
            try {
                runOnUiThread { loadingProgress = 8 }
                val rawText = downloadSubscription()
                val subscriptionText = try {
                    val compact = rawText.trim().replace(Regex("\\s"), "")
                    val decodedBytes = android.util.Base64.decode(compact, android.util.Base64.DEFAULT)
                    val decodedText = String(decodedBytes, Charsets.UTF_8)
                    if (decodedText.contains("vless://", true) ||
                        decodedText.contains("vmess://", true) ||
                        decodedText.contains("trojan://", true)
                    ) decodedText else rawText
                } catch (_: IllegalArgumentException) {
                    rawText
                }

                val allLinks = subscriptionText.lineSequence()
                    .map { it.trim() }
                    .filter { line ->
                        line.startsWith("vless://", true) ||
                        line.startsWith("vmess://", true) ||
                        line.startsWith("trojan://", true)
                    }
                    .filterNot { line ->
                        line.contains("@127.0.0.1:", true) ||
                        line.contains("@localhost:", true)
                    }
                    .distinct()
                    .toList()

                if (allLinks.isEmpty()) {
                    throw IllegalStateException("No supported server links were found in the subscription.")
                }

                val linksToTest = allLinks.take(scanLimit)
                android.util.Log.d("NEXA_SUB", "stage=scan_start, total=${allLinks.size}, testing=${linksToTest.size}, timeout=$pingTimeout")

                val successfulServers = mutableListOf<Pair<ServerCandidate, Long>>()

                fun publishSuccessful(newResults: List<Pair<ServerCandidate, Long>>) {
                    if (newResults.isEmpty()) return
                    successfulServers.addAll(newResults)

                    if (!homePublished && successfulServers.size >= 5) {
                        val initialServers = successfulServers.sortedBy { it.second }.take(5)
                        val winner = initialServers.first()

                        runOnUiThread {
                            selectedConfig = winner.first.xrayJson
                            selectedServerLink = winner.first.link
                            selectedDelay = winner.second
                            backupServers = initialServers.map { (candidate, delay) -> candidate.copy(delayMs = delay) }
                            currentServerIndex = 0
                            nextBackupIndex = if (initialServers.size > 1) 1 else 0
                            pendingServerIndex = -1
                            loadingProgress = 100
                            statusMessage = "5 tested servers are ready."
                            screenState = "ready"
                            if (notificationSwitchPending && backupServers.size > 1) {
                                notificationSwitchPending = false
                                changeServer()
                            }
                        }
                        homePublished = true
                        android.util.Log.d("NEXA_SUB", "stage=home_published, initial_successful=5")
                    }
                }

                fun pingBatch(batch: List<ServerCandidate>) {
                    if (batch.isEmpty()) return
                    try {
                        val configs = JSONArray()
                        batch.forEach { candidate ->
                            configs.put(JSONObject()
                                .put("xrayJson", candidate.xrayJson)
                                .put("outboundTag", candidate.tag))
                        }
                        val pingRequest = JSONObject().apply {
                            put("apiVersion", 3)
                            put("method", "pingBatch")
                            put("payload", JSONObject()
                                .put("configs", configs)
                                .put("timeout", pingTimeout)
                                .put("url", "https://www.google.com/generate_204")
                                .put("warm", true))
                        }
                        val batchNumber = (successfulServers.size / 5) + 1
                        android.util.Log.d("NEXA_SUB", "stage=ping_start, batch=$batchNumber, size=${batch.size}")
                        val pingRaw = LibXray.invoke(pingRequest.toString())
                        val pingResponse = JSONObject(pingRaw)
                        if (!pingResponse.optBoolean("success")) {
                            android.util.Log.e("NEXA_SUB", "stage=ping_rejected, response=${pingRaw.take(1200)}")
                            return
                        }
                        val results = pingResponse.optJSONObject("data")?.optJSONArray("results") ?: return
                        val batchSuccesses = mutableListOf<Pair<ServerCandidate, Long>>()
                        for (i in 0 until minOf(results.length(), batch.size)) {
                            val result = results.optJSONObject(i) ?: continue
                            val candidate = batch[i]
                            val id = serverFingerprint(candidate.link)

                            if (!result.optBoolean("success")) {
                                android.util.Log.w(
                                    "NEXA_SERVER",
                                    "event=ping_failed id=$id"
                                )
                                continue
                            }

                            val delay = result.optLong("delay", -1L)

                            android.util.Log.i(
                                "NEXA_SERVER",
                                "event=ping_result id=$id delay_ms=$delay"
                            )

                            if (delay >= 0L) {
                                batchSuccesses.add(candidate to delay)
                            }
                        }
                        android.util.Log.d("NEXA_SUB", "stage=ping_done, batch=$batchNumber, successful=${batchSuccesses.size}")
                        publishSuccessful(batchSuccesses)
                    } catch (e: Exception) {
                        android.util.Log.e("NEXA_SUB", "stage=ping_error, error=${e.message}", e)
                    }
                }

                val pendingBatch = mutableListOf<ServerCandidate>()
                for ((index, link) in linksToTest.withIndex()) {
                    try {
                        val convertRequest = JSONObject().apply {
                            put("apiVersion", 3)
                            put("method", "convertShareLinksToXrayJson")
                            put("payload", JSONObject().put("text", link))
                        }
                        val response = JSONObject(LibXray.invoke(convertRequest.toString()))
                        if (response.optBoolean("success")) {
                            val outbounds = response.optJSONObject("data")?.optJSONArray("outbounds")
                            val outbound = outbounds?.optJSONObject(0)
                            if (outbound != null) {
                                outbound.optJSONObject("streamSettings")?.optJSONObject("tlsSettings")?.remove("echConfigList")
                                val tag = outbound.optString("tag").ifBlank { "proxy" }
                                outbound.put("tag", tag)
                                val config = JSONObject().put("outbounds", JSONArray().put(outbound)).toString()
                                val candidate = ServerCandidate(
                                    link = link,
                                    xrayJson = config,
                                    tag = tag
                                )
                                android.util.Log.i(
                                    "NEXA_SERVER",
                                    "event=converted id=${serverFingerprint(link)} ${serverEndpoint(config)}"
                                )
                                pendingBatch.add(candidate)
                            }
                        }
                    } catch (e: Exception) {
                        android.util.Log.e("NEXA_SUB", "stage=convert_error, index=${index + 1}, error=${e.message}")
                    }

                    if (pendingBatch.size == 5) {
                        pingBatch(pendingBatch.toList())
                        pendingBatch.clear()

                        // Stop as soon as five working servers are ready.
                        // Do not call pingBatch after the user can start the VPN.
                        if (successfulServers.size >= 5) {
                            android.util.Log.d("NEXA_SUB", "stage=scan_stopped, reason=five_servers_ready")
                            break
                        }
                    }

                    val progress = 18 + ((index + 1) * 80 / linksToTest.size)
                    if (!homePublished) runOnUiThread { loadingProgress = progress.coerceAtMost(98) }
                }

                if (pendingBatch.isNotEmpty()) pingBatch(pendingBatch.toList())

                android.util.Log.d("NEXA_SUB", "stage=all_ping_done, successful=${successfulServers.size}")
                if (!homePublished) {
                    val remaining = successfulServers.sortedBy { it.second }
                    if (remaining.isEmpty()) {
                        throw IllegalStateException("No tested server responded successfully. Please retry.")
                    }
                    val winner = remaining.first()
                    runOnUiThread {
                        selectedConfig = winner.first.xrayJson
                        selectedServerLink = winner.first.link
                        selectedDelay = winner.second
                        backupServers = remaining.map { (candidate, delay) -> candidate.copy(delayMs = delay) }
                        currentServerIndex = 0
                        nextBackupIndex = if (remaining.size > 1) 1 else 0
                        pendingServerIndex = -1
                        loadingProgress = 100
                        statusMessage = "Best available server selected."
                        screenState = "ready"
                        if (notificationSwitchPending && backupServers.size > 1) {
                            notificationSwitchPending = false
                            changeServer()
                        }
                    }
                    homePublished = true
                }
            } catch (e: Exception) {
                android.util.Log.e("NEXA_SUB", "stage=load_error, error=${e.message}", e)
                if (!homePublished) {
                    runOnUiThread {
                        errorMessage = e.message ?: "Could not load servers."
                        screenState = "error"
                    }
                }
            }
        }.start()
    }

    private fun downloadSubscription(): String {
        val connection = URL(SUBSCRIPTION_URL)
            .openConnection() as HttpURLConnection

        try {
            connection.requestMethod = "GET"
            connection.connectTimeout = 15000
            connection.readTimeout = 20000
            connection.instanceFollowRedirects = true
            connection.setRequestProperty("User-Agent", "NEXA-Android")
            connection.setRequestProperty("Accept", "text/plain")

            val responseCode = connection.responseCode

            if (responseCode !in 200..299) {
                throw IllegalStateException(
                    "Subscription server returned HTTP $responseCode"
                )
            }

            return connection.inputStream
                .bufferedReader(Charsets.UTF_8)
                .use { it.readText() }

        } finally {
            connection.disconnect()
        }
    }

    private fun selectServer(index: Int) {
        if (index !in backupServers.indices || pendingServerIndex >= 0 ||
            vpnStatus == "connecting" || vpnStatus == "reconnecting"
        ) return

        val server = backupServers[index]
        if (index == currentServerIndex) return

        if (vpnStatus == "connected") {
            pendingServerIndex = index
            vpnStatus = "connecting"
            statusMessage = "Changing server..."
            val switchIntent = Intent(this, NexaVpnService::class.java).apply {
                action = NexaVpnService.ACTION_SWITCH
                putExtra(NexaVpnService.EXTRA_CONFIG, server.xrayJson)
            }
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    startForegroundService(switchIntent)
                } else {
                    startService(switchIntent)
                }
            } catch (e: Exception) {
                pendingServerIndex = -1
                vpnStatus = "error"
                statusMessage = e.message ?: "Could not change server."
            }
        } else {
            currentServerIndex = index
            selectedConfig = server.xrayJson
            selectedServerLink = server.link
            selectedDelay = server.delayMs
            statusMessage = "Server selected."
        }
    }

    private fun changeServer() {
        if (backupServers.size < 2) {
            statusMessage = "No backup servers are available."
            return
        }

        if (pendingServerIndex >= 0 || vpnStatus == "connecting") return

        if (vpnStatus != "connected" && vpnStatus != "error") {
            statusMessage = "Connect to VPN before changing server."
            return
        }

        val targetIndex = (currentServerIndex + 1) % backupServers.size
        val targetServer = backupServers[targetIndex]

        pendingServerIndex = targetIndex

        vpnStatus = "connecting"
        statusMessage = "Changing server..."

        val switchIntent = Intent(this, NexaVpnService::class.java).apply {
            action = NexaVpnService.ACTION_SWITCH
            putExtra(NexaVpnService.EXTRA_CONFIG, targetServer.xrayJson)
        }

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(switchIntent)
            } else {
                startService(switchIntent)
            }
        } catch (e: Exception) {
            pendingServerIndex = -1
            vpnStatus = "error"
            statusMessage = e.message ?: "Could not change server."
        }
    }

    private fun requestVpnPermission() {
        if (updateRequired) return
        if (selectedConfig.isBlank()) {
            vpnStatus = "error"
            statusMessage = "No server is selected."
            return
        }

        val permissionIntent = VpnService.prepare(this)

        if (permissionIntent == null) {
            startVpnService()
        } else {
            vpnPermissionLauncher.launch(permissionIntent)
        }
    }

    private fun startVpnService() {
        if (updateRequired) return
        if (vpnStatus == "connected" || vpnStatus == "connecting") {
            return
        }

        val intent = Intent(this, NexaVpnService::class.java).apply {
            action = NexaVpnService.ACTION_START
            putExtra(NexaVpnService.EXTRA_CONFIG, selectedConfig)
        }

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(intent)
            } else {
                startService(intent)
            }

            vpnStatus = "connecting"
            statusMessage = "Starting secure connection..."

        } catch (e: Exception) {
            vpnStatus = "error"
            statusMessage = e.message ?: "Could not start VPN service."
        }
    }

    private fun stopVpnService() {
        val intent = Intent(this, NexaVpnService::class.java).apply {
            action = NexaVpnService.ACTION_STOP
        }

        startService(intent)
    }
}


@Composable
private fun NexaMandatoryUpdate(
    version: String,
    onUpdate: () -> Unit
) {
    NexaBackground {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .navigationBarsPadding()
                .padding(28.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center
        ) {
            NexaLogo(112.dp)
            Spacer(Modifier.height(30.dp))
            Text(
                "UPDATE REQUIRED",
                color = Color(0xFF6B9EFF),
                fontSize = 12.sp,
                fontWeight = FontWeight.Bold,
                letterSpacing = 2.sp
            )
            Spacer(Modifier.height(14.dp))
            Text(
                "A new NEXA version is available",
                color = Color.White,
                fontSize = 22.sp,
                fontWeight = FontWeight.Bold
            )
            Spacer(Modifier.height(12.dp))
            Text(
                "Please update NEXA to continue using the VPN.",
                color = Color(0xFF9BAFCB),
                fontSize = 13.sp
            )
            Spacer(Modifier.height(12.dp))
            Text(
                "Latest version: $version",
                color = Color(0xFF6B9EFF),
                fontSize = 14.sp,
                fontWeight = FontWeight.Bold
            )
            Spacer(Modifier.height(28.dp))
            Button(
                onClick = onUpdate,
                modifier = Modifier.fillMaxWidth().height(54.dp),
                shape = RoundedCornerShape(17.dp),
                colors = ButtonDefaults.buttonColors(containerColor = Blue)
            ) {
                Icon(Icons.Filled.Update, contentDescription = null)
                Spacer(Modifier.width(9.dp))
                Text("UPDATE NEXA", fontWeight = FontWeight.Bold)
            }
            Spacer(Modifier.height(14.dp))
            Text(
                "VPN access is disabled until the update is installed.",
                color = Color(0xFF9BAFCB),
                fontSize = 10.sp
            )
        }
    }
}
@Composable
private fun NexaLogo(size: androidx.compose.ui.unit.Dp = 100.dp) {
    val transition = rememberInfiniteTransition(label = "logoGlow")
    val glow by transition.animateFloat(
        initialValue = 0.72f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(tween(1800, easing = FastOutSlowInEasing), RepeatMode.Reverse),
        label = "logoGlowAlpha"
    )
    Box(modifier = Modifier.size(size), contentAlignment = Alignment.Center) {
        Box(
            modifier = Modifier.fillMaxSize(0.94f)
                .background(Brush.radialGradient(listOf(Cyan.copy(alpha = 0.20f * glow), Color.Transparent)), CircleShape)
                .border(1.5.dp, Brush.linearGradient(listOf(Cyan, Blue, Color(0xFF9875FF))), RoundedCornerShape(size * 0.28f))
        )
        Text(
            "N", color = Color.White,
            fontSize = (size.value * 0.61f).sp,
            fontWeight = FontWeight.Black,
            letterSpacing = (-3).sp,
            style = MaterialTheme.typography.headlineLarge
        )
        Box(Modifier.align(Alignment.TopEnd).size(size * 0.13f)
            .background(Brush.linearGradient(listOf(Color(0xFFFFE08A), Color(0xFFFFA94D))), CircleShape))
    }
}

private data class NexaPalette(
    val background: Color,
    val panel: Color,
    val primaryText: Color,
    val secondaryText: Color,
    val border: Color
)

private fun palette(dark: Boolean) = if (dark) {
    NexaPalette(
        Color(0xFF08090D),
        Color(0xFF15171D),
        Color(0xFFF5F6FA),
        Color(0xFF9299A8),
        Color(0x22FFFFFF)
    )
} else {
    NexaPalette(
        Color(0xFFF5F6FA),
        Color(0xFFFFFFFF),
        Color(0xFF17191F),
        Color(0xFF737987),
        Color(0x18000000)
    )
}

@Composable
private fun GlassPanel(
    modifier: Modifier = Modifier,
    darkTheme: Boolean = true,
    content: @Composable ColumnScope.() -> Unit
) {
    val p = palette(darkTheme)
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(24.dp))
            .background(p.panel)
            .border(1.dp, p.border, RoundedCornerShape(24.dp))
            .padding(18.dp),
        content = content
    )
}

@Composable
private fun NexaBackground(
    darkTheme: Boolean = true,
    content: @Composable BoxScope.() -> Unit
) {
    val p = palette(darkTheme)
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(
                if (darkTheme) Brush.verticalGradient(
                    listOf(Color(0xFF11141B), p.background, Color(0xFF08090D))
                ) else Brush.verticalGradient(
                    listOf(Color(0xFFFFFFFF), p.background, Color(0xFFEEF1F6))
                )
            ),
        content = content
    )
}

@Composable
private fun NexaLoading(progress: Int) {
    val pulse = rememberInfiniteTransition(label = "nexaSplash")
    val logoScale by pulse.animateFloat(
        initialValue = 0.985f,
        targetValue = 1.015f,
        animationSpec = infiniteRepeatable(
            animation = tween(2200, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse
        ),
        label = "logoScale"
    )

    NexaBackground(darkTheme = true) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .navigationBarsPadding()
                .padding(horizontal = 28.dp),
            contentAlignment = Alignment.Center
        ) {
            Column(
                modifier = Modifier.fillMaxWidth(),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center
            ) {
                Box(
                    modifier = Modifier
                        .size(154.dp)
                        .background(
                            Brush.radialGradient(
                                listOf(
                                    Color(0x1C6B9EFF),
                                    Color.Transparent
                                )
                            ),
                            CircleShape
                        ),
                    contentAlignment = Alignment.Center
                ) {
                    Box(
                        modifier = Modifier.graphicsLayer {
                            scaleX = logoScale
                            scaleY = logoScale
                        }
                    ) {
                        NexaLogo(104.dp)
                    }
                }

                Spacer(Modifier.height(30.dp))

                Text(
                    "NEXA",
                    color = Color(0xFFF5F6FA),
                    fontSize = 32.sp,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = 8.sp
                )

                Spacer(Modifier.height(8.dp))

                Text(
                    "PRIVATE NETWORK",
                    color = Color(0xFF9299A8),
                    fontSize = 10.sp,
                    fontWeight = FontWeight.Medium,
                    letterSpacing = 3.sp
                )

                Spacer(Modifier.height(48.dp))

                LinearProgressIndicator(
                    modifier = Modifier
                        .width(112.dp)
                        .height(2.dp)
                        .clip(CircleShape),
                    color = Color(0xFF6B9EFF),
                    trackColor = Color(0xFF292D36)
                )

                Spacer(Modifier.height(22.dp))

                Text(
                    "A PRIVATE CONNECTION, SIMPLIFIED",
                    color = Color(0xFF737987),
                    fontSize = 9.sp,
                    letterSpacing = 1.4.sp,
                    fontWeight = FontWeight.Medium
                )
            }
        }
    }
}
@Composable
private fun NexaLoadError(errorMessage: String, onRetry: () -> Unit) {
    NexaBackground {
        Column(
            modifier = Modifier.fillMaxSize().statusBarsPadding().padding(28.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center
        ) {
            NexaLogo(100.dp)
            Spacer(Modifier.height(24.dp))
            Text("Connection setup failed", color = Color.White, fontSize = 21.sp, fontWeight = FontWeight.Bold)
            Spacer(Modifier.height(12.dp))
            Text(errorMessage, color = Color(0xFF9BAFCB), fontSize = 13.sp)
            Spacer(Modifier.height(28.dp))
            Button(
                onClick = onRetry,
                modifier = Modifier.fillMaxWidth().height(54.dp),
                shape = RoundedCornerShape(18.dp),
                colors = ButtonDefaults.buttonColors(containerColor = Blue)
            ) { Text("TRY AGAIN", fontWeight = FontWeight.Bold) }
        }
    }
}

private fun formatRate(bytesPerSecond: Long): String {
    if (bytesPerSecond < 0L) return "--"
    return when {
        bytesPerSecond >= 1024L * 1024L -> String.format(java.util.Locale.US, "%.2f MB/s", bytesPerSecond / 1048576.0)
        bytesPerSecond >= 1024L -> String.format(java.util.Locale.US, "%.1f KB/s", bytesPerSecond / 1024.0)
        else -> "$bytesPerSecond B/s"
    }
}

private fun formatDuration(millis: Long): String {
    val total = (millis / 1000L).coerceAtLeast(0L)
    val hours = total / 3600
    val minutes = (total % 3600) / 60
    val seconds = total % 60
    return String.format(java.util.Locale.US, "%02d:%02d:%02d", hours, minutes, seconds)
}

private fun countryFromLink(link: String): String {
    val label = link.substringAfter("#", "").replace('+', ' ').lowercase(java.util.Locale.US)
    val countries = listOf(
        "united states" to "United States", "usa" to "United States", "us-" to "United States",
        "united kingdom" to "United Kingdom", "uk-" to "United Kingdom", "germany" to "Germany",
        "de-" to "Germany", "france" to "France", "fr-" to "France", "netherlands" to "Netherlands",
        "nl-" to "Netherlands", "turkey" to "Turkey", "tr-" to "Turkey", "iran" to "Iran",
        "canada" to "Canada", "ca-" to "Canada", "japan" to "Japan", "jp-" to "Japan",
        "singapore" to "Singapore", "sg-" to "Singapore", "sweden" to "Sweden", "se-" to "Sweden",
        "finland" to "Finland", "fi-" to "Finland", "russia" to "Russia", "ru-" to "Russia"
    )
    return countries.firstOrNull { label.contains(it.first) }?.second ?: "Auto-selected"
}

@Composable
private fun NexaHome(
    status: String,
    delayMs: Long,
    serverLink: String,
    connectedAtMillis: Long,
    darkTheme: Boolean,
    onThemeChange: (Boolean) -> Unit,
    onConnect: () -> Unit,
    onDisconnect: () -> Unit,
    initialNotificationsEnabled: Boolean,
    pingTimeoutSeconds: Int,
    serverScanLimit: Int,
    onPingTimeoutChange: (Int) -> Unit,
    onServerScanLimitChange: (Int) -> Unit,
    onNotificationsChange: (Boolean) -> Unit,
    onCheckUpdates: () -> Unit,
    servers: List<ServerCandidate>,
    selectedServerIndex: Int,
    onSelectServer: (Int) -> Unit,
) {
    var selectedTab by remember { mutableStateOf("HOME") }
    var notificationsEnabled by remember { mutableStateOf(initialNotificationsEnabled) }
    var downloadRate by remember { mutableLongStateOf(0L) }
    var uploadRate by remember { mutableLongStateOf(0L) }
    var showAbout by remember { mutableStateOf(false) }
    var serversExpanded by remember { mutableStateOf(false) }
    var elapsedNow by remember { mutableLongStateOf(System.currentTimeMillis()) }
    val p = palette(darkTheme)
    val connected = status == "connected"
    val busy = status == "connecting" || status == "reconnecting"
    val statusLabel = when (status) {
        "connected" -> "CONNECTED"
        "connecting", "reconnecting" -> "CONNECTING"
        "error" -> "CONNECTION ERROR"
        else -> "READY TO CONNECT"
    }
    val statusColor = when (status) {
        "connected" -> Color(0xFF35D6A5)
        "error" -> Color(0xFFE05265)
        "connecting", "reconnecting" -> Color(0xFFE6A52F)
        else -> Color(0xFF6B9EFF)
    }

    LaunchedEffect(status) {
        var previousRx = TrafficStats.getTotalRxBytes().coerceAtLeast(0L)
        var previousTx = TrafficStats.getTotalTxBytes().coerceAtLeast(0L)
        while (true) {
            delay(1000)
            elapsedNow = System.currentTimeMillis()
            val rx = TrafficStats.getTotalRxBytes().coerceAtLeast(0L)
            val tx = TrafficStats.getTotalTxBytes().coerceAtLeast(0L)
            downloadRate = if (connected && rx >= previousRx) rx - previousRx else 0L
            uploadRate = if (connected && tx >= previousTx) tx - previousTx else 0L
            previousRx = rx
            previousTx = tx
        }
    }

    if (showAbout) {
        AlertDialog(
            onDismissRequest = { showAbout = false },
            containerColor = p.panel,
            titleContentColor = p.primaryText,
            textContentColor = p.secondaryText,
            title = { Text("About NEXA", fontWeight = FontWeight.Bold) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        NexaLogo(54.dp)
                        Spacer(Modifier.width(12.dp))
                        Column {
                            Text("NEXA VPN", color = p.primaryText, fontWeight = FontWeight.Bold, fontSize = 17.sp)
                            Text("Private network. Clear connection.", color = p.secondaryText, fontSize = 11.sp)
                        }
                    }
                    HorizontalDivider(color = p.border)
                    AboutLine("Version", BuildConfig.VERSION_NAME, p)
                    AboutLine("Developer", "NEXA Team", p)
                    AboutLine("Platform", "Android", p)
                    Text("Designed to provide a simple, secure, and reliable VPN experience.", color = p.secondaryText, fontSize = 12.sp)
                }
            },
            confirmButton = {
                TextButton(onClick = { showAbout = false }) { Text("CLOSE", color = Color(0xFF6B9EFF)) }
            }
        )
    }

    NexaBackground(darkTheme) {
        Column(
            modifier = Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding()
                .padding(horizontal = 18.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(top = 8.dp, bottom = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    NexaLogo(38.dp)
                    Spacer(Modifier.width(10.dp))
                    Column {
                        Text("NEXA", color = p.primaryText, fontSize = 21.sp, fontWeight = FontWeight.Black, letterSpacing = 2.sp)
                        Text("PRIVATE NETWORK", color = Color(0xFF6B9EFF), fontSize = 8.sp, letterSpacing = 1.4.sp)
                    }
                }
                Surface(color = if (connected) Color(0x2235D6A5) else p.panel.copy(alpha = 0.82f),
                    shape = RoundedCornerShape(50), border = androidx.compose.foundation.BorderStroke(1.dp, if (connected) Color(0x6650DDB5) else p.border)) {
                    Row(Modifier.padding(horizontal = 11.dp, vertical = 7.dp), verticalAlignment = Alignment.CenterVertically) {
                        Box(Modifier.size(6.dp).background(statusColor, CircleShape))
                        Spacer(Modifier.width(7.dp))
                        Text(when { connected -> "PROTECTED"; busy -> "CONNECTING"; else -> "NOT CONNECTED" }, color = p.primaryText, fontSize = 8.sp, letterSpacing = 0.8.sp)
                    }
                }
            }

            Crossfade(targetState = selectedTab, animationSpec = tween(220), label = "tabContent", modifier = Modifier.weight(1f)) { tab ->
                when (tab) {
                    "HOME" -> Column(
                        modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(bottom = 12.dp),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        Spacer(Modifier.height(8.dp))
                        Text("YOUR CONNECTION, YOUR CONTROL", color = p.secondaryText, fontSize = 9.sp, letterSpacing = 1.5.sp)
                        Spacer(Modifier.height(14.dp))
                        ConnectControl(connected, busy, darkTheme, onConnect, onDisconnect)
                        Spacer(Modifier.height(10.dp))
                        Text(statusLabel, color = statusColor, fontSize = 17.sp, fontWeight = FontWeight.Bold, letterSpacing = 2.sp)
                        Text(
                            when { connected -> "Your traffic is routed through NEXA."; busy -> "Preparing your secure connection..."; status == "error" -> "Check your connection and try again."; else -> "Tap connect to secure your traffic." },
                            color = p.secondaryText, fontSize = 11.sp
                        )
                        Spacer(Modifier.height(20.dp))
                        GlassPanel(Modifier.fillMaxWidth(), darkTheme) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Icon(Icons.Filled.Shield, null, tint = Color(0xFF6B9EFF), modifier = Modifier.size(18.dp))
                                Spacer(Modifier.width(8.dp))
                                Text("CONNECTION DETAILS", color = p.primaryText, fontSize = 11.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.1.sp)
                            }
                            Spacer(Modifier.height(16.dp))
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                Column(Modifier.weight(1f)) {
                                    Text("SERVER LOCATION", color = p.secondaryText, fontSize = 9.sp, letterSpacing = 0.6.sp)
                                    Spacer(Modifier.height(5.dp))
                                    Text(countryFromLink(serverLink), color = p.primaryText, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                                }
                                Column(horizontalAlignment = Alignment.End) {
                                    Text("LATENCY", color = p.secondaryText, fontSize = 9.sp, letterSpacing = 0.6.sp)
                                    Spacer(Modifier.height(5.dp))
                                    Text(if (delayMs > 0) "$delayMs ms" else "--", color = Color(0xFF6B9EFF), fontSize = 14.sp, fontWeight = FontWeight.Bold)
                                }
                            }
                            if (connected) {
                                HorizontalDivider(Modifier.padding(vertical = 12.dp), color = p.border)
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                    Text("SESSION TIME", color = p.secondaryText, fontSize = 9.sp)
                                    Text(if (connectedAtMillis > 0L) formatDuration(elapsedNow - connectedAtMillis) else "00:00:00", color = p.primaryText, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                                }
                            }
                        }
                        Spacer(Modifier.height(12.dp))
                        GlassPanel(Modifier.fillMaxWidth(), darkTheme) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    "CHOOSE SERVER",
                                    color = p.primaryText,
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.Bold,
                                    letterSpacing = 1.sp
                                )
                                Text(
                                    "${servers.size} available",
                                    color = p.secondaryText,
                                    fontSize = 10.sp
                                )
                            }
                            Spacer(Modifier.height(8.dp))
                            if (servers.isEmpty()) {
                                Text("Loading server list...", color = p.secondaryText, fontSize = 11.sp)
                            } else {
                                val activeServer = servers.getOrNull(selectedServerIndex)
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clip(RoundedCornerShape(12.dp))
                                        .background(if (serversExpanded) Color(0x126B9EFF) else Color.Transparent)
                                        .clickable { serversExpanded = !serversExpanded }
                                        .padding(horizontal = 10.dp, vertical = 12.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Icon(
                                        Icons.Filled.CheckCircle,
                                        contentDescription = null,
                                        tint = Color(0xFF6B9EFF),
                                        modifier = Modifier.size(18.dp)
                                    )
                                    Spacer(Modifier.width(10.dp))
                                    Column(Modifier.weight(1f)) {
                                        Text(
                                            activeServer?.let { countryFromLink(it.link) } ?: "Choose a server",
                                            color = p.primaryText,
                                            fontSize = 12.sp,
                                            fontWeight = FontWeight.SemiBold
                                        )
                                        Text(
                                            activeServer?.let { if (it.delayMs > 0L) "${it.delayMs} ms آ· Selected" else "Selected" } ?: "Tap to view servers",
                                            color = p.secondaryText,
                                            fontSize = 9.sp
                                        )
                                    }
                                    Icon(
                                        Icons.Filled.ChevronRight,
                                        contentDescription = if (serversExpanded) "Collapse server list" else "Expand server list",
                                        tint = p.secondaryText,
                                        modifier = Modifier
                                            .size(18.dp)
                                            .rotate(if (serversExpanded) 90f else 0f)
                                    )
                                }
                                if (serversExpanded) {
                                    Column(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(top = 5.dp)
                                    ) {
                                        servers.forEachIndexed { index, server ->
                                            val isSelected = index == selectedServerIndex
                                            Row(
                                                modifier = Modifier
                                                    .fillMaxWidth()
                                                    .clip(RoundedCornerShape(12.dp))
                                                    .background(if (isSelected) Color(0x226B9EFF) else Color.Transparent)
                                                    .clickable(enabled = !busy) {
                                                        onSelectServer(index)
                                                        serversExpanded = false
                                                    }
                                                    .padding(horizontal = 10.dp, vertical = 11.dp),
                                                verticalAlignment = Alignment.CenterVertically
                                            ) {
                                                Icon(
                                                    if (isSelected) Icons.Filled.CheckCircle else Icons.Filled.Language,
                                                    contentDescription = null,
                                                    tint = if (isSelected) Color(0xFF6B9EFF) else p.secondaryText,
                                                    modifier = Modifier.size(18.dp)
                                                )
                                                Spacer(Modifier.width(10.dp))
                                                Column(Modifier.weight(1f)) {
                                                    Text(
                                                        countryFromLink(server.link),
                                                        color = p.primaryText,
                                                        fontSize = 12.sp,
                                                        fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium
                                                    )
                                                    Text("Server ${index + 1}", color = p.secondaryText, fontSize = 9.sp)
                                                }
                                                Text(
                                                    if (server.delayMs > 0L) "${server.delayMs} ms" else "--",
                                                    color = Color(0xFF6B9EFF),
                                                    fontSize = 11.sp,
                                                    fontWeight = FontWeight.SemiBold
                                                )
                                            }
                                            if (index != servers.lastIndex) {
                                                HorizontalDivider(color = p.border)
                                            }
                                        }
                                    }
                                }
                            }
                        }
                        Spacer(Modifier.height(12.dp))
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            MiniInfoCard(Modifier.weight(1f), "ENCRYPTED", "VPN TUNNEL", Icons.Filled.Lock, p)
                            MiniInfoCard(Modifier.weight(1f), "AUTO PICK", "BEST SERVER", Icons.Filled.Speed, p)
                        }
                    }
                    "STATS" -> Column(
                        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(bottom = 12.dp),
                        verticalArrangement = Arrangement.Center
                    ) {
                        Text(
                            "NETWORK OVERVIEW",
                            color = p.primaryText,
                            fontSize = 23.sp,
                            fontWeight = FontWeight.Bold
                        )
                        Text(
                            "Your NEXA connection in real time",
                            color = p.secondaryText,
                            fontSize = 11.sp
                        )
                        Spacer(Modifier.height(16.dp))
                        GlassPanel(Modifier.fillMaxWidth(), darkTheme) {
                            StatLine("DOWNLOAD SPEED", formatRate(downloadRate), p)
                            HorizontalDivider(color = p.border)
                            StatLine("UPLOAD SPEED", formatRate(uploadRate), p)
                            HorizontalDivider(color = p.border)
                            StatLine("SERVER COUNTRY", countryFromLink(serverLink), p)
                            HorizontalDivider(color = p.border)
                            StatLine("CONNECTION TIME", if (connected && connectedAtMillis > 0L) formatDuration(elapsedNow - connectedAtMillis) else "00:00:00", p)
                            HorizontalDivider(color = p.border)
                            StatLine("LATENCY", if (delayMs > 0) "$delayMs ms" else "--", p)
                            HorizontalDivider(color = p.border)
                            StatLine("STATUS", statusLabel, p)
                        }
                        Spacer(Modifier.height(16.dp))
                        Text(
                            "Traffic statistics are reported by Android while the VPN is active.",
                            color = p.secondaryText,
                            fontSize = 10.sp
                        )
                    }
                    else -> Column(
                        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(bottom = 12.dp)
                    ) {
                        Text("SETTINGS", color = p.primaryText, fontSize = 24.sp, fontWeight = FontWeight.Bold)
                        Text("Make NEXA work the way you like.", color = p.secondaryText, fontSize = 11.sp)
                        Spacer(Modifier.height(18.dp))
                        GlassPanel(Modifier.fillMaxWidth(), darkTheme) {
                            SettingsHeader("APPEARANCE", Icons.Filled.Tune, p.primaryText)
                            SettingSwitch("Dark appearance", darkTheme, p.primaryText, onThemeChange,
                                leading = if (darkTheme) Icons.Filled.DarkMode else Icons.Filled.LightMode)
                        }
                        Spacer(Modifier.height(12.dp))
                        GlassPanel(Modifier.fillMaxWidth(), darkTheme) {
                            SettingsHeader("NOTIFICATIONS", Icons.Filled.Notifications, p.primaryText)
                            SettingSwitch("Service announcements", notificationsEnabled, p.primaryText, {
                                notificationsEnabled = it
                                onNotificationsChange(it)
                            }, leading = Icons.Filled.Notifications)
                            Text("Receive important server and service announcements.", color = p.secondaryText, fontSize = 11.sp, lineHeight = 16.sp)
                        }
                        Spacer(Modifier.height(12.dp))
                        GlassPanel(Modifier.fillMaxWidth(), darkTheme) {
                            SettingsHeader("CONNECTION TEST", Icons.Filled.Speed, p.primaryText)
                            SettingsChoice("Ping timeout", "Longer timeout can help slower networks.",
                                listOf("2 sec" to 2, "3 sec" to 3, "5 sec" to 5, "8 sec" to 8), pingTimeoutSeconds, onPingTimeoutChange, p)
                            HorizontalDivider(color = p.border)
                            SettingsChoice("Server scan limit", "More servers take longer to check.",
                                listOf("30" to 30, "60" to 60, "100" to 100, "200" to 200), serverScanLimit, onServerScanLimitChange, p)
                        }
                        Spacer(Modifier.height(12.dp))
                        GlassPanel(Modifier.fillMaxWidth(), darkTheme) {
                            SettingsHeader("APP PREFERENCES", Icons.Filled.Settings, p.primaryText)
                            SettingsAction("Check for updates", "Current version ${BuildConfig.VERSION_NAME}", Icons.Filled.Update, p, onCheckUpdates)
                            HorizontalDivider(color = p.border)
                            SettingsAction("About NEXA", "Developer, version and app information", Icons.Filled.Info, p) { showAbout = true }
                        }
                        Spacer(Modifier.height(12.dp))
                        GlassPanel(Modifier.fillMaxWidth(), darkTheme) {
                            SettingsHeader("SECURITY", Icons.Filled.Shield, p.primaryText)
                            Text("NEXA uses Android VPN permissions to create a secure tunnel. You can disconnect at any time from the Home screen.", color = p.secondaryText, fontSize = 12.sp, lineHeight = 18.sp)
                        }
                        Spacer(Modifier.height(12.dp))
                        Text("NEXA VPN  â€¢  ${BuildConfig.VERSION_NAME}", color = p.secondaryText, fontSize = 9.sp, modifier = Modifier.align(Alignment.CenterHorizontally))
                    }
                }
            }

            // Fixed three-item glass navigation: no overlap with scrollable page content.
            Row(
                modifier = Modifier.fillMaxWidth().padding(top = 8.dp, bottom = 8.dp)
                    .clip(RoundedCornerShape(24.dp))
                    .background(Brush.linearGradient(listOf(p.panel.copy(alpha = 0.96f), p.panel.copy(alpha = 0.78f))))
                    .border(1.dp, p.border, RoundedCornerShape(24.dp))
                    .padding(horizontal = 7.dp, vertical = 7.dp),
                horizontalArrangement = Arrangement.spacedBy(5.dp)
            ) {
                NavItem("HOME", Icons.Filled.Home, selectedTab == "HOME", p, Modifier.weight(1f)) { selectedTab = "HOME" }
                NavItem("STATS", Icons.Filled.BarChart, selectedTab == "STATS", p, Modifier.weight(1f)) { selectedTab = "STATS" }
                NavItem("SETTINGS", Icons.Filled.Settings, selectedTab == "SETTINGS", p, Modifier.weight(1f)) { selectedTab = "SETTINGS" }
            }
        }
    }
}

@Composable
private fun ConnectControl(
    connected: Boolean,
    busy: Boolean,
    darkTheme: Boolean,
    onConnect: () -> Unit,
    onDisconnect: () -> Unit
) {
    val pulse = rememberInfiniteTransition(label = "connectPulse")

    val ringScale by pulse.animateFloat(
        initialValue = 0.97f,
        targetValue = 1.035f,
        animationSpec = infiniteRepeatable(
            animation = tween(
                durationMillis = if (busy) 700 else 2200,
                easing = FastOutSlowInEasing
            ),
            repeatMode = RepeatMode.Reverse
        ),
        label = "ringScale"
    )

    val buttonScale by animateFloatAsState(
        targetValue = if (busy) 0.97f else 1f,
        animationSpec = tween(220),
        label = "buttonScale"
    )

    val accent = if (connected) Color(0xFF39C99A) else Color(0xFF6B9EFF)
    val buttonColor = if (darkTheme) Color(0xFF191D26) else Color(0xFFFFFFFF)
    val iconColor = if (darkTheme) Color(0xFFF4F6FA) else Color(0xFF202633)

    Box(
        modifier = Modifier.size(236.dp),
        contentAlignment = Alignment.Center
    ) {
        // Outer subtle ring
        Box(
            modifier = Modifier
                .size(224.dp)
                .graphicsLayer {
                    scaleX = ringScale
                    scaleY = ringScale
                    alpha = if (connected || busy) 0.55f else 0.22f
                }
                .border(
                    width = 1.dp,
                    color = accent.copy(alpha = 0.35f),
                    shape = CircleShape
                )
        )

        // Inner ambient glow
        Box(
            modifier = Modifier
                .size(190.dp)
                .background(
                    Brush.radialGradient(
                        colors = listOf(
                            accent.copy(alpha = if (connected) 0.15f else 0.09f),
                            Color.Transparent
                        )
                    ),
                    CircleShape
                )
        )

        Surface(
            onClick = {
                if (connected) {
                    onDisconnect()
                } else if (!busy) {
                    onConnect()
                }
            },
            modifier = Modifier
                .size(158.dp)
                .graphicsLayer {
                    scaleX = buttonScale
                    scaleY = buttonScale
                },
            enabled = connected || !busy,
            shape = CircleShape,
            color = buttonColor,
            border = androidx.compose.foundation.BorderStroke(
                width = 1.dp,
                color = if (darkTheme) Color(0xFF343A46) else Color(0xFFE5E8EF)
            ),
            shadowElevation = if (darkTheme) 12.dp else 7.dp
        ) {
            Column(
                modifier = Modifier.fillMaxSize(),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center
            ) {
                Icon(
                    imageVector = when {
                        connected -> Icons.Filled.CheckCircle
                        busy -> Icons.Filled.Autorenew
                        else -> Icons.Filled.PowerSettingsNew
                    },
                    contentDescription = null,
                    tint = accent,
                    modifier = Modifier.size(38.dp)
                )

                Spacer(Modifier.height(12.dp))

                Text(
                    text = when {
                        connected -> "CONNECTED"
                        busy -> "CONNECTING"
                        else -> "CONNECT"
                    },
                    color = iconColor,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = 1.4.sp
                )
            }
        }
    }
}

@Composable
private fun NavItem(
    label: String,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    selected: Boolean,
    p: NexaPalette,
    modifier: Modifier,
    onClick: () -> Unit
) {
    val accent = Color(0xFF6B9EFF)

    Column(
        modifier
            .clip(RoundedCornerShape(16.dp))
            .background(
                if (selected) accent.copy(alpha = 0.13f)
                else Color.Transparent
            )
            .clickable(onClick = onClick)
            .padding(vertical = 9.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Icon(
            icon,
            contentDescription = label,
            tint = if (selected) accent else p.secondaryText,
            modifier = Modifier.size(20.dp)
        )
        Spacer(Modifier.height(4.dp))
        Text(
            label,
            color = if (selected) accent else p.secondaryText,
            fontSize = 8.sp,
            fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
            letterSpacing = 0.7.sp
        )
    }
}

@Composable
private fun MiniInfoCard(
    modifier: Modifier,
    title: String,
    subtitle: String,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    p: NexaPalette
) {
    Row(
        modifier
            .clip(RoundedCornerShape(16.dp))
            .background(p.panel.copy(alpha = 0.92f))
            .border(1.dp, p.border, RoundedCornerShape(16.dp))
            .padding(horizontal = 12.dp, vertical = 13.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            modifier = Modifier
                .size(32.dp)
                .clip(RoundedCornerShape(10.dp))
                .background(Color(0x146B9EFF)),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                icon,
                null,
                tint = Color(0xFF6B9EFF),
                modifier = Modifier.size(17.dp)
            )
        }
        Spacer(Modifier.width(9.dp))
        Column {
            Text(
                title,
                color = p.primaryText,
                fontSize = 9.sp,
                fontWeight = FontWeight.Bold
            )
            Text(
                subtitle,
                color = p.secondaryText,
                fontSize = 8.sp
            )
        }
    }
}

@Composable
private fun SettingsHeader(
    title: String,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    textColor: Color
) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(icon, null, tint = Color(0xFF6B9EFF), modifier = Modifier.size(19.dp))
        Spacer(Modifier.width(10.dp))
        Text(title, color = textColor, fontSize = 12.sp, fontWeight = FontWeight.Bold, letterSpacing = 0.8.sp)
    }
}

@Composable
private fun SettingsAction(
    title: String,
    subtitle: String,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    palette: NexaPalette,
    onClick: () -> Unit
) {
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).clickable(onClick = onClick)
            .padding(vertical = 12.dp, horizontal = 2.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(Modifier.size(38.dp).clip(RoundedCornerShape(11.dp)).background(Color(0x146B9EFF)), contentAlignment = Alignment.Center) {
            Icon(icon, null, tint = Color(0xFF6B9EFF), modifier = Modifier.size(19.dp))
        }
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Text(title, color = palette.primaryText, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, lineHeight = 18.sp)
            Text(subtitle, color = palette.secondaryText, fontSize = 11.sp, lineHeight = 16.sp)
        }
        Spacer(Modifier.width(6.dp))
        Icon(Icons.Filled.ChevronRight, null, tint = palette.secondaryText, modifier = Modifier.size(20.dp))
    }
}

@Composable
private fun SettingsChoice(
    title: String,
    subtitle: String,
    options: List<Pair<String, Int>>,
    selected: Int,
    onSelected: (Int) -> Unit,
    palette: NexaPalette
) {
    Column(Modifier.fillMaxWidth().padding(vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(7.dp)) {
        Text(title, color = palette.primaryText, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, lineHeight = 18.sp)
        Text(subtitle, color = palette.secondaryText, fontSize = 11.sp, lineHeight = 16.sp)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
            options.forEach { option ->
                FilterChip(
                    selected = selected == option.second,
                    onClick = { onSelected(option.second) },
                    label = { Text(option.first, fontSize = 11.sp, maxLines = 1) },
                    modifier = Modifier.weight(1f),
                    colors = FilterChipDefaults.filterChipColors(
                        selectedContainerColor = Color(0xFF244B78),
                        selectedLabelColor = Color.White,
                        labelColor = palette.primaryText
                    )
                )
            }
        }
    }
}
@Composable
private fun SettingSwitch(
    label: String,
    checked: Boolean,
    textColor: Color,
    onCheckedChange: (Boolean) -> Unit,
    leading: androidx.compose.ui.graphics.vector.ImageVector? = null
) {
    Row(modifier = Modifier.fillMaxWidth().padding(vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
        if (leading != null) {
            Icon(leading, null, tint = Color(0xFF6B9EFF), modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(10.dp))
        }
        Text(label, color = textColor, fontSize = 13.sp, lineHeight = 18.sp, modifier = Modifier.weight(1f))
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}










@Composable
private fun AboutLine(label: String, value: String, palette: NexaPalette) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(label, color = palette.secondaryText, fontSize = 12.sp, lineHeight = 18.sp)
        Spacer(Modifier.width(12.dp))
        Text(
            value, color = palette.primaryText, fontSize = 12.sp,
            lineHeight = 18.sp, fontWeight = FontWeight.SemiBold
        )
    }
}

@Composable
private fun StatLine(label: String, value: String, palette: NexaPalette) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(vertical = 11.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            label, color = palette.secondaryText, fontSize = 11.sp,
            lineHeight = 16.sp, fontWeight = FontWeight.Medium,
            modifier = Modifier.weight(1f)
        )
        Spacer(Modifier.width(12.dp))
        Text(
            value, color = palette.primaryText, fontSize = 13.sp,
            lineHeight = 18.sp, fontWeight = FontWeight.SemiBold
        )
    }
}



