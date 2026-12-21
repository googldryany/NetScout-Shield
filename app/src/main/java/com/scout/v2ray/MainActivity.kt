package com.scout.v2ray

import android.Manifest
import android.content.Intent
import android.net.VpnService
import android.provider.Settings
import com.scout.v2ray.engine.ScoutVpnService
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.*
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.style.TextOverflow
import com.scout.v2ray.engine.NetworkResolver
import com.scout.v2ray.engine.ScoutForegroundService
import com.scout.v2ray.engine.SmartScoutEngine
import com.scout.v2ray.model.*
import kotlinx.coroutines.launch
import kotlin.system.exitProcess

private enum class DrawerSubScreen {
    NONE,
    MODULES_AND_EXPERIENCE,
    XRAY_CORE_SETTINGS
}

private enum class ActiveMainPage {
    SEARCH,
    ANALYTICS,
    VPN
}

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
		ScoutVpnService.loadAllFirewallAndVpnPrefs(applicationContext)

        val permsToRequest = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            permsToRequest.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.S_V2) {
            permsToRequest.add(Manifest.permission.READ_EXTERNAL_STORAGE)
        }
        if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.Q) {
            permsToRequest.add(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        }
        if (permsToRequest.isNotEmpty()) {
            registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {}.launch(permsToRequest.toTypedArray())
        }
        try {
            val pm = getSystemService(android.os.PowerManager::class.java)
            if (pm != null && !pm.isIgnoringBatteryOptimizations(packageName)) {
                val battIntent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                    data = android.net.Uri.parse("package:$packageName")
                }
                startActivity(battIntent)
            }
        } catch (_: Throwable) {}

        if (ScoutForegroundService.engineInstance == null) {
            ScoutForegroundService.engineInstance = SmartScoutEngine(applicationContext)
        }
        val engine = ScoutForegroundService.engineInstance!!

        setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                val resumeScope = rememberCoroutineScope()
                LaunchedEffect(Unit) {
                    if (engine.hasUnfinishedSession() && !engine.isScanning.value) {
                        engine.tryAutoResumeIfInterrupted(resumeScope)
                    }
                }
                ScoutMainScreen(
                    engine = engine,
                    onStartBackgroundScan = { speed, bsOnly ->
                        val intent = Intent(this, ScoutForegroundService::class.java).apply {
                            action = ScoutForegroundService.ACTION_START
                            putExtra(ScoutForegroundService.EXTRA_SPEED, speed)
                            putExtra(ScoutForegroundService.EXTRA_BS_ONLY, bsOnly)
                        }
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(intent) else startService(intent)
                    },
                    onStopBackgroundScan = {
                        startService(Intent(this, ScoutForegroundService::class.java).apply { action = ScoutForegroundService.ACTION_STOP })
                    },
                    onKillApp = {
                        ScoutVpnService.saveAllFirewallAndVpnPrefs(applicationContext)
                        ScoutForegroundService.engineInstance?.persistAllStateOnBackground()
                        stopService(Intent(this, ScoutForegroundService::class.java))
                        finishAndRemoveTask()
                        exitProcess(0)
                    }
                )
            }
        }
    }

    override fun onPause() {
        super.onPause()
        ScoutVpnService.saveAllFirewallAndVpnPrefs(applicationContext)
        ScoutForegroundService.engineInstance?.persistAllStateOnBackground()
    }

    override fun onStop() {
        super.onStop()
        ScoutVpnService.saveAllFirewallAndVpnPrefs(applicationContext)
        ScoutForegroundService.engineInstance?.persistAllStateOnBackground()
    }
}
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ScoutMainScreen(
    engine: SmartScoutEngine,
    onStartBackgroundScan: (Float, Boolean) -> Unit,
    onStopBackgroundScan: () -> Unit,
    onKillApp: () -> Unit
) {
    val buckets by engine.buckets.collectAsState()
    val analytics by engine.analytics.collectAsState()
    val statusText by engine.statusText.collectAsState()
    val isScanning by engine.isScanning.collectAsState()
    val logs by NetworkResolver.logs.collectAsState()
    val totalLogLines by NetworkResolver.totalLogLinesCount.collectAsState()

    val isVpnRunning by ScoutVpnService.isVpnRunning.collectAsState()
    val activeNode by ScoutVpnService.activeNode.collectAsState()
    val liveDelay by ScoutVpnService.liveDelayMs.collectAsState()
    val vpnSettings by ScoutVpnService.vpnSettings.collectAsState()

    var targetSpeed by remember { mutableFloatStateOf(95f) }
    var userCityText by remember { mutableStateOf(engine.getUserCityInput()) }
    var showLogs by remember { mutableStateOf(true) }
    var activeDrawerSubScreen by remember { mutableStateOf(DrawerSubScreen.NONE) }
    var isImporting by remember { mutableStateOf(false) }
    var activeScriptLabel by remember { mutableStateOf(engine.getActiveScriptName()) }

    var pendingExportBucketCode by remember { mutableStateOf<String?>(null) }
    var pendingExportCategory by remember { mutableStateOf(AccessCategory.ALL) }
    var pendingExportFallbackNodes by remember { mutableStateOf<List<VpnNode>>(emptyList()) }

    val drawerState = rememberDrawerState(initialValue = DrawerValue.Closed)
    var activePage by remember { mutableStateOf(ActiveMainPage.SEARCH) }
    val uiScope = rememberCoroutineScope()
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current

    LaunchedEffect(Unit) {
        ScoutVpnService.ensureUiStateReceiver(context)
    }

    val vpnPermissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { res ->
        if (res.resultCode == android.app.Activity.RESULT_OK) {
            val intent = ScoutVpnService.buildServiceIntent(context, ScoutVpnService.ACTION_CONNECT)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) context.startForegroundService(intent) else context.startService(intent)
        } else {
            Toast.makeText(context, "Разрешите создание VPN-подключения в системе", Toast.LENGTH_SHORT).show()
        }
    }

    fun triggerVpnConnect(node: VpnNode? = null) {
        val target = node ?: ScoutVpnService.activeNode.value
        NetworkResolver.log("▶️ [VPN-UI] Нажат запуск VPN -> узел: ${target?.protocol} ${target?.host}:${target?.port} (IP=${target?.resolvedIp})")
        if (node != null) {
            ScoutVpnService.selectNodeForInstantConnect(context, node)
        }
        val prepIntent = VpnService.prepare(context)
        if (prepIntent != null) {
            NetworkResolver.log("🔐 [VPN-UI] Запрос системного разрешения VpnService.prepare()...")
            vpnPermissionLauncher.launch(prepIntent)
        } else {
            val actionStr = if (ScoutVpnService.isVpnRunning.value) ScoutVpnService.ACTION_HOT_SWAP else ScoutVpnService.ACTION_CONNECT
            NetworkResolver.log("🚀 [VPN-UI] Отправка команды сервису: $actionStr")
            val intent = ScoutVpnService.buildServiceIntent(context, actionStr, target)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) context.startForegroundService(intent) else context.startService(intent)
        }
    }
	
	val importNodesFileLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            uiScope.launch {
                isImporting = true
                val count = engine.importManualNodesFromUri(uri)
                isImporting = false
                Toast.makeText(
                    context,
                    if (count > 0) "Импортировано живых серверов: $count" else "В файле не найдено живых серверов",
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    val openScriptLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            try { context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) } catch (_: Throwable) {}
            if (engine.bindExternalScriptUri(uri)) {
                activeScriptLabel = engine.getActiveScriptName()
                Toast.makeText(context, "Внешний модуль подключен!", Toast.LENGTH_SHORT).show()
            } else Toast.makeText(context, "Ошибка чтения файла", Toast.LENGTH_SHORT).show()
        }
    }

    val exportScriptLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri ->
        if (uri != null && engine.exportScriptToUri(uri)) Toast.makeText(context, "Скрипт сохранен!", Toast.LENGTH_LONG).show()
    }

    val exportFullLogLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri ->
        if (uri != null) {
            try {
                val logFile = NetworkResolver.getFullLogFile()
                context.contentResolver.openOutputStream(uri)?.use { out ->
                    if (logFile != null && logFile.exists()) {
                        logFile.inputStream().use { inp -> inp.copyTo(out) }
                    } else {
                        out.bufferedWriter().use { it.write(NetworkResolver.getFullLogText()) }
                    }
                }
                Toast.makeText(context, "Лог сессии сохранён!", Toast.LENGTH_LONG).show()
            } catch (_: Throwable) {
                Toast.makeText(context, "Ошибка сохранения лога", Toast.LENGTH_SHORT).show()
            }
        }
    }

    val exportFullDbLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        if (uri != null) {
            if (engine.exportFullSessionDatabaseToUri(uri)) {
                Toast.makeText(context, "Полная БД сессии и все вкладки сохранены!", Toast.LENGTH_LONG).show()
            } else {
                Toast.makeText(context, "Ошибка экспорта БД сессии", Toast.LENGTH_SHORT).show()
            }
        }
    }

    val importFullDbLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            val restored = engine.importFullSessionDatabaseFromUri(uri)
            userCityText = engine.getUserCityInput()
            Toast.makeText(
                context,
                if (restored > 0) "Восстановлено живых вкладок из БД: $restored" else "Неверный файл БД сессии",
                Toast.LENGTH_LONG
            ).show()
        }
    }

    val exportDiscoveredSourcesLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri ->
        if (uri != null && engine.exportDiscoveredSourcesToUri(uri)) {
            Toast.makeText(context, "Каталог добытых источников выгружен!", Toast.LENGTH_LONG).show()
        }
    }
    val exportNodesLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri ->
        val bCode = pendingExportBucketCode
        if (uri != null && bCode != null) {
            try {
                val diskFile = engine.getDiskBucketFile(bCode, pendingExportCategory)
                context.contentResolver.openOutputStream(uri)?.use { out ->
                    if (diskFile.exists() && diskFile.length() > 0L) {
                        diskFile.inputStream().use { inp -> inp.copyTo(out) }
                    } else {
                        out.bufferedWriter().use { w -> pendingExportFallbackNodes.forEach { w.write(it.rawUri + "\n") } }
                    }
                }
                Toast.makeText(context, "Файл успешно сохранен на диск!", Toast.LENGTH_LONG).show()
            } catch (_: Throwable) {
                Toast.makeText(context, "Ошибка записи файла", Toast.LENGTH_SHORT).show()
            }
        }
    }

    var manualProxyText by remember { mutableStateOf(engine.getManualProxy()) }
    var activeSourcesLabel by remember { mutableStateOf(engine.getActiveSourcesName()) }
    var activeBrainLabel by remember { mutableStateOf(engine.getActiveBrainName()) }

    val openSourcesLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            try { context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION) } catch (_: Throwable) {}
            if (engine.bindExternalSourcesUri(uri)) {
                activeSourcesLabel = engine.getActiveSourcesName()
                Toast.makeText(context, "Модуль источников подключен нативно!", Toast.LENGTH_SHORT).show()
            } else Toast.makeText(context, "Ошибка чтения файла источников", Toast.LENGTH_SHORT).show()
        }
    }

    val exportSourcesLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri ->
        if (uri != null && engine.exportSourcesToUri(uri)) Toast.makeText(context, "Файл источников выгружен!", Toast.LENGTH_LONG).show()
    }

    val openBrainLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            try { context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION) } catch (_: Throwable) {}
            if (engine.bindExternalBrainUri(uri)) {
                activeBrainLabel = engine.getActiveBrainName()
                Toast.makeText(context, "Модуль разума и памяти подключен нативно!", Toast.LENGTH_SHORT).show()
            } else Toast.makeText(context, "Неверный JSON файл разума", Toast.LENGTH_SHORT).show()
        }
    }

    val exportBrainLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        if (uri != null && engine.exportBrainToUri(uri)) Toast.makeText(context, "Память разума выгружена!", Toast.LENGTH_LONG).show()
    }

    var activeBsVaultLabel by remember { mutableStateOf(engine.getActiveBsVaultName()) }
    val bsVaultCount by engine.dormantCount.collectAsState()
    val isRecheckingBsVault by engine.isRecheckingDormant.collectAsState()

    val openBsVaultLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            try { context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION) } catch (_: Throwable) {}
            if (engine.bindExternalBsVaultUri(uri)) {
                activeBsVaultLabel = engine.getActiveBsVaultName()
                Toast.makeText(context, "Золотой БС-архив из Документов подключён!", Toast.LENGTH_SHORT).show()
            } else Toast.makeText(context, "Неверный JSON файл БС-архива", Toast.LENGTH_SHORT).show()
        }
    }

    val exportBsVaultLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        if (uri != null && engine.exportBsVaultToUri(uri)) {
            Toast.makeText(context, "Золотой БС-архив сохранён в Документы!", Toast.LENGTH_LONG).show()
        }
    }

    if (activeDrawerSubScreen == DrawerSubScreen.MODULES_AND_EXPERIENCE) {
        AlertDialog(
            onDismissRequest = { activeDrawerSubScreen = DrawerSubScreen.NONE },
            title = { Text("Центр внешних модулей", fontSize = 15.sp, fontWeight = FontWeight.Bold) },
            text = {
                Column(
                    modifier = Modifier.fillMaxWidth().heightIn(max = 420.dp).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OutlinedTextField(
                        value = manualProxyText,
                        onValueChange = { manualProxyText = it },
                        label = { Text("Ручной прокси сканера (опционально: socks5://ip:port)", fontSize = 10.sp) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                        textStyle = TextStyle(fontSize = 11.sp, fontFamily = FontFamily.Monospace)
                    )

                    Text("⚙️ Логика: $activeScriptLabel", fontSize = 11.sp, color = Color(0xFF81C784), fontWeight = FontWeight.Bold)
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        OutlinedButton(onClick = { openScriptLauncher.launch(arrayOf("*/*")) }, modifier = Modifier.weight(1f)) {
                            Text("Загрузить Логику", fontSize = 10.sp)
                        }
                        OutlinedButton(onClick = { exportScriptLauncher.launch("scout_script.js") }, modifier = Modifier.weight(1f)) {
                            Text("Выгрузить Логику", fontSize = 10.sp)
                        }
                    }

                    Text("🌐 Источники: $activeSourcesLabel", fontSize = 11.sp, color = Color(0xFF4FC3F7), fontWeight = FontWeight.Bold)
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        OutlinedButton(onClick = { openSourcesLauncher.launch(arrayOf("*/*")) }, modifier = Modifier.weight(1f)) {
                            Text("Загрузить Источники", fontSize = 10.sp)
                        }
                        OutlinedButton(onClick = { exportSourcesLauncher.launch("scout_sources.txt") }, modifier = Modifier.weight(1f)) {
                            Text("Выгрузить Источники", fontSize = 10.sp)
                        }
                    }

                    Text("🧠 Разум: $activeBrainLabel", fontSize = 11.sp, color = Color(0xFFCE93D8), fontWeight = FontWeight.Bold)
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        OutlinedButton(onClick = { openBrainLauncher.launch(arrayOf("*/*")) }, modifier = Modifier.weight(1f)) {
                            Text("Загрузить Память", fontSize = 10.sp)
                        }
                        OutlinedButton(onClick = { exportBrainLauncher.launch("scout_brain_memory.json") }, modifier = Modifier.weight(1f)) {
                            Text("Выгрузить Память", fontSize = 10.sp)
                        }
                    }
                }
            },
            confirmButton = {
                Button(onClick = {
                    engine.setManualProxy(manualProxyText)
                    activeDrawerSubScreen = DrawerSubScreen.NONE
                    Toast.makeText(context, "Настройки модулей сохранены!", Toast.LENGTH_SHORT).show()
                }) { Text("Применить") }
            },
            dismissButton = { TextButton(onClick = { activeDrawerSubScreen = DrawerSubScreen.NONE }) { Text("Закрыть") } }
        )
    }

    if (activeDrawerSubScreen == DrawerSubScreen.XRAY_CORE_SETTINGS) {
        V2rayNgSettingsDialog(
            settings = vpnSettings,
            onApply = { updated ->
                ScoutVpnService.updateSettings(updated)
                ScoutVpnService.saveAllFirewallAndVpnPrefs(context)
                if (ScoutVpnService.isVpnRunning.value) {
                    context.startService(ScoutVpnService.buildServiceIntent(context, ScoutVpnService.ACTION_SYNC_CONFIG))
                }
                activeDrawerSubScreen = DrawerSubScreen.NONE
                Toast.makeText(context, "Настройки Xray и сети применены", Toast.LENGTH_SHORT).show()
            },
            onDismiss = { activeDrawerSubScreen = DrawerSubScreen.NONE }
        )
    }

    val captchaUrl by NetworkResolver.captchaChallengeUrl.collectAsState()
    if (captchaUrl != null) {
        var webViewRef by remember { mutableStateOf<android.webkit.WebView?>(null) }
        AlertDialog(
            onDismissRequest = { NetworkResolver.notifyCaptchaSolved(false) },
            title = {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("🧩 Проверка на человека", fontSize = 15.sp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                    TextButton(onClick = { webViewRef?.reload() }) {
                        Text("↻ Обновить", fontSize = 11.sp, color = Color(0xFF4FC3F7))
                    }
                }
            },
            text = {
                Column {
                    Text("Введите код, соберите пазл или отметьте картинки, затем нажмите «Готово»:", fontSize = 11.sp, color = Color.LightGray)
                    Spacer(modifier = Modifier.height(6.dp))
                    androidx.compose.ui.viewinterop.AndroidView(
                        factory = { ctx ->
                            android.webkit.WebView(ctx).apply {
                                isFocusable = true
                                isFocusableInTouchMode = true
                                settings.javaScriptEnabled = true
                                settings.domStorageEnabled = true
                                settings.databaseEnabled = true
                                settings.setSupportZoom(true)
                                settings.builtInZoomControls = true
                                settings.displayZoomControls = false
                                settings.useWideViewPort = true
                                settings.loadWithOverviewMode = true
                                settings.userAgentString = NetworkResolver.getPrimaryUserAgent()
                                android.webkit.CookieManager.getInstance().setAcceptCookie(true)
                                android.webkit.CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)
                                webViewClient = android.webkit.WebViewClient()
                                loadUrl(captchaUrl!!)
                                webViewRef = this
                            }
                        },
                        modifier = Modifier.fillMaxWidth().height(460.dp)
                    )
                }
            },
            confirmButton = {
                Button(onClick = {
                    android.webkit.CookieManager.getInstance().flush()
                    NetworkResolver.notifyCaptchaSolved(true)
                }) { Text("Готово (Продолжить)") }
            },
            dismissButton = {
                TextButton(onClick = { NetworkResolver.notifyCaptchaSolved(false) }) { Text("Пропустить") }
            }
        )
    }

    ModalNavigationDrawer(
        drawerState = drawerState,
        drawerContent = {
            ModalDrawerSheet(
                drawerContainerColor = Color(0xFF11151E),
                drawerContentColor = Color.White,
                modifier = Modifier.width(305.dp)
            ) {
                Column(modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(Brush.linearGradient(listOf(Color(0xFF0D253F), Color(0xFF161D2B))))
                            .padding(horizontal = 16.dp, vertical = 18.dp)
                    ) {
                        Column {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Surface(
                                    color = if (isVpnRunning) Color(0xFF00E676).copy(alpha = 0.2f) else Color(0xFF00E5FF).copy(alpha = 0.16f),
                                    shape = RoundedCornerShape(10.dp)
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.Shield,
                                        contentDescription = null,
                                        tint = if (isVpnRunning) Color(0xFF00E676) else Color(0xFF00E5FF),
                                        modifier = Modifier.padding(8.dp).size(22.dp)
                                    )
                                }
                                Spacer(modifier = Modifier.width(10.dp))
                                Column {
                                    Text("NetScout Shield", fontWeight = FontWeight.Bold, fontSize = 16.sp, color = Color.White)
                                    Text("Recon • Tunnel • Firewall", fontSize = 11.sp, color = Color(0xFF80D8FF))
                                }
                            }
                            Spacer(modifier = Modifier.height(10.dp))
                            val connBadge = if (isVpnRunning) {
                                "🟢 Туннель активен (${if (liveDelay > 0) "${liveDelay} мс" else "проверка"})"
                            } else {
                                "⚪ Туннель отключён • SOCKS :${vpnSettings.socksPort}"
                            }
                            Text(connBadge, fontSize = 11.sp, color = if (isVpnRunning) Color(0xFF69F0AE) else Color(0xFFB0BEC5))
                            activeNode?.let {
                                Text(
                                    "${it.flag} ${it.protocol} • ${it.resolvedIp}:${it.port}",
                                    fontSize = 10.sp,
                                    color = Color(0xFF90A4AE),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }
                    }

                    Spacer(modifier = Modifier.height(8.dp))
                    DrawerSectionLabel("1. ЗОНА ПОЛОЖЕНИЯ И РЕГИОН")
                    OutlinedTextField(
                        value = userCityText,
                        onValueChange = {
                            userCityText = it
                            engine.setUserCityInput(it)
                        },
                        enabled = !isScanning,
                        label = { Text("📍 Город и страна (Москва, RU / Токио, JP)", fontSize = 10.sp) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
                        textStyle = TextStyle(fontSize = 12.sp, fontWeight = FontWeight.Medium)
                    )

                    HorizontalDivider(color = Color(0xFF1F2633), modifier = Modifier.padding(vertical = 6.dp))
                    DrawerMenuItem(
                        icon = Icons.Default.Extension,
                        title = "Внешние модули (Логика / Источники / Разум)",
                        subtitle = "Настройка .js, источников и памяти разума"
                    ) {
                        uiScope.launch { drawerState.close() }
                        activeScriptLabel = engine.getActiveScriptName()
                        activeSourcesLabel = engine.getActiveSourcesName()
                        activeBrainLabel = engine.getActiveBrainName()
                        manualProxyText = engine.getManualProxy()
                        activeDrawerSubScreen = DrawerSubScreen.MODULES_AND_EXPERIENCE
                    }
                    DrawerMenuItem(
                        icon = Icons.Default.VerifiedUser,
                        title = if (isRecheckingBsVault) "⏳ Проверка БС-базы ($bsVaultCount)..." else "🛡️ Золотой БС-архив ($bsVaultCount шт.)",
                        subtitle = "Нативно: Documents/NetScoutShield/scout_bs_gold_vault.json"
                    ) {
                        uiScope.launch {
                            drawerState.close()
                            if (bsVaultCount > 0 && !isRecheckingBsVault) {
                                val revived = engine.recheckDormantDatabaseNow()
                                Toast.makeText(context, "Проверка БС завершена! Ожило: $revived", Toast.LENGTH_LONG).show()
                            } else {
                                openBsVaultLauncher.launch(arrayOf("*/*"))
                            }
                        }
                    }
                    DrawerMenuItem(
                        icon = Icons.Default.AccountTree,
                        title = "Выгрузить добытые источники (.txt)",
                        subtitle = "Корни каталогов и прямые файлы (${engine.getDiscoveredSourcesCount()})"
                    ) {
                        uiScope.launch { drawerState.close() }
                        exportDiscoveredSourcesLauncher.launch("scout_discovered_sources.txt")
                    }

                    HorizontalDivider(color = Color(0xFF1F2633), modifier = Modifier.padding(vertical = 6.dp))
                    DrawerSectionLabel("ИМПОРТ СЕРВЕРОВ И БАЗА СЕССИИ")
                    DrawerMenuItem(
                        icon = Icons.Default.ContentPaste,
                        title = "Загрузить серверы из буфера обмена",
                        subtitle = "Мгновенная проверка и добавление ключей"
                    ) {
                        uiScope.launch {
                            drawerState.close()
                            val clipText = clipboard.getText()?.text.orEmpty()
                            if (clipText.isBlank()) {
                                Toast.makeText(context, "Буфер обмена пуст", Toast.LENGTH_SHORT).show()
                            } else {
                                isImporting = true
                                val count = engine.importManualNodesFromText(clipText, "Буфер обмена")
                                isImporting = false
                                Toast.makeText(context, if (count > 0) "Добавлено серверов: $count" else "Рабочих ключей не найдено", Toast.LENGTH_LONG).show()
                            }
                        }
                    }
                    DrawerMenuItem(
                        icon = Icons.Default.FolderOpen,
                        title = "Загрузить серверы из файла (.txt / .json)",
                        subtitle = "Импорт подписок и списков ключей с диска"
                    ) {
                        uiScope.launch { drawerState.close() }
                        importNodesFileLauncher.launch(arrayOf("*/*"))
                    }
                    DrawerMenuItem(
                        icon = Icons.Default.CloudDownload,
                        title = "Экспорт полной БД сессии (.json)",
                        subtitle = "Все вкладки, серверы, резерв и очередь"
                    ) {
                        uiScope.launch { drawerState.close() }
                        exportFullDbLauncher.launch("scout_full_session_db.json")
                    }
                    DrawerMenuItem(
                        icon = Icons.Default.CloudUpload,
                        title = "Импорт полной БД сессии (.json)",
                        subtitle = "Восстановить все вкладки и продолжить поиск"
                    ) {
                        uiScope.launch { drawerState.close() }
                        importFullDbLauncher.launch(arrayOf("*/*"))
                    }

                    HorizontalDivider(color = Color(0xFF1F2633), modifier = Modifier.padding(vertical = 6.dp))
                    DrawerMenuItem(Icons.Default.PowerSettingsNew, "Полный выход и остановка служб", tint = Color(0xFFEF5350), onClick = onKillApp)
                    Spacer(modifier = Modifier.height(16.dp))
                }
            }
        }
    ) {
        Scaffold(
            topBar = {
                TopAppBar(
                    navigationIcon = {
                        IconButton(onClick = { uiScope.launch { drawerState.open() } }) {
                            Icon(Icons.Default.Menu, contentDescription = "Меню", tint = Color(0xFF80D8FF))
                        }
                    },
                    title = {
                        Column {
                            Text(
                                text = when (activePage) {
                                    ActiveMainPage.SEARCH -> "NetScout Shield"
                                    ActiveMainPage.ANALYTICS -> "Аналитика и Раздача"
                                    ActiveMainPage.VPN -> "VPN и Туннель"
                                },
                                fontWeight = FontWeight.Bold,
                                fontSize = 17.sp
                            )
                            Text(statusText, fontSize = 11.sp, color = Color(0xFF90CAF9), maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    },
                    actions = {
                        if (activePage != ActiveMainPage.SEARCH) {
                            IconButton(onClick = { activePage = ActiveMainPage.SEARCH }) {
                                Icon(Icons.Default.Search, contentDescription = "К поиску", tint = Color(0xFF80D8FF))
                            }
                        }
                        IconButton(onClick = {
                            activePage = if (activePage == ActiveMainPage.ANALYTICS) ActiveMainPage.SEARCH else ActiveMainPage.ANALYTICS
                        }) {
                            Icon(
                                Icons.Default.Analytics,
                                contentDescription = "Аналитика",
                                tint = if (activePage == ActiveMainPage.ANALYTICS) Color(0xFF00E5FF) else Color(0xFF90CAF9)
                            )
                        }
                        IconButton(onClick = {
                            activePage = if (activePage == ActiveMainPage.VPN) ActiveMainPage.SEARCH else ActiveMainPage.VPN
                        }) {
                            Icon(
                                Icons.Default.Shield,
                                contentDescription = "VPN и Туннель",
                                tint = when {
                                    isVpnRunning -> Color(0xFF00E676)
                                    activePage == ActiveMainPage.VPN -> Color(0xFF00E5FF)
                                    else -> Color(0xFF90CAF9)
                                }
                            )
                        }
                        if (activePage == ActiveMainPage.SEARCH) {
                            IconButton(onClick = { showLogs = !showLogs }) {
                                Icon(Icons.Default.Terminal, contentDescription = "Журнал", tint = if (showLogs) Color(0xFF81C784) else Color.Gray)
                            }
                        }
                    }
                )
            }
        ) { padding ->
            Box(modifier = Modifier.padding(padding).fillMaxSize()) {
                when (activePage) {
                    ActiveMainPage.SEARCH -> ScoutSearchPage(
                        engine = engine,
                        buckets = buckets,
                        isScanning = isScanning,
                        logs = logs,
                        totalLogLines = totalLogLines,
                        showLogs = showLogs,
                        userCity = userCityText,
                        targetSpeed = targetSpeed,
                        onStartScan = onStartBackgroundScan,
                        onStopScan = onStopBackgroundScan,
                        onExportFullLog = { exportFullLogLauncher.launch("scout_session_log.txt") },
                        onInstantVpnConnect = { node ->
                            triggerVpnConnect(node)
                            activePage = ActiveMainPage.VPN
                        },
                        onRequestExport = { code, cat, fallback ->
                            pendingExportBucketCode = code
                            pendingExportCategory = cat
                            pendingExportFallbackNodes = fallback
                            val suffix = if (cat == AccessCategory.ALL) "" else "_${cat.code.lowercase()}"
                            exportNodesLauncher.launch("servers_${code.lowercase()}${suffix}.txt")
                        }
                    )
                    ActiveMainPage.ANALYTICS -> ScoutAnalyticsPage(
                        engine = engine,
                        analytics = analytics,
                        onSelectNodeForVpn = { node ->
                            triggerVpnConnect(node)
                            activePage = ActiveMainPage.VPN
                        }
                    )
                    ActiveMainPage.VPN -> ScoutVpnAndShieldPage(
                        engine = engine,
                        buckets = buckets,
                        onOpenCoreSettings = { activeDrawerSubScreen = DrawerSubScreen.XRAY_CORE_SETTINGS },
                        onConnectToggle = {
                            if (ScoutVpnService.isVpnRunning.value) {
                                NetworkResolver.log("⏹️ [VPN-UI] Нажата кнопка СТОП -> ACTION_DISCONNECT")
                                context.startService(Intent(context, ScoutVpnService::class.java).apply { action = ScoutVpnService.ACTION_DISCONNECT })
                            } else {
                                val current = ScoutVpnService.activeNode.value
                                val bestFromBuckets = buckets.flatMap { it.nodes }
                                    .filter { it.pingMs > 0L }
                                    .minByOrNull { it.pingMs }
                                    ?: buckets.firstOrNull()?.nodes?.firstOrNull()
                                val candidate = if (current != null && current.pingMs > 0L) current else (bestFromBuckets ?: current)
                                if (candidate != null) {
                                    triggerVpnConnect(candidate)
                                } else {
                                    Toast.makeText(context, "Сначала найдите хотя бы 1 живой сервер во вкладке Поиск", Toast.LENGTH_SHORT).show()
                                }
                            }
                        },
                        onSelectNodeInstant = { node -> triggerVpnConnect(node) }
                    )
                }
            }
        }
    }
}

@Composable
private fun DrawerSectionLabel(text: String) {
    Text(
        text = text,
        fontSize = 10.sp,
        fontWeight = FontWeight.Bold,
        color = Color(0xFF64B5F6),
        modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp)
    )
}

