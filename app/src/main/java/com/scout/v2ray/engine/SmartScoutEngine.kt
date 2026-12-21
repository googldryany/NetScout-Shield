package com.scout.v2ray.engine

import android.content.Context
import android.net.Uri
import android.telephony.TelephonyManager
import android.webkit.WebView
import com.scout.v2ray.model.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.URI
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

class SmartScoutEngine(private val context: Context) {
    private val prefs = context.getSharedPreferences("scout_crawler_clean_v6", Context.MODE_PRIVATE)
    private val internalScriptFile = File(context.filesDir, "scout_script.js")
    private val internalBrainFile = File(context.filesDir, "scout_brain_memory.json")
    private val internalSourcesFile = File(context.filesDir, "scout_sources.txt")
	
    fun getActiveSourcesName(): String =
        prefs.getString("sources_label", "Источники (нативный кэш)") ?: "Источники"

    fun getSourcesText(): String {
        val uriStr = prefs.getString("external_sources_uri", null)
        if (!uriStr.isNullOrBlank()) {
            try {
                val txt = context.contentResolver.openInputStream(Uri.parse(uriStr))?.bufferedReader()?.use { it.readText() }
                if (!txt.isNullOrBlank()) {
                    internalSourcesFile.writeText(txt)
                    return txt
                }
            } catch (_: Throwable) {}
        }
        return if (internalSourcesFile.exists()) internalSourcesFile.readText() else ""
    }
    fun bindExternalSourcesUri(uri: Uri): Boolean {
        return try {
            val txt = context.contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }
            if (txt != null) {
                internalSourcesFile.writeText(txt)
                prefs.edit().putString("external_sources_uri", uri.toString()).putString("sources_label", uri.lastPathSegment ?: "scout_sources.txt").apply()
                true
            } else false
        } catch (_: Throwable) { false }
    }

    fun exportSourcesToUri(uri: Uri): Boolean {
        return try {
            context.contentResolver.openOutputStream(uri)?.bufferedWriter()?.use { it.write(getSourcesText()) }
            true
        } catch (_: Throwable) { false }
    }

    fun getManualProxy(): String = prefs.getString("manual_scanner_proxy", "") ?: ""
    fun setManualProxy(proxy: String) { prefs.edit().putString("manual_scanner_proxy", proxy.trim()).apply() }
	fun getUserCityInput(): String = prefs.getString("user_city_input", "Москва, RU") ?: "Москва, RU"
    fun setUserCityInput(cityStr: String) {
        prefs.edit().putString("user_city_input", cityStr.trim()).apply()
    }

    fun getResolvedUserCountryCode(): String {
        val raw = getUserCityInput()
        val explicitIso = Regex("""\b([A-Za-z]{2})\b""").findAll(raw).lastOrNull()?.groupValues?.get(1)?.uppercase(Locale.ROOT)
        if (!explicitIso.isNullOrBlank() && GeoWhitelist.resolveMeta(explicitIso) != null) return explicitIso
        val low = raw.lowercase()
        return when {
            low.contains("афин") || low.contains("салоник") || low.contains("грец") || low.contains("greece") -> "GR"
            low.contains("нью-йорк") || low.contains("лос-анджелес") || low.contains("сша") || low.contains("usa") -> "US"
            low.contains("берлин") || low.contains("франкфурт") || low.contains("герман") || low.contains("germany") -> "DE"
            low.contains("стамбул") || low.contains("турц") || low.contains("turkey") -> "TR"
            low.contains("алмат") || low.contains("астан") || low.contains("казах") -> "KZ"
            low.contains("минск") || low.contains("беларус") -> "BY"
            else -> detectCurrentRegionCode()
        }
    }

    private val resumeStateFile by lazy { File(context.filesDir, "resume_session_state.json") }

    fun hasUnfinishedSession(): Boolean =
        resumeStateFile.exists() && resumeStateFile.length() > 20L

    private fun saveResumeState(active: Boolean, bsOnlyMode: Boolean, targetSpeed: Float, pendingUrls: Collection<String>, pendingRepos: Collection<String>) {
        try {
            lastScanBsOnlyFlag = bsOnlyMode
            lastScanTargetSpeed = targetSpeed
            if (pendingUrls.isNotEmpty()) {
                lastPendingUrlsSnapshot.clear()
                lastPendingUrlsSnapshot.addAll(pendingUrls.take(800))
            }
            if (pendingRepos.isNotEmpty()) {
                lastPendingReposSnapshot.clear()
                lastPendingReposSnapshot.addAll(pendingRepos.take(400))
            }
            saveLongTermBsVaultToExternalUri()
            if (!active) {
                if (resumeStateFile.exists()) resumeStateFile.delete()
                return
            }
            val obj = JSONObject().apply {
                put("active", true)
                put("bsOnlyMode", bsOnlyMode)
                put("targetSpeed", targetSpeed.toDouble())
                put("pendingUrls", JSONArray(lastPendingUrlsSnapshot.take(800)))
                put("pendingRepos", JSONArray(lastPendingReposSnapshot.take(400)))
            }
            resumeStateFile.writeText(obj.toString())
        } catch (_: Throwable) {}
    }

    fun tryAutoResumeIfInterrupted(scope: CoroutineScope) {
        if (_isScanning.value || !resumeStateFile.exists()) return
        try {
            val obj = JSONObject(resumeStateFile.readText())
            if (obj.optBoolean("active", false)) {
                val bsOnly = obj.optBoolean("bsOnlyMode", false)
                val speed = obj.optDouble("targetSpeed", 95.0).toFloat()
                val pUrls = obj.optJSONArray("pendingUrls")
                if (pUrls != null) {
                    for (i in 0 until pUrls.length()) unexploredLeadsPool.add(pUrls.optString(i))
                }
                val pRepos = obj.optJSONArray("pendingRepos")
                if (pRepos != null) {
                    for (i in 0 until pRepos.length()) learnedReposPool.add(pRepos.optString(i))
                }
                NetworkResolver.log("🔄 Авто-продолжение сканирования с места предыдущей остановки...")
                startScan(speed, scope, bsOnlyMode = bsOnly)
            }
        } catch (_: Throwable) {}
    }

    fun getActiveBrainName(): String =
        prefs.getString("brain_label", "Память разума (локальная)") ?: "Память разума"

    fun getBrainJsonText(): String {
        val uriStr = prefs.getString("external_brain_uri", null)
        if (!uriStr.isNullOrBlank()) {
            try {
                val txt = context.contentResolver.openInputStream(Uri.parse(uriStr))?.bufferedReader()?.use { it.readText() }
                if (!txt.isNullOrBlank()) {
                    internalBrainFile.writeText(txt)
                    return txt
                }
            } catch (_: Throwable) {}
        }
        return if (internalBrainFile.exists()) internalBrainFile.readText() else defaultBrainTemplate()
    }

    fun bindExternalBrainUri(uri: Uri): Boolean {
        return try {
            val txt = context.contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }
            if (!txt.isNullOrBlank() && txt.trim().startsWith("{")) {
                internalBrainFile.writeText(txt)
                prefs.edit().putString("external_brain_uri", uri.toString()).putString("brain_label", uri.lastPathSegment ?: "scout_brain_memory.json").apply()
                true
            } else false
        } catch (_: Throwable) { false }
    }

    fun exportBrainToUri(uri: Uri): Boolean {
        return try {
            context.contentResolver.openOutputStream(uri)?.bufferedWriter()?.use { it.write(getBrainJsonText()) }
            true
        } catch (_: Throwable) { false }
    }
    private val learnedReposPool = ConcurrentHashMap.newKeySet<String>()
    private val exhaustedDomains = ConcurrentHashMap.newKeySet<String>()
    private val learnedJunkElementRules = ConcurrentHashMap.newKeySet<String>() // формат: "host|elementSignature"
    private val junkElementStrikes = ConcurrentHashMap<String, AtomicInteger>()

    private fun isLearnedJunkElementForHost(host: String, elemSignature: String): Boolean {
        if (host.isBlank() || elemSignature.isBlank() || elemSignature == "RAW_TEXT_URL" || elemSignature == "SEED_URL") return false
        val cleanHost = host.lowercase().removePrefix("www.")
        val cleanSig = elemSignature.trim()
        return learnedJunkElementRules.contains("$cleanHost|$cleanSig") ||
            learnedJunkElementRules.contains("*|$cleanSig")
    }

    private fun recordElementOutcomeForHost(host: String, elemSignature: String, yieldedServers: Int, yieldedLinks: Int) {
        if (host.isBlank() || elemSignature.isBlank() || elemSignature == "RAW_TEXT_URL" || elemSignature == "SEED_URL") return
        val cleanHost = host.lowercase().removePrefix("www.")
        val cleanSig = elemSignature.trim()
        val ruleKey = "$cleanHost|$cleanSig"

        if (yieldedServers > 0 || yieldedLinks > 0) {
            junkElementStrikes.remove(ruleKey)
            learnedJunkElementRules.remove(ruleKey)
        } else {
            val strikes = junkElementStrikes.computeIfAbsent(ruleKey) { AtomicInteger(0) }.incrementAndGet()
            if (strikes >= 2 && learnedJunkElementRules.add(ruleKey)) {
                NetworkResolver.log("🧬 [Самообучение парсера] Элемент «$cleanSig» на $cleanHost признан мусорным и вшит в опыт")
            }
        }
    }

    private fun syncSelfEvolvingScriptWithLearnedExperience() {
        try {
            val currentScript = getScriptText()
            if (currentScript.isBlank()) return
            val junkJson = JSONArray(learnedJunkElementRules.take(500)).toString()
            val kwJson = JSONArray(learnedKeywordsPool.take(60)).toString()
            val markerStart = "// === AUTO-EVOLVED EXPERIENCE START ==="
            val markerEnd = "// === AUTO-EVOLVED EXPERIENCE END ==="

            val evolvedBlock = """
                $markerStart
                var LEARNED_JUNK_ELEMENTS = $junkJson;
                var LEARNED_KEYWORDS = $kwJson;
                $markerEnd
            """.trimIndent()

            val updatedScript = if (currentScript.contains(markerStart) && currentScript.contains(markerEnd)) {
                val before = currentScript.substringBefore(markerStart)
                val after = currentScript.substringAfter(markerEnd)
                before + evolvedBlock + after
            } else {
                "$evolvedBlock\n\n$currentScript"
            }

            internalScriptFile.writeText(updatedScript)
            val extScriptUri = prefs.getString("external_script_uri", null)
            if (!extScriptUri.isNullOrBlank()) {
                context.contentResolver.openOutputStream(Uri.parse(extScriptUri), "wt")?.bufferedWriter()?.use {
                    it.write(updatedScript)
                }
            }
        } catch (_: Throwable) {}
    }

    private fun defaultBrainTemplate(): String = JSONObject().apply {
        put("version", 1)
        put("goldFileSources", JSONObject())
        put("learnedRepos", JSONArray())
        put("visitedUrls", JSONArray())
        put("unexploredLeads", JSONArray())
        put("exhaustedDomains", JSONArray())
        put("learnedJunkElements", JSONArray())
        put("learnedKeywords", JSONArray(listOf("vless", "reality", "white-cidr", "white-sni", "hysteria2", "bypass")))
    }.toString(2)

    private fun loadBrainIntoMemory(): List<String> {
        val goldPriorityUrls = mutableListOf<Pair<String, Int>>()
        try {
            val root = JSONObject(getBrainJsonText())
            val goldObj = root.optJSONObject("goldFileSources")
            if (goldObj != null) {
                val keys = goldObj.keys()
                while (keys.hasNext()) {
                    val u = keys.next()
                    val itemObj = goldObj.optJSONObject(u)
                    val yieldCount = (itemObj?.optInt("aliveYield", 1) ?: 1).coerceAtLeast(0)
                    val bsCount = (itemObj?.optInt("bsYield", 0) ?: 0).coerceAtLeast(0)
                    val deadCount = (itemObj?.optInt("deadChecks", 0) ?: 0).coerceAtLeast(0)
                    val avgPing = itemObj?.optLong("avgPingMs", 0L) ?: 0L
                    val avgLong = itemObj?.optInt("avgLongevityHours", 6) ?: 6
                    val avgLoad = itemObj?.optInt("avgLoadPercent", 45) ?: 45
                    val nextCheck = itemObj?.optLong("nextCheckAtMs", 0L) ?: 0L
                    val isEnabled = itemObj?.optBoolean("enabled", true) ?: true

                    if (yieldCount > 0) goldYieldByUrl[u] = AtomicInteger(yieldCount)
                    if (bsCount > 0) goldBsYieldByUrl[u] = AtomicInteger(bsCount)
                    if (deadCount > 0) sourceFailCountByUrl[u] = AtomicInteger(deadCount)
                    if (avgPing > 0L) sourceAvgPingByUrl[u] = avgPing
                    if (nextCheck > 0L) sourceNextCheckAt[u] = nextCheck
                    goldLongevitySum[u] = AtomicInteger(avgLong * yieldCount.coerceAtLeast(1))
                    goldLoadSum[u] = AtomicInteger(avgLoad * yieldCount.coerceAtLeast(1))
                    if (!isEnabled) disabledSourcesSet.add(u) else disabledSourcesSet.remove(u)

                    if (isEnabled && nextCheck <= System.currentTimeMillis()) {
                        val score = (yieldCount * 5) + (bsCount * 15) + (avgLong * 10) - avgLoad - (deadCount * 12)
                        goldPriorityUrls.add(Pair(u, score))
                    }
                }
            }
            val reposArr = root.optJSONArray("learnedRepos")
            if (reposArr != null) {
                for (i in 0 until reposArr.length()) {
                    val r = reposArr.optString(i).trim()
                    if (r.contains("/")) learnedReposPool.add(r)
                }
            }
            val visArr = root.optJSONArray("visitedUrls")
            if (visArr != null) {
                for (i in 0 until visArr.length()) brainVisitedMemory.add(visArr.optString(i))
            }
            val leadsArr = root.optJSONArray("unexploredLeads")
            if (leadsArr != null) {
                for (i in 0 until leadsArr.length()) unexploredLeadsPool.add(leadsArr.optString(i))
            }
            val exhArr = root.optJSONArray("exhaustedDomains")
            if (exhArr != null) {
                for (i in 0 until exhArr.length()) {
                    val d = exhArr.optString(i).trim().lowercase()
                    if (d.isNotBlank()) exhaustedDomains.add(d)
                }
            }
            val junkArr = root.optJSONArray("learnedJunkElements")
            if (junkArr != null) {
                for (i in 0 until junkArr.length()) {
                    val jRule = junkArr.optString(i).trim()
                    if (jRule.contains("|")) learnedJunkElementRules.add(jRule)
                }
            }
            val kwArr = root.optJSONArray("learnedKeywords")
            if (kwArr != null) {
                for (i in 0 until kwArr.length()) {
                    val kw = kwArr.optString(i).trim()
                    if (kw.isNotBlank()) learnedKeywordsPool.add(kw)
                }
            }
        } catch (_: Exception) {}
        if (learnedKeywordsPool.isEmpty()) {
            learnedKeywordsPool.addAll(listOf("vless", "reality", "white-cidr", "white-sni", "hysteria2", "bypass"))
        }
        publishSourceExperience()
        return goldPriorityUrls.sortedByDescending { it.second }.map { it.first }
    }

    private fun saveLearnedBrainState() {
        try {
            val root = JSONObject()
            root.put("version", 1)
            root.put("updatedAt", System.currentTimeMillis())

            val goldObj = JSONObject()
            val allKnownSources = (goldYieldByUrl.keys + disabledSourcesSet + sourceNextCheckAt.keys).distinct()
            allKnownSources
                .sortedByDescending { (goldYieldByUrl[it]?.get() ?: 0) + (goldBsYieldByUrl[it]?.get() ?: 0) * 3 }
                .take(1500)
                .forEach { url ->
                    val cnt = goldYieldByUrl[url]?.get() ?: 0
                    val bsCnt = goldBsYieldByUrl[url]?.get() ?: 0
                    val fails = sourceFailCountByUrl[url]?.get() ?: 0
                    val avgPing = sourceAvgPingByUrl[url] ?: 0L
                    val nextTs = sourceNextCheckAt[url] ?: 0L
                    val denom = cnt.coerceAtLeast(1)
                    val avgLong = ((goldLongevitySum[url]?.get() ?: (denom * 6)) / denom).coerceIn(1, 72)
                    val avgLoad = ((goldLoadSum[url]?.get() ?: (denom * 45)) / denom).coerceIn(5, 99)
                    goldObj.put(url, JSONObject().apply {
                        put("aliveYield", cnt)
                        put("bsYield", bsCnt)
                        put("deadChecks", fails)
                        put("avgPingMs", avgPing)
                        put("avgLongevityHours", avgLong)
                        put("avgLoadPercent", avgLoad)
                        put("nextCheckAtMs", nextTs)
                        put("enabled", !disabledSourcesSet.contains(url))
                    })
                }
            root.put("goldFileSources", goldObj)
            root.put("learnedRepos", JSONArray(learnedReposPool.take(400)))

            val emptyVisited = brainVisitedMemory.filter { !goldYieldByUrl.containsKey(it) }.takeLast(3000)
            root.put("visitedUrls", JSONArray(emptyVisited))

            val remainingLeads = unexploredLeadsPool.filter { !brainVisitedMemory.contains(it) }.take(1000)
            root.put("unexploredLeads", JSONArray(remainingLeads))
            root.put("exhaustedDomains", JSONArray(exhaustedDomains.take(1000)))
            root.put("learnedJunkElements", JSONArray(learnedJunkElementRules.take(500)))
            root.put("learnedKeywords", JSONArray(learnedKeywordsPool.take(40)))

            val finalJson = root.toString(2)
            internalBrainFile.writeText(finalJson)

            val extUri = prefs.getString("external_brain_uri", null)
            if (!extUri.isNullOrBlank()) {
                context.contentResolver.openOutputStream(Uri.parse(extUri), "wt")?.bufferedWriter()?.use {
                    it.write(finalJson)
                }
            }
            syncSelfEvolvingScriptWithLearnedExperience()
            saveLongTermBsVaultToExternalUri()
            publishSourceExperience()
        } catch (_: Throwable) {}
    }

    private val _currentlyScanningUrls = MutableStateFlow<List<String>>(emptyList())
    val currentlyScanningUrls: StateFlow<List<String>> = _currentlyScanningUrls

    private val _aiHints = MutableStateFlow<List<AiScoutHint>>(emptyList())
    val aiHints: StateFlow<List<AiScoutHint>> = _aiHints

    private val skippedInCurrentSession = ConcurrentHashMap.newKeySet<String>()
    private val activeWorkerUrls = ConcurrentHashMap<String, Long>()
    private val goldBsYieldByUrl = ConcurrentHashMap<String, AtomicInteger>()
    private val sourceFailCountByUrl = ConcurrentHashMap<String, AtomicInteger>()
    private val sourceAvgPingByUrl = ConcurrentHashMap<String, Long>()
    private val sourceNextCheckAt = ConcurrentHashMap<String, Long>()
    private val deferredVpnOnlyLeads = ConcurrentHashMap.newKeySet<String>()

    fun skipActiveSourceNow(url: String) {
        skippedInCurrentSession.add(url)
        activeWorkerUrls.remove(url)
        _currentlyScanningUrls.value = activeWorkerUrls.keys.toList()
        NetworkResolver.log("⏭️ [Ручной пропуск] Источник пропущен: ${url.substringAfter("://").take(45)}")
    }

    fun boostPriorityLead(url: String) {
        val clean = NetworkResolver.normalizeToDirectRawUrl(url).trim()
        if (!clean.startsWith("http")) return
        disabledSourcesSet.remove(clean)
        skippedInCurrentSession.remove(clean)
        sourceNextCheckAt[clean] = 0L
        unexploredLeadsPool.add(clean)
        goldYieldByUrl.putIfAbsent(clean, AtomicInteger(0))
        publishSourceExperience()
        saveLearnedBrainState()
        NetworkResolver.log("🎯 [ИИ-Приоритет] Источник добавлен и поднят в начало очереди: ${clean.substringAfter("://").take(45)}")
    }

    private fun rebuildAiScoutAdvisorHints(
        skippedRulesCount: Int = 0,
        usefulSec: Double = 0.0,
        wasteSec: Double = 0.0
    ) {
        val hints = mutableListOf<AiScoutHint>()
        val now = System.currentTimeMillis()

        if (wasteSec > usefulSec * 1.4 && wasteSec > 5.0) {
            hints.add(
                AiScoutHint(
                    severity = "WARN",
                    title = "Много холостых страниц (${String.format("%.0f", wasteSec)}с впустую)",
                    detail = "Снимите галочки с источников со статусом «Отдых» или включите «Только БС»."
                )
            )
        }
        if (skippedRulesCount > 0) {
            hints.add(
                AiScoutHint(
                    severity = "TIP",
                    title = "ИИ-фильтр мгновенно отсёк $skippedRulesCount мусорных ссылок",
                    detail = "Отброшены скрипты, картинки, ветки issues/pull и нерелевантные сайты без сетевых запросов."
                )
            )
        }
        if (deferredVpnOnlyLeads.isNotEmpty() && !ScoutVpnService.isVpnRunning.value) {
            hints.add(
                AiScoutHint(
                    severity = "WARN",
                    title = "Отложено ${deferredVpnOnlyLeads.size} наводок (требуют VPN)",
                    detail = "Найдены внешние каналы/пастбины с ключами, заблокированные провайдером. Запустите VPN — проходчик сам их добьёт."
                )
            )
        }
        val topLead = unexploredLeadsPool
            .filter { !brainVisitedMemory.contains(it) && !disabledSourcesSet.contains(it) && (sourceNextCheckAt[it] ?: 0L) <= now }
            .maxByOrNull { scoreLinkByContext(it, it) }

        if (topLead != null) {
            hints.add(
                AiScoutHint(
                    severity = "GOLD",
                    title = "Непроверенная перспективная наводка",
                    detail = "ИИ обнаружил страницу ${topLead.substringAfter("://").take(50)}, похожую на раздачу серверов.",
                    suggestedActionUrl = topLead
                )
            )
        }
        val restingCount = sourceNextCheckAt.count { it.value > now }
        if (restingCount > 0) {
            hints.add(
                AiScoutHint(
                    severity = "TIP",
                    title = "На умном отдыхе: $restingCount источников",
                    detail = "Пустые сегодня репозитории автоматически отложены на 24–72 часа."
                )
            )
        }
        _aiHints.value = hints
    }

    private fun extractDirectoryRootUrl(url: String): String {
        return try {
            val clean = NetworkResolver.normalizeToDirectRawUrl(url).trim()
            val u = URI(clean)
            val path = u.path ?: ""
            val dirPath = if (path.contains("/") && !path.endsWith("/")) {
                path.substringBeforeLast("/") + "/"
            } else {
                path.ifEmpty { "/" }
            }
            "${u.scheme}://${u.host}$dirPath"
        } catch (_: Throwable) {
            url.substringBeforeLast("/", url)
        }
    }

    private fun publishSourceExperience() {
        val now = System.currentTimeMillis()
        // В базу и на экран выводим ТОЛЬКО подтверждённые источники (или их директории), которые реально дали живые серверы
        val confirmedUrls = goldYieldByUrl.entries
            .filter { it.value.get() > 0 || disabledSourcesSet.contains(it.key) }
            .map { it.key }
            .distinct()

        val list = confirmedUrls.map { u ->
            val cnt = goldYieldByUrl[u]?.get() ?: 0
            val bsCnt = goldBsYieldByUrl[u]?.get() ?: 0
            val fails = sourceFailCountByUrl[u]?.get() ?: 0
            val denom = cnt.coerceAtLeast(1)
            val avgLong = if (cnt > 0) (goldLongevitySum[u]?.get() ?: (denom * 6)) / denom else 6
            val avgLoad = if (cnt > 0) (goldLoadSum[u]?.get() ?: (denom * 45)) / denom else 50
            val avgPing = sourceAvgPingByUrl[u] ?: 0L
            val nextTs = sourceNextCheckAt[u] ?: 0L
            val isExt = !u.contains("github.com") && !u.contains("githubusercontent.com")
            val isEnabled = !disabledSourcesSet.contains(u)

            val yieldScore = ((cnt * 4) + (bsCnt * 12) + (avgLong * 2) - (fails * 10)).coerceIn(0, 100)
            val aiStatus = when {
                !isEnabled -> "Отключён галочкой"
                nextTs > now -> "Отдых (до завтра)"
                bsCnt > 0 -> "🔥 Золотой БС-источник"
                cnt >= 5 -> "🟢 Высокий выход"
                cnt > 0 -> "🟡 Рабочий источник"
                isExt -> "🧭 Внешняя ИИ-наводка"
                else -> "⏳ В очереди разведки"
            }

            SourceExperienceItem(
                url = u,
                aliveYield = cnt,
                bsYield = bsCnt,
                deadChecks = fails,
                avgPingMs = avgPing,
                avgLongevityHours = avgLong.coerceIn(1, 72),
                avgLoadPercent = avgLoad.coerceIn(5, 99),
                yieldScore = yieldScore,
                nextCheckAtMs = nextTs,
                isExternalLead = isExt,
                aiStatusLabel = aiStatus,
                enabled = isEnabled
            )
        }.sortedWith(
            compareBy(
                { !it.enabled },
                { it.nextCheckAtMs > now },
                { -it.yieldScore },
                { -it.aliveYield }
            )
        )
        _sourceExperience.value = list
        rebuildAiScoutAdvisorHints()
    }
	
	data class CrawledPageEntry(
        val url: String,
        val nodesFound: Int,
        val status: String,
        val timestamp: String
    )

    private val _crawledHistory = MutableStateFlow<List<CrawledPageEntry>>(emptyList())
    val crawledHistory: StateFlow<List<CrawledPageEntry>> = _crawledHistory
    private val crawledHistoryMap = ConcurrentHashMap<String, CrawledPageEntry>()

    private fun recordCrawledPage(url: String, nodesFound: Int, status: String) {
        val time = java.text.SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(java.util.Date())
        crawledHistoryMap[url] = CrawledPageEntry(url, nodesFound, status, time)
        _crawledHistory.value = crawledHistoryMap.values
            .sortedWith(compareBy({ -it.nodesFound }, { it.url }))
            .take(500)
    }
	
    private val goldYieldByUrl = ConcurrentHashMap<String, AtomicInteger>()
    private val goldLongevitySum = ConcurrentHashMap<String, AtomicInteger>()
    private val goldLoadSum = ConcurrentHashMap<String, AtomicInteger>()
    private val disabledSourcesSet = ConcurrentHashMap.newKeySet<String>()

    private val _sourceExperience = MutableStateFlow<List<SourceExperienceItem>>(emptyList())
    val sourceExperience: StateFlow<List<SourceExperienceItem>> = _sourceExperience

    fun toggleSourceEnabled(url: String, isEnabled: Boolean) {
        if (isEnabled) disabledSourcesSet.remove(url) else disabledSourcesSet.add(url)
        publishSourceExperience()
        saveLearnedBrainState()
    }

    private val brainVisitedMemory = ConcurrentHashMap.newKeySet<String>()
    private val unexploredLeadsPool = ConcurrentHashMap.newKeySet<String>()
    private val learnedKeywordsPool = ConcurrentHashMap.newKeySet<String>()

    private val _buckets = MutableStateFlow<List<CountryBucket>>(emptyList())
    val buckets: StateFlow<List<CountryBucket>> = _buckets

    private val _analytics = MutableStateFlow(ScoutAnalyticsSummary())
    val analytics: StateFlow<ScoutAnalyticsSummary> = _analytics

    private val _statusText = MutableStateFlow("Готов (Подключите внешний файл scout_script.js)")
    val statusText: StateFlow<String> = _statusText

    private val _isScanning = MutableStateFlow(false)
    val isScanning: StateFlow<Boolean> = _isScanning

    private var activeScanJob: Job? = null
    private val fullFoundStorage = ConcurrentHashMap<String, VpnNode>()
    private val bucketTotalCounts = ConcurrentHashMap<String, java.util.concurrent.atomic.AtomicLong>()
    private val mappedDomains = ConcurrentHashMap.newKeySet<String>()
    private val diskExportDir by lazy { File(context.filesDir, "buckets_stream").apply { mkdirs() } }
    private val diskWriters = ConcurrentHashMap<String, java.io.BufferedWriter>()
    private val diskWriteLock = Any()

    init {
        NetworkResolver.initContext(context)
        SpeedAndTunnelTester.ensureXrayCoreInitialized(context)
        loadBrainIntoMemory()
        loadOfflineGoldVault()
        loadDormantGraveyard()
        startRealtimeReanimatorLoop()
        CoroutineScope(Dispatchers.IO).launch {
            try { loadRuntimeConfig(getScriptText(), getResolvedUserCountryCode()) } catch (_: Throwable) {}
        }
        if (fullFoundStorage.isEmpty() && ScoutVpnService.activeNode.value == null) {
            _statusText.value = "База пуста • Вставьте ключ из буфера, загрузите файл или нажмите Поиск"
        }
    }
    val defaultScriptTemplate = """
var CONFIG = {
    workers: 45, maxCrawlDepth: 3, maxReposToScan: 120, maxFilesPerRepo: 50, maxQueue: 250000,
    delayCheckUrls: [], healthCheckUrl: "", repoWebBaseUrl: "", repoTreeApiTemplates: [], repoFileCdnTemplates: [],
    bsSniKeywords: ["yandex", "vk.com", "mail.ru", "gosuslugi", "sber", "ozon", "wildberries", "mts.ru", "megafon", "beeline", "tele2", "rt.ru", "timeweb", "selectel", "ddos-guard"],
    whitePrefixesByCountry: { "RU": ["188.225.", "5.35.", "85.193.", "176.57.", "91.210.", "72.56.", "147.45.", "109.73.", "94.241.", "82.146.", "212.233.", "51.250.", "84.201.", "158.160.", "130.193.", "62.84.", "213.180.", "77.88.", "5.255.", "93.158.", "178.154.", "95.163.", "213.219.", "89.208.", "185.169.", "185.86.", "90.156.", "128.140.", "195.211.", "185.16.", "79.137.", "188.93.", "92.53.", "185.104.", "178.208.", "81.177.", "45.133.", "87.228.", "176.114.", "37.48.", "217.26.", "84.38.", "185.178.", "91.215.", "95.129.", "185.215.", "193.32.", "77.220.", "186.2.", "37.230.", "185.157.", "85.208.", "168.113.", "176.123.", "94.139.", "46.17.", "194.87.", "195.133.", "185.22.", "45.141.", "91.107."] },
    whiteIspsByCountry: { "RU": ["timeweb", "vk", "mail.ru", "yandex", "selectel", "ddos-guard", "cloud technologies", "cloud.ru", "edgecenter", "qrator", "miran", "beget", "firstvds", "reg.ru", "g-core", "rostelecom", "mts", "megafon", "beeline"] },
    blockedExitCountries: ["CN", "IR", "KP", "TM", "BY"],
    seedUrls: [], seedRepos: []
};
function getScoutConfig() {
    var urls = [];
    var repos = [];
    var rawList = (typeof MANUAL_WEB_SOURCES !== "undefined" && Array.isArray(MANUAL_WEB_SOURCES)) ? MANUAL_WEB_SOURCES : [];
    for (var i = 0; i < rawList.length; i++) {
        var item = (rawList[i] || "").trim();
        if (!item) continue;
        if (item.indexOf("://") === -1 && item.indexOf("/") !== -1) repos.push(item); else urls.push(item);
    }
    CONFIG.seedUrls = urls;
    CONFIG.seedRepos = repos;
    return JSON.stringify(CONFIG);
}
    """.trimIndent()

    private class FastBitDeduplicator {
        private val bits = java.util.concurrent.atomic.AtomicLongArray(524_288)
        fun checkAndAdd(key: String): Boolean {
            val h1 = key.hashCode()
            val h2 = (h1 * 0x5bd1e995) xor (h1 ushr 15)
            val idx1 = (h1 and 0x1FFFFFF) ushr 6
            val mask1 = 1L shl (h1 and 63)
            val idx2 = (h2 and 0x1FFFFFF) ushr 6
            val mask2 = 1L shl (h2 and 63)

            val old1 = bits.getAndUpdate(idx1) { it or mask1 }
            val old2 = bits.getAndUpdate(idx2) { it or mask2 }
            return (old1 and mask1) == 0L || (old2 and mask2) == 0L
        }
    }
    fun getDiskBucketFile(countryCode: String, category: AccessCategory = AccessCategory.ALL): File {
        val suffix = if (category == AccessCategory.ALL) "" else "_${category.code}"
        return File(diskExportDir, "bucket_${countryCode}${suffix}.txt")
    }

    private fun writeLineBuffered(fileKey: String, file: File, line: String) {
        val writer = diskWriters.computeIfAbsent(fileKey) {
            java.io.BufferedWriter(java.io.FileWriter(file, true), 65536)
        }
        writer.write(line)
        writer.newLine()
    }

    private fun flushAndCloseDiskWriters() {
        synchronized(diskWriteLock) {
            diskWriters.values.forEach {
                try { it.flush(); it.close() } catch (_: Throwable) {}
            }
            diskWriters.clear()
        }
    }

    private fun appendNodeToDisk(bucketKey: String, node: VpnNode) {
        bucketTotalCounts.computeIfAbsent(bucketKey) { java.util.concurrent.atomic.AtomicLong(0L) }.incrementAndGet()
        synchronized(diskWriteLock) {
            try {
                writeLineBuffered("${bucketKey}_ALL", getDiskBucketFile(bucketKey, AccessCategory.ALL), node.rawUri)
                if (node.supportsYoutube) writeLineBuffered("${bucketKey}_YT", getDiskBucketFile(bucketKey, AccessCategory.YOUTUBE_4K), node.rawUri)
                if (node.supportsTelegram) writeLineBuffered("${bucketKey}_TG", getDiskBucketFile(bucketKey, AccessCategory.TELEGRAM_FAST), node.rawUri)
                if (node.supportsStrictBlocks) writeLineBuffered("${bucketKey}_STRICT", getDiskBucketFile(bucketKey, AccessCategory.STRICT_ANTI_VPN), node.rawUri)
            } catch (_: Throwable) {}
        }
    }

    fun getNodesForBucketAndCategory(countryCode: String, category: AccessCategory = AccessCategory.ALL): List<VpnNode> {
        val all = fullFoundStorage.values.toList()
        val baseList = when (countryCode) {
            "BS_REAL" -> all.filter { it.isBypassBs }.sortedWith(compareBy({ it.isFallbackOnly }, { it.pingMs }))
            "SHORT_LIVED" -> all.filter { !it.isBypassBs && !it.isFallbackOnly && it.longevityHours < 6 }.sortedBy { it.pingMs }
            "SLOW_RESERVE" -> all.filter { !it.isBypassBs && it.isFallbackOnly }.sortedBy { it.pingMs }
            else -> all.filter { !it.isBypassBs && !it.isFallbackOnly && it.longevityHours >= 6 && it.countryCode == countryCode }.sortedBy { it.pingMs }
        }
        return when (category) {
            AccessCategory.ALL -> baseList
            AccessCategory.YOUTUBE_4K -> baseList.filter { it.supportsYoutube }
            AccessCategory.TELEGRAM_FAST -> baseList.filter { it.supportsTelegram }
            AccessCategory.STRICT_ANTI_VPN -> baseList.filter { it.supportsStrictBlocks }
        }
    }

    suspend fun refreshAndRankLiveCategory(bucketCode: String): List<VpnNode> = coroutineScope {
        val candidates = getNodesForBucketAndCategory(bucketCode, AccessCategory.ALL).take(25)
        if (candidates.isEmpty()) return@coroutineScope emptyList()

        val aliveUpdated = candidates.map { node ->
            async {
                val freshPing = SpeedAndTunnelTester.quickProbeLiveDelay(node)
                val key = "${node.resolvedIp}:${node.port}"
                val updated = if (freshPing != null && freshPing > 3L) {
                    node.copy(pingMs = freshPing)
                } else {
                    node.copy(pingMs = -1L)
                }
                fullFoundStorage[key] = updated
                updated
            }
        }.awaitAll().sortedWith(compareBy({ it.pingMs <= 0L }, { it.pingMs }))

        if (!_isScanning.value && fullFoundStorage.isNotEmpty()) {
            updateBucketsAndAnalytics(fullFoundStorage.values.toList(), false)
        }
        aliveUpdated
    }

    suspend fun importManualNodesFromText(
        rawText: String,
        sourceLabel: String = "Буфер обмена",
        autoSelectFirstAlive: Boolean = true
    ): Int = withContext(Dispatchers.IO) {
        val candidates = SpeedAndTunnelTester.extractCandidatesFromText(rawText, sourceLabel)
        if (candidates.isEmpty()) {
            _statusText.value = "⚠️ В [$sourceLabel] не найдено валидных ключей"
            NetworkResolver.log("⚠️ Импорт ($sourceLabel): ключи не найдены")
            return@withContext 0
        }

        _statusText.value = "⏳ Проверка ${candidates.size} ключей из [$sourceLabel]..."
        NetworkResolver.log("📥 Импорт из [$sourceLabel]: найдено ${candidates.size} ключей, запуск теста задержки...")

        val seenIps = ConcurrentHashMap.newKeySet<String>()
        val regionCode = getResolvedUserCountryCode()
        val cfg = loadRuntimeConfig(getScriptText(), regionCode)
        val cityOps = fetchCityTowersAndOperators(getUserCityInput(), regionCode)

        val importedNodes = candidates.map { cand ->
            async {
                val tested = SpeedAndTunnelTester.testNodePerformance(cand, 10f, false, seenIps) { input ->
                    val evaluated = evaluateNodeRules(input, cfg, regionCode, cityOps, bsOnlyMode = false)
                    evaluated.copy(accept = true)
                }
                if (tested != null) {
                    tested
                } else {
                    // При ручной вставке НЕ отбрасываем сервер даже с -1 мс — добавляем как есть для прямого теста в VPN
                    val fallbackIp = try {
                        NetworkResolver.getPhysicalNonVpnNetwork()?.getAllByName(cand.host)?.firstOrNull()?.hostAddress
                    } catch (_: Throwable) { null } ?: cand.host
                    val isBs = cfg.bsSniKeywords.any { cand.sni.lowercase().contains(it) }
                    VpnNode(
                        id = java.util.UUID.randomUUID().toString(),
                        rawUri = cand.rawUri,
                        protocol = cand.protocol,
                        host = cand.host,
                        resolvedIp = fallbackIp,
                        port = cand.port,
                        sni = cand.sni,
                        countryCode = if (isBs) "RU" else "UN",
                        countryName = if (isBs) "Ручной БС-узел" else "Ручной импорт",
                        flag = if (isBs) "🛡️" else "📥",
                        ispName = "Manual Import",
                        pingMs = -1L,
                        jitterMs = 0L,
                        loadPercent = 50,
                        estimatedMbps = 50f,
                        longevityHours = 12,
                        isAiReady = true,
                        isBypassBs = isBs,
                        isBlackoutVerified = false,
                        isFallbackOnly = false
                    )
                }
            }
        }.awaitAll().sortedWith(compareBy({ it.pingMs <= 0L }, { it.pingMs }))

        val aliveCount = importedNodes.count { it.pingMs > 0L }
        if (importedNodes.isNotEmpty()) {
            importedNodes.forEach { node ->
                val key = "${node.resolvedIp}:${node.port}"
                fullFoundStorage[key] = node
                val bKey = when {
                    node.isBypassBs -> "BS_REAL"
                    node.isFallbackOnly -> "SLOW_RESERVE"
                    node.longevityHours < 6 -> "SHORT_LIVED"
                    else -> node.countryCode
                }
                appendNodeToDisk(bKey, node)
            }
            flushAndCloseDiskWriters()
            saveOfflineGoldVault()
            updateBucketsAndAnalytics(fullFoundStorage.values.toList(), false)

            if (autoSelectFirstAlive) {
                ScoutVpnService.selectNodeForInstantConnect(context, importedNodes.first())
            }
            _statusText.value = "📥 Импорт [$sourceLabel]: добавлено ${importedNodes.size} (живых: $aliveCount)"
            NetworkResolver.log("📥 Импорт [$sourceLabel]: добавлено ${importedNodes.size} серверов (живых сразу: $aliveCount)")
        }
        importedNodes.size
    }

    suspend fun importManualNodesFromUri(uri: Uri): Int = withContext(Dispatchers.IO) {
        val text = try {
            context.contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }
        } catch (_: Throwable) { null } ?: return@withContext 0
        importManualNodesFromText(text, uri.lastPathSegment ?: "Файл подписок")
    }

    fun stopScan() {
        activeScanJob?.cancel()
        activeScanJob = null
        _isScanning.value = false
        flushAndCloseDiskWriters()
        lastPendingUrlsSnapshot.clear()
        lastPendingUrlsSnapshot.addAll(unexploredLeadsPool.filter { !brainVisitedMemory.contains(it) }.take(800))
        lastPendingReposSnapshot.clear()
        lastPendingReposSnapshot.addAll(learnedReposPool.take(400))
        saveLearnedBrainState()
        saveLongTermBsVaultToExternalUri()
        if (resumeStateFile.exists()) resumeStateFile.delete()
        val bsTotal = bucketTotalCounts["BS_REAL"]?.get() ?: 0L
        val aliveTotal = bucketTotalCounts.values.sumOf { it.get() }
        _statusText.value = "⏹ Остановлено! Живых БС: $bsTotal | Всего живых: $aliveTotal"
        NetworkResolver.log("⏹ Поиск остановлен. В памяти разума: ${goldYieldByUrl.size} золотых источников.")
        NetworkResolver.flushLogs()
    }

    fun detectCurrentRegionCode(): String {
        return try {
            val tm = context.getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager
            val netIso = tm?.networkCountryIso?.uppercase(Locale.ROOT)?.trim()
            val simIso = tm?.simCountryIso?.uppercase(Locale.ROOT)?.trim()
            when {
                !netIso.isNullOrBlank() && netIso.length == 2 -> netIso
                !simIso.isNullOrBlank() && simIso.length == 2 -> simIso
                else -> "RU"
            }
        } catch (_: Throwable) { "RU" }
    }

    fun getActiveScriptName(): String =
        prefs.getString("script_label", "Внешний модуль (не подключен)") ?: "Внешний модуль"

    fun getScriptText(): String {
        val uriStr = prefs.getString("external_script_uri", null)
        if (!uriStr.isNullOrBlank()) {
            try {
                val txt = context.contentResolver.openInputStream(Uri.parse(uriStr))?.bufferedReader()?.use { it.readText() }
                if (!txt.isNullOrBlank()) {
                    internalScriptFile.writeText(txt)
                    return txt
                }
            } catch (_: Throwable) {}
        }
        return if (internalScriptFile.exists()) internalScriptFile.readText() else defaultScriptTemplate
    }

    fun bindExternalScriptUri(uri: Uri): Boolean {
        return try {
            val txt = context.contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }
            if (!txt.isNullOrBlank()) {
                internalScriptFile.writeText(txt)
                prefs.edit().putString("external_script_uri", uri.toString()).putString("script_label", uri.lastPathSegment ?: "script.js").apply()
                true
            } else false
        } catch (_: Throwable) { false }
    }

    fun exportScriptToUri(uri: Uri): Boolean {
        return try {
            context.contentResolver.openOutputStream(uri)?.bufferedWriter()?.use { it.write(getScriptText()) }
            true
        } catch (_: Throwable) { false }
    }
    private data class CrawlerConfig(
        val workers: Int,
        val maxCrawlDepth: Int,
        val maxReposToScan: Int,
        val maxFilesPerRepo: Int,
        val maxQueue: Int,
        val healthCheckUrl: String,
        val repoWebBaseUrl: String,
        val repoTreeApiTemplates: List<String>,
        val repoFileCdnTemplates: List<String>,
        val browserProfiles: List<NetworkResolver.BrowserFingerprint>,
        val bsSniKeywords: List<String>,
        val whitePrefixes: List<String>,
        val whiteIsps: List<String>,
        val blockedCountries: Set<String>,
        val seedUrls: List<String>,
        val seedRepos: List<String>
    )

    private suspend fun callJsConfig(scriptCode: String): String = withContext(Dispatchers.Main) {
        val deferred = CompletableDeferred<String>()
        try {
            val webView = WebView(context)
            webView.settings.javaScriptEnabled = true

            val manualLines = getSourcesText().lineSequence()
                .map { it.trim().trimStart('\uFEFF') }
                .filter { it.isNotBlank() && !it.startsWith("#") && !it.startsWith("//") }
                .toList()
            val manualLinesJson = JSONArray(manualLines).toString()

            val combinedScript = """
                try {
                    $scriptCode
                    if (typeof MANUAL_WEB_SOURCES === "undefined" || !Array.isArray(MANUAL_WEB_SOURCES)) { var MANUAL_WEB_SOURCES = []; }
                    var _extList = $manualLinesJson;
                    for (var _i = 0; _i < _extList.length; _i++) {
                        if (MANUAL_WEB_SOURCES.indexOf(_extList[_i]) === -1) MANUAL_WEB_SOURCES.push(_extList[_i]);
                    }
                    if (typeof getScoutConfig === "function") {
                        var _cfgObj = JSON.parse(getScoutConfig());
                        if (typeof LEARNED_JUNK_ELEMENTS !== "undefined" && Array.isArray(LEARNED_JUNK_ELEMENTS)) {
                            _cfgObj.learnedJunkElements = LEARNED_JUNK_ELEMENTS;
                        }
                        if (typeof LEARNED_KEYWORDS !== "undefined" && Array.isArray(LEARNED_KEYWORDS)) {
                            _cfgObj.learnedKeywords = LEARNED_KEYWORDS;
                        }
                        JSON.stringify(_cfgObj);
                    } else {
                        JSON.stringify({ _jsError: "getScoutConfig not found" });
                    }
                } catch (e) {
                    JSON.stringify({ _jsError: String(e) });
                }
            """.trimIndent()

            val b64Script = android.util.Base64.encodeToString(
                combinedScript.toByteArray(Charsets.UTF_8),
                android.util.Base64.NO_WRAP
            )

            webView.webViewClient = object : android.webkit.WebViewClient() {
                override fun onPageFinished(view: WebView?, url: String?) {
                    val runner = "eval(new TextDecoder().decode(Uint8Array.from(atob('$b64Script'), c => c.charCodeAt(0))));"
                    webView.evaluateJavascript(runner) { res ->
                        if (!deferred.isCompleted) deferred.complete(res ?: "{}")
                        webView.destroy()
                    }
                }
            }
            webView.loadDataWithBaseURL("https://localhost/", "<html><body></body></html>", "text/html", "UTF-8", null)
        } catch (e: Throwable) {
            NetworkResolver.log("⚠️ Ошибка JS-движка: ${e.message}")
            if (!deferred.isCompleted) deferred.complete("{}")
        }
        val raw = try {
            withTimeoutOrNull(4500L) { deferred.await() } ?: "{\"_jsError\":\"WebView timeout\"}"
        } finally {
            // Страховка на случай таймаута
        }
        val cleaned = if (raw.startsWith("\"") && raw.endsWith("\"")) {
            try { JSONObject("{\"v\":$raw}").getString("v") } catch (_: Exception) { raw }
        } else raw
        try {
            val checkObj = JSONObject(cleaned)
            val err = checkObj.optString("_jsError")
            if (err.isNotBlank()) NetworkResolver.log("⚠️ Ошибка в scout_script.js: $err")
        } catch (_: Exception) {}
        cleaned
    }
    @Volatile
    private var lastValidConfig: CrawlerConfig? = null

    private suspend fun loadRuntimeConfig(scriptCode: String, regionCode: String): CrawlerConfig {
        val cfgJson = callJsConfig(scriptCode)
        if (cfgJson.contains("\"_jsError\"") && lastValidConfig != null) {
            return lastValidConfig!!
        }
        return try {
            val obj = JSONObject(cfgJson)
            fun readArr(o: JSONObject?, key: String): List<String> {
                val arr = o?.optJSONArray(key) ?: return emptyList()
                return (0 until arr.length()).mapNotNull { arr.optString(it).takeIf { s -> s.isNotBlank() } }
            }
            val profilesList = mutableListOf<NetworkResolver.BrowserFingerprint>()
            val bpArr = obj.optJSONArray("browserProfiles")
            if (bpArr != null) {
                for (i in 0 until bpArr.length()) {
                    val item = bpArr.optJSONObject(i) ?: continue
                    val ua = item.optString("userAgent")
                    if (ua.isNotBlank()) {
                        profilesList.add(
                            NetworkResolver.BrowserFingerprint(
                                name = item.optString("name", "Browser-$i"),
                                userAgent = ua,
                                secChUa = item.optString("secChUa", "\"Chromium\";v=\"128\""),
                                acceptLanguage = item.optString("acceptLanguage", "ru-RU,ru;q=0.9,en-US;q=0.8")
                            )
                        )
                    }
                }
            }
            val prefMap = obj.optJSONObject("whitePrefixesByCountry")
            val ispMap = obj.optJSONObject("whiteIspsByCountry")
            val bsKeys = readArr(obj, "bsSniKeywords").ifEmpty {
                listOf("yandex", "vk.com", "mail.ru", "gosuslugi", "sber", "ozon", "wildberries", "mts.ru", "megafon", "beeline", "tele2", "rt.ru", "timeweb", "selectel", "ddos-guard")
            }
            readArr(obj, "learnedJunkElements").forEach { if (it.contains("|")) learnedJunkElementRules.add(it) }
            readArr(obj, "learnedKeywords").forEach { learnedKeywordsPool.add(it) }
            var parsedUrls = readArr(obj, "seedUrls")
            var parsedRepos = readArr(obj, "seedRepos")

            if (parsedUrls.isEmpty() && parsedRepos.isEmpty()) {
                val fallbackUrls = linkedSetOf<String>()
                val fallbackRepos = linkedSetOf<String>()
                getSourcesText().lineSequence()
                    .map { it.trim().trimStart('\uFEFF') }
                    .filter { it.isNotBlank() && !it.startsWith("#") && !it.startsWith("//") }
                    .forEach { line ->
                        if (!line.contains("://") && line.contains("/")) {
                            fallbackRepos.add(line)
                        } else if (line.startsWith("http")) {
                            fallbackUrls.add(line)
                        }
                    }
                parsedUrls = fallbackUrls.toList()
                parsedRepos = fallbackRepos.toList()
            }

            CrawlerConfig(
                workers = obj.optInt("workers", 64).coerceIn(32, 72),
                maxCrawlDepth = obj.optInt("maxCrawlDepth", 3).coerceIn(1, 4),
                maxReposToScan = obj.optInt("maxReposToScan", 120).coerceIn(10, 300),
                maxFilesPerRepo = obj.optInt("maxFilesPerRepo", 50).coerceIn(5, 150),
                maxQueue = obj.optInt("maxQueue", 250000).coerceIn(1000, 500000),
                healthCheckUrl = obj.optString("healthCheckUrl", "").also {
                    SpeedAndTunnelTester.setDelayCheckUrls(readArr(obj, "delayCheckUrls"))
                },
                repoWebBaseUrl = obj.optString("repoWebBaseUrl", ""),
                repoTreeApiTemplates = readArr(obj, "repoTreeApiTemplates"),
                repoFileCdnTemplates = readArr(obj, "repoFileCdnTemplates"),
                browserProfiles = profilesList,
                bsSniKeywords = bsKeys,
                whitePrefixes = readArr(prefMap, regionCode),
                whiteIsps = readArr(ispMap, regionCode),
                blockedCountries = readArr(obj, "blockedExitCountries").map { it.uppercase() }.toSet(),
                seedUrls = parsedUrls,
                seedRepos = parsedRepos
            ).also { if (it.seedUrls.isNotEmpty() || SpeedAndTunnelTester.getDelayCheckUrls().isNotEmpty()) lastValidConfig = it }
        } catch (_: Exception) {
            CrawlerConfig(32, 3, 120, 50, 250000, "", "", emptyList(), emptyList(), emptyList(), emptyList(), emptyList(), emptyList(), setOf("CN", "IR", "KP", "TM", "BY"), emptyList(), emptyList())
        }
    }
    private fun detectBlackoutMode(healthCheckUrl: String): Boolean {
        if (healthCheckUrl.isBlank()) return false
        val directCheck = NetworkResolver.fetchText(healthCheckUrl, silent = true, timeoutMs = 2800)
        return directCheck == null
    }

    private var cachedCityTowersSummary: String = "Локальные операторы и SNI-шлюзы региона"

    private fun fetchCityTowersAndOperators(cityInput: String, countryCode: String): List<String> {
        val localIsps = mutableListOf<String>()
        try {
            val encodedQ = URLEncoder.encode("$cityInput mobile operators ISP ASN", "UTF-8")
            val ddgHost = listOf("html", "duckduckgo", "com").joinToString(".")
            val ddgHtml = NetworkResolver.fetchText("https://$ddgHost/html/?q=$encodedQ", silent = true, timeoutMs = 4500)
            if (!ddgHtml.isNullOrBlank()) {
                val low = ddgHtml.lowercase()
                val knownCarriers = mapOf(
                    "RU" to listOf("mts", "megafon", "beeline", "tele2", "rostelecom", "yota", "timeweb", "selectel", "yandex", "vk"),
                    "GR" to listOf("cosmote", "vodafone", "nova", "wind", "ote", "forthnet", "lancom"),
                    "US" to listOf("verizon", "at&t", "t-mobile", "comcast", "spectrum", "cloudflare", "amazon", "google"),
                    "DE" to listOf("telekom", "vodafone", "o2", "telefonica", "hetzner", "ionos", "1&1"),
                    "TR" to listOf("turkcell", "turk telekom", "vodafone", "superonline"),
                    "KZ" to listOf("kcell", "beeline", "tele2", "altel", "kazakhtelecom")
                )
                val candidates = knownCarriers[countryCode] ?: listOf("vodafone", "telecom", "mobile", "cloud", "cdn")
                candidates.forEach { c -> if (low.contains(c)) localIsps.add(c) }
            }
        } catch (_: Throwable) {}

        if (localIsps.isEmpty()) {
            when (countryCode) {
                "RU" -> localIsps.addAll(listOf("mts", "megafon", "beeline", "tele2", "rostelecom", "yandex", "vk", "timeweb", "selectel"))
                "GR" -> localIsps.addAll(listOf("cosmote", "vodafone", "nova", "ote"))
                "US" -> localIsps.addAll(listOf("verizon", "t-mobile", "at&t", "comcast", "cloudflare"))
                "DE" -> localIsps.addAll(listOf("telekom", "vodafone", "o2", "hetzner", "ionos"))
                else -> localIsps.addAll(listOf("telecom", "mobile", "cloud"))
            }
        }
        cachedCityTowersSummary = "[$cityInput] Активные операторы/вышки: ${localIsps.take(6).joinToString(", ").uppercase()}"
        NetworkResolver.log("📡 Анализ вышек города: $cachedCityTowersSummary")
        return localIsps
    }

    private fun evaluateNodeRules(
        input: SpeedAndTunnelTester.NodeDecisionInput,
        cfg: CrawlerConfig,
        currentRegion: String,
        cityOperators: List<String>,
        bsOnlyMode: Boolean
    ): SpeedAndTunnelTester.NodeDecisionOutput {
        val code = input.countryCode.uppercase()
        if (cfg.blockedCountries.contains(code)) {
            return SpeedAndTunnelTester.NodeDecisionOutput(false, false, false, true)
        }
        val isp = input.isp.lowercase()
        val ip = input.resolvedIp
        val sni = input.sni.lowercase()
        val uriWithoutTag = input.rawUri.substringBefore("#").lowercase()

        val isSameCountryAsDevice = (code == currentRegion)
        val isWhitePrefix = cfg.whitePrefixes.any { ip.startsWith(it) }
        val isWhiteIsp = cfg.whiteIsps.any { isp.contains(it) } || cityOperators.any { isp.contains(it) }
        val hasLocalWhiteSni = cfg.bsSniKeywords.any { sni.contains(it) || uriWithoutTag.contains("sni=$it") }

        // Класс 1: Узел физически в стране вышки с белым IP/ASN/SNI (или любой узел страны, пробивший реальную глушилку)
        val isDomesticBsGateway = isSameCountryAsDevice && (isWhitePrefix || isWhiteIsp || hasLocalWhiteSni || input.isBlackoutMode)
        // Класс 2: Зарубежный/CDN узел, замаскированный под белый SNI страны пользователя (пробивает ТСПУ/DPI)
        val isSniMaskBreakthrough = !isSameCountryAsDevice && hasLocalWhiteSni

        val isRealBsBreakthrough = isDomesticBsGateway || isSniMaskBreakthrough

        if (bsOnlyMode && !isRealBsBreakthrough) {
            return SpeedAndTunnelTester.NodeDecisionOutput(false, false, false, true)
        }
        if (isSameCountryAsDevice && !isDomesticBsGateway) {
            return SpeedAndTunnelTester.NodeDecisionOutput(false, false, false, true)
        }
        val isAi = listOf("hetzner", "ovh", "digitalocean", "leaseweb", "aeza", "vultr", "linode", "akamai", "scaleway", "contabo", "ionos", "oracle", "amazon", "google", "cloudflare").any { isp.contains(it) } || input.protocol.contains("REALITY") || isRealBsBreakthrough
        val isFast = (input.estimatedMbps >= (input.targetMinSpeedMbps * 0.55f) && input.pingMs <= 280L) || input.pingMs <= 180L || isRealBsBreakthrough
        return SpeedAndTunnelTester.NodeDecisionOutput(true, isRealBsBreakthrough, isAi, !isFast)
    }

    private fun measureChannelSpeedKbps(healthCheckUrl: String): Long {
        val probeUrl = healthCheckUrl.ifBlank { "https://gstatic.com" }
        val t0 = System.currentTimeMillis()
        val body = NetworkResolver.fetchText(probeUrl, silent = true, timeoutMs = 3500) ?: return 12L
        val elapsedMs = (System.currentTimeMillis() - t0).coerceAtLeast(10L)
        val bytes = body.toByteArray(Charsets.UTF_8).size.coerceAtLeast(256)
        return ((bytes * 1000L) / elapsedMs / 1024L).coerceAtLeast(12L)
    }

    fun startScan(targetSpeedMbps: Float, scope: CoroutineScope, bsOnlyMode: Boolean = false) {
        if (_isScanning.value) return
        activeScanJob = scope.launch(Dispatchers.IO) {
            try {
                _isScanning.value = true
                SpeedAndTunnelTester.resetDiagnosticStats()
                mappedDomains.clear()

                val userCity = getUserCityInput()
                val regionCode = getResolvedUserCountryCode()
                val modeTitle = if (bsOnlyMode) "ТОЛЬКО БС-ПРОБИВ" else "ГЛУБОКИЙ ПОИСК (МИР + БС)"
                _statusText.value = "[$userCity • $regionCode] $modeTitle: замер канала и модулей..."
                val rawCfg = loadRuntimeConfig(getScriptText(), regionCode)
                val channelKbps = measureChannelSpeedKbps(rawCfg.healthCheckUrl)
                val isSlowMobileNet = channelKbps < 25L
                val effectiveWorkers = if (isSlowMobileNet) 12 else rawCfg.workers.coerceIn(56, 72)
                val effectiveSpeedFloor = if (isSlowMobileNet) minOf(targetSpeedMbps, 25f) else targetSpeedMbps
                val cfg = rawCfg.copy(workers = effectiveWorkers)
                NetworkResolver.log("📶 Канал связи: ~${channelKbps} КБ/с (${if (isSlowMobileNet) "мобильная/слабая сеть -> $effectiveWorkers потоков" else "широкий канал -> $effectiveWorkers потоков"})")
                val proxyVal = getManualProxy()
                NetworkResolver.configureStealthEnvironment(cfg.browserProfiles, proxyVal)
                if (proxyVal.isNotBlank()) {
                    NetworkResolver.log("🔌 Включён ручной прокси сканера: $proxyVal")
                }
                val savedGoldUrls = loadBrainIntoMemory()
				val cityOperators = fetchCityTowersAndOperators(userCity, regionCode)
                NetworkResolver.log("🧠 Разум загружен: ${savedGoldUrls.size} золотых файлов, ${unexploredLeadsPool.size} зацепок, ${brainVisitedMemory.size} в памяти")
                SpeedAndTunnelTester.setBsKeywords(cfg.bsSniKeywords)

                NetworkResolver.log("📋 Модули: логика=[${getActiveScriptName()}], источники=[${getActiveSourcesName()}] -> ${cfg.seedRepos.size} репо, ${cfg.seedUrls.size} URL")
                if (cfg.seedUrls.isEmpty() && cfg.seedRepos.isEmpty() && savedGoldUrls.isEmpty()) {
                    NetworkResolver.log("⚠️ Список источников пуст! Подключите scout_sources.txt и scout_script.js в меню <>.")
                    _statusText.value = "⚠️ Добавьте ссылки в scout_sources.txt в <>"
                    return@launch
                }

                val isBlackout = detectBlackoutMode(cfg.healthCheckUrl)
                NetworkResolver.log(if (isBlackout) "⚠️ ГЛУШИЛКА МОБ. СЕТИ! Проверка долгой БС-базы + пробив через зеркала" else "✅ Штатная сеть. Запуск обхода внешних источников")
                val savedBsCandidates = loadLongTermBsVaultCandidates()
                if (savedBsCandidates.isNotEmpty()) {
                    NetworkResolver.log("🛡️ [Долгий БС-сейф] Загружено ${savedBsCandidates.size} сохранённых БС-узлов для приоритетной проверки...")
                }
                val eliteTestQueue = Channel<SpeedAndTunnelTester.RawNodeCandidate>(capacity = 4096)
                val standardTestQueue = Channel<SpeedAndTunnelTester.RawNodeCandidate>(capacity = 8192)
                val seenNodesBitFilter = FastBitDeduplicator()
                val seenResolvedIps = ConcurrentHashMap.newKeySet<String>()
                val visitedUrls = ConcurrentHashMap.newKeySet<String>()
                val discoveredRepos = ConcurrentHashMap.newKeySet<String>().apply { addAll(cfg.seedRepos); addAll(learnedReposPool) }
                val queuedCounter = java.util.concurrent.atomic.AtomicLong(0L)
                val linkRegex = Regex("""(vless|vmess|hysteria2|hy2|trojan|ss)://[^\s"'<>]+""", RegexOption.IGNORE_CASE)
                val elitePorts = setOf(443, 8443, 2053, 2083, 2087, 2096)

                fun isCandidatePotentialBs(cand: SpeedAndTunnelTester.RawNodeCandidate): Boolean {
                    val sniLow = cand.sni.lowercase()
                    val hostLow = cand.host.lowercase()
                    val uriLow = cand.rawUri.substringBefore("#").lowercase()
                    if (cfg.whitePrefixes.any { hostLow.startsWith(it) }) return true
                    if (cfg.bsSniKeywords.any { kw -> sniLow.contains(kw) || hostLow.contains(kw) || uriLow.contains("sni=$kw") || uriLow.contains("host=$kw") }) return true
                    val isDomainHost = hostLow.any { it.isLetter() }
                    return isDomainHost
                }

                fun isElitePriorityCandidate(cand: SpeedAndTunnelTester.RawNodeCandidate): Boolean {
                    val isTopProto = cand.protocol.contains("REALITY") || cand.protocol.contains("HYSTERIA2")
                    val hasWhiteHint = cfg.bsSniKeywords.any { cand.sni.lowercase().contains(it) } ||
                        cfg.whitePrefixes.any { cand.host.startsWith(it) }
                    return (isTopProto && cand.port in elitePorts) || hasWhiteHint
                }

                fun enqueueRawLine(line: String, docUrl: String): Boolean {
                    var addedAny = false
                    val cleanLine = line.replace("\\/", "/").replace("%3A%2F%2F", "://", ignoreCase = true)
                    for (m in linkRegex.findAll(cleanLine)) {
                        val cleanUri = m.value.replace("&amp;", "&").trim()
                        val parsed = SpeedAndTunnelTester.parseAndFilterProtocol(cleanUri) ?: continue
                        if (bsOnlyMode && !isCandidatePotentialBs(parsed)) continue
                        val uniqueIdentity = "${parsed.host}:${parsed.port}:${parsed.sni}:${parsed.rawUri.substringAfter("://").substringBefore("@").take(16)}"
                        if (seenNodesBitFilter.checkAndAdd(uniqueIdentity)) {
                            val withSource = parsed.copy(sourceUrl = docUrl)
                            val targetChan = if (isElitePriorityCandidate(withSource)) eliteTestQueue else standardTestQueue
                            while (isActive && !targetChan.trySend(withSource).isSuccess) {
                                try { Thread.sleep(5L) } catch (_: InterruptedException) { break }
                            }
                            queuedCounter.incrementAndGet()
                            addedAny = true
                        }
                    }
                    return addedAny
                }
                var ticks = 0
                var lastSavedGoldCount = 0
                val uiUpdaterJob = launch {
                    while (isActive) {
                        delay(3000L)
                        ticks++
                        if (bucketTotalCounts.isNotEmpty()) {
                            synchronized(diskWriteLock) {
                                diskWriters.values.forEach { try { it.flush() } catch (_: Throwable) {} }
                            }
                            val snapshot = fullFoundStorage.values.toList()
                            updateBucketsAndAnalytics(snapshot, isBlackout)
                            val bsCount = bucketTotalCounts["BS_REAL"]?.get() ?: 0L
                            val aliveCount = bucketTotalCounts.values.sumOf { it.get() }
                            _statusText.value = if (bsOnlyMode) "🛡️ БС: $bsCount (оч. ${queuedCounter.get()})" else "🌍 БС: $bsCount | Живых: $aliveCount (оч. ${queuedCounter.get()})"
                        }
                        if (ticks % 2 == 0) {
                            rebuildAiScoutAdvisorHints(
                                skippedRulesCount = skippedByGlobalRuleCount.get(),
                                usefulSec = usefulTimeMsTotal.get() / 1000.0,
                                wasteSec = wasteTimeMsTotal.get() / 1000.0
                            )
                            if (ScoutVpnService.isVpnRunning.value && deferredVpnOnlyLeads.isNotEmpty()) {
                                val readyVpnLeads = deferredVpnOnlyLeads.take(25).toList()
                                deferredVpnOnlyLeads.removeAll(readyVpnLeads.toSet())
                                readyVpnLeads.forEach { unexploredLeadsPool.add(it) }
                                NetworkResolver.log("🔀 [VPN-Разведка] Туннель активен — в очередь возвращено ${readyVpnLeads.size} отложенных наводок")
                            }
                        }
                        if (ticks % 5 == 0) {
                            NetworkResolver.log("📊 Диагностика теста: ${SpeedAndTunnelTester.getDiagnosticSummary()}")
                            publishSourceExperience()
                            if (goldYieldByUrl.size > lastSavedGoldCount) {
                                lastSavedGoldCount = goldYieldByUrl.size
                                saveLearnedBrainState()
                                saveResumeState(true, bsOnlyMode, targetSpeedMbps, unexploredLeadsPool.filter { !brainVisitedMemory.contains(it) }, discoveredRepos.toList())
                            }
                        }
						if (ScoutVpnService.isVpnRunning.value) {
                            try {
                                context.startService(ScoutVpnService.buildServiceIntent(context, ScoutVpnService.ACTION_SYNC_CANDIDATES))
                            } catch (_: Throwable) {}
                        }
                    }
                }

                val expandedClusters = ConcurrentHashMap.newKeySet<String>()
                val testersJob = launch {
                    List(cfg.workers) {
                        launch {
                            while (isActive) {
                                val cand = eliteTestQueue.tryReceive().getOrNull()
                                    ?: standardTestQueue.tryReceive().getOrNull()
                                    ?: run {
                                        val fromElite = kotlinx.coroutines.selects.select<SpeedAndTunnelTester.RawNodeCandidate?> {
                                            eliteTestQueue.onReceiveCatching { it.getOrNull() }
                                            standardTestQueue.onReceiveCatching { it.getOrNull() }
                                        }
                                        fromElite
                                    } ?: break
                                if (seenResolvedIps.size > 400_000) seenResolvedIps.clear()
                                val node = SpeedAndTunnelTester.testNodePerformance(
                                    candidate = cand,
                                    targetMinSpeedMbps = effectiveSpeedFloor,
                                    isBlackoutMode = isBlackout || isSlowMobileNet,
                                    seenIps = seenResolvedIps,
                                    bsOnlyMode = bsOnlyMode,
                                    whitePrefixes = cfg.whitePrefixes
                                ) {
                                    evaluateNodeRules(it, cfg, regionCode, cityOperators, bsOnlyMode)
                                }
                                if (node == null) {
                                    archiveDormantCandidate(cand)
                                } else {
                                    if (cand.sourceUrl.startsWith("http")) {
                                        goldYieldByUrl.computeIfAbsent(cand.sourceUrl) { AtomicInteger(0) }.incrementAndGet()
                                        if (node.isBypassBs) {
                                            goldBsYieldByUrl.computeIfAbsent(cand.sourceUrl) { AtomicInteger(0) }.incrementAndGet()
                                        }
                                        val prevPing = sourceAvgPingByUrl[cand.sourceUrl] ?: node.pingMs
                                        sourceAvgPingByUrl[cand.sourceUrl] = (prevPing + node.pingMs) / 2L
                                        sourceFailCountByUrl.remove(cand.sourceUrl)
                                        sourceNextCheckAt[cand.sourceUrl] = System.currentTimeMillis() + 3_600_000L

                                        // Фиксируем также корень директории, где лежат файлы с серверами, для ручного анализа и повторных проходов
                                        val dirRoot = extractDirectoryRootUrl(cand.sourceUrl)
                                        if (dirRoot.startsWith("http") && dirRoot != cand.sourceUrl) {
                                            goldYieldByUrl.computeIfAbsent(dirRoot) { AtomicInteger(0) }.incrementAndGet()
                                            if (node.isBypassBs) {
                                                goldBsYieldByUrl.computeIfAbsent(dirRoot) { AtomicInteger(0) }.incrementAndGet()
                                            }
                                        }
                                        recordDiscoveredSourceLead(cand.sourceUrl, isDirectNodeFile = true, originParent = dirRoot)
                                        goldLongevitySum.computeIfAbsent(cand.sourceUrl) { AtomicInteger(0) }.addAndGet(node.longevityHours)
                                        goldLoadSum.computeIfAbsent(cand.sourceUrl) { AtomicInteger(0) }.addAndGet(node.loadPercent)
										val liveSni = node.sni.lowercase().trim()
                                        if (liveSni.contains(".") && liveSni != node.resolvedIp && liveSni.length in 5..40) {
                                            val rootDom = liveSni.split(".").takeLast(2).joinToString(".")
                                            if (learnedKeywordsPool.add(rootDom) && cfg.repoWebBaseUrl.contains("github.com")) {
                                                val qEnc = URLEncoder.encode("$rootDom vless", "UTF-8")
                                                val ghHost = "api." + "github.com"
												val ghSearchUrl = "https://$ghHost/search/repositories?q=$qEnc&sort=updated&per_page=30"
                                                unexploredLeadsPool.add(ghSearchUrl)
                                            }
                                        }
                                        val tagPart = cand.rawUri.substringAfter("#", "").lowercase()
                                        Regex("""[a-z0-9_-]{4,18}""").findAll(tagPart).forEach { m ->
                                            val w = m.value
                                            if (w in listOf("reality", "vision", "grpc", "xhttp", "ws", "hy2", "sni", "white", "bypass", "relay", "russia")) {
                                                learnedKeywordsPool.add(w)
                                            }
                                        }
                                    }
                                    val bKey = when {
                                        node.isBypassBs -> "BS_REAL"
                                        node.isFallbackOnly -> "SLOW_RESERVE"
                                        node.longevityHours < 6 -> "SHORT_LIVED"
                                        else -> node.countryCode
                                    }
                                    appendNodeToDisk(bKey, node)
                                    val nodeKey = "${node.resolvedIp}:${node.port}"
                                    val existing = fullFoundStorage[nodeKey]

                                    when (bKey) {
                                        "BS_REAL" -> {
                                            // Наивысший приоритет: чистые БС только пополняются без удаления старых
                                            if (existing == null || node.priorityScore > existing.priorityScore) {
                                                fullFoundStorage[nodeKey] = node
                                            }
                                        }
                                        "SLOW_RESERVE" -> {
                                            // Красная зона: жёсткий лимит 80 шт., не забиваем вкладки мусором
                                            val redNodes = fullFoundStorage.values.filter { !it.isBypassBs && it.isFallbackOnly }
                                            if (redNodes.size < 80) {
                                                fullFoundStorage[nodeKey] = node
                                            } else {
                                                val worstRed = redNodes.minByOrNull { it.priorityScore }
                                                if (worstRed != null && node.priorityScore > worstRed.priorityScore) {
                                                    fullFoundStorage.remove("${worstRed.resolvedIp}:${worstRed.port}")
                                                    fullFoundStorage[nodeKey] = node
                                                }
                                            }
                                        }
                                        "SHORT_LIVED" -> {
                                            // Жёлтая зона: лимит 250 шт., тихая замена только на более быстрые и стабильные
                                            val yellowNodes = fullFoundStorage.values.filter { !it.isBypassBs && !it.isFallbackOnly && it.longevityHours < 6 }
                                            if (yellowNodes.size < 250) {
                                                fullFoundStorage[nodeKey] = node
                                            } else {
                                                val worstYellow = yellowNodes.minByOrNull { it.priorityScore }
                                                if (worstYellow != null && node.priorityScore > worstYellow.priorityScore) {
                                                    fullFoundStorage.remove("${worstYellow.resolvedIp}:${worstYellow.port}")
                                                    fullFoundStorage[nodeKey] = node
                                                }
                                            }
                                        }
                                        else -> {
                                            // Зелёная зона (надёжные страны): тихо добавляем и обновляем на более быстрые
                                            val greenCountryNodes = fullFoundStorage.values.filter {
                                                !it.isBypassBs && !it.isFallbackOnly && it.longevityHours >= 6 && it.countryCode == bKey
                                            }
                                            if (greenCountryNodes.size < 700) {
                                                if (existing == null || node.priorityScore > existing.priorityScore) {
                                                    fullFoundStorage[nodeKey] = node
                                                }
                                            } else {
                                                val worstGreen = greenCountryNodes.minByOrNull { it.priorityScore }
                                                if (worstGreen != null && node.priorityScore > worstGreen.priorityScore) {
                                                    fullFoundStorage.remove("${worstGreen.resolvedIp}:${worstGreen.port}")
                                                    fullFoundStorage[nodeKey] = node
                                                }
                                            }
                                        }
                                    }
                                    if (node.isBypassBs) {
                                        saveNodeToLongTermBsVault(node)
                                        saveLongTermBsVaultToExternalUri()
                                    }
                                    // Если нашли элитный долгоживущий узел (~24ч/72ч) — проверяем соседние порты этого кластера
                                    if (node.longevityHours >= 24 && expandedClusters.add(node.resolvedIp) && expandedClusters.size < 400) {
                                        for (neighborPort in listOf(443, 8443, 2053, 2083)) {
                                            if (neighborPort != node.port) {
                                                val swappedUri = cand.rawUri.replace(":${cand.port}", ":$neighborPort")
                                                val neighborCand = cand.copy(rawUri = swappedUri, port = neighborPort, sourceUrl = "cluster-neighbor")
                                                eliteTestQueue.trySend(neighborCand)
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }.joinAll()
                }
                val netSemaphore = Semaphore(16)
                val skippedByGlobalRuleCount = AtomicInteger(0)
                val usefulTimeMsTotal = java.util.concurrent.atomic.AtomicLong(0L)
                val wasteTimeMsTotal = java.util.concurrent.atomic.AtomicLong(0L)

                suspend fun crawlResourceRecursive(
                    url: String,
                    depth: Int,
                    parentUrl: String = "ROOT_SEED",
                    triggerElement: String = "SEED_URL"
                ) {
                    if (disabledSourcesSet.contains(url) || skippedInCurrentSession.contains(url)) return
                    val nowCheck = System.currentTimeMillis()
                    val nextAllowed = sourceNextCheckAt[url] ?: 0L
                    if (depth > 0 && nextAllowed > nowCheck && !goldYieldByUrl.containsKey(url)) return

                    val pathLow = url.lowercase().substringBefore("?").substringBefore("#")
                    val binaryExts = listOf(".png", ".jpg", ".jpeg", ".webp", ".gif", ".svg", ".ico", ".css", ".js", ".woff", ".ttf", ".mp4", ".mp3", ".zip", ".rar", ".7z", ".gz", ".tgz", ".exe", ".msi", ".apk", ".ipk", ".pdf")
                    if (binaryExts.any { pathLow.endsWith(it) }) {
                        skippedByGlobalRuleCount.incrementAndGet()
                        return
                    }
                    if (NetworkResolver.isHostBlockedWithoutVpn(url)) {
                        deferredVpnOnlyLeads.add(url)
                        return
                    }
                    if (depth > cfg.maxCrawlDepth) return
                    if (depth > 0 && brainVisitedMemory.contains(url) && !goldYieldByUrl.containsKey(url)) return
                    if (!visitedUrls.add(url)) return

                    activeWorkerUrls[url] = nowCheck
                    _currentlyScanningUrls.value = activeWorkerUrls.keys.take(6)
                    val stepStartMs = System.currentTimeMillis()
                    try {

                    val parsedUri = try { URI(url) } catch (_: Exception) { null }
                    val hostOrigin = if (parsedUri != null && parsedUri.scheme != null && parsedUri.host != null) {
                        "${parsedUri.scheme}://${parsedUri.host}"
                    } else ""

                    val nestedLinks = linkedSetOf<String>()
                    if (depth == 0 && hostOrigin.isNotEmpty() && !hostOrigin.contains("://api.")) {
                        discoverDomainStructure(hostOrigin).forEach { nestedLinks.add(it) }
                    }

                    if (url.contains("/api/v4/projects") && hostOrigin.isNotEmpty()) {
                        val jsonStr = netSemaphore.withPermit { NetworkResolver.fetchText(url, silent = true, timeoutMs = 4500) } ?: return
                        try {
                            val arr = JSONArray(jsonStr)
                            for (i in 0 until arr.length()) {
                                val proj = arr.optJSONObject(i) ?: continue
                                val id = proj.optInt("id")
                                val branch = proj.optString("default_branch", "main")
                                if (id > 0) {
                                    val treeStr = netSemaphore.withPermit {
                                        NetworkResolver.fetchText("$hostOrigin/api/v4/projects/$id/repository/tree?recursive=true&per_page=30", silent = true, timeoutMs = 4000)
                                    }
                                    if (treeStr != null) {
                                        val files = JSONArray(treeStr)
                                        for (f in 0 until files.length()) {
                                            val fObj = files.optJSONObject(f) ?: continue
                                            if (fObj.optString("type") == "blob") {
                                                val path = fObj.optString("path")
                                                val lower = path.lowercase()
                                                if (lower.endsWith(".txt") || lower.endsWith(".json") || lower.endsWith(".yaml") || lower.contains("sub") || lower.contains("vless")) {
                                                    val rawFile = "$hostOrigin/api/v4/projects/$id/repository/files/" + URLEncoder.encode(path, "UTF-8") + "/raw?ref=$branch"
                                                    crawlResourceRecursive(rawFile, depth + 1)
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        } catch (_: Exception) {}
                        return
                    }
                    if (url.contains("/api/v1/repos/search") && hostOrigin.isNotEmpty()) {
                        val jsonStr = netSemaphore.withPermit { NetworkResolver.fetchText(url, silent = true, timeoutMs = 4500) } ?: return
                        try {
                            val data = JSONObject(jsonStr).optJSONArray("data") ?: return
                            for (i in 0 until data.length()) {
                                val rObj = data.optJSONObject(i) ?: continue
                                val fullName = rObj.optString("full_name")
                                val branch = rObj.optString("default_branch", "main")
                                if (fullName.contains("/")) {
                                    crawlResourceRecursive("$hostOrigin/$fullName/raw/branch/$branch/README.md", depth + 1)
                                    crawlResourceRecursive("$hostOrigin/$fullName/raw/branch/$branch/sub.txt", depth + 1)
                                }
                            }
                        } catch (_: Exception) {}
                        return
                    }

                    var nodesFoundInDoc = 0
                    var commercialScore = 0
                    val adWords = listOf("купить подписку", "тарифы", "оплата картой", "руб/мес", "в месяц", "личный кабинет", "оформить заказ", "checkout", "pricing")
                    val jsonBuffer = StringBuilder()
                    val htmlHeadBuffer = StringBuilder()

                    val detectedHtmlElements = linkedSetOf<String>()
                    val linkTriggerMap = HashMap<String, String>()
                    val netStartMs = System.currentTimeMillis()

                    val ok = netSemaphore.withPermit {
                        NetworkResolver.streamLinesWithMirrors(url, isBlackoutMode = isBlackout) { line ->
                            if (!isActive) return@streamLinesWithMirrors
                            val lowLine = line.lowercase()
                            if (adWords.any { lowLine.contains(it) }) commercialScore++
                            if (htmlHeadBuffer.length < 40_000 && line.contains("<")) htmlHeadBuffer.append(line).append("\n")
                            if (jsonBuffer.length < 250_000 && (url.lowercase().endsWith(".json") || line.startsWith("{") || jsonBuffer.isNotEmpty())) {
                                jsonBuffer.append(line).append("\n")
                            }
                            val isKeyLine = line.startsWith("vless://") || line.startsWith("trojan://") || line.startsWith("hysteria2://") || line.startsWith("hy2://")
                            if (enqueueRawLine(line, url)) nodesFoundInDoc++
                            if (!isKeyLine && depth < cfg.maxCrawlDepth) {
                                extractRepoNamesFromHtml(line).forEach {
                                    discoveredRepos.add(it)
                                    learnedReposPool.add(it)
                                }
                                if (line.contains("<") || line.contains("http")) {
                                    val elemSignature = if (line.contains("<")) {
                                        val tagM = Regex("""<([a-z0-9]+)\b[^>]*(?:class|id)\s*=\s*["']([^"']{1,45})["']""", RegexOption.IGNORE_CASE).find(line)
                                        if (tagM != null) "<${tagM.groupValues[1]} '${tagM.groupValues[2]}'>" else "<${line.substringAfter("<").substringBefore(" ").substringBefore(">").take(16)}>"
                                    } else {
                                        "RAW_TEXT_URL"
                                    }
                                    val curHost = parsedUri?.host.orEmpty()
                                    if (isLearnedJunkElementForHost(curHost, elemSignature)) {
                                        skippedByGlobalRuleCount.incrementAndGet()
                                        return@streamLinesWithMirrors
                                    }
                                    if (detectedHtmlElements.size < 8) detectedHtmlElements.add(elemSignature)
                                    extractSmartLinks(url, line).forEach { foundLink ->
                                        nestedLinks.add(foundLink)
                                        linkTriggerMap.putIfAbsent(foundLink, elemSignature)
                                    }
                                }
                            }
                        }
                    }
                    val ioAndParseMs = System.currentTimeMillis() - netStartMs

                    if (jsonBuffer.length > 50 && jsonBuffer.contains("\"vless\"") && jsonBuffer.contains("\"server\"")) {
                        extractVlessFromStructuredJson(jsonBuffer.toString()).forEach { uri ->
                            if (enqueueRawLine(uri, url)) nodesFoundInDoc++
                        }
                    }

                    if (ok) {
                        brainVisitedMemory.add(url)
                        val spentMs = System.currentTimeMillis() - stepStartMs
                        val isUsefulStep = nodesFoundInDoc > 0 || nestedLinks.isNotEmpty()
                        if (isUsefulStep) {
                            usefulTimeMsTotal.addAndGet(spentMs)
                        } else {
                            wasteTimeMsTotal.addAndGet(spentMs)
                        }
                        val ledRepo = Regex("""github\.com/([a-zA-Z0-9_.-]+/[a-zA-Z0-9_.-]+)""").find(url)?.groupValues?.get(1) ?: "нет (прямой/внешний)"
                        val verdictTag = when {
                            nodesFoundInDoc > 0 -> "🎯 В ЦЕЛЬ (+$nodesFoundInDoc серверов)"
                            nestedLinks.isNotEmpty() -> "🧭 НАВИГАЦИЯ (+${nestedLinks.size} переходов)"
                            else -> "🗑️ МУСОРНЫЙ ЭЛЕМЕНТ (0 серверов — пересмотреть парсер для этого источника)"
                        }
                        val insideTags = if (detectedHtmlElements.isNotEmpty()) detectedHtmlElements.joinToString(", ") else "текст/файл"
                        val parentHost = try { URI(parentUrl).host.orEmpty() } catch (_: Exception) { "" }
                        recordElementOutcomeForHost(parentHost, triggerElement, nodesFoundInDoc, nestedLinks.size)
                        NetworkResolver.log(
                            "🔎 [РЕНТГЕН ЭЛЕМЕНТА | d=$depth | ${spentMs}мс] $verdictTag\n" +
                            "   • Источник: $parentUrl\n" +
                            "   • Элемент-триггер: $triggerElement (внутри: $insideTags)\n" +
                            "   • Куда увёл: $url\n" +
                            "   • Репозиторий: $ledRepo | Получено серверов: $nodesFoundInDoc"
                        )
                        if (htmlHeadBuffer.isNotEmpty()) {						
                            val htmlDom = htmlHeadBuffer.toString()
                            if (depth < cfg.maxCrawlDepth) {
                                extractNativeSearchFormsAndNav(url, htmlDom, learnedKeywordsPool.toList())
                                    .forEach { nestedLinks.add(it) }
                            }
                            if (nodesFoundInDoc > 0) {
                                Regex("""<(?:title|h1|h2)[^>]*>(.*?)</(?:title|h1|h2)>""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
                                    .findAll(htmlDom).forEach { hMatch ->
                                        val cleanTitle = hMatch.groupValues[1].replace(Regex("<[^>]+>"), " ").lowercase()
                                        Regex("""[a-z0-9_-]{4,20}""").findAll(cleanTitle).forEach { wMatch ->
                                            val token = wMatch.value
                                            if (token.contains("vless") || token.contains("reality") || token.contains("white") ||
                                                token.contains("bypass") || token.contains("hysteria") || token.contains("sni")
                                            ) {
                                                learnedKeywordsPool.add(token)
                                            }
                                        }
                                    }
								}	
                            }

                        if (nodesFoundInDoc > 0) {
                            recordCrawledPage(url, nodesFoundInDoc, "✅ Найдено: $nodesFoundInDoc")
                            NetworkResolver.log("[Глуб.$depth] +$nodesFoundInDoc нод: ${url.substringAfter("://").take(38)}")
                            recordDiscoveredSourceLead(url, isDirectNodeFile = true)
                            if (hostOrigin.isNotEmpty()) {
                                recordDiscoveredSourceLead(hostOrigin, isDirectNodeFile = false)
                            }
                        } else {
                            recordCrawledPage(url, 0, if (nestedLinks.isNotEmpty()) "📂 Каталог (${nestedLinks.size} ссылок)" else "⚪ Пусто (0 нод)")
                            if (goldYieldByUrl.containsKey(url)) {
                                val cur = goldYieldByUrl[url]?.get() ?: 0
                                if (cur > 1) goldYieldByUrl[url]?.set((cur * 0.7).toInt().coerceAtLeast(1))
                            }
                        }

                        val isCommercialAdPage = nodesFoundInDoc == 0 && commercialScore >= 5 && nestedLinks.isEmpty()
                        if (!isCommercialAdPage && nestedLinks.isNotEmpty()) {
                            val nextLinks = nestedLinks.filter { link ->
                                val low = link.lowercase()
                                val isDirectFileOrTree = !low.endsWith(".html") && !low.endsWith(".htm")
                                depth < cfg.maxCrawlDepth || (depth == cfg.maxCrawlDepth && isDirectFileOrTree)
                            }
                            if (nextLinks.isNotEmpty()) {
                                val prioritized = nextLinks.sortedByDescending { l ->
                                    val low = l.lowercase()
                                    when {
                                        low.contains("/raw/") || low.contains("/sub") || !low.substringAfterLast("/").endsWith(".html") -> 3
                                        low.contains("/tree/") || low.contains("/blob/") || low.contains("free") || low.contains("test") || low.contains("vless") -> 2
                                        else -> 1
                                    }
                                }
                                prioritized.drop(80).forEach { lead ->
                                    unexploredLeadsPool.add(lead)
                                    recordDiscoveredSourceLead(lead, isDirectNodeFile = false, originParent = url)
                                }
                                coroutineScope {
                                    prioritized.take(80).map { nextUrl ->
                                        val trig = linkTriggerMap[nextUrl] ?: "LINK"
                                        async { crawlResourceRecursive(nextUrl, depth + 1, parentUrl = url, triggerElement = trig) }
                                    }.awaitAll()
                                }
                            }
                        }
                    if (nodesFoundInDoc == 0 && nestedLinks.isEmpty()) {
                            val fails = sourceFailCountByUrl.computeIfAbsent(url) { AtomicInteger(0) }.incrementAndGet()
                            val cooldownHours = (24L * fails.coerceAtMost(7))
                            sourceNextCheckAt[url] = System.currentTimeMillis() + (cooldownHours * 3_600_000L)
                        }
                    } else {
                        val failSpentMs = System.currentTimeMillis() - stepStartMs
                        wasteTimeMsTotal.addAndGet(failSpentMs)
                        val fails = sourceFailCountByUrl.computeIfAbsent(url) { AtomicInteger(0) }.incrementAndGet()
                        sourceNextCheckAt[url] = System.currentTimeMillis() + (48L * fails.coerceAtMost(5) * 3_600_000L)
                        NetworkResolver.log(
                            "[STEP_FAIL_404 | d=$depth | ${failSpentMs}ms]\n" +
                            "- URL_FAIL   = $url\n" +
                            "# ELEM_TRIGGER = $triggerElement\n" +
                            "# PARENT_URL   = $parentUrl"
                        )
                        recordCrawledPage(url, 0, "⛔ Недоступен / 404")
                        if (goldYieldByUrl.containsKey(url)) {
                            val parentDir = url.substringBeforeLast("/", "")
                            if (parentDir.startsWith("http") && parentDir.length > 12) {
                                unexploredLeadsPool.add(parentDir)
                            }
                        }
                    }
                    } finally {
                        activeWorkerUrls.remove(url)
                        _currentlyScanningUrls.value = activeWorkerUrls.keys.take(6)
                    }
                }
                val processedRepos = ConcurrentHashMap.newKeySet<String>()
                val exploredAuthors = ConcurrentHashMap.newKeySet<String>()
                val scoutJob = launch {
                    if (savedBsCandidates.isNotEmpty()) {
                        savedBsCandidates.forEach { bsCand ->
                            eliteTestQueue.trySend(bsCand.copy(sourceUrl = "bs-long-vault"))
                        }
                    }
                    if (bsOnlyMode) {
                        val bsMarkers = listOf("white", "cidr", "bypass", "sni", "russia", "ru", "mts", "megafon", "beeline", "tele2", "yandex", "vk", "selectel", "timeweb", "mobile")
                        val bsLeads = (savedGoldUrls + cfg.seedUrls + unexploredLeadsPool)
                            .distinct()
                            .filter { u -> !disabledSourcesSet.contains(u) && bsMarkers.any { kw -> u.lowercase().contains(kw) } }
                        if (bsLeads.isNotEmpty()) {
                            NetworkResolver.log("🎯 [Режим Только БС] Приоритетный обход ${bsLeads.size} БС-источников...")
                            coroutineScope {
                                bsLeads.take(60).map { u -> async { crawlResourceRecursive(u, 1) } }.awaitAll()
                            }
                        }
                    }
                    val activeGold = savedGoldUrls.filter { !disabledSourcesSet.contains(it) }
                    if (activeGold.isNotEmpty()) {
                        NetworkResolver.log("🏆 Золотая база разума: проверка ${activeGold.size} автообновляемых источников...")
                        coroutineScope {
                            activeGold.take(300).map { gUrl -> async { crawlResourceRecursive(gUrl, 1) } }.awaitAll()
                        }
                    }

                    val oldLeads = unexploredLeadsPool.filter { !brainVisitedMemory.contains(it) }.take(400)
                    if (oldLeads.isNotEmpty()) {
                        NetworkResolver.log("🧭 Доразведка ${oldLeads.size} неизученных зацепок из памяти разума...")
                        coroutineScope {
                            oldLeads.map { leadUrl -> async { crawlResourceRecursive(leadUrl, 1) } }.awaitAll()
                        }
                    }

                    val activeSeeds = cfg.seedUrls.filter { seed ->
                        val h = try { URI(seed).host?.lowercase()?.removePrefix("www.") ?: "" } catch (_: Exception) { "" }
                        h.isEmpty() || !exhaustedDomains.contains(h)
                    }
                    if (activeSeeds.size < cfg.seedUrls.size) {
                        NetworkResolver.log("⏭️ Пропущено ${cfg.seedUrls.size - activeSeeds.size} исчерпанных доменов из памяти")
                    }

                    coroutineScope {
                        activeSeeds.map { seed -> async { crawlResourceRecursive(seed, 0) } }.awaitAll()
                    }

                    for (wave in 1..5) {
                        if (!isActive) break
                        val newRepos = discoveredRepos.filter { processedRepos.add(it) }.take(cfg.maxReposToScan)
                        if (newRepos.isEmpty()) break

                        NetworkResolver.log("🌊 Волна $wave: ${newRepos.size} новых репозиториев. Потрошим файлы и авторов...")

                        val newAuthors = newRepos.map { it.substringBefore("/") }
                            .filter { it.isNotBlank() && exploredAuthors.add(it.lowercase()) }
                            .take(60)

                        val ghApiBase = "https://api." + cfg.repoWebBaseUrl.removePrefix("https://").removePrefix("http://").trimEnd('/')
                        if (newAuthors.isNotEmpty() && ghApiBase.contains("github.com")) {
                            coroutineScope {
                                newAuthors.map { author ->
                                    async {
                                        crawlResourceRecursive("$ghApiBase/users/$author/repos?per_page=100&sort=updated", 1)
                                        crawlResourceRecursive("$ghApiBase/users/$author/starred?per_page=50", 1)
                                        crawlResourceRecursive("$ghApiBase/users/$author/gists?per_page=30", 1)
                                    }
                                }.awaitAll()
                            }
                        }

                        val waveFileUrls = ConcurrentHashMap.newKeySet<String>()
                        coroutineScope {
                            newRepos.map { repo ->
                                async { netSemaphore.withPermit { fetchAllRepoFileUrls(cfg, repo).forEach { waveFileUrls.add(it) } } }
                            }.awaitAll()
                        }

                        val filesList = waveFileUrls.filter { !visitedUrls.contains(it) }
                        if (filesList.isEmpty()) continue
                        val totalFiles = filesList.size
                        val doneFiles = AtomicInteger(0)
                        coroutineScope {
                            filesList.map { fileUrl ->
                                async {
                                    crawlResourceRecursive(fileUrl, 1)
                                    val done = doneFiles.incrementAndGet()
                                    if (done % 40 == 0 || done == totalFiles) {
                                        NetworkResolver.log("Волна $wave: $done/$totalFiles файлов (оч. ${queuedCounter.get()})")
                                    }
                                }
                            }.awaitAll()
                        }
                    }

                    // Фаза внешней разведки: обходим сторонние зеркала, пастбины, воркеры и форумы, найденные внутри GitHub
                    val externalMirrorLeads = unexploredLeadsPool
                        .filter { !visitedUrls.contains(it) && !disabledSourcesSet.contains(it) }
                        .sortedByDescending { scoreLinkByContext(it, it) }
                        .take(150)

                    if (externalMirrorLeads.isNotEmpty()) {
                        NetworkResolver.log("🌐 [Внешняя разведка] Переход с GitHub на ${externalMirrorLeads.size} сторонних источников и зеркал...")
                        coroutineScope {
                            externalMirrorLeads.map { extUrl ->
                                async { crawlResourceRecursive(extUrl, 1, parentUrl = "EXTERNAL_DISCOVERY", triggerElement = "MIRROR_LEAD") }
                            }.awaitAll()
                        }
                    }

                    activeSeeds.forEach { seed ->
                        val h = try { URI(seed).host?.lowercase()?.removePrefix("www.") ?: "" } catch (_: Exception) { "" }
                        val isSearchEngine = listOf("google.", "yandex.", "rambler.", "bing.", "duckduckgo.", "github.com", "gitlab.com", "codeberg.org", "t.me").any { h.contains(it) }
                        if (h.isNotEmpty() && !isSearchEngine) {
                            val hasGoldOnHost = goldYieldByUrl.keys.any { it.lowercase().contains(h) }
                            val hasPendingOnHost = unexploredLeadsPool.any { it.lowercase().contains(h) && !brainVisitedMemory.contains(it) }
                            if (!hasGoldOnHost && !hasPendingOnHost) {
                                exhaustedDomains.add(h)
                            }
                        }
                    }
                    eliteTestQueue.close()
                    standardTestQueue.close()
                }

                scoutJob.join()
                testersJob.join()
                uiUpdaterJob.cancel()

                saveLearnedBrainState()
                saveResumeState(false, bsOnlyMode, targetSpeedMbps, emptyList(), emptyList())
                val usefulSec = String.format("%.1f", usefulTimeMsTotal.get() / 1000.0)
                val wasteSec = String.format("%.1f", wasteTimeMsTotal.get() / 1000.0)
                NetworkResolver.log(
                    "\n[SUMMARY_TIME_BALANCE]\n" +
                    "+ USEFUL_TIME_SEC = $usefulSec\n" +
                    "- WASTE_TIME_SEC  = $wasteSec\n" +
                    "# BLOCKED_BY_RULE = ${skippedByGlobalRuleCount.get()}\n" +
                    "# GOLD_SOURCES    = ${goldYieldByUrl.size}"
                )

                val finalSnapshot = fullFoundStorage.values.toList()
                updateBucketsAndAnalytics(finalSnapshot, isBlackout)
                val bsTotal = bucketTotalCounts["BS_REAL"]?.get() ?: 0L
                val aliveTotal = bucketTotalCounts.values.sumOf { it.get() }
                _statusText.value = "[$regionCode] Готово! БС: $bsTotal | Живых: $aliveTotal"
            } finally {
                _isScanning.value = false
                flushAndCloseDiskWriters()
                saveLearnedBrainState()
                NetworkResolver.flushLogs()
            }
        }
    }
    private suspend fun discoverDomainStructure(hostOrigin: String): List<String> {
        if (hostOrigin.isBlank() || hostOrigin.contains("://api.") || !mappedDomains.add(hostOrigin)) return emptyList()
        val discoveredPaths = linkedSetOf<String>()
        val interestingMarkers = listOf("vless", "v2ray", "reality", "sub", "node", "proxy", "white", "bypass", "config", "file", "list", "blog", "forum", "topic", "thread", "post")

        val robotsTxt = NetworkResolver.fetchText("$hostOrigin/robots.txt", silent = true, timeoutMs = 3000)
        if (robotsTxt != null) {
            robotsTxt.lineSequence().forEach { line ->
                val trimmed = line.trim()
                if (trimmed.startsWith("Sitemap:", ignoreCase = true)) {
                    val smUrl = trimmed.substringAfter(":").trim()
                    if (smUrl.startsWith("http")) discoveredPaths.add(smUrl)
                } else if (trimmed.startsWith("Allow:", ignoreCase = true) || trimmed.startsWith("Disallow:", ignoreCase = true)) {
                    val path = trimmed.substringAfter(":").trim()
                    if (path.startsWith("/") && path.length > 2 && interestingMarkers.any { path.lowercase().contains(it) }) {
                        discoveredPaths.add(hostOrigin + path.replace("*", ""))
                    }
                }
            }
        }

        val sitemapXml = NetworkResolver.fetchText("$hostOrigin/sitemap.xml", silent = true, timeoutMs = 3500)
        if (sitemapXml != null) {
            Regex("""<loc>\s*(https?://[^<\s]+)\s*</loc>""", RegexOption.IGNORE_CASE).findAll(sitemapXml).forEach { m ->
                val loc = m.groupValues[1].trim()
                if (interestingMarkers.any { loc.lowercase().contains(it) } && discoveredPaths.size < 40) {
                    discoveredPaths.add(loc)
                }
            }
        }
        return discoveredPaths.toList()
    }

    private fun extractNativeSearchFormsAndNav(baseUrl: String, htmlChunk: String, keywords: List<String>): List<String> {
        val generatedUrls = linkedSetOf<String>()
        val baseUri = try { URI(baseUrl) } catch (_: Exception) { null } ?: return emptyList()

        Regex("""<form\b([^>]*)>(.*?)</form>""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
            .findAll(htmlChunk).forEach { formMatch ->
                val formAttrs = formMatch.groupValues[1]
                val formBody = formMatch.groupValues[2]
                val method = Regex("""method\s*=\s*["']?(\w+)""", RegexOption.IGNORE_CASE).find(formAttrs)?.groupValues?.get(1)?.uppercase() ?: "GET"
                if (method == "GET") {
                    val actionRaw = Regex("""action\s*=\s*["']([^"']*)["']""", RegexOption.IGNORE_CASE).find(formAttrs)?.groupValues?.get(1) ?: ""
                    val inputName = Regex("""<input\b[^>]*name\s*=\s*["']([^"']+)["'][^>]*>""", RegexOption.IGNORE_CASE)
                        .findAll(formBody)
                        .map { it.groupValues[1] }
                        .firstOrNull { n -> n.lowercase() in listOf("q", "s", "query", "search", "text", "keyword", "term") }

                    if (!inputName.isNullOrBlank()) {
                        val resolvedAction = try {
                            if (actionRaw.isBlank()) baseUrl else baseUri.resolve(actionRaw).toString()
                        } catch (_: Exception) { baseUrl }
                        val sep = if (resolvedAction.contains("?")) "&" else "?"
                        for (kw in keywords.take(6)) {
                            generatedUrls.add("$resolvedAction$sep$inputName=${URLEncoder.encode(kw, "UTF-8")}")
                        }
                    }
                }
            }

        val navMarkers = listOf("vless", "v2ray", "reality", "proxy", "config", "file", "sub", "blog", "forum", "topic", "news", "list", "каталог", "статьи", "форум", "файлы")
        Regex("""<nav\b[^>]*>(.*?)</nav>""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
            .findAll(htmlChunk).forEach { navMatch ->
                Regex("""href\s*=\s*["']([^"'#]+)["']""", RegexOption.IGNORE_CASE).findAll(navMatch.groupValues[1]).forEach { hrefMatch ->
                    val rawHref = hrefMatch.groupValues[1].trim()
                    if (!rawHref.startsWith("javascript:") && !rawHref.startsWith("mailto:")) {
                        try {
                            val full = baseUri.resolve(rawHref).toString()
                            if (navMarkers.any { full.lowercase().contains(it) }) generatedUrls.add(full)
                        } catch (_: Exception) {}
                    }
                }
            }
        return generatedUrls.toList()
    }
    private fun extractVlessFromStructuredJson(rawJson: String): List<String> {
        val result = mutableListOf<String>()
        try {
            val root = JSONObject(rawJson)
            val outbounds = root.optJSONArray("outbounds") ?: return emptyList()
            for (i in 0 until outbounds.length()) {
                val ob = outbounds.optJSONObject(i) ?: continue
                if (ob.optString("type").lowercase() != "vless") continue
                val server = ob.optString("server").takeIf { it.isNotBlank() } ?: continue
                val port = ob.optInt("server_port", 443)
                val uuid = ob.optString("uuid").takeIf { it.length >= 30 } ?: continue
                val tls = ob.optJSONObject("tls") ?: continue
                if (!tls.optBoolean("enabled", false)) continue
                val sni = tls.optString("server_name", server)
                val reality = tls.optJSONObject("reality")
                if (reality != null && reality.optBoolean("enabled", false)) {
                    val pbk = reality.optString("public_key").takeIf { it.length >= 32 } ?: continue
                    val sid = reality.optString("short_id", "")
                    result.add("vless://$uuid@$server:$port?encryption=none&flow=xtls-rprx-vision&security=reality&sni=$sni&fp=chrome&pbk=$pbk&sid=$sid&type=tcp#SingBox-Reality")
                } else {
                    result.add("vless://$uuid@$server:$port?encryption=none&security=tls&sni=$sni&fp=chrome&type=tcp#SingBox-TLS")
                }
            }
        } catch (_: Exception) {}
        return result
    }

    private fun scoreLinkByContext(url: String, contextSnippet: String): Int {
        val lowUrl = url.lowercase()
        val lowCtx = contextSnippet.lowercase()
        var score = 0

        if (Regex("""(vless|vmess|trojan|hysteria2|hy2|ss)://""").containsMatchIn(lowCtx)) score += 100

        val highValueMarkers = listOf(
            "subscribe", "subscription", "подписка", "зеркало", "mirror", "бесплатно", "free",
            "белые списки", "whitelist", "bypass", "обход", "reality", "vless", "v2ray", "xray",
            "sing-box", "singbox", "hysteria", "hy2", "trojan", "hiddify", "happ", "nekoray",
            "clash", "nodes", "серверы", "конфиг", "ключ", "cidr", "sni", "shadowsocks", "tuic"
        )
        if (highValueMarkers.any { lowCtx.contains(it) || lowUrl.contains(it) }) score += 35

        val rawMarkers = listOf(
            "/raw/", "raw.", "/sub", "api/v1/client", "workers.dev", "pages.dev",
            "gist.", "pastebin", "rentry", "gitlab", "codeberg", "gitea", ".txt", ".yaml", ".yml", ".json"
        )
        if (rawMarkers.any { lowUrl.contains(it) }) score += 30

        val trialMarkers = listOf("trial", "триал", "тест", "пробн", "промо", "gift", "подарок", "bot?start=")
        if (trialMarkers.any { lowCtx.contains(it) || lowUrl.contains(it) }) score += 25

        val offTopicStopWords = listOf(
            "/pricing", "/enterprise", "/copilot", "/marketplace", "/sponsors", "/features",
            "/customer-stories", "/solutions", "/about", "/careers", "/security", "/login", "/signup",
            "gpu", "nvidia", "cuda", "pytorch", "tensorflow", "llm", "stable-diffusion",
            "minecraft", "unity3d", "unreal-engine", "frontend", "react", "vue", "angular", "wordpress"
        )
        if (offTopicStopWords.any { lowUrl.contains(it) || lowCtx.contains(it) }) score -= 100

        return score
    }

    private fun isRelevantVpnTarget(urlOrRepo: String, contextText: String = ""): Boolean {
        return scoreLinkByContext(urlOrRepo, contextText) >= 25
    }

    private fun unwrapSearchRedirect(rawUrl: String): String {
        return try {
            val uri = URI(rawUrl)
            val host = uri.host?.lowercase() ?: return rawUrl
            val query = uri.rawQuery ?: return rawUrl
            if (host.contains("google.") && uri.path == "/url") {
                val target = Regex("""(?:^|&)q=([^&]+)""").find(query)?.groupValues?.get(1)
                if (!target.isNullOrBlank()) return java.net.URLDecoder.decode(target, "UTF-8")
            }
            if ((host.contains("yandex.") || host.contains("rambler.")) && query.contains("url=")) {
                val target = Regex("""(?:^|&)url=([^&]+)""").find(query)?.groupValues?.get(1)
                if (!target.isNullOrBlank()) return java.net.URLDecoder.decode(target, "UTF-8")
            }
            rawUrl
        } catch (_: Exception) {
            rawUrl
        }
    }
    private fun fetchAllRepoFileUrls(cfg: CrawlerConfig, repo: String): List<String> {
        val result = linkedSetOf<String>()
        val maxFiles = cfg.maxFilesPerRepo
        val cdnTemplates = cfg.repoFileCdnTemplates.ifEmpty { return emptyList() }
        val ignoredExts = listOf(
            ".png", ".jpg", ".jpeg", ".gif", ".svg", ".ico", ".webp",
            ".mp4", ".mp3", ".avi", ".mov", ".zip", ".rar", ".7z", ".tar", ".gz",
            ".exe", ".apk", ".pdf", ".woff", ".woff2", ".ttf", ".eot",
            ".py", ".go", ".rs", ".java", ".kt", ".cpp", ".c", ".h", ".sh", ".bat", ".ts", ".js", ".css"
        )

        fun isAllowedFile(path: String): Boolean {
            val lower = path.lowercase()
            return !ignoredExts.any { lower.endsWith(it) } &&
                    !lower.contains("license") &&
                    !lower.contains("gitignore") &&
                    !lower.contains("dockerfile")
        }

        fun addCdnUrls(branch: String, path: String) {
            for (tpl in cdnTemplates) {
                if (result.size < maxFiles * cdnTemplates.size) {
                    result.add(tpl.replace("{repo}", repo).replace("{branch}", branch).replace("{path}", path))
                }
            }
        }

        val detectedBranches = linkedSetOf("main", "master")
        val repoHtml = if (cfg.repoWebBaseUrl.isNotBlank()) {
            NetworkResolver.fetchText(cfg.repoWebBaseUrl.trimEnd('/') + "/$repo", silent = true, timeoutMs = 4000)
        } else null

        if (repoHtml != null) {
            Regex(""""defaultBranch"\s*:\s*"([^"]+)"""").find(repoHtml)?.groupValues?.get(1)?.let {
                detectedBranches.add(it)
            }
        }

        val commonFiles = listOf(
            "README.md", "sub.txt", "sub", "all", "all.txt", "nodes", "nodes.txt",
            "white.txt", "white", "bypass.txt", "checked.txt", "vless.txt", "vless",
            "reality.txt", "mix.txt", "ru.txt", "WHITE-CIDR-RU-checked.txt", "WHITE-SNI-RU-checked.txt"
        )
        for (br in detectedBranches.take(2)) {
            for (cf in commonFiles) {
                if (result.size < maxFiles * cdnTemplates.size) addCdnUrls(br, cf)
            }
        }

        for (apiTpl in cfg.repoTreeApiTemplates) {
            for (br in detectedBranches.take(3)) {
                val apiUrl = apiTpl.replace("{repo}", repo).replace("{branch}", br)
                val treeJson = NetworkResolver.fetchText(apiUrl, silent = true, timeoutMs = 3500)
                if (treeJson != null && treeJson.contains("\"tree\"")) {
                    try {
                        val treeArr = JSONObject(treeJson).optJSONArray("tree")
                        if (treeArr != null) {
                            for (i in 0 until treeArr.length()) {
                                if (result.size >= maxFiles) break
                                val item = treeArr.optJSONObject(i) ?: continue
                                if (item.optString("type") == "blob") {
                                    val path = item.optString("path")
                                    if (isAllowedFile(path)) addCdnUrls(br, path)
                                }
                            }
                        }
                        return result.toList()
                    } catch (_: Exception) {}
                }
            }
        }

        if (repoHtml != null) {
            Regex(""""path"\s*:\s*"([^"]+)"""").findAll(repoHtml).forEach { m ->
                val path = m.groupValues[1]
                if (isAllowedFile(path) && result.size < maxFiles * cdnTemplates.size) {
                    for (br in detectedBranches.take(2)) addCdnUrls(br, path)
                }
            }
            Regex("""href="/${Regex.escape(repo)}/blob/([^/]+)/([^"]+)"""").findAll(repoHtml).forEach { m ->
                val br = m.groupValues[1]
                val filePath = m.groupValues[2]
                if (isAllowedFile(filePath) && result.size < maxFiles * cdnTemplates.size) {
                    addCdnUrls(br, filePath)
                }
            }
        }
        return result.toList()
    }
    private fun extractSmartLinks(baseUrl: String, line: String): List<String> {
        val found = linkedSetOf<String>()
        val cleanBaseUrl = baseUrl.replace("://www.", "://", ignoreCase = true)
        val baseUri = try { URI(cleanBaseUrl) } catch (_: Exception) { null }
        val baseHost = baseUri?.host?.lowercase() ?: ""

        val trashExtensions = listOf(".png", ".jpg", ".jpeg", ".gif", ".svg", ".ico", ".css", ".js", ".woff", ".ttf", ".mp4", ".apk", ".exe", ".zip", ".rar")
        val trashPaths = listOf("/login", "/register", "/signup", "/logout", "/cart", "/privacy", "/terms", "/cookie", "/share?", "/member", "/user/")

        Regex("""<a\s+[^>]*href\s*=\s*["']([^"'#]+)["'][^>]*>(.*?)</a>""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
            .findAll(line).forEach { m ->
                val rawHref = m.groupValues[1].trim()
                val anchorText = m.groupValues[2].replace(Regex("<[^>]+>"), " ")
                if (rawHref.startsWith("javascript:") || rawHref.startsWith("mailto:")) return@forEach

                val resolved = try {
                    if (rawHref.startsWith("http")) rawHref else baseUri?.resolve(rawHref)?.toString() ?: ""
                } catch (_: Exception) { "" }

                val fullUrl = unwrapSearchRedirect(resolved)
                if (fullUrl.startsWith("http")) {
                    val urlLow = fullUrl.lowercase()
                    val targetHost = try { URI(fullUrl).host?.lowercase() ?: "" } catch (_: Exception) { "" }
                    val isSameSiteNested = baseHost.isNotEmpty() && targetHost == baseHost && !urlLow.contains("#")
                    val isAnySubOrFile = !urlLow.endsWith(".html") && !urlLow.endsWith(".php") && !urlLow.endsWith("/")
                    if (isSameSiteNested || isAnySubOrFile || isRelevantVpnTarget(fullUrl, anchorText)) {
                        found.add(fullUrl)
                    }
                }
            }

        val cleanLine = line.replace("\\/", "/")
        Regex("""https?://[^\s"'<>()\[\]]+""").findAll(cleanLine).forEach { m ->
            val u = unwrapSearchRedirect(m.value.trimEnd('.', ',', ';'))
            val l = u.lowercase()
            val targetHost = try { URI(u).host?.lowercase() ?: "" } catch (_: Exception) { "" }
            val isSameSite = baseHost.isNotEmpty() && targetHost == baseHost
            val isAggregator = l.contains("t.me/") || l.contains("?before=") || l.contains("workers.dev") || l.contains("pages.dev") || l.contains("gist") || l.contains("rentry") || l.contains("pastebin") || l.contains("telegra.ph") || l.contains("jsdelivr") || l.contains("/sub") || l.contains("/raw")
            if (isSameSite || isAggregator || isRelevantVpnTarget(u)) {
                found.add(u)
            }
        }

        // Извлекаем скрытые упоминания источников без http:// из тегов ключей (#t.me/..., #https://github.com...) и текста
        val decodedLine = try { java.net.URLDecoder.decode(cleanLine, "UTF-8") } catch (_: Throwable) { cleanLine }
        Regex("""(?:^|[\s#@|(\["'])((?:t\.me|telegram\.me)/[a-zA-Z0-9_]{5,40})""", RegexOption.IGNORE_CASE)
            .findAll(decodedLine).forEach { m ->
                val slug = m.groupValues[1].substringAfter("/").removePrefix("s/").substringBefore("/")
                if (slug.length >= 5) {
                    val tgWebFeed = listOf("https:/", "t.me", "s", slug).joinToString("/")
                    found.add(tgWebFeed)
                }
            }
        Regex("""(?:^|[\s#@|(\["'])(github\.com/[a-zA-Z0-9_.-]+/[a-zA-Z0-9_.-]+)""", RegexOption.IGNORE_CASE)
            .findAll(decodedLine).forEach { m ->
                val repoPath = m.groupValues[1].trimEnd('.', ',', ';', ')')
                if (isRelevantVpnTarget(repoPath)) {
                    found.add("https://$repoPath")
                }
            }
        Regex("""(?:^|[\s#@|(\["'])((?:rentry\.co|rentry\.org|pastebin\.com|telegra\.ph)/[a-zA-Z0-9_-]{3,40})""", RegexOption.IGNORE_CASE)
            .findAll(decodedLine).forEach { m ->
                found.add("https://${m.groupValues[1]}")
            }

        if (baseHost == "t.me" || baseHost == "telegram.me") {
            val rawSlug = baseUri?.path?.trim('/')?.removePrefix("s/")?.substringBefore('/') ?: ""
            if (rawSlug.length > 4) {
                val tgPrefix = listOf("https:/", "t.me", "s").joinToString("/")
                if (rawSlug.lowercase().endsWith("bot")) {
                    val baseName = rawSlug.dropLast(3).trimEnd('_')
                    found.add("$tgPrefix/$baseName")
                    found.add("$tgPrefix/${baseName}_news")
                    found.add("$tgPrefix/${baseName}_info")
                    found.add("$tgPrefix/${baseName}_channel")
                    found.add("$tgPrefix/${baseName}_sub")
                    found.add("$tgPrefix/${baseName}_free")
                } else {
                    found.add("$tgPrefix/$rawSlug")
                }
            }
        }

        return found.map { NetworkResolver.normalizeToDirectRawUrl(it) }.filter { url ->
            val l = url.lowercase()
            if (trashExtensions.any { l.endsWith(it) } || trashPaths.any { l.contains(it) }) return@filter false
            if (url.contains("&host=") || url.contains("&path=") || url.contains("》")) return@filter false
            if (Regex("""[?&/]page[=/](2[6-9]|[3-9]\d|\d{3,})""").containsMatchIn(l)) return@filter false
            // Отсекаем обрезанные голые домены без пути (например https://example.com), если в них нет явных маркеров раздачи
            val parsed = try { URI(url) } catch (_: Exception) { null }
            val pathPart = parsed?.path?.trim('/').orEmpty()
            if (pathPart.isEmpty() && scoreLinkByContext(url, url) < 30) return@filter false
            true
        }.distinct().toList()
    }
    private fun extractRepoNamesFromHtml(html: String): List<String> {
        val blacklist = setOf("features", "topics", "trending", "collections", "events", "sponsors", "login", "signup", "search", "settings", "about", "pricing", "orgs", "apps")
        val found = linkedSetOf<String>()

        Regex(""""full_name"\s*:\s*"([a-zA-Z0-9_.-]+/[a-zA-Z0-9_.-]+)"""").findAll(html).forEach { m ->
            val repo = m.groupValues[1]
            if (!blacklist.contains(repo.substringBefore("/").lowercase()) && isRelevantVpnTarget(repo)) {
                found.add(repo)
            }
        }

        Regex("""href="/([a-zA-Z0-9_.-]+/[a-zA-Z0-9_.-]+)"""")
            .findAll(html).mapNotNull { it.groupValues.drop(1).firstOrNull() }
            .filter { !blacklist.contains(it.substringBefore("/").lowercase()) && !it.contains(".") && isRelevantVpnTarget(it) }
            .forEach { found.add(it) }

        return found.toList()
    }

    private fun updateBucketsAndAnalytics(nodes: List<VpnNode>, isBlackout: Boolean) {
        val result = mutableListOf<CountryBucket>()
        val userCity = getUserCityInput()
        val userCountry = getResolvedUserCountryCode()

        // 1. БС-ПРОБИВ (локальные белые шлюзы города/страны)
        val allBs = nodes.filter { it.isBypassBs }
            .sortedWith(compareBy({ it.isFallbackOnly }, { it.pingMs }, { -it.priorityScore }))
        val totalBsDisk = allBs.size
        if (allBs.isNotEmpty()) {
            val title = if (isBlackout) "БС-ПРОБИВ [$userCity] ($totalBsDisk)" else "БС-ПРОБИВ SNI [$userCity] ($totalBsDisk)"
            result.add(
                CountryBucket(
                    countryCode = "BS_REAL",
                    countryName = title,
                    flag = "🛡️",
                    nodes = allBs.take(700),
                    totalNodesCount = totalBsDisk,
                    health = RegionHealth.WHITE_LIST_BS,
                    minPing = allBs.minOfOrNull { it.pingMs } ?: 0L,
                    maxSpeedMbps = allBs.maxOfOrNull { it.estimatedMbps } ?: 0f,
                    avgLoadPercent = if (allBs.isNotEmpty()) allBs.map { it.loadPercent }.average().toInt() else 0,
                    avgLongevityHours = if (allBs.isNotEmpty()) allBs.map { it.longevityHours }.average().toInt() else 12,
                    reliableCount = allBs.count { it.longevityHours >= 6 }
                )
            )
        }

        // 2. Надёжные монолиты по странам (прогноз живучести >= 6 часов)
        val reliableNormal = nodes.filter { !it.isBypassBs && !it.isFallbackOnly && it.longevityHours >= 6 }
        val countryBuckets = reliableNormal.groupBy { it.countryCode }.mapNotNull { (code, list) ->
            val f = list.firstOrNull() ?: return@mapNotNull null
            val s = list.sortedWith(compareBy({ -it.longevityHours }, { it.pingMs }))
            val minP = s.minOf { it.pingMs }
            val avgL = s.map { it.loadPercent }.average().toInt()
            val avgLong = s.map { it.longevityHours }.average().toInt()
            val relCount = s.count { it.longevityHours >= 6 }
            val totalDisk = (bucketTotalCounts[code]?.get() ?: s.size.toLong()).toInt()
            val h = when {
                s.size >= 3 && minP < 120L && avgL <= 45 -> RegionHealth.EXCELLENT
                else -> RegionHealth.MODERATE
            }
            CountryBucket(
                countryCode = code,
                countryName = "${f.countryName} (всего $totalDisk)",
                flag = f.flag,
                nodes = s.take(700),
                totalNodesCount = totalDisk,
                health = h,
                minPing = minP,
                maxSpeedMbps = s.maxOf { it.estimatedMbps },
                avgLoadPercent = avgL,
                avgLongevityHours = avgLong,
                reliableCount = relCount
            )
        }.sortedWith(compareBy({ it.health.ordinal }, { -it.avgLongevityHours }, { it.minPing }))
        result.addAll(countryBuckets)

        val shortLived = nodes.filter { !it.isBypassBs && !it.isFallbackOnly && it.longevityHours < 6 }
            .sortedWith(compareBy({ -it.longevityHours }, { it.pingMs }))
        val totalShortDisk = shortLived.size
        if (shortLived.isNotEmpty()) {
            result.add(
                CountryBucket(
                    countryCode = "SHORT_LIVED",
                    countryName = "Живые, но недолговечные < 6ч (всего $totalShortDisk)",
                    flag = "⏳",
                    nodes = shortLived.take(1000),
                    totalNodesCount = totalShortDisk,
                    health = RegionHealth.SHORT_LIVED,
                    minPing = shortLived.minOfOrNull { it.pingMs } ?: 0L,
                    maxSpeedMbps = shortLived.maxOfOrNull { it.estimatedMbps } ?: 0f,
                    avgLoadPercent = if (shortLived.isNotEmpty()) shortLived.map { it.loadPercent }.average().toInt() else 65,
                    avgLongevityHours = if (shortLived.isNotEmpty()) shortLived.map { it.longevityHours }.average().toInt() else 3,
                    reliableCount = 0
                )
            )
        }

        // 4. Архив (только живые, но медленные/перегруженные узлы)
        val slowReserve = nodes.filter { !it.isBypassBs && it.isFallbackOnly }.sortedBy { it.pingMs }
        val totalSlowDisk = slowReserve.size
        if (slowReserve.isNotEmpty()) {
            result.add(
                CountryBucket(
                    countryCode = "SLOW_RESERVE",
                    countryName = "Архив медленных / перегруженных живых (всего $totalSlowDisk)",
                    flag = "🐢",
                    nodes = slowReserve.take(3000),
                    totalNodesCount = totalSlowDisk,
                    health = RegionHealth.DEGRADED,
                    minPing = slowReserve.minOfOrNull { it.pingMs } ?: 0L,
                    maxSpeedMbps = slowReserve.maxOfOrNull { it.estimatedMbps } ?: 0f,
                    avgLoadPercent = if (slowReserve.isNotEmpty()) slowReserve.map { it.loadPercent }.average().toInt() else 85,
                    avgLongevityHours = 2,
                    reliableCount = 0
                )
            )
        }

        _buckets.value = result

        val totalAliveDisk = bucketTotalCounts.values.sumOf { it.get() }.toInt()
        val globalLoad = if (nodes.isNotEmpty()) nodes.map { it.loadPercent }.average().toInt() else 0
        val avgPingAll = if (nodes.isNotEmpty()) nodes.map { it.pingMs }.average().toLong() else 0L
        val avgSpeedAll = if (nodes.isNotEmpty()) nodes.map { it.estimatedMbps }.average().toFloat() else 0f

        val bestMonolith = countryBuckets.maxByOrNull { (it.reliableCount * 10) + (it.avgLongevityHours * 5) - it.avgLoadPercent }
            ?: result.firstOrNull { it.countryCode == "BS_REAL" }

        _analytics.value = ScoutAnalyticsSummary(
            userCityLabel = userCity,
            userCountryCode = userCountry,
            activeCityTowersInfo = cachedCityTowersSummary,
            totalScannedNodes = totalAliveDisk,
            totalAliveNodes = totalAliveDisk,
            totalBsNodes = totalBsDisk,
            totalShortLivedNodes = totalShortDisk,
            totalOverloadedNodes = totalSlowDisk,
            globalAvgLoadPercent = globalLoad,
            avgPingMs = avgPingAll,
            avgSpeedMbps = avgSpeedAll,
            bestMonolithCountryCode = bestMonolith?.countryCode ?: "",
            bestMonolithCountryName = bestMonolith?.countryName ?: "Ожидание данных...",
            bestMonolithFlag = bestMonolith?.flag ?: "⏳",
            bestMonolithReason = if (bestMonolith != null) {
                "Нагрузка ~${bestMonolith.avgLoadPercent}% • Живучесть ~${bestMonolith.avgLongevityHours}ч • Надёжных: ${bestMonolith.reliableCount}"
            } else "Запустите сканирование",
            countryRankings = (listOfNotNull(result.find { it.countryCode == "BS_REAL" }) + countryBuckets + listOfNotNull(result.find { it.countryCode == "SHORT_LIVED" })).take(15)
        )
    }
    data class DormantNodeRecord(
        val candidate: SpeedAndTunnelTester.RawNodeCandidate,
        val resolvedIp: String = "",
        val reason: String = "",
        val firstDeadAtMs: Long = System.currentTimeMillis(),
        val lastCheckedAtMs: Long = System.currentTimeMillis()
    )

    private val offlineVaultFile by lazy { File(context.filesDir, "offline_gold_vault.json") }
    private val dormantPool = ConcurrentHashMap<String, DormantNodeRecord>()

    private val _dormantCount = MutableStateFlow(0)
    val dormantCount: StateFlow<Int> = _dormantCount

    private val _isRecheckingDormant = MutableStateFlow(false)
    val isRecheckingDormant: StateFlow<Boolean> = _isRecheckingDormant

    fun getActiveBsVaultName(): String =
        prefs.getString("bs_vault_label", "Золотой БС-архив (Документы)") ?: "Золотой БС-архив"

    fun bindExternalBsVaultUri(uri: Uri): Boolean {
        return try {
            val txt = context.contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }
            val trimmed = txt?.trim().orEmpty()
            if (trimmed.startsWith("[") || trimmed.startsWith("{")) {
                longTermBsVaultFile.writeText(trimmed)
                prefs.edit()
                    .putString("external_bs_vault_uri", uri.toString())
                    .putString("bs_vault_label", uri.lastPathSegment ?: "scout_bs_gold_vault.json")
                    .apply()
                loadLongTermBsVaultCandidates()
                true
            } else false
        } catch (_: Throwable) { false }
    }

    fun exportBsVaultToUri(uri: Uri): Boolean {
        return try {
            val json = com.google.gson.Gson().toJson(longTermBsMap.values.toList())
            longTermBsVaultFile.writeText(json)
            context.contentResolver.openOutputStream(uri)?.bufferedWriter()?.use { it.write(json) }
            true
        } catch (_: Throwable) { false }
    }

    fun persistAllStateOnBackground() {
        saveOfflineGoldVault()
        saveLongTermBsVaultToExternalUri()
        saveLearnedBrainState()
        if (_isScanning.value) {
            saveResumeState(
                active = true,
                bsOnlyMode = false,
                targetSpeed = 95f,
                pendingUrls = unexploredLeadsPool.filter { !brainVisitedMemory.contains(it) },
                pendingRepos = learnedReposPool.toList()
            )
        }
    }

    fun getPublicAppFolder(): File = File(
        android.os.Environment.getExternalStoragePublicDirectory(android.os.Environment.DIRECTORY_DOCUMENTS),
        "NetScoutShield"
    ).apply { mkdirs() }

    private val lastPendingUrlsSnapshot = ConcurrentHashMap.newKeySet<String>()
    private val lastPendingReposSnapshot = ConcurrentHashMap.newKeySet<String>()
    @Volatile private var lastScanBsOnlyFlag: Boolean = false
    @Volatile private var lastScanTargetSpeed: Float = 95f

    fun getPublicAppFolder(): File = File(
        android.os.Environment.getExternalStoragePublicDirectory(android.os.Environment.DIRECTORY_DOCUMENTS),
        "NetScoutShield"
    ).apply { mkdirs() }

    private fun getNativeBsVaultFile(): File = File(getPublicAppFolder(), "scout_bs_gold_vault.json")

    private fun mergeBsVaultFromRawJson(rawText: String, gson: com.google.gson.Gson) {
        val trimmed = rawText.trim()
        if (trimmed.startsWith("[")) {
            val oldArr = gson.fromJson(trimmed, Array<SpeedAndTunnelTester.RawNodeCandidate>::class.java)
            oldArr?.forEach { longTermBsMap.putIfAbsent("${it.host}:${it.port}", it) }
        } else if (trimmed.startsWith("{")) {
            val obj = JSONObject(trimmed)
            val bsArr = gson.fromJson(obj.optString("bsGoldNodes", "[]"), Array<SpeedAndTunnelTester.RawNodeCandidate>::class.java)
            bsArr?.forEach { longTermBsMap.putIfAbsent("${it.host}:${it.port}", it) }
        }
    }

    private fun saveLongTermBsVaultToExternalUri() {
        try {
            val gson = com.google.gson.Gson()
            val publicBsFile = getNativeBsVaultFile()

            // 1. Всегда сначала подчитываем существующие БС из внешнего файла, чтобы НИКОГДА не затереть старые
            if (publicBsFile.exists() && publicBsFile.length() > 5L) {
                try { mergeBsVaultFromRawJson(publicBsFile.readText(), gson) } catch (_: Throwable) {}
            }
            val extUri = prefs.getString("external_bs_vault_uri", null)
            if (!extUri.isNullOrBlank()) {
                try {
                    val extTxt = context.contentResolver.openInputStream(Uri.parse(extUri))?.bufferedReader()?.use { it.readText() }
                    if (!extTxt.isNullOrBlank()) mergeBsVaultFromRawJson(extTxt, gson)
                } catch (_: Throwable) {}
            }

            // 2. Собираем единый объект: Неразрушаемая БС-база + Снимок вкладок экрана + Точка продолжения поиска
            val liveScreenNodes = fullFoundStorage.values
                .filter { it.pingMs in 1..800L }
                .sortedByDescending { it.priorityScore }
                .take(1500)

            val stateRoot = JSONObject().apply {
                put("format", "NETSCOUT_BS_AND_SESSION_VAULT_V2")
                put("updatedAtMs", System.currentTimeMillis())
                put("userCity", getUserCityInput())
                put("activeTabBucket", ScoutVpnService.vpnSettings.value.autoPilotBucketCode)
                put("bsGoldNodes", JSONArray(gson.toJson(longTermBsMap.values.toList())))
                put("screenLiveNodes", JSONArray(gson.toJson(liveScreenNodes)))
                put("resumeBsOnlyMode", lastScanBsOnlyFlag)
                put("resumeTargetSpeed", lastScanTargetSpeed.toDouble())
                put("pendingUrls", JSONArray(lastPendingUrlsSnapshot.filter { !brainVisitedMemory.contains(it) }.take(800)))
                put("pendingRepos", JSONArray(lastPendingReposSnapshot.take(400)))
            }
            val finalJson = stateRoot.toString(2)

            longTermBsVaultFile.writeText(finalJson)
            publicBsFile.writeText(finalJson)
            if (!extUri.isNullOrBlank()) {
                context.contentResolver.openOutputStream(Uri.parse(extUri), "wt")?.bufferedWriter()?.use { it.write(finalJson) }
            }
        } catch (_: Throwable) {}
    }

    private fun loadLongTermBsVaultCandidates(): List<SpeedAndTunnelTester.RawNodeCandidate> {
        try {
            val gson = com.google.gson.Gson()
            val publicBsFile = getNativeBsVaultFile()
            val extUri = prefs.getString("external_bs_vault_uri", null)

            var loadedSourceRaw: String? = null
            if (publicBsFile.exists() && publicBsFile.length() > 5L) {
                loadedSourceRaw = publicBsFile.readText()
            } else if (!extUri.isNullOrBlank()) {
                try {
                    loadedSourceRaw = context.contentResolver.openInputStream(Uri.parse(extUri))?.bufferedReader()?.use { it.readText() }
                } catch (_: Throwable) {}
            } else if (longTermBsVaultFile.exists() && longTermBsVaultFile.length() > 5L) {
                loadedSourceRaw = longTermBsVaultFile.readText()
            }

            if (loadedSourceRaw.isNullOrBlank()) {
                // Создаём файл ровно один раз ТОЛЬКО если его ещё нигде нет
                saveLongTermBsVaultToExternalUri()
                return emptyList()
            }

            mergeBsVaultFromRawJson(loadedSourceRaw, gson)

            // Если это единый формат V2 — тихо восстанавливаем вкладки экрана и точку продолжения поиска
            if (loadedSourceRaw.trim().startsWith("{")) {
                val root = JSONObject(loadedSourceRaw)
                val screenArr = gson.fromJson(root.optString("screenLiveNodes", "[]"), Array<VpnNode>::class.java)
                if (screenArr != null && screenArr.isNotEmpty()) {
                    screenArr.forEach { node ->
                        fullFoundStorage["${node.resolvedIp}:${node.port}"] = node
                        val bKey = when {
                            node.isBypassBs -> "BS_REAL"
                            node.isFallbackOnly -> "SLOW_RESERVE"
                            node.longevityHours < 6 -> "SHORT_LIVED"
                            else -> node.countryCode
                        }
                        appendNodeToDisk(bKey, node)
                    }
                    flushAndCloseDiskWriters()
                    updateBucketsAndAnalytics(fullFoundStorage.values.toList(), false)
                }
                lastScanBsOnlyFlag = root.optBoolean("resumeBsOnlyMode", false)
                lastScanTargetSpeed = root.optDouble("resumeTargetSpeed", 95.0).toFloat()
                root.optJSONArray("pendingUrls")?.let { arr ->
                    for (i in 0 until arr.length()) {
                        val u = arr.optString(i)
                        if (u.startsWith("http")) {
                            lastPendingUrlsSnapshot.add(u)
                            unexploredLeadsPool.add(u)
                        }
                    }
                }
                root.optJSONArray("pendingRepos")?.let { arr ->
                    for (i in 0 until arr.length()) {
                        val r = arr.optString(i)
                        if (r.contains("/")) {
                            lastPendingReposSnapshot.add(r)
                            learnedReposPool.add(r)
                        }
                    }
                }
                if (screenArr != null && screenArr.isNotEmpty()) {
                    NetworkResolver.log("💾 Тихо восстановлено из единого сейфа: ${screenArr.size} вкладок, ${longTermBsMap.size} БС, ${lastPendingUrlsSnapshot.size} ссылок в очереди")
                }
            }
            _dormantCount.value = longTermBsMap.size
        } catch (_: Throwable) {}
        return longTermBsMap.values.toList()
    }
            val json = com.google.gson.Gson().toJson(longTermBsMap.values.toList())
            longTermBsVaultFile.writeText(json)
            publicBsFile.writeText(json)
            val extUri = prefs.getString("external_bs_vault_uri", null)
            if (!extUri.isNullOrBlank()) {
                context.contentResolver.openOutputStream(Uri.parse(extUri), "wt")?.bufferedWriter()?.use { it.write(json) }
            }
        } catch (_: Throwable) {}
    }

    fun archiveDormantCandidate(cand: SpeedAndTunnelTester.RawNodeCandidate) {
        recordDormantCandidate(cand, cand.host, "offline")
    }

    fun recordDormantCandidate(
        cand: SpeedAndTunnelTester.RawNodeCandidate,
        resolvedIp: String = "",
        reason: String = ""
    ) {
        val key = "${cand.host}:${cand.port}"
        val now = System.currentTimeMillis()
        val lowSni = cand.sni.lowercase()
        val lowHost = cand.host.lowercase()
        val isBsNode = (lastValidConfig?.bsSniKeywords?.any { lowSni.contains(it) || lowHost.contains(it) } == true) ||
            (lastValidConfig?.whitePrefixes?.any { resolvedIp.startsWith(it) || lowHost.startsWith(it) } == true)

        if (isBsNode) {
            longTermBsMap[key] = cand
            saveLongTermBsVaultToExternalUri()
            dormantPool[key] = DormantNodeRecord(
                candidate = cand,
                resolvedIp = resolvedIp.ifBlank { cand.host },
                reason = reason,
                firstDeadAtMs = now,
                lastCheckedAtMs = now
            )
        } else if (dormantPool.size < 1200) {
            dormantPool[key] = DormantNodeRecord(
                candidate = cand,
                resolvedIp = resolvedIp.ifBlank { cand.host },
                reason = reason,
                firstDeadAtMs = now,
                lastCheckedAtMs = now
            )
        }
        _dormantCount.value = longTermBsMap.size
    }

    private fun purgeExpiredDormantRecords() {
        val sevenDaysMs = 7L * 24L * 3600L * 1000L
        val cutoff = System.currentTimeMillis() - sevenDaysMs
        dormantPool.entries.removeIf { it.value.firstDeadAtMs < cutoff }
        _dormantCount.value = longTermBsMap.size
    }

    private fun saveDormantGraveyard() {
        saveLongTermBsVaultToExternalUri()
    }

    private fun loadDormantGraveyard() {
        try {
            // Удаляем старый мусорный файл на 10 ГБ, если он оставался от прошлых сборок
            val legacyFile = File(context.filesDir, "scout_dormant_db.json")
            if (legacyFile.exists()) legacyFile.delete()
            loadLongTermBsVaultCandidates()
            _dormantCount.value = longTermBsMap.size
            NetworkResolver.log("🛡️ Золотой БС-архив загружен: ${longTermBsMap.size} БС-узлов")
        } catch (_: Throwable) {}
    }

    suspend fun recheckDormantDatabaseNow(): Int = withContext(Dispatchers.IO) {
        if (_isRecheckingDormant.value || dormantPool.isEmpty()) return@withContext 0
        _isRecheckingDormant.value = true
        var revivedTotal = 0
        try {
            purgeExpiredDormantRecords()
            val regionCode = getResolvedUserCountryCode()
            val cfg = lastValidConfig ?: loadRuntimeConfig(getScriptText(), regionCode)
            val seenIps = ConcurrentHashMap.newKeySet<String>()
            val snapshot = dormantPool.entries.toList()
            NetworkResolver.log("🔄 [Проверка базы мёртвых] Запуск ручной перепроверки ${snapshot.size} серверов...")

            val sem = Semaphore(24)
            coroutineScope {
                snapshot.map { (dKey, rec) ->
                    async {
                        sem.withPermit {
                            val revived = SpeedAndTunnelTester.testNodePerformance(rec.candidate, 20f, false, seenIps) { input ->
                                evaluateNodeRules(input, cfg, regionCode, emptyList(), bsOnlyMode = false)
                            }
                            if (revived != null && revived.pingMs in 1..800L) {
                                dormantPool.remove(dKey)
                                fullFoundStorage["${revived.resolvedIp}:${revived.port}"] = revived
                                val bKey = when {
                                    revived.isBypassBs -> "BS_REAL"
                                    revived.isFallbackOnly -> "SLOW_RESERVE"
                                    revived.longevityHours < 6 -> "SHORT_LIVED"
                                    else -> revived.countryCode
                                }
                                appendNodeToDisk(bKey, revived)
                                revivedTotal++
                                NetworkResolver.log("♻️ [Ожил из базы] ${revived.flag} ${revived.resolvedIp}:${revived.port} (${revived.pingMs}мс, ~${revived.longevityHours}ч)")
                            } else {
                                dormantPool[dKey] = rec.copy(lastCheckedAtMs = System.currentTimeMillis())
                            }
                        }
                    }
                }.awaitAll()
            }
            _dormantCount.value = dormantPool.size
            saveDormantGraveyard()
            if (revivedTotal > 0) {
                flushAndCloseDiskWriters()
                saveOfflineGoldVault()
                updateBucketsAndAnalytics(fullFoundStorage.values.toList(), false)
            }
            NetworkResolver.log("✅ [Проверка базы мёртвых] Завершено. Ожило и возвращено на экран: $revivedTotal из ${snapshot.size}")
        } finally {
            _isRecheckingDormant.value = false
        }
        revivedTotal
    }

    private val monitorStrikeMap = ConcurrentHashMap<String, Int>()

    private fun startRealtimeReanimatorLoop() {
        CoroutineScope(Dispatchers.IO).launch {
            var cycle = 0
            while (isActive) {
                delay(18_000L)
                cycle++
                var uiDirty = false
                var droppedInCycle = 0

                // 1. Мониторим ТОЛЬКО 1 активную выбранную группу и только до 50 узлов (без перегруза сети)
                val selectedGroup = ScoutVpnService.vpnSettings.value.autoPilotBucketCode
                val targetBucketCode = if (selectedGroup == "ALL" || selectedGroup.isBlank()) {
                    _buckets.value.firstOrNull()?.countryCode ?: "BS_REAL"
                } else selectedGroup

                if (_isScanning.value) continue

                val activeTop50 = getNodesForBucketAndCategory(targetBucketCode, AccessCategory.ALL).take(50)
                val batchToProbe = activeTop50.shuffled().take(5)

                for (node in batchToProbe) {
                    val freshPing = SpeedAndTunnelTester.quickProbeLiveDelay(node)
                    val key = "${node.resolvedIp}:${node.port}"
                    if (freshPing == null || freshPing <= 3L || freshPing > 800L) {
                        val strikes = (monitorStrikeMap[key] ?: 0) + 1
                        monitorStrikeMap[key] = strikes
                        if (strikes >= 3) {
                            monitorStrikeMap.remove(key)
                            fullFoundStorage.remove(key)
                            droppedInCycle++
                            recordDormantCandidate(
                                SpeedAndTunnelTester.RawNodeCandidate(
                                    rawUri = node.rawUri,
                                    protocol = node.protocol,
                                    host = node.host,
                                    port = node.port,
                                    sni = node.sni,
                                    transport = "tcp"
                                ),
                                resolvedIp = node.resolvedIp,
                                reason = if (freshPing != null && freshPing > 800L) "Перегруз ${freshPing}мс (3/3)" else "Ушёл в -1 (3/3)"
                            )
                            uiDirty = true
                            NetworkResolver.log("📉 [Монитор $targetBucketCode] ${node.flag} ${node.resolvedIp}:${node.port} не ответил 3/3 -> в резерв, ищем замену...")
                        }
                    } else {
                        monitorStrikeMap.remove(key)
                        if (kotlin.math.abs(freshPing - node.pingMs) >= 15L) {
                            fullFoundStorage[key] = node.copy(pingMs = freshPing)
                            uiDirty = true
                        }
                    }
                }

                // 2. Если упали узлы или в активной группе < 50 серверов — сразу подтягиваем живую замену из резерва
                val currentGroupSize = getNodesForBucketAndCategory(targetBucketCode, AccessCategory.ALL).size
                val needReplacementCount = maxOf(droppedInCycle, if (currentGroupSize < 50) 3 else 0)
                if (needReplacementCount > 0 && dormantPool.isNotEmpty()) {
                    purgeExpiredDormantRecords()
                    val regionCode = getResolvedUserCountryCode()
                    val cfg = lastValidConfig ?: loadRuntimeConfig(getScriptText(), regionCode)
                    val seenIps = ConcurrentHashMap.newKeySet<String>()
                    var revivedForGroup = 0
                    val candidates = dormantPool.entries.shuffled().take(18)

                    for ((dKey, rec) in candidates) {
                        if (revivedForGroup >= needReplacementCount) break
                        val revived = SpeedAndTunnelTester.testNodePerformance(rec.candidate, 20f, false, seenIps) { input ->
                            evaluateNodeRules(input, cfg, regionCode, emptyList(), bsOnlyMode = (targetBucketCode == "BS_REAL"))
                        }
                        if (revived != null && revived.pingMs in 1..800L) {
                            dormantPool.remove(dKey)
                            fullFoundStorage["${revived.resolvedIp}:${revived.port}"] = revived
                            val bKey = when {
                                revived.isBypassBs -> "BS_REAL"
                                revived.isFallbackOnly -> "SLOW_RESERVE"
                                revived.longevityHours < 6 -> "SHORT_LIVED"
                                else -> revived.countryCode
                            }
                            appendNodeToDisk(bKey, revived)
                            revivedForGroup++
                            uiDirty = true
                            NetworkResolver.log("♻️ [Авто-замена $targetBucketCode] Ожил и добавлен: ${revived.flag} ${revived.resolvedIp} (${revived.pingMs}мс)")
                        }
                    }
                    _dormantCount.value = dormantPool.size
                }

                if (uiDirty) {
                    saveOfflineGoldVault()
                    saveDormantGraveyard()
                    updateBucketsAndAnalytics(fullFoundStorage.values.toList(), false)
                }
            }
        }
    }
    private fun saveOfflineGoldVault() {
        try {
            val allLiveNodes = fullFoundStorage.values
                .filter { it.pingMs in 1..800L }
                .sortedByDescending { it.priorityScore }
                .take(1200)
            if (allLiveNodes.isEmpty()) return
            offlineVaultFile.writeText(com.google.gson.Gson().toJson(allLiveNodes))
        } catch (_: Throwable) {}
    }

    private fun loadOfflineGoldVault() {
        try {
            if (!offlineVaultFile.exists() || offlineVaultFile.length() < 20L) return
            val arr = com.google.gson.Gson().fromJson(offlineVaultFile.readText(), Array<VpnNode>::class.java) ?: return
            if (arr.isEmpty()) return
            arr.forEach { node ->
                fullFoundStorage["${node.resolvedIp}:${node.port}"] = node
                val bKey = when {
                    node.isBypassBs -> "BS_REAL"
                    node.isFallbackOnly -> "SLOW_RESERVE"
                    node.longevityHours < 6 -> "SHORT_LIVED"
                    else -> node.countryCode
                }
                appendNodeToDisk(bKey, node)
            }
            flushAndCloseDiskWriters()
            updateBucketsAndAnalytics(fullFoundStorage.values.toList(), false)
            NetworkResolver.log("💾 Восстановлены вкладки с экрана: ${arr.size} серверов (запускается фоновая постпроверка живых)")
        } catch (_: Throwable) {}
    }
	
	private val longTermBsVaultFile by lazy { File(context.filesDir, "scout_bs_vault.json") }
    private val longTermBsMap = ConcurrentHashMap<String, SpeedAndTunnelTester.RawNodeCandidate>()

    private fun saveNodeToLongTermBsVault(node: VpnNode) {
        try {
            val key = "${node.host}:${node.port}"
            longTermBsMap[key] = SpeedAndTunnelTester.RawNodeCandidate(
                rawUri = node.rawUri,
                protocol = node.protocol,
                host = node.host,
                port = node.port,
                sni = node.sni,
                transport = "tcp",
                sourceUrl = "bs-long-vault"
            )
            longTermBsVaultFile.writeText(com.google.gson.Gson().toJson(longTermBsMap.values.toList()))
        } catch (_: Throwable) {}
    }

    private fun loadLongTermBsVaultCandidates(): List<SpeedAndTunnelTester.RawNodeCandidate> {
        try {
            val extUri = prefs.getString("external_bs_vault_uri", null)
            if (!extUri.isNullOrBlank()) {
                try {
                    val extTxt = context.contentResolver.openInputStream(Uri.parse(extUri))?.bufferedReader()?.use { it.readText() }
                    if (!extTxt.isNullOrBlank() && extTxt.trim().startsWith("[")) {
                        longTermBsVaultFile.writeText(extTxt)
                    }
                } catch (_: Throwable) {}
            }
            if (longTermBsVaultFile.exists() && longTermBsVaultFile.length() > 10L) {
                val arr = com.google.gson.Gson().fromJson(
                    longTermBsVaultFile.readText(),
                    Array<SpeedAndTunnelTester.RawNodeCandidate>::class.java
                )
                arr?.forEach { longTermBsMap["${it.host}:${it.port}"] = it }
            }
        } catch (_: Throwable) {}
        return longTermBsMap.values.toList()
    }

    private val discoveredRootsSet = ConcurrentHashMap.newKeySet<String>()
    private val discoveredFilesMap = ConcurrentHashMap<String, String>()
    private val discoveredExternalChains = ConcurrentHashMap<String, String>()
    private val discoveredSourcesFile by lazy { File(context.filesDir, "scout_discovered_sources.txt") }

    private fun recordDiscoveredSourceLead(url: String, isDirectNodeFile: Boolean, originParent: String = "") {
        val clean = NetworkResolver.normalizeToDirectRawUrl(url).trim()
        if (!clean.startsWith("http")) return
        val rootPart = try {
            val u = URI(clean)
            val segs = u.path.trim('/').split('/').filter { it.isNotBlank() }
            if (segs.size >= 2) "${u.scheme}://${u.host}/${segs[0]}/${segs[1]}" else "${u.scheme}://${u.host}"
        } catch (_: Throwable) { "" }
        if (rootPart.isNotEmpty()) discoveredRootsSet.add(rootPart)

        if (isDirectNodeFile) {
            val hits = goldYieldByUrl[clean]?.get() ?: 1
            discoveredFilesMap[clean] = "живых: $hits | корень: ${originParent.ifBlank { rootPart }}"
        } else {
            unexploredLeadsPool.add(clean)
            if (originParent.isNotBlank() && originParent != clean) {
                discoveredExternalChains[clean] = originParent
            }
        }
        try {
            val sb = StringBuilder()
            sb.append("# === 1. КОРНИ И КАТАЛОГИ ДЛЯ ДОБАВЛЕНИЯ В scout_sources.txt (${discoveredRootsSet.size}) ===\n")
            discoveredRootsSet.sorted().forEach { sb.append(it).append("\n") }
            sb.append("\n# === 2. НАЙДЕННЫЕ ФАЙЛЫ С ЖИВЫМИ СЕРВЕРАМИ (${discoveredFilesMap.size}) ===\n")
            discoveredFilesMap.entries.sortedBy { it.key }.forEach { (fUrl, meta) ->
                sb.append("$fUrl   # ($meta)\n")
            }
            sb.append("\n# === 3. НОВЫЕ ИСТОЧНИКИ ПО ЦЕПОЧКЕ СНЕЖНОГО КОМА (${discoveredExternalChains.size}) ===\n")
            discoveredExternalChains.entries.take(300).forEach { (leadUrl, parentUrl) ->
                sb.append("$leadUrl   # добыто из: $parentUrl\n")
            }
            discoveredSourcesFile.writeText(sb.toString())
        } catch (_: Throwable) {}
    }

    fun getDiscoveredSourcesCount(): Int = discoveredRootsSet.size + discoveredFilesMap.size
    fun exportDiscoveredSourcesToUri(uri: Uri): Boolean {
        return try {
            context.contentResolver.openOutputStream(uri)?.bufferedWriter()?.use { out ->
                if (discoveredSourcesFile.exists() && discoveredSourcesFile.length() > 0L) {
                    out.write(discoveredSourcesFile.readText())
                } else {
                    out.write("# Добытых источников пока нет — запустите поиск\n")
                }
            }
            true
        } catch (_: Throwable) { false }
    }

    // --- Полный экспорт и импорт БД сессии (вкладки экрана, резерв, БС-сейф, разум и очередь) ---
    fun exportFullSessionDatabaseToUri(uri: Uri): Boolean {
        return try {
            val gson = com.google.gson.Gson()
            val root = JSONObject().apply {
                put("format", "V2RAY_SCOUT_FULL_SESSION_DB_V1")
                put("exportedAtMs", System.currentTimeMillis())
                put("userCity", getUserCityInput())
                put("activeTabBucket", ScoutVpnService.vpnSettings.value.autoPilotBucketCode)
                put("liveNodesJson", gson.toJson(fullFoundStorage.values.toList()))
                put("dormantNodesJson", gson.toJson(dormantPool.values.toList()))
                put("longTermBsJson", gson.toJson(longTermBsMap.values.toList()))
                put("discoveredRoots", JSONArray(discoveredRootsSet.toList()))
                put("discoveredFiles", JSONArray(discoveredFilesMap.keys.toList()))
                put("pendingLeads", JSONArray(unexploredLeadsPool.filter { !brainVisitedMemory.contains(it) }.take(800)))
                put("pendingRepos", JSONArray(learnedReposPool.take(400)))
                put("brainJson", getBrainJsonText())
            }
            context.contentResolver.openOutputStream(uri)?.bufferedWriter()?.use {
                it.write(root.toString(2))
            }
            true
        } catch (_: Throwable) { false }
    }

    fun importFullSessionDatabaseFromUri(uri: Uri): Int {
        return try {
            val raw = context.contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }
                ?: return 0
            val root = JSONObject(raw)
            if (root.optString("format") != "V2RAY_SCOUT_FULL_SESSION_DB_V1") return 0

            val gson = com.google.gson.Gson()
            root.optString("userCity").takeIf { it.isNotBlank() }?.let { setUserCityInput(it) }
            val savedBucket = root.optString("activeTabBucket", "ALL")
            if (savedBucket.isNotBlank()) {
                val cur = ScoutVpnService.vpnSettings.value
                ScoutVpnService.updateSettings(cur.copy(autoPilotBucketCode = savedBucket))
            }

            root.optString("brainJson").takeIf { it.startsWith("{") }?.let {
                internalBrainFile.writeText(it)
                loadBrainIntoMemory()
            }

            val liveArr = gson.fromJson(root.optString("liveNodesJson", "[]"), Array<VpnNode>::class.java)
            if (liveArr != null) {
                liveArr.forEach { node ->
                    fullFoundStorage["${node.resolvedIp}:${node.port}"] = node
                    val bKey = when {
                        node.isBypassBs -> "BS_REAL"
                        node.isFallbackOnly -> "SLOW_RESERVE"
                        node.longevityHours < 6 -> "SHORT_LIVED"
                        else -> node.countryCode
                    }
                    appendNodeToDisk(bKey, node)
                }
                flushAndCloseDiskWriters()
                saveOfflineGoldVault()
            }

            val dormantArr = gson.fromJson(root.optString("dormantNodesJson", "[]"), Array<DormantNodeRecord>::class.java)
            if (dormantArr != null) {
                dormantArr.forEach { rec ->
                    dormantPool["${rec.candidate.host}:${rec.candidate.port}"] = rec
                }
                _dormantCount.value = dormantPool.size
                saveDormantGraveyard()
            }

            val bsArr = gson.fromJson(root.optString("longTermBsJson", "[]"), Array<SpeedAndTunnelTester.RawNodeCandidate>::class.java)
            if (bsArr != null) {
                bsArr.forEach { c -> longTermBsMap["${c.host}:${c.port}"] = c }
                longTermBsVaultFile.writeText(gson.toJson(longTermBsMap.values.toList()))
            }

            root.optJSONArray("discoveredRoots")?.let { arr ->
                for (i in 0 until arr.length()) discoveredRootsSet.add(arr.optString(i))
            }
            root.optJSONArray("discoveredFiles")?.let { arr ->
              for (i in 0 until arr.length()) {
                  val f = arr.optString(i)
                  if (f.startsWith("http")) discoveredFilesMap[f] = "из БД сессии"
                }
            }
            root.optJSONArray("pendingLeads")?.let { arr ->
                for (i in 0 until arr.length()) unexploredLeadsPool.add(arr.optString(i))
            }
            root.optJSONArray("pendingRepos")?.let { arr ->
                for (i in 0 until arr.length()) learnedReposPool.add(arr.optString(i))
            }

            updateBucketsAndAnalytics(fullFoundStorage.values.toList(), false)
            NetworkResolver.log("💾 Восстановлена полная БД сессии: ${fullFoundStorage.size} живых вкладок, ${dormantPool.size} в резерве")
            fullFoundStorage.size
        } catch (_: Throwable) { 0 }
    }
}