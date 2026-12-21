package com.scout.v2ray.engine

import android.net.Uri
import com.scout.v2ray.model.VpnEngineSettings
import com.scout.v2ray.model.VpnNode
import com.scout.v2ray.model.VpnRoutingMode
import com.scout.v2ray.model.UniversalFirewallSettings
import org.json.JSONArray
import org.json.JSONObject

object XrayCoreManager {

    private val adBlockDomains = listOf(
        "domain:doubleclick.net", "domain:googlesyndication.com", "domain:googleadservices.com",
        "domain:admob.com", "domain:app-measurement.com", "domain:ads.yandex.ru",
        "domain:an.yandex.ru", "domain:mc.yandex.ru", "domain:appmetrica.yandex.ru",
        "domain:ad.mail.ru", "domain:my.com", "domain:applovin.com",
        "domain:unity3d.com", "domain:vungle.com", "domain:appsflyer.com",
        "domain:adjust.com", "domain:crashlytics.com", "domain:branch.io"
    )

    // Точный аналог postProcessForSpeedtest из v2rayNG для Libv2ray.measureOutboundDelay
    fun buildDelayTestConfigJson(rawUri: String, host: String, resolvedIp: String, port: Int, sni: String): String {
        val dummyNode = VpnNode(
            id = "test", rawUri = rawUri, protocol = "VLESS", host = host,
            resolvedIp = resolvedIp, port = port, sni = sni, countryCode = "UN",
            countryName = "", flag = "", ispName = "", pingMs = 0L, jitterMs = 0L,
            loadPercent = 0, estimatedMbps = 0f, isAiReady = false,
            isBypassBs = false, isBlackoutVerified = false, isFallbackOnly = false
        )
        val root = JSONObject()
        root.put("log", JSONObject().put("loglevel", "warning"))
        root.put("inbounds", JSONArray())
        val outbounds = JSONArray()
        outbounds.put(buildProxyOutbound(dummyNode, VpnEngineSettings(enableMux = false, enableTlsFragment = false)))
        outbounds.put(JSONObject().put("tag", "direct").put("protocol", "freedom"))
        root.put("outbounds", outbounds)
        root.put("routing", JSONObject().put("domainStrategy", "AsIs").put("rules", JSONArray()))
        return root.toString()
    }

