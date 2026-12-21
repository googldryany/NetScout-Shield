package com.scout.v2ray.model

import java.util.Locale

enum class RegionHealth {
    WHITE_LIST_BS, // 🛡️ БС-ПРОБИВ (Локальные белые шлюзы города/страны при глушилках)
    EXCELLENT,     // 🟢 Свободный канал, высокая живучесть (держит день)
    MODERATE,      // 🟡 Средняя нагрузка (держит несколько часов)
    SHORT_LIVED,   // ⏳ Живой, но недолговечный (< 5ч, высокий джиттер/нагрузка — скоро упадёт)
    DEGRADED,      // 🔴 Медленный резерв (в архиве живых)
}

enum class AccessCategory(val code: String, val title: String, val badge: String) {
    ALL("ALL", "Все в категории", "📋 Все"),
    YOUTUBE_4K("YT", "YouTube / Видео 4K", "🎬 YouTube"),
    TELEGRAM_FAST("TG", "Telegram / Звонки", "✈️ Telegram"),
    STRICT_ANTI_VPN("STRICT", "Редкие / Жёсткие блокировки", "🔓 Анти-VPN")
}

data class VpnNode(
    val id: String,
    val rawUri: String,
    val protocol: String,
    val host: String,
    val resolvedIp: String,
    val port: Int,
    val sni: String,
    val countryCode: String,
    val countryName: String,
    val flag: String,
    val ispName: String,
    val pingMs: Long,
    val jitterMs: Long,
    val loadPercent: Int,
    val estimatedMbps: Float,
    val longevityHours: Int = 4,
    val isResidentialOrCleanAsn: Boolean = false,
    val supportsYoutube: Boolean = false,
    val supportsTelegram: Boolean = false,
    val supportsStrictBlocks: Boolean = false,
    val isAiReady: Boolean,
    val isBypassBs: Boolean,
    val isBlackoutVerified: Boolean,
    val isFallbackOnly: Boolean
) {
    val priorityScore: Float
        get() = (estimatedMbps * 2.5f) -
                (pingMs * 0.7f) -
                (jitterMs * 1.5f) -
                (loadPercent * 0.4f) +
                (longevityHours * 6f) +
                (if (isResidentialOrCleanAsn) 65f else 0f) +
                (if (isBlackoutVerified) 120f else 0f) +
                (if (isAiReady) 35f else 0f) +
                (if (protocol.contains("REALITY")) 30f else 10f)
}

data class CountryBucket(
    val countryCode: String,
    val countryName: String,
    val flag: String,
    val nodes: List<VpnNode>,
    val totalNodesCount: Int,
    val health: RegionHealth,
    val minPing: Long,
    val maxSpeedMbps: Float,
    val avgLoadPercent: Int,
    val avgLongevityHours: Int = 4,
    val reliableCount: Int = 0
)

data class ScoutAnalyticsSummary(
    val userCityLabel: String = "Москва, RU",
    val userCountryCode: String = "RU",
    val activeCityTowersInfo: String = "Авто-анализ локальных операторов и SNI",
    val totalScannedNodes: Int = 0,
    val totalAliveNodes: Int = 0,
    val totalBsNodes: Int = 0,
    val totalShortLivedNodes: Int = 0,
    val totalOverloadedNodes: Int = 0,
    val globalAvgLoadPercent: Int = 0,
    val avgPingMs: Long = 0L,
    val avgSpeedMbps: Float = 0f,
    val bestMonolithCountryCode: String = "",
    val bestMonolithCountryName: String = "Ожидание данных...",
    val bestMonolithFlag: String = "⏳",
    val bestMonolithReason: String = "Запустите сканирование для расчета стабильности",
    val countryRankings: List<CountryBucket> = emptyList()
)

data class CountryAccessVerdict(
    val countryCode: String,
    val countryName: String,
    val flag: String,
    val willOpen: List<String>,
    val mayBlock: List<String>,
    val recommendedFor: String
)

object GeoWhitelist {
    data class CountryMeta(val code: String, val name: String, val flag: String)

    fun resolveMeta(rawCode: String): CountryMeta? {
        val code = rawCode.uppercase(Locale.ROOT).trim()
        if (code.length != 2) return null

        val firstChar = Character.codePointAt(code, 0) - 0x41 + 0x1F1E6
        val secondChar = Character.codePointAt(code, 1) - 0x41 + 0x1F1E6
        val flagEmoji = String(Character.toChars(firstChar)) + String(Character.toChars(secondChar))

        val ruName = Locale("", code).getDisplayCountry(Locale("ru"))
            .replaceFirstChar { if (it.isLowerCase()) it.titlecase(Locale("ru")) else it.toString() }
            .ifBlank { code }

        return CountryMeta(code, ruName, flagEmoji)
    }

