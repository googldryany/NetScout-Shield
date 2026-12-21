package com.scout.v2ray.engine

import android.content.Context
import android.util.Base64
import android.webkit.CookieManager
import android.webkit.WebView
import android.webkit.WebViewClient
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.Dns
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.File
import java.io.FileWriter
import java.io.InputStream
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.URI
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

object NetworkResolver {
    private val _logs = MutableStateFlow<List<String>>(emptyList())
    val logs: StateFlow<List<String>> = _logs
    private val _totalLogLinesCount = MutableStateFlow(0L)
    val totalLogLinesCount: StateFlow<Long> = _totalLogLinesCount

    private val uiLogTailQueue = ConcurrentLinkedQueue<String>()
    private val lastUiEmitMs = AtomicLong(0L)

    private val _captchaChallengeUrl = MutableStateFlow<String?>(null)
    val captchaChallengeUrl: StateFlow<String?> = _captchaChallengeUrl
    private var captchaDeferred: CompletableDeferred<Boolean>? = null

    private var appContext: Context? = null
    private val webViewLock = Semaphore(2)
    private val profileCounter = AtomicInteger(0)
    private val jsRequiredHosts = ConcurrentHashMap.newKeySet<String>()
	
	private val tunnelRequiredHosts = ConcurrentHashMap.newKeySet<String>()
    private val directOnlyHosts = ConcurrentHashMap.newKeySet<String>()
    private val hostDirectFails = ConcurrentHashMap<String, AtomicInteger>()
    private val hostVpnFails = ConcurrentHashMap<String, AtomicInteger>()

    private fun resolveRouteOrder(host: String, vpnOn: Boolean): List<Boolean> {
        if (!vpnOn || host.startsWith("api.ip")) return listOf(false)
        if (host.isEmpty()) return listOf(false, true)

        val dFails = hostDirectFails[host]?.get() ?: 0
        val vFails = hostVpnFails[host]?.get() ?: 0

        if (dFails >= 2 && vFails >= 2) return listOf(true)
        if (tunnelRequiredHosts.contains(host) && !directOnlyHosts.contains(host)) {
            return if (dFails >= 2) listOf(true) else listOf(true, false)
        }
        if (directOnlyHosts.contains(host) && !tunnelRequiredHosts.contains(host)) {
            return if (vFails >= 2) listOf(false) else listOf(false, true)
        }
        return if (vFails >= 2) listOf(false) else listOf(true, false)
    }

    private fun markRouteSuccess(host: String, usedVpn: Boolean) {
        if (host.isEmpty()) return
        if (usedVpn) {
            tunnelRequiredHosts.add(host)
            directOnlyHosts.remove(host)
            hostVpnFails.remove(host)
        } else {
            directOnlyHosts.add(host)
            tunnelRequiredHosts.remove(host)
            hostDirectFails.remove(host)
        }
    }

    private fun markRouteFailure(host: String, usedVpn: Boolean) {
        if (host.isEmpty()) return
        if (usedVpn) {
            hostVpnFails.computeIfAbsent(host) { AtomicInteger(0) }.incrementAndGet()
        } else {
            hostDirectFails.computeIfAbsent(host) { AtomicInteger(0) }.incrementAndGet()
        }
    }

    @Volatile
    private var cachedTunnelClient: OkHttpClient? = null
    @Volatile
    private var cachedTunnelPort: Int = -1

