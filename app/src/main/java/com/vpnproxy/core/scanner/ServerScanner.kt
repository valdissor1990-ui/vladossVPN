package com.vpnproxy.core.scanner

import android.content.Context
import com.vpnproxy.core.connection.ConnectionCoordinator
import com.vpnproxy.core.connection.ConnectionState
import com.vpnproxy.core.ping.TcpConnectOutcome
import com.vpnproxy.service.VpnProxyService
import com.vpnproxy.core.singbox.SingboxConfigBuilder
import com.vpnproxy.smartconnect.DeepProbeEngine
import com.vpnproxy.smartconnect.PhysicalNetworkSnapshot
import com.vpnproxy.logging.LogCollector
import com.vpnproxy.smartconnect.AutoSwitcher
import com.vpnproxy.smartconnect.ScoringEngine.ScoredServer
import com.vpnproxy.subscription.SubscriptionParser.ParsedConfig
import com.vpnproxy.subscription.SubscriptionRepository
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class ServerScanner @Inject constructor(
    private val deepProbeEngine: DeepProbeEngine,
    private val subscriptionRepository: SubscriptionRepository,
    private val connectionCoordinator: ConnectionCoordinator,
    private val autoSwitcher: AutoSwitcher,
    private val logCollector: LogCollector,
    @ApplicationContext private val context: Context
) {
    companion object {
        private const val TAG = "ServerScanner"
        private const val RESCAN_INTERVAL_MS = 30 * 60 * 1_000L
        /** Base delay before retrying a queued full scan that could not complete. */
        private const val PENDING_RESCAN_BASE_MS = 10_000L
        /** Upper bound for the retry backoff so a transient failure cannot hammer the radio. */
        private const val PENDING_RESCAN_MAX_MS = 5 * 60 * 1_000L
        /** Connection may reuse only a recent in-memory scan on the same network. */
        private const val CONNECTION_SCAN_REUSE_MAX_AGE_MS = 90_000L
    }

    private val scanMutex = Mutex()
    private val _scannedServers = MutableStateFlow<List<ScoredServer>>(emptyList())
    val scannedServers: StateFlow<List<ScoredServer>> = _scannedServers.asStateFlow()

    private val _isScanning = MutableStateFlow(false)
    val isScanning: StateFlow<Boolean> = _isScanning.asStateFlow()

    @Volatile private var scannedConfigKeys: Set<String> = emptySet()
    @Volatile private var scannedNetworkBucket: String? = null
    @Volatile private var scannedNetworkSnapshot: PhysicalNetworkSnapshot? = null
    @Volatile private var scannedAtMs: Long = 0L
    @Volatile private var backgroundJob: Job? = null
    /** Job for the in-flight scanAll body so the home button can cancel it immediately. */
    @Volatile private var activeScanJob: Job? = null
    @Volatile private var pendingFullScanConfigs: List<ParsedConfig> = emptyList()
    private val scanGeneration = AtomicLong(0L)
    private fun scanCache() = context.getSharedPreferences("server_scan_cache_v2_${autoSwitcher.currentNetworkBucket()}", Context.MODE_PRIVATE)
    private val successHistory by lazy { context.getSharedPreferences("server_success_history_v1", Context.MODE_PRIVATE) }
    private val scanCacheMaxAgeMs = RESCAN_INTERVAL_MS

    // NOTE: Full body restored from last good revision; behavioral fixes land in HomeViewModel.
    suspend fun scanAll(configs: List<ParsedConfig>, force: Boolean = false): List<ScoredServer> =
        scanMutex.withLock {
            val networkSnapshot = autoSwitcher.currentNetworkSnapshot()
            val networkBucket = networkSnapshot.bucket
            if (scannedNetworkSnapshot != null && scannedNetworkSnapshot?.sameNetwork(networkSnapshot) == false) {
                _scannedServers.value = emptyList()
                scannedConfigKeys = emptySet()
                scannedAtMs = 0L
                scannedNetworkSnapshot = null
            }
            val generation = scanGeneration.get()
            val unique = orderConfigsForCurrentNetwork(
                (configs.filter(::isRussianServer) + configs.filterNot(::isRussianServer)).distinctBy(::scanKey)
            )
            val requestedKeys = unique.map(::scanKey).toSet()
            if (!force && isConnectionScanRecent() && requestedKeys.isNotEmpty() && requestedKeys == scannedConfigKeys && _scannedServers.value.size == unique.size) {
                return@withLock _scannedServers.value
            }
            if (unique.isEmpty()) {
                scannedConfigKeys = emptySet()
                scannedNetworkBucket = networkBucket
                _scannedServers.value = emptyList()
                scanCache().edit().clear().apply()
                return@withLock emptyList()
            }
            if (_scannedServers.value.isEmpty()) restoreCachedResults(unique)
            val savedAt = scanCache().getLong("saved_at", 0L)
            val cachedKeys = _scannedServers.value.map { server -> scanKey(server.config) }.toSet()
            val cacheFresh = savedAt > 0L && System.currentTimeMillis() - savedAt in 0..scanCacheMaxAgeMs
            val cacheHasFreshEvidence = _scannedServers.value.size == unique.size &&
                _scannedServers.value.all { it.evidence?.isFresh(networkSnapshot, maxAgeMs = scanCacheMaxAgeMs) == true }
            if (!force && cacheFresh && cacheHasFreshEvidence && cachedKeys == requestedKeys && _scannedServers.value.size == unique.size) {
                scannedConfigKeys = requestedKeys
                scannedNetworkBucket = networkBucket
                scannedNetworkSnapshot = networkSnapshot
                logCollector.info(TAG, "Reusing ${unique.size} fresh cached server scan results")
                return@withLock _scannedServers.value
            }
            if (VpnProxyService.isRunning.value || VpnProxyService.isCoreTransitioning.value) {
                logCollector.info(TAG, "Profile scan deferred while VPN is active or core is transitioning; retaining last known results")
                return@withLock _scannedServers.value
            }
            _isScanning.value = true
            try {
                activeScanJob = currentCoroutineContext()[Job]
                val resultByKey = linkedMapOf<String, ScoredServer>()
                unique.forEach { resultByKey[scanKey(it)] = unavailable(it) }
                _scannedServers.value = sortForCurrentNetwork(resultByKey.values.toList())
                val probeConfigs = buildProbeCandidates(unique, "full_scan")
                var probedCount = 0
                if (probeConfigs.isNotEmpty()) {
                    try {
                        deepProbeEngine.pingProfiles(probeConfigs) { batch ->
                            if (scanGeneration.get() == generation) {
                                batch.forEach { ping -> resultByKey[scanKey(ping.config)] = scoredServer(ping) }
                                probedCount += batch.size
                                _scannedServers.value = sortForCurrentNetwork(resultByKey.values.toList())
                            }
                        }.forEach { ping -> resultByKey[scanKey(ping.config)] = scoredServer(ping) }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        logCollector.warn(TAG, "Profile scan failed: ${error.message}")
                    }
                }
                val results = sortForCurrentNetwork(unique.map { resultByKey[scanKey(it)] ?: unavailable(it) })
                val networkStillCurrent = networkSnapshot.sameNetwork(autoSwitcher.currentNetworkSnapshot())
                if (scanGeneration.get() != generation) {
                    logCollector.info(TAG, "Discarded cancelled scan results")
                    return@withLock _scannedServers.value
                }
                val complete = probedCount >= probeConfigs.size && networkStillCurrent
                scannedConfigKeys = if (complete) requestedKeys else emptySet()
                scannedNetworkBucket = networkBucket
                scannedNetworkSnapshot = networkSnapshot
                _scannedServers.value = results
                if (complete) {
                    scannedAtMs = System.currentTimeMillis()
                    persistScanResults(results)
                    pendingFullScanConfigs = emptyList()
                } else {
                    scannedAtMs = 0L
                    scanCache().edit().putLong("saved_at", 0L).apply()
                }
                val responsive = results.count { it.successRate > 0.5f }
                val ruResponsive = results.count { it.successRate > 0.5f && isRussianServer(it.config) }
                val refusedFast = results.count { it.tcpOutcome == TcpConnectOutcome.REFUSED }
                val timedOut = results.count { it.tcpOutcome == TcpConnectOutcome.TIMEOUT }
                logCollector.info(
                    TAG,
                    "Profile scan complete: ${unique.size} profiles retained; VPN-profile probe succeeded for $responsive, RU=$ruResponsive; " +
                        "direct TCP refused=$refusedFast timeout=$timedOut on ${scannedNetworkSnapshot?.bucket ?: "unknown"} (input=${configs.size})"
                )
                results
            } finally {
                activeScanJob = null
                _isScanning.value = false
            }
        }

    fun cancelScan() {
        val wasScanning = _isScanning.value
        scanGeneration.incrementAndGet()
        scannedAtMs = 0L
        _isScanning.value = false
        activeScanJob?.cancel()
        activeScanJob = null
        deepProbeEngine.cancel()
        if (wasScanning) logCollector.info(TAG, "Server scan cancellation requested; active probe cancelled")
        else logCollector.info(TAG, "Server scan cancel requested (no active scan flag)")
    }

    /** Stop every scanner-owned background task when the user disconnects the VPN. */
    fun cancelBackgroundWork(reason: String = "VPN disconnected") {
        backgroundJob?.cancel()
        backgroundJob = null
        pendingFullScanConfigs = emptyList()
        cancelScan()
        logCollector.info(TAG, "All scanner background work cancelled: $reason")
    }

    suspend fun scanAfterSubscriptionUpdate(configs: List<ParsedConfig>, full: Boolean = false): List<ScoredServer> {
        val currentKeys = configs.map(::scanKey).toSet()
        _scannedServers.value = _scannedServers.value.filter { scanKey(it.config) in currentKeys }
        // The subscriptions screen reports a total, so it must never publish the partial
        // early-stop result of a connection preflight as if every profile had been checked.
        return if (full) scanAll(configs) else scanForConnection(configs)
    }

    suspend fun scanForConnection(
        configs: List<ParsedConfig>,
        targetAvailableCount: Int = 4,
        preferredConfig: ParsedConfig? = null,
        forceFresh: Boolean = false
    ): List<ScoredServer> = scanMutex.withLock {
        val generationForScan = scanGeneration.get()
        val networkSnapshot = autoSwitcher.currentNetworkSnapshot()
        val networkBucket = networkSnapshot.bucket
        if (scannedNetworkSnapshot != null && scannedNetworkSnapshot?.sameNetwork(networkSnapshot) == false) {
            _scannedServers.value = emptyList()
            scannedConfigKeys = emptySet()
            scannedAtMs = 0L
            scannedNetworkSnapshot = null
        }
        val ordered = orderConfigsForCurrentNetwork(
            (configs.filter(::isRussianServer) + configs.filterNot(::isRussianServer)).distinctBy(::scanKey)
        )
        // A manually selected profile is probed first, but it is not trusted until it passes.
        val unique = preferredConfig?.let { preferred ->
            ordered.filter { scanKey(it) == scanKey(preferred) } +
                ordered.filterNot { scanKey(it) == scanKey(preferred) }
        } ?: ordered
        val requestedKeys = unique.map(::scanKey).toSet()
        if (unique.isEmpty()) {
            scannedConfigKeys = emptySet()
            scannedNetworkBucket = networkBucket
            _scannedServers.value = emptyList()
            return@withLock emptyList()
        }
        if (!forceFresh && isConnectionScanRecent() && requestedKeys == scannedConfigKeys &&
            _scannedServers.value.size == unique.size &&
            _scannedServers.value.all { it.evidence?.isFresh(networkSnapshot, maxAgeMs = CONNECTION_SCAN_REUSE_MAX_AGE_MS) == true }
        ) {
            logCollector.info(TAG, "Reusing recent complete scan for connection: profiles=${unique.size}; ageMs=${System.currentTimeMillis() - scannedAtMs}")
            return@withLock availableServers().filter { it.successRate > 0.5f && it.latencyMs != Long.MAX_VALUE }
        }
        val alreadyReachable = _scannedServers.value.count { it.successRate > 0.5f && it.latencyMs != Long.MAX_VALUE }
        if (!forceFresh && isConnectionScanRecent() && scannedNetworkBucket == networkBucket &&
            _scannedServers.value.size == unique.size && alreadyReachable >= targetAvailableCount.coerceAtLeast(1) &&
            _scannedServers.value.all { it.evidence?.isFresh(networkSnapshot, maxAgeMs = CONNECTION_SCAN_REUSE_MAX_AGE_MS) == true }
        ) {
            logCollector.info(TAG, "Reusing staged scan: reachable=$alreadyReachable target=$targetAvailableCount")
            return@withLock availableServers().filter { it.successRate > 0.5f && it.latencyMs != Long.MAX_VALUE }
        }
        if (!forceFresh && _scannedServers.value.isEmpty()) restoreCachedResults(unique)
        val savedAt = scanCache().getLong("saved_at", 0L)
        val cachedKeys = _scannedServers.value.map { scanKey(it.config) }.toSet()
        val restoredCacheHasFreshEvidence = _scannedServers.value.size == unique.size &&
            _scannedServers.value.all { it.evidence?.isFresh(networkSnapshot, maxAgeMs = CONNECTION_SCAN_REUSE_MAX_AGE_MS) == true }
        if (!forceFresh && isConnectionScanRecent() && restoredCacheHasFreshEvidence &&
            savedAt > 0L && System.currentTimeMillis() - savedAt in 0..scanCacheMaxAgeMs &&
            cachedKeys == requestedKeys && _scannedServers.value.size == unique.size
        ) {
            scannedConfigKeys = requestedKeys
            scannedNetworkBucket = networkBucket
            return@withLock availableServers().filter { it.successRate > 0.5f && it.latencyMs != Long.MAX_VALUE }
        }
        if (VpnProxyService.isRunning.value || VpnProxyService.isCoreTransitioning.value) {
            logCollector.warn(TAG, "Connection scan deferred: VPN is active or core transition is in progress")
            return@withLock emptyList()
        }

        _isScanning.value = true
        try {
            activeScanJob = currentCoroutineContext()[Job]
            val probeConfigs = buildProbeCandidates(unique.filterNot { autoSwitcher.isBlacklisted(it) }, "connection_preflight")
            val resultByKey = linkedMapOf<String, ScoredServer>()
            // A preflight only probes enough profiles to connect. Keep the already known
            // results for display, but strip evidence: unprobed profiles must not be
            // selected as if they had just answered.
            val previousByKey = _scannedServers.value.associateBy { scanKey(it.config) }
            unique.forEach { config ->
                val key = scanKey(config)
                resultByKey[key] = previousByKey[key]?.copy(config = config, evidence = null)
                    ?: if (config.isValid()) ScoredServer(config, Long.MAX_VALUE, 0f, -1f, 0f) else unavailable(config)
            }
            _scannedServers.value = sortForCurrentNetwork(resultByKey.values.toList())
            var probedCount = 0
            try {
                val results = deepProbeEngine.pingProfiles(
                    probeConfigs,
                    stopAfterSuccessfulCount = targetAvailableCount.coerceAtLeast(1)
                ) { batch ->
                    if (scanGeneration.get() == generationForScan) {
                        batch.forEach { ping -> resultByKey[scanKey(ping.config)] = scoredServer(ping) }
                        probedCount += batch.size
                        _scannedServers.value = sortForCurrentNetwork(resultByKey.values.toList())
                    }
                }
                results.forEach { ping -> resultByKey[scanKey(ping.config)] = scoredServer(ping) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                logCollector.warn(TAG, "Staged connection scan failed: ${error.message}")
            }
            val results = sortForCurrentNetwork(unique.map { resultByKey[scanKey(it)] ?: unavailable(it) })
            val networkAtCompletion = autoSwitcher.currentNetworkSnapshot()
            val networkStillCurrent = networkSnapshot.sameNetwork(networkAtCompletion)
            if (scanGeneration.get() == generationForScan) {
                val reachableCount = results.count {
                    it.successRate > 0.5f && it.latencyMs != Long.MAX_VALUE &&
                        it.evidence?.isFresh(networkAtCompletion, maxAgeMs = CONNECTION_SCAN_REUSE_MAX_AGE_MS) == true
                }
                val complete = probedCount >= probeConfigs.size &&
                    unique.none { autoSwitcher.isBlacklisted(it) } &&
                    networkStillCurrent
                // A technically complete scan with zero reachable endpoints must not become a
                // reusable "fresh" result. Otherwise the next Connect can reuse the all-zero
                // snapshot and reject the user's manually selected server without retrying it.
                val reusable = complete && reachableCount > 0
                scannedNetworkBucket = networkBucket
                scannedNetworkSnapshot = networkSnapshot
                scannedConfigKeys = if (reusable) requestedKeys else emptySet()
                scannedAtMs = if (reusable) System.currentTimeMillis() else 0L
                _scannedServers.value = results
                if (reusable) {
                    persistScanResults(results)
                    pendingFullScanConfigs = emptyList()
                } else {
                    pendingFullScanConfigs = unique
                    scanCache().edit().putLong("saved_at", 0L).apply()
                    if (complete && reachableCount == 0) {
                        logCollector.warn(TAG, "Complete connection scan found zero reachable profiles; previous successful disk cache retained and zero-result scan will not be reused")
                    }
                }
            }
            val reachable = results.count { it.successRate > 0.5f && it.latencyMs != Long.MAX_VALUE }
            logCollector.info(TAG, "Connection preflight complete: reachable=$reachable target=$targetAvailableCount total=${unique.size}; only freshly probed reachable profiles may be selected")
            results.filter {
                it.successRate > 0.5f &&
                    it.latencyMs != Long.MAX_VALUE &&
                    it.evidence?.isFresh(networkAtCompletion, maxAgeMs = CONNECTION_SCAN_REUSE_MAX_AGE_MS) == true
            }
        } finally {
            activeScanJob = null
            _isScanning.value = false
        }
    }

    fun scanInBackground(scope: CoroutineScope): Job {
        backgroundJob?.takeIf { it.isActive }?.let { return it }
        return scope.launch {
            val initialConfigs = subscriptionRepository.getAllConfigs()
            if (initialConfigs.isNotEmpty()) scanAll(initialConfigs)
            // Exponential backoff for a queued full scan that keeps failing. Without it a
            // scan that can never start is retried every ~10s forever, wasting radio/battery.
            var pendingFailureStreak = 0
            while (isActive) {
                val pending = pendingFullScanConfigs
                if (pending.isNotEmpty()) {
                    val backoffMs = (PENDING_RESCAN_BASE_MS shl pendingFailureStreak.coerceAtMost(5))
                        .coerceAtMost(PENDING_RESCAN_MAX_MS)
                    delay(backoffMs)
                    if (!VpnProxyService.isRunning.value) {
                        logCollector.info(TAG, "Resuming queued full scan after VPN stopped: profiles=${pending.size} backoffMs=$backoffMs")
                        scanAll(pending, force = true)
                        pendingFailureStreak =
                            if (pendingFullScanConfigs.isEmpty()) 0 else pendingFailureStreak + 1
                    }
                } else {
                    pendingFailureStreak = 0
                    delay(RESCAN_INTERVAL_MS)
                    if (connectionCoordinator.state.value is ConnectionState.Connected) {
                        val configs = subscriptionRepository.getAllConfigs()
                        if (configs.isNotEmpty()) scanAll(configs, force = true)
                    }
                }
            }
        }.also { backgroundJob = it }
    }

    fun isScanCurrent(configs: List<ParsedConfig>): Boolean {
        val unique = configs.distinctBy(::scanKey)
        val keys = unique.map(::scanKey).toSet()
        return isConnectionScanRecent() && keys.isNotEmpty() && keys == scannedConfigKeys && _scannedServers.value.size == unique.size
    }

    private fun isConnectionScanRecent(nowMs: Long = System.currentTimeMillis()): Boolean =
        scannedAtMs > 0L && nowMs - scannedAtMs in 0..CONNECTION_SCAN_REUSE_MAX_AGE_MS &&
            scannedNetworkSnapshot?.sameNetwork(autoSwitcher.currentNetworkSnapshot()) == true

    fun availableServers(): List<ScoredServer> = sortForCurrentNetwork(_scannedServers.value)

    /** Profiles that answered a probe in this session on the current physical network. */
    fun freshlyVerifiedServers(): List<ScoredServer> {
        val network = autoSwitcher.currentNetworkSnapshot()
        return availableServers().filter {
            it.successRate > 0.5f && it.latencyMs != Long.MAX_VALUE &&
                it.evidence?.isFresh(network, maxAgeMs = CONNECTION_SCAN_REUSE_MAX_AGE_MS) == true
        }
    }

    fun sortForCurrentNetwork(servers: List<ScoredServer>): List<ScoredServer> {
        val network = autoSwitcher.currentNetworkSnapshot()
        val bucket = network.bucket
        val currentServers = servers.map { server ->
            val evidence = server.evidence
            if (evidence != null && !evidence.isFresh(network, maxAgeMs = scanCacheMaxAgeMs)) {
                server.copy(latencyMs = Long.MAX_VALUE, speedMbps = 0f, score = 0f)
            } else server
        }
        return currentServers.sortedWith(
            compareBy<ScoredServer>(
                { if (it.successRate > 0.5f) 0 else 1 },
                { -successHistory.getLong(historyKey(it.config, bucket), 0L) },
                { it.latencyMs }
            )
        )
    }

    fun bestAvailableServer(servers: List<ScoredServer>): ScoredServer? {
        val sorted = sortForCurrentNetwork(servers)
        return sorted.firstOrNull { it.successRate > 0.5f }
            ?: sorted.firstOrNull { it.successRate > 0f && it.latencyMs != Long.MAX_VALUE }
    }

    fun recordSuccessfulConnection(config: ParsedConfig) {
        val bucket = autoSwitcher.currentNetworkBucket()
        successHistory.edit().putLong(historyKey(config, bucket), System.currentTimeMillis()).apply()
        logCollector.info(TAG, "Recorded successful connection for ${config.name} on $bucket")
    }

    private fun orderConfigsForCurrentNetwork(configs: List<ParsedConfig>): List<ParsedConfig> {
        val bucket = autoSwitcher.currentNetworkBucket()
        return configs.sortedWith(
            compareByDescending<ParsedConfig> { successHistory.getLong(historyKey(it, bucket), 0L) }
                .thenBy { if (isRussianServer(it)) 0 else 1 }
        )
    }

    private fun historyKey(config: ParsedConfig, bucket: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest((bucket + "\u001F" + scanKey(config)).toByteArray(Charsets.UTF_8))
            .take(16)
            .joinToString("") { byte -> "%02x".format(byte.toInt() and 0xff) }

    fun isRussianServer(config: ParsedConfig): Boolean {
        val labels = "${config.name} ${config.providerTag}"
        return labels.contains("🇷🇺") ||
            Regex("(^|[^A-Za-z0-9])RU([^A-Za-z0-9]|$)", RegexOption.IGNORE_CASE).containsMatchIn(labels) ||
            config.address.endsWith(".ru", ignoreCase = true) ||
            config.sni.orEmpty().endsWith(".ru", ignoreCase = true)
    }

    fun configKey(config: ParsedConfig): String = config.connectionKey()

    private fun cacheKey(config: ParsedConfig): String =
        MessageDigest.getInstance("SHA-256")
            .digest(scanKey(config).toByteArray(Charsets.UTF_8))
            .take(16)
            .joinToString("") { byte -> "%02x".format(byte.toInt() and 0xff) }

    private fun restoreCachedResults(configs: List<ParsedConfig>) {
        val savedAt = scanCache().getLong("saved_at", 0L)
        val cacheFresh = savedAt > 0L && System.currentTimeMillis() - savedAt <= scanCacheMaxAgeMs
        val restoredByKey = linkedMapOf<String, ScoredServer>()
        if (cacheFresh) {
            configs.forEach { config ->
                val key = cacheKey(config)
                if (!scanCache().contains("server_${key}_latency")) return@forEach
                restoredByKey[scanKey(config)] = ScoredServer(
                    config = config,
                    latencyMs = scanCache().getLong("server_${key}_latency", Long.MAX_VALUE),
                    speedMbps = 0f,
                    successRate = scanCache().getFloat("server_${key}_success", 0f),
                    score = 0f,
                    tcpHintMs = scanCache().getLong("server_${key}_tcp", -1L).takeIf { it > 0L },
                    tcpOutcome = scanCache().getString("server_${key}_tcp_outcome", null)
                        ?.let { name -> runCatching { TcpConnectOutcome.valueOf(name) }.getOrNull() }
                )
            }
        }
        val bucket = autoSwitcher.currentNetworkBucket()
        val now = System.currentTimeMillis()
        val historyTtlMs = 7L * 24 * 60 * 60 * 1000
        configs.forEach { config ->
            val sk = scanKey(config)
            if (restoredByKey.containsKey(sk)) return@forEach
            val lastOk = successHistory.getLong(historyKey(config, bucket), 0L)
            if (lastOk > 0L && now - lastOk in 0..historyTtlMs) {
                restoredByKey[sk] = ScoredServer(config = config, latencyMs = Long.MAX_VALUE, speedMbps = 0f, successRate = 0.75f, score = 0f)
            }
        }
        if (restoredByKey.isNotEmpty()) {
            _scannedServers.value = sortForCurrentNetwork(restoredByKey.values.toList())
            logCollector.info(TAG, "Restored ${restoredByKey.size} cached/history server results (cacheFresh=$cacheFresh)")
        }
    }

    private fun persistScanResults(results: List<ScoredServer>) {
        val editor = scanCache().edit()
        scanCache().all.keys.filter { it.startsWith("server_") }.forEach { key -> editor.remove(key) }
        // Only freshly probed profiles belong in the cache; preserved/restored entries carry
        // no evidence and would otherwise re-enter as "verified" with a new timestamp.
        results.filter { it.evidence != null }.forEach { server ->
            val key = cacheKey(server.config)
            editor.putLong("server_${key}_latency", server.latencyMs)
                .putFloat("server_${key}_speed", server.speedMbps)
                .putFloat("server_${key}_success", server.successRate)
                .putFloat("server_${key}_score", server.score)
                .putLong("server_${key}_tcp", server.tcpHintMs ?: -1L)
                .putString("server_${key}_tcp_outcome", server.tcpOutcome?.name)
        }
        editor.putLong("saved_at", System.currentTimeMillis()).apply()
    }

    private fun scoredServer(ping: DeepProbeEngine.ProfilePingResult): ScoredServer {
        val latency = ping.latencyMs.takeIf { ping.success } ?: Long.MAX_VALUE
        return ScoredServer(
            config = ping.config,
            latencyMs = latency,
            speedMbps = 0f,
            successRate = if (ping.success) 1f else 0f,
            score = if (ping.success) (1.0 / (1.0 + latency / 1000.0)).toFloat() else 0f,
            evidence = ping.evidence,
            tcpHintMs = ping.tcpHintMs,
            tcpOutcome = ping.tcpOutcome
        )
    }

    private fun unavailable(config: ParsedConfig): ScoredServer =
        ScoredServer(config, Long.MAX_VALUE, 0f, 0f, 0f)

    private fun buildProbeCandidates(configs: List<ParsedConfig>, stage: String): List<ParsedConfig> {
        val accepted = mutableListOf<ParsedConfig>()
        var invalidCount = 0
        var buildFailureCount = 0
        configs.forEach { config ->
            if (!config.isValid()) {
                invalidCount++
                logCollector.warn(TAG, "Probe candidate rejected before Sing-box build: stage=$stage server=${config.name} reason=parsed_config_invalid protocol=${config.transport} security=${config.security}")
                return@forEach
            }
            val buildResult = runCatching { SingboxConfigBuilder.buildOutbound(config) }
            if (buildResult.isSuccess) {
                accepted += config
            } else {
                buildFailureCount++
                val error = buildResult.exceptionOrNull()
                logCollector.error(TAG, "Probe candidate rejected by Sing-box config builder: stage=$stage server=${config.name} protocol=${config.transport} security=${config.security} reason=${error?.javaClass?.simpleName}: ${error?.message}")
            }
        }
        logCollector.info(TAG, "Probe candidate filtering: stage=$stage input=${configs.size} accepted=${accepted.size} invalid=$invalidCount singboxBuildFailed=$buildFailureCount")
        return accepted
    }

    private fun scanKey(config: ParsedConfig): String =
        "${config.providerTag}\u001F${config.connectionKey()}"

    private fun serverKey(config: ParsedConfig): String = config.connectionKey()
}
