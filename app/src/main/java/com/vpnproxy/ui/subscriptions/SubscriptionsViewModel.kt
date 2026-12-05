package com.vpnproxy.ui.subscriptions

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.vpnproxy.logging.LogCollector
import com.vpnproxy.core.scanner.ServerScanner
import com.vpnproxy.subscription.JsonConfigRepository
import com.vpnproxy.subscription.SubscriptionParser
import com.vpnproxy.subscription.WireGuardConfigParser
import com.vpnproxy.subscription.SubscriptionRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import javax.inject.Inject

@HiltViewModel
class SubscriptionsViewModel @Inject constructor(
    private val repository: SubscriptionRepository,
    private val jsonConfigRepository: JsonConfigRepository,
    private val serverScanner: ServerScanner,
    private val logCollector: LogCollector
) : ViewModel() {

    private val _isRefreshing = MutableStateFlow(false)
    val isRefreshing: StateFlow<Boolean> = _isRefreshing.asStateFlow()

    private val _message = MutableStateFlow<String?>(null)
    val message: StateFlow<String?> = _message.asStateFlow()

    private val _usingCache = MutableStateFlow(false)
    val usingCache: StateFlow<Boolean> = _usingCache.asStateFlow()

    init {
        viewModelScope.launch {
            repository.lastRefreshUsedCache.collect { _usingCache.value = it }
        }
    }

    val importReport = repository.lastImportReport
    val jsonImportReport = jsonConfigRepository.lastImportReport
    val subscriptions = repository.subscriptions
    val allConfigs = repository.allConfigs
    val jsonConfigs = jsonConfigRepository.configs
    val scannedServers = serverScanner.scannedServers
    val isScanning = serverScanner.isScanning

    fun addSubscription(
        url: String,
        name: String,
        tag: String = "",
        headers: Map<String, String> = emptyMap()
    ) {
        if (url.isBlank()) {
            _message.value = "URL не может быть пустым"
            return
        }
        val trimmed = url.trim()
        // sing-box JSON, a single config link or a WireGuard .conf (typed, pasted or scanned).
        if (trimmed.startsWith("{") || trimmed.startsWith("[") ||
            SubscriptionParser.looksLikeConfigUri(trimmed) ||
            WireGuardConfigParser.looksLike(trimmed)
        ) {
            addFromJsonConfig(trimmed, name, tag)
            return
        }
        if (!repository.isSecureSubscriptionUrl(trimmed)) {
            _message.value = "Укажите корректную HTTPS-ссылку. Незащищённый HTTP запрещён."
            return
        }
        viewModelScope.launch {
            val displayName = name.ifBlank { "Provider ${subscriptions.value.size + 1}" }
            val ok = repository.addSubscription(trimmed, displayName, tag, headers)
            _message.value = if (ok) "Подписка добавлена" else "Ошибка добавления"
            if (ok) refreshAll()
        }
    }

    fun addFromJsonConfig(rawJson: String, name: String, tag: String = "") {
        if (rawJson.isBlank()) {
            _message.value = "Данные не могут быть пустыми"
            return
        }
        viewModelScope.launch {
            val displayName = name.ifBlank { "Импорт ${subscriptions.value.size + 1}" }
            val count = jsonConfigRepository.addFromJsonConfig(rawJson, displayName, tag)
            _message.value = when {
                count == null -> "Не удалось разобрать данные"
                count == 0 -> "В данных нет поддерживаемых серверов"
                else -> "Добавлено серверов: $count"
            }
            if (count != null && count > 0) {
                val merged = jsonConfigRepository.allConfigsIncluding(repository.getAllConfigs())
                runCatching {
                    serverScanner.scanAfterSubscriptionUpdate(merged)
                }
            }
        }
    }

    fun updateTag(id: String, tag: String) {
        repository.updateSubscriptionTag(id, tag)
        _message.value = "Тег обновлён"
    }

    fun removeSubscription(id: String) {
        viewModelScope.launch {
            repository.removeSubscription(id)
            _message.value = "Подписка удалена"
        }
    }

    fun refreshAll() {
        if (_isRefreshing.value) return
        viewModelScope.launch {
            _isRefreshing.value = true
            try {
                if (repository.subscriptions.value.isEmpty()) {
                    _message.value = "Подписки не добавлены. Нажмите «Добавить», чтобы ввести URL."
                    return@launch
                }
                repository.refreshAll()
                val merged = jsonConfigRepository.allConfigsIncluding(repository.getAllConfigs())
                val scanResults = serverScanner.scanAfterSubscriptionUpdate(merged, full = true)
                val verifiedCount = scanResults.count { it.successRate > 0.5f && it.latencyMs != Long.MAX_VALUE }
                _message.value = when {
                    scanResults.isEmpty() ->
                        "Не удалось получить серверы. Проверьте сеть или повторите позже — подписка сохранена."
                    else ->
                        "Профилей: ${scanResults.size}; проверку через VPN-профиль прошли $verifiedCount."
                }
                logCollector.info(
                    "SubscriptionsVM",
                    "Refreshed and scanned: verified=$verifiedCount; scannedUnique=${scanResults.size}"
                )
            } catch (c: CancellationException) {
                throw c
            } catch (e: Exception) {
                _message.value = "Ошибка: ${e.message}"
                logCollector.error("SubscriptionsVM", "Refresh failed", e)
            } finally {
                _isRefreshing.value = false
            }
        }
    }

    fun clearMessage() { _message.value = null }
}
