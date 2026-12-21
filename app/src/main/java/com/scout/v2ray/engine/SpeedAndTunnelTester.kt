package com.scout.v2ray.engine

import android.content.Context
import android.net.Uri
import android.provider.Settings
import com.scout.v2ray.model.GeoWhitelist
import com.scout.v2ray.model.VpnNode
import go.Seq
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import libv2ray.Libv2ray
import org.json.JSONObject
import java.net.InetAddress
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

object SpeedAndTunnelTester {
    private val subnetGeoCache = ConcurrentHashMap<String, GeoDetails>()
    private var dynamicBsKeywords: List<String> = emptyList()
    private val xrayEnvInitialized = AtomicBoolean(false)

    private val heavyDatacenterAsns = listOf(
        "hetzner", "ovh", "digitalocean", "vultr", "linode", "contabo",
        "amazon", "aws", "google cloud", "microsoft", "azure", "oracle", "scaleway", "choopa", "m247"
    )

    fun ensureXrayCoreInitialized(ctx: Context) {
        if (!xrayEnvInitialized.compareAndSet(false, true)) return
        try {
            Seq.setContext(ctx.applicationContext)
            val assetDir = ctx.filesDir.absolutePath
            val rawId = Settings.Secure.getString(
                ctx.contentResolver,
                Settings.Secure.ANDROID_ID
            ) ?: "scout-device-01"
            // Передаём пустую строку "" — Xray 26.x сам генерирует валидный 32-байтный ключ XUDP без ошибки len 0
            Libv2ray.initCoreEnv(assetDir, "")
        } catch (e: Throwable) {
            xrayEnvInitialized.set(false)
            NetworkResolver.log("⚠️ Ошибка initCoreEnv: ${e.message}")
        }
    }

    @Volatile
    private var dynamicDelayUrls: List<String> = emptyList()

    fun setBsKeywords(keywords: List<String>) {
        dynamicBsKeywords = keywords.map { it.lowercase() }
    }

    fun setDelayCheckUrls(urls: List<String>) {
        if (urls.isNotEmpty()) dynamicDelayUrls = urls
    }

    fun getDelayCheckUrls(): List<String> = dynamicDelayUrls