    fun evaluateCountryVerdictForUser(
        bucket: CountryBucket,
        userCountryCode: String,
        userCity: String
    ): CountryAccessVerdict {
        val code = bucket.countryCode.uppercase(Locale.ROOT)
        val uCode = userCountryCode.uppercase(Locale.ROOT).ifBlank { "RU" }
        val uMeta = resolveMeta(uCode)
        val uCountryName = uMeta?.name ?: uCode
        val cityText = if (userCity.isNotBlank()) " ($userCity, $uCountryName)" else " ($uCountryName)"
        val hasCleanAsn = bucket.nodes.any { it.isResidentialOrCleanAsn }

        if (code == "BS_REAL") {
            return CountryAccessVerdict(
                countryCode = code,
                countryName = bucket.countryName,
                flag = bucket.flag,
                willOpen = listOf(
                    "Локальные банки, госуслуги, маркетплейсы и сервисы региона$cityText даже при жесткой блокировке мобильных вышек",
                    "Работает через белые облака и SNI-шлюзы операторов связи в $uCountryName",
                    "Внешний интернет (YouTube, Telegram) — если БС-сервер настроен как ретранслятор"
                ),
                mayBlock = listOf(
                    "Ресурсы, жестко блокирующие IP-адреса страны $uCountryName (например, зарубежные нейросети или стриминги с геоблоком)",
                    "Зарубежные БС-узлы заблокируются оператором, если ваш телефон физически находится в другой стране"
                ),
                recommendedFor = "Гарантированный пробив глушилок мобильной сети в регионе$cityText."
            )
        }

        if (code == "SHORT_LIVED") {
            return CountryAccessVerdict(
                countryCode = code,
                countryName = bucket.countryName,
                flag = bucket.flag,
                willOpen = listOf(
                    "Временный доступ к YouTube, Telegram и сайтам в течение ближайших 1–4 часов",
                    "Подходит как быстрый временный мост, пока сканер собирает монолит"
                ),
                mayBlock = listOf(
                    "Высокий риск обрыва сессии через 1–4 часа из-за перегрузки канала или высокого джиттера",
                    "Не рекомендуется для длительных загрузок, звонков и банковских операций"
                ),
                recommendedFor = "Краткосрочный резерв на 1–4 часа. Для работы на весь день выберите страну из зеленого списка."
            )
        }

        val willOpen = mutableListOf(
            "YouTube (включая 1080p/4K при скорости от 25 Мбит/с), Twitch, Discord",
            "Telegram (чаты, медиа, звонки), WhatsApp, Instagram, X, международные сайты",
            "Нейросети и облачные сервисы (ChatGPT, Claude, Gemini, GitHub, Steam)"
        )
        val mayBlock = mutableListOf(
            "Локальные гос. порталы, банки и ТВ-стриминги страны$cityText (многие блокируют вход с зарубежных IP другой страны)"
        )

        if (!hasCleanAsn) {
            mayBlock.add("Сайты с жестким анти-VPN фильтром (Cloudflare Under Attack, платежные шлюзы) — могут требовать капчу из-за датацентрового IP")
        } else {
            willOpen.add("Ресурсы с анти-VPN проверкой (в пуле есть чистые резидентские/незаезженные ASN)")
        }

        val rec = if (hasCleanAsn) {
            "Надежный монолит на весь день при подключении из$cityText: чистый канал + проходят сайты с анти-VPN защитой."
        } else {
            "Стабильный канал при подключении из$cityText для YouTube 4K, Telegram и зарубежных платформ."
        }

        return CountryAccessVerdict(code, bucket.countryName, bucket.flag, willOpen, mayBlock, rec)
    }