@Composable
private fun DrawerMenuItem(
    icon: ImageVector,
    title: String,
    subtitle: String? = null,
    selected: Boolean = false,
    tint: Color = Color(0xFF90CAF9),
    onClick: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 8.dp, vertical = 2.dp)
            .clip(RoundedCornerShape(10.dp))
            .background(if (selected) Color(0xFF1A2639) else Color.Transparent)
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(icon, contentDescription = null, tint = if (selected) Color(0xFF00E5FF) else tint, modifier = Modifier.size(20.dp))
        Spacer(modifier = Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(title, fontSize = 13.sp, fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium, color = Color.White)
            if (subtitle != null) {
                Text(subtitle, fontSize = 10.sp, color = Color(0xFF90A4AE), maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

@Composable
private fun SettingsSwitchRow(title: String, checked: Boolean, onCheckedChange: (Boolean) -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onCheckedChange(!checked) }
            .padding(vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(title, fontSize = 12.sp, color = Color.White, modifier = Modifier.weight(1f))
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}

@Composable
private fun V2rayNgSettingsDialog(
    settings: VpnShieldSettings,
onApply: (VpnShieldSettings) -> Unit,
    onDismiss: () -> Unit
) {
    var draft by remember { mutableStateOf(settings) }
    var socksPortStr by remember { mutableStateOf(settings.socksPort.toString()) }
    var concurrencyStr by remember { mutableStateOf(settings.realPingConcurrency.toString()) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("⚙️ Настройки Xray и Сети (v2rayNG)", fontSize = 15.sp, fontWeight = FontWeight.Bold) },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth().heightIn(max = 500.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text("🌐 ТУННЕЛЬ И ПРОКСИ (INBOUNDS)", fontSize = 11.sp, fontWeight = FontWeight.Bold, color = Color(0xFF00E5FF))

                SettingsSwitchRow("Включить локальный SOCKS5-прокси", draft.enableLocalProxy) { draft = draft.copy(enableLocalProxy = it) }
                SettingsSwitchRow("Разрешить подключения из LAN (0.0.0.0)", draft.lanSharingEnabled) { draft = draft.copy(lanSharingEnabled = it) }
                SettingsSwitchRow("Включить UDP через SOCKS5", draft.socksEnableUdp) { draft = draft.copy(socksEnableUdp = it) }
                SettingsSwitchRow("Системный HTTP-прокси поверх VPN", draft.appendHttpProxy) { draft = draft.copy(appendHttpProxy = it) }
                SettingsSwitchRow("RouteOnly (маршрутизация только по доменам/IP)", draft.routeOnlyEnabled) { draft = draft.copy(routeOnlyEnabled = it) }
                SettingsSwitchRow("IPv6 в VPN-туннеле", draft.ipv6Enabled) { draft = draft.copy(ipv6Enabled = it) }
                SettingsSwitchRow("Предпочитать IPv6 при резолве", draft.preferIpv6) { draft = draft.copy(preferIpv6 = it) }

                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = socksPortStr,
                        onValueChange = { socksPortStr = it.filter { ch -> ch.isDigit() }.take(5) },
                        label = { Text("Порт SOCKS5", fontSize = 10.sp) },
                        singleLine = true,
                        modifier = Modifier.weight(1f),
                        textStyle = TextStyle(fontSize = 12.sp, fontFamily = FontFamily.Monospace)
                    )
                    OutlinedTextField(
                        value = concurrencyStr,
                        onValueChange = { concurrencyStr = it.filter { ch -> ch.isDigit() }.take(2) },
                        label = { Text("Потоки пинга", fontSize = 10.sp) },
                        singleLine = true,
                        modifier = Modifier.weight(1f),
                        textStyle = TextStyle(fontSize = 12.sp, fontFamily = FontFamily.Monospace)
                    )
                }

                HorizontalDivider(color = Color.DarkGray)
                Text("🧭 ГЛОБАЛЬНЫЙ DNS (РАБОТА ИЗ ЛЮБОЙ СТРАНЫ)", fontSize = 11.sp, fontWeight = FontWeight.Bold, color = Color(0xFF00E676))

                SettingsSwitchRow("Включить FakeDNS (ускорение отклика)", draft.fakeDnsEnabled) { draft = draft.copy(fakeDnsEnabled = it) }
                SettingsSwitchRow("Локальный DNS-сервер", draft.localDnsEnabled) { draft = draft.copy(localDnsEnabled = it) }
                SettingsSwitchRow("Параллельные DNS-запросы", draft.dnsParallelQuery) { draft = draft.copy(dnsParallelQuery = it) }
                SettingsSwitchRow("Использовать кэш DNS (Serve Stale)", draft.dnsServeStale) { draft = draft.copy(dnsServeStale = it) }
                SettingsSwitchRow("Проверка региона и GeoIP", draft.dnsValidateRegion) { draft = draft.copy(dnsValidateRegion = it) }

                OutlinedTextField(
                    value = draft.remoteDns,
                    onValueChange = { draft = draft.copy(remoteDns = it) },
                    label = { Text("Удалённый DoH DNS (глобальный Anycast)", fontSize = 10.sp) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                    textStyle = TextStyle(fontSize = 11.sp, fontFamily = FontFamily.Monospace)
                )
                OutlinedTextField(
                    value = draft.domesticDns,
                    onValueChange = { draft = draft.copy(domesticDns = it) },
                    label = { Text("Прямой Anycast DNS (9.9.9.9 / 8.8.8.8)", fontSize = 10.sp) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                    textStyle = TextStyle(fontSize = 11.sp, fontFamily = FontFamily.Monospace)
                )

                HorizontalDivider(color = Color.DarkGray)
                Text("🛡️ ТРАНСПОРТ, DPI И OBSERVATORY", fontSize = 11.sp, fontWeight = FontWeight.Bold, color = Color(0xFFE040FB))

                SettingsSwitchRow("Обход локальных и домашних сетей (Direct)", draft.routingMode == VpnRoutingMode.BYPASS_LAN_DOMESTIC) { isBypass ->
                    draft = draft.copy(routingMode = if (isBypass) VpnRoutingMode.BYPASS_LAN_DOMESTIC else VpnRoutingMode.GLOBAL)
                }
                SettingsSwitchRow("Блокировать рекламу и трекеры (Zero-IP)", draft.enableAdBlockDns) { draft = draft.copy(enableAdBlockDns = it) }
                SettingsSwitchRow("TLS Fragment (обход DPI/ТСПУ)", draft.enableTlsFragment) { draft = draft.copy(enableTlsFragment = it) }
                SettingsSwitchRow("Mux (мультиплексирование потоков)", draft.enableMux) { draft = draft.copy(enableMux = it) }

                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = draft.observatoryLeastPingInterval,
                        onValueChange = { draft = draft.copy(observatoryLeastPingInterval = it) },
                        label = { Text("LeastPing инт.", fontSize = 10.sp) },
                        singleLine = true,
                        modifier = Modifier.weight(1f),
                        textStyle = TextStyle(fontSize = 11.sp)
                    )
                    OutlinedTextField(
                        value = draft.observatoryLeastLoadInterval,
                        onValueChange = { draft = draft.copy(observatoryLeastLoadInterval = it) },
                        label = { Text("LeastLoad инт.", fontSize = 10.sp) },
                        singleLine = true,
                        modifier = Modifier.weight(1f),
                        textStyle = TextStyle(fontSize = 11.sp)
                    )
                }
            }
        },
        confirmButton = {
            Button(onClick = {
                val parsedPort = socksPortStr.toIntOrNull()?.coerceIn(1024, 65535) ?: 10808
                val parsedConc = concurrencyStr.toIntOrNull()?.coerceIn(1, 64) ?: 16
                onApply(draft.copy(socksPort = parsedPort, realPingConcurrency = parsedConc))
            }) { Text("Сохранить") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Отмена") } }
    )
}

@Composable
fun ScoutSearchPage(
    engine: SmartScoutEngine,
    buckets: List<CountryBucket>,
    isScanning: Boolean,
    logs: List<String>,
    totalLogLines: Long,
    showLogs: Boolean,
    userCity: String,
    targetSpeed: Float,
    onStartScan: (Float, Boolean) -> Unit,
    onStopScan: () -> Unit,
    onExportFullLog: () -> Unit,
    onInstantVpnConnect: (VpnNode) -> Unit,
    onRequestExport: (String, AccessCategory, List<VpnNode>) -> Unit
) {
    val clipboard = LocalClipboardManager.current
    val context = LocalContext.current

    Column(modifier = Modifier.fillMaxSize().padding(horizontal = 12.dp, vertical = 6.dp)) {
        if (!isScanning) {
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    onClick = {
                        NetworkResolver.clearLogs()
                        NetworkResolver.log("🛡️ Старт краулера ТОЛЬКО БС-шлюзов [$userCity]...")
                        onStartScan(targetSpeed, true)
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF7B1FA2)),
                    modifier = Modifier.weight(1f),
                    shape = RoundedCornerShape(10.dp)
                ) {
                    Icon(Icons.Default.Shield, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(modifier = Modifier.width(4.dp))
                    Text("Только БС", fontSize = 12.sp, fontWeight = FontWeight.Bold)
                }
                Button(
                    onClick = {
                        NetworkResolver.clearLogs()
                        NetworkResolver.log("🌍 Старт глубокого поиска [$userCity]...")
                        onStartScan(targetSpeed, false)
                    },
                    modifier = Modifier.weight(1f),
                    shape = RoundedCornerShape(10.dp)
                ) {
                    Icon(Icons.Default.Public, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(modifier = Modifier.width(4.dp))
                    Text("Общий поиск", fontSize = 12.sp, fontWeight = FontWeight.Bold)
                }
            }
        } else {
            Button(
                onClick = onStopScan,
                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFD32F2F)),
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(10.dp)
            ) {
                Icon(Icons.Default.Stop, contentDescription = null)
                Spacer(modifier = Modifier.width(6.dp))
                Text("Остановить поиск (сохранить найденное)", fontWeight = FontWeight.Bold)
            }
            Spacer(modifier = Modifier.height(6.dp))
            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
        }

        AnimatedVisibility(visible = showLogs) {
            Card(
                shape = RoundedCornerShape(10.dp),
                colors = CardDefaults.cardColors(containerColor = Color(0xFF0D1117)),
                modifier = Modifier.fillMaxWidth().padding(top = 6.dp)
            ) {
                Column(modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = "Журнал ($totalLogLines стр.)",
                            fontSize = 10.sp,
                            fontWeight = FontWeight.Bold,
                            color = Color(0xFF58A6FF),
                            maxLines = 1,
                            modifier = Modifier.weight(1f)
                        )
                        Text(
                            text = "В файл",
                            fontSize = 10.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = Color(0xFF4FC3F7),
                            modifier = Modifier.clickable { onExportFullLog() }
                        )
                        Spacer(modifier = Modifier.width(10.dp))
                        Text(
                            text = "Копировать",
                            fontSize = 10.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = Color(0xFF81C784),
                            modifier = Modifier.clickable {
                                clipboard.setText(AnnotatedString(NetworkResolver.getFullLogText()))
                                Toast.makeText(context, "Весь лог скопирован!", Toast.LENGTH_SHORT).show()
                            }
                        )
                    }
                    Spacer(modifier = Modifier.height(3.dp))
                    val logScroll = rememberScrollState()
                    LaunchedEffect(logs.size) { logScroll.scrollTo(logScroll.maxValue) }
                    Box(modifier = Modifier.fillMaxWidth().height(64.dp).verticalScroll(logScroll)) {
                        Text(
                            text = if (logs.isEmpty()) "Локация [$userCity] задана в меню ☰. Выберите режим поиска..." else logs.takeLast(80).joinToString("\n"),
                            fontSize = 9.5.sp,
                            lineHeight = 12.sp,
                            fontFamily = FontFamily.Monospace,
                            color = Color(0xFFC9D1D9)
                        )
                    }
                }
            }
        }

        Spacer(modifier = Modifier.height(8.dp))

        LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp), contentPadding = PaddingValues(bottom = 24.dp)) {
            items(buckets, key = { it.countryCode }) { bucket ->
                CountryAccordionCard(
                    engine = engine,
                    bucket = bucket,
                    onConnectSingle = onInstantVpnConnect,
                    onCopySingle = { node ->
                        clipboard.setText(AnnotatedString(node.rawUri))
                        Toast.makeText(context, "Скопирован ${node.protocol}", Toast.LENGTH_SHORT).show()
                    },
                    onCopyCategory = { category ->
                        val list = engine.getNodesForBucketAndCategory(bucket.countryCode, category)
                        val safeList = list.take(1500)
                        clipboard.setText(AnnotatedString(safeList.joinToString("\n") { it.rawUri }))
                        Toast.makeText(context, "Скопировано ${safeList.size} серверов (${category.title})", Toast.LENGTH_LONG).show()
                    },
                    onSaveCategoryToFile = { category ->
                        val fallback = engine.getNodesForBucketAndCategory(bucket.countryCode, category)
                        onRequestExport(bucket.countryCode, category, fallback)
                    }
                )
            }
        }
    }
}