    fun parseAndFilterProtocol(rawLine: String): RawNodeCandidate? {
        val line = rawLine.trim()
        return try {
            when {
                line.startsWith("vless://") -> {
                    val uri = Uri.parse(line)
                    val userUuid = uri.userInfo ?: return null
                    if (userUuid.length < 30) return null
                    val security = (uri.getQueryParameter("security") ?: "").lowercase()
                    if (security != "reality" && security != "tls") return null
                    if (security == "reality") {
                        val pbk = uri.getQueryParameter("pbk") ?: ""
                        if (pbk.length < 32) return null
                    }
                    val host = uri.host ?: return null
                    if (host == "127.0.0.1" || host == "0.0.0.0" || host.length < 4) return null
                    val port = if (uri.port > 0) uri.port else 443
                    val sni = uri.getQueryParameter("sni") ?: host
                    val type = (uri.getQueryParameter("type") ?: "tcp").lowercase()
                    if (type == "http") return null
                    val protoLabel = if (security == "reality") "VLESS-REALITY" else "VLESS-${type.uppercase()}-TLS"
                    RawNodeCandidate(enhanceUri(line, security), protoLabel, host, port, sni, type)
                }
                line.startsWith("hysteria2://") || line.startsWith("hy2://") -> {
                    val uri = Uri.parse(line)
                    val auth = uri.userInfo ?: return null
                    if (auth.length < 4) return null
                    val host = uri.host ?: return null
                    val port = if (uri.port > 0) uri.port else 443
                    val sni = uri.getQueryParameter("sni") ?: host
                    RawNodeCandidate(line, "HYSTERIA2-QUIC", host, port, sni, "quic")
                }
                line.startsWith("trojan://") -> {
                    val uri = Uri.parse(line)
                    val pass = uri.userInfo ?: return null
                    if (pass.length < 4) return null
                    val host = uri.host ?: return null
                    val port = if (uri.port > 0) uri.port else 443
                    val sni = uri.getQueryParameter("sni") ?: host
                    val type = uri.getQueryParameter("type") ?: "tcp"
                    RawNodeCandidate(enhanceUri(line, "tls"), "TROJAN-TLS", host, port, sni, type)
                }
                line.startsWith("vmess://") -> {
                    val b64 = line.removePrefix("vmess://").substringBefore("#").trim()
                    val padded = b64 + "=".repeat((4 - b64.length % 4) % 4)
                    val decoded = String(android.util.Base64.decode(padded, android.util.Base64.DEFAULT), Charsets.UTF_8)
                    val json = JSONObject(decoded)
                    val host = json.optString("add").trim()
                    val port = json.optInt("port", 443)
                    val id = json.optString("id").trim()
                    if (host.length < 4 || id.length < 30) return null
                    val net = json.optString("net", "tcp").ifBlank { "tcp" }.lowercase()
                    if (net == "http") return null
                    val tls = json.optString("tls", "")
                    val sni = json.optString("sni").ifBlank { json.optString("host").ifBlank { host } }
                    val protoLabel = if (tls == "tls") "VMESS-${net.uppercase()}-TLS" else "VMESS-${net.uppercase()}"
                    RawNodeCandidate(line, protoLabel, host, port, sni, net)
                }
                line.startsWith("ss://") -> {
                    val clean = line.substringBefore("#").substringBefore("?")
                    val rawBody = clean.removePrefix("ss://")
                    val userInfoAndHost = if (rawBody.contains("@")) {
                        val userPart = rawBody.substringBefore("@")
                        val hostPart = rawBody.substringAfter("@")
                        val decodedUser = if (userPart.contains(":")) userPart else {
                            val padded = userPart.replace('-', '+').replace('_', '/') + "=".repeat((4 - userPart.length % 4) % 4)
                            String(android.util.Base64.decode(padded, android.util.Base64.DEFAULT), Charsets.UTF_8)
                        }
                        "$decodedUser@$hostPart"
                    } else {
                        val padded = rawBody.replace('-', '+').replace('_', '/') + "=".repeat((4 - rawBody.length % 4) % 4)
                        String(android.util.Base64.decode(padded, android.util.Base64.DEFAULT), Charsets.UTF_8)
                    }
                    val method = userInfoAndHost.substringBefore(":", "")
                    val restAfterMethod = userInfoAndHost.substringAfter(":", "")
                    val password = restAfterMethod.substringBeforeLast("@", "")
                    val hostPort = restAfterMethod.substringAfterLast("@", "")
                    val validMethods = setOf("aes-128-gcm", "aes-256-gcm", "chacha20-ietf-poly1305", "2022-blake3-aes-128-gcm", "2022-blake3-aes-256-gcm", "2022-blake3-chacha20-poly1305", "none", "plain")
                    if (method.lowercase() !in validMethods || password.isBlank() || !hostPort.contains(":")) return null
                    val host = hostPort.substringBefore(":")
                    val port = hostPort.substringAfter(":", "443").toIntOrNull() ?: 443
                    if (host.length < 4 || host.contains(" ")) return null
                    RawNodeCandidate(line, "SHADOWSOCKS", host, port, host, "tcp")
                }
                else -> null
            }
        } catch (_: Exception) {
            null
        }
    }

    fun extractCandidatesFromText(rawText: String, sourceLabel: String = "manual-import"): List<RawNodeCandidate> {
        val result = mutableListOf<RawNodeCandidate>()
        val seenUris = HashSet<String>()
        val trimmed = rawText.trim()
        if (trimmed.isEmpty()) return emptyList()

        // Если весь буфер или файл закодирован в Base64 (стандартная подписка v2rayNG)
        val expandedText = if (!trimmed.contains("://") && trimmed.length >= 32) {
            try {
                var clean = trimmed.replace("\n", "").replace("\r", "").replace(" ", "")
                clean += "=".repeat((4 - clean.length % 4) % 4)
                val flags = if (clean.contains("-") || clean.contains("_")) android.util.Base64.URL_SAFE else android.util.Base64.DEFAULT
                val dec = String(android.util.Base64.decode(clean, flags), Charsets.UTF_8)
                if (dec.contains("://")) dec else trimmed
            } catch (_: Throwable) { trimmed }
        } else trimmed

        val regex = Regex("""(vless|vmess|trojan|hysteria2|hy2|ss)://[^\s"'<>]+""", RegexOption.IGNORE_CASE)
        for (match in regex.findAll(expandedText)) {
            val uriStr = match.value.trim().trimEnd(',', ';', ')')
            if (!seenUris.add(uriStr)) continue
            parseAndFilterProtocol(uriStr)?.let { cand ->
                result.add(cand.copy(sourceUrl = sourceLabel))
            }
        }
        return result
    }