    private fun isAnyVpnActive(): Boolean {
        if (ScoutVpnService.isVpnRunning.value) return true
        val c = appContext ?: return false
        return try {
            val cm = c.getSystemService(Context.CONNECTIVITY_SERVICE) as? android.net.ConnectivityManager ?: return false
            val active = cm.activeNetwork ?: return false
            val caps = cm.getNetworkCapabilities(active) ?: return false
            caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN)
        } catch (_: Throwable) { false }
    }

    @Volatile
    private var cachedTunnelIsInternal: Boolean = false

    private fun getTunnelClient(): OkHttpClient {
        val isInternal = ScoutVpnService.isVpnRunning.value
        val socksPort = ScoutVpnService.vpnSettings.value.socksPort
        cachedTunnelClient?.let {
            if (cachedTunnelPort == socksPort && cachedTunnelIsInternal == isInternal) return it
        }
        val built = if (isInternal) {
            OkHttpClient.Builder()
                .cookieJar(webViewSyncedCookieJar)
                .dns(Dns.SYSTEM)
                .socketFactory(javax.net.SocketFactory.getDefault())
                .proxy(java.net.Proxy(java.net.Proxy.Type.SOCKS, java.net.InetSocketAddress("127.0.0.1", socksPort)))
                .connectTimeout(9, TimeUnit.SECONDS)
                .readTimeout(14, TimeUnit.SECONDS)
                .followRedirects(true)
                .followSslRedirects(true)
                .build()
        } else {
            OkHttpClient.Builder()
                .cookieJar(webViewSyncedCookieJar)
                .dns(Dns.SYSTEM)
                .socketFactory(javax.net.SocketFactory.getDefault())
                .connectTimeout(9, TimeUnit.SECONDS)
                .readTimeout(14, TimeUnit.SECONDS)
                .followRedirects(true)
                .followSslRedirects(true)
                .build()
        }
        cachedTunnelClient = built
        cachedTunnelPort = socksPort
        cachedTunnelIsInternal = isInternal
        return built
    }

    fun protectSocketFromVpn(socket: java.net.Socket) {
        try { ScoutVpnService.instance?.protect(socket) } catch (_: Throwable) {}
    }

    fun getPhysicalNonVpnNetwork(ctx: Context? = appContext): android.net.Network? {
        val c = ctx ?: return null
        return try {
            val cm = c.getSystemService(Context.CONNECTIVITY_SERVICE) as? android.net.ConnectivityManager ?: return null
            val active = cm.activeNetwork
            if (active != null) {
                val aCaps = cm.getNetworkCapabilities(active)
                if (aCaps != null &&
                    aCaps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_NOT_VPN) &&
                    aCaps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET)
                ) return active
            }
            val validNets = cm.allNetworks.filter { net ->
                val caps = cm.getNetworkCapabilities(net)
                caps != null &&
                    caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_NOT_VPN) &&
                    caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET)
            }
            validNets.firstOrNull { cm.getNetworkCapabilities(it)?.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) == true }
                ?: validNets.firstOrNull()
        } catch (_: Throwable) { null }
    }

    private var fullLogFile: File? = null
    private var logFileWriter: BufferedWriter? = null
    private val logFileLock = Any()

    data class BrowserFingerprint(
        val name: String,
        val userAgent: String,
        val secChUa: String,
        val acceptLanguage: String
    )

    private var browserProfiles: List<BrowserFingerprint> = listOf(
        BrowserFingerprint(
            name = "Chrome-Android-2026",
            userAgent = "Mozilla/5.0 (Linux; Android 15; Pixel 9 Pro) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/143.0.0.0 Mobile Safari/537.36",
            secChUa = "\"Chromium\";v=\"143\", \"Not A(Brand\";v=\"24\", \"Google Chrome\";v=\"143\"",
            acceptLanguage = "ru-RU,ru;q=0.9,en-US;q=0.8,en;q=0.7"
        )
    )

    fun getPrimaryUserAgent(): String = browserProfiles.firstOrNull()?.userAgent
        ?: "Mozilla/5.0 (Linux; Android 15; Pixel 9 Pro) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/143.0.0.0 Mobile Safari/537.36"

    private var dohEndpointUrl: String = ""
    private var dohBootstrapIps: List<String> = emptyList()

    private val webViewSyncedCookieJar = object : CookieJar {
        override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
            try {
                val cm = CookieManager.getInstance()
                for (c in cookies) cm.setCookie(url.toString(), c.toString())
                cm.flush()
            } catch (_: Throwable) {}
        }

        override fun loadForRequest(url: HttpUrl): List<Cookie> {
            return try {
                val raw = CookieManager.getInstance().getCookie(url.toString()) ?: return emptyList()
                raw.split(";").mapNotNull { pair -> Cookie.parse(url, pair.trim()) }
            } catch (_: Throwable) {
                emptyList()
            }
        }
    }

    @Volatile
    private var activeClient: OkHttpClient? = null
	fun resetNetworkClient() {
        activeClient = null
    }
    private var manualProxySpec: String = ""

    private fun parseProxy(spec: String): java.net.Proxy {
        val clean = spec.trim()
        if (clean.isBlank()) return java.net.Proxy.NO_PROXY
        return try {
            val isSocks = clean.startsWith("socks", ignoreCase = true)
            val hostPort = clean.substringAfter("://").substringBefore("/")
            val host = hostPort.substringBefore(":")
            val port = hostPort.substringAfter(":", "1080").toIntOrNull() ?: 1080
            if (host.isNotBlank()) {
                val type = if (isSocks) java.net.Proxy.Type.SOCKS else java.net.Proxy.Type.HTTP
                java.net.Proxy(type, java.net.InetSocketAddress(host, port))
            } else java.net.Proxy.NO_PROXY
        } catch (_: Exception) {
            java.net.Proxy.NO_PROXY
        }
    }
	
	    private fun resolveViaDirectUdpDns(hostname: String): List<InetAddress> {
        val dnsServers = listOf("8.8.8.8", "1.1.1.1", "77.88.88.8")
        val physNet = getPhysicalNonVpnNetwork()
        for (dnsIp in dnsServers) {
            try {
                val socket = java.net.DatagramSocket()
                try { ScoutVpnService.instance?.protect(socket) } catch (_: Throwable) {}
                try { physNet?.bindSocket(socket) } catch (_: Throwable) {}
                socket.soTimeout = 1500
                val out = java.io.ByteArrayOutputStream()
                val dos = java.io.DataOutputStream(out)
                dos.writeShort(0x1234)
                dos.writeShort(0x0100)
                dos.writeShort(1)
                dos.writeShort(0); dos.writeShort(0); dos.writeShort(0)
                for (part in hostname.split(".")) {
                    val bytes = part.toByteArray(Charsets.UTF_8)
                    dos.writeByte(bytes.size)
                    dos.write(bytes)
                }
                dos.writeByte(0)
                dos.writeShort(1)
                dos.writeShort(1)
                val queryBytes = out.toByteArray()

                val serverAddr = InetAddress.getByName(dnsIp)
                socket.send(java.net.DatagramPacket(queryBytes, queryBytes.size, serverAddr, 53))

                val buf = ByteArray(512)
                val respPacket = java.net.DatagramPacket(buf, buf.size)
                socket.receive(respPacket)
                socket.close()

                val len = respPacket.length
                val ips = mutableListOf<InetAddress>()
                var pos = queryBytes.size
                while (pos + 12 <= len) {
                    if ((buf[pos].toInt() and 0xC0) == 0xC0) pos += 2 else {
                        while (pos < len && buf[pos].toInt() != 0) pos++
                        pos++
                    }
                    if (pos + 10 > len) break
                    val type = ((buf[pos].toInt() and 0xFF) shl 8) or (buf[pos + 1].toInt() and 0xFF)
                    val rdLen = ((buf[pos + 8].toInt() and 0xFF) shl 8) or (buf[pos + 9].toInt() and 0xFF)
                    pos += 10
                    if (type == 1 && rdLen == 4 && pos + 4 <= len) {
                        val ipBytes = byteArrayOf(buf[pos], buf[pos + 1], buf[pos + 2], buf[pos + 3])
                        ips.add(InetAddress.getByAddress(hostname, ipBytes))
                    }
                    pos += rdLen
                }
                if (ips.isNotEmpty()) return ips
            } catch (_: Throwable) {}
        }
        throw java.net.UnknownHostException(hostname)
    }

    private fun getClient(): OkHttpClient {
        activeClient?.let { return it }
        val bypassFactory = object : javax.net.SocketFactory() {
            private fun bindPhys(s: java.net.Socket): java.net.Socket {
                protectSocketFromVpn(s)
                try { getPhysicalNonVpnNetwork()?.bindSocket(s) } catch (_: Throwable) {}
                return s
            }
            override fun createSocket() = bindPhys(java.net.Socket())
            override fun createSocket(h: String?, p: Int) = bindPhys(java.net.Socket()).apply { connect(java.net.InetSocketAddress(h, p), 8000) }
            override fun createSocket(h: String?, p: Int, lh: InetAddress?, lp: Int) = bindPhys(java.net.Socket()).apply { bind(java.net.InetSocketAddress(lh, lp)); connect(java.net.InetSocketAddress(h, p), 8000) }
            override fun createSocket(h: InetAddress?, p: Int) = bindPhys(java.net.Socket()).apply { connect(java.net.InetSocketAddress(h, p), 8000) }
            override fun createSocket(a: InetAddress?, p: Int, la: InetAddress?, lp: Int) = bindPhys(java.net.Socket()).apply { bind(java.net.InetSocketAddress(la, lp)); connect(java.net.InetSocketAddress(a, p), 8000) }
        }
        val resilientNativeDns = object : Dns {
            override fun lookup(hostname: String): List<InetAddress> {
                try {
                    val physRes = getPhysicalNonVpnNetwork()?.getAllByName(hostname)
                    if (!physRes.isNullOrEmpty()) return physRes.toList()
                } catch (_: Throwable) {}
                return try {
                    resolveViaDirectUdpDns(hostname)
                } catch (_: Throwable) {
                    Dns.SYSTEM.lookup(hostname)
                }
            }
        }
        val built = OkHttpClient.Builder()
            .cookieJar(webViewSyncedCookieJar)
            .dns(resilientNativeDns)
            .socketFactory(bypassFactory)
            .proxy(parseProxy(manualProxySpec))
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(12, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
        activeClient = built
        return built
    }

    private var publicDocumentsLogUri: android.net.Uri? = null
    private var publicLogOutputStream: java.io.OutputStream? = null

    private fun openUnlimitedPublicLogWriter(ctx: Context, truncate: Boolean = false) {
        try {
            logFileWriter?.flush()
            logFileWriter?.close()
            publicLogOutputStream?.close()
        } catch (_: Throwable) {}
        logFileWriter = null
        publicLogOutputStream = null

        try {
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
                val resolver = ctx.contentResolver
                val relPath = android.os.Environment.DIRECTORY_DOCUMENTS + "/V2RaySmartScout/"
                val fileName = "scout_live_session.log"
                var targetUri = publicDocumentsLogUri

                if (targetUri == null) {
                    val projection = arrayOf(android.provider.MediaStore.MediaColumns._ID)
                    val sel = "${android.provider.MediaStore.MediaColumns.RELATIVE_PATH}=? AND ${android.provider.MediaStore.MediaColumns.DISPLAY_NAME}=?"
                    resolver.query(
                        android.provider.MediaStore.Files.getContentUri("external"),
                        projection,
                        sel,
                        arrayOf(relPath, fileName),
                        null
                    )?.use { cursor ->
                        if (cursor.moveToFirst()) {
                            val id = cursor.getLong(0)
                            targetUri = android.content.ContentUris.withAppendedId(
                                android.provider.MediaStore.Files.getContentUri("external"),
                                id
                            )
                        }
                    }
                }

                if (targetUri == null) {
                    val values = android.content.ContentValues().apply {
                        put(android.provider.MediaStore.MediaColumns.DISPLAY_NAME, fileName)
                        put(android.provider.MediaStore.MediaColumns.MIME_TYPE, "text/plain")
                        put(android.provider.MediaStore.MediaColumns.RELATIVE_PATH, relPath)
                    }
                    targetUri = resolver.insert(android.provider.MediaStore.Files.getContentUri("external"), values)
                }

                if (targetUri != null) {
                    publicDocumentsLogUri = targetUri
                    val mode = if (truncate) "wt" else "wa"
                    val out = resolver.openOutputStream(targetUri!!, mode)
                    if (out != null) {
                        publicLogOutputStream = out
                        logFileWriter = BufferedWriter(java.io.OutputStreamWriter(out, Charsets.UTF_8), 65536)
                        return
                    }
                }
            }
        } catch (_: Throwable) {}

        // Резервный прямой путь в Документы (если MediaStore недоступен)
        try {
            val docsDir = File(
                android.os.Environment.getExternalStoragePublicDirectory(android.os.Environment.DIRECTORY_DOCUMENTS),
                "NetScoutShield"
            ).apply { mkdirs() }
            val pubFile = File(docsDir, "scout_live_session.log")
            fullLogFile = pubFile
            logFileWriter = BufferedWriter(FileWriter(pubFile, !truncate), 65536)
        } catch (_: Throwable) {
            val fallbackFile = File(ctx.filesDir, "scout_full_session.log")
            fullLogFile = fallbackFile
            logFileWriter = BufferedWriter(FileWriter(fallbackFile, !truncate), 65536)
        }
    }

    fun initContext(ctx: Context) {
        appContext = ctx.applicationContext
        synchronized(logFileLock) {
            if (logFileWriter == null) {
                openUnlimitedPublicLogWriter(ctx.applicationContext, truncate = false)
            }
        }
    }

    fun getFullLogFile(): File? {
        flushLogs()
        val f = fullLogFile
        if (f != null && f.exists()) return f
        val ctx = appContext ?: return null
        val uri = publicDocumentsLogUri ?: return null
        return try {
            val tempCopy = File(ctx.cacheDir, "scout_export_copy.log")
            ctx.contentResolver.openInputStream(uri)?.use { inp ->
                tempCopy.outputStream().use { out -> inp.copyTo(out) }
            }
            tempCopy
        } catch (_: Throwable) { null }
    }

    fun configureStealthEnvironment(profiles: List<BrowserFingerprint>, manualProxy: String = "") {
        if (profiles.isNotEmpty()) browserProfiles = profiles
        manualProxySpec = manualProxy.trim()
        jsRequiredHosts.clear()
        activeClient = null
    }

    fun configureStealthEnvironment(
        profiles: List<BrowserFingerprint>,
        dohUrl: String,
        bootstrapIps: List<String>
    ) {
        if (profiles.isNotEmpty()) browserProfiles = profiles
        dohEndpointUrl = dohUrl.trim()
        dohBootstrapIps = bootstrapIps
        jsRequiredHosts.clear()
        activeClient = null
    }

    fun notifyCaptchaSolved(solved: Boolean) {
        _captchaChallengeUrl.value = null
        captchaDeferred?.complete(solved)
        captchaDeferred = null
    }

    fun clearLogs() {
        uiLogTailQueue.clear()
        _logs.value = emptyList()
        _totalLogLinesCount.value = 0L
        synchronized(logFileLock) {
            appContext?.let { openUnlimitedPublicLogWriter(it, truncate = true) }
        }
    }

    fun getFullLogText(): String {
        flushLogs()
        return try {
            val f = fullLogFile
            if (f != null && f.exists()) {
                f.bufferedReader().use { r ->
                    val all = r.readText()
                    if (all.length > 250_000) "... [обрезано для буфера обмена, полный безлимитный файл в Documents/V2RaySmartScout/scout_live_session.log] ...\n" + all.takeLast(250_000) else all
                }
            } else {
                val ctx = appContext
                val uri = publicDocumentsLogUri
                if (ctx != null && uri != null) {
                    ctx.contentResolver.openInputStream(uri)?.bufferedReader()?.use { r ->
                        val all = r.readText()
                        if (all.length > 250_000) "... [полный файл в Documents/V2RaySmartScout/scout_live_session.log] ...\n" + all.takeLast(250_000) else all
                    } ?: uiLogTailQueue.joinToString("\n")
                } else uiLogTailQueue.joinToString("\n")
            }
        } catch (_: Throwable) {
            uiLogTailQueue.joinToString("\n")
        }
    }

    fun log(msg: String) {
        val time = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date())
        val entry = "[$time] $msg"
        synchronized(logFileLock) {
            try {
                if (logFileWriter == null) {
                    appContext?.let { openUnlimitedPublicLogWriter(it, truncate = false) }
                }
                logFileWriter?.write(entry)
                logFileWriter?.newLine()
            } catch (_: Throwable) {}
        }
        val total = _totalLogLinesCount.value + 1L
        _totalLogLinesCount.value = total
        uiLogTailQueue.add(entry)
        // В RAM держим только 150 строк для окна терминала, чтобы даже 1 000 000+ строк не тормозили UI
        while (uiLogTailQueue.size > 1000) uiLogTailQueue.poll()

        val now = System.currentTimeMillis()
        if (now - lastUiEmitMs.get() >= 350L) {
            lastUiEmitMs.set(now)
            _logs.value = uiLogTailQueue.toList()
            synchronized(logFileLock) {
                if (total % 50L == 0L) {
                    try { logFileWriter?.flush() } catch (_: Throwable) {}
                }
            }
        }
    }

    fun flushLogs() {
        synchronized(logFileLock) {
            try { logFileWriter?.flush() } catch (_: Throwable) {}
        }
        _logs.value = uiLogTailQueue.toList()
    }

    private val blockedWithoutVpnHosts = setOf(
        "t.me", "telegram.me", "telegra.ph", "pastebin.com", "medium.com",
        "youtube.com", "youtu.be", "x.com", "twitter.com", "discord.gg", "reddit.com"
    )

    fun isHostBlockedWithoutVpn(urlStr: String): Boolean {
        if (isAnyVpnActive()) return false
        val host = extractHost(urlStr).removePrefix("www.")
        if (host.isEmpty()) return false
        return blockedWithoutVpnHosts.any { host == it || host.endsWith(".$it") }
    }

    fun normalizeToDirectRawUrl(url: String): String {
        var u = url.trim()
            .substringBefore("#")
            .trimEnd('\\', '"', '\'', ',', ';', ')', ']', '•')
        if (u.contains("/blob/")) u = u.replace("/blob/", "/raw/")
        // Если ссылка склеена через редирект вида https://host/https://real-url — вырезаем реальный URL
        val secondHttp = u.indexOf("http", startIndex = 8)
        if (secondHttp > 8 && (u.substring(secondHttp).startsWith("http://") || u.substring(secondHttp).startsWith("https://"))) {
            u = u.substring(secondHttp)
        }
        return u
    }

    private fun nextBrowserProfile(): BrowserFingerprint {
        val list = browserProfiles
        val idx = (profileCounter.getAndIncrement() and 0x7FFFFFFF) % list.size
        return list[idx]
    }

    private fun extractHost(urlStr: String): String =
        try { URI(urlStr).host?.lowercase() ?: "" } catch (_: Exception) { "" }

    private fun isDirectPlainDataUrl(urlStr: String): Boolean {
        val l = urlStr.lowercase().substringBefore("?")
        return l.endsWith(".txt") || l.endsWith(".yaml") || l.endsWith(".yml") ||
                l.endsWith(".conf") || l.endsWith(".list") || l.contains("raw" + ".githubusercontent.com")
    }


    private fun buildNativeBrowserRequest(urlStr: String, profile: BrowserFingerprint): Request {
        val origin = try {
            val u = URI(urlStr)
            "${u.scheme}://${u.host}/"
        } catch (_: Exception) { urlStr }

        val builder = Request.Builder()
            .url(urlStr)
            .header("User-Agent", profile.userAgent)
            .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,*/*;q=0.8")
            .header("Accept-Language", profile.acceptLanguage)
            .header("Sec-CH-UA", profile.secChUa)
            .header("Sec-CH-UA-Mobile", "?1")
            .header("Sec-CH-UA-Platform", "\"Android\"")
            .header("Sec-Fetch-Dest", "document")
            .header("Sec-Fetch-Mode", "navigate")
            .header("Sec-Fetch-Site", "none")
            .header("Sec-Fetch-User", "?1")
            .header("Upgrade-Insecure-Requests", "1")
            .header("Cache-Control", "max-age=0")
            .header("Referer", origin)

        if (urlStr.contains("/api/")) {
            builder.header("Accept", "application/json, text/plain, */*")
        }
        return builder.build()
    }
    fun fetchText(urlStr: String, silent: Boolean = false, timeoutMs: Int = 7000): String? {
        val cleanUrl = normalizeToDirectRawUrl(urlStr)
        val profile = nextBrowserProfile()
        val host = extractHost(cleanUrl)
        val vpnOn = isAnyVpnActive()

        if (host.isNotEmpty() && jsRequiredHosts.contains(host) && !isDirectPlainDataUrl(cleanUrl)) {
            val rendered = fetchViaStealthWebView(cleanUrl, profile)
            if (!rendered.isNullOrBlank()) {
                if (containsInteractiveCaptcha(rendered) && requestHumanCaptchaSolve(cleanUrl)) {
                    return fetchText(cleanUrl, silent, timeoutMs)
                }
                return rendered
            }
        }

        val routes = resolveRouteOrder(host, vpnOn)
        val failureReasons = mutableListOf<String>()

        for (useVpn in routes) {
            val routeLabel = if (useVpn) "VPN" else "Прямой"
            try {
                val base = if (useVpn) getTunnelClient() else getClient()
                val client = base.newBuilder()
                    .connectTimeout(timeoutMs.toLong(), TimeUnit.MILLISECONDS)
                    .readTimeout(timeoutMs.toLong(), TimeUnit.MILLISECONDS)
                    .build()
                val resp = client.newCall(buildNativeBrowserRequest(cleanUrl, profile)).execute()
                try {
                    val code = resp.code
                    val body = resp.body?.string() ?: ""

                    if (code == 403 || code == 429 || code == 503 || isDummyOrJsChallenge(body)) {
                        failureReasons.add("$routeLabel: HTTP $code/Блок")
                        markRouteFailure(host, useVpn)
                        if (useVpn && host.isNotEmpty()) directOnlyHosts.add(host)
                        if (!host.startsWith("api.")) {
                            val rendered = fetchViaStealthWebView(cleanUrl, profile)
                            if (!rendered.isNullOrBlank()) {
                                if (containsInteractiveCaptcha(rendered)) {
                                    if (requestHumanCaptchaSolve(cleanUrl)) return fetchText(cleanUrl, silent, timeoutMs)
                                    return null
                                }
                                if (host.isNotEmpty()) jsRequiredHosts.add(host)
                                if (!silent) log("WebView-адаптация ($code) [${cleanUrl.substringAfter("://").take(36)}]")
                                return rendered
                            }
                        }
                        continue
                    }

                    if (resp.isSuccessful && body.isNotEmpty()) {
                        if (containsInteractiveCaptcha(body)) {
                            if (requestHumanCaptchaSolve(cleanUrl)) return fetchText(cleanUrl, silent, timeoutMs)
                            return null
                        }
                        markRouteSuccess(host, useVpn)
                        if (!silent) {
                            val tag = if (useVpn) "🔀 VPN-пробив" else "OK [${profile.name}]"
                            log("$tag ${cleanUrl.substringAfter("://").take(38)}")
                        }
                        return body
                    }

                    failureReasons.add("$routeLabel: HTTP $code")
                    markRouteFailure(host, useVpn)
                } finally {
                    resp.close()
                }
            } catch (e: Exception) {
                val hint = if (!vpnOn && (e is java.net.ConnectException || e is java.net.SocketTimeoutException || e is javax.net.ssl.SSLException)) " [блок провайдера — нужен VPN]" else ""
                failureReasons.add("$routeLabel: ${e.javaClass.simpleName}$hint")
                markRouteFailure(host, useVpn)
                if (!useVpn && host.isNotEmpty() && vpnOn) tunnelRequiredHosts.add(host)
            }
        }

        if (!silent && failureReasons.isNotEmpty()) {
            log("⛔ Сбой [${cleanUrl.substringAfter("://").take(32)}] -> ${failureReasons.joinToString(" | ")}")
        }
        return null
    }

    fun streamLinesWithMirrors(
        originalUrl: String,
        isBlackoutMode: Boolean = false,
        onLine: (String) -> Unit
    ): Boolean {
        val targetUrl = normalizeToDirectRawUrl(originalUrl)
        val timeout = if (isBlackoutMode) 6000L else 12000L
        val profile = nextBrowserProfile()
        val host = extractHost(targetUrl)
        val vpnOn = isAnyVpnActive()

        if (!vpnOn && isHostBlockedWithoutVpn(targetUrl)) {
            return false
        }

        if (host.isNotEmpty() && jsRequiredHosts.contains(host) && !isDirectPlainDataUrl(targetUrl)) {
            val renderedHtml = fetchViaStealthWebView(targetUrl, profile)
            if (!renderedHtml.isNullOrBlank()) {
                if (containsInteractiveCaptcha(renderedHtml) && requestHumanCaptchaSolve(targetUrl)) {
                    return streamLinesWithMirrors(targetUrl, isBlackoutMode, onLine)
                }
                processTextStream(renderedHtml.byteInputStream(Charsets.UTF_8), onLine)
                return true
            }
        }

        val routes = resolveRouteOrder(host, vpnOn)
        val failureReasons = mutableListOf<String>()

        for (useVpn in routes) {
            val routeLabel = if (useVpn) "VPN" else "Прямой"
            val baseClient = if (useVpn) getTunnelClient() else getClient()
            val client = baseClient.newBuilder()
                .connectTimeout(timeout, TimeUnit.MILLISECONDS)
                .readTimeout(timeout, TimeUnit.MILLISECONDS)
                .build()

            try {
                val resp = client.newCall(buildNativeBrowserRequest(targetUrl, profile)).execute()
                try {
                    val code = resp.code
                    if (code == 404) {
                        log("⏭️ [404 Не найден] ${targetUrl.substringAfter("://").take(38)}")
                        return false
                    }

                    if (code == 403 || code == 429 || code == 503) {
                        failureReasons.add("$routeLabel: HTTP $code")
                        markRouteFailure(host, useVpn)
                        if (useVpn && host.isNotEmpty()) directOnlyHosts.add(host)
                        val renderedHtml = fetchViaStealthWebView(targetUrl, profile)
                        if (!renderedHtml.isNullOrBlank()) {
                            if (containsInteractiveCaptcha(renderedHtml) && requestHumanCaptchaSolve(targetUrl)) {
                                return streamLinesWithMirrors(targetUrl, isBlackoutMode, onLine)
                            }
                            if (host.isNotEmpty()) jsRequiredHosts.add(host)
                            processTextStream(renderedHtml.byteInputStream(Charsets.UTF_8), onLine)
                            log("Браузер-пробив ($code) [${targetUrl.substringAfter("://").take(35)}]")
                            return true
                        }
                        continue
                    }

                    if (resp.isSuccessful) {
                        val cType = resp.header("Content-Type")?.lowercase().orEmpty()
                        if (cType.startsWith("image/") || cType.startsWith("video/") || cType.startsWith("audio/") ||
                            cType.startsWith("font/") || cType.contains("application/zip") || cType.contains("application/pdf") ||
                            cType.contains("application/octet-stream")
                        ) {
                            return false
                        }
                        val cLen = resp.body?.contentLength() ?: -1L
                        if (cLen > 6_291_456L) {
                            log("⏭️ Пропуск слишком тяжёлого файла (${cLen / 1048576} МБ): ${targetUrl.substringAfter("://").take(38)}")
                            return false
                        }
                        val stream = resp.body?.byteStream()
                        if (stream == null) {
                            failureReasons.add("$routeLabel: пустой поток")
                            continue
                        }
                        var extractedAnyUseful = false
                        val sampleForCheck = StringBuilder()

                        val bytesRead = processTextStream(stream) { line ->
                            if (sampleForCheck.length < 4000) sampleForCheck.append(line).append("\n")
                            val low = line.lowercase()
                            if (low.contains("://") || low.contains("href=") || low.contains("\"full_name\"") || low.contains("\"html_url\"")) {
                                extractedAnyUseful = true
                            }
                            onLine(line)
                        }

                        val sampleStr = sampleForCheck.toString()
                        if (containsInteractiveCaptcha(sampleStr)) {
                            if (requestHumanCaptchaSolve(targetUrl)) {
                                return streamLinesWithMirrors(targetUrl, isBlackoutMode, onLine)
                            }
                            failureReasons.add("$routeLabel: капча")
                            continue
                        }

                        if ((!extractedAnyUseful && bytesRead in 1..120_000) || isDummyOrJsChallenge(sampleStr)) {
                            val renderedHtml = fetchViaStealthWebView(targetUrl, profile)
                            if (!renderedHtml.isNullOrBlank()) {
                                if (containsInteractiveCaptcha(renderedHtml) && requestHumanCaptchaSolve(targetUrl)) {
                                    return streamLinesWithMirrors(targetUrl, isBlackoutMode, onLine)
                                }
                                if (host.isNotEmpty()) jsRequiredHosts.add(host)
                                processTextStream(renderedHtml.byteInputStream(Charsets.UTF_8), onLine)
                                log("JS-рендер [${targetUrl.substringAfter("://").take(38)}]")
                                return true
                            }
                            failureReasons.add("$routeLabel: JS-заглушка/пусто")
                            continue
                        }

                        if (bytesRead > 0) {
                            markRouteSuccess(host, useVpn)
                            val prefix = if (useVpn) "🔀 Поток через VPN" else "Нативно [${profile.name}]"
                            log("$prefix ${targetUrl.substringAfter("://").take(34)} -> ${bytesRead / 1024} КБ")
                            return true
                        }
                    } else {
                        failureReasons.add("$routeLabel: HTTP $code")
                        markRouteFailure(host, useVpn)
                    }
                } finally {
                    resp.close()
                }

            } catch (e: Exception) {
                val hint = if (!vpnOn && (e is java.net.ConnectException || e is java.net.SocketTimeoutException || e is javax.net.ssl.SSLException)) " [блок провайдера — нужен VPN]" else ""
                failureReasons.add("$routeLabel: ${e.javaClass.simpleName}$hint")
                markRouteFailure(host, useVpn)
                if (!useVpn && host.isNotEmpty() && vpnOn) tunnelRequiredHosts.add(host)
            }
        }

        if (failureReasons.isNotEmpty()) {
            log("⛔ Пропуск [${targetUrl.substringAfter("://").take(32)}] -> ${failureReasons.joinToString(" | ")}")
        }
        return false
    }

    private fun processTextStream(input: InputStream, onLine: (String) -> Unit): Long {
        var totalBytes = 0L
        BufferedReader(InputStreamReader(input, Charsets.UTF_8), 32 * 1024).use { reader ->
            var firstChunkChecked = false
            val b64Buffer = StringBuilder()
            var isPureBase64Stream = false

            var line: String?
            while (reader.readLine().also { line = it } != null) {
                val trimmed = line?.trim() ?: continue
                if (trimmed.isEmpty()) continue
                totalBytes += trimmed.length + 1

                if (!firstChunkChecked) {
                    firstChunkChecked = true
                    if (trimmed.indexOf('\u0000') != -1 || isDummyOrJsChallenge(trimmed)) return 0L
                    if (looksLikeBase64(trimmed)) isPureBase64Stream = true
                }

                if (isPureBase64Stream) {
                    b64Buffer.append(trimmed)
                    if (b64Buffer.length >= 65536) {
                        val alignedLen = (b64Buffer.length / 4) * 4
                        val chunk = b64Buffer.substring(0, alignedLen)
                        b64Buffer.delete(0, alignedLen)
                        tryDecodeBase64(chunk)?.lineSequence()?.forEach { if (it.isNotBlank()) onLine(it.trim()) }
                    }
                } else {
                    onLine(trimmed)
                    if (trimmed.length in 64..8192 && !trimmed.contains("://") && !trimmed.contains("<")) {
                        tryDecodeBase64(trimmed)?.lineSequence()?.forEach { if (it.isNotBlank()) onLine(it.trim()) }
                    }
                }
            }

            if (isPureBase64Stream && b64Buffer.isNotEmpty()) {
                tryDecodeBase64(b64Buffer.toString())?.lineSequence()?.forEach { if (it.isNotBlank()) onLine(it.trim()) }
            }
        }
        return totalBytes
    }

    private fun fetchViaStealthWebView(urlStr: String, profile: BrowserFingerprint): String? {
        val ctx = appContext ?: return null
        if (!webViewLock.tryAcquire()) return null
        return try {
            runBlocking(Dispatchers.Main) {
                val deferred = CompletableDeferred<String?>()
                val wv = WebView(ctx)
                wv.layout(0, 0, 1080, 2400)
                wv.settings.javaScriptEnabled = true
                wv.settings.domStorageEnabled = true
                wv.settings.databaseEnabled = true
                wv.settings.loadsImagesAutomatically = false
                wv.settings.userAgentString = profile.userAgent
                CookieManager.getInstance().setAcceptCookie(true)
                CookieManager.getInstance().setAcceptThirdPartyCookies(wv, true)

                val stealthJs = """
                    (function() {
                        try {
                            Object.defineProperty(navigator, 'webdriver', {get: () => undefined});
                            Object.defineProperty(navigator, 'languages', {get: () => ['ru-RU', 'ru', 'en-US', 'en']});
                            Object.defineProperty(navigator, 'plugins', {get: () => [1, 2, 3, 4, 5]});
                            window.chrome = { runtime: {} };
                            window.scrollTo(0, document.body.scrollHeight);
                        } catch(e) {}
                    })();
                """.trimIndent()

                wv.webViewClient = object : WebViewClient() {
                    override fun onPageFinished(view: WebView?, url: String?) {
                        wv.evaluateJavascript(stealthJs, null)
                    }
                }

                wv.loadUrl(urlStr)
                kotlinx.coroutines.delay(4200L)
                wv.evaluateJavascript(stealthJs, null)
                kotlinx.coroutines.delay(800L)

                wv.evaluateJavascript("document.documentElement.outerHTML") { raw ->
                    CookieManager.getInstance().flush()
                    val cleaned = if (raw != null && raw.startsWith("\"") && raw.endsWith("\"")) {
                        try { org.json.JSONObject("{\"v\":$raw}").getString("v") } catch (_: Exception) { raw }
                    } else raw
                    if (!deferred.isCompleted) deferred.complete(cleaned)
                }
                try {
                    withTimeoutOrNull(9000L) { deferred.await() }
                } finally {
                    try { wv.stopLoading(); wv.destroy() } catch (_: Throwable) {}
                }
            }
        } catch (_: Throwable) {
            null
        } finally {
            webViewLock.release()
        }
    }

    private fun requestHumanCaptchaSolve(urlStr: String): Boolean {
        if (_captchaChallengeUrl.value != null) return false
        return try {
            runBlocking {
                val def = CompletableDeferred<Boolean>()
                captchaDeferred = def
                _captchaChallengeUrl.value = urlStr
                log("🧩 Обнаружена капча! Подтвердите в окне на экране: ${urlStr.substringAfter("://").take(35)}")
                withTimeoutOrNull(45_000L) { def.await() } ?: false
            }
        } catch (_: Throwable) {
            false
        } finally {
            _captchaChallengeUrl.value = null
        }
    }

    private fun containsInteractiveCaptcha(text: String): Boolean {
        val sample = text.take(8000)
        val low = sample.lowercase()
        // Капча бывает только на HTML-страницах с разметкой/скриптами — игнорируем чистые списки доменов и txt-файлы
        val isHtmlPage = low.contains("<html") || low.contains("<!doctype") ||
                low.contains("<form") || low.contains("<script") || low.contains("<iframe")
        if (!isHtmlPage) return false

        return low.contains("smartcaptcha") || low.contains("g-recaptcha") ||
                low.contains("cf-turnstile") || low.contains("hcaptcha") ||
                low.contains("вы не робот") || low.contains("verify you are human") ||
                low.contains("captcha-delivery") || low.contains("arkoselabs") ||
                low.contains("geetest") || low.contains("id=\"captcha\"") ||
                low.contains("name=\"captcha\"")
    }

    private fun isDummyOrJsChallenge(text: String): Boolean {
        if (text.length < 25) return true
        val low = text.take(3500).lowercase()
        return low.contains("just a moment...") || low.contains("checking your browser") ||
                low.contains("verifying your browser") || low.contains("rate limit exceeded") ||
                low.contains("enable javascript and cookies") || low.contains("ddos-guard") ||
                low.contains("attention required! | cloudflare") || low.contains("making sure you're not a bot") ||
                low.contains("anubis") || low.contains("proof-of-work") || low.contains("please wait while we verify")
    }

    private fun looksLikeBase64(text: String): Boolean {
        if (text.length < 40 || text.contains("://")) return false
        val sample = text.take(120).replace("\n", "").replace("\r", "")
        return sample.matches(Regex("^[A-Za-z0-9+/=_-]+$"))
    }

    private fun tryDecodeBase64(b64: String): String? {
        return try {
            var cleaned = b64.replace("\n", "").replace("\r", "").replace(" ", "").trim()
            val mod = cleaned.length % 4
            if (mod != 0) cleaned += "=".repeat(4 - mod)
            val flags = if (cleaned.contains("-") || cleaned.contains("_")) Base64.URL_SAFE else Base64.DEFAULT
            val decoded = String(Base64.decode(cleaned, flags), Charsets.UTF_8)
            if (decoded.contains("://")) decoded else null
        } catch (_: Exception) {
            null
        }
    }
}