    fun evaluateNodeVerdictForUser(
        node: VpnNode,
        userCountryCode: String,
        userCity: String
    ): CountryAccessVerdict {
        val uCode = userCountryCode.uppercase(Locale.ROOT).ifBlank { "RU" }
        val uCountryName = resolveMeta(uCode)?.name ?: uCode
        val cityText = if (userCity.isNotBlank()) " ($userCity, $uCountryName)" else " ($uCountryName)"

        val willOpen = mutableListOf<String>()
        val mayBlock = mutableListOf<String>()

        if (node.isBypassBs) {
            willOpen.add("Локальные банки, госуслуги, маркетплейсы и сервисы региона$cityText при глушилках связи")
            willOpen.add("Белые облака и SNI-шлюзы операторов связи в $uCountryName")
        }
        if (node.supportsTelegram) {
            willOpen.add("Telegram (чаты, медиа, голосовые и видеозвонки без обрывов)")
        } else {
            mayBlock.add("Telegram — возможны задержки медиа или звонков (пинг ${node.pingMs} мс)")
        }
        if (node.supportsYoutube) {
            willOpen.add("YouTube (1080p/4K), Twitch, Discord и потоковое видео (~${node.estimatedMbps.toInt()} Мбит/с)")
        } else {
            mayBlock.add("YouTube 4K — не подтверждён прямым замером или не хватает скорости (~${node.estimatedMbps.toInt()} Мбит/с)")
        }
        if (node.supportsStrictBlocks) {
            willOpen.add("Нейросети (ChatGPT, Claude, Gemini), GitHub и сайты с жёсткой анти-VPN защитой (чистый ASN)")
        } else if (!node.isBypassBs) {
            mayBlock.add("Сайты с жёстким анти-VPN фильтром (Cloudflare Under Attack, платёжные шлюзы) — возможна капча")
        }
        if (!node.isBypassBs && node.countryCode != uCode) {
            mayBlock.add("Госуслуги, банки и локальные ТВ-порталы страны$cityText (блокируют вход с зарубежных IP)")
        }

        val rec = when {
            node.isBypassBs -> "БС-шлюз (${node.pingMs} мс): оптимален для пробива глушилок мобильной сети в регионе$cityText."
            node.supportsStrictBlocks && node.supportsYoutube -> "Универсальный канал (${node.pingMs} мс, ~${node.longevityHours}ч): открывает YouTube 4K, Telegram, AI и анти-VPN сайты."
            node.supportsYoutube || node.supportsTelegram -> "Рабочий зарубежный канал (${node.pingMs} мс, ~${node.longevityHours}ч) для видео, мессенджеров и мировых сайтов."
            else -> "Базовый резервный канал (${node.pingMs} мс) для текстового трафика и обхода блокировок."
        }

        return CountryAccessVerdict(
            countryCode = node.countryCode,
            countryName = "${node.protocol} • ${node.resolvedIp}:${node.port}",
            flag = node.flag,
            willOpen = willOpen.ifEmpty { listOf("Базовый HTTP/HTTPS доступ к открытым мировым сайтам") },
            mayBlock = mayBlock.ifEmpty { listOf("Критичных ограничений не выявлено") },
            recommendedFor = rec
        )
    }
}

data class SourceExperienceItem(
    val url: String,
    val aliveYield: Int,
    val bsYield: Int = 0,
    val deadChecks: Int = 0,
    val avgPingMs: Long = 0L,
    val avgLongevityHours: Int,
    val avgLoadPercent: Int,
    val yieldScore: Int = 50,
    val nextCheckAtMs: Long = 0L,
    val isExternalLead: Boolean = false,
    val aiStatusLabel: String = "Новый",
    val enabled: Boolean
)

data class AiScoutHint(
    val severity: String, // "GOLD", "WARN", "TIP"
    val title: String,
    val detail: String,
    val suggestedActionUrl: String? = null
)

enum class VpnRoutingMode(val code: String, val title: String, val desc: String) {
    GLOBAL("GLOBAL", "Глобальный VPN (Весь трафик)", "Весь трафик телефона идёт через выбранный сервер"),
    BYPASS_LAN_DOMESTIC("BYPASS_RU", "Обход локальных и сайтов РФ/СНГ", "Банки, Госуслуги и локальные сети напрямую, мир — через VPN"),
    EMERGENCY_BS("BS_ONLY", "Экстренный БС-пробив (Глушилки)", "Весь трафик через БС-шлюз вашего города/страны")
}

enum class VpnSwitchMode(val title: String) {
    MANUAL("Ручной выбор (мгновенно как в V2Ray)"),
    AUTO_PILOT("Авто-пилот категории (смена при -1 за 0.1с)")
}

enum class FirewallRuleAction(val label: String) {
    ALLOW("Разрешить"),
    BLOCK("Блокировать"),
    WIFI_ONLY("Только Wi-Fi"),
    VPN_ONLY("Строго через VPN"),
    DIRECT_BYPASS("Напрямую без VPN")
}