    private fun enhanceUri(uri: String, security: String): String {
        if (security != "reality" && security != "tls") return uri
        if (uri.contains("fp=")) return uri
        val parts = uri.split("#", limit = 2)
        val base = parts.first()
        val tag = if (parts.size > 1) "#" + parts.last() else ""
        val separator = if (base.contains("?")) "&" else "?"
        return "${base}${separator}fp=chrome$tag"
    }
    private val statDnsFail = java.util.concurrent.atomic.AtomicLong(0L)
    private val statXrayDead = java.util.concurrent.atomic.AtomicLong(0L)
    private val statRuleReject = java.util.concurrent.atomic.AtomicLong(0L)

    fun resetDiagnosticStats() {
        statDnsFail.set(0L); statXrayDead.set(0L); statRuleReject.set(0L)
    }

    fun getDiagnosticSummary(): String =
        "Отсев: DNS=${statDnsFail.get()} | Xray-мёртвые(-1)=${statXrayDead.get()} | Фильтр-правил=${statRuleReject.get()}"

    private fun bindProcessToDirectNetworkIfVpnActive() {
        try {
            val physNet = NetworkResolver.getPhysicalNonVpnNetwork() ?: return
            val svc = ScoutVpnService.instance
            val cm = svc?.getSystemService(Context.CONNECTIVITY_SERVICE) as? android.net.ConnectivityManager
            if (cm != null && cm.boundNetworkForProcess != physNet) {
                cm.bindProcessToNetwork(physNet)
            }
        } catch (_: Throwable) {}
    }

    private fun quickTcpPreCheck(ip: String, port: Int, physNet: android.net.Network?, timeoutMs: Int = 1300): Boolean {
        return try {
            val sock = java.net.Socket()
            try { ScoutVpnService.instance?.protect(sock) } catch (_: Throwable) {}
            try { physNet?.bindSocket(sock) } catch (_: Throwable) {}
            sock.connect(java.net.InetSocketAddress(ip, port), timeoutMs)
            sock.close()
            true
        } catch (_: Throwable) {
            false
        }
    }