    fun buildXrayConfigJson(
        node: VpnNode,
        settings: VpnEngineSettings,
        fw: UniversalFirewallSettings = UniversalFirewallSettings(),
        socksPort: Int = 10808,
        blockedIps: Set<String> = emptySet(),
        directBypassIps: Set<String> = emptySet(),
        vpnForcedIps: Set<String> = emptySet(),
        blockedPackages: Set<String> = emptySet()
    ): String {
        NetworkResolver.log("🧩 [Xray-Config] Сборка конфига: mode=${settings.routingMode.code}, adBlock=${settings.enableAdBlockDns}, frag=${settings.enableTlsFragment}, mux=${settings.enableMux}")
        val root = JSONObject()
        root.put("stats", JSONObject())
        root.put("log", JSONObject().put("loglevel", "warning"))
        root.put("policy", JSONObject().apply {
            put("levels", JSONObject().put("8", JSONObject().apply {
                put("handshake", 4); put("connIdle", 300); put("uplinkOnly", 1); put("downlinkOnly", 1)
            }))
            put("system", JSONObject().put("statsOutboundUplink", true).put("statsOutboundDownlink", true))
        })

        // 1. Входящие интерфейсы: SOCKS5 (:10808, принимает весь трафик от hev-socks5-tunnel) + HTTP (:10809)
        val listenAddr = if (settings.lanSharingEnabled) "0.0.0.0" else "127.0.0.1"
        val sPort = settings.socksPort.coerceIn(1024, 65535)
        val destOverrides = JSONArray(
            if (settings.fakeDnsEnabled) listOf("http", "tls", "quic", "fakedns") else listOf("http", "tls", "quic")
        )
        val sniffingObj = JSONObject().apply {
            put("enabled", true)
            put("destOverride", destOverrides)
            put("routeOnly", settings.routeOnlyEnabled)
        }
        val inbounds = JSONArray()
        if (settings.enableLocalProxy) {
            inbounds.put(JSONObject().apply {
                put("tag", "socks")
                put("port", sPort)
                put("listen", listenAddr)
                put("protocol", "socks")
                put("settings", JSONObject().put("auth", "noauth").put("udp", settings.socksEnableUdp).put("userLevel", 8))
                put("sniffing", sniffingObj)
            })
        }
        inbounds.put(JSONObject().apply {
            put("tag", "http_proxy")
            put("port", (sPort + 1).coerceAtMost(65535))
            put("listen", listenAddr)
            put("protocol", "http")
            put("settings", JSONObject().put("userLevel", 8))
            put("sniffing", sniffingObj)
        })
        root.put("inbounds", inbounds)

        val dnsServers = JSONArray()
        if (settings.fakeDnsEnabled) dnsServers.put("fakedns")
        dnsServers.put(settings.remoteDns.ifBlank { "https://1.1.1.1/dns-query" })
        dnsServers.put(settings.domesticDns.ifBlank { "9.9.9.9" })
        dnsServers.put(settings.customDns.ifBlank { "1.1.1.1" })
        dnsServers.put("8.8.8.8")
        val dnsHosts = JSONObject().apply {
            put("dns.google", JSONArray(listOf("8.8.8.8", "8.8.4.4")))
            put("one.one.one.one", JSONArray(listOf("1.1.1.1", "1.0.0.1")))
            put("dns.quad9.net", JSONArray(listOf("9.9.9.9", "149.112.112.112")))
            put("common.dot.dns.yandex.net", JSONArray(listOf("77.88.8.8", "77.88.8.1")))
        }
        root.put("dns", JSONObject().apply {
            put("tag", "dns-module")
            put("servers", dnsServers)
            put("hosts", dnsHosts)
            put("queryStrategy", if (settings.preferIpv6) "UseIPv6" else if (settings.ipv6Enabled) "UseIP" else "UseIPv4")
            put("disableFallbackIfMatch", !settings.dnsParallelQuery)
            if (settings.dnsServeStale) put("serveStale", true)
        })
        if (settings.fakeDnsEnabled) {
            root.put("fakedns", JSONArray().put(JSONObject().apply {
                put("ipPool", "198.18.0.0/15")
                put("poolSize", 65535)
            }))
        }

        // 3. Outbounds: proxy, direct, block, dns-out
        val outbounds = JSONArray()
        outbounds.put(buildProxyOutbound(node, settings))
        outbounds.put(JSONObject().apply {
            put("tag", "direct")
            put("protocol", "freedom")
            put("streamSettings", JSONObject().put("sockopt", JSONObject().apply {
                put("domainStrategy", "UseIP")
                put("happyEyeballs", JSONObject().apply {
                    put("tryDelayMs", 250)
                    put("interleave", 2)
                })
            }))
        })
        outbounds.put(JSONObject().apply {
            put("tag", "block")
            put("protocol", "blackhole")
            put("settings", JSONObject().apply {
                put("response", JSONObject().put("type", "http"))
            })
        })
        outbounds.put(JSONObject().apply {
            put("tag", "dns-out")
            put("protocol", "dns")
        })
        root.put("outbounds", outbounds)

        // 4. Правила маршрутизации (V2Ray Routing + RethinkDNS Universal Firewall)
        val rules = JSONArray()
        rules.put(JSONObject().apply {
            put("type", "field")
            put("inboundTag", JSONArray(listOf("socks")))
            put("port", "53")
            put("outboundTag", "dns-out")
        })
        rules.put(JSONObject().apply {
            put("type", "field")
            put("inboundTag", JSONArray(listOf("dns-module")))
            put("outboundTag", "proxy")
        })
        rules.put(JSONObject().apply {
            put("type", "field")
            put("network", "udp")
            put("port", "443")
            put("outboundTag", "block")
        })
        if (fw.customTrustedDomains.isNotEmpty()) {
            rules.put(JSONObject().apply {
                put("type", "field")
                put("domain", JSONArray(fw.customTrustedDomains))
                put("outboundTag", "direct")
            })
        }
        val allBlockedDomains = (if (settings.enableAdBlockDns) adBlockDomains else emptyList()) + fw.customBlockedDomains
        if (allBlockedDomains.isNotEmpty()) {
            rules.put(JSONObject().apply {
                put("type", "field")
                put("domain", JSONArray(allBlockedDomains))
                put("outboundTag", "block")
            })
        }
        if (fw.blockHttpPort80) {
            rules.put(JSONObject().apply {
                put("type", "field")
                put("port", "80")
                put("network", "tcp")
                put("outboundTag", "block")
            })
        }
		if (blockedPackages.isNotEmpty()) {
            rules.put(JSONObject().apply {
                put("type", "field")
                put("process", JSONArray(blockedPackages.toList()))
                put("outboundTag", "block")
            })
        }
        if (blockedIps.isNotEmpty()) {
            rules.put(JSONObject().apply {
                put("type", "field")
                put("ip", JSONArray(blockedIps.toList()))
                put("outboundTag", "block")
            })
        }
        if (vpnForcedIps.isNotEmpty()) {
            rules.put(JSONObject().apply {
                put("type", "field")
                put("ip", JSONArray(vpnForcedIps.toList()))
                put("outboundTag", "proxy")
            })
        }
        if (directBypassIps.isNotEmpty()) {
            rules.put(JSONObject().apply {
                put("type", "field")
                put("ip", JSONArray(directBypassIps.toList()))
                put("outboundTag", "direct")
            })
        }
        if (!fw.lockdownMode && settings.routingMode == VpnRoutingMode.BYPASS_LAN_DOMESTIC) {
            rules.put(JSONObject().apply {
                put("type", "field")
                put("ip", JSONArray(listOf("10.0.0.0/8", "172.16.0.0/12", "192.168.0.0/16", "127.0.0.0/8")))
                put("outboundTag", "direct")
            })
            rules.put(JSONObject().apply {
                put("type", "field")
                put("domain", JSONArray(listOf("regexp:.*\\.ru$", "regexp:.*\\.xn--p1ai$", "regexp:.*\\.su$", "regexp:.*\\.by$")))
                put("outboundTag", "direct")
            })
        }
        if (fw.blockConnectionsWithoutDomain) {
            rules.put(JSONObject().apply {
                put("type", "field")
                put("protocol", JSONArray(listOf("http", "tls", "quic")))
                put("outboundTag", "proxy")
            })
            rules.put(JSONObject().apply {
                put("type", "field")
                put("port", "0-65535")
                put("outboundTag", "block")
            })
        } else {
            rules.put(JSONObject().apply {
                put("type", "field")
                put("port", "0-65535")
                put("outboundTag", "proxy")
            })
        }
        root.put("routing", JSONObject().apply {
            put("domainStrategy", "AsIs")
            put("rules", rules)
        })

        val probeInterval = settings.observatoryLeastPingInterval.trim().ifBlank { "3m" }
        val probeUrl = SpeedAndTunnelTester.getDelayCheckUrls().firstOrNull()
            ?: "http://1.1.1.1"
        root.put("observatory", JSONObject().apply {
            put("subjectSelector", JSONArray(listOf("proxy")))
            put("probeUrl", probeUrl)
            put("probeInterval", probeInterval)
            put("enableConcurrency", settings.dnsParallelQuery)
        })

        return root.toString()
    }