data class FirewallAppRule(
    val packageName: String,
    val appName: String,
    val uid: Int,
    val action: FirewallRuleAction = FirewallRuleAction.ALLOW,
    val bytesSent: Long = 0L,
    val bytesReceived: Long = 0L
)

data class NetworkTrafficEvent(
    val id: String,
    val timestamp: String,
    val packageName: String,
    val appName: String,
    val remoteIp: String,
    val domain: String,
    val port: Int,
    val protocol: String,
    val bytesTransferred: Long,
    val status: String, // "VPN", "DIRECT", "BLOCKED_AD", "BLOCKED_FW"
    val ipRule: FirewallRuleAction = FirewallRuleAction.ALLOW
)

typealias VpnEngineSettings = VpnShieldSettings

data class VpnShieldSettings(
    val autoPilotEnabled: Boolean = true,
    val autoPilotBucketCode: String = "ALL",
    val killSwitchEnabled: Boolean = false,
    val bypassLan: Boolean = true,
    val bypassRuDirect: Boolean = true,
    val strictBlockAdsTrackers: Boolean = true,
    val strictAntiDpiFragment: Boolean = true,
    val muxEnabled: Boolean = false,
    val customDns: String = "1.1.1.1",
    val mtu: Int = 1500,
    val splitTunnelEnabled: Boolean = false,
    val splitTunnelBypassMode: Boolean = true,
    val splitTunnelPackages: Set<String> = emptySet(),
    val firewallEnabled: Boolean = false,
    val firewallDefaultBlock: Boolean = false,
    val firewallBlockWifiPackages: Set<String> = emptySet(),
    val firewallBlockMobilePackages: Set<String> = emptySet(),
    val firewallBlockAllPackages: Set<String> = emptySet(),
    val firewallScreenOffBlockPackages: Set<String> = emptySet(),
    val routingMode: VpnRoutingMode = VpnRoutingMode.BYPASS_LAN_DOMESTIC,
    val switchMode: VpnSwitchMode = VpnSwitchMode.AUTO_PILOT,
    val enableAdBlockDns: Boolean = true,
    val enableTrackerBlock: Boolean = true,
    val enableTlsFragment: Boolean = true,
    val fragmentPackets: String = "tlshello",
    val fragmentLength: String = "10-20",
    val fragmentInterval: String = "10-20",
    val enableMux: Boolean = false,
    val muxConcurrency: Int = 8,
    val allowInsecureTls: Boolean = true,
    val ipv6Mode: String = "IPV4_ONLY",
    val ipv6Enabled: Boolean = false,
    val preferIpv6: Boolean = false,
    val localDnsEnabled: Boolean = false,
    val fakeDnsEnabled: Boolean = false,
    val appendHttpProxy: Boolean = false,
    val routeOnlyEnabled: Boolean = false,
    val enableLocalProxy: Boolean = true,
    val lanSharingEnabled: Boolean = false,
    val socksPort: Int = 10808,
    val socksEnableUdp: Boolean = true,
    val remoteDns: String = "https://1.1.1.1/dns-query",
    val domesticDns: String = "9.9.9.9",
    val dnsParallelQuery: Boolean = false,
    val dnsServeStale: Boolean = false,
    val dnsValidateRegion: Boolean = true,
    val observatoryLeastPingInterval: String = "3m",
    val observatoryLeastLoadInterval: String = "5m",
    val observatoryLeastLoadMethod: String = "HEAD",
    val observatoryLeastLoadSampling: Int = 2,
    val observatoryLeastLoadTimeout: String = "30s",
    val realPingConcurrency: Int = 16,
    val desiredMaxPingMs: Long = 120L,
    val vpnSplitModeEnabled: Boolean = true
)

data class UniversalFirewallSettings(
    val blockWhenScreenOff: Boolean = false,
    val blockBackgroundData: Boolean = false,
    val blockConnectionsWithoutDomain: Boolean = false,
    val blockHttpPort80: Boolean = false,
    val blockInboundConnections: Boolean = true,
    val lockdownMode: Boolean = false,
    val preventDnsLeaks: Boolean = true,
    val customBlockedDomains: List<String> = emptyList(),
    val customTrustedDomains: List<String> = emptyList()
)

data class AppGranularFirewallRule(
    val packageName: String,
    val appName: String,
    val uid: Int,
    val isSystemApp: Boolean = false,
    val allowWifi: Boolean = true,
    val allowMobileData: Boolean = true,
    val bypassVpn: Boolean = false,
    val isolateApp: Boolean = false
)