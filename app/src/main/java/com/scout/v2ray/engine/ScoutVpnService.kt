package com.scout.v2ray.engine

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import android.provider.Settings
import android.system.OsConstants
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.google.gson.Gson
import com.scout.v2ray.MainActivity
import com.v2ray.ang.service.TProxyService
import com.scout.v2ray.model.*
import go.Seq
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import libv2ray.CoreCallbackHandler
import libv2ray.CoreController
import libv2ray.Libv2ray
import libv2ray.ProcessFinder
import java.net.InetSocketAddress
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

class ScoutVpnService : VpnService() {

    companion object {
        const val CHANNEL_ID = "scout_vpn_shield_channel"
        const val NOTIFICATION_ID = 2002
        const val ACTION_CONNECT = "com.scout.v2ray.ACTION_VPN_CONNECT"
        const val ACTION_DISCONNECT = "com.scout.v2ray.ACTION_VPN_DISCONNECT"
        const val ACTION_HOT_SWAP = "com.scout.v2ray.ACTION_VPN_HOT_SWAP"
        const val ACTION_SYNC_CONFIG = "com.scout.v2ray.ACTION_VPN_SYNC_CONFIG"
        const val ACTION_VPN_STATE_BROADCAST = "com.scout.v2ray.VPN_STATE_UPDATE"

        const val EXTRA_NODE_JSON = "extra_node_json"
        const val EXTRA_SETTINGS_JSON = "extra_settings_json"
        const val EXTRA_CANDIDATES_JSON = "extra_candidates_json"
        const val EXTRA_BLOCKED_IPS = "extra_blocked_ips"
        const val EXTRA_DIRECT_IPS = "extra_direct_ips"
        const val EXTRA_VPN_IPS = "extra_vpn_ips"
        const val EXTRA_DIRECT_PKGS = "extra_direct_pkgs"
		
		const val EXTRA_FW_SETTINGS_JSON = "extra_fw_settings_json"
        const val EXTRA_APP_GRANULAR_JSON = "extra_app_granular_json"
		
		const val ACTION_REBUILD_TUN = "com.scout.v2ray.ACTION_VPN_REBUILD_TUN"
		const val ACTION_SYNC_CANDIDATES = "com.scout.v2ray.ACTION_VPN_SYNC_CANDIDATES"

        fun saveAllFirewallAndVpnPrefs(ctx: Context) {
            try {
                val prefs = ctx.applicationContext.getSharedPreferences("scout_vpn_fw_prefs", Context.MODE_PRIVATE)
                prefs.edit()
                    .putString("vpn_settings", gson.toJson(_vpnSettings.value))
                    .putString("fw_settings", gson.toJson(_universalFw.value))
                    .putString("granular_apps", gson.toJson(_granularAppRules.value))
                    .putString("ip_rules", gson.toJson(ipCustomRules.toMap()))
                    .apply()
            } catch (_: Throwable) {}
        }

        fun loadAllFirewallAndVpnPrefs(ctx: Context) {
            try {
                val prefs = ctx.applicationContext.getSharedPreferences("scout_vpn_fw_prefs", Context.MODE_PRIVATE)
                prefs.getString("vpn_settings", null)?.let {
                    _vpnSettings.value = gson.fromJson(it, VpnEngineSettings::class.java)
                }
                prefs.getString("fw_settings", null)?.let {
                    _universalFw.value = gson.fromJson(it, UniversalFirewallSettings::class.java)
                }
                prefs.getString("granular_apps", null)?.let {
                    val arr = gson.fromJson(it, Array<AppGranularFirewallRule>::class.java)
                    if (arr != null && arr.isNotEmpty()) _granularAppRules.value = arr.toList()
                }
                prefs.getString("ip_rules", null)?.let { json ->
                    val type = object : com.google.gson.reflect.TypeToken<Map<String, FirewallRuleAction>>() {}.type
                    val map: Map<String, FirewallRuleAction>? = gson.fromJson(json, type)
                    if (map != null) {
                        ipCustomRules.clear()
                        ipCustomRules.putAll(map)
                    }
                }
            } catch (_: Throwable) {}
        }

        private val _universalFw = MutableStateFlow(UniversalFirewallSettings())
        val universalFw: StateFlow<UniversalFirewallSettings> = _universalFw

        private val _granularAppRules = MutableStateFlow<List<AppGranularFirewallRule>>(emptyList())
        val granularAppRules: StateFlow<List<AppGranularFirewallRule>> = _granularAppRules

        fun updateUniversalFirewall(newFw: UniversalFirewallSettings) {
            _universalFw.value = newFw
        }

        fun updateGranularAppRule(updated: AppGranularFirewallRule) {
            _granularAppRules.value = _granularAppRules.value.map {
                if (it.packageName == updated.packageName) updated else it
            }
        }

        fun bulkSetMobileDataForAllApps(allowMobile: Boolean) {
            _granularAppRules.value = _granularAppRules.value.map { it.copy(allowMobileData = allowMobile) }
        }

        fun resetAllGranularAppRules() {
            _granularAppRules.value = _granularAppRules.value.map {
                it.copy(allowWifi = true, allowMobileData = true, bypassVpn = false, isolateApp = false)
            }
        }
		
		        fun ensureAppsLoaded(ctx: Context) {
            if (_granularAppRules.value.isNotEmpty()) return
            CoroutineScope(Dispatchers.IO).launch {
                try {
                    val pm = ctx.applicationContext.packageManager
                    val myPkg = ctx.applicationContext.packageName
                    val apps = pm.getInstalledApplications(0)
                    val granularList = apps.mapNotNull { ai ->
                        val pkg = ai.packageName ?: return@mapNotNull null
                        if (pkg == myPkg) return@mapNotNull null
                        val label = try { pm.getApplicationLabel(ai).toString() } catch (_: Throwable) { pkg }
                        val isSys = (ai.flags and android.content.pm.ApplicationInfo.FLAG_SYSTEM) != 0
                        AppGranularFirewallRule(
                            packageName = pkg,
                            appName = label,
                            uid = ai.uid,
                            isSystemApp = isSys
                        )
                    }.distinctBy { it.packageName }.sortedWith(compareBy({ it.isSystemApp }, { it.appName.lowercase() }))

                    _granularAppRules.value = granularList
                    if (_appRules.value.isEmpty()) {
                        _appRules.value = granularList.filter { !it.isSystemApp }.map {
                            FirewallAppRule(it.packageName, it.appName, it.uid)
                        }
                    }
                } catch (_: Throwable) {}
            }
        }

        private val gson = Gson()
        private val coreEnvReady = AtomicBoolean(false)

        private val _isVpnRunning = MutableStateFlow(false)
        val isVpnRunning: StateFlow<Boolean> = _isVpnRunning

        private val _activeNode = MutableStateFlow<VpnNode?>(null)
        val activeNode: StateFlow<VpnNode?> = _activeNode

        private val _liveDelayMs = MutableStateFlow(-1L)
        val liveDelayMs: StateFlow<Long> = _liveDelayMs

        private val _vpnSettings = MutableStateFlow(VpnEngineSettings())
        val vpnSettings: StateFlow<VpnEngineSettings> = _vpnSettings

        private val _appRules = MutableStateFlow<List<FirewallAppRule>>(emptyList())
        val appRules: StateFlow<List<FirewallAppRule>> = _appRules

        private val _trafficLog = MutableStateFlow<List<NetworkTrafficEvent>>(emptyList())
        val trafficLog: StateFlow<List<NetworkTrafficEvent>> = _trafficLog

        private val _blockedAdsCount = MutableStateFlow(0L)
        val blockedAdsCount: StateFlow<Long> = _blockedAdsCount
        data class HotspotVpnStatus(
            val isNetworkReady: Boolean = false,
            val connectionType: String = "Нет локальной сети",
            val localIp: String = "—",
            val subnetMask: String = "255.255.255.0",
            val gatewayIp: String = "—",
            val hostName: String = android.os.Build.MODEL ?: "Android-Scout",
            val dnsServers: String = "1.1.1.1, 8.8.8.8",
            val socksPort: Int = 10808,
            val httpPort: Int = 10809,
            val lanNeighborsIps: List<String> = emptyList(),
            val vpnConnectedClientsIps: List<String> = emptyList()
        )

        fun inspectHotspotAndClients(ctx: Context? = instance): HotspotVpnStatus {
            val sPort = _vpnSettings.value.socksPort
            val hPort = sPort + 1
            var foundIp = ""
            var foundMask = "255.255.255.0"
            var foundGateway = ""
            var connType = "Точка доступа / Локальная сеть"

            try {
                val cm = ctx?.getSystemService(ConnectivityManager::class.java)
                val physNet = NetworkResolver.getPhysicalNonVpnNetwork(ctx)
                val lp = if (physNet != null) cm?.getLinkProperties(physNet) else null
                if (lp != null) {
                    val v4Link = lp.linkAddresses.firstOrNull { it.address is java.net.Inet4Address }
                    if (v4Link != null) {
                        foundIp = v4Link.address.hostAddress ?: ""
                        val prefix = v4Link.prefixLength
                        val maskInt = if (prefix == 0) 0 else (-1 shl (32 - prefix))
                        foundMask = "${(maskInt ushr 24) and 0xFF}.${(maskInt ushr 16) and 0xFF}.${(maskInt ushr 8) and 0xFF}.${maskInt and 0xFF}"
                    }
                    foundGateway = lp.routes.firstOrNull { it.isDefaultRoute && it.gateway is java.net.Inet4Address }?.gateway?.hostAddress ?: ""
                    connType = "Локальная Wi-Fi сеть (раздача по LAN)"
                }
            } catch (_: Throwable) {}

            if (foundIp.isEmpty()) {
                try {
                    val ifaces = java.net.NetworkInterface.getNetworkInterfaces()
                    while (ifaces != null && ifaces.hasMoreElements()) {
                        val nif = ifaces.nextElement()
                        val name = nif.name.lowercase()
                        if (!nif.isUp || nif.isLoopback || name.contains("tun") || name.contains("rmnet") || name.contains("ccmni")) continue
                        for (addr in nif.inetAddresses) {
                            val ip = addr.hostAddress ?: continue
                            if (!addr.isLoopbackAddress && ip.contains(".") && !ip.startsWith("10.10.14.")) {
                                foundIp = ip
                                foundGateway = ip
                                connType = "Точка доступа Wi-Fi / USB-модем"
                                break
                            }
                        }
                        if (foundIp.isNotEmpty()) break
                    }
                } catch (_: Throwable) {}
            }

            if (foundGateway.isEmpty() && foundIp.isNotEmpty()) foundGateway = foundIp

            val lanClients = mutableListOf<String>()
            try {
                java.io.File("/proc/net/arp").takeIf { it.exists() }?.forEachLine { line ->
                    val parts = line.trim().split(Regex("\\s+"))
                    if (parts.size >= 4 && parts[0].contains(".") && parts[2] != "0x0" && parts[3] != "00:00:00:00:00:00") {
                        if (!parts[0].startsWith("10.10.14.") && parts[0] != foundGateway) lanClients.add(parts[0])
                    }
                }
            } catch (_: Throwable) {}

            val vpnClients = mutableSetOf<String>()
            val targetPortsHex = setOf(String.format("%04X", sPort), String.format("%04X", hPort))
            listOf("/proc/net/tcp", "/proc/net/tcp6").forEach { path ->
                try {
                    java.io.File(path).takeIf { it.exists() }?.forEachLine { line ->
                        val parts = line.trim().split(Regex("\\s+"))
                        if (parts.size >= 4 && parts[3] == "01") {
                            val localPortHex = parts[1].substringAfter(":", "").uppercase()
                            if (localPortHex in targetPortsHex) {
                                val remHex = parts[2].substringBefore(":")
                                val remoteIp = parseProcHexIp(remHex)
                                if (remoteIp.isNotEmpty() && remoteIp != "127.0.0.1" && remoteIp != "0.0.0.0") {
                                    vpnClients.add(remoteIp)
                                }
                            }
                        }
                    }
                } catch (_: Throwable) {}
            }

            return HotspotVpnStatus(
                isNetworkReady = foundIp.isNotEmpty(),
                connectionType = connType,
                localIp = foundIp.ifEmpty { "Не подключено" },
                subnetMask = foundMask,
                gatewayIp = foundGateway.ifEmpty { "—" },
                hostName = android.os.Build.MODEL ?: "Android-Scout",
                dnsServers = "${_vpnSettings.value.customDns}, 8.8.8.8",
                socksPort = sPort,
                httpPort = hPort,
                lanNeighborsIps = lanClients.distinct(),
                vpnConnectedClientsIps = vpnClients.toList()
            )
        }

        private fun parseProcHexIp(hex: String): String {
            return try {
                val clean = if (hex.length == 32) hex.takeLast(8) else hex
                if (clean.length != 8) return ""
                val b1 = clean.substring(6, 8).toInt(16)
                val b2 = clean.substring(4, 6).toInt(16)
                val b3 = clean.substring(2, 4).toInt(16)
                val b4 = clean.substring(0, 2).toInt(16)
                "$b1.$b2.$b3.$b4"
            } catch (_: Throwable) { "" }
        }

        val ipCustomRules = ConcurrentHashMap<String, FirewallRuleAction>()
        var instance: ScoutVpnService? = null
        private var uiReceiverRegistered = false

        fun ensureUiStateReceiver(ctx: Context) {
            if (uiReceiverRegistered) return
            uiReceiverRegistered = true
            val filter = IntentFilter(ACTION_VPN_STATE_BROADCAST)
            val receiver = object : BroadcastReceiver() {
                override fun onReceive(context: Context?, intent: Intent?) {
                    if (intent == null) return
                    _isVpnRunning.value = intent.getBooleanExtra("running", false)
                    _liveDelayMs.value = intent.getLongExtra("delay", -1L)
                    _blockedAdsCount.value = intent.getLongExtra("ads", 0L)
                    intent.getStringExtra(EXTRA_NODE_JSON)?.let { json ->
                        try { _activeNode.value = gson.fromJson(json, VpnNode::class.java) } catch (_: Throwable) {}
                    }
                }
            }
            val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) ContextCompat.RECEIVER_NOT_EXPORTED else 0
            ContextCompat.registerReceiver(ctx.applicationContext, receiver, filter, flags)
        }
        fun buildServiceIntent(ctx: Context, actionStr: String, node: VpnNode? = _activeNode.value): Intent {
            val engine = ScoutForegroundService.engineInstance
            val settings = _vpnSettings.value
            val candidates = engine?.getNodesForBucketAndCategory(settings.autoPilotBucketCode, AccessCategory.ALL)?.take(20) ?: emptyList()
            val blockedIps = ArrayList(ipCustomRules.filterValues { it == FirewallRuleAction.BLOCK }.keys)
            val directIps = ArrayList(ipCustomRules.filterValues { it == FirewallRuleAction.DIRECT_BYPASS }.keys)
            val vpnIps = ArrayList(ipCustomRules.filterValues { it == FirewallRuleAction.VPN_ONLY }.keys)
            val directPkgs = ArrayList(_appRules.value.filter { it.action == FirewallRuleAction.DIRECT_BYPASS }.map { it.packageName })

            return Intent(ctx, ScoutVpnService::class.java).apply {
                action = actionStr
                if (node != null) putExtra(EXTRA_NODE_JSON, gson.toJson(node))
                putExtra(EXTRA_SETTINGS_JSON, gson.toJson(settings))
                putExtra(EXTRA_CANDIDATES_JSON, gson.toJson(candidates))
                putStringArrayListExtra(EXTRA_BLOCKED_IPS, blockedIps)
                putStringArrayListExtra(EXTRA_DIRECT_IPS, directIps)
                putStringArrayListExtra(EXTRA_VPN_IPS, vpnIps)
                putStringArrayListExtra(EXTRA_DIRECT_PKGS, directPkgs)
				putExtra(EXTRA_FW_SETTINGS_JSON, gson.toJson(_universalFw.value))
                putExtra(EXTRA_APP_GRANULAR_JSON, gson.toJson(_granularAppRules.value))
            }
        }