    private fun buildProxyOutbound(node: VpnNode, settings: VpnEngineSettings): JSONObject {
        val uri = Uri.parse(node.rawUri)
        val outbound = JSONObject().put("tag", "proxy")
        val netType = (uri.getQueryParameter("type") ?: "tcp").lowercase()
        val sni = uri.getQueryParameter("sni") ?: node.sni
        val fp = uri.getQueryParameter("fp")?.takeIf { it.isNotBlank() } ?: "chrome"
        val targetAddr = node.resolvedIp.ifBlank { node.host }

        when {
            node.rawUri.startsWith("hysteria2://") || node.rawUri.startsWith("hy2://") -> {
                outbound.put("protocol", "hysteria")
                outbound.put("settings", JSONObject().apply {
                    put("address", targetAddr)
                    put("port", node.port)
                    put("version", 2)
                })
                val stream = JSONObject().put("network", "hysteria").put("security", "tls")
                stream.put("hysteriaSettings", JSONObject().put("version", 2).put("auth", uri.userInfo ?: ""))
                stream.put("tlsSettings", JSONObject().apply {
                    put("serverName", sni)
                    put("alpn", JSONArray(listOf("h3")))
                })
                outbound.put("streamSettings", stream)
                return outbound
            }
            node.rawUri.startsWith("ss://") -> {
                val clean = node.rawUri.removePrefix("ss://").substringBefore("#").substringBefore("?")
                val userPassRaw = if (clean.contains("@")) {
                    val part = clean.substringBefore("@")
                    if (part.contains(":")) part else {
                        val padded = part.replace('-', '+').replace('_', '/') + "=".repeat((4 - part.length % 4) % 4)
                        String(android.util.Base64.decode(padded, android.util.Base64.DEFAULT), Charsets.UTF_8)
                    }
                } else {
                    val padded = clean.replace('-', '+').replace('_', '/') + "=".repeat((4 - clean.length % 4) % 4)
                    String(android.util.Base64.decode(padded, android.util.Base64.DEFAULT), Charsets.UTF_8).substringBeforeLast("@")
                }
                val method = userPassRaw.substringBefore(":", "aes-256-gcm").trim()
                val password = userPassRaw.substringAfter(":", "").trim()
                outbound.put("protocol", "shadowsocks")
                outbound.put("settings", JSONObject().apply {
                    put("servers", JSONArray().put(JSONObject().apply {
                        put("address", targetAddr)
                        put("port", node.port)
                        put("method", method)
                        put("password", password)
                    }))
                })
                outbound.put("streamSettings", JSONObject().put("network", "tcp"))
                return outbound
            }
            node.rawUri.startsWith("vmess://") -> {
                val b64 = node.rawUri.removePrefix("vmess://").substringBefore("#").trim()
                val padded = b64 + "=".repeat((4 - b64.length % 4) % 4)
                val j = JSONObject(String(android.util.Base64.decode(padded, android.util.Base64.DEFAULT), Charsets.UTF_8))
                val vNet = j.optString("net", "tcp")
                val vTls = j.optString("tls", "")
                val vSni = j.optString("sni").ifBlank { j.optString("host").ifBlank { sni } }
                outbound.put("protocol", "vmess")
                outbound.put("settings", JSONObject().apply {
                    put("vnext", JSONArray().put(JSONObject().apply {
                        put("address", targetAddr)
                        put("port", node.port)
                        put("users", JSONArray().put(JSONObject().apply {
                            put("id", j.optString("id"))
                            put("alterId", j.optInt("aid", 0))
                            put("security", j.optString("scy", "auto"))
                        }))
                    }))
                })
                val vStream = JSONObject().put("network", vNet).put("security", if (vTls == "tls") "tls" else "none")
                if (vTls == "tls") {
                    vStream.put("tlsSettings", JSONObject().put("serverName", vSni))
                }
                if (vNet == "ws") {
                    vStream.put("wsSettings", JSONObject().apply {
                        put("path", j.optString("path", "/"))
                        put("headers", JSONObject().put("Host", j.optString("host").ifBlank { vSni }))
                    })
                }
                outbound.put("streamSettings", vStream)
                return outbound
            }
            node.rawUri.startsWith("trojan://") -> {
                outbound.put("protocol", "trojan")
                outbound.put("settings", JSONObject().apply {
                    put("servers", JSONArray().put(JSONObject().apply {
                        put("address", targetAddr)
                        put("port", node.port)
                        put("password", uri.userInfo ?: "")
                    }))
                })
            }
            else -> {
                outbound.put("protocol", "vless")
                outbound.put("settings", JSONObject().apply {
                    put("vnext", JSONArray().put(JSONObject().apply {
                        put("address", targetAddr)
                        put("port", node.port)
                        put("users", JSONArray().put(JSONObject().apply {
                            put("id", uri.userInfo ?: "")
                            put("encryption", uri.getQueryParameter("encryption") ?: "none")
                            val flow = uri.getQueryParameter("flow")
                            if (!flow.isNullOrBlank()) put("flow", flow)
                        }))
                    }))
                })
            }
        }

        val rawSec = uri.getQueryParameter("security") ?: if (node.port == 80 || node.port == 8080) "none" else "tls"
        val normalizedSecurity = if (rawSec.isBlank()) "none" else rawSec
        val alpnRaw = uri.getQueryParameter("alpn")
        val stream = JSONObject().put("network", netType).put("security", normalizedSecurity)
        if (normalizedSecurity == "reality") {
            stream.put("realitySettings", JSONObject().apply {
                put("serverName", sni)
                put("fingerprint", fp)
                put("publicKey", uri.getQueryParameter("pbk") ?: "")
                put("shortId", uri.getQueryParameter("sid") ?: "")
                put("spiderX", uri.getQueryParameter("spx") ?: "/")
            })
        } else if (normalizedSecurity == "tls") {
            stream.put("tlsSettings", JSONObject().apply {
                put("serverName", sni)
                put("fingerprint", fp)
                if (!alpnRaw.isNullOrBlank()) {
                    put("alpn", JSONArray(alpnRaw.split(",").map { it.trim() }))
                }
            })
        }
        fun cleanPath(raw: String?): String {
            val p = (raw ?: "/").substringBefore("fp=").substringBefore("security=").trim()
            return if (p.isEmpty()) "/" else if (p.startsWith("/")) p else "/$p"
        }
        when (netType) {
            "ws" -> stream.put("wsSettings", JSONObject().apply {
                put("path", cleanPath(uri.getQueryParameter("path")))
                put("headers", JSONObject().put("Host", uri.getQueryParameter("host") ?: sni))
            })
            "grpc" -> stream.put("grpcSettings", JSONObject().apply {
                put("serviceName", uri.getQueryParameter("serviceName") ?: "")
                put("multiMode", uri.getQueryParameter("mode") == "multi")
            })
            "httpupgrade" -> stream.put("httpupgradeSettings", JSONObject().apply {
                put("path", cleanPath(uri.getQueryParameter("path")))
                put("host", uri.getQueryParameter("host") ?: sni)
            })
            "xhttp", "splithttp" -> stream.put("xhttpSettings", JSONObject().apply {
                put("path", cleanPath(uri.getQueryParameter("path")))
                put("host", uri.getQueryParameter("host") ?: sni)
                put("mode", uri.getQueryParameter("mode") ?: "auto")
            })
        }
        stream.put("sockopt", JSONObject().apply {
            put("tcpFastOpen", false)
        })
        outbound.put("streamSettings", stream)
        if (settings.enableMux && !node.rawUri.contains("flow=xtls") && !node.rawUri.contains("type=xhttp")) {
            outbound.put("mux", JSONObject().put("enabled", true).put("concurrency", settings.muxConcurrency))
        } else {
            outbound.put("mux", JSONObject().put("enabled", false))
        }
        return outbound
    }
}