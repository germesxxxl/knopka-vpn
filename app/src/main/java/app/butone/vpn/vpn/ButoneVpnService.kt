package app.butone.vpn.vpn

import android.app.Notification
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.VpnService
import android.os.Build
import android.os.SystemClock
import android.os.ParcelFileDescriptor
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import app.butone.vpn.App
import app.butone.vpn.BuildConfig
import app.butone.vpn.R
import app.butone.vpn.data.Source
import app.butone.vpn.data.SubscriptionRepository
import app.butone.vpn.diagnostics.EventJournal
import app.butone.vpn.ui.MainActivity
import app.butone.vpn.ui.TvActivity
import core.Core
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID

class ButoneVpnService : VpnService() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Mutex()
    /** Provider reloads and node selection must never race each other. */
    private val providerMutationLock = Mutex()
    private val refreshRequests = Channel<Unit>(Channel.CONFLATED)
    private var tun: ParcelFileDescriptor? = null
    private var monitorJob: Job? = null
    private var refreshJob: Job? = null
    private var recoveryJob: Job? = null
    private var recoveryAttempts = 0
    @Volatile private var searchStartedAtMs = 0L
    private val journal by lazy { EventJournal(this) }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            journal.record("vpn_stop", "Отключение запрошено пользователем")
            scope.launch { lock.withLock { stopVpnLocked() } }
            return START_NOT_STICKY
        }
        if (!VpnDisclosureConsent.isAccepted(this)) {
            stopSelf(startId)
            return START_NOT_STICKY
        }
        // ACTION_START, or the system starting us for always-on VPN.
        startForegroundCompat(notification(getString(R.string.app_name), "Подключение…"))
        journal.record("vpn_start", "Запуск VPN")
        scope.launch { lock.withLock { startVpnLocked() } }
        return START_STICKY
    }

    override fun onRevoke() {
        // Another VPN took over, or the user revoked permission in settings.
        journal.record("vpn_revoke", "Android отозвал разрешение VPN")
        scope.launch { lock.withLock { stopVpnLocked() } }
    }

    override fun onDestroy() {
        monitorJob?.cancel()
        refreshJob?.cancel()
        scope.cancel()
        if (Core.isRunning()) Core.stop()
        tun?.close()
        tun = null
        VpnState.apiSecret = null
        VpnState.resetDirectory()
        if (VpnState.status.value !is VpnStatus.Error) VpnState.set(VpnStatus.Disconnected)
        super.onDestroy()
    }

    private fun startVpnLocked() {
        if (tun != null) return
        val startedAt = SystemClock.elapsedRealtime()
        searchStartedAtMs = startedAt
        VpnState.resetDirectory()
        VpnState.set(
            VpnStatus.Connecting(
                ConnectionProgress(
                    stage = ConnectionStage.PREPARING,
                    detail = "Подготавливаем защищённое соединение",
                    startedAt = startedAt,
                )
            )
        )
        try {
            VpnState.set(
                VpnStatus.Connecting(
                    ConnectionProgress(
                        stage = ConnectionStage.LOADING_SERVERS,
                        detail = "Загружаем сохранённые списки серверов",
                        startedAt = startedAt,
                    )
                )
            )
            val repo = SubscriptionRepository(this)
            val sources = repo.prepareOffline()
            if (sources.isEmpty()) error("Нет списка серверов. Проверьте интернет и попробуйте ещё раз.")

            val pfd = Builder()
                .setSession(getString(R.string.app_name))
                .setMtu(1400)
                .addAddress("172.19.0.1", 30)
                .addRoute("0.0.0.0", 0)
                .addDnsServer("172.19.0.2")
                // Mihomo runs in this process: exclude ourselves so its sockets bypass the tunnel.
                .addDisallowedApplication(packageName)
                .setConfigureIntent(openAppIntent())
                .apply { if (Build.VERSION.SDK_INT >= 29) setMetered(false) }
                .establish()
                ?: error("Нет разрешения на VPN")
            tun = pfd

            VpnState.set(
                VpnStatus.Connecting(
                    ConnectionProgress(
                        stage = ConnectionStage.STARTING_CORE,
                        detail = "Запускаем защищённый туннель",
                        startedAt = startedAt,
                    )
                )
            )
            launchCoreLocked(repo, sources)
        } catch (e: Exception) {
            Log.e(TAG, "start failed", e)
            journal.record("vpn_error", "Не удалось запустить VPN", mapOf("error" to e.toString()))
            stopVpnLocked(VpnStatus.Error(e.message ?: e.toString()))
        }
    }

    private fun stopVpnLocked(finalStatus: VpnStatus = VpnStatus.Disconnected) {
        monitorJob?.cancel()
        refreshJob?.cancel()
        recoveryJob?.cancel()
        monitorJob = null
        refreshJob = null
        recoveryJob = null
        searchStartedAtMs = 0L
        try {
            if (Core.isRunning()) Core.stop()
        } catch (e: Exception) {
            Log.w(TAG, "core stop", e)
        }
        tun?.close()
        tun = null
        VpnState.apiSecret = null
        VpnState.resetDirectory()
        VpnState.set(finalStatus)
        journal.record("vpn_stopped", "VPN остановлен", mapOf("status" to finalStatus.toString()))
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun launchCoreLocked(repo: SubscriptionRepository, sources: List<Source>) {
        val pfd = tun ?: error("VPN interface is closed")
        val secret = UUID.randomUUID().toString()
        VpnState.apiSecret = secret
        // Go duplicates this descriptor only after validating the config;
        // sing-tun owns and closes that duplicate on shutdown.
        Core.start(repo.homeDir.absolutePath, ConfigBuilder.build(sources, secret), pfd.fd)
        journal.record(
            "core_start",
            "VPN-ядро запущено",
            mapOf("core" to runCatching { Core.version() }.getOrDefault("?"), "providers" to sources.joinToString { it.id }),
        )

        val names = sources.map { it.id }.toSet()
        refreshRequests.tryReceive()
        monitorJob = scope.launch { monitor(repo, CoreApi(secret), names) }
        refreshJob = scope.launch { refreshSubscriptions(repo, CoreApi(secret), names) }
    }

    /** Tests candidates independently of the selected route. */
    private suspend fun monitor(repo: SubscriptionRepository, api: CoreApi, providers: Set<String>) =
        coroutineScope {
            val nm = getSystemService(android.app.NotificationManager::class.java)
            val checker = ServiceHealthChecker()
            val watchdog = TrafficWatchdog()
            var network = networkKey()
            var reputation = NodeReputation(this@ButoneVpnService, network)
            var since: Long? = null
            var selected: CoreApi.Candidate? = null
            var report: Deferred<ServiceHealthChecker.Report>? = null
            var manual = false
            var message: String? = null
            var lastProbeAt = 0L
            var failures = 0
            var suspected = false
            var errors = 0
            var unavailableSince = SystemClock.elapsedRealtime()
            var nextScanAt = 0L
            var lastSearchRefreshAt = 0L
            var catalog = emptyList<CoreApi.Candidate>()
            var catalogAt = 0L
            val attempted = mutableSetOf<String>()
            val verified = linkedMapOf<String, HotStandby>()
            var scan: Deferred<List<ProbeResult>>? = null
            var checked = 0

            fun publishDirectory(pending: String? = null) {
                val cutoff = SystemClock.elapsedRealtime() - VERIFIED_FRESH_MS
                verified.values.removeAll { it.checkedAt < cutoff && it.candidate.id != selected?.id }
                VpnState.directoryState.value = ServerDirectory(
                    servers = verified.values.filter { it.checkedAt >= cutoff }.map {
                        with(it.candidate) { VerifiedServer(id, CoreApi.prettyName(name), CoreApi.country(name), delayMs) }
                    },
                    selectedId = selected?.id,
                    manual = manual,
                    pendingId = pending,
                    message = message,
                )
            }

            fun record(result: ProbeResult) {
                val candidate = result.candidate
                if (result.delayMs == null) {
                    verified.remove(candidate.id)
                    reputation.recordFailure(candidate.id)
                    return
                }
                val measured = candidate.copy(delayMs = result.delayMs)
                verified[candidate.id] = HotStandby(measured, SystemClock.elapsedRealtime())
                reputation.recordSuccess(candidate.id)
            }

            fun connecting(detail: String, checkedCount: Int = 0) {
                VpnState.set(VpnStatus.Connecting(ConnectionProgress(
                    stage = ConnectionStage.CHECKING_SERVERS,
                    detail = detail,
                    startedAt = ensureSearchStartedAt(),
                    candidateIndex = checkedCount,
                    total = catalog.size,
                )))
            }

            fun promote(candidate: CoreApi.Candidate, byUser: Boolean) {
                api.selectNode(candidate.name)
                val old = selected
                val searchTime = searchStartedAtMs.takeIf { it > 0L }
                    ?.let { SystemClock.elapsedRealtime() - it }
                selected = candidate
                manual = byUser
                report?.cancel()
                report = async {
                    checker.check().also { result ->
                        journal.record(
                            "service_probe",
                            if (result.usable) "Сервер прошёл проверку сервисов" else "Сервер не прошёл проверку сервисов",
                            mapOf("node" to CoreApi.prettyName(candidate.name), "result" to result.compact()),
                        )
                    }
                }
                reputation.remember(candidate.id)
                verified[candidate.id] = HotStandby(candidate, SystemClock.elapsedRealtime())
                since = since ?: System.currentTimeMillis()
                unavailableSince = 0L
                searchStartedAtMs = 0L
                lastProbeAt = SystemClock.elapsedRealtime()
                failures = 0
                suspected = false
                recoveryAttempts = 0
                watchdog.reset()
                if (old != null && old.id != candidate.id) {
                    launch { runCatching { api.closeConnectionsThrough(old.name) } }
                }
                journal.record("vpn_ready", "Найден рабочий сервер", mapOf(
                    "node" to CoreApi.prettyName(candidate.name), "pool" to poolName(candidate.pool),
                    "latency" to candidate.delayMs, "manual" to byUser, "connect_ms" to searchTime,
                ))
            }

            var choice: String? = null
            while (isActive) {
                try {
                    val now = SystemClock.elapsedRealtime()
                    val newNetwork = networkKey()
                    if (newNetwork != network) {
                        journal.record("network_change", "Сеть изменилась")
                        network = newNetwork
                        reputation = NodeReputation(this@ButoneVpnService, network)
                        scan?.cancel()
                        scan = null
                        report?.cancel()
                        report = null
                        verified.clear()
                        attempted.clear()
                        checked = 0
                        if (selected != null) beginSearchNow()
                        selected = null
                        manual = false
                        message = null
                        watchdog.reset()
                        unavailableSince = now
                        nextScanAt = 0
                        publishDirectory()
                    }
                    if (scan?.isCompleted == true) {
                        val results = scan!!.await()
                        scan = null
                        if (network == networkKey()) results.forEach(::record)
                    }
                    if (catalogAt == 0L || now - catalogAt >= CATALOG_POLL_MS) {
                        catalog = api.candidates(providers)
                        ensureActive()
                        catalogAt = now
                        val configured = catalog.mapTo(hashSetOf()) { it.id }
                        verified.keys.retainAll(configured)
                        attempted.retainAll(configured)
                    }

                    val current = selected
                    if (current != null) {
                        val evaluation = runCatching {
                            watchdog.observe(api.trafficSnapshot(current.name), now)
                        }.getOrNull()
                        if (evaluation?.suspect == true && !suspected) {
                            suspected = true
                            journal.record("traffic_stall_suspected", "Исходящий трафик без ответа", mapOf(
                                "node" to CoreApi.prettyName(current.name), "reason" to evaluation.reason,
                            ))
                        }
                        val interval = when {
                            suspected -> TRAFFIC_CONFIRM_INTERVAL_MS
                            failures > 0 -> QUICK_RETRY_INTERVAL_MS
                            else -> QUICK_PROBE_INTERVAL_MS
                        }
                        val routeChanged = api.currentNode() != current.name
                        if (!routeChanged && now - lastProbeAt >= interval) {
                            lastProbeAt = now
                            if (api.probeSelectedQuorum()) {
                                failures = 0
                                suspected = false
                                watchdog.reset()
                                verified[current.id] = HotStandby(current, SystemClock.elapsedRealtime())
                            } else failures++
                        }
                        val dead = failures >= if (suspected) TRAFFIC_FAILURES_BEFORE_SWITCH else QUICK_FAILURES_BEFORE_RECHECK
                        if (routeChanged || dead) {
                            report?.cancel()
                            report = null
                            if (dead) reputation.recordFailure(current.id)
                            verified.remove(current.id)
                            if (dead) launch { runCatching { api.closeConnectionsThrough(current.name) } }
                            if (manual) message = "Ручной сервер недоступен. Включён автовыбор."
                            manual = false
                            selected = null
                            unavailableSince = now
                            checked = 0
                            beginSearchNow()
                            journal.record("traffic_stall_confirmed", "Подбираем резервный сервер", mapOf(
                                "node" to CoreApi.prettyName(current.name), "route_changed" to routeChanged,
                            ))
                        }
                    }

                    when (val id = choice) {
                        null -> Unit
                        VpnState.AUTO -> {
                            manual = false
                            message = "Автовыбор включён"
                        }
                        else -> {
                            message = null
                            val target = verified[id]?.takeIf { now - it.checkedAt < VERIFIED_FRESH_MS }
                            if (target == null) {
                                message = "Проверка устарела. Выберите другой сервер."
                            } else if (selected?.id == id) {
                                manual = true
                            } else {
                                publishDirectory(id)
                                val delayMs = api.probeCandidate(target.candidate, SECOND_DESTINATION)
                                    ?: api.probeCandidate(target.candidate, 0)
                                ensureActive()
                                if (network == networkKey() && delayMs != null) {
                                    val candidate = target.candidate.copy(delayMs = delayMs)
                                    val applied = runCatching { promote(candidate, true) }.isSuccess
                                    if (applied) record(ProbeResult(candidate, delayMs))
                                    else {
                                        verified.remove(id)
                                        message = "Сервер исчез из списка. Текущее соединение сохранено."
                                    }
                                } else {
                                    if (network == networkKey()) record(ProbeResult(target.candidate, null))
                                    message = "Сервер не ответил. Выберите другой."
                                }
                            }
                        }
                    }

                    if (selected == null) {
                        val ordered = rankedCandidates(catalog, reputation, verified, attempted)
                        connecting(
                            if (ordered.isEmpty()) "Обновляем списки и ждём ответа от серверов"
                            else "Проверяем серверы в текущей сети",
                            checked,
                        )
                        val batch = ordered.take(STARTING_BATCH)
                        attempted += batch.map { it.id }
                        checked += batch.size
                        val recent = reputation.recent().toSet() + verified.keys
                        val results = probeBatch(api, batch, recent) { result ->
                            if (network != networkKey()) return@probeBatch false
                            if (selected != null || result.delayMs == null) return@probeBatch false
                            val candidate = result.candidate.copy(delayMs = result.delayMs)
                            val applied = runCatching { promote(candidate, false) }.isSuccess
                            if (applied) {
                                publishDirectory()
                                VpnState.set(connectedStatus(candidate, null, verified.size, catalog.size, since))
                                nm.notify(NOTIFICATION_ID, notification(getString(R.string.app_name), "Подключено · ${CoreApi.prettyName(candidate.name)}"))
                            }
                            applied
                        }
                        if (network == networkKey()) results.forEach(::record)
                        if (ordered.isEmpty()) {
                            attempted.clear()
                            catalogAt = 0L
                            if (lastSearchRefreshAt == 0L || now - lastSearchRefreshAt >= SEARCH_REFRESH_INTERVAL_MS) {
                                lastSearchRefreshAt = now
                                refreshRequests.trySend(Unit)
                            }
                        }
                    } else if (scan == null && now >= nextScanAt) {
                        val currentId = selected?.id
                        val eligible = catalog.filter { it.id != currentId && it.id !in verified }
                        val other = rankedCandidates(eligible, reputation, emptyMap(), attempted)
                        val batch = other.take(STANDBY_BATCH)
                        if (batch.isNotEmpty()) {
                            attempted += batch.map { it.id }
                            scan = async { probeBatch(api, batch) }
                        } else {
                            attempted.clear()
                        }
                        nextScanAt = now + if (verified.size < 3) INITIAL_SCAN_MS else STANDBY_SCAN_INTERVAL_MS
                    }

                    ensureActive()
                    publishDirectory()
                    selected?.let { candidate ->
                        val services = report?.takeIf { it.isCompleted }?.await()
                        VpnState.set(connectedStatus(candidate, services, VpnState.directory.value.servers.size, catalog.size, since))
                        nm.notify(NOTIFICATION_ID, notification(getString(R.string.app_name), "Подключено · ${CoreApi.prettyName(candidate.name)}"))
                    }
                    errors = 0
                    if (selected == null && now - unavailableSince >= RECOVERY_TIMEOUT_MS) {
                        journal.record("recovery", "Обновляем ядро и списки: ни один сервер не ответил")
                        requestRecovery(repo)
                        break
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    errors++
                    Log.w(TAG, "monitor", e)
                    if (unavailableSince == 0L) unavailableSince = SystemClock.elapsedRealtime()
                    if (errors >= 2) {
                        if (selected != null) beginSearchNow()
                        selected = null
                        connecting("Проверяем состояние туннеля")
                        journal.record("monitor_error", "Ошибка контроля соединения", mapOf("error" to e.toString()))
                    }
                    if (SystemClock.elapsedRealtime() - unavailableSince >= RECOVERY_TIMEOUT_MS) {
                        requestRecovery(repo)
                        break
                    }
                }
                val pause = when {
                    selected != null -> 1_800L
                    catalogAt == 0L -> 3_000L
                    else -> 150L
                }
                choice = withTimeoutOrNull(pause) { VpnState.choices.receive() }
            }
            scan?.cancel()
            report?.cancel()
        }

    private data class HotStandby(val candidate: CoreApi.Candidate, val checkedAt: Long)
    private data class ProbeResult(val candidate: CoreApi.Candidate, val delayMs: Int?)

    private suspend fun probeBatch(
        api: CoreApi,
        candidates: List<CoreApi.Candidate>,
        preferred: Set<String> = emptySet(),
        onResult: (ProbeResult) -> Boolean = { false },
    ): List<ProbeResult> = coroutineScope {
        val finished = Channel<ProbeResult>(candidates.size)
        val jobs = candidates.mapIndexed { index, candidate ->
            launch {
                val first = index % 2
                val delayMs = api.probeCandidate(candidate, first)
                    ?: if (candidate.id in preferred) api.probeCandidate(candidate, 1 - first) else null
                finished.send(ProbeResult(candidate, delayMs))
            }
        }
        val results = mutableListOf<ProbeResult>()
        try {
            for (ignored in candidates.indices) {
                val result = finished.receive()
                results += result
                if (onResult(result)) break
            }
        } finally {
            jobs.forEach { it.cancel() }
            finished.cancel()
        }
        results
    }

    private fun rankedCandidates(
        catalog: List<CoreApi.Candidate>,
        reputation: NodeReputation,
        verified: Map<String, HotStandby>,
        attempted: Set<String>,
    ): List<CoreApi.Candidate> {
        val valid = catalog.filterNot { it.id in attempted || reputation.isCoolingDown(it.id) }
        val preferred = (verified.values
            .filter { SystemClock.elapsedRealtime() - it.checkedAt < VERIFIED_FRESH_MS }
            .sortedBy { it.candidate.delayMs }.take(2).map { it.candidate.id } + reputation.recent()).distinct()
        val byId = valid.associateBy { it.id }
        val priority = preferred.mapNotNull(byId::get)
        val (primary, fallback) = valid.filterNot { it.id in preferred }
            .partition { it.pool == 0 && it.provider != "ru_vless_full" }
        val reserve = fallback
            .groupBy { it.provider }
            .values.map { ArrayDeque(it) }
        val order = priority.toMutableList()
        order += primary.take(STARTING_BATCH)
        val remainingPrimary = ArrayDeque(primary.drop(STARTING_BATCH))
        while (remainingPrimary.isNotEmpty() || reserve.any { it.isNotEmpty() }) {
            repeat(2) { remainingPrimary.removeFirstOrNull()?.let(order::add) }
            reserve.forEach { it.removeFirstOrNull()?.let(order::add) }
        }
        return order
    }

    private fun networkKey(): String {
        val manager = getSystemService(ConnectivityManager::class.java)
        // The service app itself is excluded from the VPN, so use its active upstream.
        val active = manager.activeNetwork
        val capabilities = active?.let(manager::getNetworkCapabilities)
        val kind = when {
            capabilities?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true -> "wifi"
            capabilities?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true -> "cellular"
            capabilities?.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) == true -> "ethernet"
            else -> "network"
        }
        return "${kind}_${active?.networkHandle ?: 0L}"
    }

    private fun connectedStatus(
        candidate: CoreApi.Candidate, report: ServiceHealthChecker.Report?, alive: Int, total: Int, since: Long?,
    ) = VpnStatus.Connected(
        node = CoreApi.prettyName(candidate.name),
        delayMs = candidate.delayMs,
        alive = alive,
        total = total,
        serviceOk = report?.okCount ?: 0,
        serviceTotal = 4,
        services = report?.results.orEmpty().map { ServiceAvailability(it.service, it.ok, it.latencyMs) },
        pool = poolName(candidate.pool),
        since = since,
    )

    private fun poolName(pool: Int): String = when (pool) {
        0 -> "обычный"
        1 -> "ограниченная сеть"
        else -> "резервный"
    }

    private fun ensureSearchStartedAt(): Long =
        searchStartedAtMs.takeIf { it > 0L } ?: beginSearchNow()

    private fun beginSearchNow(): Long = SystemClock.elapsedRealtime().also { searchStartedAtMs = it }

    /** Restarts only Mihomo while retaining Android's VPN permission and TUN. */
    private fun requestRecovery(repo: SubscriptionRepository) {
        if (recoveryJob?.isActive == true || tun == null) return
        recoveryJob = scope.launch {
            val attempt = ++recoveryAttempts
            val pause = when (attempt) {
                1 -> 1_000L
                2 -> 5_000L
                3 -> 15_000L
                else -> 30_000L
            }
            lock.withLock {
                if (tun == null) return@withLock
                monitorJob?.cancel()
                refreshJob?.cancel()
                monitorJob = null
                refreshJob = null
                VpnState.resetDirectory()
                runCatching { if (Core.isRunning()) Core.stop() }
                    .onFailure { Log.w(TAG, "core stop before recovery", it) }
                VpnState.apiSecret = null
                VpnState.set(
                    VpnStatus.Connecting(
                        ConnectionProgress(
                            stage = ConnectionStage.RECOVERING,
                            detail = "Восстанавливаем соединение автоматически",
                            startedAt = ensureSearchStartedAt(),
                        )
                    )
                )
                getSystemService(android.app.NotificationManager::class.java).notify(
                    NOTIFICATION_ID,
                    notification(getString(R.string.app_name), "Переподключение…"),
                )
            }

            delay(pause)
            var retry = false
            lock.withLock {
                if (tun == null) return@withLock
                try {
                    val sources = repo.prepareOffline()
                    if (sources.isEmpty()) error("Нет доступных списков серверов")
                    launchCoreLocked(repo, sources)
                    Log.i(TAG, "automatic recovery attempt $attempt started")
                    journal.record("recovery_started", "Автоматическое переподключение запущено", mapOf("attempt" to attempt))
                } catch (e: Exception) {
                    Log.e(TAG, "automatic recovery attempt $attempt failed", e)
                    journal.record("recovery_error", "Автоматическое переподключение не удалось", mapOf("attempt" to attempt, "error" to e.toString()))
                    retry = true
                }
            }
            recoveryJob = null
            if (retry && tun != null) requestRecovery(repo)
        }
    }

    /** Fetches stale lists through Mihomo's own proxy, so blocked mirrors still work. */
    private suspend fun refreshSubscriptions(
        repo: SubscriptionRepository,
        api: CoreApi,
        activeProviders: Set<String>,
    ) {
        delay(15_000L) // let the first node selection settle
        while (currentCoroutineContext().isActive) {
            val proxyReady = VpnState.status.value is VpnStatus.Connected
            if (proxyReady) {
                if (!repo.refreshCatalog(ConfigBuilder.MIXED_PORT)) repo.refreshCatalog(null)
            } else {
                if (!repo.refreshCatalog(null)) repo.refreshCatalog(ConfigBuilder.MIXED_PORT)
            }
            val maxAge = if (proxyReady) SubscriptionRepository.MAX_AGE_MS else SEARCH_REFRESH_AGE_MS
            for (source in repo.staleSources(maxAge)) {
                currentCoroutineContext().ensureActive()
                val proxyReady = VpnState.status.value is VpnStatus.Connected
                val update = if (proxyReady) {
                    repo.download(source, proxyPort = ConfigBuilder.MIXED_PORT)
                        ?: repo.download(source, proxyPort = null)
                } else {
                    repo.download(source, proxyPort = null)
                        ?: repo.download(source, proxyPort = ConfigBuilder.MIXED_PORT)
                } ?: continue

                currentCoroutineContext().ensureActive()
                val installed = try {
                    repo.install(update)
                } catch (e: Exception) {
                    repo.discard(update)
                    Log.w(TAG, "install ${source.id}: $e")
                    continue
                }

                try {
                    if (source.id in activeProviders) {
                        providerMutationLock.withLock { api.reloadProvider(source.id) }
                    }
                    currentCoroutineContext().ensureActive()
                    repo.commit(installed)
                    Log.i(TAG, "updated provider ${source.id}")
                    journal.record("source_update", "Список серверов обновлён", mapOf("provider" to source.id))
                } catch (e: CancellationException) {
                    repo.rollback(installed)
                    runCatching { providerMutationLock.withLock { api.reloadProvider(source.id) } }
                    throw e
                } catch (e: Exception) {
                    repo.rollback(installed)
                    runCatching { providerMutationLock.withLock { api.reloadProvider(source.id) } }
                    Log.w(TAG, "reload ${source.id}: $e")
                    journal.record("source_update_error", "Не удалось применить список серверов", mapOf("provider" to source.id, "error" to e.toString()))
                }
            }
            withTimeoutOrNull(REFRESH_RETRY_MS) { refreshRequests.receive() }
        }
    }

    private fun openAppIntent(): PendingIntent = PendingIntent.getActivity(
        this, 0, Intent(this, if (BuildConfig.IS_TV) TvActivity::class.java else MainActivity::class.java),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    private fun notification(title: String, text: String): Notification {
        val stop = PendingIntent.getService(
            this, 1, Intent(this, ButoneVpnService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, App.CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_tile)
            .setContentTitle(title)
            .setContentText(text)
            .setContentIntent(openAppIntent())
            .addAction(0, "Отключить", stop)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .build()
    }

    private fun startForegroundCompat(n: Notification) {
        ServiceCompat.startForeground(
            this, NOTIFICATION_ID, n,
            if (Build.VERSION.SDK_INT >= 34) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE else 0,
        )
    }

    companion object {
        private const val TAG = "ButoneVpn"
        private const val NOTIFICATION_ID = 1
        private const val RECOVERY_TIMEOUT_MS = 3 * 60_000L
        private const val QUICK_PROBE_INTERVAL_MS = 45_000L
        private const val QUICK_RETRY_INTERVAL_MS = 5_000L
        private const val TRAFFIC_CONFIRM_INTERVAL_MS = 3_000L
        private const val QUICK_FAILURES_BEFORE_RECHECK = 3
        private const val TRAFFIC_FAILURES_BEFORE_SWITCH = 2
        private const val STARTING_BATCH = 4
        private const val STANDBY_BATCH = 3
        private const val SECOND_DESTINATION = 1
        private const val INITIAL_SCAN_MS = 3_000L
        private const val STANDBY_SCAN_INTERVAL_MS = 18_000L
        private const val VERIFIED_FRESH_MS = 4 * 60_000L
        private const val CATALOG_POLL_MS = 30_000L
        private const val SEARCH_REFRESH_INTERVAL_MS = 2 * 60_000L
        private const val SEARCH_REFRESH_AGE_MS = 15 * 60_000L
        private const val REFRESH_RETRY_MS = 30 * 60 * 1000L
        const val ACTION_START = "app.butone.vpn.START"
        const val ACTION_STOP = "app.butone.vpn.STOP"

        fun start(context: Context) {
            if (!VpnDisclosureConsent.isAccepted(context)) return
            ContextCompat.startForegroundService(
                context, Intent(context, ButoneVpnService::class.java).setAction(ACTION_START)
            )
        }

        fun stop(context: Context) {
            context.startService(Intent(context, ButoneVpnService::class.java).setAction(ACTION_STOP))
        }
    }
}