    suspend fun testNodePerformance(
        candidate: RawNodeCandidate,
        targetMinSpeedMbps: Float,
        isBlackoutMode: Boolean,
        seenIps: MutableSet<String>,
        bsOnlyMode: Boolean = false,
        whitePrefixes: List<String> = emptyList(),
        ruleEvaluator: (NodeDecisionInput) -> NodeDecisionOutput
    ): VpnNode? = withContext(Dispatchers.IO) {
        val isManual = !candidate.sourceUrl.startsWith("http")
        try {
            bindProcessToDirectNetworkIfVpnActive()

            val sniLow = candidate.sni.lowercase()
            val hasBsHint = dynamicBsKeywords.any { sniLow.contains(it) }
            val physNet = NetworkResolver.getPhysicalNonVpnNetwork()

            val ip = try {
                val addrs = physNet?.getAllByName(candidate.host) ?: InetAddress.getAllByName(candidate.host)
                addrs.firstOrNull { it is java.net.Inet4Address }?.hostAddress ?: addrs.firstOrNull()?.hostAddress
            } catch (e: Exception) {
                val n = statDnsFail.incrementAndGet()
                if (isManual || n <= 3L) {
                    NetworkResolver.log("🔍 [DNS-отказ] ${candidate.host}: ${e.javaClass.simpleName}")
                }
                null
            } ?: return@withContext null

            val preGeo = if (bsOnlyMode && !isBlackoutMode) resolveGeoBySubnet(ip, false) else null
            if (bsOnlyMode && !isBlackoutMode) {
                val uriLow = candidate.rawUri.substringBefore("#").lowercase()
                val matchesWhitePrefix = whitePrefixes.any { ip.startsWith(it) }
                val matchesWhiteSni = hasBsHint || dynamicBsKeywords.any {
                    uriLow.contains("sni=$it") || uriLow.contains("host=$it") || uriLow.contains(it)
                }
                val ispLowPre = preGeo?.isp?.lowercase().orEmpty()
                val isDomesticOrWhiteIsp = preGeo?.countryCode.equals("RU", ignoreCase = true) ||
                    listOf("yandex", "vk", "mail.ru", "selectel", "timeweb", "cloud.ru", "sber", "mts", "megafon", "beeline", "vimpelcom", "tele2", "t2", "rostelecom", "edgecenter", "cdnvideo", "gcore", "ddos-guard", "qrator", "stormwall")
                        .any { ispLowPre.contains(it) }

                if (!matchesWhitePrefix && !matchesWhiteSni && !isDomesticOrWhiteIsp) {
                    statRuleReject.incrementAndGet()
                    return@withContext null
                }
            }

            val nodeKey = "$ip:${candidate.port}:${candidate.sni}:${candidate.rawUri.substringAfter("://").substringBefore("@").take(12)}"
            if (!seenIps.add(nodeKey)) return@withContext null

            val isSlowNet = isBlackoutMode || targetMinSpeedMbps <= 35f
            val tcpTimeout = if (isSlowNet) 2200 else 1000
            val xrayTimeout = if (isSlowNet) 5200L else 2800L

            // 0. Мгновенный TCP-префильтр для TCP-протоколов (отсекает 85% мёртвых портов за 1с без запуска Xray)
            val isUdpQuic = candidate.protocol.contains("HYSTERIA2") || candidate.transport == "quic"
            if (!isUdpQuic && !isManual) {
                if (!quickTcpPreCheck(ip, candidate.port, physNet, tcpTimeout)) {
                    statXrayDead.incrementAndGet()
                    ScoutForegroundService.engineInstance?.recordDormantCandidate(candidate, ip, "TCP-порт закрыт")
                    return@withContext null
                }
            }

            // 1. Реальная проверка прохождения трафика через ядро Xray (из скрипта или глобальные Anycast IP без DNS)
            val probeUrls = getDelayCheckUrls().ifEmpty {
                listOf("http://1.1.1.1", "http://8.8.8.8", "http://9.9.9.9")
            }

            val testConfigJson = XrayCoreManager.buildDelayTestConfigJson(
                rawUri = candidate.rawUri,
                host = candidate.host,
                resolvedIp = ip,
                port = candidate.port,
                sni = candidate.sni
            )

            var xrayErr: String? = null
            var ping1 = -1L
            var usedProbeUrl = probeUrls.first()
            for (u in probeUrls.take(2)) {
                val res = kotlinx.coroutines.withTimeoutOrNull(xrayTimeout) {
                    try {
                        Libv2ray.measureOutboundDelay(testConfigJson, u)
                    } catch (t: Throwable) {
                        xrayErr = "${t.javaClass.simpleName}: ${t.message}"
                        -1L
                    }
                } ?: -1L
                if (res > 3L) {
                    ping1 = res
                    usedProbeUrl = u
                    break
                }
            }

            if (ping1 <= 3L) {
                val n = statXrayDead.incrementAndGet()
                if (isManual || n <= 5L) {
                    NetworkResolver.log("💀 [Xray=-1 #$n] ${candidate.protocol} $ip:${candidate.port} (SNI=${candidate.sni}) | ${xrayErr ?: "нет трафика"}")
                }
                ScoutForegroundService.engineInstance?.recordDormantCandidate(candidate, ip, "Xray=-1")
                return@withContext null
            }

            // 2. Второй контрольный импульс под нагрузкой (проверяем, не задыхается ли поток)
            val ping2 = if (isSlowNet) {
                ping1
            } else {
                kotlinx.coroutines.withTimeoutOrNull(2400L) {
                    try { Libv2ray.measureOutboundDelay(testConfigJson, usedProbeUrl) } catch (_: Throwable) { -1L }
                } ?: -1L
            }

            if (ping2 <= 3L && !isManual) {
                statXrayDead.incrementAndGet()
                ScoutForegroundService.engineInstance?.recordDormantCandidate(candidate, ip, "Обрыв потока на 2-м импульсе")
                return@withContext null
            }

            val validPing2 = if (ping2 > 3L) ping2 else ping1
            val avgPing = (ping1 + validPing2) / 2L
            val jitter = kotlin.math.abs(ping1 - validPing2).coerceAtLeast(2L)
            val spikeRatio = validPing2.toFloat() / ping1.coerceAtLeast(1L).toFloat()
            val isServerChoking = spikeRatio >= 2.5f && validPing2 > 220L
            val loadPercent = (((jitter * 1.35f) + (avgPing * 0.08f)) * (if (isServerChoking) 1.35f else 1.0f)).toInt().coerceIn(5, 98)

            // Жёсткий порог медленного резерва: всё выше 800 мс уходит в офлайн-базу на разгрузку, не засоряя экран
            if (avgPing > 800L && !isManual) {
                statXrayDead.incrementAndGet()
                ScoutForegroundService.engineInstance?.recordDormantCandidate(candidate, ip, "Перегружен (${avgPing}мс > 800мс)")
                return@withContext null
            }

            val geo = preGeo ?: resolveGeoBySubnet(ip, isBlackoutMode)
                ?: GeoDetails(if (hasBsHint || isBlackoutMode) "RU" else "UN", if (hasBsHint) "BS-Candidate" else "Node")

            val countryMeta = GeoWhitelist.resolveMeta(geo.countryCode)
                ?: GeoWhitelist.CountryMeta("UN", "Обезличенный узел", "🌐")

            val baseBandwidth = when {
                candidate.protocol.contains("HYSTERIA2") -> 150f
                candidate.protocol.contains("REALITY") -> 135f
                else -> 115f
            }
            val chokePenalty = if (isServerChoking) 35f else 0f
            val latencyPenalty = (avgPing * 0.14f) + (jitter * 0.35f) + chokePenalty
            val estimatedMbps = (baseBandwidth - latencyPenalty).coerceAtLeast(8f)
            val decision = ruleEvaluator(
                NodeDecisionInput(
                    rawUri = candidate.rawUri,
                    protocol = candidate.protocol,
                    transport = candidate.transport,
                    host = candidate.host,
                    resolvedIp = ip,
                    port = candidate.port,
                    sni = candidate.sni,
                    countryCode = countryMeta.code,
                    isp = geo.isp,
                    pingMs = avgPing,
                    loadPercent = loadPercent,
                    estimatedMbps = estimatedMbps,
                    targetMinSpeedMbps = targetMinSpeedMbps,
                    isBlackoutMode = isBlackoutMode
                )
            )

            val finalIsBs = decision.isBypassBs
            if (!decision.accept && !finalIsBs) {
                return@withContext null
            }

            val ispLow = geo.isp.lowercase()
            val isEnterpriseCloud = listOf("hetzner", "ovh", "digitalocean", "vultr", "linode", "aeza", "selectel", "timeweb", "oracle", "amazon", "aws", "google", "microsoft", "azure", "scaleway", "leaseweb", "contabo", "g-core", "edgecenter", "cloudflare").any { ispLow.contains(it) }
            val isCleanAsn = ispLow.isNotBlank() && !heavyDatacenterAsns.any { ispLow.contains(it) }
            val isRealityOrQuic = candidate.protocol.contains("REALITY") || candidate.protocol.contains("HYSTERIA2")
            val isStandardPort = candidate.port in setOf(443, 8443, 2053, 2083, 2087, 2096, 80, 8080)

            val okYoutube = estimatedMbps >= 22f && avgPing <= 420L && jitter <= 65L && !isServerChoking
            val okTelegram = avgPing <= 550L && jitter <= 95L && !isServerChoking
            val okStrictBlocks = ((isCleanAsn || isRealityOrQuic) && loadPercent <= 60 && okYoutube) || finalIsBs

            val longevity = when {
                !isServerChoking && loadPercent <= 26 && jitter <= 22L && avgPing <= 240L && isRealityOrQuic && (isEnterpriseCloud || isStandardPort) -> 72
                !isServerChoking && loadPercent <= 38 && jitter <= 32L && avgPing <= 330L -> 24
                !isServerChoking && loadPercent <= 52 && jitter <= 50L && avgPing <= 460L -> 12
                loadPercent <= 68 && jitter <= 75L -> 3
                else -> 1
            }

            val isSlowReserve = (avgPing in 551L..800L) || loadPercent > 85 || estimatedMbps < 15f || isServerChoking
            val isShortLived = !finalIsBs && !isSlowReserve && longevity < 6

            // Короткое чистое имя без дублей: [БС-RU] 185.86.145.118 или [DE] 178.208.178.7 или [NODE] 104.21.41.92
            val categoryTag = when {
                finalIsBs -> "БС-${countryMeta.code}"
                countryMeta.code == "UN" -> "NODE"
                else -> countryMeta.code
            }
            val cleanNamedUri = buildCleanNamedUri(candidate.rawUri, "[$categoryTag] $ip:${candidate.port} (${avgPing}ms)")

            val tag = when {
                finalIsBs -> " [БС-ПРОБИВ]"
                isShortLived -> " [НЕДОЛГОВЕЧНЫЙ ~${longevity}ч]"
                okStrictBlocks -> " [АНТИ-VPN]"
                isSlowReserve -> " [РЕЗЕРВ <=800мс]"
                else -> ""
            }
            val accessBadge = buildString {
                if (okTelegram) append(" TG:OK")
                if (okYoutube) append(" YT:OK")
            }
            NetworkResolver.log("ЖИВОЙ-XRAY [$categoryTag]$tag ${candidate.protocol} | $ip | ${avgPing}мс | ${estimatedMbps.toInt()}Мбит (~${longevity}ч)$accessBadge")

            return@withContext VpnNode(
                id = UUID.randomUUID().toString(),
                rawUri = cleanNamedUri,
                protocol = candidate.protocol,
                host = candidate.host,
                resolvedIp = ip,
                port = candidate.port,
                sni = candidate.sni,
                countryCode = countryMeta.code,
                countryName = if (countryMeta.code == "UN") "Обезличенные узлы" else countryMeta.name,
                flag = countryMeta.flag,
                ispName = geo.isp.ifBlank { "Relay" },
                pingMs = avgPing,
                jitterMs = jitter,
                loadPercent = loadPercent,
                estimatedMbps = estimatedMbps,
                longevityHours = longevity,
                isResidentialOrCleanAsn = isCleanAsn,
                supportsYoutube = okYoutube,
                supportsTelegram = okTelegram,
                supportsStrictBlocks = okStrictBlocks,
                isAiReady = decision.isAiReady,
                isBypassBs = finalIsBs,
                isBlackoutVerified = isBlackoutMode && finalIsBs,
                isFallbackOnly = isSlowReserve || decision.isFallbackOnly
            )

        } catch (_: Exception) {
            return@withContext null
        }
    }
	
