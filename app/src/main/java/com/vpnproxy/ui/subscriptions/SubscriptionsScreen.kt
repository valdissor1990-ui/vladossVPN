package com.vpnproxy.ui.subscriptions

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.vpnproxy.core.qr.QrCodec
import com.vpnproxy.subscription.SubscriptionHeaders
import com.vpnproxy.subscription.SubscriptionParser
import com.vpnproxy.ui.qr.QrPicker
import com.vpnproxy.ui.theme.OnDark
import com.vpnproxy.ui.theme.WarningYellow
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.withContext

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SubscriptionsScreen(
    onBack: () -> Unit,
    onNavigateToServers: () -> Unit,
    viewModel: SubscriptionsViewModel = hiltViewModel()
) {
    val subs by viewModel.subscriptions.collectAsStateWithLifecycle()
    val configs by viewModel.allConfigs.collectAsStateWithLifecycle()
    val refreshing by viewModel.isRefreshing.collectAsStateWithLifecycle()
    val message by viewModel.message.collectAsStateWithLifecycle()
    val usingCache by viewModel.usingCache.collectAsStateWithLifecycle()
    val importReport by viewModel.importReport.collectAsStateWithLifecycle()
    val jsonImportReport by viewModel.jsonImportReport.collectAsStateWithLifecycle()
    val scannedServers by viewModel.scannedServers.collectAsStateWithLifecycle()
    val isScanning by viewModel.isScanning.collectAsStateWithLifecycle()
    // TCP reachability is a hint only; keep unverified profiles in the candidate set.
    val tcpResponsiveKeys = remember(scannedServers) {
        scannedServers.asSequence()
            .filter { it.successRate > 0.5f && it.latencyMs != Long.MAX_VALUE }
            .map { it.config.connectionKey() }
            .toSet()
    }
    val scannedKeys = remember(scannedServers) {
        scannedServers.map { it.config.connectionKey() }.toSet()
    }

    var dismissCacheBanner by remember { mutableStateOf(false) }
    var showAddDialog by remember { mutableStateOf(false) }
    var qrPayload by remember { mutableStateOf<String?>(null) }
    val snackbarHostState = remember { SnackbarHostState() }
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    // QR import reads a picked image, so no camera permission and no extra runtime prompt.
    val qrImagePicker = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val decoded = withContext(Dispatchers.IO) {
                runCatching { QrPicker.decodeImage(context, uri) }.getOrNull()
            }
            when {
                decoded.isNullOrBlank() ->
                    snackbarHostState.showSnackbar("QR-код не распознан. Попробуйте более чёткое фото.")
                decoded.startsWith("https://") ->
                    viewModel.addSubscription(decoded, "", "")
                decoded.startsWith("http://") ->
                    snackbarHostState.showSnackbar("Незащищённая HTTP-ссылка не поддерживается")
                decoded.trimStart().startsWith("{") || decoded.trimStart().startsWith("[") ||
                    SubscriptionParser.looksLikeConfigUri(decoded) ->
                    viewModel.addSubscription(decoded, "", "")
                else ->
                    snackbarHostState.showSnackbar("В QR-коде нет ссылки подписки или профиля")
            }
        }
    }

    LaunchedEffect(message) {
        message?.let {
            snackbarHostState.showSnackbar(it)
            viewModel.clearMessage()
        }
    }

    LaunchedEffect(usingCache) {
        if (!usingCache) dismissCacheBanner = false
    }

    Scaffold(
        snackbarHost = { SnackbarHost(snackbarHostState) },
        topBar = {
            TopAppBar(
                title = { Text("Подписки") },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.Default.ArrowBack, "Назад")
                    }
                },
                actions = {
                    IconButton(onClick = { qrImagePicker.launch("image/*") }) {
                        Icon(Icons.Default.QrCodeScanner, "Импорт из QR-кода")
                    }
                    IconButton(onClick = { onNavigateToServers() }) {
                        Icon(Icons.Default.List, "Все серверы")
                    }
                    IconButton(onClick = { viewModel.refreshAll() }, enabled = !refreshing) {
                        if (refreshing) {
                            CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
                        } else {
                            Icon(Icons.Default.Refresh, "Обновить все")
                        }
                    }
                }
            )
        },
        floatingActionButton = {
            ExtendedFloatingActionButton(
                onClick = { showAddDialog = true },
                icon = { Icon(Icons.Default.Add, null) },
                text = { Text("Добавить") }
            )
        }
    ) { padding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(padding),
            contentPadding = PaddingValues(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            if (usingCache && !dismissCacheBanner) {
                item(key = "cache-warning") {
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = MaterialTheme.shapes.medium,
                        color = WarningYellow.copy(alpha = 0.14f)
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = "⚠️ Источник недоступен, используются кэшированные профили (${scannedKeys.size}; доступно через VPN: ${tcpResponsiveKeys.size})",
                                color = WarningYellow,
                                modifier = Modifier.weight(1f),
                                style = MaterialTheme.typography.bodyMedium
                            )
                            TextButton(onClick = { dismissCacheBanner = true }) {
                                Text("Скрыть", color = OnDark)
                            }
                        }
                    }
                }
            }
            item(key = "unique-server-summary") {
                Text(
                    text = if (isScanning) "Проверка доступности… Профилей: ${scannedKeys.size}; доступно через VPN: ${tcpResponsiveKeys.size}" else "Профилей: ${scannedKeys.size}; доступно через VPN: ${tcpResponsiveKeys.size}. По результатам последней проверки.",
                    style = MaterialTheme.typography.titleSmall,
                    modifier = Modifier.padding(horizontal = 4.dp, vertical = 6.dp)
                )
            }

            importReport?.let { report ->
                item(key = "subscription-import-report") {
                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)
                    ) {
                        Column(
                            modifier = Modifier.padding(12.dp),
                            verticalArrangement = Arrangement.spacedBy(5.dp)
                        ) {
                            Text("Отчёт последнего обновления", style = MaterialTheme.typography.titleMedium)
                            Text(
                                "Получено записей: ${report.candidateCount?.toString() ?: "не определено"}",
                                style = MaterialTheme.typography.bodySmall
                            )
                            Text("Распознано: ${report.acceptedCount}", style = MaterialTheme.typography.bodySmall)
                            Text(
                                "Отклонено: ${report.rejectedCount?.toString() ?: "не определено"}",
                                style = MaterialTheme.typography.bodySmall
                            )
                            Text(
                                "Дубликаты источников: ${report.providerDuplicates}; совпадения между источниками: ${report.globalDuplicates}",
                                style = MaterialTheme.typography.bodySmall
                            )
                            Text("Уникальных профилей: ${report.globallyUniqueCount}", style = MaterialTheme.typography.bodySmall)
                            if (report.usedCache) {
                                Text("Часть профилей восстановлена из кэша", color = WarningYellow, style = MaterialTheme.typography.bodySmall)
                            }
                            report.providers.forEach { provider ->
                                HorizontalDivider()
                                Text(provider.providerName, style = MaterialTheme.typography.titleSmall)
                                val sourceLabel = when (provider.source) {
                                    "network" -> "загружено из сети"
                                    "etag_cache" -> "ответ не изменился, использован ETag-кэш"
                                    "encrypted_body" -> "восстановлено из защищённого кэша"
                                    "aggregate_cache" -> "восстановлено из локального кэша"
                                    else -> "не обновлено"
                                }
                                val formatLabel = when (provider.format) {
                                    "uri" -> "URI-ссылки"
                                    "json" -> "JSON"
                                    "clash_yaml" -> "Clash YAML"
                                    "aggregate_cache" -> "локальный кэш"
                                    "empty" -> "пустой ответ"
                                    else -> "не определён"
                                }
                                Text(
                                    "Источник: $sourceLabel; формат: $formatLabel",
                                    style = MaterialTheme.typography.labelSmall
                                )
                                Text(
                                    "Кандидаты: ${provider.candidateCount?.toString() ?: "н/д"}; принято: ${provider.acceptedCount}; отклонено: ${provider.rejectedCount?.toString() ?: "н/д"}; дубликаты: ${provider.duplicateCount}",
                                    style = MaterialTheme.typography.bodySmall
                                )
                                if (provider.protocolCounts.isNotEmpty()) {
                                    Text(
                                        "Протоколы: " + provider.protocolCounts.entries.sortedBy { it.key }
                                            .joinToString { "${it.key} ${it.value}" },
                                        style = MaterialTheme.typography.labelSmall
                                    )
                                }
                                provider.rejectionReasons.forEach { (reason, count) ->
                                    val reasonLabel = when (reason) {
                                        "unsupported_scheme" -> "Неподдерживаемая схема ссылки"
                                        "unsupported_protocol" -> "Неподдерживаемый протокол"
                                        "unsupported_protocol_version" -> "Неподдерживаемая версия протокола"
                                        "malformed_uri" -> "Некорректная структура ссылки"
                                        "invalid_query_parameters" -> "Некорректные параметры ссылки"
                                        "missing_server" -> "Не указан адрес сервера"
                                        "missing_port" -> "Не указан порт сервера"
                                        "invalid_port" -> "Некорректный порт сервера"
                                        "missing_credentials" -> "Не указаны обязательные данные доступа"
                                        "missing_reality_public_key" -> "Не указан публичный ключ Reality"
                                        "missing_protocol" -> "Не указан протокол"
                                        "missing_required_settings" -> "Отсутствуют обязательные настройки"
                                        "invalid_or_malformed_entry" -> "Некорректные параметры профиля"
                                        "malformed_or_unclassified_entry" -> "Не удалось определить причину отклонения"
                                        "invalid_or_unsupported_uri" -> "Некорректные или неподдерживаемые URI"
                                        "invalid_or_unsupported_json_entry" -> "Некорректные или неподдерживаемые JSON-записи"
                                        "invalid_or_unsupported_clash_proxy" -> "Некорректные или неподдерживаемые Clash-профили"
                                        else -> "Формат не распознан или повреждён"
                                    }
                                    Text("$reasonLabel: $count", style = MaterialTheme.typography.labelSmall)
                                }
                                provider.failureCode?.let { code ->
                                    val failureLabel = when (code) {
                                        "SocketTimeoutException" -> "Истёк срок ожидания ответа"
                                        "ConnectException" -> "Не удалось подключиться к источнику"
                                        "IOException" -> "Ошибка загрузки источника"
                                        else -> "Не удалось обновить источник"
                                    }
                                    Text(failureLabel, color = WarningYellow, style = MaterialTheme.typography.labelSmall)
                                }
                            }
                        }
                    }
                }
            }
            jsonImportReport?.let { report ->
                item(key = "json-import-report") {
                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)
                    ) {
                        Column(
                            modifier = Modifier.padding(12.dp),
                            verticalArrangement = Arrangement.spacedBy(5.dp)
                        ) {
                            Text("Отчёт последнего JSON-импорта", style = MaterialTheme.typography.titleMedium)
                            Text("Формат: ${report.detectedFormat}; Base64: ${if (report.decodedBase64) "да" else "нет"}", style = MaterialTheme.typography.bodySmall)
                            Text("Кандидаты: ${report.candidateCount?.toString() ?: "н/д"}; принято: ${report.acceptedCount}; отклонено: ${report.rejectedCount?.toString() ?: "н/д"}", style = MaterialTheme.typography.bodySmall)
                            if (report.protocolCounts.isNotEmpty()) {
                                Text(
                                    "Протоколы: " + report.protocolCounts.entries.sortedBy { it.key }
                                        .joinToString { "${it.key} ${it.value}" },
                                    style = MaterialTheme.typography.labelSmall
                                )
                            }
                            report.rejectionReasons.forEach { (reason, count) ->
                                Text("Причина: ${reason.replace('_', ' ')} — $count", style = MaterialTheme.typography.labelSmall)
                            }
                        }
                    }
                }
            }
            if (subs.isEmpty()) {
                item {
                    Box(modifier = Modifier.fillMaxWidth().padding(32.dp), contentAlignment = Alignment.Center) {
                        Text(
                            "Нет подписок.\nНажмите «Добавить», чтобы ввести URL провайдера, или импортируйте QR-код (иконка вверху).",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f)
                        )
                    }
                }
            }
            items(subs, key = { it.id }) { sub ->
                val countForSub = configs.asSequence()
                    .filter { it.providerTag == sub.name }
                    .map { it.connectionKey() }
                    .distinct()
                    .count { it in scannedKeys }
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)
                ) {
                    Column(modifier = Modifier.padding(12.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(text = sub.name, style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                            IconButton(onClick = { qrPayload = sub.url }) {
                                Icon(Icons.Default.QrCode, "Показать QR-код")
                            }
                            IconButton(onClick = { viewModel.removeSubscription(sub.id) }) {
                                Icon(Icons.Default.Delete, "Удалить")
                            }
                        }
                        Text(text = sub.url, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace, maxLines = 1, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f))
                        Text(text = "Тег: ${sub.displayTag()}", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
                        Spacer(Modifier.height(6.dp))
                        Text(text = "Профилей: $countForSub", style = MaterialTheme.typography.labelMedium, fontSize = 12.sp)
                        if (sub.trafficTotal > 0L) {
                            Spacer(Modifier.height(6.dp))
                            val usedFraction = (sub.trafficUsed.toFloat() / sub.trafficTotal).coerceIn(0f, 1f)
                            LinearProgressIndicator(
                                progress = { usedFraction },
                                modifier = Modifier.fillMaxWidth()
                            )
                            Text(
                                text = "Трафик: ${formatTraffic(sub.trafficUsed)} из ${formatTraffic(sub.trafficTotal)}",
                                style = MaterialTheme.typography.labelSmall
                            )
                        } else if (sub.trafficUsed > 0L) {
                            Text(
                                text = "Использовано: ${formatTraffic(sub.trafficUsed)}",
                                style = MaterialTheme.typography.labelSmall
                            )
                        }
                        if (sub.expiresAt > 0L) {
                            Text(
                                text = "Действует до ${formatExpiryDate(sub.expiresAt)}",
                                style = MaterialTheme.typography.labelSmall
                            )
                        }
                        if (sub.headers.isNotEmpty()) {
                            Text(
                                text = "Свои HTTP-заголовки: ${sub.headers.size}",
                                style = MaterialTheme.typography.labelSmall
                            )
                        }
                    }
                }
            }
        }
    }

    if (showAddDialog) {
        var url by remember { mutableStateOf("") }
        var name by remember { mutableStateOf("") }
        var tag by remember { mutableStateOf("") }
        var headers by remember { mutableStateOf("") }
        var headersError by remember { mutableStateOf(false) }
        AlertDialog(
            onDismissRequest = { showAddDialog = false },
            title = { Text("Добавить подписку") },
            text = {
                Column {
                    OutlinedTextField(value = url, onValueChange = { url = it }, label = { Text("URL подписки или ссылка на сервер") }, singleLine = false, maxLines = 3, modifier = Modifier.fillMaxWidth())
                    Spacer(Modifier.height(8.dp))
                    OutlinedTextField(value = name, onValueChange = { name = it }, label = { Text("Название (опционально)") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    Spacer(Modifier.height(8.dp))
                    OutlinedTextField(value = tag, onValueChange = { tag = it }, label = { Text("Тег (опционально)") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    Spacer(Modifier.height(8.dp))
                    OutlinedTextField(
                        value = headers,
                        onValueChange = { headers = it; headersError = false },
                        label = { Text("HTTP-заголовки, JSON (опционально)") },
                        placeholder = { Text("{\"X-Token\":\"...\"}") },
                        isError = headersError,
                        supportingText = if (headersError) {
                            { Text("Ожидается JSON-объект со строковыми значениями") }
                        } else null,
                        singleLine = false,
                        maxLines = 3,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        val parsedHeaders = SubscriptionHeaders.parse(headers)
                        if (parsedHeaders == null) {
                            headersError = true
                        } else {
                            viewModel.addSubscription(url.trim(), name.trim(), tag.trim(), parsedHeaders)
                            showAddDialog = false
                        }
                    },
                    enabled = url.isNotBlank()
                ) { Text("Добавить") }
            },
            dismissButton = { TextButton(onClick = { showAddDialog = false }) { Text("Отмена") } }
        )
    }

    qrPayload?.let { payload ->
        val qrImage = remember(payload) { QrCodec.encode(payload) }
        AlertDialog(
            onDismissRequest = { qrPayload = null },
            title = { Text("QR-код подписки") },
            text = {
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    if (qrImage == null) {
                        Text(
                            "Ссылка слишком длинная для QR-кода. Скопируйте её вручную.",
                            style = MaterialTheme.typography.bodyMedium
                        )
                    } else {
                        val bitmap = remember(qrImage) { QrPicker.toBitmap(qrImage).asImageBitmap() }
                        Image(
                            bitmap = bitmap,
                            contentDescription = "QR-код подписки",
                            modifier = Modifier.size(240.dp)
                        )
                    }
                    Spacer(Modifier.height(8.dp))
                    Text(
                        text = payload,
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace,
                        maxLines = 4
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = { qrPayload = null }) { Text("Готово") }
            }
        )
    }
}

private fun formatTraffic(bytes: Long): String {
    if (bytes <= 0L) return "0 Б"
    val units = arrayOf("Б", "КБ", "МБ", "ГБ", "ТБ")
    var value = bytes.toDouble()
    var index = 0
    while (value >= 1024.0 && index < units.lastIndex) {
        value /= 1024.0
        index++
    }
    return if (index == 0) "$bytes Б" else String.format(Locale.US, "%.1f %s", value, units[index])
}

private fun formatExpiryDate(epochMs: Long): String =
    SimpleDateFormat("dd.MM.yyyy", Locale.getDefault()).format(Date(epochMs))