@Composable
fun CountryAccordionCard(
    engine: SmartScoutEngine,
    bucket: CountryBucket,
    onConnectSingle: (VpnNode) -> Unit,
    onCopySingle: (VpnNode) -> Unit,
    onCopyCategory: (AccessCategory) -> Unit,
    onSaveCategoryToFile: (AccessCategory) -> Unit
) {
    var expanded by remember { mutableStateOf(bucket.health == RegionHealth.WHITE_LIST_BS) }
	LaunchedEffect(expanded) {
        if (expanded) {
            engine.refreshAndRankLiveCategory(bucket.countryCode)
        }
    }
    var selectedCategory by remember { mutableStateOf(AccessCategory.ALL) }
    var visibleLimit by remember { mutableIntStateOf(30) }

    val filteredNodes = remember(bucket.nodes, selectedCategory) {
        when (selectedCategory) {
            AccessCategory.ALL -> bucket.nodes
            AccessCategory.YOUTUBE_4K -> bucket.nodes.filter { it.supportsYoutube }
            AccessCategory.TELEGRAM_FAST -> bucket.nodes.filter { it.supportsTelegram }
            AccessCategory.STRICT_ANTI_VPN -> bucket.nodes.filter { it.supportsStrictBlocks }
        }
    }

    val indicatorColor = when (bucket.health) {
        RegionHealth.WHITE_LIST_BS -> Color(0xFFAB47BC)
        RegionHealth.EXCELLENT -> Color(0xFF00E676)
        RegionHealth.MODERATE -> Color(0xFFFFD54F)
        RegionHealth.SHORT_LIVED -> Color(0xFFFF9100)
        RegionHealth.DEGRADED -> Color(0xFFFF5252)
    }

    Card(shape = RoundedCornerShape(12.dp), colors = CardDefaults.cardColors(containerColor = Color(0xFF1A1D24))) {
        Column {
            Row(
                modifier = Modifier.fillMaxWidth().background(indicatorColor.copy(alpha = 0.16f)).clickable {
                    expanded = !expanded
                    if (expanded) {
                        val cur = ScoutVpnService.vpnSettings.value
                        if (cur.autoPilotBucketCode != bucket.countryCode) {
                            ScoutVpnService.updateSettings(cur.copy(autoPilotBucketCode = bucket.countryCode))
                        }
                    }
                }.padding(14.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(modifier = Modifier.size(12.dp).clip(CircleShape).background(indicatorColor))
                Spacer(modifier = Modifier.width(10.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text("${bucket.flag} ${bucket.countryName}", fontWeight = FontWeight.Bold, fontSize = 15.sp)
                    val subtitle = when (bucket.health) {
                        RegionHealth.SHORT_LIVED -> "Живые сейчас, но риск отключения < 6ч (высокий джиттер/нагрузка)"
                        RegionHealth.DEGRADED -> "Медленные, но живые серверы для резервной базы"
                        else -> "До ${bucket.maxSpeedMbps.toInt()} Мбит • Мин. ${bucket.minPing} мс • Живучесть ~${bucket.avgLongevityHours}ч"
                    }
                    Text(subtitle, fontSize = 11.sp, color = Color.LightGray)
                }
                Surface(color = indicatorColor.copy(alpha = 0.25f), shape = RoundedCornerShape(8.dp)) {
                    Text("${bucket.totalNodesCount}", modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp), fontSize = 12.sp, fontWeight = FontWeight.Bold, color = indicatorColor)
                }
                Spacer(modifier = Modifier.width(6.dp))
                Icon(imageVector = if (expanded) Icons.Default.ExpandLess else Icons.Default.ExpandMore, contentDescription = null)
            }
            AnimatedVisibility(visible = expanded) {
                Column(modifier = Modifier.padding(10.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        AccessCategory.values().forEach { cat ->
                            FilterChip(
                                selected = selectedCategory == cat,
                                onClick = { selectedCategory = cat; visibleLimit = 30 },
                                label = { Text(cat.badge, fontSize = 11.sp) }
                            )
                        }
                    }
                    Spacer(modifier = Modifier.height(6.dp))

                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = { onCopyCategory(selectedCategory) }, modifier = Modifier.weight(1f), shape = RoundedCornerShape(8.dp)) {
                            Icon(Icons.Default.ContentCopy, contentDescription = null, modifier = Modifier.size(14.dp))
                            Spacer(modifier = Modifier.width(4.dp))
                            Text("В буфер (${selectedCategory.badge})", fontSize = 10.sp)
                        }
                        OutlinedButton(onClick = { onSaveCategoryToFile(selectedCategory) }, modifier = Modifier.weight(1f), shape = RoundedCornerShape(8.dp)) {
                            Icon(Icons.Default.SaveAlt, contentDescription = null, modifier = Modifier.size(14.dp))
                            Spacer(modifier = Modifier.width(4.dp))
                            Text("В .txt (${selectedCategory.badge})", fontSize = 10.sp)
                        }
                    }
                    Spacer(modifier = Modifier.height(6.dp))

                    filteredNodes.take(visibleLimit).forEach { node ->
                        val isDead = node.pingMs <= 0L
                        val loadColor = when {
                            isDead -> Color(0xFFFF5252)
                            node.longevityHours < 6 -> Color(0xFFFFB74D)
                            node.loadPercent <= 35 -> Color(0xFF81C784)
                            node.loadPercent <= 65 -> Color(0xFFFFD54F)
                            else -> Color(0xFFE57373)
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp).background(Color(0xFF232730), RoundedCornerShape(8.dp)).padding(horizontal = 10.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text("${node.protocol} • ${node.resolvedIp}", fontSize = 12.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, modifier = Modifier.weight(1f, fill = false))
                                    if (node.longevityHours < 6) {
                                        Spacer(modifier = Modifier.width(6.dp))
                                        Text("⏳ ~${node.longevityHours}ч", fontSize = 10.sp, color = Color(0xFFFF9100), fontWeight = FontWeight.Bold)
                                    } else if (node.supportsStrictBlocks) {
                                        Spacer(modifier = Modifier.width(6.dp))
                                        Text("🔓 АНТИ-VPN", fontSize = 10.sp, color = Color(0xFF69F0AE), fontWeight = FontWeight.Bold)
                                    } else if (node.supportsYoutube) {
                                        Spacer(modifier = Modifier.width(6.dp))
                                        Text("🎬 YT-4K", fontSize = 10.sp, color = Color(0xFF64B5F6), fontWeight = FontWeight.Bold)
                                    }
                                }
                                val metricsText = if (isDead) {
                                    "⛔ -1 мс (Недоступен — не использовать в VPN)"
                                } else {
                                    "⚡ ~${node.estimatedMbps.toInt()} Мбит | ⏱ ${node.pingMs} мс | Живёт ~${node.longevityHours}ч"
                                }
                                Text(metricsText, fontSize = 11.sp, color = loadColor, maxLines = 1)
                                Text("Провайдер: ${node.ispName} • SNI: ${node.sni}", fontSize = 10.sp, color = Color.Gray, maxLines = 1)
                            }
                            IconButton(onClick = { onConnectSingle(node) }) {
                                Icon(Icons.Default.PlayArrow, contentDescription = "Подключить VPN", tint = Color(0xFF00E676), modifier = Modifier.size(22.dp))
                            }
                            IconButton(onClick = { onCopySingle(node) }) {
                                Icon(Icons.Default.ContentCopy, contentDescription = "Копировать", modifier = Modifier.size(18.dp))
                            }
                        }
                    }

                    if (filteredNodes.size > visibleLimit) {
                        Spacer(modifier = Modifier.height(6.dp))
                        OutlinedButton(
                            onClick = { visibleLimit += 50 },
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(8.dp)
                        ) {
                            Text("Показать ещё +50 (на витрине ${filteredNodes.size})", fontSize = 11.sp)
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun ScoutAnalyticsPage(
    engine: SmartScoutEngine,
    analytics: ScoutAnalyticsSummary,
    onSelectNodeForVpn: (VpnNode) -> Unit
) {
    val context = LocalContext.current
    val isVpnRunning by ScoutVpnService.isVpnRunning.collectAsState()
    val experienceList by engine.sourceExperience.collectAsState()
    var filterAndSourcesExpanded by remember { mutableStateOf(true) }

    val analyticsImportBrainLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            try {
                context.contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                )
            } catch (_: Throwable) {}
            if (engine.bindExternalBrainUri(uri)) {
                Toast.makeText(context, "Внешняя база источников и опыта восстановлена!", Toast.LENGTH_LONG).show()
            } else {
                Toast.makeText(context, "Неверный JSON файл базы", Toast.LENGTH_SHORT).show()
            }
        }
    }

    val analyticsExportBrainLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        if (uri != null && engine.exportBrainToUri(uri)) {
            Toast.makeText(context, "База источников сохранена во внешний файл!", Toast.LENGTH_LONG).show()
        }
    }

    var selectedVerdict by remember { mutableStateOf<CountryAccessVerdict?>(null) }
    var inspectedBucket by remember { mutableStateOf<CountryBucket?>(null) }
    var inspectedNode by remember { mutableStateOf<VpnNode?>(null) }

    if (selectedVerdict != null) {
        val v = selectedVerdict!!
        val bucketNodes = inspectedBucket?.nodes.orEmpty().take(12)
        AlertDialog(
            onDismissRequest = {
                selectedVerdict = null
                inspectedBucket = null
                inspectedNode = null
            },
            title = { Text("${v.flag} Матрица доступа: ${v.countryName}", fontSize = 14.sp, fontWeight = FontWeight.Bold) },
            text = {
                Column(modifier = Modifier.heightIn(max = 460.dp).verticalScroll(rememberScrollState())) {
                    Text(v.recommendedFor, fontSize = 12.sp, color = Color(0xFF00E5FF), fontWeight = FontWeight.Medium)
                    Spacer(modifier = Modifier.height(8.dp))
                    Text("✅ Одобренные ресурсы:", fontSize = 12.sp, fontWeight = FontWeight.Bold, color = Color(0xFF00E676))
                    v.willOpen.forEach { item ->
                        Text("• $item", fontSize = 11.sp, color = Color.LightGray, modifier = Modifier.padding(top = 3.dp))
                    }
                    Spacer(modifier = Modifier.height(8.dp))
                    Text("⛔ Возможные ограничения:", fontSize = 12.sp, fontWeight = FontWeight.Bold, color = Color(0xFFFF5252))
                    v.mayBlock.forEach { item ->
                        Text("• $item", fontSize = 11.sp, color = Color.LightGray, modifier = Modifier.padding(top = 3.dp))
                    }
                    if (bucketNodes.isNotEmpty()) {
                        Spacer(modifier = Modifier.height(10.dp))
                        HorizontalDivider(color = Color.DarkGray)
                        Spacer(modifier = Modifier.height(6.dp))
                        Text("🎯 Выберите сервер для проверки или запуска VPN:", fontSize = 11.sp, fontWeight = FontWeight.Bold, color = Color(0xFFFFD54F))
                        bucketNodes.forEach { node ->
                            val isChosen = inspectedNode?.id == node.id
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(top = 4.dp)
                                    .clip(RoundedCornerShape(8.dp))
                                    .background(if (isChosen) Color(0xFF102A43) else Color(0xFF1A1D24))
                                    .clickable {
                                        inspectedNode = node
                                        selectedVerdict = GeoWhitelist.evaluateNodeVerdictForUser(node, analytics.userCountryCode, analytics.userCityLabel)
                                    }
                                    .padding(8.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text("${node.protocol} • ${node.resolvedIp}", fontSize = 11.sp, fontWeight = FontWeight.Bold, color = Color.White)
                                    Text("${node.pingMs} мс • ~${node.estimatedMbps.toInt()} Мбит • ~${node.longevityHours}ч", fontSize = 10.sp, color = Color(0xFF90A4AE))
                                }
                                IconButton(onClick = {
                                    val target = node
                                    selectedVerdict = null
                                    inspectedBucket = null
                                    inspectedNode = null
                                    onSelectNodeForVpn(target)
                                }) {
                                    Icon(Icons.Default.PlayArrow, contentDescription = "Запустить VPN", tint = Color(0xFF00E676))
                                }
                            }
                        }
                    }
                }
            },
            confirmButton = {
                val targetToRun = inspectedNode ?: bucketNodes.firstOrNull()
                if (targetToRun != null) {
                    Button(
                        onClick = {
                            selectedVerdict = null
                            inspectedBucket = null
                            inspectedNode = null
                            onSelectNodeForVpn(targetToRun)
                        },
                        colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF00C853))
                    ) {
                        Text("Подключить в VPN", color = Color.Black, fontWeight = FontWeight.Bold, fontSize = 11.sp)
                    }
                }
            },
            dismissButton = {
                TextButton(onClick = {
                    selectedVerdict = null
                    inspectedBucket = null
                    inspectedNode = null
                }) { Text("Закрыть") }
            }
        )
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize().background(Color(0xFF0B0E14)).padding(horizontal = 12.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
        contentPadding = PaddingValues(bottom = 28.dp)
    ) {
        // 1. Техно-панель локации, вышек и шлюза раздачи VPN (перенесена на самый верх Аналитики)
        item {
            var netInfo by remember { mutableStateOf(ScoutVpnService.inspectHotspotAndClients(context)) }
            LaunchedEffect(isVpnRunning) {
                while (true) {
                    netInfo = ScoutVpnService.inspectHotspotAndClients(context)
                    kotlinx.coroutines.delay(3000L)
                }
            }
            val isClientInVpn = isVpnRunning && netInfo.vpnConnectedClientsIps.isNotEmpty()
            val borderCol = when {
                isClientInVpn -> Color(0xFF00E676)
                netInfo.isNetworkReady -> Color(0xFF00E5FF)
                else -> Color(0xFF37474F)
            }
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(14.dp))
                    .background(Brush.horizontalGradient(listOf(Color(0xFF102A43), Color(0xFF151922))))
                    .border(1.dp, borderCol.copy(alpha = 0.45f), RoundedCornerShape(14.dp))
                    .padding(12.dp)
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Default.CellTower, contentDescription = null, tint = Color(0xFF00E5FF), modifier = Modifier.size(18.dp))
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("ТОЧКА ПОДКЛЮЧЕНИЯ: ${analytics.userCityLabel}", fontSize = 11.sp, fontWeight = FontWeight.Bold, color = Color(0xFF00E5FF), modifier = Modifier.weight(1f))
                        TextButton(
                            onClick = { netInfo = ScoutVpnService.inspectHotspotAndClients(context) },
                            contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                            modifier = Modifier.height(22.dp)
                        ) {
                            Text("↻ Обновить", fontSize = 10.sp, color = Color(0xFF80D8FF))
                        }
                    }
                    Text(analytics.activeCityTowersInfo, fontSize = 10.sp, color = Color(0xFFB0BEC5))
                    HorizontalDivider(color = Color(0xFF232B3A), modifier = Modifier.padding(vertical = 3.dp))
                    Text("📡 ШЛЮЗ РАЗДАЧИ VPN (ПК / ANDROID / iOS)", fontSize = 10.sp, fontWeight = FontWeight.Bold, color = borderCol)
                    Text("IP прокси-сервера: ${netInfo.localIp}  |  Шлюз: ${netInfo.gatewayIp}", fontSize = 11.sp, fontFamily = FontFamily.Monospace, color = Color.White, fontWeight = FontWeight.Bold)
                    Text("Порт HTTP: ${netInfo.httpPort}  |  SOCKS5: ${netInfo.socksPort}  |  Маска: ${netInfo.subnetMask}", fontSize = 11.sp, fontFamily = FontFamily.Monospace, color = Color(0xFF00E676))
                    Text("DNS-серверы: ${netInfo.dnsServers}", fontSize = 10.sp, fontFamily = FontFamily.Monospace, color = Color(0xFF90A4AE))
                    val shareStatus = when {
                        !isVpnRunning -> "⚪ Включите VPN на телефоне, чтобы раздавать трафик по прокси"
                        isClientInVpn -> "✅ Подключены клиенты: ${netInfo.vpnConnectedClientsIps.joinToString(", ")}"
                        netInfo.isNetworkReady -> "⏳ Введите на ПК/телефоне IP ${netInfo.localIp} и порт ${netInfo.httpPort}"
                        else -> "ℹ️ Включите Wi-Fi или точку доступа для раздачи"
                    }
                    Text(shareStatus, fontSize = 10.sp, color = borderCol, fontWeight = FontWeight.Medium)
                }
            }
        }
		
		// 2. Живой радар поиска, ИИ-советник и интерактивная база источников
        item {
            val currentUrls by engine.currentlyScanningUrls.collectAsState()
            val aiHints by engine.aiHints.collectAsState()
            val isScanningNow by engine.isScanning.collectAsState()
            var sourceSearchQuery by remember { mutableStateOf("") }
            var manualLeadInput by remember { mutableStateOf("") }

            Card(shape = RoundedCornerShape(14.dp), colors = CardDefaults.cardColors(containerColor = Color(0xFF141923))) {
                Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth().clickable { filterAndSourcesExpanded = !filterAndSourcesExpanded },
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(Icons.Default.Psychology, contentDescription = null, tint = Color(0xFFE040FB), modifier = Modifier.size(20.dp))
                        Spacer(modifier = Modifier.width(8.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text("🧠 ИИ-Разум, Живой радар и Источники", fontSize = 12.sp, fontWeight = FontWeight.Bold, color = Color.White)
                            Text(
                                "Активно: ${experienceList.count { it.enabled }} из ${experienceList.size} • Авто-бэкап в Documents",
                                fontSize = 10.sp,
                                color = Color(0xFF90A4AE)
                            )
                        }
                        Icon(
                            if (filterAndSourcesExpanded) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                            contentDescription = null,
                            tint = Color(0xFF80D8FF)
                        )
                    }

                    // Блок 1: Где проходчик ищет прямо сейчас (в реальном времени)
                    if (isScanningNow && currentUrls.isNotEmpty()) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(10.dp))
                                .background(Color(0xFF0D2137))
                                .border(1.dp, Color(0xFF00E5FF).copy(alpha = 0.4f), RoundedCornerShape(10.dp))
                                .padding(8.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Text("📡 СЕЙЧАС В РАБОТЕ (${currentUrls.size} потоков):", fontSize = 10.sp, fontWeight = FontWeight.Bold, color = Color(0xFF00E5FF))
                            currentUrls.take(4).forEach { activeUrl ->
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text(
                                        text = activeUrl.substringAfter("://"),
                                        fontSize = 10.sp,
                                        fontFamily = FontFamily.Monospace,
                                        color = Color.White,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f)
                                    )
                                    Text(
                                        text = "⏭ Пропустить",
                                        fontSize = 9.5.sp,
                                        fontWeight = FontWeight.Bold,
                                        color = Color(0xFFFFB74D),
                                        modifier = Modifier
                                            .clickable { engine.skipActiveSourceNow(activeUrl) }
                                            .padding(start = 6.dp)
                                    )
                                }
                            }
                        }
                    }

                    // Блок 2: ИИ-подсказки во время поиска и заминок
                    if (aiHints.isNotEmpty()) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(10.dp))
                                .background(Color(0xFF1E132B))
                                .border(1.dp, Color(0xFFCE93D8).copy(alpha = 0.35f), RoundedCornerShape(10.dp))
                                .padding(8.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Text("✨ АНАЛИЗ И ПОДСКАЗКИ ИИ-РАЗУМА:", fontSize = 10.sp, fontWeight = FontWeight.Bold, color = Color(0xFFE040FB))
                            aiHints.take(3).forEach { hint ->
                                val badgeColor = when (hint.severity) {
                                    "GOLD" -> Color(0xFF00E676)
                                    "WARN" -> Color(0xFFFFB74D)
                                    else -> Color(0xFF80D8FF)
                                }
                                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Text("• ${hint.title}", fontSize = 10.5.sp, fontWeight = FontWeight.Bold, color = badgeColor)
                                    Text(hint.detail, fontSize = 9.5.sp, color = Color(0xFFCFD8DC))
                                    if (hint.suggestedActionUrl != null) {
                                        Text(
                                            text = "⚡ Поднять в начало очереди поиска",
                                            fontSize = 9.5.sp,
                                            fontWeight = FontWeight.Bold,
                                            color = Color(0xFF00E5FF),
                                            modifier = Modifier.clickable {
                                                engine.boostPriorityLead(hint.suggestedActionUrl)
                                                Toast.makeText(context, "Источник поднят в приоритет!", Toast.LENGTH_SHORT).show()
                                            }
                                        )
                                    }
                                }
                            }
                        }
                    }

                    AnimatedVisibility(visible = filterAndSourcesExpanded) {
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            // Кнопки импорта/экспорта внешней базы источников прямо в карточке
                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                OutlinedButton(
                                    onClick = { analyticsImportBrainLauncher.launch(arrayOf("*/*")) },
                                    modifier = Modifier.weight(1f),
                                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)
                                ) {
                                    Text("📥 Вернуть базу (.json)", fontSize = 10.sp)
                                }
                                OutlinedButton(
                                    onClick = { analyticsExportBrainLauncher.launch("scout_brain_memory.json") },
                                    modifier = Modifier.weight(1f),
                                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)
                                ) {
                                    Text("💾 Сохранить базу (.json)", fontSize = 10.sp)
                                }
                            }

                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                OutlinedTextField(
                                    value = manualLeadInput,
                                    onValueChange = { manualLeadInput = it },
                                    label = { Text("➕ Добавить URL наводки / репо / подписки...", fontSize = 10.sp) },
                                    singleLine = true,
                                    modifier = Modifier.weight(1f),
                                    textStyle = TextStyle(fontSize = 11.sp)
                                )
                                Button(
                                    onClick = {
                                        val clean = manualLeadInput.trim()
                                        if (clean.startsWith("http")) {
                                            engine.boostPriorityLead(clean)
                                            manualLeadInput = ""
                                            Toast.makeText(context, "Наводка добавлена в базу!", Toast.LENGTH_SHORT).show()
                                        } else {
                                            Toast.makeText(context, "Введите полную ссылку http:// или https://", Toast.LENGTH_SHORT).show()
                                        }
                                    },
                                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp)
                                ) {
                                    Text("В базу", fontSize = 10.sp, fontWeight = FontWeight.Bold)
                                }
                            }

                            OutlinedTextField(
                                value = sourceSearchQuery,
                                onValueChange = { sourceSearchQuery = it },
                                label = { Text("🔍 Поиск по базе источников (домен, БС, наводка)...", fontSize = 10.sp) },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth(),
                                textStyle = TextStyle(fontSize = 11.sp)
                            )

                            val filteredExp = remember(experienceList, sourceSearchQuery) {
                                if (sourceSearchQuery.isBlank()) experienceList
                                else experienceList.filter {
                                    it.url.contains(sourceSearchQuery, ignoreCase = true) ||
                                    it.aiStatusLabel.contains(sourceSearchQuery, ignoreCase = true)
                                }
                            }

                            if (filteredExp.isEmpty()) {
                                Text("База источников пока пуста — запустите поиск, и ИИ сам наполнит её.", fontSize = 10.sp, color = Color.Gray)
                            } else {
                                Column(
                                    modifier = Modifier.fillMaxWidth().heightIn(max = 320.dp).verticalScroll(rememberScrollState()),
                                    verticalArrangement = Arrangement.spacedBy(5.dp)
                                ) {
                                    filteredExp.take(100).forEach { item ->
                                        val scoreColor = when {
                                            !item.enabled -> Color.Gray
                                            item.bsYield > 0 || item.yieldScore >= 70 -> Color(0xFF00E676)
                                            item.yieldScore >= 35 -> Color(0xFFFFD54F)
                                            else -> Color(0xFF90A4AE)
                                        }
                                        val pingBadge = if (item.avgPingMs > 0L) " • ${item.avgPingMs}мс" else ""
                                        Row(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .clip(RoundedCornerShape(8.dp))
                                                .background(if (item.enabled) Color(0xFF1A202C) else Color(0xFF12151C))
                                                .clickable { engine.toggleSourceEnabled(item.url, !item.enabled) }
                                                .padding(horizontal = 6.dp, vertical = 4.dp),
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            Checkbox(
                                                checked = item.enabled,
                                                onCheckedChange = { engine.toggleSourceEnabled(item.url, it) }
                                            )
                                            Column(modifier = Modifier.weight(1f)) {
                                                Text(
                                                    text = item.url.substringAfter("://"),
                                                    fontSize = 10.sp,
                                                    fontWeight = FontWeight.Medium,
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis,
                                                    color = if (item.enabled) Color.White else Color.Gray
                                                )
                                                Text(
                                                    text = "${item.aiStatusLabel} • ИИ: ${item.yieldScore}/100 • Живых: ${item.aliveYield} (БС: ${item.bsYield})$pingBadge",
                                                    fontSize = 9.sp,
                                                    color = scoreColor,
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        // 3. Круговые техно-датчики телеметрии (Gauges)
        item {
            val aliveRatio = if (analytics.totalScannedNodes > 0) analytics.totalAliveNodes.toFloat() / analytics.totalScannedNodes else 0f
            val speedRatio = (analytics.avgSpeedMbps / 150f).coerceIn(0f, 1f)
            val healthRatio = ((100 - analytics.globalAvgLoadPercent) / 100f).coerceIn(0f, 1f)
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TechCircularGauge("КПД ЖИВЫХ", "${(aliveRatio * 100).toInt()}%", aliveRatio, Color(0xFF00E676), Modifier.weight(1f))
                TechCircularGauge("СР. СКОРОСТЬ", "${analytics.avgSpeedMbps.toInt()} Мб", speedRatio, Color(0xFF00E5FF), Modifier.weight(1f))
                TechCircularGauge("ЗАПАС КАНАЛА", "${(healthRatio * 100).toInt()}%", healthRatio, Color(0xFFD500F9), Modifier.weight(1f))
            }
        }
        // 4. Сетка техно-виджетов (включая счётчик отсеянных мёртвых на диске)
        item {
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                StatWidgetCard("ВСЕГО ПРОВЕРЕНО", "${analytics.totalScannedNodes}", Color(0xFF40C4FF), Modifier.weight(1f))
                StatWidgetCard("ЖИВЫХ СЕРВЕРОВ", "${analytics.totalAliveNodes}", Color(0xFF00E676), Modifier.weight(1f))
            }
        }
        item {
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                StatWidgetCard("🛡️ БС-ПРОБИВ", "${analytics.totalBsNodes}", Color(0xFFE040FB), Modifier.weight(1f))
                StatWidgetCard("⏳ НЕДОЛГОВЕЧНЫХ", "${analytics.totalShortLivedNodes}", Color(0xFFFF9100), Modifier.weight(1f))
            }
        }
        item {
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                StatWidgetCard("🐢 МЕДЛЕННЫЙ РЕЗЕРВ", "${analytics.totalOverloadedNodes}", Color(0xFF90A4AE), Modifier.weight(1f))
                StatWidgetCard("⏱ СР. ПИНГ СЕТИ", "${analytics.avgPingMs} мс", Color(0xFFFFD54F), Modifier.weight(1f))
            }
        }

        // 5. Гистограмма распределения живых узлов по категориям и странам
        if (analytics.countryRankings.isNotEmpty()) {
            item {
                val maxCount = analytics.countryRankings.maxOfOrNull { it.totalNodesCount }?.coerceAtLeast(1) ?: 1
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(14.dp))
                        .background(Color(0xFF131720))
                        .border(1.dp, Color(0xFF263238), RoundedCornerShape(14.dp))
                        .padding(12.dp)
                ) {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("📈 РАСПРЕДЕЛЕНИЕ ПО КАТЕГОРИЯМ И СТРАНАМ", fontSize = 11.sp, fontWeight = FontWeight.Bold, color = Color(0xFF00E5FF))
                        analytics.countryRankings.take(6).forEach { b ->
                            val frac = (b.totalNodesCount.toFloat() / maxCount).coerceIn(0.05f, 1f)
                            val barColor = when (b.countryCode) {
                                "BS_REAL" -> Color(0xFFD500F9)
                                "SHORT_LIVED" -> Color(0xFFFF9100)
                                else -> Color(0xFF00E676)
                            }
                            Column {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text("${b.flag} ${b.countryName.substringBefore("(").trim()}", fontSize = 11.sp, color = Color.White, modifier = Modifier.weight(1f))
                                    Text("${b.totalNodesCount}", fontSize = 11.sp, fontWeight = FontWeight.Bold, color = barColor)
                                }
                                Spacer(modifier = Modifier.height(3.dp))
                                Box(modifier = Modifier.fillMaxWidth().height(6.dp).clip(CircleShape).background(Color(0xFF1E2430))) {
                                    Box(modifier = Modifier.fillMaxWidth(frac).fillMaxHeight().clip(CircleShape).background(barColor))
                                }
                            }
                        }
                    }
                }
            }
        }

        item {
            Text("Нажмите на категорию/страну для проверки доступа из [${analytics.userCityLabel}]:", fontSize = 11.sp, fontWeight = FontWeight.Bold, color = Color(0xFF80D8FF))
        }

        items(analytics.countryRankings, key = { it.countryCode }) { bucket ->
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(Color(0xFF151922))
                    .border(1.dp, Color(0xFF232936), RoundedCornerShape(12.dp))
                    .clickable {
                        inspectedBucket = bucket
                        inspectedNode = null
                        selectedVerdict = GeoWhitelist.evaluateCountryVerdictForUser(bucket, analytics.userCountryCode, analytics.userCityLabel)
                    }
                    .padding(12.dp)
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(bucket.flag, fontSize = 20.sp)
                    Spacer(modifier = Modifier.width(10.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(bucket.countryName, fontSize = 13.sp, fontWeight = FontWeight.Bold, color = Color.White)
                        Text("Нагрузка: ${bucket.avgLoadPercent}% • Живёт: ~${bucket.avgLongevityHours}ч • Надёжных: ${bucket.reliableCount}", fontSize = 11.sp, color = Color(0xFF90A4AE))
                    }
                    Icon(Icons.Default.Security, contentDescription = "Матрица доступа", tint = Color(0xFF00E5FF))
                }
            }
        }
    }
}