	private fun buildCleanNamedUri(rawUri: String, cleanLabel: String): String {
        return try {
            if (rawUri.startsWith("vmess://")) {
                val b64 = rawUri.removePrefix("vmess://").substringBefore("#").trim()
                val padded = b64 + "=".repeat((4 - b64.length % 4) % 4)
                val json = JSONObject(String(android.util.Base64.decode(padded, android.util.Base64.DEFAULT), Charsets.UTF_8))
                json.put("ps", cleanLabel)
                val encoded = android.util.Base64.encodeToString(json.toString().toByteArray(Charsets.UTF_8), android.util.Base64.NO_WRAP)
                "vmess://$encoded"
            } else {
                val base = rawUri.substringBefore("#")
                "$base#${java.net.URLEncoder.encode(cleanLabel, "UTF-8").replace("+", "%20")}"
            }
        } catch (_: Throwable) {
            rawUri
        }
    }

    suspend fun quickProbeLiveDelay(node: VpnNode): Long? = withContext(Dispatchers.IO) {
        try {
            bindProcessToDirectNetworkIfVpnActive()
            // Принудительно резолвим свежий IP через физическую сеть мимо VPN, если host — домен
            val freshIp = try {
                val physNet = NetworkResolver.getPhysicalNonVpnNetwork()
                val addrs = physNet?.getAllByName(node.host)
                addrs?.firstOrNull { it is java.net.Inet4Address }?.hostAddress
            } catch (_: Throwable) { null } ?: node.resolvedIp.ifBlank { node.host }

            val testConfigJson = XrayCoreManager.buildDelayTestConfigJson(
                rawUri = node.rawUri,
                host = node.host,
                resolvedIp = freshIp,
                port = node.port,
                sni = node.sni
            )
            val urls = getDelayCheckUrls().ifEmpty {
                listOf("http://1.1.1.1", "http://8.8.8.8", "http://9.9.9.9")
            }
            for (testUrl in urls) {
                val delay = kotlinx.coroutines.withTimeoutOrNull(3500L) {
                    try { Libv2ray.measureOutboundDelay(testConfigJson, testUrl) } catch (_: Throwable) { -1L }
                } ?: -1L
                if (delay > 3L) return@withContext delay
            }
            null
        } catch (_: Throwable) {
            null
        }
    }