        fun updateSettings(newSettings: VpnEngineSettings) {
            _vpnSettings.value = newSettings
        }

        fun selectNodeForInstantConnect(ctx: Context, node: VpnNode) {
            _activeNode.value = node
        }

        fun setAppRule(pkg: String, action: FirewallRuleAction) {
            _appRules.value = _appRules.value.map {
                if (it.packageName == pkg) it.copy(action = action) else it
            }
        }

        fun setIpRule(ip: String, action: FirewallRuleAction) {
            ipCustomRules[ip] = action
            _trafficLog.value = _trafficLog.value.map {
                if (it.remoteIp == ip) it.copy(ipRule = action) else it
            }
        }
    }

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var tunInterface: ParcelFileDescriptor? = null
    private var tun2SocksService: TProxyService? = null
    private var coreController: CoreController? = null
    private var watchdogJob: Job? = null
    private var startTunnelJob: Job? = null
    private val trafficCounter = AtomicLong(0L)
    private val isStartingOrSwapping = AtomicBoolean(false)
    @Volatile private var lastPhysicalNetId: Long = -1L

    private var daemonNode: VpnNode? = null
    private var daemonSettings: VpnEngineSettings = VpnEngineSettings()
    private var daemonCandidates: List<VpnNode> = emptyList()
    private var daemonBlockedIps: Set<String> = emptySet()
    private var daemonDirectIps: Set<String> = emptySet()
    private var daemonVpnIps: Set<String> = emptySet()
    private var daemonDirectPkgs: Set<String> = emptySet()
	private var daemonFwSettings: UniversalFirewallSettings = UniversalFirewallSettings()
    private var daemonGranularApps: List<AppGranularFirewallRule> = emptyList()

    override fun onCreate() {
        super.onCreate()
        instance = this
        createNotificationChannel()
        val policy = android.os.StrictMode.ThreadPolicy.Builder().permitAll().build()
        android.os.StrictMode.setThreadPolicy(policy)
        SpeedAndTunnelTester.ensureXrayCoreInitialized(this)
        val ctrl = Libv2ray.newCoreController(object : CoreCallbackHandler {
            override fun startup(): Long {
                NetworkResolver.log("⚙️ [Xray-Core] Callback startup()")
                return 0L
            }
            override fun shutdown(): Long {
                NetworkResolver.log("🛑 [Xray-Core] Callback shutdown()")
                return 0L
            }
            override fun onEmitStatus(l: Long, s: String?): Long {
                if (!s.isNullOrBlank()) {
                    NetworkResolver.log("📡 [Xray-Core status=$l] $s")
                }
                return 0L
            }
        })
        try {
            val dialerCls = Class.forName("libv2ray.ProtectedDialer")
            val protectProxy = java.lang.reflect.Proxy.newProxyInstance(
                classLoader,
                arrayOf(dialerCls)
            ) { _, method, args ->
                if (method.name == "protect" && args != null && args.isNotEmpty()) {
                    val fd = (args[0] as? Number)?.toInt() ?: -1
                    if (fd > 0) protect(fd) else false
                } else true
            }
            val regMethod = Libv2ray::class.java.methods.firstOrNull { it.name == "registerProtectedDialer" }
            if (regMethod != null) {
                regMethod.invoke(null, protectProxy)
                NetworkResolver.log("🛡️ [Xray-Core] Зарегистрирован VpnService.protect() для нативных сокетов")
            }
        } catch (_: Throwable) {}
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val cm = getSystemService(ConnectivityManager::class.java)
            if (cm != null) {
                val recentEventsCache = ConcurrentHashMap<String, Long>()
                ctrl.registerProcessFinder(object : ProcessFinder {
                    override fun findProcessByConnection(network: String, srcIP: String, srcPort: Long, destIP: String, destPort: Long): Long {
                        val proto = if (network == "tcp") OsConstants.IPPROTO_TCP else if (network == "udp") OsConstants.IPPROTO_UDP else return -1L
                        return try {
                            val uid = cm.getConnectionOwnerUid(proto, InetSocketAddress(srcIP, srcPort.toInt()), InetSocketAddress(destIP, destPort.toInt()))
                            if (uid > 0 && destIP != "127.0.0.1" && destIP != "10.10.14.1") {
                                val now = System.currentTimeMillis()
                                val cacheKey = "$uid:$destIP:$destPort"
                                val lastTs = recentEventsCache[cacheKey] ?: 0L
                                if (now - lastTs > 5000L) {
                                    recentEventsCache[cacheKey] = now
                                    val pkg = packageManager.getPackagesForUid(uid)?.firstOrNull() ?: "uid.$uid"
									val appRuleObj = daemonGranularApps.find { it.packageName == pkg }
                                    val isPkgBlocked = appRuleObj?.isolateApp == true ||
                                            (daemonFwSettings.blockWhenScreenOff && isScreenOffNow)
                                    val rule = if (isPkgBlocked) FirewallRuleAction.BLOCK else (ipCustomRules[destIP] ?: FirewallRuleAction.ALLOW)
                                    val label = try {
                                        val ai = packageManager.getApplicationInfo(pkg, 0)
                                        packageManager.getApplicationLabel(ai).toString()
                                    } catch (_: Throwable) { pkg }
                                    val st = when (rule) {
                                        FirewallRuleAction.BLOCK -> "BLOCKED_FW"
                                        FirewallRuleAction.DIRECT_BYPASS -> "DIRECT"
                                        else -> "VPN"
                                    }
                                    recordTrafficEvent(pkg, label, destIP, network.uppercase(), destPort.toInt(), network.uppercase(), st)
                                }
                            }
                            uid.toLong()
                        } catch (_: Exception) { -1L }
                    }
                })
            }
        }
		val screenFilter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_USER_PRESENT)
        }
        registerReceiver(screenStateReceiver, screenFilter)
		try {
            val cm = getSystemService(ConnectivityManager::class.java)
            cm?.registerDefaultNetworkCallback(networkChangeCallback)
        } catch (_: Throwable) {}
        coreController = ctrl
        loadInstalledAppsForFirewall()
    }

    override fun onRevoke() {
        stopVpnTunnel()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun parseIncomingExtras(intent: Intent?) {
        if (intent == null) return
        intent.getStringExtra(EXTRA_NODE_JSON)?.let { json ->
            try { daemonNode = gson.fromJson(json, VpnNode::class.java) } catch (_: Throwable) {}
        }
        intent.getStringExtra(EXTRA_SETTINGS_JSON)?.let { json ->
            try { daemonSettings = gson.fromJson(json, VpnEngineSettings::class.java) } catch (_: Throwable) {}
        }
        intent.getStringExtra(EXTRA_CANDIDATES_JSON)?.let { json ->
            try {
                val arr = gson.fromJson(json, Array<VpnNode>::class.java)
                if (arr != null) daemonCandidates = arr.toList()
            } catch (_: Throwable) {}
        }
        intent.getStringArrayListExtra(EXTRA_BLOCKED_IPS)?.let { daemonBlockedIps = it.toSet() }
        intent.getStringArrayListExtra(EXTRA_DIRECT_IPS)?.let { daemonDirectIps = it.toSet() }
        intent.getStringArrayListExtra(EXTRA_VPN_IPS)?.let { daemonVpnIps = it.toSet() }
        intent.getStringArrayListExtra(EXTRA_DIRECT_PKGS)?.let { daemonDirectPkgs = it.toSet() }
		intent.getStringExtra(EXTRA_FW_SETTINGS_JSON)?.let { json ->
            try { daemonFwSettings = gson.fromJson(json, UniversalFirewallSettings::class.java) } catch (_: Throwable) {}
        }
        intent.getStringExtra(EXTRA_APP_GRANULAR_JSON)?.let { json ->
            try {
                val arr = gson.fromJson(json, Array<AppGranularFirewallRule>::class.java)
                if (arr != null) daemonGranularApps = arr.toList()
            } catch (_: Throwable) {}
        }
    }

    private fun broadcastStateToUi(running: Boolean, delayMs: Long) {
        _isVpnRunning.value = running
        _liveDelayMs.value = delayMs
        val intent = Intent(ACTION_VPN_STATE_BROADCAST).apply {
            `package` = packageName
            putExtra("running", running)
            putExtra("delay", delayMs)
            putExtra("ads", _blockedAdsCount.value)
            daemonNode?.let { putExtra(EXTRA_NODE_JSON, gson.toJson(it)) }
        }
        sendBroadcast(intent)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        parseIncomingExtras(intent)
        val prefs = getSharedPreferences("vpn_daemon_prefs", Context.MODE_PRIVATE)
        if (daemonNode != null) {
            prefs.edit().putString("last_node_json", gson.toJson(daemonNode)).apply()
        } else {
            prefs.getString("last_node_json", null)?.let { saved ->
                try { daemonNode = gson.fromJson(saved, VpnNode::class.java) } catch (_: Throwable) {}
            }
        }

        val isSystemAlwaysOn = (intent == null || intent.action == SERVICE_INTERFACE)
        when {
            isSystemAlwaysOn || intent?.action == ACTION_CONNECT -> {
                startForeground(NOTIFICATION_ID, buildNotification("Запуск VPN и Щита..."))
                startVpnTunnel()
            }
            intent?.action == ACTION_HOT_SWAP || intent?.action == ACTION_SYNC_CONFIG -> {
                tun2SocksService?.stopTun2Socks()
                tun2SocksService = null
                try { if (coreController?.isRunning == true) coreController?.stopLoop() } catch (_: Throwable) {}
                try { Thread.sleep(80L); tunInterface?.close() } catch (_: Throwable) {}
                tunInterface = null
                startForeground(NOTIFICATION_ID, buildNotification("Переключение узла VPN..."))
                startVpnTunnel()
            }
            intent?.action == ACTION_REBUILD_TUN -> {
                tun2SocksService?.stopTun2Socks()
                tun2SocksService = null
                try { if (coreController?.isRunning == true) coreController?.stopLoop() } catch (_: Throwable) {}
                try { Thread.sleep(80L); tunInterface?.close() } catch (_: Throwable) {}
                tunInterface = null
                startForeground(NOTIFICATION_ID, buildNotification("Применение правил брандмауэра..."))
                startVpnTunnel()
            }
			intent?.action == ACTION_SYNC_CANDIDATES -> { /* parseIncomingExtras уже обновил daemonCandidates */ }
            intent?.action == ACTION_DISCONNECT -> {
                stopVpnTunnel()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }
        return START_STICKY
    }

    private fun loadInstalledAppsForFirewall() {
        serviceScope.launch {
            try {
                val pm = packageManager
                val existingMap = _granularAppRules.value.associateBy { it.packageName }
                val apps = pm.getInstalledApplications(0)
                val granularList = apps.mapNotNull { ai ->
                    val pkg = ai.packageName ?: return@mapNotNull null
                    if (pkg == packageName) return@mapNotNull null
                    val label = try { pm.getApplicationLabel(ai).toString() } catch (_: Throwable) { pkg }
                    val isSys = (ai.flags and android.content.pm.ApplicationInfo.FLAG_SYSTEM) != 0
                    val prev = existingMap[pkg]
                    AppGranularFirewallRule(
                        packageName = pkg,
                        appName = label,
                        uid = ai.uid,
                        isSystemApp = isSys,
                        allowWifi = prev?.allowWifi ?: true,
                        allowMobileData = prev?.allowMobileData ?: true,
                        bypassVpn = prev?.bypassVpn ?: false,
                        isolateApp = prev?.isolateApp ?: false
                    )
                }.distinctBy { it.packageName }.sortedWith(compareBy({ it.isSystemApp }, { it.appName.lowercase() }))

                _granularAppRules.value = granularList
                daemonGranularApps = granularList
                if (_appRules.value.isEmpty()) {
                    _appRules.value = granularList.filter { !it.isSystemApp }.map {
                        FirewallAppRule(it.packageName, it.appName, it.uid)
                    }
                }
            } catch (_: Throwable) {}
        }
    }

    private suspend fun runVpnPreflightCheck(node: VpnNode): Boolean {
        val cm = getSystemService(ConnectivityManager::class.java)
        val physNet = NetworkResolver.getPhysicalNonVpnNetwork(this)
        val caps = if (physNet != null) cm?.getNetworkCapabilities(physNet) else null
        val transportName = when {
            caps?.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) == true -> "Wi-Fi (Прямой)"
            caps?.hasTransport(android.net.NetworkCapabilities.TRANSPORT_CELLULAR) == true -> "Мобильная сеть 4G/5G (Прямой)"
            caps?.hasTransport(android.net.NetworkCapabilities.TRANSPORT_ETHERNET) == true -> "Ethernet"
            else -> "Не найден"
        }
        val lp = if (physNet != null) cm?.getLinkProperties(physNet) else null
        val ifaceName = lp?.interfaceName ?: "unknown"
        NetworkResolver.log("🔎 [VPN-Preflight] 1/3 Аппаратный канал: $transportName (iface=$ifaceName, net=${physNet?.networkHandle ?: -1})")

        if (physNet == null) {
            NetworkResolver.log("❌ [VPN-Preflight] Отказ старта: отсутствует физический интерфейс мимо VPN (риск петли или нет интернета)")
            return false
        }

        // Жёстко фиксируем весь наш процесс (и будущий Xray, и фоновый сканер -1) на физическом интерфейсе
        val boundOk = try {
            cm?.bindProcessToNetwork(physNet) ?: false
        } catch (_: Throwable) { false }
        NetworkResolver.log("🛡️ [VPN-Preflight] 2/3 Изоляция от TUN: bindProcessToNetwork=$boundOk + addDisallowedApplication($packageName) -> ПЕТЛЯ ИСКЛЮЧЕНА")

        val prePing = withTimeoutOrNull(2500L) {
            SpeedAndTunnelTester.quickProbeLiveDelay(node)
        }
        NetworkResolver.log("⚡ [VPN-Preflight] 3/3 Предварительный импульс до ${node.resolvedIp}:${node.port}: prePing=${prePing ?: -1L} мс (поднимаем TUN)")
        return true
    }

    private fun startVpnTunnel() {
        val nodeToStart = daemonNode ?: return
        startTunnelJob?.cancel()
        isStartingOrSwapping.set(true)
        startTunnelJob = serviceScope.launch {
            try {
                if (!runVpnPreflightCheck(nodeToStart)) {
                    updateNotification("⚠️ Нет физической сети — TUN не включался")
                    broadcastStateToUi(false, -1L)
                    return@launch
                }
                if (_granularAppRules.value.isNotEmpty()) daemonGranularApps = _granularAppRules.value
                daemonFwSettings = _universalFw.value
                daemonSettings = _vpnSettings.value
                if (tunInterface == null) {
                    val builder = Builder()
                        .setSession("V2Ray Smart Scout & Shield")
                        .setMtu(1500)
                        .addAddress("10.10.14.1", 30)
                        .addDnsServer("1.1.1.1")
                        .addDnsServer("8.8.8.8")
                        .addDnsServer("77.88.8.8")
                        .allowBypass()

                    addRoutedSubnetsExcludingServer(builder, nodeToStart.resolvedIp)

                    if (daemonSettings.ipv6Enabled) {
                        builder.addAddress("fd00:1:fd00:1:fd00:1:fd00:1", 126)
                        builder.addRoute("::", 0)
                        builder.addDnsServer("2606:4700:4700::1111")
                    }
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        builder.setMetered(false)
                        if (daemonSettings.appendHttpProxy) {
                            val httpPort = (daemonSettings.socksPort + 1).coerceAtMost(65535)
                            builder.setHttpProxy(android.net.ProxyInfo.buildDirectProxy("127.0.0.1", httpPort))
                        }
                    }

                // Всегда исключаем сам сканер из VPN, чтобы фоновый поиск и тесты -1 шли напрямую через Wi-Fi/4G
                try { builder.addDisallowedApplication(packageName) } catch (_: Throwable) {}

                daemonDirectPkgs.forEach { pkg ->
                    try { builder.addDisallowedApplication(pkg) } catch (_: Throwable) {}
                }
				val cm = getSystemService(ConnectivityManager::class.java)
                val caps = cm?.getNetworkCapabilities(cm.activeNetwork)
                val isWifi = caps?.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) == true
                val isMobile = caps?.hasTransport(android.net.NetworkCapabilities.TRANSPORT_CELLULAR) == true

                daemonGranularApps.forEach { appRule ->
                    val blockedOnCurrentNet = (isWifi && !appRule.allowWifi) || (isMobile && !appRule.allowMobileData)
                    if (appRule.bypassVpn && !blockedOnCurrentNet && !daemonFwSettings.lockdownMode) {
                        try { builder.addDisallowedApplication(appRule.packageName) } catch (_: Throwable) {}
                    }
                }

                tunInterface = builder.establish()
                if (tunInterface != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP_MR1) {
                    val physNet = NetworkResolver.getPhysicalNonVpnNetwork(this@ScoutVpnService)
                    if (physNet != null) {
                        try { setUnderlyingNetworks(arrayOf(physNet)) } catch (_: Throwable) {}
                    }
                }
                NetworkResolver.log("🔌 [VPN-TUN] builder.establish() -> fd=${tunInterface?.fd ?: -1}")
            }

            if (tunInterface != null) {
                    isStartingOrSwapping.set(false)
                    hotSwapXrayCore()
                    startLiveWatchdog()
                } else {
                    NetworkResolver.log("❌ [VPN-TUN] tunInterface вернул null (система не выдала дескриптор)")
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                NetworkResolver.log("❌ Ошибка создания TUN-интерфейса: ${e.javaClass.simpleName}: ${e.message}")
                stopVpnTunnel()
            } finally {
                isStartingOrSwapping.set(false)
            }
        }
    }

    fun hotSwapXrayCore() {
        val node = daemonNode ?: return
        val ctrl = coreController ?: return
        val tunFd = tunInterface?.fd ?: return
        if (!isStartingOrSwapping.compareAndSet(false, true)) return
        try {
            if (_granularAppRules.value.isNotEmpty()) daemonGranularApps = _granularAppRules.value
            daemonFwSettings = _universalFw.value
            daemonSettings = _vpnSettings.value
            val cm = getSystemService(ConnectivityManager::class.java)
            val caps = cm?.getNetworkCapabilities(cm.activeNetwork)
            val isWifi = caps?.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) == true
            val isMobile = caps?.hasTransport(android.net.NetworkCapabilities.TRANSPORT_CELLULAR) == true

            val blockedPackages = daemonGranularApps.filter { app ->
                app.isolateApp || (isWifi && !app.allowWifi) || (isMobile && !app.allowMobileData)
            }.map { it.packageName }.toSet()

            val screenLockedNow = daemonFwSettings.blockWhenScreenOff && isScreenOffNow
            val effectiveFw = if (screenLockedNow) daemonFwSettings.copy(lockdownMode = true) else daemonFwSettings
            val effectiveBlockedIps = if (screenLockedNow) daemonBlockedIps + "0.0.0.0/0" else daemonBlockedIps

            val configJson = XrayCoreManager.buildXrayConfigJson(
                node = node,
                settings = daemonSettings,
                fw = effectiveFw,
                socksPort = daemonSettings.socksPort,
                blockedIps = effectiveBlockedIps,
                directBypassIps = daemonDirectIps,
                vpnForcedIps = daemonVpnIps,
                blockedPackages = blockedPackages
            )

            NetworkResolver.log("🔄 [VPN-Core] Запуск Xray: ${node.protocol} ${node.resolvedIp}:${node.port} (SNI=${node.sni}, tunFd=$tunFd)")
            tun2SocksService?.stopTun2Socks()
            tun2SocksService = null
            if (ctrl.isRunning) {
                NetworkResolver.log("⏸️ [VPN-Core] Остановка предыдущего цикла ctrl.stopLoop()...")
                ctrl.stopLoop()
            }
            // Запускаем Xray на SOCKS5 :10808 + HTTP :10809 (0 = без netlinkrib)
            ctrl.startLoop(configJson, 0)
            val ok = ctrl.isRunning
            NetworkResolver.log("🚦 [VPN-Core] Результат ctrl.startLoop(): isRunning=$ok")
            if (ok) {
                val pfd = tunInterface
                if (pfd != null) {
                    tun2SocksService = TProxyService(
                        context = applicationContext,
                        vpnInterface = pfd,
                        socksPort = daemonSettings.socksPort,
                        mtu = 1500,
                        ipv4Address = "10.10.14.1"
                    ).also { it.startTun2Socks() }
                }
            }
            broadcastStateToUi(ok, if (ok) node.pingMs else -1L)
            recordTrafficEvent(packageName, "Xray Tunnel Core", node.resolvedIp, node.sni, node.port, node.protocol, "VPN")
            updateNotification("🛡️ Подключен: ${node.flag} ${node.protocol} (${node.pingMs} мс)")
            if (ok) {
                serviceScope.launch {
                    delay(900L)
                    val freshPing = measureActiveTunnelDelay(ctrl, verboseDiagnostics = true)
                    NetworkResolver.log("📶 [VPN-Ping] Итог замера внутри туннеля: ${freshPing} мс (isRunning=${ctrl.isRunning})")
                    daemonNode = node.copy(pingMs = freshPing)
                    broadcastStateToUi(ctrl.isRunning, freshPing)
                }
            }
        } catch (e: Throwable) {
            NetworkResolver.log("❌ Ошибка запуска Xray-ядра: ${e.javaClass.simpleName}: ${e.message}")
            updateNotification("❌ Ошибка ядра: ${e.message?.take(40) ?: "сбой запуска"}")
            broadcastStateToUi(false, -1L)
        } finally {
            isStartingOrSwapping.set(false)
        }
    }

    private fun addRoutedSubnetsExcludingServer(builder: Builder, serverIp: String) {
        val routedCidrs = listOf(
            "0.0.0.0/5", "8.0.0.0/7", "11.0.0.0/8", "12.0.0.0/6", "16.0.0.0/4",
            "32.0.0.0/3", "64.0.0.0/2", "128.0.0.0/3", "160.0.0.0/5", "168.0.0.0/6",
            "172.0.0.0/12", "172.32.0.0/11", "172.64.0.0/10", "172.128.0.0/9",
            "173.0.0.0/8", "174.0.0.0/7", "176.0.0.0/4", "192.0.0.0/9",
            "192.128.0.0/11", "192.160.0.0/13", "192.169.0.0/16", "192.170.0.0/15",
            "192.172.0.0/14", "192.176.0.0/12", "192.192.0.0/10", "193.0.0.0/8",
            "194.0.0.0/7", "196.0.0.0/6", "200.0.0.0/5", "208.0.0.0/4", "240.0.0.0/4"
        )
        val parts = serverIp.trim().split(".")
        val serverIpLong = if (parts.size == 4 && parts.all { it.toIntOrNull() in 0..255 }) {
            (parts[0].toLong() shl 24) or (parts[1].toLong() shl 16) or (parts[2].toLong() shl 8) or parts[3].toLong()
        } else null

        for (cidr in routedCidrs) {
            val (baseStr, prefixStr) = cidr.split("/")
            val prefix = prefixStr.toInt()
            val b = baseStr.split(".").map { it.toLong() }
            val netLong = (b[0] shl 24) or (b[1] shl 16) or (b[2] shl 8) or b[3]
            val mask = (-1L shl (32 - prefix)) and 0xFFFFFFFFL

            if (serverIpLong != null && (serverIpLong and mask) == netLong) {
                for (p in (prefix + 1)..32) {
                    val bit = 1L shl (32 - p)
                    val sub = (serverIpLong xor bit) and ((-1L shl (32 - p)) and 0xFFFFFFFFL)
                    builder.addRoute("${(sub ushr 24) and 0xFF}.${(sub ushr 16) and 0xFF}.${(sub ushr 8) and 0xFF}.${sub and 0xFF}", p)
                }
            } else {
                builder.addRoute(baseStr, prefix)
            }
        }
    }

    private val deadNodesInSession = ConcurrentHashMap<String, Long>()

    private suspend fun measureTunnelStreamThroughputKbps(socksPort: Int, targetUrl: String): Long {
        return withTimeoutOrNull(2800L) {
            try {
                val proxy = java.net.Proxy(java.net.Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", socksPort))
                val t0 = System.currentTimeMillis()
                val conn = (java.net.URL(targetUrl).openConnection(proxy) as java.net.HttpURLConnection).apply {
                    connectTimeout = 2000
                    readTimeout = 2200
                    setRequestProperty("Range", "bytes=0-32767")
                    instanceFollowRedirects = false
                }
                val code = conn.responseCode
                var totalBytes = 0
                if (code in 200..399) {
                    val buf = ByteArray(4096)
                    conn.inputStream.use { inp ->
                        while (totalBytes < 32768) {
                            val r = inp.read(buf)
                            if (r <= 0) break
                            totalBytes += r
                        }
                    }
                }
                conn.disconnect()
                if (code !in 200..399) return@withTimeoutOrNull -1L
                val elapsedMs = (System.currentTimeMillis() - t0).coerceAtLeast(10L)
                val effectiveBytes = totalBytes.coerceAtLeast(512)
                ((effectiveBytes * 1000L) / elapsedMs / 1024L).coerceAtLeast(1L)
            } catch (_: Throwable) {
                -1L
            }
        } ?: -1L
    }

    private suspend fun measureActiveTunnelDelay(ctrl: CoreController, verboseDiagnostics: Boolean = false): Long {
        val node = daemonNode
        val socksPort = daemonSettings.socksPort
        val urls = SpeedAndTunnelTester.getDelayCheckUrls().ifEmpty {
            listOf("http://1.1.1.1", "http://8.8.8.8", "http://9.9.9.9")
        }

        // 1. Рентген СНАРУЖИ TUN (чистый V2Ray/Xray-импульс мимо TUN + счётчики пакетов Tun2Socks)
        var outsideXrayMs = -1L
        if (node != null && verboseDiagnostics) {
            outsideXrayMs = SpeedAndTunnelTester.quickProbeLiveDelay(node) ?: -1L
            val tProxyStats = tun2SocksService?.getStatsSummary() ?: "null"
            NetworkResolver.log("🔬 [VPN-Рентген СНАРУЖИ] Эталон Xray мимо TUN=${outsideXrayMs}мс | Tun2Socks=[$tProxyStats]")
        }

        // 2. Рентген ВНУТРИ активного ядра Xray (нативный ctrl.measureDelay)
        var nativeErr = "none"
        for (u in urls) {
            val res = withTimeoutOrNull(3500L) {
                try {
                    if (ctrl.isRunning) ctrl.measureDelay(u) else -1L
                } catch (t: Throwable) {
                    nativeErr = "${t.javaClass.simpleName}: ${t.message?.take(35)}"
                    -1L
                }
            } ?: -1L
            if (res > 3L) {
                if (verboseDiagnostics) {
                    val exitIp = probeTunnelExitIp(socksPort)
                    NetworkResolver.log("🔬 [VPN-Рентген ВНУТРИ] Нативный Xray OK=${res}мс | Выходной IP туннеля: $exitIp")
                }
                return res
            }
        }

        // 3. Рентген ВНУТРИ через локальный SOCKS5-порт Xray (127.0.0.1:10808)
        var socksErr = "none"
        for (u in urls) {
            val socksRes = withTimeoutOrNull(3500L) {
                try {
                    val t0 = System.currentTimeMillis()
                    val proxy = java.net.Proxy(java.net.Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", socksPort))
                    val conn = (java.net.URL(u).openConnection(proxy) as java.net.HttpURLConnection).apply {
                        connectTimeout = 3000
                        readTimeout = 3000
                        instanceFollowRedirects = false
                    }
                    val code = conn.responseCode
                    conn.disconnect()
                    if (code in 200..399) {
                        (System.currentTimeMillis() - t0).coerceAtLeast(5L)
                    } else {
                        socksErr = "HTTP $code"
                        -1L
                    }
                } catch (t: Throwable) {
                    socksErr = "${t.javaClass.simpleName}: ${t.message?.take(40)}"
                    -1L
                }
            } ?: -1L
            if (socksRes > 3L) {
                if (verboseDiagnostics) {
                    val exitIp = probeTunnelExitIp(socksPort)
                    NetworkResolver.log("🔬 [VPN-Рентген ВНУТРИ] SOCKS5(:$socksPort) OK=${socksRes}мс (nativeErr=$nativeErr) | Выходной IP туннеля: $exitIp")
                }
                return socksRes
            }
        }

        val tProxyAfter = tun2SocksService?.getStatsSummary() ?: "null"
        NetworkResolver.log("🚨 [VPN-Рентген СБОЙ] Внутри туннеля -1мс! Снаружи Xray=${outsideXrayMs}мс | XrayNative=[$nativeErr] | SOCKS5(:$socksPort)=[$socksErr] | Tun2Socks=[$tProxyAfter]")
        return -1L
    }

    private suspend fun probeTunnelExitIp(socksPort: Int): String {
        return withTimeoutOrNull(2500L) {
            try {
                val proxy = java.net.Proxy(java.net.Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", socksPort))
                val conn = (java.net.URL("http://ipify.org").openConnection(proxy) as java.net.HttpURLConnection).apply {
                    connectTimeout = 2200
                    readTimeout = 2200
                }
                val ip = conn.inputStream.bufferedReader().use { it.readText().trim() }
                conn.disconnect()
                ip.ifBlank { "не определён" }
            } catch (e: Throwable) {
                "ошибка (${e.javaClass.simpleName})"
            }
        } ?: "таймаут"
    }
    private fun startLiveWatchdog() {
        watchdogJob?.cancel()
        watchdogJob = serviceScope.launch {
            var consecutiveFails = 0
            while (isActive && tunInterface != null) {
                delay(7_000L)
                val ctrl = coreController ?: continue
                val current = daemonNode ?: continue

                val delayInTunnel = measureActiveTunnelDelay(ctrl)
                NetworkResolver.log("💓 [VPN-Watchdog] Пульс туннеля: delay=${delayInTunnel} мс, isRunning=${ctrl.isRunning}, fails=$consecutiveFails")

                if (delayInTunnel > 3L) {
                    val probeTarget = SpeedAndTunnelTester.getDelayCheckUrls().firstOrNull() ?: "http://1.1.1.1"
                    val streamKbps = measureTunnelStreamThroughputKbps(daemonSettings.socksPort, probeTarget)
                    val isChokedStream = streamKbps in 1L..35L

                    if (isChokedStream) {
                        consecutiveFails++
                        NetworkResolver.log("⚠️ [VPN-Watchdog] Низкий пинг (${delayInTunnel}мс), но поток задушен (${streamKbps} КБ/с, сбой $consecutiveFails/2)!")
                    } else {
                        consecutiveFails = 0
                        deadNodesInSession.remove("${current.resolvedIp}:${current.port}")
                    }

                    val updated = current.copy(pingMs = delayInTunnel)
                    daemonNode = updated
                    broadcastStateToUi(true, delayInTunnel)
                    val speedBadge = if (streamKbps > 0L) " • ~${streamKbps} КБ/с" else ""
                    updateNotification("🛡️ ${updated.flag} ${updated.protocol} • ${delayInTunnel} мс$speedBadge")

                    val targetMaxPing = daemonSettings.desiredMaxPingMs.coerceIn(30L, 600L)
                    val needAutoSwitchForSpeed = (delayInTunnel > targetMaxPing) || (isChokedStream && consecutiveFails >= 2)
                    if (daemonSettings.switchMode == VpnSwitchMode.AUTO_PILOT && needAutoSwitchForSpeed) {
                        if (isChokedStream) {
                            deadNodesInSession["${current.resolvedIp}:${current.port}"] = System.currentTimeMillis()
                        }
                        val engine = ScoutForegroundService.engineInstance
                        val bucketPool = engine?.getNodesForBucketAndCategory(daemonSettings.autoPilotBucketCode, AccessCategory.ALL).orEmpty()
                        val fasterCandidate = (bucketPool + daemonCandidates)
                            .filter {
                                (it.resolvedIp != current.resolvedIp || it.port != current.port) &&
                                    it.pingMs in 4L..targetMaxPing &&
                                    !deadNodesInSession.containsKey("${it.resolvedIp}:${it.port}")
                            }
                            .minByOrNull { it.pingMs }

                        if (fasterCandidate != null) {
                            val verifiedPing = SpeedAndTunnelTester.quickProbeLiveDelay(fasterCandidate)
                            if (verifiedPing != null && verifiedPing > 3L) {
                                consecutiveFails = 0
                                val reasonTxt = if (isChokedStream) "задушен поток (${streamKbps} КБ/с)" else "пинг $delayInTunnel мс > $targetMaxPing мс"
                                NetworkResolver.log("⚡ [Авто-ускорение VPN] $reasonTxt -> переход на ${fasterCandidate.flag} ${fasterCandidate.resolvedIp} ($verifiedPing мс)")
                                daemonNode = fasterCandidate.copy(pingMs = verifiedPing)
                                hotSwapXrayCore()
                            }
                        }
                    }
                } else {
                    consecutiveFails++
                    daemonNode = current.copy(pingMs = -1L)
                    broadcastStateToUi(ctrl.isRunning, -1L)
                    updateNotification("⚠️ Обрыв канала (-1 мс) • Проверка резерва...")

                    // Авто-переход выполняем только в режиме AUTO_PILOT (в MANUAL держим выбранный пользователем сервер)
                    if (daemonSettings.switchMode == VpnSwitchMode.AUTO_PILOT && (consecutiveFails >= 2 || !ctrl.isRunning)) {
                        deadNodesInSession["${current.resolvedIp}:${current.port}"] = System.currentTimeMillis()
                        val livePool = ScoutForegroundService.engineInstance
                            ?.getNodesForBucketAndCategory(daemonSettings.autoPilotBucketCode, AccessCategory.ALL)
                            ?.take(30)
                            ?.takeIf { it.isNotEmpty() }
                            ?: daemonCandidates

                        val now = System.currentTimeMillis()
                        // Очищаем бан с серверов, которые падали более 15 минут назад
                        deadNodesInSession.entries.removeIf { now - it.value > 15 * 60_000L }

                        val nextNode = livePool.firstOrNull { cand ->
                            val key = "${cand.resolvedIp}:${cand.port}"
                            (cand.resolvedIp != current.resolvedIp || cand.port != current.port) &&
                                !deadNodesInSession.containsKey(key) &&
                                cand.pingMs > 3L
                        } ?: livePool.firstOrNull { cand ->
                            val key = "${cand.resolvedIp}:${cand.port}"
                            (cand.resolvedIp != current.resolvedIp || cand.port != current.port) &&
                                !deadNodesInSession.containsKey(key)
                        }

                        if (nextNode != null) {
                            consecutiveFails = 0
                            NetworkResolver.log("🔄 Авто-переход с упавшего (${current.host}) на живой: ${nextNode.flag} ${nextNode.host}")
                            daemonNode = nextNode
                            hotSwapXrayCore()
                        }
                    }
                }
            }
        }
    }

    fun recordTrafficEvent(
        packageName: String,
        appName: String,
        remoteIp: String,
        domain: String,
        port: Int,
        protocol: String,
        status: String
    ) {
        if (status == "BLOCKED_AD") _blockedAdsCount.value += 1L
        val time = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date())
        val event = NetworkTrafficEvent(
            id = UUID.randomUUID().toString(),
            timestamp = time,
            packageName = packageName,
            appName = appName,
            remoteIp = remoteIp,
            domain = domain,
            port = port,
            protocol = protocol,
            bytesTransferred = trafficCounter.addAndGet(4096L),
            status = status,
            ipRule = ipCustomRules[remoteIp] ?: FirewallRuleAction.ALLOW
        )
        _trafficLog.value = (listOf(event) + _trafficLog.value).take(120)
    }

    private fun stopVpnTunnel() {
        NetworkResolver.log("🛑 [VPN-Stop] Остановка VPN-туннеля (isRunning=${coreController?.isRunning}, tunOpen=${tunInterface != null})")
        watchdogJob?.cancel()
        tun2SocksService?.stopTun2Socks()
        tun2SocksService = null
        try {
            if (coreController?.isRunning == true) {
                coreController?.stopLoop()
                NetworkResolver.log("🛑 [VPN-Stop] ctrl.stopLoop() выполнен")
            }
        } catch (e: Throwable) {
            NetworkResolver.log("⚠️ [VPN-Stop] Ошибка stopLoop(): ${e.message}")
        }
        try {
            Thread.sleep(100L)
            tunInterface?.close()
            NetworkResolver.log("🛑 [VPN-Stop] tunInterface.close() выполнен")
        } catch (e: Throwable) {
            NetworkResolver.log("⚠️ [VPN-Stop] Ошибка закрытия TUN: ${e.message}")
        }
        tunInterface = null
        broadcastStateToUi(false, -1L)
        NetworkResolver.flushLogs()
    }

    private fun updateNotification(text: String) {
        val nm = getSystemService(NotificationManager::class.java)
        nm?.notify(NOTIFICATION_ID, buildNotification(text))
    }

    private fun buildNotification(contentText: String): Notification {
        val openAppIntent = Intent(this, MainActivity::class.java)
        val pendingIntent = PendingIntent.getActivity(
            this, 0, openAppIntent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("V2Ray Smart Scout & Shield VPN")
            .setContentText(contentText)
            .setSmallIcon(android.R.drawable.ic_lock_lock)
            .setContentIntent(pendingIntent)
            .setOngoing(true)
            .build()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(CHANNEL_ID, "Встроенный VPN и Брандмауэр", NotificationManager.IMPORTANCE_LOW)
            getSystemService(NotificationManager::class.java)?.createNotificationChannel(channel)
        }
    }

    override fun onDestroy() {
        stopVpnTunnel()
        try { unregisterReceiver(screenStateReceiver) } catch (_: Throwable) {}
		try {
            getSystemService(ConnectivityManager::class.java)?.unregisterNetworkCallback(networkChangeCallback)
        } catch (_: Throwable) {}
        serviceScope.cancel()
        instance = null
        super.onDestroy()
    }
    private var isScreenOffNow = false
    private val networkChangeCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: android.net.Network) {
            val cm = getSystemService(ConnectivityManager::class.java) ?: return
            val caps = cm.getNetworkCapabilities(network) ?: return
            // Игнорируем сам VPN-интерфейс! Реагируем только на реальную смену физической сети (Wi-Fi <-> 4G)
            if (!caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_NOT_VPN)) return
            val netHandle = network.networkHandle
            if (lastPhysicalNetId == netHandle) return
            val isRealSwitch = (lastPhysicalNetId != -1L)
            lastPhysicalNetId = netHandle
            NetworkResolver.resetNetworkClient()
            if (isRealSwitch && tunInterface != null) {
                NetworkResolver.log("📶 [VPN-Net] Сменилась физическая сеть (handle=$netHandle) -> пересборка TUN")
                serviceScope.launch {
                    delay(800L)
                    try { tunInterface?.close() } catch (_: Throwable) {}
                    tunInterface = null
                    startVpnTunnel()
                }
            }
        }
    }
    private val screenStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                Intent.ACTION_SCREEN_OFF -> {
                    isScreenOffNow = true
                    if (daemonFwSettings.blockWhenScreenOff && tunInterface != null) {
                        hotSwapXrayCore()
                    }
                }
                Intent.ACTION_SCREEN_ON, Intent.ACTION_USER_PRESENT -> {
                    isScreenOffNow = false
                    if (daemonFwSettings.blockWhenScreenOff && tunInterface != null) {
                        hotSwapXrayCore()
                    }
                }
            }
        }
    }
}