@Composable
fun TechCircularGauge(title: String, valueText: String, progress: Float, accentColor: Color, modifier: Modifier = Modifier) {
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(14.dp))
            .background(Color(0xFF131720))
            .border(1.dp, accentColor.copy(alpha = 0.35f), RoundedCornerShape(14.dp))
            .padding(10.dp),
        contentAlignment = Alignment.Center
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Box(modifier = Modifier.size(64.dp), contentAlignment = Alignment.Center) {
                Canvas(modifier = Modifier.fillMaxSize()) {
                    val strokeW = 6.dp.toPx()
                    drawArc(
                        color = Color(0xFF222834),
                        startAngle = 135f,
                        sweepAngle = 270f,
                        useCenter = false,
                        style = Stroke(width = strokeW, cap = StrokeCap.Round),
                        size = Size(size.width - strokeW, size.height - strokeW),
                        topLeft = Offset(strokeW / 2f, strokeW / 2f)
                    )
                    drawArc(
                        color = accentColor,
                        startAngle = 135f,
                        sweepAngle = 270f * progress.coerceIn(0f, 1f),
                        useCenter = false,
                        style = Stroke(width = strokeW, cap = StrokeCap.Round),
                        size = Size(size.width - strokeW, size.height - strokeW),
                        topLeft = Offset(strokeW / 2f, strokeW / 2f)
                    )
                }
                Text(valueText, fontSize = 12.sp, fontWeight = FontWeight.Bold, color = Color.White)
            }
            Spacer(modifier = Modifier.height(4.dp))
            Text(title, fontSize = 9.sp, fontWeight = FontWeight.Bold, color = accentColor, maxLines = 1)
        }
    }
}