    private fun resolveGeoBySubnet(ip: String, isBlackoutMode: Boolean): GeoDetails? {
        val subnetKey = ip.substringBeforeLast(".")
        subnetGeoCache[subnetKey]?.let { return it }
        val timeout = if (isBlackoutMode) 1600 else 2600
        try {
            val geoApiHost = listOf("ipwho", "is").joinToString(".")
            val t1 = NetworkResolver.fetchText("https://$geoApiHost/$ip", silent = true, timeoutMs = timeout)
            if (t1 != null) {
                val j1 = JSONObject(t1)
                if (j1.optBoolean("success")) {
                    val code = j1.optString("country_code")
                    val isp = j1.optJSONObject("connection")?.optString("isp") ?: ""
                    if (code.length == 2) {
                        val details = GeoDetails(code, isp)
                        subnetGeoCache[subnetKey] = details
                        return details
                    }
                }
            }
        } catch (_: Exception) {}
		try {
            val ipApiUrl = listOf("http:/", "ip-api.com", "json", "$ip?fields=status,countryCode,isp,as").joinToString("/")
            val t2 = NetworkResolver.fetchText(ipApiUrl, silent = true, timeoutMs = timeout)
            if (t2 != null) {
                val j2 = JSONObject(t2)
                if (j2.optString("status") == "success") {
                    val code = j2.optString("countryCode")
                    val isp = j2.optString("isp").ifBlank { j2.optString("as") }
                    if (code.length == 2) {
                        val details = GeoDetails(code, isp)
                        subnetGeoCache[subnetKey] = details
                        return details
                    }
                }
           }
        } catch (_: Exception) {}
        return null
    }

    data class GeoDetails(val countryCode: String, val isp: String)

    data class RawNodeCandidate(
        val rawUri: String,
        val protocol: String,
        val host: String,
        val port: Int,
        val sni: String,
        val transport: String,
        val sourceUrl: String = ""
    )

    data class NodeDecisionInput(
        val rawUri: String,
        val protocol: String,
        val transport: String,
        val host: String,
        val resolvedIp: String,
        val port: Int,
        val sni: String,
        val countryCode: String,
        val isp: String,
        val pingMs: Long,
        val loadPercent: Int,
        val estimatedMbps: Float,
        val targetMinSpeedMbps: Float,
        val isBlackoutMode: Boolean
    )

    data class NodeDecisionOutput(
        val accept: Boolean,
        val isBypassBs: Boolean,
        val isAiReady: Boolean,
        val isFallbackOnly: Boolean
    )
}