@Composable
fun StatWidgetCard(title: String, value: String, accentColor: Color, modifier: Modifier = Modifier) {
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(12.dp))
            .background(Color(0xFF131720))
            .border(1.dp, accentColor.copy(alpha = 0.3f), RoundedCornerShape(12.dp))
            .padding(12.dp)
    ) {
        Column {
            Text(title, fontSize = 10.sp, fontWeight = FontWeight.Bold, color = Color(0xFF90A4AE))
            Spacer(modifier = Modifier.height(4.dp))
            Text(value, fontSize = 18.sp, fontWeight = FontWeight.Bold, color = accentColor)
        }
    }
}

@Composable
fun ScoutVpnAndShieldPage(
    engine: SmartScoutEngine,
    buckets: List<CountryBucket>,
    onOpenCoreSettings: () -> Unit,
    onConnectToggle: () -> Unit,
    onSelectNodeInstant: (VpnNode) -> Unit
) {
    val isVpnRunning by ScoutVpnService.isVpnRunning.collectAsState()
    val activeNode by ScoutVpnService.activeNode.collectAsState()
    val liveDelay by ScoutVpnService.liveDelayMs.collectAsState()
    val settings by ScoutVpnService.vpnSettings.collectAsState()
    val blockedAds by ScoutVpnService.blockedAdsCount.collectAsState()
    val context = LocalContext.current

    fun applyAndSync(newSettings: VpnShieldSettings) {
        ScoutVpnService.updateSettings(newSettings)
        ScoutVpnService.saveAllFirewallAndVpnPrefs(context)
        if (ScoutVpnService.isVpnRunning.value) {
            context.startService(ScoutVpnService.buildServiceIntent(context, ScoutVpnService.ACTION_SYNC_CONFIG))
        }
    }

    val pulseTransition = rememberInfiniteTransition(label = "vpn_power_pulse")
    val pulseScale by pulseTransition.animateFloat(
        initialValue = 1.0f,
        targetValue = if (isVpnRunning) 1.14f else 1.06f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = if (isVpnRunning) 1200 else 2000, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse
        ),
        label = "pulse_scale"
    )
    val glowAlpha by pulseTransition.animateFloat(
        initialValue = 0.22f,
        targetValue = if (isVpnRunning) 0.55f else 0.35f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = if (isVpnRunning) 1200 else 2000, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse
        ),
        label = "glow_alpha"
    )

    var showSmartLocationSheet by remember { mutableStateOf(false) }
    val selectedBucket = buckets.find { it.countryCode == settings.autoPilotBucketCode } ?: buckets.firstOrNull()
    val userCountryCode = remember { engine.getResolvedUserCountryCode() }
    val userCityLabel = remember { engine.getUserCityInput() }

    val activeVerdict = remember(activeNode, selectedBucket, userCountryCode, userCityLabel) {
        when {
            activeNode != null -> GeoWhitelist.evaluateNodeVerdictForUser(activeNode!!, userCountryCode, userCityLabel)
            selectedBucket != null -> GeoWhitelist.evaluateCountryVerdictForUser(selectedBucket, userCountryCode, userCityLabel)
            else -> null
        }
    }

    if (showSmartLocationSheet && activeVerdict != null) {
        val v = activeVerdict
        AlertDialog(
            onDismissRequest = { showSmartLocationSheet = false },
            title = { Text("${v.flag} Доступ из [$userCityLabel]: ${v.countryName}", fontSize = 14.sp, fontWeight = FontWeight.Bold) },
            text = {
                Column(modifier = Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(v.recommendedFor, fontSize = 12.sp, color = Color(0xFF00E5FF), fontWeight = FontWeight.Medium)
                    Text("✅ Откроются ресурсы:", fontSize = 12.sp, fontWeight = FontWeight.Bold, color = Color(0xFF00E676))
                    v.willOpen.forEach { Text("• $it", fontSize = 11.sp, color = Color.LightGray) }
                    Spacer(modifier = Modifier.height(4.dp))
                    Text("⛔ Возможные ограничения:", fontSize = 12.sp, fontWeight = FontWeight.Bold, color = Color(0xFFFF5252))
                    v.mayBlock.forEach { Text("• $it", fontSize = 11.sp, color = Color.LightGray) }
                }
            },
            confirmButton = { TextButton(onClick = { showSmartLocationSheet = false }) { Text("Понятно") } }
        )
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize().background(Color(0xFF0B0E14)).padding(horizontal = 12.dp, vertical = 6.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
        contentPadding = PaddingValues(bottom = 28.dp)
    ) {
        item {
            val primaryColor = if (isVpnRunning) Color(0xFF00E676) else Color(0xFF00E5FF)
            val secondaryColor = if (isVpnRunning) Color(0xFF00BFA5) else Color(0xFF7C4DFF)

            Column(
                modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Box(
                    modifier = Modifier.size((154 * pulseScale).dp),
                    contentAlignment = Alignment.Center
                ) {
                    Canvas(modifier = Modifier.fillMaxSize()) {
                        drawCircle(
                            brush = Brush.radialGradient(
                                colors = listOf(
                                    primaryColor.copy(alpha = glowAlpha),
                                    secondaryColor.copy(alpha = glowAlpha * 0.45f),
                                    Color.Transparent
                                )
                            )
                        )
                        drawCircle(
                            color = primaryColor.copy(alpha = 0.45f),
                            radius = size.minDimension * 0.44f,
                            style = Stroke(width = 3.dp.toPx())
                        )
                    }

                    Box(
                        modifier = Modifier
                            .size(116.dp)
                            .clip(CircleShape)
                            .background(
                                Brush.linearGradient(
                                    colors = if (isVpnRunning) {
                                        listOf(Color(0xFF00C853), Color(0xFF00897B))
                                    } else {
                                        listOf(Color(0xFF1A2639), Color(0xFF101928))
                                    }
                                )
                            )
                            .border(2.5.dp, primaryColor, CircleShape)
                            .clickable { onConnectToggle() },
                        contentAlignment = Alignment.Center
                    ) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            Icon(
                                imageVector = Icons.Default.PowerSettingsNew,
                                contentDescription = if (isVpnRunning) "Отключить VPN" else "Подключить VPN",
                                tint = if (isVpnRunning) Color.Black else primaryColor,
                                modifier = Modifier.size(40.dp)
                            )
                            Spacer(modifier = Modifier.height(2.dp))
                            Text(
                                text = if (isVpnRunning) "СТОП" else "ПУСК",
                                fontSize = 12.sp,
                                fontWeight = FontWeight.ExtraBold,
                                color = if (isVpnRunning) Color.Black else Color.White
                            )
                        }
                    }
                }

                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    text = if (isVpnRunning) "🛡️ ТУННЕЛЬ XRAY ЗАЩИЩЁН" else "⚪ НАЖМИТЕ ДЛЯ ЗАПУСКА VPN",
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Bold,
                    color = primaryColor
                )
                val nodeLabel = activeNode?.let { "${it.flag} ${it.protocol} • ${it.resolvedIp}:${it.port}" }
                    ?: "Автовыбор лучшего сервера при старте"
                Text(text = nodeLabel, fontSize = 12.sp, fontWeight = FontWeight.Medium, color = Color.White, maxLines = 1, overflow = TextOverflow.Ellipsis)
                val telemetryLine = when {
                    !isVpnRunning -> "SOCKS5 :${settings.socksPort} • HTTP :${settings.socksPort + 1}"
                    liveDelay > 0L -> "⚡ Пинг в туннеле: ${liveDelay} мс • Щит рекламы: $blockedAds"
                    else -> "🔄 Замер отклика / авто-подбор... • Щит: $blockedAds"
                }
                Text(text = telemetryLine, fontSize = 11.sp, color = Color(0xFF90A4AE))
            }
        }

        item {
            var groupNodesExpanded by remember { mutableStateOf(settings.switchMode == VpnSwitchMode.MANUAL) }
            val groupNodes = engine.getNodesForBucketAndCategory(settings.autoPilotBucketCode, AccessCategory.ALL).take(50)

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(14.dp))
                    .background(Color(0xFF151B28))
                    .border(1.dp, Color(0xFF283548), RoundedCornerShape(14.dp))
                    .padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth().clickable { if (activeVerdict != null) showSmartLocationSheet = true },
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(text = selectedBucket?.flag ?: activeNode?.flag ?: "🌍", fontSize = 22.sp)
                    Spacer(modifier = Modifier.width(10.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = selectedBucket?.countryName?.substringBefore("(")?.trim() ?: "Умное местоположение",
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Bold,
                            color = Color.White
                        )
                        Text(
                            text = activeVerdict?.recommendedFor ?: "Нажмите для просмотра доступных мировых ресурсов",
                            fontSize = 10.sp,
                            color = Color(0xFF80D8FF),
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    Icon(Icons.Default.Info, contentDescription = "Матрица доступа", tint = Color(0xFF00E5FF), modifier = Modifier.size(18.dp))
                }

                if (buckets.isNotEmpty()) {
                    LazyRow(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        items(buckets, key = { it.countryCode }) { b ->
                            val isSel = settings.autoPilotBucketCode == b.countryCode
                            Row(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(if (isSel) Color(0xFF0D3B66) else Color(0xFF1D2432))
                                    .border(1.dp, if (isSel) Color(0xFF00E5FF) else Color.Transparent, RoundedCornerShape(10.dp))
                                    .clickable {
                                        ScoutVpnService.updateSettings(settings.copy(autoPilotBucketCode = b.countryCode))
                                        ScoutVpnService.saveAllFirewallAndVpnPrefs(context)
                                        if (settings.switchMode == VpnSwitchMode.AUTO_PILOT) {
                                            b.nodes.firstOrNull()?.let { onSelectNodeInstant(it) }
                                        }
                                    }
                                    .padding(horizontal = 12.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(b.flag, fontSize = 15.sp)
                                Spacer(modifier = Modifier.width(6.dp))
                                Text(
                                    text = "${b.countryName.substringBefore("(").trim()} (${b.totalNodesCount})",
                                    fontSize = 11.sp,
                                    fontWeight = if (isSel) FontWeight.Bold else FontWeight.Normal,
                                    color = if (isSel) Color.White else Color(0xFFB0BEC5),
                                    maxLines = 1
                                )
                            }
                        }
                    }
                }

                if (groupNodes.isNotEmpty()) {
                    HorizontalDivider(color = Color(0xFF232C3D))
                    Row(
                        modifier = Modifier.fillMaxWidth().clickable { groupNodesExpanded = !groupNodesExpanded }.padding(vertical = 2.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "📋 Серверы группы (${groupNodes.size}) — нажмите для запуска:",
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold,
                            color = Color(0xFF80D8FF),
                            modifier = Modifier.weight(1f)
                        )
                        Icon(if (groupNodesExpanded) Icons.Default.ExpandLess else Icons.Default.ExpandMore, contentDescription = null, tint = Color(0xFF80D8FF))
                    }
                    AnimatedVisibility(visible = groupNodesExpanded) {
                        Column(
                            modifier = Modifier.fillMaxWidth().heightIn(max = 260.dp).verticalScroll(rememberScrollState()),
                            verticalArrangement = Arrangement.spacedBy(5.dp)
                        ) {
                            groupNodes.forEach { node ->
                                val isCurrent = activeNode?.resolvedIp == node.resolvedIp && activeNode?.port == node.port
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clip(RoundedCornerShape(9.dp))
                                        .background(if (isCurrent) Color(0xFF0D2818) else Color(0xFF1A1F2B))
                                        .border(1.dp, if (isCurrent) Color(0xFF00E676) else Color(0xFF283244), RoundedCornerShape(9.dp))
                                        .clickable { onSelectNodeInstant(node) }
                                        .padding(horizontal = 10.dp, vertical = 8.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text("${node.flag} ${node.protocol} • ${node.resolvedIp}:${node.port}", fontSize = 12.sp, fontWeight = FontWeight.Bold, color = Color.White)
                                        Text("⚡ ~${node.estimatedMbps.toInt()} Мбит • ⏱ ${node.pingMs} мс • ~${node.longevityHours}ч", fontSize = 10.sp, color = Color(0xFF90A4AE))
                                    }
                                    Text(
                                        text = if (isCurrent) "АКТИВЕН" else "СТАРТ",
                                        fontSize = 10.sp,
                                        fontWeight = FontWeight.Bold,
                                        color = if (isCurrent) Color(0xFF00E676) else Color(0xFF00E5FF)
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
		
		item {
            Card(shape = RoundedCornerShape(14.dp), colors = CardDefaults.cardColors(containerColor = Color(0xFF131720))) {
                Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("🔄 РЕЖИМ РАБОТЫ И ЖЕЛАТЕЛЬНЫЙ ПИНГ", fontSize = 11.sp, fontWeight = FontWeight.Bold, color = Color(0xFF00E5FF))
                    VpnSwitchMode.values().forEach { mode ->
                        Row(
                            modifier = Modifier.fillMaxWidth().clickable {
                                ScoutVpnService.updateSettings(settings.copy(switchMode = mode))
                            },
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            RadioButton(selected = settings.switchMode == mode, onClick = {
                                ScoutVpnService.updateSettings(settings.copy(switchMode = mode))
                            })
                            Text(mode.title, fontSize = 12.sp, color = Color.White)
                        }
                    }

                    HorizontalDivider(color = Color(0xFF222836))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("⚡ Желательный пинг VPN:", fontSize = 12.sp, fontWeight = FontWeight.Medium, color = Color.White)
                        Spacer(modifier = Modifier.weight(1f))
                        Text(
                            text = "до ${settings.desiredMaxPingMs} мс",
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Bold,
                            color = Color(0xFF00E676)
                        )
                    }
                    Slider(
                        value = settings.desiredMaxPingMs.toFloat().coerceIn(30f, 300f),
                        onValueChange = { newVal ->
                            val rounded = (newVal.toInt() / 5 * 5).toLong().coerceIn(30L, 300L)
                            ScoutVpnService.updateSettings(settings.copy(desiredMaxPingMs = rounded))
                        },
                        onValueChangeFinished = {
                            ScoutVpnService.saveAllFirewallAndVpnPrefs(context)
                        },
                        valueRange = 30f..300f
                    )
                    Text(
                        text = "При превышении этого порога авто-пилот сам найдёт и подключит более быстрый сервер",
                        fontSize = 10.sp,
                        color = Color(0xFF90A4AE)
                    )
                }
            }
        }

        item {
            Card(shape = RoundedCornerShape(14.dp), colors = CardDefaults.cardColors(containerColor = Color(0xFF131720))) {
                Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text("⚡ БЫСТРЫЕ ПАРАМЕТРЫ ТУННЕЛЯ", fontSize = 11.sp, fontWeight = FontWeight.Bold, color = Color(0xFF00E676))
                    SettingsSwitchRow("Раздача по LAN (0.0.0.0)", settings.lanSharingEnabled) {
                        applyAndSync(settings.copy(lanSharingEnabled = it))
                    }
                    SettingsSwitchRow("Локальный SOCKS5-прокси (:${settings.socksPort})", settings.enableLocalProxy) {
                        applyAndSync(settings.copy(enableLocalProxy = it))
                    }
                    SettingsSwitchRow("Режим IPv6 в туннеле (IPv4 / IPv6)", settings.ipv6Enabled) {
                        applyAndSync(settings.copy(ipv6Enabled = it))
                    }
                    SettingsSwitchRow("Раздельная маршрутизация (сайты РФ/СНГ напрямую)", settings.routingMode == VpnRoutingMode.BYPASS_LAN_DOMESTIC) { isSplit ->
                        applyAndSync(settings.copy(routingMode = if (isSplit) VpnRoutingMode.BYPASS_LAN_DOMESTIC else VpnRoutingMode.GLOBAL))
                    }
                }
            }
        }
    }
}